package com.deep.photography

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.media.Image
import android.net.Uri
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.MatOfInt
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object Img {
    /** Working resolution (long edge). 8–9 MP keeps a 2-minute stack well inside phone memory. */
    const val WORK_EDGE = 3264

    /** YUV_420_888 → 8-bit BGR Mat at the image's full size (sensor orientation). */
    fun yuvToBgr(img: Image): Mat {
        require(img.format == ImageFormat.YUV_420_888)
        val w = img.width; val h = img.height
        val nv21 = ByteArray(w * h + 2 * ((w + 1) / 2) * ((h + 1) / 2))
        val yP = img.planes[0]; val uP = img.planes[1]; val vP = img.planes[2]
        val yb = yP.buffer; val ys = yP.rowStride
        if (ys == w) { yb.position(0); yb.get(nv21, 0, w * h) }
        else for (r in 0 until h) { yb.position(r * ys); yb.get(nv21, r * w, w) }
        val cw = w / 2; val ch = h / 2
        val ub = uP.buffer; val vb = vP.buffer
        val ups = uP.pixelStride; val vps = vP.pixelStride; val urs = uP.rowStride; val vrs = vP.rowStride
        var o = w * h
        val vRow = ByteArray(vrs); val uRow = ByteArray(urs)
        for (r in 0 until ch) {
            vb.position(r * vrs); vb.get(vRow, 0, min(vrs, vb.remaining()))
            ub.position(r * urs); ub.get(uRow, 0, min(urs, ub.remaining()))
            for (c in 0 until cw) {
                nv21[o++] = vRow[c * vps]
                nv21[o++] = uRow[c * ups]
            }
        }
        val yuv = Mat(h + h / 2, w, CvType.CV_8UC1)
        yuv.put(0, 0, nv21, 0, w * (h + h / 2))
        val bgr = Mat(); Imgproc.cvtColor(yuv, bgr, Imgproc.COLOR_YUV2BGR_NV21)
        yuv.release()
        return bgr
    }

    /** Luma of the centre [size]×[size] crop, float 0..1 (for focus scoring). */
    fun yCentre(img: Image, size: Int): Mat {
        val w = img.width; val h = img.height
        val s = min(size, min(w, h))
        val x0 = (w - s) / 2; val y0 = (h - s) / 2
        val p = img.planes[0]; val b = p.buffer; val rs = p.rowStride
        val arr = ByteArray(s * s)
        for (r in 0 until s) { b.position((y0 + r) * rs + x0); b.get(arr, r * s, s) }
        val m = Mat(s, s, CvType.CV_8UC1); m.put(0, 0, arr)
        val f = Mat(); m.convertTo(f, CvType.CV_32F, 1 / 255.0); m.release()
        return f
    }

    /** Median and 98th percentile of luma (0..1) over a sparse grid. */
    fun yStats(img: Image): Pair<Double, Double> {
        val w = img.width; val h = img.height
        val p = img.planes[0]; val b = p.buffer; val rs = p.rowStride
        val vals = ArrayList<Int>()
        val step = max(4, min(w, h) / 120)
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) { vals += b.get(y * rs + x).toInt() and 0xff; x += step }
            y += step
        }
        vals.sort()
        return vals[vals.size / 2] / 255.0 to vals[(vals.size * 0.98).toInt().coerceAtMost(vals.size - 1)] / 255.0
    }

    /** Rotate clockwise by [deg] (0/90/180/270) and fit the long edge to WORK_EDGE. Releases [src]. */
    fun upright(src: Mat, deg: Int, edge: Int = WORK_EDGE): Mat {
        var m = src
        if (deg % 360 != 0) {
            val r = Mat()
            Core.rotate(m, r, when ((deg % 360 + 360) % 360) {
                90 -> Core.ROTATE_90_CLOCKWISE
                180 -> Core.ROTATE_180
                else -> Core.ROTATE_90_COUNTERCLOCKWISE
            })
            m.release(); m = r
        }
        val e = max(m.cols(), m.rows())
        if (e > edge) {
            val s = edge.toDouble() / e
            val r = Cv.resized(m, (m.cols() * s).roundToInt(), (m.rows() * s).roundToInt())
            m.release(); m = r
        }
        return m
    }

    /** Decodes a photo upright, long edge ≤ edge, as 8-bit BGR. */
    fun loadBgr(ctx: Context, uri: Uri, edge: Int = WORK_EDGE): Mat? = try {
        val r = ctx.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        r.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= edge) sample *= 2
        val bmp = r.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply {
                inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888
            })
        }
        val rot = r.openInputStream(uri)?.use { ExifInterface(it).rotationDegrees } ?: 0
        bmp?.let {
            val rgba = Mat(); Utils.bitmapToMat(it, rgba); it.recycle()
            val bgr = Mat(); Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR); rgba.release()
            upright(bgr, rot, edge)
        }
    } catch (e: Throwable) { null }

    /** Exposure (seconds) and ISO from a photo's EXIF, if present. */
    fun exif(ctx: Context, uri: Uri): Pair<Double, Int>? = try {
        ctx.contentResolver.openInputStream(uri)?.use {
            val e = ExifInterface(it)
            val t = e.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
            val iso = e.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0)
            if (t > 0) t to iso else null
        }
    } catch (e: Throwable) { null }

    fun toBitmap(bgr: Mat): Bitmap {
        val rgba = Mat(); Imgproc.cvtColor(bgr, rgba, Imgproc.COLOR_BGR2RGBA)
        val b = Bitmap.createBitmap(rgba.cols(), rgba.rows(), Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(rgba, b); rgba.release()
        return b
    }

    /** float 0..1 BGR → bitmap. */
    fun floatToBitmap(f: Mat): Bitmap {
        val m = Mat(); f.convertTo(m, CvType.CV_8UC3, 255.0)
        return toBitmap(m).also { m.release() }
    }

    fun jpeg(bgr: Mat, q: Int = 95): ByteArray {
        val buf = MatOfByte()
        Imgcodecs.imencode(".jpg", bgr, buf, MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, q))
        return buf.toArray().also { buf.release() }
    }

    fun newName(tag: String): String =
        "LUMEN_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + "_" + tag

    fun save(ctx: Context, bytes: ByteArray, name: String): Uri? {
        val r = ctx.contentResolver
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$name.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Lumen")
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: return null
        return try {
            r.openOutputStream(uri)?.use { it.write(bytes) }
            r.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            uri
        } catch (e: Exception) { r.delete(uri, null, null); null }
    }
}
