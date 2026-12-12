package com.deep.photography

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PointF
import android.media.FaceDetector
import android.os.Build
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** What Smart thinks it is looking at. */
enum class Scene(val label: String, val icon: String) {
    NORMAL("Daylight", "☀"),
    SNOW("Snow / bright", "❄"),
    HIGH_CONTRAST("High contrast", "◐"),
    BACKLIT("Backlit", "🌄"),
    GOLDEN("Golden light", "🌅"),
    PEOPLE("People", "☺"),
    LOW_LIGHT("Low light", "🌙"),
    DARK("Very dark", "✦")
}

/** How Smart will take the picture when you press the shutter. */
enum class Plan(val label: String) { SINGLE("Photo"), HDR("HDR+ 3 frames"), NIGHT("Night stack") }

/** A face in normalised viewfinder coordinates (0..1). */
class FaceBox(val x: Float, val y: Float, val r: Float, val luma: Float)

class SceneStats(
    val mean: Float,
    val clipHigh: Float,
    val clipLow: Float,
    val snow: Float,
    val warmth: Float,
    val topMean: Float,
    val centerMean: Float,
    val motion: Float,
    val faces: List<FaceBox>
)

class Decision(
    val scene: Scene,
    val plan: Plan,
    val baseEv: Float,
    val awbDaylight: Boolean,
    val why: String,
    val frames: Int = 0
)

/**
 * Smart scene engine: reads the live viewfinder (brightness, clipping, colour, snow, sky/subject balance,
 * motion, faces) plus the sensor's own exposure data (real scene brightness), then decides
 * exposure bias, white balance and capture strategy (single / HDR+ / Night stack).
 */
object Smart {

    /** Rotation that makes the scene upright, from the phone's nominal orientation (0, 90, 180, -90). */
    private fun isSceneTop(x: Int, y: Int, w: Int, h: Int, nominal: Int): Boolean = when (nominal) {
        90 -> x < w / 3
        -90 -> x > w * 2 / 3
        180, -180 -> y > h * 2 / 3
        else -> y < h / 3
    }

    fun analyze(bmp: Bitmap, prevGray: ByteArray?, nominal: Int, faces: List<FaceBox>): Pair<SceneStats, ByteArray> {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val gray = ByteArray(px.size)
        var hi = 0
        var lo = 0
        var snow = 0
        var snowDen = 0
        var sum = 0L
        var sumR = 0L
        var sumB = 0L
        var top = 0L
        var topN = 0
        var cen = 0L
        var cenN = 0
        var diff = 0L
        for (i in px.indices) {
            val c = px[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val y = (r * 299 + g * 587 + b * 114) / 1000
            gray[i] = y.toByte()
            sum += y
            sumR += r
            sumB += b
            if (r >= 250 || g >= 250 || b >= 250) hi++
            if (y <= 6) lo++
            val x = i % w
            val row = i / w
            if (isSceneTop(x, row, w, h, nominal)) {
                top += y; topN++
            } else {
                // Snow: bright and colourless, below the sky band (so white overcast sky doesn't count)
                snowDen++
                val mx = max(r, max(g, b))
                val mn = min(r, min(g, b))
                if (y > 175 && mx > 0 && (mx - mn) * 100 / mx < 14) snow++
            }
            if (x in w / 3 until w * 2 / 3 && row in h / 3 until h * 2 / 3) {
                cen += y; cenN++
            }
            if (prevGray != null && prevGray.size == px.size) diff += abs(y - (prevGray[i].toInt() and 0xFF))
        }
        val n = px.size.coerceAtLeast(1).toFloat()
        val stats = SceneStats(
            mean = sum / n / 255f,
            clipHigh = hi / n,
            clipLow = lo / n,
            snow = if (snowDen > 0) snow.toFloat() / snowDen else 0f,
            warmth = (sumR - sumB) / n / 255f,
            topMean = if (topN > 0) top.toFloat() / topN / 255f else 0f,
            centerMean = if (cenN > 0) cen.toFloat() / cenN / 255f else 0f,
            motion = if (prevGray != null) diff / n / 255f else 0f,
            faces = faces
        )
        return stats to gray
    }

    /**
     * @param sceneEv true scene brightness (EV100) from the sensor's ISO / shutter / aperture, if known.
     * @param sunAlt sun altitude at the user's last known location, if known.
     * @param shake gyro magnitude (rad/s).
     */
    fun decide(s: SceneStats, sceneEv: Float?, sunAlt: Double?, shake: Float): Decision {
        val dark = sceneEv?.let { it < 1.5f } ?: (s.mean < 0.07f)
        val low = sceneEv?.let { it < 5f } ?: (s.mean < 0.17f)
        val subjectMoving = s.motion > 0.06f && shake < 0.15f
        val faceDark = s.faces.any { it.luma < s.mean * 0.75f }
        val backlit = s.topMean > 0.7f && s.centerMean < s.topMean * 0.45f
        val golden = s.warmth > 0.06f && (
            (sunAlt != null && sunAlt in -4.0..10.0) ||
                (sunAlt == null && sceneEv != null && sceneEv in 7f..12.5f && s.warmth > 0.12f)
            )
        return when {
            dark && subjectMoving -> Decision(Scene.DARK, Plan.SINGLE, 0f, false, "Moving subject, single shot (stacking would ghost)")
            dark -> Decision(Scene.DARK, Plan.NIGHT, 0f, false, "Stacking 8 frames; rest the phone on something", 8)
            low && subjectMoving -> Decision(Scene.LOW_LIGHT, Plan.SINGLE, 0f, false, "Moving subject, single shot")
            low -> Decision(Scene.LOW_LIGHT, Plan.NIGHT, 0f, false, "Stacking 6 frames for clean detail", 6)
            backlit -> Decision(Scene.BACKLIT, if (subjectMoving) Plan.SINGLE else Plan.HDR, if (s.faces.isNotEmpty()) 0.3f else 0f, false, "Bright sky behind the subject; fusing exposures")
            s.clipHigh > 0.025f && s.clipLow > 0.03f && !subjectMoving ->
                Decision(Scene.HIGH_CONTRAST, Plan.HDR, 0f, false, "Bright and dark areas both clipping; fusing exposures")
            s.faces.isNotEmpty() -> Decision(Scene.PEOPLE, Plan.SINGLE, if (faceDark) 0.3f else 0f, false, if (faceDark) "Lifting exposure for faces" else "Metering on faces")
            s.snow > 0.3f -> Decision(Scene.SNOW, Plan.SINGLE, 0.7f, false, "+0.7 EV so snow stays white, not grey")
            golden -> Decision(Scene.GOLDEN, Plan.SINGLE, -0.3f, true, "Keeping the warm glow (daylight WB, −0.3 EV)")
            else -> Decision(Scene.NORMAL, Plan.SINGLE, 0f, false, "Max-quality single shot")
        }
    }

    // ---------------------------------------------------------------- faces (on-device, offline)

    private var detector: FaceDetector? = null
    private const val FW = 240
    private const val FH = 320

    /** Finds up to 3 faces; returns them in un-rotated viewfinder coordinates (0..1). */
    fun faces(src: Bitmap, nominal: Int): List<FaceBox> {
        return try {
            val scaled = Bitmap.createScaledBitmap(src, FW, FH, true)
            val rot = when (nominal) { 90 -> 90; -90 -> -90; 180, -180 -> 180; else -> 0 }
            val upright = if (rot == 0) scaled else Bitmap.createBitmap(scaled, 0, 0, FW, FH, Matrix().apply { postRotate(rot.toFloat()) }, false)
            val bmp565 = upright.copy(Bitmap.Config.RGB_565, false)
            val uw = bmp565.width
            val uh = bmp565.height
            val det = detector?.takeIf { rot == 0 || rot == 180 } ?: FaceDetector(uw, uh, 3)
            if (rot == 0 || rot == 180) detector = det
            val found = arrayOfNulls<FaceDetector.Face>(3)
            val count = det.findFaces(bmp565, found)
            val out = ArrayList<FaceBox>()
            val pt = PointF()
            for (i in 0 until count) {
                val f = found[i] ?: continue
                if (f.confidence() < 0.4f) continue
                f.getMidPoint(pt)
                val luma = sampleLuma(bmp565, pt.x.toInt(), pt.y.toInt(), (f.eyesDistance() * 0.8f).toInt())
                // map back from upright coords (uw x uh) to the original FW x FH frame
                val (ox, oy) = when (rot) {
                    90 -> pt.y to (FH - 1 - pt.x)
                    -90 -> (FW - 1 - pt.y) to pt.x
                    180 -> (FW - 1 - pt.x) to (FH - 1 - pt.y)
                    else -> pt.x to pt.y
                }
                out += FaceBox(ox / FW, oy / FH, f.eyesDistance() * 1.4f / FW, luma)
            }
            if (scaled !== src) scaled.recycle()
            if (upright !== scaled) upright.recycle()
            bmp565.recycle()
            out
        } catch (e: Throwable) {
            emptyList()
        }
    }

    private fun sampleLuma(b: Bitmap, cx: Int, cy: Int, r: Int): Float {
        var s = 0L
        var n = 0
        val rr = r.coerceAtLeast(2)
        var y = cy - rr
        while (y <= cy + rr) {
            var x = cx - rr
            while (x <= cx + rr) {
                if (x in 0 until b.width && y in 0 until b.height) {
                    val c = b.getPixel(x, y)
                    s += (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
                    n++
                }
                x += 2
            }
            y += 2
        }
        return if (n == 0) 0.5f else s / n.toFloat() / 255f
    }
}

/** Phone-specific knowledge. */
object Device {
    private val model: String = Build.MODEL ?: ""
    private val maker: String = Build.MANUFACTURER ?: ""
    val isOnePlus = maker.equals("OnePlus", ignoreCase = true)
    val isNordCe4 = isOnePlus && (model == "CPH2613" || (model.contains("CE4", true) && !model.contains("Lite", true)))

    /** Phones with no telephoto lens: zoom beyond 1x is a crop of the main sensor. */
    val zoomIsCrop = isOnePlus

    val nordCe4Tips = listOf(
        "Your best camera is the 50MP Sony LYT-600 main camera with OIS. Lumen shoots it at 12.5MP by default: 4 pixels are binned into 1, giving cleaner shots and more dynamic range.",
        "MAX MP gives the full 50MP. Use it in bright daylight for landscapes you'll crop or print, not in low light (noisier). If the phone won't give 50MP to apps, Lumen says so and falls back.",
        "2x is a crop, not a separate lens. For distant peaks, shoot 1x with MAX MP and crop later for the most detail.",
        "The ultra-wide is 8MP, fixed focus. Keep it for big vistas in good light; it's soft at the edges and noisy at night. It only shows as 0.6x if OnePlus exposes it to apps.",
        "OIS steadies each frame, so handheld Night works. For stars, still rest the phone on something.",
        "OnePlus's own camera app has its own night mode. For a once-in-a-trip star shot, take it in both and keep the better one."
    )
}
