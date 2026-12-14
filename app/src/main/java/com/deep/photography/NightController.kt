package com.deep.photography

import android.content.Context
import android.graphics.Bitmap
import android.hardware.camera2.CaptureResult
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class Phase { IDLE, STARTING, FOCUSING, METERING, SKY, PEOPLE_WAIT, PEOPLE, DEVELOPING, DONE, ERROR }

class Result(val look: Look, val uri: Uri?, val thumb: Bitmap)

/** Orchestrates: star focus → metering → gapless sky stack → people bracket → develop → save. */
class NightController(private val ctx: Context, private val scope: CoroutineScope) {
    var cam: NightCamera? = null

    var phase by mutableStateOf(Phase.IDLE)
    var title by mutableStateOf("")
    var detail by mutableStateOf("")
    var stepStart by mutableStateOf(0L)          // elapsedRealtime of the current timed step
    var stepTotalMs by mutableStateOf(0L)        // its planned length (drives the smooth progress bar)
    var framesDone by mutableStateOf(0)
    var framesTotal by mutableStateOf(0)
    var countdown by mutableStateOf(0)
    var live by mutableStateOf<Bitmap?>(null)
    var results by mutableStateOf<List<Result>>(emptyList())
    var starFocus by mutableStateOf<Float?>(null)
    var focusNote by mutableStateOf("")
    var lastShot by mutableStateOf("")

    // user options
    var durationSec by mutableStateOf(120)
    var withPeople by mutableStateOf(true)
    var phoneLight by mutableStateOf(true)
    var peopleDelay by mutableStateOf(10)

    var orientationDeg = 0     // device rotation clockwise (0 = portrait), from OrientationEventListener

    private val work = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private var job: Job? = null
    private val tone by lazy { runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 90) }.getOrNull() }

    val busy get() = phase != Phase.IDLE && phase != Phase.DONE && phase != Phase.ERROR

    private fun step(t: String, d: String, ms: Long) {
        title = t; detail = d; stepStart = SystemClock.elapsedRealtime(); stepTotalMs = ms
    }

    private fun beep(long: Boolean = false) {
        tone?.startTone(if (long) ToneGenerator.TONE_PROP_ACK else ToneGenerator.TONE_PROP_BEEP, if (long) 600 else 150)
    }

    fun cancel() {
        job?.cancel(); job = null
        cam?.stopRepeating()
        cam?.preview(boost = true, focus = starFocus)
        phase = Phase.IDLE; title = ""; detail = ""
    }

    fun reset() { results = emptyList(); live = null; phase = Phase.IDLE }

    /* ------------------------------------------------ star focus */

    /** Sharpness of stars in the centre: how far the brightest point-like peaks rise above the noise. */
    private fun starScore(y: Mat): Double {
        val t = Mat(); Imgproc.morphologyEx(y, t, Imgproc.MORPH_TOPHAT, Cv.ellipse(7))
        val a = Cv.floats(t); t.release(); y.release()
        a.sort()
        val n = a.size; val top = max(20, n / 4000)
        var s = 0.0; for (i in n - top until n) s += a[i]
        val med = a[n / 2].toDouble()
        val mad = Cv.median(FloatArray(n / 16) { kotlin.math.abs(a[it * 16] - a[n / 2]) }).toDouble() * 1.4826 + 1e-4
        return (s / top - med) / mad
    }

    suspend fun focusSweep(): Float? {
        val c = cam ?: return null; val caps = c.caps ?: return null
        if (!caps.manual) return null
        val mf = if (caps.minFocus > 0) caps.minFocus else 10f
        val cands = listOf(0f, 0.005f, 0.01f, 0.015f, 0.02f, 0.03f, 0.045f, 0.06f).map { it * mf }
        val iso = min(caps.isoMax, 6400)
        val exp = min(1_000_000_000L, caps.expMaxNs)
        phase = Phase.FOCUSING
        step("Focusing on the stars", "Testing ${cands.size} focus positions", cands.size * (exp / 1_000_000 + 450))
        val scores = ArrayList<Double>()
        for ((i, f) in cands.withIndex()) {
            detail = "Focus test ${i + 1} of ${cands.size}"
            // first frame after moving the lens can be soft while it settles: shoot twice at the first position
            if (i == 0) runCatching { c.shoot(Shot(exp, iso, f)) { Img.yCentre(it, 1024).release() } }
            val sc = runCatching { c.shoot(Shot(exp, iso, f)) { starScore(Img.yCentre(it, 1024)) }.first }.getOrDefault(0.0)
            scores += sc
        }
        val bi = scores.indices.maxByOrNull { scores[it] } ?: return null
        val worst = scores.minOrNull() ?: 0.0
        if (scores[bi] < 6 || scores[bi] < worst * 1.15) {
            focusNote = "No stars bright enough to focus on — using infinity"
            return 0f
        }
        // parabola through the best and its neighbours
        var f = cands[bi]
        if (bi in 1 until cands.size - 1) {
            val (y0, y1, y2) = Triple(scores[bi - 1], scores[bi], scores[bi + 1])
            val den = y0 - 2 * y1 + y2
            if (den < 0) {
                val off = 0.5 * (y0 - y2) / den
                val step = if (off < 0) cands[bi] - cands[bi - 1] else cands[bi + 1] - cands[bi]
                f = (cands[bi] + off.coerceIn(-0.5, 0.5) * step).toFloat()
            }
        }
        focusNote = "Star focus %.3f (sharpness %.0f)".format(f, scores[bi])
        return f
    }

    fun runFocusOnly() {
        if (busy) return
        job = scope.launch {
            try {
                cam?.preview(boost = true, focus = starFocus)
                delay(400)
                starFocus = focusSweep()
            } catch (e: Throwable) { focusNote = "Focus test failed: ${e.message}" }
            phase = Phase.IDLE
            cam?.preview(boost = true, focus = starFocus)
        }
    }

    /* ------------------------------------------------ exposure plan */

    private fun srgbToLin(v: Double) = if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)

    /** Returns (exposure ns, ISO). Full dark → longest exposure at ISO 3200; brighter twilight → shorter / lower. */
    private suspend fun meter(): Pair<Long, Int> {
        val c = cam!!; val caps = c.caps!!
        val maxP = caps.nightExpNs / 1e9 * caps.nightIso
        val e0 = min(500_000_000L, caps.expMaxNs); val i0 = min(1600, caps.isoMax)
        val (st, _) = runCatching { c.shoot(Shot(e0, i0, starFocus)) { Img.yStats(it) } }.getOrElse { return caps.nightExpNs to caps.nightIso }
        val (med, p98) = st
        val p0 = e0 / 1e9 * i0
        var want = maxP
        if (med > 0.03) {
            val lin = srgbToLin(med)
            want = min(want, p0 * 0.035 / lin)                         // sky/land median ≈ 0.2 after tone curve
            val l98 = srgbToLin(p98)
            if (l98 > 0.02) want = max(min(want, p0 * 0.7 / l98), want / 4)   // keep snow out of clipping (≤ 2 stops cut)
        }
        val maxT = caps.nightExpNs / 1e9
        var iso: Double; var t: Double
        if (want >= maxT * 800) { t = maxT; iso = want / maxT }
        else { iso = 800.0; t = want / iso; if (t < 0.5) { t = 0.5; iso = want / t } }
        iso = iso.coerceIn(caps.isoMin.toDouble(), caps.nightIso.toDouble())
        t = (want / iso).coerceIn(0.05, maxT)
        return (t * 1e9).roundToLong() to iso.roundToInt()
    }

    /* ------------------------------------------------ the night shot */

    fun startNight() {
        val c = cam ?: return; val caps = c.caps ?: return
        if (busy) return
        results = emptyList(); live = null
        job = scope.launch {
            val stack = NightStack()
            val people = ArrayList<Mat>()
            try {
                phase = Phase.STARTING
                step("Hands off the phone", "Starting in 3 s so the tripod settles", 3000)
                c.preview(boost = true, focus = starFocus)
                delay(1200); c.lockWhiteBalance(); delay(1800)
                if (starFocus == null) starFocus = focusSweep()
                val focus = starFocus ?: 0f

                phase = Phase.METERING
                step("Reading the light", "", 1500)
                val (expNs, iso) = meter()
                val expS = expNs / 1e9
                val n = ceil(durationSec / expS).toInt().coerceIn(3, 60)
                val rot = (caps.sensorOrientation + orientationDeg) % 360

                phase = Phase.SKY
                framesTotal = n; framesDone = 0
                step("Capturing the sky", "%d × %s at ISO %d".format(n, fmtExp(expS), iso), (n * max(expS, 1.5) * 1000).toLong())
                val received = AtomicInteger(0)
                val done = kotlinx.coroutines.CompletableDeferred<Unit>()
                val pending = AtomicInteger(0)
                c.startRepeating(Shot(expNs, iso, focus, frameNs = 1_500_000_000L),
                    onImage = { img ->
                        val k = received.incrementAndGet()
                        if (k <= n && pending.get() < 3) {
                            val bgr = Img.yuvToBgr(img)
                            pending.incrementAndGet()
                            scope.launch(work) {
                                try {
                                    val up = Img.upright(bgr, rot)
                                    stack.add(up); up.release()
                                    framesDone = stack.n
                                    stack.preview(900)?.let { p ->
                                        val z = Mat.zeros(p.size(), CvType.CV_32F)
                                        val d = Develop.develop(p, z, Look.NATURAL)
                                        live = Img.toBitmap(d); Cv.release(p, z, d)
                                    }
                                } finally {
                                    pending.decrementAndGet()
                                    if (stack.n >= n || (received.get() >= n && pending.get() == 0)) done.complete(Unit)
                                }
                            }
                        }
                        if (k == n) c.handler.post { c.stopRepeating() }
                    },
                    onResult = { r ->
                        val e = r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                        val s = r.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                        lastShot = "Camera delivered %s · ISO %d".format(fmtExp(e / 1e9), s)
                    })
                kotlinx.coroutines.withTimeoutOrNull((n * max(expS, 1.5) * 1000).toLong() + 40_000) { done.await() }
                c.stopRepeating()
                detail = "Sky: ${stack.n} frames stacked · ${stack.lastAlign}"

                if (withPeople) {
                    phase = Phase.PEOPLE_WAIT
                    c.preview(boost = true, focus = focus)
                    step("Your turn — get into the frame", "Stand 3–6 m from the phone and keep still", peopleDelay * 1000L)
                    for (s in peopleDelay downTo 1) {
                        countdown = s
                        beep(s <= 3)
                        delay(1000)
                    }
                    countdown = 0
                    phase = Phase.PEOPLE
                    step("Hold still…", "Focusing on you, then 4 quick frames", 4500)
                    val pf = c.autoFocus(phoneLight) ?: if (caps.focusCalib != 0) 1f / 4f else focus
                    val brackets = listOf(50_000_000L, 125_000_000L, 330_000_000L, 800_000_000L).map { min(it, caps.expMaxNs) }
                    val piso = min(3200, caps.isoMax)
                    for (e in brackets) {
                        val m = runCatching { c.shoot(Shot(e, piso, pf, torch = phoneLight)) { Img.yuvToBgr(it) }.first }.getOrNull() ?: continue
                        people += withContext(work) { Img.upright(m, rot) }
                    }
                    beep(true)
                    c.preview(boost = true, focus = focus)
                }

                phase = Phase.DEVELOPING
                step("Developing", "Aligning stars, finding the horizon", 25_000)
                results = withContext(work) { finish(stack, people, "NIGHT") }
                phase = Phase.DONE
                title = "Saved ${results.size} photos to Pictures/Lumen"
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                phase = Phase.ERROR; title = "Something went wrong"; detail = e.message ?: e.toString()
            } finally {
                c.stopRepeating()
                c.preview(boost = true, focus = starFocus)
                withContext(kotlinx.coroutines.NonCancellable + work) {
                    stack.release(); people.forEach { it.release() }
                }
            }
        }
    }

    /** Pro-mode photos from the phone's own camera app → same pipeline. */
    fun developImported(sky: List<Uri>, person: Uri?) {
        if (busy || sky.isEmpty()) return
        results = emptyList(); live = null
        job = scope.launch {
            val stack = NightStack(); val people = ArrayList<Mat>()
            try {
                phase = Phase.DEVELOPING
                framesTotal = sky.size; framesDone = 0
                step("Stacking your photos", "${sky.size} sky photos", sky.size * 2500L + 20_000)
                withContext(work) {
                    for ((i, u) in sky.withIndex()) {
                        detail = "Aligning photo ${i + 1} of ${sky.size}"
                        val m = Img.loadBgr(ctx, u) ?: continue
                        stack.add(m); m.release(); framesDone = stack.n
                    }
                    if (person != null) Img.loadBgr(ctx, person)?.let { people += it }
                }
                if (stack.n == 0) error("Couldn't read those photos")
                detail = "Finding the horizon, developing 3 looks"
                results = withContext(work) { finish(stack, people, "PRO") }
                phase = Phase.DONE
                title = "Saved ${results.size} photos to Pictures/Lumen"
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                phase = Phase.ERROR; title = "Couldn't develop"; detail = e.message ?: e.toString()
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + work) { stack.release(); people.forEach { it.release() } }
            }
        }
    }

    /** Stack → horizon → 3 looks (+ people) → JPEGs. Runs on the work thread. */
    private fun finish(stack: NightStack, people: List<Mat>, tag: String): List<Result> {
        val (S, sky) = stack.result()
        var personMask: Mat? = null
        var person: Mat? = null
        if (people.isNotEmpty()) {
            detail = "Finding the people"
            val land = stack.landSmallGray()
            // mask from a mid exposure (torch-lit people stand out most clearly), then pick the best-exposed frame
            val order = if (people.size >= 3) listOf(2, 1, 3, 0).filter { it < people.size } else people.indices.toList()
            for (i in order) {
                val pf = toFloat(people[i], S.cols(), S.rows())
                val m = People.mask(pf, land)
                pf.release()
                if (m != null) { personMask = m; break }
            }
            land.release()
            personMask?.let { pm ->
                var best = -1; var bestScore = Double.MAX_VALUE
                for ((i, p) in people.withIndex()) {
                    val pf = toFloat(p, S.cols(), S.rows())
                    val s = People.score(pf, pm); pf.release()
                    if (s < bestScore) { bestScore = s; best = i }
                }
                if (best >= 0) person = toFloat(people[best], S.cols(), S.rows())
            }
            if (personMask == null) detail = "Nobody lit by the light was found — saving the sky photo"
        }
        val out = ArrayList<Result>()
        val stamp = Img.newName(tag)
        for (look in Look.values()) {
            detail = "Developing ${look.label}"
            var d = Develop.develop(S, sky, look)
            val pm = personMask; val pp = person
            if (pm != null && pp != null) {
                val layer = People.develop(pp, pm, look)
                val b = People.blend(d, layer, pm); d.release(); layer.release(); d = b
            }
            val uri = Img.save(ctx, Img.jpeg(d, 95), "${stamp}_${look.label.uppercase()}")
            val th = Img.upright(d.clone(), 0, 1400)
            out += Result(look, uri, Img.toBitmap(th))
            th.release(); d.release()
        }
        Cv.release(S, sky, personMask, person)
        return out
    }

    private fun toFloat(m8: Mat, w: Int, h: Int): Mat {
        val r = if (m8.cols() != w || m8.rows() != h) Cv.resized(m8, w, h) else m8
        val f = Mat(); r.convertTo(f, CvType.CV_32FC3, 1 / 255.0)
        if (r !== m8) r.release()
        return f
    }

    companion object {
        fun fmtExp(s: Double): String = when {
            s >= 1 -> "%.0f s".format(s)
            s >= 0.3 -> "%.1f s".format(s)
            else -> "1/%d s".format((1 / s).roundToInt())
        }
    }
}
