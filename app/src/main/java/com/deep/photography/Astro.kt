package com.deep.photography

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.asinh
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** The four star looks, from true-to-eye to movie poster. */
enum class AstroStyle(
    val label: String,
    val bg: Double,        // how much sky glow / light pollution to remove
    val k: Double,         // strength of the faint-star stretch
    val starGain: Double,  // extra star brightness
    val glow: Double,      // soft halo around stars
    val sky: Double,       // target brightness of the empty sky (lower = darker, more dramatic)
    val clarity: Double,
    val contrast: Float,
    val sat: Double,
    val tint: DoubleArray, // B, G, R multipliers
    val vignette: Double,
    val crop: Boolean,     // 2.39:1 widescreen crop for landscape shots
    val split: Boolean     // teal-shadow / warm-highlight grade
) {
    NATURAL("1 Natural", 0.45, 3.0, 1.3, 0.0, 0.20, 0.0, 0.08f, 1.0, doubleArrayOf(1.0, 1.0, 1.0), 0.0, false, false),
    CLEAR("2 Clear sky", 0.8, 8.0, 1.8, 0.15, 0.14, 0.12, 0.15f, 1.12, doubleArrayOf(1.06, 1.0, 0.95), 0.12, false, false),
    DRAMATIC("3 Dramatic", 0.9, 18.0, 2.4, 0.3, 0.11, 0.3, 0.28f, 1.3, doubleArrayOf(1.14, 1.0, 0.88), 0.3, false, false),
    CINEMATIC("4 Cinematic", 0.95, 24.0, 2.8, 0.55, 0.09, 0.3, 0.35f, 1.25, doubleArrayOf(1.0, 1.0, 1.0), 0.5, true, true)
}

/**
 * Accumulates long-exposure star frames: removes hot pixels from each frame, then keeps
 * a running sum and per-pixel maximum so the final average can drop the brightest sample
 * (kills plane / satellite trails and cosmic-ray hits).
 */
class AstroStack(private val maxEdge: Int) {
    private var sum: Mat? = null
    private var max: Mat? = null
    var count = 0
        private set

    fun add(f: Frame) {
        var m = Stacker.decode(f, maxEdge)
        val s = sum
        if (s != null && m.size() != s.size()) {
            val r = Mat()
            Imgproc.resize(m, r, s.size(), 0.0, 0.0, Imgproc.INTER_AREA)
            m.release()
            m = r
        }
        // Hot pixels: isolated single-pixel spikes far above their 3x3 median
        val med = Mat()
        Imgproc.medianBlur(m, med, 3)
        val d = Mat()
        Core.subtract(m, med, d)
        val ch = ArrayList<Mat>()
        Core.split(d, ch)
        val dm = Mat()
        Core.max(ch[0], ch[1], dm)
        Core.max(dm, ch[2], dm)
        val mask = Mat()
        Imgproc.threshold(dm, mask, 40.0, 255.0, Imgproc.THRESH_BINARY)
        med.copyTo(m, mask)
        med.release(); d.release(); dm.release(); mask.release(); ch.forEach { it.release() }

        val f32 = Mat()
        m.convertTo(f32, CvType.CV_32FC3)
        m.release()
        if (s == null) {
            sum = f32.clone()
            max = f32
        } else {
            val mx = max!!
            Core.add(s, f32, s)
            Core.max(mx, f32, mx)
            f32.release()
        }
        count++
    }

    /** Average in 0..1 (BGR, float). */
    fun result(): Mat {
        val s = sum ?: throw IllegalStateException("no frames")
        val out = Mat()
        val mx = max
        if (count >= 3 && mx != null) {
            Core.subtract(s, mx, out)
            out.convertTo(out, CvType.CV_32FC3, 1.0 / ((count - 1) * 255.0))
        } else {
            s.convertTo(out, CvType.CV_32FC3, 1.0 / (count * 255.0))
        }
        return out
    }

    fun release() {
        sum?.release()
        max?.release()
        sum = null
        max = null
    }
}

/** Star-field development: neutral dark sky, stretched faint stars, star boost, denoise, grade. */
object Astro {

    private fun pct(single: Mat, q: Double): Double {
        val small = Mat()
        val s = min(1.0, 800.0 / max(single.cols(), single.rows()))
        Imgproc.resize(single, small, Size(), s, s, Imgproc.INTER_NEAREST)
        val arr = FloatArray(small.total().toInt())
        small.get(0, 0, arr)
        small.release()
        arr.sort()
        return arr[((arr.size - 1) * q).toInt().coerceIn(0, arr.size - 1)].toDouble()
    }

    private fun gray(m: Mat): Mat {
        val g = Mat()
        Imgproc.cvtColor(m, g, Imgproc.COLOR_BGR2GRAY)
        return g
    }

    /** [stack] is the float 0..1 BGR average from [AstroStack]; it is not modified. Returns 8-bit BGR. */
    fun develop(stack: Mat, p: AstroStyle): Mat {
        // 1. Neutralise the sky colour and remove most of the sky glow (global, so no halos at the ridge)
        val ch = ArrayList<Mat>()
        Core.split(stack, ch)
        val lv = ch.map { pct(it, 0.30).coerceAtLeast(1e-4) }
        val mean = lv.average()
        for (i in 0 until 3) {
            val g = (mean / lv[i]).coerceIn(0.6, 1.6)
            ch[i].convertTo(ch[i], CvType.CV_32F, g, -mean * p.bg)
            Imgproc.threshold(ch[i], ch[i], 0.0, 0.0, Imgproc.THRESH_TOZERO)
        }
        val s1 = Mat()
        Core.merge(ch, s1)
        ch.forEach { it.release() }

        // 2. Star layer (top-hat keeps small bright points), noise floor removed
        val t = Mat()
        Imgproc.morphologyEx(s1, t, Imgproc.MORPH_TOPHAT, Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(7.0, 7.0)))
        val tch = ArrayList<Mat>()
        Core.split(t, tch)
        val tg = Mat()
        Core.max(tch[0], tch[1], tg)
        Core.max(tg, tch[2], tg)
        tch.forEach { it.release() }
        val mu = org.opencv.core.MatOfDouble()
        val sd = org.opencv.core.MatOfDouble()
        Core.meanStdDev(tg, mu, sd)
        val thr = mu.toArray()[0] + 2.5 * sd.toArray()[0]
        Core.subtract(t, Scalar(thr, thr, thr), t)
        Imgproc.threshold(t, t, 0.0, 0.0, Imgproc.THRESH_TOZERO)

        // 3. Boost stars, add glow
        val s2 = Mat()
        Core.addWeighted(s1, 1.0, t, p.starGain - 1.0, 0.0, s2)
        s1.release()
        if (p.glow > 0) {
            val g = Mat()
            Imgproc.GaussianBlur(t, g, Size(0.0, 0.0), 3.0)
            Core.addWeighted(s2, 1.0, g, p.glow, 0.0, s2)
            g.release()
        }
        t.release()

        // 4. Colour-preserving asinh stretch on luminance: faint stars come up, bright ones don't blow out
        var l = gray(s2)
        val white = pct(l, 0.999).coerceAtLeast(1e-3)
        Core.multiply(s2, Scalar(1 / white, 1 / white, 1 / white), s2)
        Core.multiply(l, Scalar(1 / white), l)
        val z = Mat()
        Core.multiply(l, Scalar(p.k), z)
        val z2 = z.mul(z)
        Core.add(z2, Scalar(1.0), z2)
        Core.sqrt(z2, z2)
        Core.add(z2, z, z2)
        Core.log(z2, z2)
        Core.multiply(z2, Scalar(1 / asinh(p.k)), z2)
        Core.add(l, Scalar(1e-4), l)
        val ratio = Mat()
        Core.divide(z2, l, ratio)
        z.release(); z2.release(); l.release()
        val r3 = Mat()
        Core.merge(listOf(ratio, ratio, ratio), r3)
        ratio.release()
        var out = s2.mul(r3)
        s2.release(); r3.release()

        // 5. Put the empty sky at the style's darkness
        l = gray(out)
        val med = pct(l, 0.5)
        l.release()
        val b0 = max((med - p.sky) / (1 - p.sky), 0.0)
        out.convertTo(out, CvType.CV_32FC3, 1 / (1 - b0), -b0 / (1 - b0))
        Imgproc.threshold(out, out, 0.0, 0.0, Imgproc.THRESH_TOZERO)
        Imgproc.threshold(out, out, 1.0, 1.0, Imgproc.THRESH_TRUNC)

        // 6. Denoise: colour noise strongly, sky luminance gently, stars untouched
        val ycc = Mat()
        Imgproc.cvtColor(out, ycc, Imgproc.COLOR_BGR2YCrCb)
        out.release()
        val yc = ArrayList<Mat>()
        Core.split(ycc, yc)
        Imgproc.GaussianBlur(yc[1], yc[1], Size(0.0, 0.0), 3.0)
        Imgproc.GaussianBlur(yc[2], yc[2], Size(0.0, 0.0), 3.0)
        val yb = Mat()
        Imgproc.GaussianBlur(yc[0], yb, Size(0.0, 0.0), 1.1)
        val sm = Mat()
        tg.convertTo(sm, CvType.CV_32F, 40.0 / white)
        tg.release()
        Imgproc.threshold(sm, sm, 1.0, 1.0, Imgproc.THRESH_TRUNC)
        Imgproc.GaussianBlur(sm, sm, Size(0.0, 0.0), 1.5)
        val dy = Mat()
        Core.subtract(yc[0], yb, dy)
        val dyk = dy.mul(sm)
        Core.add(yb, dyk, yc[0])
        yb.release(); sm.release(); dy.release(); dyk.release()
        Core.merge(yc, ycc)
        yc.forEach { it.release() }
        out = Mat()
        Imgproc.cvtColor(ycc, out, Imgproc.COLOR_YCrCb2BGR)
        ycc.release()

        var o8 = Mat()
        out.convertTo(o8, CvType.CV_8UC3, 255.0)
        out.release()

        // 7. Grade
        val lut = Editor.toneLut(EditParams(contrast = p.contrast))
        val toned = Mat()
        Core.LUT(o8, lut, toned)
        lut.release(); o8.release()
        o8 = toned
        if (p.clarity > 0) o8 = Stacker.clarity(o8, p.clarity, bgr = true)
        o8 = Stacker.saturate(o8, p.sat, bgr = true)
        Core.multiply(o8, Scalar(p.tint[0], p.tint[1], p.tint[2]), o8)
        if (p.split) o8 = splitTone(o8)
        if (p.vignette > 0) o8 = vignette(o8, p.vignette)
        if (p.crop && o8.cols() > o8.rows()) {
            val nh = (o8.cols() / 2.39).toInt()
            val y0 = (o8.rows() - nh) / 2
            val c = Mat(o8, Rect(0, y0, o8.cols(), nh)).clone()
            o8.release()
            o8 = c
        }
        return o8
    }

    /** Teal shadows, warm highlights: the classic film-poster grade. */
    private fun splitTone(bgr: Mat): Mat {
        fun lut(f: (Double) -> Double): Mat {
            val a = ByteArray(256)
            for (i in 0 until 256) {
                val x = i / 255.0
                a[i] = (f(x).coerceIn(0.0, 1.0) * 255).toInt().toByte()
            }
            val m = Mat(1, 256, CvType.CV_8UC1)
            m.put(0, 0, a)
            return m
        }
        fun shadow(x: Double) = (1 - x).pow(2) * min(4 * x, 1.0)
        val luts = listOf(
            lut { x -> x + 0.07 * shadow(x) - 0.04 * x * x },  // B
            lut { x -> x + 0.05 * shadow(x) },                   // G
            lut { x -> x - 0.02 * shadow(x) + 0.06 * x * x }     // R
        )
        val ch = ArrayList<Mat>()
        Core.split(bgr, ch)
        for (i in 0 until 3) {
            val o = Mat()
            Core.LUT(ch[i], luts[i], o)
            ch[i].release()
            ch[i] = o
            luts[i].release()
        }
        val out = Mat()
        Core.merge(ch, out)
        ch.forEach { it.release() }
        bgr.release()
        return out
    }

    private fun vignette(bgr: Mat, strength: Double): Mat {
        val w = 160
        val h = (160.0 * bgr.rows() / bgr.cols()).toInt().coerceAtLeast(2)
        val small = Mat(h, w, CvType.CV_8UC1)
        val a = ByteArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val dx = (x - w / 2.0) / (w / 2.0)
            val dy = (y - h / 2.0) / (h / 2.0)
            val r = ((dx * dx + dy * dy) / 2).coerceIn(0.0, 1.0)
            a[y * w + x] = ((1 - strength * r.pow(1.2)) * 255).toInt().coerceIn(0, 255).toByte()
        }
        small.put(0, 0, a)
        val mask = Mat()
        Imgproc.resize(small, mask, bgr.size(), 0.0, 0.0, Imgproc.INTER_LINEAR)
        small.release()
        val m3 = Mat()
        Core.merge(listOf(mask, mask, mask), m3)
        mask.release()
        val out = Mat()
        Core.multiply(bgr, m3, out, 1 / 255.0)
        m3.release()
        bgr.release()
        return out
    }
}
