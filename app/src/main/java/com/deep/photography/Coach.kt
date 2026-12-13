package com.deep.photography

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.Rect
import org.opencv.imgproc.Imgproc
import java.util.Locale
import kotlin.math.abs

/** Live histogram stats from the viewfinder. Values 0..1. */
class Live(val hist: FloatArray, val clipHigh: Float, val clipLow: Float, val mean: Float)

class Hint(val text: String, val mode: Mode?)

class Review(val uri: Uri, val tips: List<String>, val good: Boolean)

/** Turns pixels into advice: live hints while framing, and a quick review after every shot. */
object Coach {

    fun live(bmp: Bitmap): Live {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val bins = IntArray(64)
        var hi = 0
        var lo = 0
        var sum = 0L
        for (c in px) {
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val y = (r * 299 + g * 587 + b * 114) / 1000
            bins[(y shr 2).coerceIn(0, 63)]++
            if (r >= 250 || g >= 250 || b >= 250) hi++
            if (y <= 6) lo++
            sum += y
        }
        val n = px.size.coerceAtLeast(1)
        val peak = (bins.maxOrNull() ?: 1).coerceAtLeast(1)
        return Live(
            FloatArray(64) { bins[it].toFloat() / peak },
            hi.toFloat() / n, lo.toFloat() / n, sum.toFloat() / n / 255f
        )
    }

    fun hint(l: Live, cc: CameraController, shake: Float): Hint? {
        val mode = cc.mode
        val ext = cc.extModes
        if (mode == Mode.SMART) {
            // Smart already handles exposure and mode; only say what it can't fix for you.
            return when {
                cc.scene == Scene.DARK && shake < 0.1f -> Hint("Night sky? Tap for Stars (phone resting on something)", Mode.STARS)
                cc.plan != Plan.SINGLE && shake > 0.25f -> Hint("Brace the phone: ${cc.plan.label} needs stillness", null)
                cc.zoom > 1.6f && !cc.highRes && Device.zoomIsCrop ->
                    Hint("Zoom is a crop on this phone; turn on MAX MP (top bar) for more detail", null)
                (cc.sceneEv() ?: 10f) < 3f && cc.flash == androidx.camera.core.ImageCapture.FLASH_MODE_OFF && Mode.PHONE_NIGHT in ext ->
                    Hint("Very dark: Phone Night may beat Smart here", Mode.PHONE_NIGHT)
                else -> null
            }
        }
        val nightModes = setOf(Mode.NIGHT, Mode.PHONE_NIGHT, Mode.SILK, Mode.PRO)
        val hdrModes = setOf(Mode.HDR, Mode.PHONE_HDR)
        return when {
            l.clipHigh > 0.03f && l.clipLow > 0.04f && mode !in hdrModes ->
                Hint("High contrast — tap for HDR+", Mode.HDR)
            l.mean < 0.16f && mode !in nightModes ->
                Hint(
                    "Low light — tap for ${if (Mode.PHONE_NIGHT in ext) "Phone Night" else "Night"}",
                    if (Mode.PHONE_NIGHT in ext) Mode.PHONE_NIGHT else Mode.NIGHT
                )
            l.clipHigh > 0.08f && mode != Mode.HDR ->
                Hint("Highlights blowing out (${Store.pct(l.clipHigh)}) — drag EV down", null)
            l.mean > 0.55f && l.clipHigh < 0.01f && mode == Mode.PHOTO ->
                Hint("Bright scene (snow?) — EV +0.7 keeps it white, not grey", null)
            else -> null
        }
    }

    suspend fun review(
        ctx: Context, uri: Uri, roll: Float, mode: Mode,
        how: String = "", straightened: Boolean = false, origRoll: Float = 0f
    ): Review? = withContext(Dispatchers.Default) {
        val bmp = Store.loadBitmap(ctx, uri, 1600) ?: return@withContext null
        val rgba = Mat()
        Utils.bitmapToMat(bmp, rgba)
        bmp.recycle()
        val gray = Mat()
        Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
        rgba.release()

        // Exposure
        val px = ByteArray((gray.total() * gray.channels()).toInt())
        gray.get(0, 0, px)
        var hi = 0
        var lo = 0
        for (b in px) {
            val v = b.toInt() and 0xFF
            if (v >= 252) hi++
            if (v <= 4) lo++
        }
        val n = px.size.coerceAtLeast(1)
        val clipHigh = hi.toFloat() / n
        val clipLow = lo.toFloat() / n

        // Sharpness: Laplacian variance of the most detailed tiles (so plain sky/snow doesn't read as "blurry")
        val lap = Mat()
        Imgproc.Laplacian(gray, lap, CvType.CV_64F)
        val tw = gray.cols() / 8
        val th = gray.rows() / 8
        val vars = ArrayList<Double>()
        if (tw > 8 && th > 8) {
            for (ty in 0 until 8) for (tx in 0 until 8) {
                val sub = lap.submat(Rect(tx * tw, ty * th, tw, th))
                val mean = MatOfDouble()
                val sd = MatOfDouble()
                Core.meanStdDev(sub, mean, sd)
                val s = sd.toArray()[0]
                vars += s * s
                sub.release(); mean.release(); sd.release()
            }
        }
        lap.release()
        gray.release()
        vars.sort()
        val sharp = if (vars.isEmpty()) 999.0 else vars[((vars.size - 1) * 0.9).toInt()]

        val tips = ArrayList<String>()
        if (how.isNotEmpty()) tips += how
        if (straightened) tips += String.format(Locale.US, "Horizon auto-levelled (was %.1f° off)", abs(origRoll))
        if (abs(roll) > 1.5f) tips += String.format(Locale.US, "Horizon tilted %.1f° — open it and tap Straighten", abs(roll))
        if (clipHigh > 0.05f) tips += "Highlights blown (${Store.pct(clipHigh)}) — lower EV or use HDR+"
        if (clipLow > 0.10f) tips += "Shadows crushed (${Store.pct(clipLow)}) — HDR+ or raise EV"
        if (sharp < 40.0) tips += if (mode.frames > 0) "May be soft — rest the phone on something solid"
        else "May be soft — hold still, turn on Steady or use the 2s timer"
        val problems = tips.count { it.startsWith("Horizon tilted") || it.startsWith("Highlights") || it.startsWith("Shadows") || it.startsWith("May be") }
        val good = problems == 0
        if (good) tips += "Sharp, level and well exposed ✓"
        Review(uri, tips, good)
    }
}
