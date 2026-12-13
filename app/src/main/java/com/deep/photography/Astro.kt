package com.deep.photography

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** The four star looks, from true-to-eye to movie poster. */
enum class AstroStyle(
    val label: String,
    val clip: Double,      // how hard the sky-glow pedestal is clipped (×2.8 MAD below the sky median)
    val sky: Double,       // target brightness of the empty sky after stretching (lower = darker, more dramatic)
    val starGain: Double,  // extra star brightness
    val glow: Double,      // soft halo around stars
    val clarity: Double,
    val contrast: Float,
    val sat: Double,
    val tint: DoubleArray, // B, G, R multipliers
    val vignette: Double,
    val crop: Boolean,     // 2.39:1 widescreen crop for landscape shots
    val split: Boolean     // teal-shadow / warm-highlight grade
) {
    NATURAL("1 Natural", 0.7, 0.22, 1.3, 0.0, 0.0, 0.08f, 1.05, doubleArrayOf(1.0, 1.0, 1.0), 0.0, false, false),
    CLEAR("2 Clear sky", 0.9, 0.17, 1.7, 0.15, 0.12, 0.15f, 1.15, doubleArrayOf(1.06, 1.0, 0.95), 0.12, false, false),
    DRAMATIC("3 Dramatic", 1.0, 0.12, 2.2, 0.3, 0.3, 0.28f, 1.3, doubleArrayOf(1.14, 1.0, 0.88), 0.3, false, false),
    CINEMATIC("4 Cinematic", 1.1, 0.10, 2.5, 0.5, 0.3, 0.35f, 1.25, doubleArrayOf(1.0, 1.0, 1.0), 0.5, true, true)
}

/**
 * Accumulates long-exposure star frames: removes hot pixels from each frame, then keeps
 * a running sum and per-pixel maximum so the final average can drop the brightest sample
 * (kills plane / satellite trails and cosmic-ray hits).
 */
class AstroStack(private val maxEdge: Int, private val alignStars: Boolean = false) {
    private var refSky: Mat? = null
    private var window: Mat? = null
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
        if (alignStars) m = alignToFirst(m)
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

    /** Separate shots taken minutes apart: shift each so its stars sit on the first shot's stars (sky = top 55%). */
    private fun alignToFirst(m: Mat): Mat {
        val g = Mat()
        Imgproc.cvtColor(m, g, Imgproc.COLOR_BGR2GRAY)
        val top = Mat(g, Rect(0, 0, g.cols(), (g.rows() * 0.55).toInt()))
        val small = Mat()
        Imgproc.resize(top, small, Size(), 0.5, 0.5, Imgproc.INTER_AREA)
        g.release()
        val f = Mat()
        small.convertTo(f, CvType.CV_32F)
        small.release()
        val ref = refSky
        if (ref == null) {
            refSky = f
            val w = Mat()
            Imgproc.createHanningWindow(w, f.size(), CvType.CV_32F)
            window = w
            return m
        }
        val shift = Imgproc.phaseCorrelate(ref, f, window ?: Mat())
        f.release()
        val dx = -shift.x * 2
        val dy = -shift.y * 2
        if (kotlin.math.abs(dx) < 0.5 && kotlin.math.abs(dy) < 0.5) return m
        if (kotlin.math.abs(dx) > 150 || kotlin.math.abs(dy) > 150) return m
        val t = Mat(2, 3, CvType.CV_64F)
        t.put(0, 0, 1.0, 0.0, dx, 0.0, 1.0, dy)
        val out = Mat()
        Imgproc.warpAffine(m, out, t, m.size(), Imgproc.INTER_LINEAR, org.opencv.core.Core.BORDER_REPLICATE)
        t.release()
        m.release()
        return out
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
        refSky?.release()
        window?.release()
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

    /**
     * [stack] is the float 0..1 BGR image (stacked or a single Pro-mode shot); it is not modified. Returns 8-bit BGR.
     * Auto-stretch measures the sky with median + MAD (robust to street lamps and bright stars), clips the
     * sky-glow pedestal, then uses a midtones transfer function to put the sky at the style's target brightness:
     * it brightens a dark sky and darkens a bright one.
     */
    fun develop(stack: Mat, p: AstroStyle): Mat {
        // 1. Robust sky statistics on unsaturated pixels
        val l0 = gray(stack)
        val ls = sampleFloats(l0).filter { it < 0.9f }.toFloatArray()
        l0.release()
        ls.sort()
        val med = if (ls.isEmpty()) 0.05 else ls[ls.size / 2].toDouble()
        val dev = FloatArray(ls.size) { kotlin.math.abs(ls[it] - med.toFloat()) }
        dev.sort()
        val mad = (if (dev.isEmpty()) 0.01 else dev[dev.size / 2].toDouble()) * 1.4826 + 1e-4

        // 2. Neutral sky colour: equalise channel medians of background-level pixels
        val ch = ArrayList<Mat>()
        Core.split(stack, ch)
        // Only background-level pixels (sky glow), so snow, lamps and stars don't tint the correction
        val lAll = gray(stack)
        val lSample = sampleFloats(lAll)
        lAll.release()
        val chMed = ch.map { c ->
            val v = sampleFloats(c)
            val bg = ArrayList<Float>()
            for (i in v.indices) if (kotlin.math.abs(lSample[i] - med) < mad) bg += v[i]
            val arr = if (bg.size > 100) bg.toFloatArray() else v
            arr.sort()
            arr[arr.size / 2].toDouble().coerceAtLeast(1e-4)
        }
        val avg = chMed.average()
        val c0 = max(med - 2.8 * mad * p.clip, 0.0)
        for (i in 0 until 3) {
            val g = (avg / chMed[i]).coerceIn(0.6, 1.6)
            // x = (S*g - c0) / (1 - c0), clipped at 0
            ch[i].convertTo(ch[i], CvType.CV_32F, g / (1 - c0), -c0 / (1 - c0))
            Imgproc.threshold(ch[i], ch[i], 0.0, 0.0, Imgproc.THRESH_TOZERO)
        }
        val x = Mat()
        Core.merge(ch, x)
        ch.forEach { it.release() }

        // 3. Colour-preserving midtones stretch: sky median -> style target
        val l1 = gray(x)
        val m1 = max((med - c0) / (1 - c0), 1e-4)
        val t = p.sky
        val mb = m1 * (1 - t) / (m1 - 2 * t * m1 + t)
        val lc = Mat()
        Imgproc.threshold(l1, lc, 1.0, 1.0, Imgproc.THRESH_TRUNC)
        // MTF(x) = (mb-1)x / ((2mb-1)x - mb)
        val num = Mat()
        Core.multiply(lc, Scalar(mb - 1), num)
        val den = Mat()
        lc.convertTo(den, CvType.CV_32F, 2 * mb - 1, -mb)
        val ls2 = Mat()
        Core.divide(num, den, ls2)
        num.release(); den.release(); lc.release()
        Core.add(l1, Scalar(1e-5), l1)
        val ratio = Mat()
        Core.divide(ls2, l1, ratio)
        ls2.release(); l1.release()
        val r3 = Mat()
        Core.merge(listOf(ratio, ratio, ratio), r3)
        ratio.release()
        var out = x.mul(r3)
        x.release(); r3.release()
        Imgproc.threshold(out, out, 1.0, 1.0, Imgproc.THRESH_TRUNC)

        // 4. Star layer on the stretched image: boost + glow
        val lo = gray(out)
        val tg = Mat()
        Imgproc.morphologyEx(lo, tg, Imgproc.MORPH_TOPHAT, Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(7.0, 7.0)))
        lo.release()
        val mu = MatOfDouble()
        val sd = MatOfDouble()
        Core.meanStdDev(tg, mu, sd)
        val thr = mu.toArray()[0] + 2.5 * sd.toArray()[0]
        Core.subtract(tg, Scalar(thr), tg)
        Imgproc.threshold(tg, tg, 0.0, 0.0, Imgproc.THRESH_TOZERO)
        val add = Mat()
        tg.convertTo(add, CvType.CV_32F, p.starGain - 1.0)
        if (p.glow > 0) {
            val g = Mat()
            Imgproc.GaussianBlur(tg, g, Size(0.0, 0.0), 3.0)
            Core.addWeighted(add, 1.0, g, p.glow, 0.0, add)
            g.release()
        }
        val add3 = Mat()
        Core.merge(listOf(add, add, add), add3)
        add.release()
        Core.add(out, add3, out)
        add3.release()
        Imgproc.threshold(out, out, 1.0, 1.0, Imgproc.THRESH_TRUNC)

        // 5. Denoise: colour noise strongly, sky luminance gently, stars untouched
        val ycc = Mat()
        Imgproc.cvtColor(out, ycc, Imgproc.COLOR_BGR2YCrCb)
        out.release()
        val yc = ArrayList<Mat>()
        Core.split(ycc, yc)
        Imgproc.GaussianBlur(yc[1], yc[1], Size(0.0, 0.0), 3.5)
        Imgproc.GaussianBlur(yc[2], yc[2], Size(0.0, 0.0), 3.5)
        val yb = Mat()
        Imgproc.GaussianBlur(yc[0], yb, Size(0.0, 0.0), 1.2)
        val sm = Mat()
        tg.convertTo(sm, CvType.CV_32F, 25.0)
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

        // 6. Grade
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

    private fun sampleFloats(single: Mat): FloatArray {
        val small = Mat()
        val s = min(1.0, 800.0 / max(single.cols(), single.rows()))
        Imgproc.resize(single, small, Size(), s, s, Imgproc.INTER_NEAREST)
        val arr = FloatArray(small.total().toInt())
        small.get(0, 0, arr)
        small.release()
        return arr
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
