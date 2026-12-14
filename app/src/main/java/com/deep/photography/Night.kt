package com.deep.photography

import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/* ------------------------------------------------------------------------------------------------
 * Night-sky processing, ported 1:1 from the Python pipeline that was tuned on the Kalpa test shots:
 *   1. two-zone stack: sky frames aligned on the stars (rotation + drift), land frames left as shot
 *   2. trimmed mean (drop each pixel's brightest sample → satellites, planes, hot pixels vanish)
 *   3. horizon found from the stack itself (texture below the ridge, smooth star field above)
 *   4. develop: sky-glow pedestal clip + midtone stretch, half-strength colour neutralisation,
 *      star boost, luminance NR that protects stars, chroma NR, look grading
 *   5. optional people layer: torch-lit short frames blended in with a "lit-by-torch" mask
 * ---------------------------------------------------------------------------------------------- */

object Cv {
    fun gray(src: Mat): Mat = Mat().also { Imgproc.cvtColor(src, it, Imgproc.COLOR_BGR2GRAY) }

    fun resized(src: Mat, w: Int, h: Int, interp: Int = Imgproc.INTER_AREA): Mat =
        Mat().also { Imgproc.resize(src, it, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, interp) }

    fun small(src: Mat, edge: Int = 800): Mat {
        val s = min(1.0, edge.toDouble() / max(src.cols(), src.rows()))
        return resized(src, max(1, (src.cols() * s).roundToInt()), max(1, (src.rows() * s).roundToInt()), Imgproc.INTER_NEAREST)
    }

    fun floats(m: Mat): FloatArray {
        val c = if (m.isContinuous) m else m.clone()
        val a = FloatArray((c.total() * c.channels()).toInt())
        c.get(0, 0, a)
        if (c !== m) c.release()
        return a
    }

    fun ellipse(n: Int): Mat = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(n.toDouble(), n.toDouble()))

    fun median(a: FloatArray): Float {
        if (a.isEmpty()) return 0f
        val c = a.copyOf(); c.sort(); return c[c.size / 2]
    }

    fun percentile(a: FloatArray, p: Double): Float {
        if (a.isEmpty()) return 0f
        val c = a.copyOf(); c.sort(); return c[((c.size - 1) * p).roundToInt().coerceIn(0, c.size - 1)]
    }

    /** Running median filter over a 1-D profile. */
    fun medFilt(a: FloatArray, win: Int): FloatArray {
        val out = FloatArray(a.size)
        for (i in a.indices) {
            val s = a.copyOfRange(max(0, i - win), min(a.size, i + win + 1)); s.sort(); out[i] = s[s.size / 2]
        }
        return out
    }

    /** Resample a per-column profile of length a.size onto n columns (pixel-centre aligned). */
    fun resample(a: FloatArray, n: Int): FloatArray {
        val m = a.size
        return FloatArray(n) { i ->
            val x = ((i + 0.5) * m / n - 0.5).coerceIn(0.0, (m - 1).toDouble())
            val i0 = x.toInt(); val i1 = min(m - 1, i0 + 1); val f = (x - i0).toFloat()
            a[i0] * (1 - f) + a[i1] * f
        }
    }

    fun merge3(m: Mat): Mat = Mat().also { Core.merge(listOf(m, m, m), it) }

    fun clip01(m: Mat) {
        Imgproc.threshold(m, m, 0.0, 0.0, Imgproc.THRESH_TOZERO)
        Imgproc.threshold(m, m, 1.0, 1.0, Imgproc.THRESH_TRUNC)
    }

    fun release(vararg ms: Mat?) = ms.forEach { it?.release() }
}

/** Finds the sky/land boundary (horizon row per column) from the as-shot mean of the stack. */
object Horizon {
    /** g8: 8-bit grey mean image. Returns horizon row for every column of g8. */
    fun rows(g8full: Mat): FloatArray {
        // tuned on ~1660 px wide frames: work at that scale, return rows for the full width
        if (g8full.cols() > 1800) {
            val sc = 1660.0 / g8full.cols()
            val sm = Cv.resized(g8full, 1660, max(16, (g8full.rows() * sc).roundToInt()))
            val r = rows(sm); sm.release()
            return Cv.resample(r, g8full.cols()).map { (it / sc).toFloat() }.toFloatArray()
        }
        val g8 = g8full
        val h = g8.rows(); val w = g8.cols()
        val med5 = Mat(); Imgproc.medianBlur(g8, med5, 5)
        // coarse: where texture (ridges, trees, houses) starts, at 1/4 scale
        val w4 = max(16, w / 4); val h4 = max(16, h / 4)
        val q = Cv.resized(med5, w4, h4); Imgproc.medianBlur(q, q, 5)
        val qf = Mat(); q.convertTo(qf, CvType.CV_32F)
        val b1 = Mat(); val b2 = Mat()
        Imgproc.GaussianBlur(qf, b1, Size(0.0, 0.0), 1.5)
        Imgproc.GaussianBlur(qf, b2, Size(0.0, 0.0), 6.0)
        val dog = Mat(); Core.absdiff(b1, b2, dog)
        val e = Mat(); Imgproc.GaussianBlur(dog, e, Size(0.0, 0.0), 4.0)
        val ea = Cv.floats(e)
        Cv.release(q, qf, b1, b2, dog, e)
        val topRows = max(1, (h4 * 0.15).toInt())
        val skyRef = Cv.percentile(ea.copyOfRange(0, topRows * w4), 0.9)
        val thr = max(skyRef * 2.5f, Cv.percentile(ea, 0.6) * 0.5f)
        val run = 8
        var hor = FloatArray(w4) { x ->
            var r = 0; var found = h4.toFloat()
            for (y in 0 until h4) {
                if (ea[y * w4 + x] > thr) { r++; if (r == run) { found = (y - run + 1).toFloat(); break } } else r = 0
            }
            found
        }
        val wide = Cv.medFilt(hor, max(3, (w4 * 0.06).toInt()))
        hor = FloatArray(w4) { if (abs(hor[it] - wide[it]) > h4 * 0.05f) wide[it] else hor[it] }
        hor = Cv.medFilt(hor, max(2, (w4 * 0.015).toInt()))

        // refine at 1/2 scale: first strong vertical edge near the coarse line (stars removed by opening)
        val w2 = max(16, w / 2); val h2 = max(16, h / 2)
        val g2 = Cv.resized(med5, w2, h2)
        Imgproc.morphologyEx(g2, g2, Imgproc.MORPH_OPEN, Cv.ellipse(7))
        val g2f = Mat(); g2.convertTo(g2f, CvType.CV_32F)
        Imgproc.GaussianBlur(g2f, g2f, Size(0.0, 0.0), 2.0)
        val gr = Mat.zeros(h2, w2, CvType.CV_32F)
        val d = Mat(); Core.absdiff(g2f.rowRange(6, h2), g2f.rowRange(0, h2 - 6), d)
        d.copyTo(gr.rowRange(3, h2 - 3))
        Imgproc.GaussianBlur(gr, gr, Size(0.0, 0.0), 1.6, 0.8)
        val ga = Cv.floats(gr)
        Cv.release(med5, g2, g2f, d, gr)
        val c2 = Cv.resample(hor, w2).map { it * h2 / h4 }.toFloatArray()
        var ref = FloatArray(w2) { x ->
            val a = max(3, (c2[x] - 0.05f * h2).toInt()); val b = min(h2 - 4, (c2[x] + 0.03f * h2).toInt())
            if (b <= a) c2[x] else {
                var pk = 0f
                for (y in a until b) pk = max(pk, ga[y * w2 + x])
                if (pk <= 0f) c2[x] else {
                    var yy = a
                    while (yy < b && ga[yy * w2 + x] <= 0.6f * pk) yy++
                    yy.toFloat()
                }
            }
        }
        val wide2 = Cv.medFilt(ref, max(4, (w2 * 0.04).toInt()))
        ref = FloatArray(w2) { if (abs(ref[it] - wide2[it]) > h2 * 0.015f) wide2[it] else ref[it] }
        ref = Cv.medFilt(ref, max(2, (w2 * 0.006).toInt()))
        return Cv.resample(ref, w).map { it * h / h2 - h * 0.004f }.toFloatArray()
    }

    /** Soft sky mask (1 = sky) at the size of g8. */
    fun mask(g8: Mat): Mat {
        val h = g8.rows(); val w = g8.cols()
        val hor = rows(g8)
        val w2 = max(16, w / 2); val h2 = max(16, h / 2)
        val hh = Cv.resample(hor, w2)
        val arr = FloatArray(w2 * h2)
        for (x in 0 until w2) {
            val lim = hh[x] * h2 / h
            for (y in 0 until h2) if (y + 0.5f < lim) arr[y * w2 + x] = 1f
        }
        val m2 = Mat(h2, w2, CvType.CV_32F); m2.put(0, 0, arr)
        val m = Cv.resized(m2, w, h, Imgproc.INTER_LINEAR); m2.release()
        Imgproc.GaussianBlur(m, m, Size(0.0, 0.0), max(2.0, w / 415.0))
        return m
    }
}

/**
 * Two-zone accumulator. Frames: 8-bit BGR, upright, all the same size.
 * A = aligned on the stars (sky), B = as shot (land). Integer 16-bit sums + per-pixel maxima
 * so the final mean can drop the brightest sample.
 */
class NightStack {
    var n = 0
        private set
    var lastAlign = ""
        private set
    private var sumA: Mat? = null
    private var sumB: Mat? = null
    private var maxA: Mat? = null
    private var maxB: Mat? = null
    private var ref: Mat? = null
    private var tiles: List<Rect> = emptyList()
    private val windows = HashMap<String, Mat>()
    private var lastM: Mat? = null
    var exposureNs = 0L
    var iso = 0

    val cols get() = sumB?.cols() ?: 0
    val rows get() = sumB?.rows() ?: 0

    private fun halfGray(f: Mat): Mat {
        val g = Cv.gray(f)
        val s = Cv.resized(g, f.cols() / 2, f.rows() / 2)
        val o = Mat(); s.convertTo(o, CvType.CV_32F, 1 / 255.0)
        g.release(); s.release()
        return o
    }

    private fun window(r: Rect): Mat = windows.getOrPut("${r.width}x${r.height}") {
        Mat().also { Imgproc.createHanningWindow(it, Size(r.width.toDouble(), r.height.toDouble()), CvType.CV_32F) }
    }

    private fun skyTiles(g: Mat): List<Rect> {
        val w2 = g.cols(); val h2 = g.rows()
        val g8 = Mat(); g.convertTo(g8, CvType.CV_8U, 255.0)
        val hor = Horizon.rows(g8); g8.release()
        val t = max(96, (min(w2, h2) / 5) and 1.inv())
        val step = (t * 0.75).toInt()
        val out = ArrayList<Rect>()
        var y = 0
        while (y + t <= h2) {
            var x = 0
            while (x + t <= w2) {
                var mh = Float.MAX_VALUE
                for (c in x until x + t) mh = min(mh, hor[c])
                if (y + t < mh - 0.02f * h2) out += Rect(x, y, t, t)
                x += step
            }
            y += step
        }
        if (out.size >= 2) return out
        // little open sky: one wide strip along the top
        val band = max(64, (hor.minOrNull() ?: (h2 * 0.3f)).toInt() - (0.02 * h2).toInt()).coerceAtMost(h2)
        return listOf(Rect(0, 0, w2 and 1.inv(), band and 1.inv()))
    }

    /** Transform (half-res coordinates) mapping this frame onto the reference frame. */
    private fun align(g: Mat): Mat? {
        val r0 = ref ?: return null
        val from = ArrayList<Point>(); val to = ArrayList<Point>()
        for (t in tiles) {
            val a = r0.submat(t); val b = g.submat(t)
            val resp = DoubleArray(1)
            val s = Imgproc.phaseCorrelate(a, b, window(t), resp)
            a.release(); b.release()
            if (resp[0] > 0.02 && hypot(s.x, s.y) < min(t.width, t.height) * 0.3) {
                val cx = t.x + t.width / 2.0; val cy = t.y + t.height / 2.0
                from += Point(cx + s.x, cy + s.y); to += Point(cx, cy)
            }
        }
        lastAlign = "${from.size}/${tiles.size} sky tiles"
        if (from.size >= 3) {
            val m = Calib3d.estimateAffinePartial2D(MatOfPoint2f(*from.toTypedArray()), MatOfPoint2f(*to.toTypedArray()))
            if (!m.empty()) {
                // stars only drift and rotate: drop any fitted scale, re-centre the translation
                val ang = kotlin.math.atan2(m.get(1, 0)[0], m.get(0, 0)[0])
                val c = kotlin.math.cos(ang); val sn = kotlin.math.sin(ang)
                val fx = from.sumOf { it.x } / from.size; val fy = from.sumOf { it.y } / from.size
                val tx = to.sumOf { it.x } / to.size; val ty = to.sumOf { it.y } / to.size
                m.put(0, 0, c, -sn, tx - (c * fx - sn * fy))
                m.put(1, 0, sn, c, ty - (sn * fx + c * fy))
                return m
            }
        }
        if (from.isNotEmpty()) {
            val dx = Cv.median(FloatArray(from.size) { (from[it].x - to[it].x).toFloat() }).toDouble()
            val dy = Cv.median(FloatArray(from.size) { (from[it].y - to[it].y).toFloat() }).toDouble()
            return Mat(2, 3, CvType.CV_64F).apply { put(0, 0, 1.0, 0.0, -dx, 0.0, 1.0, -dy) }
        }
        return null
    }

    @Synchronized
    fun add(frame: Mat) {
        val sb = sumB
        val f = if (sb != null && (frame.cols() != sb.cols() || frame.rows() != sb.rows()))
            Cv.resized(frame, sb.cols(), sb.rows()) else frame
        val g = halfGray(f)
        val f16 = Mat(); f.convertTo(f16, CvType.CV_16UC3)
        if (n == 0) {
            ref = g
            tiles = skyTiles(g)
            sumA = f16.clone(); sumB = f16
            maxA = f.clone(); maxB = f.clone()
            lastAlign = "reference"
        } else {
            val m = align(g) ?: lastM
            g.release()
            val warped = Mat()
            if (m != null) {
                lastM = m
                val s = f.cols().toDouble() / (ref!!.cols())
                val full = m.clone()
                full.put(0, 2, m.get(0, 2)[0] * s); full.put(1, 2, m.get(1, 2)[0] * s)
                Imgproc.warpAffine(f, warped, full, f.size(), Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
                full.release()
            } else f.copyTo(warped)
            val w16 = Mat(); warped.convertTo(w16, CvType.CV_16UC3)
            Core.add(sumA, w16, sumA)
            Core.max(maxA, warped, maxA)
            Core.add(sumB, f16, sumB)
            Core.max(maxB, f, maxB)
            Cv.release(w16, warped, f16)
        }
        if (f !== frame) f.release()
        n++
    }

    /** Mean (dropping the brightest sample when there are 3+) of one zone, float 0..1, for rows [y0,y1). */
    private fun zone(sum: Mat, mx: Mat, y0: Int, y1: Int): Mat {
        val s = Mat(); sum.rowRange(y0, y1).convertTo(s, CvType.CV_32FC3)
        if (n >= 3) {
            val m = Mat(); mx.rowRange(y0, y1).convertTo(m, CvType.CV_32FC3)
            Core.subtract(s, m, s); m.release()
            Core.multiply(s, Scalar.all(1.0 / (255.0 * (n - 1))), s)
        } else Core.multiply(s, Scalar.all(1.0 / (255.0 * n)), s)
        return s
    }

    /** As-shot mean as 8-bit grey (for the horizon). */
    private fun landGray8(): Mat {
        val m8 = Mat(); sumB!!.convertTo(m8, CvType.CV_8UC3, 1.0 / n)
        val g = Cv.gray(m8); m8.release(); return g
    }

    /** Final stack: (image float 0..1, sky mask). */
    @Synchronized
    fun result(): Pair<Mat, Mat> {
        val h = rows; val w = cols
        val mask = if (n >= 2) { val g = landGray8(); Horizon.mask(g).also { g.release() } } else Mat.zeros(h, w, CvType.CV_32F)
        val out = Mat(h, w, CvType.CV_32FC3)
        var y = 0
        while (y < h) {
            val y1 = min(h, y + 256)
            val a = zone(sumA!!, maxA!!, y, y1)
            val b = zone(sumB!!, maxB!!, y, y1)
            val m3 = Cv.merge3(mask.rowRange(y, y1))
            Core.subtract(a, b, a)          // a = A - B
            Core.multiply(a, m3, a)         // (A-B)*m
            Core.add(a, b, a)               // B + (A-B)*m
            a.copyTo(out.rowRange(y, y1))
            Cv.release(a, b, m3)
            y = y1
        }
        return out to mask
    }

    /** As-shot mean, grey, quarter size, float 0..1 — reference for the people mask. */
    @Synchronized
    fun landSmallGray(): Mat {
        val g = landGray8()
        val q = Cv.resized(g, max(16, cols / 4), max(16, rows / 4)); g.release()
        val f = Mat(); q.convertTo(f, CvType.CV_32F, 1 / 255.0); q.release()
        return f
    }

    /** Quick small preview of the star-aligned stack (live view while capturing). */
    @Synchronized
    fun preview(edge: Int): Mat? {
        val s = sumA ?: return null
        val sc = min(1.0, edge.toDouble() / max(s.cols(), s.rows()))
        val sm = Cv.resized(s, (s.cols() * sc).toInt(), (s.rows() * sc).toInt())
        val f = Mat(); sm.convertTo(f, CvType.CV_32FC3, 1.0 / (255.0 * n)); sm.release()
        return f
    }

    fun release() {
        Cv.release(sumA, sumB, maxA, maxB, ref, lastM)
        windows.values.forEach { it.release() }
        sumA = null; sumB = null; maxA = null; maxB = null; ref = null; lastM = null
    }
}

/** The three looks, from true-to-eye to dramatic. Tuned on the Kinner Kailash test stacks. */
enum class Look(
    val label: String,
    val clip: Double, val sky: Double, val starGain: Double, val glow: Double,
    val clarity: Double, val contrast: Double, val sat: Double,
    val tint: DoubleArray, // B, G, R
    val vignette: Double, val green: Double
) {
    NATURAL("Natural", 0.7, 0.22, 1.3, 0.0, 0.0, 0.08, 1.0, doubleArrayOf(1.04, 1.0, 0.97), 0.0, 0.85),
    VIVID("Vivid", 0.9, 0.17, 1.7, 0.15, 0.12, 0.15, 1.15, doubleArrayOf(1.06, 1.0, 0.95), 0.12, 0.8),
    DRAMATIC("Dramatic", 1.0, 0.12, 2.2, 0.3, 0.3, 0.28, 1.3, doubleArrayOf(1.14, 1.0, 0.88), 0.3, 0.75)
}

object Develop {
    private fun mtf(x: Mat, mb: Double): Mat {
        val num = Mat(); Core.multiply(x, Scalar(mb - 1), num)
        val den = Mat(); Core.multiply(x, Scalar(2 * mb - 1), den); Core.subtract(den, Scalar(mb), den)
        val o = Mat(); Core.divide(num, den, o)
        Cv.release(num, den); return o
    }

    /** S: float BGR 0..1 stack. sky: float mask (1 = sky). Returns 8-bit BGR. */
    fun develop(S: Mat, sky: Mat, p: Look): Mat {
        val h = S.rows(); val w = S.cols()
        val sc = max(1.0, w / 1660.0); val rs = sqrt(sc)   // pixel sizes were tuned at ~1660 px wide
        // --- robust background statistics (unsaturated pixels only, so street lamps don't matter)
        val L = Cv.gray(S)
        val ls = Cv.small(L); val la = Cv.floats(ls)
        val v = la.filter { it < 0.9f }.toFloatArray().let { if (it.size > 100) it else la }
        val med = Cv.median(v).toDouble()
        val mad = Cv.median(FloatArray(v.size) { abs(v[it] - med.toFloat()) }) * 1.4826 + 1e-4
        val ss = Cv.small(S); val sa = Cv.floats(ss)
        val cm = DoubleArray(3)
        for (c in 0 until 3) {
            val sel = ArrayList<Float>()
            for (i in la.indices) if (abs(la[i] - med) < mad) sel += sa[i * 3 + c]
            cm[c] = if (sel.size > 50) Cv.median(sel.toFloatArray()).toDouble() else med
        }
        Cv.release(ls, ss, L)
        val avg = cm.average()
        val g = DoubleArray(3) { sqrt((avg / max(cm[it], 1e-4)).coerceIn(0.6, 1.6)) }   // half-strength neutralise
        val c0 = max(med - 2.8 * mad * p.clip, 0.0)
        // --- pedestal clip + midtone stretch (MTF): sky median lands at p.sky
        val x = Mat(); Core.multiply(S, Scalar(g[0], g[1], g[2]), x)
        Core.subtract(x, Scalar.all(c0), x)
        Core.multiply(x, Scalar.all(1 / (1 - c0)), x)
        Imgproc.threshold(x, x, 0.0, 0.0, Imgproc.THRESH_TOZERO)
        val l1 = Cv.gray(x)
        val m1 = max((med - c0) / (1 - c0), 1e-4); val t = p.sky
        val mb = m1 * (1 - t) / (m1 - 2 * t * m1 + t)
        val l1c = l1.clone(); Cv.clip01(l1c)
        val ls2 = mtf(l1c, mb)
        Core.add(l1, Scalar(1e-5), l1)
        val ratio = Mat(); Core.divide(ls2, l1, ratio)
        Cv.release(l1, l1c, ls2)
        val r3 = Cv.merge3(ratio); ratio.release()
        val out = Mat(); Core.multiply(x, r3, out); Cv.release(x, r3)
        Cv.clip01(out)
        // --- stars: top-hat layer above the noise
        val lo = Cv.gray(out)
        val tt = Mat(); Imgproc.morphologyEx(lo, tt, Imgproc.MORPH_TOPHAT, Cv.ellipse(((7 * rs).roundToInt()) or 1)); lo.release()
        val mu = MatOfDouble(); val sd = MatOfDouble(); Core.meanStdDev(tt, mu, sd)
        Core.subtract(tt, Scalar(mu.toArray()[0] + 2.5 * sd.toArray()[0]), tt)
        Imgproc.threshold(tt, tt, 0.0, 0.0, Imgproc.THRESH_TOZERO)
        val add = Mat(); Core.multiply(tt, Scalar(p.starGain - 1), add)
        if (p.glow > 0) {
            val gl = Mat(); Imgproc.GaussianBlur(tt, gl, Size(0.0, 0.0), 3.0 * sc)
            Core.addWeighted(add, 1.0, gl, p.glow, 0.0, add); gl.release()
        }
        val add3 = Cv.merge3(add); add.release()
        Core.add(out, add3, out); add3.release()
        Cv.clip01(out)
        // --- noise: chroma blur; luminance blur everywhere except on stars
        val ycc = Mat(); Imgproc.cvtColor(out, ycc, Imgproc.COLOR_BGR2YCrCb); out.release()
        val ch = ArrayList<Mat>(); Core.split(ycc, ch); ycc.release()
        Imgproc.GaussianBlur(ch[1], ch[1], Size(0.0, 0.0), 3.0 * sc)
        Imgproc.GaussianBlur(ch[2], ch[2], Size(0.0, 0.0), 3.0 * sc)
        val yb = Mat(); Imgproc.GaussianBlur(ch[0], yb, Size(0.0, 0.0), 1.2 * rs)
        val sm = Mat(); Core.multiply(tt, Scalar(25.0), sm); Cv.clip01(sm)
        Imgproc.GaussianBlur(sm, sm, Size(0.0, 0.0), 1.5 * rs); tt.release()
        val dy = Mat(); Core.subtract(ch[0], yb, dy); Core.multiply(dy, sm, dy); Core.add(yb, dy, ch[0])
        Cv.release(yb, sm, dy)
        val y2 = Mat(); Core.merge(ch, y2); ch.forEach { it.release() }
        val bgr = Mat(); Imgproc.cvtColor(y2, bgr, Imgproc.COLOR_YCrCb2BGR); y2.release()
        Cv.clip01(bgr)
        val o8 = Mat(); bgr.convertTo(o8, CvType.CV_8UC3, 255.0); bgr.release()
        // --- contrast S-curve
        val lut = Mat(1, 256, CvType.CV_8U)
        lut.put(0, 0, ByteArray(256) { i ->
            val xx = i / 255.0; val s = xx * xx * (3 - 2 * xx); ((xx + p.contrast * (s - xx)) * 255).roundToInt().coerceIn(0, 255).toByte()
        })
        Core.LUT(o8, lut, o8); lut.release()
        // --- clarity (local contrast on L)
        if (p.clarity > 0) {
            val lab = Mat(); Imgproc.cvtColor(o8, lab, Imgproc.COLOR_BGR2Lab)
            val lc = ArrayList<Mat>(); Core.split(lab, lc)
            val cl = Mat(); Imgproc.createCLAHE(1.5 + 2.5 * p.clarity, Size(8.0, 8.0)).apply(lc[0], cl)
            Core.addWeighted(lc[0], 1 - p.clarity, cl, p.clarity, 0.0, lc[0]); cl.release()
            Core.merge(lc, lab); lc.forEach { it.release() }
            Imgproc.cvtColor(lab, o8, Imgproc.COLOR_Lab2BGR); lab.release()
        }
        // --- lamp-green foliage on the land pulled toward neutral
        if (p.green < 1) {
            val y8 = Mat(); Imgproc.cvtColor(o8, y8, Imgproc.COLOR_BGR2YCrCb)
            val yf = Mat(); y8.convertTo(yf, CvType.CV_32FC3); y8.release()
            val c = ArrayList<Mat>(); Core.split(yf, c); yf.release()
            Core.subtract(c[1], Scalar(128.0), c[1]); Core.subtract(c[2], Scalar(128.0), c[2])
            val a = Mat(); Core.multiply(c[1], Scalar(-1.0 / 6), a); Core.subtract(a, Scalar(0.5), a); Cv.clip01(a)   // (-Cr-3)/6
            val b = Mat(); Core.multiply(c[2], Scalar(-1.0 / 6), b); Core.add(b, Scalar(5.0 / 6), b); Cv.clip01(b)      // (-Cb+5)/6
            Core.multiply(a, b, a); b.release()
            val land = Mat(); Core.subtract(Mat.ones(sky.size(), CvType.CV_32F), sky, land)
            Core.multiply(a, land, a); land.release()
            Core.multiply(a, Scalar(-(1 - p.green)), a); Core.add(a, Scalar(1.0), a)   // k
            Core.multiply(c[1], a, c[1]); Core.multiply(c[2], a, c[2]); a.release()
            Core.add(c[1], Scalar(128.0), c[1]); Core.add(c[2], Scalar(128.0), c[2])
            val m = Mat(); Core.merge(c, m); c.forEach { it.release() }
            val m8 = Mat(); m.convertTo(m8, CvType.CV_8UC3); m.release()
            Imgproc.cvtColor(m8, o8, Imgproc.COLOR_YCrCb2BGR); m8.release()
        }
        // --- saturation, tint, vignette
        val o = Mat(); o8.convertTo(o, CvType.CV_32FC3, 1 / 255.0); o8.release()
        if (p.sat != 1.0) {
            val gr = Cv.gray(o); val g3 = Cv.merge3(gr); gr.release()
            Core.addWeighted(o, p.sat, g3, 1 - p.sat, 0.0, o); g3.release()
        }
        Core.multiply(o, Scalar(p.tint[0], p.tint[1], p.tint[2]), o)
        if (p.vignette > 0) {
            val vw = 256; val vh = max(2, 256 * h / w)
            val va = FloatArray(vw * vh)
            for (yy in 0 until vh) for (xx in 0 until vw) {
                val rx = (xx + 0.5 - vw / 2.0) / (vw / 2.0); val ry = (yy + 0.5 - vh / 2.0) / (vh / 2.0)
                val rr = (rx * rx + ry * ry) / 2
                va[yy * vw + xx] = (1 - p.vignette * rr.coerceIn(0.0, 1.0).pow(1.2)).toFloat()
            }
            val vm = Mat(vh, vw, CvType.CV_32F); vm.put(0, 0, va)
            val vf = Cv.resized(vm, w, h, Imgproc.INTER_LINEAR); vm.release()
            val v3 = Cv.merge3(vf); vf.release()
            Core.multiply(o, v3, o); v3.release()
        }
        Cv.clip01(o)
        val res = Mat(); o.convertTo(res, CvType.CV_8UC3, 255.0); o.release()
        return res
    }
}

/** People shot: find who the torch lit, develop them on their own, blend into the night photo. */
object People {
    /**
     * P: people frame (float BGR 0..1, short exposure), gb: as-shot stack, grey, quarter size.
     * Returns a soft mask (1 = person) or null if nobody was found.
     */
    fun mask(P: Mat, gb: Mat): Mat? {
        val h = P.rows(); val w = P.cols(); val w4 = gb.cols(); val h4 = gb.rows()
        val gp0 = Cv.gray(P)
        val gp = Cv.resized(gp0, w4, h4); gp0.release()
        val pa = Cv.floats(gp); val ba = Cv.floats(gb)
        // brightness ratio people-frame / stack, measured on the top 30% (sky) where nobody stands
        val top = (h4 * 0.3).toInt() * w4
        val k = max(Cv.median(ba.copyOfRange(0, top)), 1e-4f) / max(Cv.median(pa.copyOfRange(0, top)), 1e-4f)
        val e = max(Cv.median(ba) * 0.5f, 0.01f)
        val d = FloatArray(pa.size) { (kotlin.math.ln(pa[it] * k + e) - kotlin.math.ln(ba[it] + e)) }
        gp.release()
        val dm = Mat(h4, w4, CvType.CV_32F); dm.put(0, 0, d)
        Imgproc.GaussianBlur(dm, dm, Size(0.0, 0.0), 1.5)
        val m = Mat(); Imgproc.threshold(dm, m, 0.6, 1.0, Imgproc.THRESH_BINARY); dm.release()
        val m8 = Mat(); m.convertTo(m8, CvType.CV_8U); m.release()
        val cs = max(9, (w4 * 0.03).toInt() or 1)
        Imgproc.morphologyEx(m8, m8, Imgproc.MORPH_CLOSE, Cv.ellipse(cs))
        Imgproc.morphologyEx(m8, m8, Imgproc.MORPH_OPEN, Cv.ellipse(5))
        val lab = Mat(); val st = Mat(); val cen = Mat()
        val nl = Imgproc.connectedComponentsWithStats(m8, lab, st, cen)
        val keep = ByteArray(w4 * h4)
        val la = IntArray(w4 * h4); lab.get(0, 0, la)
        val minArea = w4 * h4 * 0.004
        val ok = BooleanArray(nl) { it > 0 && st.get(it, Imgproc.CC_STAT_AREA)[0] > minArea }
        var any = false
        for (i in la.indices) if (ok[la[i]]) { keep[i] = 1; any = true }
        Cv.release(m8, lab, st, cen)
        if (!any) return null
        // fill holes: anything not reachable from the border is inside a person
        val km = Mat(h4, w4, CvType.CV_8U); km.put(0, 0, keep)
        val inv = Mat(); Core.subtract(Mat.ones(h4, w4, CvType.CV_8U), km, inv)
        val pad = Mat(); Core.copyMakeBorder(inv, pad, 1, 1, 1, 1, Core.BORDER_CONSTANT, Scalar(1.0))
        val ffm = Mat.zeros(h4 + 4, w4 + 4, CvType.CV_8U)
        Imgproc.floodFill(pad, ffm, Point(0.0, 0.0), Scalar(2.0))
        val inner = pad.submat(1, h4 + 1, 1, w4 + 1)
        val holes = Mat(); Core.compare(inner, Scalar(1.0), holes, Core.CMP_EQ)
        km.setTo(Scalar(1.0), holes)
        Cv.release(inv, pad, ffm, holes)
        Imgproc.dilate(km, km, Cv.ellipse(5))
        val kf = Mat(); km.convertTo(kf, CvType.CV_32F); km.release()
        val full = Cv.resized(kf, w, h, Imgproc.INTER_LINEAR); kf.release()
        Imgproc.GaussianBlur(full, full, Size(0.0, 0.0), w * 0.003)
        return full
    }

    /** Median brightness and clipped share inside the mask (to pick the best-exposed bracket). */
    fun score(P: Mat, M: Mat): Double {
        val g = Cv.gray(P); val gs = Cv.small(g, 600); val ms = Cv.small(M, 600)
        val ga = Cv.floats(gs); val ma = Cv.floats(ms); Cv.release(g, gs, ms)
        val sel = ga.filterIndexed { i, _ -> ma[i] > 0.5f }.toFloatArray()
        if (sel.size < 50) return 9.0
        val med = Cv.median(sel); val clip = sel.count { it > 0.97f }.toDouble() / sel.size
        return abs(med - 0.36) + 5 * clip
    }

    /** Brightens and cleans the people layer. Returns float BGR 0..1. */
    fun develop(P: Mat, M: Mat, look: Look): Mat {
        val g = Cv.gray(P); val gs = Cv.small(g, 600); val ms = Cv.small(M, 600)
        val ga = Cv.floats(gs); val ma = Cv.floats(ms); Cv.release(g, gs, ms)
        val sel = ga.filterIndexed { i, _ -> ma[i] > 0.5f }.toFloatArray()
        val med = if (sel.size > 50) Cv.median(sel) else Cv.median(ga)
        val gain = (0.34 / max(med.toDouble(), 1e-3)).coerceIn(0.5, 12.0)
        val x = Mat(); Core.multiply(P, Scalar.all(gain), x)
        // soft shoulder so torch hot-spots on faces don't clip: y = 1.35x / (1 + 0.35x)
        val den = Mat(); Core.multiply(x, Scalar.all(0.35), den); Core.add(den, Scalar.all(1.0), den)
        Core.multiply(x, Scalar.all(1.35), x); Core.divide(x, den, x); den.release()
        Cv.clip01(x)
        val ycc = Mat(); Imgproc.cvtColor(x, ycc, Imgproc.COLOR_BGR2YCrCb); x.release()
        val ch = ArrayList<Mat>(); Core.split(ycc, ch); ycc.release()
        Imgproc.GaussianBlur(ch[1], ch[1], Size(0.0, 0.0), 2.5)
        Imgproc.GaussianBlur(ch[2], ch[2], Size(0.0, 0.0), 2.5)
        val yb = Mat(); Imgproc.bilateralFilter(ch[0], yb, 7, 0.06, 4.0); ch[0].release(); ch[0] = yb
        val m = Mat(); Core.merge(ch, m); ch.forEach { it.release() }
        val o = Mat(); Imgproc.cvtColor(m, o, Imgproc.COLOR_YCrCb2BGR); m.release()
        // half of the look's grade so skin and jackets sit in the same night
        Core.multiply(o, Scalar(1 + (look.tint[0] - 1) / 2, 1.0, 1 + (look.tint[2] - 1) / 2), o)
        Cv.clip01(o)
        return o
    }

    /** base: 8-bit developed night photo; people: float 0..1; M: mask. Returns 8-bit. */
    fun blend(base: Mat, people: Mat, M: Mat): Mat {
        val b = Mat(); base.convertTo(b, CvType.CV_32FC3, 1 / 255.0)
        val m3 = Cv.merge3(M)
        Core.subtract(people, b, people)  // people - base
        Core.multiply(people, m3, people)
        Core.add(b, people, b)
        Cv.clip01(b)
        val o = Mat(); b.convertTo(o, CvType.CV_8UC3, 255.0)
        Cv.release(b, m3)
        return o
    }
}
