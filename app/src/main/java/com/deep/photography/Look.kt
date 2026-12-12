package com.deep.photography

import android.content.Context
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.io.ByteArrayInputStream
import kotlin.math.max
import kotlin.math.roundToInt

enum class LookStyle(val label: String, val k: Float) {
    VIVID("Look: Vivid", 1f),
    NATURAL("Look: Natural", 0.55f),
    OFF("Look: Off", 0f)
}

/**
 * The "development" step that a stock camera app does and a raw sensor JPEG lacks:
 * adaptive tone mapping (lift shadows, roll off highlights), local contrast, vibrance,
 * a scene-aware colour grade and output sharpening. Strength scales with [LookStyle.k].
 */
object LumenLook {

    private class Stats(val p02: Double, val p50: Double, val p98: Double)

    private fun stats(bgr: Mat): Stats {
        val small = Mat()
        val s = 512.0 / max(bgr.cols(), bgr.rows())
        Imgproc.resize(bgr, small, Size(), s, s, Imgproc.INTER_AREA)
        val g = Mat()
        Imgproc.cvtColor(small, g, Imgproc.COLOR_BGR2GRAY)
        small.release()
        val px = ByteArray(g.total().toInt())
        g.get(0, 0, px)
        g.release()
        val hist = IntArray(256)
        for (b in px) hist[b.toInt() and 0xFF]++
        fun pctl(q: Double): Double {
            val target = (px.size * q).toLong()
            var acc = 0L
            for (i in 0 until 256) {
                acc += hist[i]
                if (acc >= target) return i / 255.0
            }
            return 1.0
        }
        return Stats(pctl(0.02), pctl(0.5), pctl(0.98))
    }

    /** Takes ownership of [input] (releases it) and returns the developed image. BGR in, BGR out. */
    fun apply(input: Mat, scene: Scene, k: Float): Mat {
        if (k <= 0f) return input
        val st = stats(input)
        val night = scene == Scene.LOW_LIGHT || scene == Scene.DARK
        val shadows = (((0.40 - st.p50).coerceIn(0.0, 0.3) * 1.3 + 0.12) * (if (night) 0.7 else 1.0)).toFloat()
        val highlights = if (st.p98 > 0.97) -0.45f else -0.2f
        val exposure = when {
            scene == Scene.SNOW && st.p50 < 0.6 -> 0.15f
            !night && st.p50 < 0.25 -> ((0.25 - st.p50) * 1.5).coerceAtMost(0.35).toFloat()
            else -> 0f
        }
        val contrast = when (scene) {
            Scene.SNOW -> 0.08f
            Scene.PEOPLE -> 0.1f
            Scene.HIGH_CONTRAST, Scene.BACKLIT -> 0.05f
            Scene.LOW_LIGHT, Scene.DARK -> 0.12f
            else -> 0.22f
        }
        val clarity = when (scene) {
            Scene.SNOW -> 0.3f
            Scene.HIGH_CONTRAST, Scene.BACKLIT -> 0.35f
            Scene.GOLDEN -> 0.28f
            Scene.PEOPLE -> 0.1f
            Scene.LOW_LIGHT -> 0.18f
            Scene.DARK -> 0.12f
            Scene.NORMAL -> 0.38f
        }
        val vibrance = when (scene) {
            Scene.SNOW -> 0.25f
            Scene.PEOPLE -> 0.15f
            Scene.LOW_LIGHT, Scene.DARK -> 0.2f
            Scene.HIGH_CONTRAST, Scene.BACKLIT -> 0.3f
            else -> 0.35f
        }
        val warmth = when (scene) {
            Scene.GOLDEN -> 0.12f
            Scene.PEOPLE -> 0.04f
            Scene.SNOW -> -0.04f
            Scene.LOW_LIGHT, Scene.DARK -> -0.03f
            else -> 0.02f
        }
        val sharpen = when (scene) {
            Scene.PEOPLE -> 0.12
            Scene.DARK -> 0.08
            Scene.LOW_LIGHT -> 0.15
            else -> 0.35
        }

        // 1. tone curve (same per channel, so colours keep their balance)
        val lut = Editor.toneLut(
            EditParams(
                exposure = exposure * k, contrast = contrast * k, highlights = highlights * k, shadows = shadows * k,
                blackPoint = (minOf(st.p02 * 0.85, 0.06) * k).toFloat()
            )
        )
        var m = Mat()
        Core.LUT(input, lut, m)
        lut.release()
        input.release()

        // 2. grade
        val w = warmth * k
        if (w != 0f) Core.multiply(m, Scalar(1.0 - 0.22 * w, 1.0, 1.0 + 0.22 * w), m)

        // 3. vibrance: boosts muted colours most; leaves snow, skin and already-vivid colours mostly alone
        m = vibrance(m, vibrance * k)

        // 4. local contrast / dehaze
        m = Stacker.clarity(m, (clarity * k).toDouble(), bgr = true)

        // 5. output sharpening
        if (sharpen * k > 0.02) m = Stacker.sharpen(m, sharpen * k)
        return m
    }

    private fun vibrance(bgr: Mat, amount: Float): Mat {
        if (amount < 0.01f) return bgr
        val hsv = Mat()
        Imgproc.cvtColor(bgr, hsv, Imgproc.COLOR_BGR2HSV)
        bgr.release()
        val ch = ArrayList<Mat>()
        Core.split(hsv, ch)
        val arr = ByteArray(256)
        for (i in 0 until 256) {
            val s = i / 255.0
            val v = s + amount * 1.6 * s * (1 - s)
            arr[i] = (v.coerceIn(0.0, 1.0) * 255).roundToInt().toByte()
        }
        val lut = Mat(1, 256, CvType.CV_8UC1)
        lut.put(0, 0, arr)
        val s2 = Mat()
        Core.LUT(ch[1], lut, s2)
        lut.release()
        ch[1].release()
        ch[1] = s2
        Core.merge(ch, hsv)
        ch.forEach { it.release() }
        val out = Mat()
        Imgproc.cvtColor(hsv, out, Imgproc.COLOR_HSV2BGR)
        hsv.release()
        return out
    }

    /** Loads a camera JPEG upright (EXIF applied) at full resolution, optionally levelled. BGR. */
    fun load(ctx: Context, uri: Uri, straighten: Float): Mat? {
        val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
        val rotation = runCatching { ExifInterface(ByteArrayInputStream(bytes)).rotationDegrees }.getOrDefault(0)
        val decoded = Imgcodecs.imdecode(MatOfByte(*bytes), Imgcodecs.IMREAD_COLOR or Imgcodecs.IMREAD_IGNORE_ORIENTATION)
        if (decoded.empty()) return null
        val upright = Stacker.rotate(decoded, rotation)
        return if (straighten != 0f) Editor.rotateCrop(upright, -straighten.toDouble()) else upright
    }
}
