package com.deep.photography

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** What this phone's main camera can do for night work (read once, shown to the user). */
data class Caps(
    val id: String,
    val yuv: Size,
    val preview: Size,
    val expMaxNs: Long,
    val isoMin: Int,
    val isoMax: Int,
    val analogMax: Int,
    val minFocus: Float,
    val focusCalib: Int,
    val level: Int,
    val manual: Boolean,
    val manualPost: Boolean,
    val raw: Boolean,
    val nrOff: Boolean,
    val edgeOff: Boolean,
    val hotHq: Boolean,
    val tonemapPreset: Boolean,
    val tonemapGamma: Boolean,
    val oisOff: Boolean,
    val sensorOrientation: Int,
    val boostRange: android.util.Range<Int>?
) {
    /** Longest usable single exposure, capped at 10 s (sharper stars at 26 mm-equivalent). */
    val nightExpNs: Long get() = min(10_000_000_000L, expMaxNs)
    val nightIso: Int get() = min(3200, if (analogMax > 0) max(analogMax, 800) else isoMax).coerceIn(isoMin, isoMax)

    fun summary(): String {
        val lvl = when (level) {
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "legacy"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "limited"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "full"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "level 3"
            else -> "external"
        }
        val calib = when (focusCalib) {
            CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED -> "calibrated"
            CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE -> "approx."
            else -> "uncalibrated"
        }
        return "Camera $id · ${yuv.width}×${yuv.height} · $lvl\n" +
            "Exposure up to ${"%.1f".format(expMaxNs / 1e9)} s · ISO $isoMin–$isoMax (analog ${if (analogMax > 0) analogMax else "?"})\n" +
            "Manual sensor ${yn(manual)} · manual colour ${yn(manualPost)} · RAW ${yn(raw)}\n" +
            "NR off ${yn(nrOff)} · hot-pixel HQ ${yn(hotHq)} · fixed tone curve ${yn(tonemapPreset || tonemapGamma)} · focus $calib"
    }

    private fun yn(b: Boolean) = if (b) "✓" else "✗"
}

/** Manual settings for one frame. focus = diopters (0 = infinity), null = let AF decide. */
data class Shot(val exposureNs: Long, val iso: Int, val focus: Float?, val torch: Boolean = false, val frameNs: Long = 0)

class NightCamera(private val ctx: Context) {
    private val manager = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("night-cam").apply { start() }
    val handler = Handler(thread.looper)
    val caps: Caps? = runCatching { pickCamera() }.getOrNull()

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null

    @Volatile private var sink: ((Image) -> Unit)? = null
    @Volatile var lastPreview: TotalCaptureResult? = null
        private set
    private var wbGains: RggbChannelVector? = null
    private var wbTransform: ColorSpaceTransform? = null

    private fun pickCamera(): Caps? {
        var best: Caps? = null
        for (id in manager.cameraIdList) {
            val c = manager.getCameraCharacteristics(id)
            if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            val yuv = map.getOutputSizes(ImageFormat.YUV_420_888)?.maxByOrNull { it.width.toLong() * it.height } ?: continue
            val prevs = map.getOutputSizes(SurfaceTexture::class.java) ?: continue
            val prev = prevs.filter { abs(it.width * 3 - it.height * 4) < 8 && it.width <= 1600 }.maxByOrNull { it.width * it.height }
                ?: prevs.minByOrNull { abs(it.width - 1440) } ?: continue
            val capsArr = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val expR = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val isoR = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val maxFrame = c.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: Long.MAX_VALUE
            val nr = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0)
            val edge = c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: IntArray(0)
            val hot = c.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES) ?: IntArray(0)
            val tm = c.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: IntArray(0)
            val ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
            val cap = Caps(
                id = id, yuv = yuv, preview = prev,
                expMaxNs = min(expR?.upper ?: 0L, maxFrame),
                isoMin = isoR?.lower ?: 100, isoMax = isoR?.upper ?: 3200,
                analogMax = c.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY) ?: 0,
                minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
                focusCalib = c.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION) ?: 0,
                level = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: 0,
                manual = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in capsArr,
                manualPost = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING in capsArr,
                raw = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in capsArr,
                nrOff = CameraMetadata.NOISE_REDUCTION_MODE_OFF in nr,
                edgeOff = CameraMetadata.EDGE_MODE_OFF in edge,
                hotHq = CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY in hot,
                tonemapPreset = CameraMetadata.TONEMAP_MODE_PRESET_CURVE in tm,
                tonemapGamma = CameraMetadata.TONEMAP_MODE_GAMMA_VALUE in tm,
                oisOff = CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF in ois,
                sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
                boostRange = c.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE)
            )
            val score = (if (cap.manual) 1L shl 40 else 0L) + yuv.width.toLong() * yuv.height
            val bestScore = best?.let { (if (it.manual) 1L shl 40 else 0L) + it.yuv.width.toLong() * it.yuv.height } ?: -1
            if (score > bestScore) best = cap
        }
        return best
    }

    @SuppressLint("MissingPermission")
    suspend fun open(texture: SurfaceTexture) {
        val c = caps ?: error("No usable back camera")
        texture.setDefaultBufferSize(c.preview.width, c.preview.height)
        val surface = Surface(texture)
        previewSurface = surface
        val r = ImageReader.newInstance(c.yuv.width, c.yuv.height, ImageFormat.YUV_420_888, 3)
        r.setOnImageAvailableListener({ rd ->
            val img = runCatching { rd.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
            val s = sink
            if (s == null) img.close() else try { s(img) } finally { runCatching { img.close() } }
        }, handler)
        reader = r
        val dev = suspendCancellableCoroutine<CameraDevice> { cont ->
            manager.openCamera(c.id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) { if (cont.isActive) cont.resume(d) else d.close() }
                override fun onDisconnected(d: CameraDevice) { d.close(); if (cont.isActive) cont.resumeWithException(IllegalStateException("Camera disconnected")) }
                override fun onError(d: CameraDevice, e: Int) { d.close(); if (cont.isActive) cont.resumeWithException(IllegalStateException("Camera error $e")) }
            }, handler)
        }
        device = dev
        session = suspendCancellableCoroutine { cont ->
            dev.createCaptureSession(listOf(surface, r.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) { cont.resume(s) }
                override fun onConfigureFailed(s: CameraCaptureSession) { cont.resumeWithException(IllegalStateException("Session failed")) }
            }, handler)
        }
    }

    private val previewCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) { lastPreview = res }
    }

    /** Viewfinder. boost = 1/4 s at high ISO so the mountain and bright stars show at night. */
    fun preview(boost: Boolean, focus: Float?, torch: Boolean = false, afAuto: Boolean = false) {
        val d = device ?: return; val s = session ?: return; val c = caps ?: return
        runCatching {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(previewSurface!!)
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            if (boost && c.manual) {
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                val e = min(250_000_000L, c.expMaxNs)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, e)
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, e)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, min(c.isoMax, 6400))
            } else {
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }
            if (focus != null && !afAuto) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
            } else b.set(CaptureRequest.CONTROL_AF_MODE, if (afAuto) CaptureRequest.CONTROL_AF_MODE_AUTO else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            b.set(CaptureRequest.FLASH_MODE, if (torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
            s.setRepeatingRequest(b.build(), previewCb, handler)
        }
    }

    /** Freezes the current auto white balance so every frame of a stack has identical colour. */
    fun lockWhiteBalance() {
        val r = lastPreview ?: return
        wbGains = r.get(CaptureResult.COLOR_CORRECTION_GAINS)
        wbTransform = r.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
    }

    private fun request(shot: Shot, toReader: Boolean): CaptureRequest {
        val d = device!!; val c = caps!!
        val b = d.createCaptureRequest(if (c.manual) CameraDevice.TEMPLATE_MANUAL else CameraDevice.TEMPLATE_STILL_CAPTURE)
        b.addTarget(previewSurface!!)
        if (toReader) b.addTarget(reader!!.surface)
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shot.exposureNs)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, shot.iso)
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(shot.exposureNs, shot.frameNs))
        if (shot.focus != null) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, shot.focus)
        }
        val g = wbGains; val t = wbTransform
        if (c.manualPost && g != null && t != null) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, g)
            b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, t)
        } else {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
        }
        if (c.nrOff) b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
        if (c.edgeOff) b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        if (c.hotHq) b.set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
        if (c.tonemapPreset) {
            b.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_PRESET_CURVE)
            b.set(CaptureRequest.TONEMAP_PRESET_CURVE, CaptureRequest.TONEMAP_PRESET_CURVE_SRGB)
        } else if (c.tonemapGamma) {
            b.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_GAMMA_VALUE)
            b.set(CaptureRequest.TONEMAP_GAMMA, 2.2f)
        }
        if (c.oisOff) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        c.boostRange?.let { if (it.contains(100)) b.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, 100) }
        b.set(CaptureRequest.FLASH_MODE, if (shot.torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
        return b.build()
    }

    /** One manual frame; [process] runs on the camera thread with the image (closed afterwards). */
    suspend fun <T> shoot(shot: Shot, process: (Image) -> T): Pair<T, TotalCaptureResult?> {
        val s = session ?: error("Camera not open")
        val img = CompletableDeferred<T>()
        val res = CompletableDeferred<TotalCaptureResult?>()
        sink = { image -> try { img.complete(process(image)) } catch (e: Throwable) { img.completeExceptionally(e) } }
        s.capture(request(shot, true), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(ss: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult) { res.complete(t) }
            override fun onCaptureFailed(ss: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                res.complete(null); img.completeExceptionally(IllegalStateException("Capture failed (${f.reason})"))
            }
        }, handler)
        try {
            val v = withTimeout(shot.exposureNs / 1_000_000 + 8000) { img.await() }
            val r = withTimeout(3000) { res.await() }
            return v to r
        } finally { sink = null }
    }

    /** Back-to-back identical exposures (no gaps); every image goes to [onImage] on the camera thread. */
    fun startRepeating(shot: Shot, onImage: (Image) -> Unit, onResult: (TotalCaptureResult) -> Unit) {
        val s = session ?: return
        sink = onImage
        s.setRepeatingRequest(request(shot, true), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(ss: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult) { onResult(t) }
        }, handler)
    }

    fun stopRepeating() {
        sink = null
        runCatching { session?.stopRepeating() }
        runCatching { session?.abortCaptures() }
    }

    /** Single autofocus pass (with the phone light on, for people). Returns the focus distance used. */
    suspend fun autoFocus(torch: Boolean): Float? {
        val d = device ?: return null; val s = session ?: return null
        preview(boost = false, focus = null, torch = torch, afAuto = true)
        delay(700)
        return runCatching {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(previewSurface!!)
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            b.set(CaptureRequest.FLASH_MODE, if (torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            s.capture(b.build(), previewCb, handler)
            val t0 = System.currentTimeMillis()
            var out: Float? = null
            while (System.currentTimeMillis() - t0 < 4000) {
                delay(120)
                val r = lastPreview ?: continue
                val st = r.get(CaptureResult.CONTROL_AF_STATE)
                if (st == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED) { out = r.get(CaptureResult.LENS_FOCUS_DISTANCE); break }
                if (st == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) break
            }
            out
        }.getOrNull()
    }

    fun close() {
        stopRepeating()
        runCatching { session?.close() }
        runCatching { device?.close() }
        runCatching { reader?.close() }
        runCatching { previewSurface?.release() }
        session = null; device = null; reader = null; previewSurface = null
    }

    fun shutdown() { close(); thread.quitSafely() }
}
