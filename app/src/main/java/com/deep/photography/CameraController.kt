package com.deep.photography

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.ZoomState
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.opencv.core.Mat
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.log2
import kotlin.math.roundToInt

enum class Mode(val label: String, val blurb: String, val ext: Int?, val frames: Int) {
    SMART("Smart", "Reads the scene and sets exposure, white balance and Photo / HDR+ / Night for you.", null, 0),
    NIGHT("Night", "8 frames aligned + averaged: clean low light, blue hour, town lights. Brace the phone.", null, 8),
    STARS("Stars", "Long-exposure star stacking. Rest the phone on a rock or bag; takes 15–45 s; saves 4 looks from natural to cinematic.", null, 1),
    HDR("HDR+", "3 exposures fused: detail in bright snow AND dark slopes, sunrise, sky + shade.", null, 3),
    PHOTO("Photo", "Max-quality single shot.", null, 0),
    SILK("Silk", "12 frames averaged: silky rivers and drifting clouds. Rest the phone on something.", null, 12),
    PRO("Pro", "Manual ISO, shutter, focus and white balance.", null, 0),
    PHONE_HDR("Phone HDR", "Your phone maker's own HDR engine.", ExtensionMode.HDR, 0),
    PHONE_NIGHT("Phone Night", "Your phone maker's own night engine — often best for stars.", ExtensionMode.NIGHT, 0),
    PORTRAIT("Portrait", "Your phone maker's background blur for people.", ExtensionMode.BOKEH, 0);

    val isStack get() = frames > 0 && this != HDR
}

enum class WB(val label: String, val awb: Int) {
    AUTO("Auto", CaptureRequest.CONTROL_AWB_MODE_AUTO),
    DAYLIGHT("Sun", CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT),
    CLOUDY("Cloud", CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT),
    SHADE("Shade", CaptureRequest.CONTROL_AWB_MODE_SHADE),
    TUNGSTEN("Bulb", CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT),
    FLUORESCENT("Tube", CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT)
}

enum class Grid(val label: String) { OFF("Grid off"), THIRDS("Thirds"), PHI("Golden"), CROSS("Centre") }

@SuppressLint("UnsafeOptInUsageError", "RestrictedApi")
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
class CameraController(private val context: Context) {

    var mode by mutableStateOf(Mode.SMART)
        private set
    var extModes by mutableStateOf(emptySet<Mode>())
        private set
    var lensFacing by mutableIntStateOf(CameraSelector.LENS_FACING_BACK)
        private set
    var highRes by mutableStateOf(false)
        private set
    var flash by mutableIntStateOf(ImageCapture.FLASH_MODE_OFF)
        private set
    var hasFlash by mutableStateOf(false)
        private set

    var evIndex by mutableIntStateOf(0)
        private set
    var evMin by mutableIntStateOf(0)
        private set
    var evMax by mutableIntStateOf(0)
        private set
    var evStep by mutableFloatStateOf(0f)
        private set

    var zoom by mutableFloatStateOf(1f)
        private set
    var minZoom by mutableFloatStateOf(1f)
        private set
    var maxZoom by mutableFloatStateOf(1f)
        private set
    var captureMp by mutableStateOf("")
        private set

    var proSupported by mutableStateOf(false)
        private set
    var isoRange by mutableStateOf<Range<Int>?>(null)
        private set
    var shutterRange by mutableStateOf<Range<Long>?>(null)
        private set
    var minFocus by mutableFloatStateOf(0f)
        private set
    var iso by mutableStateOf<Int?>(null)
    var shutterNs by mutableStateOf<Long?>(null)
    var focusDist by mutableStateOf<Float?>(null)
    var wb by mutableStateOf(WB.AUTO)
    var infinityFocus by mutableStateOf(false)

    var message by mutableStateOf<String?>(null)

    // Shooting aids
    var grid by mutableStateOf(Grid.THIRDS)
    var timer by mutableIntStateOf(0)
    var steady by mutableStateOf(true)
    var showLevel by mutableStateOf(true)
    var autoStraighten by mutableStateOf(true)
    var look by mutableStateOf(LookStyle.VIVID)
    var keepOriginal by mutableStateOf(true)
    private var shotScene = Scene.NORMAL

    /** Lumen's development step runs everywhere except Pro (pure manual) and phone-maker modes. */
    val lookActive: Boolean
        get() = look != LookStyle.OFF && mode != Mode.PRO && mode != Mode.STARS && mode.ext == null

    fun cycleLook() {
        look = LookStyle.entries[(look.ordinal + 1) % LookStyle.entries.size]
    }

    // Smart engine state
    var scene by mutableStateOf(Scene.NORMAL)
        private set
    var plan by mutableStateOf(Plan.SINGLE)
        private set
    var planFrames by mutableIntStateOf(0)
        private set
    var smartEv by mutableFloatStateOf(0f)
        private set
    var smartWhy by mutableStateOf("")
        private set
    var smartFrozen by mutableStateOf(false)
    private var smartAwbDaylight = false
    private var candidate: Decision? = null
    private var candidateTicks = 0
    private var appliedIndex = Int.MIN_VALUE
    private var userFocusUntil = 0L

    // Live sensor metadata (written on the camera thread)
    @Volatile private var resIso = 0
    @Volatile private var resExposureNs = 0L
    @Volatile private var resAperture = 1.8f

    private var lat: Double? = null

    // Stars mode
    var astroSeconds by mutableIntStateOf(60)
    var astroFocus by mutableFloatStateOf(0f)
    private var astroCapturing = false
    private var nrModes: IntArray? = null
    private var hotModes: IntArray? = null
    var shakeProbe: () -> Float = { 0f }

    class AstroPlan(val expNs: Long, val iso: Int, val frames: Int, val manual: Boolean)

    fun astroPlan(): AstroPlan {
        val r = shutterRange
        if (!proSupported || r == null) return AstroPlan(0L, 0, (astroSeconds * 2 / 3).coerceIn(12, 40), false)
        val exp = minOf(r.upper, 4_000_000_000L)
        val wantIso = when {
            exp >= 2_000_000_000L -> 1600
            exp >= 1_000_000_000L -> 3200
            exp >= 500_000_000L -> 6400
            else -> 12800
        }
        val ir = isoRange
        val iso = if (ir != null) wantIso.coerceIn(ir.lower, ir.upper) else wantIso
        val frames = kotlin.math.ceil(astroSeconds * 1e9 / exp).toInt().coerceIn(6, 90)
        return AstroPlan(exp, iso, frames, true)
    }

    /** Darkness + moon summary for the user's last known location. */
    fun skyStatus(): String {
        val la = lat ?: return "Allow location to see sky darkness and the moon."
        val lo = lng ?: return ""
        val now = System.currentTimeMillis()
        val sun = SunCalc.position(now, la, lo).altitude
        val dark = when {
            sun > -6 -> "Sky still bright (twilight)"
            sun > -18 -> "Late twilight: darker soon"
            else -> "Sky fully dark ✓"
        }
        val moonUp = SunCalc.moonAltitude(now, la, lo) > 0
        val lit = (SunCalc.moonLit(SunCalc.moonPhase(now)) * 100).roundToInt()
        val next = SunCalc.nextMoonCross(now, la, lo)
        val fmt = java.time.format.DateTimeFormatter.ofPattern("h:mm a", java.util.Locale.US)
        val nextTxt = next?.let {
            java.time.Instant.ofEpochMilli(it.first).atZone(java.time.ZoneId.systemDefault()).format(fmt)
        }
        val moon = if (moonUp) {
            "Moon up, $lit% lit" + (if (lit > 50) " (fewer stars)" else "") + (nextTxt?.let { ", sets $it" } ?: "")
        } else {
            "Moon down ✓" + (nextTxt?.let { ", rises $it" } ?: "")
        }
        return "$dark · $moon"
    }
    private var lng: Double? = null

    private var pendingEvStops: Float? = null
    private var pendingZoom: Float? = null

    private var provider: ProcessCameraProvider? = null
    private var extensions: ExtensionsManager? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var owner: LifecycleOwner? = null
    private var previewView: PreviewView? = null
    private var zoomLive: LiveData<ZoomState>? = null
    private val mainExec = ContextCompat.getMainExecutor(context)
    private val io = Executors.newSingleThreadExecutor()

    var targetRotation: Int = Surface.ROTATION_0
        set(v) {
            field = v
            imageCapture?.targetRotation = v
        }

    suspend fun start(owner: LifecycleOwner, view: PreviewView) {
        this.owner = owner
        this.previewView = view
        val p = provider ?: ProcessCameraProvider.getInstance(context).await().also { provider = it }
        if (extensions == null) {
            extensions = runCatching { ExtensionsManager.getInstanceAsync(context, p).await() }.getOrNull()
        }
        refreshExtensions()
        refreshLocation()
        bind()
    }

    @SuppressLint("MissingPermission")
    fun refreshLocation() {
        try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
            val last = listOf(
                android.location.LocationManager.GPS_PROVIDER,
                android.location.LocationManager.NETWORK_PROVIDER,
                android.location.LocationManager.PASSIVE_PROVIDER
            ).mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
            if (last != null) {
                lat = last.latitude
                lng = last.longitude
            }
        } catch (e: Exception) {
        }
    }

    /** Real scene brightness (EV100) from the sensor's ISO, shutter and aperture, corrected for any EV bias. */
    fun sceneEv(): Float? {
        val iso = resIso
        val t = resExposureNs
        if (iso <= 0 || t <= 0L) return null
        val n = resAperture.toDouble()
        val ev = log2(n * n / (t / 1e9)) - log2(iso / 100.0)
        val bias = if (appliedIndex == Int.MIN_VALUE || evStep <= 0f) 0f else appliedIndex * evStep
        return (ev + bias).toFloat()
    }

    fun sunAltitude(): Double? {
        val la = lat ?: return null
        val lo = lng ?: return null
        return SunCalc.position(System.currentTimeMillis(), la, lo).altitude
    }

    /** Called ~2x a second with a fresh decision. Applies it with hysteresis + a highlight-protection loop. */
    fun onSmart(d: Decision, stats: SceneStats) {
        if (mode != Mode.SMART || smartFrozen) return
        if (candidate?.scene == d.scene && candidate?.plan == d.plan) candidateTicks++ else {
            candidate = d
            candidateTicks = 1
        }
        val switching = d.scene != scene || d.plan != plan
        if (switching && candidateTicks < 2) return
        scene = d.scene
        plan = d.plan
        planFrames = d.frames
        smartWhy = d.why
        val base = d.baseEv
        val cur = smartEv
        val next = when {
            plan != Plan.SINGLE -> base
            stats.clipHigh > 0.04f -> maxOf(cur - 0.33f, base - 1.34f, -2f)
            stats.clipHigh < 0.005f && cur < base -> minOf(cur + 0.33f, base)
            cur > base -> base
            else -> cur
        }
        if (kotlin.math.abs(next - smartEv) > 0.01f) {
            smartEv = next
            applyEv()
        }
        if (smartAwbDaylight != d.awbDaylight) {
            smartAwbDaylight = d.awbDaylight
            applyManual()
        }
    }

    fun faceMeter(x: Float, y: Float) {
        if (System.currentTimeMillis() < userFocusUntil) return
        focusAt(x, y, lock = false, user = false)
    }

    private fun resetSmart() {
        scene = Scene.NORMAL
        plan = Plan.SINGLE
        planFrames = 0
        smartEv = 0f
        smartWhy = ""
        smartAwbDaylight = false
        smartFrozen = false
        candidate = null
        candidateTicks = 0
    }

    fun stop() {
        zoomLive?.let { lv -> owner?.let { lv.removeObservers(it) } }
        provider?.unbindAll()
        camera = null
        imageCapture = null
    }

    private fun baseSelector() = CameraSelector.Builder().requireLensFacing(lensFacing).build()

    private fun refreshExtensions() {
        val ext = extensions ?: run { extModes = emptySet(); return }
        val base = baseSelector()
        extModes = Mode.entries.filter { m ->
            m.ext != null && runCatching { ext.isExtensionAvailable(base, m.ext) }.getOrDefault(false)
        }.toSet()
    }

    val availableModes: List<Mode>
        get() = Mode.entries.filter { it.ext == null || it in extModes }

    fun selectMode(m: Mode) {
        if (m == mode) return
        mode = m
        resetSmart()
        bind()
    }

    fun flipLens() {
        lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) CameraSelector.LENS_FACING_FRONT
        else CameraSelector.LENS_FACING_BACK
        refreshExtensions()
        if (mode.ext != null && mode !in extModes) mode = Mode.PHOTO
        bind()
    }

    fun toggleHighRes() {
        highRes = !highRes
        bind()
    }

    fun cycleFlash() {
        flash = when (flash) {
            ImageCapture.FLASH_MODE_OFF -> ImageCapture.FLASH_MODE_AUTO
            ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
            else -> ImageCapture.FLASH_MODE_OFF
        }
        imageCapture?.flashMode = if (hasFlash) flash else ImageCapture.FLASH_MODE_OFF
    }

    fun setEv(i: Int) {
        evIndex = i.coerceIn(evMin, evMax)
        applyEv()
    }

    /** Applied EV = your slider (+ Smart's bias in Smart mode). */
    private fun applyEv() {
        val cam = camera ?: return
        if (evStep <= 0f) return
        val stops = evIndex * evStep + if (mode == Mode.SMART) smartEv else 0f
        val idx = (stops / evStep).roundToInt().coerceIn(evMin, evMax)
        if (idx != appliedIndex) {
            appliedIndex = idx
            runCatching { cam.cameraControl.setExposureCompensationIndex(idx) }
        }
    }

    fun setZoomRatio(r: Float) {
        val z = r.coerceIn(minZoom, maxZoom)
        camera?.cameraControl?.setZoomRatio(z)
    }

    fun applyRecipe(r: Recipe) {
        var m = r.mode
        if (m.ext != null && m !in extModes) m = r.fallback
        mode = m
        pendingEvStops = r.ev
        pendingZoom = r.zoom
        timer = r.timer
        grid = r.grid
        infinityFocus = r.infinityFocus
        if (camera != null) bind()
    }

    fun bind() {
        val p = provider ?: return
        val o = owner ?: return
        val pv = previewView ?: return
        zoomLive?.removeObservers(o)
        p.unbindAll()

        val base = baseSelector()
        val ext = mode.ext
        val extMgr = extensions
        val selector = if (ext != null && extMgr != null && mode in extModes) {
            extMgr.getExtensionEnabledCameraSelector(base, ext)
        } else base

        val ratio = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        val previewBuilder = Preview.Builder()
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(ratio).build())
        if (ext == null) {
            // Read the sensor's live ISO / shutter / aperture: Smart uses them to measure true scene brightness.
            Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { resIso = it }
                    result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { resExposureNs = it }
                    result.get(CaptureResult.LENS_APERTURE)?.let { if (it > 0f) resAperture = it }
                }
            })
        }
        resIso = 0
        resExposureNs = 0L
        val preview = previewBuilder.build()
        preview.setSurfaceProvider(pv.surfaceProvider)

        val burst = mode.frames > 0
        val capSel = ResolutionSelector.Builder().setAspectRatioStrategy(ratio).apply {
            if (burst) {
                // Stacks merge at ~12 MP: binned 12 MP frames are cleaner per pixel and keep memory sane.
                setResolutionStrategy(
                    ResolutionStrategy(Size(4000, 3000), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                )
            } else {
                setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
            }
            if (highRes && ext == null && !burst) {
                setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
            }
        }.build()

        val ic = ImageCapture.Builder()
            .setCaptureMode(if (burst) ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY else ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setJpegQuality(if (burst) 98 else 100)
            .setResolutionSelector(capSel)
            .setTargetRotation(targetRotation)
            .build()

        val cam = try {
            p.bindToLifecycle(o, selector, preview, ic)
        } catch (e: Exception) {
            if (mode == Mode.PHOTO && !highRes) {
                message = "Camera failed to start: ${e.message}"
                return
            }
            message = "${mode.label}${if (highRes) " + MAX MP" else ""} isn't supported on this camera — back to Photo."
            mode = Mode.PHOTO
            highRes = false
            bind()
            return
        }
        camera = cam
        imageCapture = ic
        afterBind(cam, o, ic)
    }

    private fun afterBind(cam: Camera, o: LifecycleOwner, ic: ImageCapture) {
        hasFlash = cam.cameraInfo.hasFlashUnit()
        ic.flashMode = if (hasFlash && mode.frames == 0) flash else ImageCapture.FLASH_MODE_OFF

        val zl = cam.cameraInfo.zoomState
        zoomLive = zl
        zl.observe(o) { z ->
            zoom = z.zoomRatio
            minZoom = z.minZoomRatio
            maxZoom = z.maxZoomRatio
        }
        pendingZoom?.let { want ->
            val z = zl.value
            val clamped = if (z != null) want.coerceIn(z.minZoomRatio, z.maxZoomRatio) else want
            runCatching { cam.cameraControl.setZoomRatio(clamped) }
            pendingZoom = null
        }

        val es = cam.cameraInfo.exposureState
        if (es.isExposureCompensationSupported) {
            evMin = es.exposureCompensationRange.lower
            evMax = es.exposureCompensationRange.upper
            evStep = es.exposureCompensationStep.toFloat()
        } else {
            evMin = 0; evMax = 0; evStep = 0f
        }
        pendingEvStops?.let { s ->
            evIndex = if (evStep > 0f) (s / evStep).roundToInt() else 0
            pendingEvStops = null
        }
        evIndex = evIndex.coerceIn(evMin, evMax)
        appliedIndex = Int.MIN_VALUE
        applyEv()

        captureMp = ic.resolutionInfo?.resolution?.let { Store.megapixels(it.width, it.height) } ?: ""

        try {
            val info = Camera2CameraInfo.from(cam.cameraInfo)
            val caps = info.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            proSupported = caps?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
            isoRange = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            shutterRange = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            minFocus = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            nrModes = info.getCameraCharacteristic(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
            hotModes = info.getCameraCharacteristic(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES)
        } catch (e: Exception) {
            proSupported = false
        }
        applyManual()
    }

    /** Pushes manual (Camera2) settings: Pro mode values, or infinity focus for night skies. */
    fun applyManual() {
        val cam = camera ?: return
        if (mode.ext != null) return
        try {
            val c2 = Camera2CameraControl.from(cam.cameraControl)
            val b = CaptureRequestOptions.Builder()
            var any = false
            if (mode == Mode.STARS) {
                // Fixed focus, raw-ish frames (we stack and denoise ourselves), long manual exposure
                if (minFocus > 0f) {
                    b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    b.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, astroFocus)
                }
                nrModes?.let { modes ->
                    val nr = when {
                        CaptureRequest.NOISE_REDUCTION_MODE_OFF in modes -> CaptureRequest.NOISE_REDUCTION_MODE_OFF
                        CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL in modes -> CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
                        else -> null
                    }
                    if (nr != null) b.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, nr)
                }
                hotModes?.let { modes ->
                    if (CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY in modes) {
                        b.setCaptureRequestOption(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
                    }
                }
                b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT)
                val r = shutterRange
                if (proSupported && r != null) {
                    val plan = astroPlan()
                    // While framing: short-ish exposure at high ISO so you can see bright stars in the preview
                    val exp = if (astroCapturing) plan.expNs else minOf(r.upper, 250_000_000L)
                    val ir = isoRange
                    val iso = if (astroCapturing) plan.iso else (if (ir != null) 6400.coerceIn(ir.lower, ir.upper) else 3200)
                    b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
                    b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso)
                    b.setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, exp)
                }
                any = true
            } else if (mode == Mode.PRO && proSupported) {
                val i = iso
                val s = shutterNs
                if (i != null || s != null) {
                    b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, i ?: 100)
                    b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, s ?: 10_000_000L)
                    any = true
                }
                focusDist?.let {
                    b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    b.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, it)
                    any = true
                }
                if (wb != WB.AUTO) {
                    b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, wb.awb)
                    any = true
                }
            } else if (mode == Mode.SMART && smartAwbDaylight) {
                b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT)
                any = true
            } else if (mode == Mode.NIGHT && infinityFocus && minFocus > 0f) {
                b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                b.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
                any = true
            }
            if (any) c2.setCaptureRequestOptions(b.build()) else c2.clearCaptureRequestOptions()
        } catch (e: Exception) {
            message = "Manual control not available: ${e.message}"
        }
    }

    fun focusAt(x: Float, y: Float, lock: Boolean, user: Boolean = true) {
        val pv = previewView ?: return
        val cam = camera ?: return
        if (user) userFocusUntil = if (lock) Long.MAX_VALUE else System.currentTimeMillis() + 8000
        val pt = pv.meteringPointFactory.createPoint(x, y)
        val manualFocus = (mode == Mode.PRO && focusDist != null) || (mode == Mode.NIGHT && infinityFocus) || mode == Mode.STARS
        val flags = if (manualFocus) FocusMeteringAction.FLAG_AE
        else FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB
        val b = FocusMeteringAction.Builder(pt, flags)
        if (lock) b.disableAutoCancel() else b.setAutoCancelDuration(5, TimeUnit.SECONDS)
        runCatching { cam.cameraControl.startFocusAndMetering(b.build()) }
    }

    // ---------------------------------------------------------------- capture

    /** Result of one press of the shutter. */
    class Shot(val uri: Uri, val straightened: Boolean, val how: String)

    /** True when the coming shot will merge several frames (so the phone must stay still). */
    val multiFrame: Boolean
        get() = mode.frames > 0 || (mode == Mode.SMART && plan != Plan.SINGLE)

    suspend fun capture(roll: Float, progress: (String) -> Unit): Shot? {
        if (mode == Mode.STARS) return captureStars(progress)
        val fix = autoStraighten && kotlin.math.abs(roll) in 0.4f..8f
        val straighten = if (fix) roll else 0f
        val effective = if (mode == Mode.SMART) {
            when (plan) {
                Plan.HDR -> Mode.HDR
                Plan.NIGHT -> Mode.NIGHT
                Plan.SINGLE -> Mode.PHOTO
            }
        } else mode
        val tag = if (mode == Mode.SMART) "SMART_${effective.name}" else mode.name
        shotScene = if (mode == Mode.SMART) scene else when (mode) {
            Mode.NIGHT -> Scene.LOW_LIGHT
            Mode.HDR -> Scene.HIGH_CONTRAST
            else -> Scene.NORMAL
        }
        val how = (if (mode == Mode.SMART) "Smart → ${plan.label}" else mode.label) +
            if (lookActive) " · ${look.label.removePrefix("Look: ")} look" else ""
        val uri = when {
            effective == Mode.HDR -> captureHdr(progress, straighten, tag)
            effective == Mode.NIGHT && mode == Mode.SMART ->
                captureStack(if (planFrames > 0) planFrames else 6, true, straighten, tag, progress)
            effective.isStack -> captureStack(effective.frames, effective == Mode.NIGHT, straighten, tag, progress)
            lookActive -> {
                // Camera original goes to Originals; the developed photo is the one you see in Photos.
                val orig = captureSingle("${tag}_ORIG", Store.ORIGINALS) ?: return null
                val dev = withContext(Dispatchers.Default) {
                    try {
                        val plain = LumenLook.load(context, orig, straighten) ?: return@withContext null
                        val out = LumenLook.apply(plain, shotScene, look.k)
                        val bytes = Stacker.encodeJpeg(out, 96)
                        out.release()
                        Store.saveJpeg(context, bytes, Store.newName(tag))
                    } catch (e: Throwable) {
                        null
                    }
                }
                if (dev == null) return Shot(orig, false, "$how (development failed; original kept)")
                Editor.copyExif(context, orig, dev)
                if (keepOriginal) Store.linkOriginal(context, dev, orig) else Store.delete(context, orig)
                dev
            }
            else -> {
                val u = captureSingle(tag) ?: return null
                if (fix) {
                    val ok = withContext(Dispatchers.Default) { Editor.straightenFile(context, u, roll) }
                    return Shot(u, ok, how)
                }
                u
            }
        } ?: return null
        return Shot(uri, fix, how)
    }

    private suspend fun captureSingle(tag: String, folder: String = Store.ALBUM): Uri? = suspendCancellableCoroutine { cont ->
        val ic = imageCapture
        if (ic == null) {
            cont.resume(null)
        } else {
            val opts = ImageCapture.OutputFileOptions.Builder(
                context.contentResolver,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                Store.contentValues(Store.newName(tag), folder)
            ).build()
            ic.takePicture(opts, mainExec, object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(r: ImageCapture.OutputFileResults) {
                    cont.resume(r.savedUri)
                }

                override fun onError(e: ImageCaptureException) {
                    message = "Capture failed: ${e.message}"
                    cont.resume(null)
                }
            })
        }
    }

    private suspend fun captureFrame(): Frame = suspendCancellableCoroutine { cont ->
        val ic = imageCapture
        if (ic == null) {
            cont.resumeWithException(IllegalStateException("Camera not ready"))
        } else {
            ic.takePicture(io, object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    try {
                        val buf = image.planes[0].buffer
                        val bytes = ByteArray(buf.remaining())
                        buf.get(bytes)
                        cont.resume(Frame(bytes, image.imageInfo.rotationDegrees))
                    } catch (e: Exception) {
                        cont.resumeWithException(e)
                    } finally {
                        image.close()
                    }
                }

                override fun onError(e: ImageCaptureException) {
                    cont.resumeWithException(e)
                }
            })
        }
    }

    private suspend fun captureStack(n: Int, night: Boolean, straighten: Float, tag: String, progress: (String) -> Unit): Uri? {
        val frames = ArrayList<Frame>(n)
        for (i in 1..n) {
            progress("Capturing $i/$n — hold still")
            frames += captureFrame()
        }
        progress("Merging $n frames…")
        val out = withContext(Dispatchers.Default) {
            val m = Stacker.stack(frames, align = true, maxEdge = 4000)
            frames.clear()
            val sharp = if (night) Stacker.sharpen(m, 0.35) else m
            if (straighten != 0f) Editor.rotateCrop(sharp, -straighten.toDouble()) else sharp
        }
        return save(out, tag)
    }

    private fun bar(frac: Double): String {
        val n = (frac.coerceIn(0.0, 1.0) * 12).roundToInt()
        return "▰".repeat(n) + "▱".repeat(12 - n)
    }

    private fun mmss(sec: Long): String = String.format(java.util.Locale.US, "%d:%02d", sec / 60, sec % 60)

    private suspend fun captureStars(progress: (String) -> Unit): Shot? {
        val plan = astroPlan()
        val stack = AstroStack(3200)
        var dropped = 0
        var done = 0
        var current = 1
        val start = System.currentTimeMillis()
        var estPerFrameMs = (maxOf(plan.expNs, 250_000_000L) / 1_000_000L) + 400L
        val expTxt = if (plan.manual) "${String.format(java.util.Locale.US, "%.1f", plan.expNs / 1e9)} s each, ISO ${plan.iso}" else "auto exposure"
        astroCapturing = true
        applyManual()
        try {
            coroutineScope {
                // Smooth status: ticks 4x a second, re-estimates time per frame from real captures
                val ticker = launch {
                    while (isActive) {
                        val elapsed = (System.currentTimeMillis() - start) / 1000
                        val leftMs = (plan.frames - done) * estPerFrameMs - (System.currentTimeMillis() - start - done * estPerFrameMs).coerceIn(0, estPerFrameMs)
                        val left = (leftMs / 1000).coerceAtLeast(0)
                        progress(
                            "✦ Stars  ${bar(done.toDouble() / plan.frames)}\n" +
                                "Frame $current of ${plan.frames} · $expTxt\n" +
                                "Elapsed ${mmss(elapsed)} · about ${mmss(left)} left" +
                                (if (dropped > 0) " · $dropped shaky dropped" else "") +
                                "\nDon't touch the phone"
                        )
                        delay(250)
                    }
                }
                try {
                    if (plan.manual) delay(plan.expNs / 1_000_000L * 2 + 400)
                    val loopStart = System.currentTimeMillis()
                    for (i in 1..plan.frames) {
                        current = i
                        var shakeMax = 0f
                        val f = coroutineScope {
                            val watch = launch {
                                while (isActive) {
                                    shakeMax = maxOf(shakeMax, shakeProbe())
                                    delay(40)
                                }
                            }
                            try {
                                captureFrame()
                            } finally {
                                watch.cancel()
                            }
                        }
                        done = i
                        estPerFrameMs = (System.currentTimeMillis() - loopStart) / i
                        if (shakeMax > 0.12f && stack.count > 0) {
                            dropped++
                            continue
                        }
                        withContext(Dispatchers.Default) { stack.add(f) }
                    }
                } finally {
                    ticker.cancel()
                }
            }
        } finally {
            astroCapturing = false
            applyManual()
        }
        if (stack.count == 0) return null
        val used = stack.count
        val hero = developStars(stack, "STARS", progress) ?: return null
        val how = "Stars · $used frames" + (if (dropped > 0) " ($dropped shaky dropped)" else "") +
            " · 4 looks saved: Natural, Clear sky, Dramatic, Cinematic"
        return Shot(hero, false, how)
    }

    /** Develops the 4 looks from a filled stack; returns the Dramatic one. */
    private suspend fun developStars(stack: AstroStack, tag: String, progress: (String) -> Unit): Uri? {
        progress("Developing 4 star looks…")
        val uris = withContext(Dispatchers.Default) {
            val s = stack.result()
            stack.release()
            val list = AstroStyle.entries.mapNotNull { st ->
                val o = Astro.develop(s, st)
                val bytes = Stacker.encodeJpeg(o, 95)
                o.release()
                Store.saveJpeg(context, bytes, Store.newName("${tag}_${st.ordinal + 1}_${st.name}"))
            }
            s.release()
            list
        }
        return uris.getOrNull(AstroStyle.DRAMATIC.ordinal) ?: uris.firstOrNull()
    }

    /**
     * Develops night-sky photos taken in the phone's own Pro mode (which can expose up to 30 s).
     * One photo: developed as is. Several: stars aligned to the first shot, then averaged (less noise).
     */
    suspend fun developImported(uris: List<Uri>, progress: (String) -> Unit): Shot? {
        if (uris.isEmpty()) return null
        val stack = AstroStack(3600, alignStars = uris.size > 1)
        for ((i, u) in uris.withIndex()) {
            progress("Reading photo ${i + 1} of ${uris.size}…")
            withContext(Dispatchers.Default) {
                val bytes = context.contentResolver.openInputStream(u)?.use { it.readBytes() }
                if (bytes != null) {
                    val rot = runCatching {
                        androidx.exifinterface.media.ExifInterface(java.io.ByteArrayInputStream(bytes)).rotationDegrees
                    }.getOrDefault(0)
                    stack.add(Frame(bytes, rot))
                }
            }
        }
        if (stack.count == 0) return null
        val n = stack.count
        val hero = developStars(stack, "STARS_PRO", progress) ?: return null
        return Shot(hero, false, "Developed $n Pro-mode photo${if (n > 1) "s (sky aligned on stars, mountains kept sharp)" else ""} · 4 looks saved")
    }

    private suspend fun captureHdr(progress: (String) -> Unit, straighten: Float, tag: String): Uri? {
        val cam = camera ?: return null
        val frames = ArrayList<Frame>(3)
        val center = if (appliedIndex == Int.MIN_VALUE) evIndex else appliedIndex
        if (evStep > 0f && evMax > evMin) {
            val stops = listOf(0f, -2f, 2f)
            for ((i, s) in stops.withIndex()) {
                val idx = (center + (s / evStep).roundToInt()).coerceIn(evMin, evMax)
                progress("Bracket ${i + 1}/3 — hold still")
                runCatching { cam.cameraControl.setExposureCompensationIndex(idx).await() }
                delay(if (i == 0) 150 else 550)
                frames += captureFrame()
            }
            runCatching { cam.cameraControl.setExposureCompensationIndex(center) }
        } else {
            progress("Capturing…")
            frames += captureFrame()
        }
        progress("Fusing exposures…")
        val out = withContext(Dispatchers.Default) {
            val m = if (frames.size >= 2) Stacker.fuseHdr(frames, 3600)
            else Stacker.clarity(Stacker.decode(frames[0], 4000), 0.5, bgr = true)
            if (straighten != 0f) Editor.rotateCrop(m, -straighten.toDouble()) else m
        }
        return save(out, tag)
    }

    private suspend fun save(out: Mat, tag: String): Uri? = withContext(Dispatchers.Default) {
        if (!lookActive) {
            val bytes = Stacker.encodeJpeg(out, 97)
            out.release()
            return@withContext Store.saveJpeg(context, bytes, Store.newName(tag))
        }
        val orig = if (keepOriginal) Store.saveJpeg(context, Stacker.encodeJpeg(out, 95), Store.newName("${tag}_ORIG"), Store.ORIGINALS) else null
        val dev = LumenLook.apply(out, shotScene, look.k)
        val bytes = Stacker.encodeJpeg(dev, 97)
        dev.release()
        val uri = Store.saveJpeg(context, bytes, Store.newName(tag))
        if (uri != null && orig != null) Store.linkOriginal(context, uri, orig)
        uri
    }
}
