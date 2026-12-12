package com.deep.photography

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.MatOfInt
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import org.opencv.photo.Photo
import kotlin.math.abs
import kotlin.math.max

/** One JPEG frame straight from the sensor pipeline, plus how far it must be rotated to be upright. */
class Frame(val jpeg: ByteArray, val rotation: Int)

/**
 * Computational photography core.
 *  - stack(): align + average N frames  -> less noise (Night) or motion-smoothing (Silk)
 *  - fuseHdr(): align + Mertens exposure fusion of bracketed frames -> detail in snow AND shadows
 * All images here are BGR (OpenCV native order) unless a function says otherwise.
 */
object Stacker {

    fun decode(f: Frame, maxEdge: Int): Mat {
        val raw = Imgcodecs.imdecode(
            MatOfByte(*f.jpeg),
            Imgcodecs.IMREAD_COLOR or Imgcodecs.IMREAD_IGNORE_ORIENTATION
        )
        return fit(rotate(raw, f.rotation), maxEdge)
    }

    fun rotate(m: Mat, deg: Int): Mat {
        val code = when ((deg % 360 + 360) % 360) {
            90 -> Core.ROTATE_90_CLOCKWISE
            180 -> Core.ROTATE_180
            270 -> Core.ROTATE_90_COUNTERCLOCKWISE
            else -> return m
        }
        val out = Mat()
        Core.rotate(m, out, code)
        m.release()
        return out
    }

    fun fit(m: Mat, maxEdge: Int): Mat {
        val edge = max(m.cols(), m.rows())
        if (edge <= maxEdge) return m
        val s = maxEdge.toDouble() / edge
        val out = Mat()
        Imgproc.resize(m, out, Size(), s, s, Imgproc.INTER_AREA)
        m.release()
        return out
    }

    private fun sameSize(m: Mat, size: Size): Mat {
        if (m.size() == size) return m
        val r = Mat()
        Imgproc.resize(m, r, size, 0.0, 0.0, Imgproc.INTER_AREA)
        m.release()
        return r
    }

    /** Align every frame to the first (translation, median-threshold bitmaps) and average. */
    fun stack(frames: List<Frame>, align: Boolean, maxEdge: Int): Mat {
        val ref = decode(frames[0], maxEdge)
        val size = ref.size()
        val refGray = Mat()
        Imgproc.cvtColor(ref, refGray, Imgproc.COLOR_BGR2GRAY)
        val acc = Mat.zeros(size, CvType.CV_32FC3)
        Imgproc.accumulate(ref, acc)
        ref.release()
        val mtb = Photo.createAlignMTB(7, 4, true)
        var n = 1
        var maxDx = 0
        var maxDy = 0
        for (i in 1 until frames.size) {
            var m = sameSize(decode(frames[i], maxEdge), size)
            if (align) {
                val g = Mat()
                Imgproc.cvtColor(m, g, Imgproc.COLOR_BGR2GRAY)
                val shift = mtb.calculateShift(refGray, g)
                g.release()
                val dx = abs(shift.x).toInt()
                val dy = abs(shift.y).toInt()
                if (dx > 0 || dy > 0) {
                    val s = Mat()
                    mtb.shiftMat(m, s, shift)
                    m.release()
                    m = s
                }
                maxDx = max(maxDx, dx)
                maxDy = max(maxDy, dy)
            }
            Imgproc.accumulate(m, acc)
            m.release()
            n++
        }
        refGray.release()
        val out = Mat()
        acc.convertTo(out, CvType.CV_8UC3, 1.0 / n)
        acc.release()
        return crop(out, maxDx, maxDy)
    }

    private fun crop(m: Mat, dx: Int, dy: Int): Mat {
        if (dx == 0 && dy == 0) return m
        val w = m.cols() - 2 * dx
        val h = m.rows() - 2 * dy
        if (w < m.cols() / 2 || h < m.rows() / 2) return m
        val out = Mat(m, Rect(dx, dy, w, h)).clone()
        m.release()
        return out
    }

    /** Exposure fusion: picks the best-exposed, most detailed parts of each bracket. */
    fun fuseHdr(frames: List<Frame>, maxEdge: Int): Mat {
        val mats = ArrayList<Mat>()
        var size: Size? = null
        for (f in frames) {
            val m = decode(f, maxEdge)
            val s = size
            if (s == null) {
                size = m.size()
                mats.add(m)
            } else {
                mats.add(sameSize(m, s))
            }
        }
        val aligned = ArrayList<Mat>()
        Photo.createAlignMTB(7, 4, true).process(mats, aligned)
        val fused = Mat()
        Photo.createMergeMertens().process(aligned, fused)
        mats.forEach { it.release() }
        aligned.forEach { it.release() }
        val out = Mat()
        fused.convertTo(out, CvType.CV_8UC3, 255.0)
        fused.release()
        return saturate(clarity(out, 0.3, bgr = true), 1.1, bgr = true)
    }

    /** Local contrast (CLAHE on lightness), blended by [amount] 0..1. Cuts mountain haze. */
    fun clarity(m: Mat, amount: Double, bgr: Boolean): Mat {
        val a = amount.coerceIn(0.0, 1.0)
        if (a < 0.01) return m
        val lab = Mat()
        Imgproc.cvtColor(m, lab, if (bgr) Imgproc.COLOR_BGR2Lab else Imgproc.COLOR_RGB2Lab)
        val ch = ArrayList<Mat>()
        Core.split(lab, ch)
        val clahe = Imgproc.createCLAHE(1.5 + 2.5 * a, Size(8.0, 8.0))
        val l2 = Mat()
        clahe.apply(ch[0], l2)
        val blended = Mat()
        Core.addWeighted(ch[0], 1 - a, l2, a, 0.0, blended)
        ch[0].release()
        ch[0] = blended
        Core.merge(ch, lab)
        val out = Mat()
        Imgproc.cvtColor(lab, out, if (bgr) Imgproc.COLOR_Lab2BGR else Imgproc.COLOR_Lab2RGB)
        lab.release()
        l2.release()
        ch.forEach { it.release() }
        m.release()
        return out
    }

    /** s = 1 keeps colour, >1 more saturated, 0 = greyscale. */
    fun saturate(m: Mat, s: Double, bgr: Boolean): Mat {
        if (abs(s - 1.0) < 0.01) return m
        val g = Mat()
        Imgproc.cvtColor(m, g, if (bgr) Imgproc.COLOR_BGR2GRAY else Imgproc.COLOR_RGB2GRAY)
        val g3 = Mat()
        Imgproc.cvtColor(g, g3, if (bgr) Imgproc.COLOR_GRAY2BGR else Imgproc.COLOR_GRAY2RGB)
        val out = Mat()
        Core.addWeighted(m, s, g3, 1 - s, 0.0, out)
        g.release()
        g3.release()
        m.release()
        return out
    }

    fun sharpen(m: Mat, amount: Double): Mat {
        val b = Mat()
        Imgproc.GaussianBlur(m, b, Size(0.0, 0.0), 1.2)
        val out = Mat()
        Core.addWeighted(m, 1 + amount, b, -amount, 0.0, out)
        b.release()
        m.release()
        return out
    }

    fun encodeJpeg(bgr: Mat, quality: Int = 97): ByteArray {
        val buf = MatOfByte()
        Imgcodecs.imencode(".jpg", bgr, buf, MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, quality))
        val bytes = buf.toArray()
        buf.release()
        return bytes
    }
}
