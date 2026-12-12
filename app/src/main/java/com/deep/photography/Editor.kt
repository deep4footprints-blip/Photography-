package com.deep.photography

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import org.opencv.core.MatOfByte
import org.opencv.imgcodecs.Imgcodecs
import java.io.ByteArrayInputStream
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** Sliders run -1..1 (clarity 0..1, rotate in degrees). */
data class EditParams(
    val exposure: Float = 0f,
    val contrast: Float = 0f,
    val highlights: Float = 0f,
    val shadows: Float = 0f,
    val warmth: Float = 0f,
    val tint: Float = 0f,
    val saturation: Float = 0f,
    val clarity: Float = 0f,
    val mono: Boolean = false,
    val straighten: Boolean = false,
    val rotate: Float = 0f,
    val blackPoint: Float = 0f
)

object Looks {
    val all: List<Pair<String, EditParams>> = listOf(
        "Natural" to EditParams(),
        "Himalayan Clear" to EditParams(contrast = 0.25f, highlights = -0.3f, shadows = 0.15f, clarity = 0.45f, saturation = 0.15f, warmth = -0.05f),
        "Golden" to EditParams(warmth = 0.35f, saturation = 0.15f, contrast = 0.15f, shadows = 0.2f, highlights = -0.15f),
        "Alpenglow" to EditParams(warmth = 0.25f, tint = 0.18f, saturation = 0.2f, highlights = -0.25f, contrast = 0.1f),
        "Snow Bright" to EditParams(exposure = 0.35f, highlights = -0.45f, warmth = -0.1f, clarity = 0.2f, saturation = 0.05f),
        "Blue Hour" to EditParams(warmth = -0.3f, tint = 0.05f, contrast = 0.2f, shadows = 0.1f, saturation = 0.1f),
        "Moody" to EditParams(exposure = -0.15f, contrast = 0.35f, saturation = -0.35f, shadows = -0.1f, clarity = 0.25f),
        "Mono" to EditParams(mono = true, contrast = 0.3f, clarity = 0.35f)
    )
}

/** Non-destructive editor pipeline on RGB mats (originals are never overwritten). */
object Editor {

    fun bitmapToRgb(b: Bitmap): Mat {
        val rgba = Mat()
        Utils.bitmapToMat(b, rgba)
        val rgb = Mat()
        Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
        rgba.release()
        return rgb
    }

    fun rgbToBitmap(m: Mat): Bitmap {
        val rgba = Mat()
        Imgproc.cvtColor(m, rgba, Imgproc.COLOR_RGB2RGBA)
        val b = Bitmap.createBitmap(m.cols(), m.rows(), Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(rgba, b)
        rgba.release()
        return b
    }

    fun render(src: Mat, p: EditParams, roll: Float): Mat {
        var m = src.clone()
        // Straighten: the phone was rotated clockwise by `roll`, so the scene is tilted the other way.
        val angle = (if (p.straighten) -roll else 0f) + p.rotate
        if (abs(angle) > 0.05f) m = rotateCrop(m, angle.toDouble())

        val lut = toneLut(p)
        val toned = Mat()
        Core.LUT(m, lut, toned)
        lut.release()
        m.release()
        m = toned

        if (p.warmth != 0f || p.tint != 0f) {
            Core.multiply(
                m,
                Scalar(1.0 + 0.22 * p.warmth, 1.0 - 0.16 * p.tint, 1.0 - 0.22 * p.warmth),
                m
            )
        }
        if (p.mono) {
            val g = Mat()
            Imgproc.cvtColor(m, g, Imgproc.COLOR_RGB2GRAY)
            Imgproc.cvtColor(g, m, Imgproc.COLOR_GRAY2RGB)
            g.release()
        } else if (p.saturation != 0f) {
            m = Stacker.saturate(m, 1.0 + p.saturation, bgr = false)
        }
        if (p.clarity > 0.01f) m = Stacker.clarity(m, p.clarity.toDouble(), bgr = false)
        return m
    }

    private val keepTags = listOf(
        ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_FLASH, ExifInterface.TAG_EXPOSURE_BIAS_VALUE
    )

    /**
     * Levels a just-taken JPEG in place (full resolution): rotates by the tilt measured at capture and
     * crops the corners. Keeps the main EXIF data.
     */
    fun straightenFile(ctx: Context, uri: Uri, roll: Float): Boolean = try {
        val r = ctx.contentResolver
        val bytes = r.openInputStream(uri)?.use { it.readBytes() } ?: throw IllegalStateException("unreadable")
        val oldExif = ExifInterface(ByteArrayInputStream(bytes))
        val saved = keepTags.mapNotNull { t -> oldExif.getAttribute(t)?.let { t to it } }
        val decoded = Imgcodecs.imdecode(MatOfByte(*bytes), Imgcodecs.IMREAD_COLOR or Imgcodecs.IMREAD_IGNORE_ORIENTATION)
        if (decoded.empty()) throw IllegalStateException("decode failed")
        val upright = Stacker.rotate(decoded, oldExif.rotationDegrees)
        val level = rotateCrop(upright, -roll.toDouble())
        val out = Stacker.encodeJpeg(level, 96)
        level.release()
        r.openOutputStream(uri, "wt")?.use { it.write(out) } ?: throw IllegalStateException("unwritable")
        runCatching {
            r.openFileDescriptor(uri, "rw")?.use { pfd ->
                val ex = ExifInterface(pfd.fileDescriptor)
                saved.forEach { (t, v) -> ex.setAttribute(t, v) }
                ex.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                ex.saveAttributes()
            }
        }
        true
    } catch (e: Throwable) {
        false
    }

    /** Copies the main camera EXIF (date, model, exposure…) from one photo to another. */
    fun copyExif(ctx: Context, from: Uri, to: Uri) {
        runCatching {
            val r = ctx.contentResolver
            val saved = r.openInputStream(from)?.use { s ->
                val ex = ExifInterface(s)
                keepTags.mapNotNull { t -> ex.getAttribute(t)?.let { t to it } }
            } ?: return
            r.openFileDescriptor(to, "rw")?.use { pfd ->
                val ex = ExifInterface(pfd.fileDescriptor)
                saved.forEach { (t, v) -> ex.setAttribute(t, v) }
                ex.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
                ex.saveAttributes()
            }
        }
    }

    /** Rotates and scales up just enough that no empty corners show. */
    fun rotateCrop(m: Mat, angleDeg: Double): Mat {
        val w = m.cols().toDouble()
        val h = m.rows().toDouble()
        val a = Math.toRadians(abs(angleDeg))
        val k = max((w * cos(a) + h * sin(a)) / w, (w * sin(a) + h * cos(a)) / h)
        val rot = Imgproc.getRotationMatrix2D(Point(w / 2, h / 2), angleDeg, k)
        val out = Mat()
        Imgproc.warpAffine(m, out, rot, m.size(), Imgproc.INTER_LINEAR, Core.BORDER_REFLECT)
        rot.release()
        m.release()
        return out
    }

    fun toneLut(p: EditParams): Mat {
        val arr = ByteArray(256)
        val gamma = 2.0.pow(-p.exposure.toDouble())
        for (i in 0 until 256) {
            var x = i / 255.0
            if (p.blackPoint > 0f) x = ((x - p.blackPoint) / (1 - p.blackPoint)).coerceIn(0.0, 1.0)
            x = x.pow(gamma)
            x += p.shadows * x * (1 - x) * (1 - x) * 1.6
            x += p.highlights * x * x * (1 - x) * 1.6
            x = x.coerceIn(0.0, 1.0)
            val s = x * x * (3 - 2 * x)
            x += p.contrast * (s - x)
            arr[i] = (x.coerceIn(0.0, 1.0) * 255).roundToInt().toByte()
        }
        val lut = Mat(1, 256, CvType.CV_8UC1)
        lut.put(0, 0, arr)
        return lut
    }

    /** One-tap fix based on this photo's own histogram. */
    fun auto(rgb: Mat): EditParams {
        val g = Mat()
        Imgproc.cvtColor(rgb, g, Imgproc.COLOR_RGB2GRAY)
        val px = ByteArray((g.total()).toInt())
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
        val p2 = pctl(0.02)
        val med = pctl(0.5).coerceIn(0.03, 0.97)
        val p98 = pctl(0.98)
        val exposure = (-log2(ln(0.45) / ln(med))).coerceIn(-0.8, 0.8) * 0.8
        return EditParams(
            exposure = exposure.toFloat(),
            highlights = if (p98 > 0.97) -0.35f else -0.1f,
            shadows = if (p2 < 0.03) 0.25f else 0.1f,
            contrast = if (p98 - p2 < 0.6) 0.3f else 0.12f,
            clarity = 0.3f,
            saturation = 0.12f
        )
    }
}
