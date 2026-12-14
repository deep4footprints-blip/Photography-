package com.deep.photography

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.OrientationEventListener
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.opencv.android.OpenCVLoader
import kotlin.math.roundToInt

val Amber = Color(0xFFFFB300)
val Dim = Color(0x99FFFFFF)
val CardBg = Color(0xFF111111)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        OpenCVLoader.initLocal()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { App() }
    }
}

enum class Tab(val label: String) { NIGHT("Night"), DEVELOP("Develop Pro photos"), GUIDE("Guide") }

@Composable
fun App() {
    val ctx = LocalContext.current
    var hasCam by remember { mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { hasCam = it }
    LaunchedEffect(Unit) { if (!hasCam) launcher.launch(Manifest.permission.CAMERA) }
    val scope = rememberCoroutineScope()
    val ctl = remember { NightController(ctx.applicationContext, scope) }
    var tab by remember { mutableStateOf(Tab.NIGHT) }

    DisposableEffect(Unit) {
        val l = object : OrientationEventListener(ctx) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                ctl.orientationDeg = ((o + 45) / 90 * 90) % 360
            }
        }
        l.enable()
        onDispose { l.disable() }
    }

    Column(Modifier.fillMaxSize().background(Color.Black).statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("LUMEN", color = Amber, fontWeight = FontWeight.Bold, letterSpacing = 3.sp, fontSize = 15.sp)
            Spacer(Modifier.width(14.dp))
            Tab.values().forEach { t -> Pill(t.label, tab == t, enabled = !ctl.busy) { tab = t } }
        }
        Box(Modifier.weight(1f)) {
            when (tab) {
                Tab.NIGHT -> if (hasCam) NightScreen(ctl) else Center("Camera permission is needed for night shots.\nThe Develop tab works without it.")
                Tab.DEVELOP -> DevelopScreen(ctl)
                Tab.GUIDE -> GuideScreen()
            }
            if (ctl.results.isNotEmpty() && ctl.phase == Phase.DONE) ResultsOverlay(ctl)
        }
    }
}

@Composable
fun Center(text: String) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) { Text(text, color = Dim, fontSize = 15.sp) }
}

@Composable
fun Pill(text: String, selected: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    Text(
        text,
        color = when { !enabled -> Color(0x55FFFFFF); selected -> Color.Black; else -> Color.White },
        fontSize = 13.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal, maxLines = 1,
        modifier = Modifier.padding(horizontal = 3.dp).clip(RoundedCornerShape(50))
            .background(if (selected) Amber else Color(0x2EFFFFFF))
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 12.dp, vertical = 7.dp)
    )
}

/* ------------------------------------------------------------------ Night */

@Composable
fun NightScreen(ctl: NightController) {
    val ctx = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var texture by remember { mutableStateOf<SurfaceTexture?>(null) }
    var openError by remember { mutableStateOf("") }
    var resumed by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }

    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) resumed = true
            if (e == Lifecycle.Event.ON_PAUSE) { resumed = false }
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    LaunchedEffect(texture, resumed) {
        val st = texture
        if (st != null && resumed) {
            val cam = NightCamera(ctx.applicationContext)
            ctl.cam = cam
            try {
                cam.open(st)
                cam.preview(boost = true, focus = ctl.starFocus)
                openError = if (cam.caps?.manual == false) "This camera doesn't allow manual long exposures — use the Develop tab." else ""
            } catch (e: Throwable) { openError = "Camera: ${e.message}" }
        }
    }
    DisposableEffect(texture, resumed) {
        onDispose {
            if (ctl.busy) ctl.cancel()
            ctl.cam?.shutdown(); ctl.cam = null
        }
    }

    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().aspectRatio(3f / 4f).background(Color(0xFF050505))) {
            AndroidView(factory = { c ->
                TextureView(c).apply {
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) { texture = s }
                        override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
                        override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean { texture = null; return true }
                        override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
                    }
                }
            }, modifier = Modifier.fillMaxSize())
            ctl.live?.let { bmp ->
                if (ctl.phase == Phase.SKY || ctl.phase == Phase.DEVELOPING)
                    Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            }
            ThirdsGrid()
            if (ctl.countdown > 0) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("${ctl.countdown}", color = Amber, fontSize = 120.sp, fontWeight = FontWeight.Bold)
            }
            Column(Modifier.align(Alignment.TopStart).padding(10.dp)) {
                SkyStatus()
                if (ctl.lastShot.isNotEmpty() && ctl.busy) Text(ctl.lastShot, color = Dim, fontSize = 11.sp)
            }
        }
        if (ctl.busy || ctl.phase == Phase.ERROR) ProgressPanel(ctl) else Controls(ctl, openError)
    }
}

@Composable
fun ThirdsGrid() {
    androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
        val c = Color(0x33FFFFFF)
        for (i in 1..2) {
            drawLine(c, androidx.compose.ui.geometry.Offset(size.width * i / 3, 0f), androidx.compose.ui.geometry.Offset(size.width * i / 3, size.height), 2f)
            drawLine(c, androidx.compose.ui.geometry.Offset(0f, size.height * i / 3), androidx.compose.ui.geometry.Offset(size.width, size.height * i / 3), 2f)
        }
    }
}

@Composable
fun SkyStatus() {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(60_000); now = System.currentTimeMillis() } }
    // Kalpa / Kinnaur by default — the trip location
    val lat = 31.54; val lng = 78.26
    val phase = SunCalc.moonPhase(now); val lit = (SunCalc.moonLit(phase) * 100).roundToInt()
    val alt = SunCalc.moonAltitude(now, lat, lng)
    val next = SunCalc.nextMoonCross(now, lat, lng)
    val sun = SunCalc.position(now, lat, lng).altitude
    val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
    val moon = if (alt > 0) "Moon up ($lit%)" + (next?.let { " · sets ${fmt.format(java.util.Date(it.first))}" } ?: "")
    else "Moon down" + (next?.let { " · rises ${fmt.format(java.util.Date(it.first))}" } ?: "")
    val sky = when { sun > -6 -> "Twilight"; sun > -12 -> "Nautical dusk"; sun > -18 -> "Almost dark"; else -> "Dark" }
    Text("$sky · $moon", color = Color.White, fontSize = 12.sp,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(Color(0x88000000)).padding(horizontal = 8.dp, vertical = 4.dp))
}

@Composable
fun Controls(ctl: NightController, err: String) {
    val caps = ctl.cam?.caps
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 8.dp)) {
        if (err.isNotEmpty()) Text(err, color = Color(0xFFFF7766), fontSize = 13.sp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Sky time", color = Dim, fontSize = 13.sp, modifier = Modifier.width(78.dp))
            listOf(60 to "1 min", 120 to "2 min", 180 to "3 min").forEach { (s, l) -> Pill(l, ctl.durationSec == s) { ctl.durationSec = s } }
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("People", color = Dim, fontSize = 13.sp, modifier = Modifier.width(78.dp))
            Pill("Sky only", !ctl.withPeople) { ctl.withPeople = false }
            Pill("Sky + us", ctl.withPeople) { ctl.withPeople = true }
        }
        if (ctl.withPeople) {
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Light", color = Dim, fontSize = 13.sp, modifier = Modifier.width(78.dp))
                Pill("Phone light", ctl.phoneLight) { ctl.phoneLight = true }
                Pill("Own torch", !ctl.phoneLight) { ctl.phoneLight = false }
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Walk-in", color = Dim, fontSize = 13.sp, modifier = Modifier.width(78.dp))
                listOf(5, 10, 15).forEach { s -> Pill("$s s", ctl.peopleDelay == s) { ctl.peopleDelay = s } }
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Focus", color = Dim, fontSize = 13.sp, modifier = Modifier.width(78.dp))
            Pill(if (ctl.starFocus == null) "★ Auto on stars" else "★ Re-test") { ctl.runFocusOnly() }
            ctl.starFocus?.let { f ->
                Pill("−") { ctl.starFocus = (f - 0.02f).coerceAtLeast(0f); ctl.cam?.preview(true, ctl.starFocus) }
                Pill("+") { ctl.starFocus = f + 0.02f; ctl.cam?.preview(true, ctl.starFocus) }
            }
        }
        if (ctl.focusNote.isNotEmpty()) Text(ctl.focusNote, color = Dim, fontSize = 11.sp, modifier = Modifier.padding(start = 78.dp, top = 2.dp))
        Spacer(Modifier.height(10.dp))
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Box(
                Modifier.size(76.dp).clip(CircleShape).border(4.dp, Color.White, CircleShape).padding(7.dp).clip(CircleShape)
                    .background(if (caps?.manual == true) Amber else Color.DarkGray)
                    .clickable(enabled = caps?.manual == true) { ctl.startNight() },
                contentAlignment = Alignment.Center
            ) { Text("★", color = Color.Black, fontSize = 28.sp) }
        }
        Text(
            if (ctl.withPeople) "Phone on a tripod, nobody in frame. Tap ★ — sky first (${ctl.durationSec / 60} min), then you get ${ctl.peopleDelay} s to walk in."
            else "Phone on a tripod. Tap ★ and don't touch it for ${ctl.durationSec / 60} min.",
            color = Dim, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp)
        )
        caps?.let { Text(it.summary(), color = Color(0x66FFFFFF), fontSize = 10.sp, modifier = Modifier.padding(top = 10.dp)) }
    }
}

@Composable
fun ProgressPanel(ctl: NightController) {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(Unit) { while (true) { now = SystemClock.elapsedRealtime(); delay(100) } }
    val el = (now - ctl.stepStart).coerceAtLeast(0)
    val total = ctl.stepTotalMs
    val frac = if (total > 0) (el.toFloat() / total).coerceIn(0f, 0.99f) else 0f
    Column(Modifier.fillMaxWidth().padding(16.dp)) {
        Text(ctl.title, color = if (ctl.phase == Phase.ERROR) Color(0xFFFF7766) else Color.White, fontSize = 19.sp, fontWeight = FontWeight.Bold)
        if (ctl.detail.isNotEmpty()) Text(ctl.detail, color = Dim, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
        if (ctl.phase != Phase.ERROR) {
            Spacer(Modifier.height(14.dp))
            Box(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(Color(0x33FFFFFF))) {
                Box(Modifier.fillMaxWidth(frac).height(8.dp).clip(RoundedCornerShape(4.dp)).background(Amber))
            }
            Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                Text(mmss(el), color = Color.White, fontSize = 14.sp)
                Spacer(Modifier.weight(1f))
                if (ctl.phase == Phase.SKY) Text("frame ${ctl.framesDone} of ${ctl.framesTotal}", color = Dim, fontSize = 14.sp)
                Spacer(Modifier.weight(1f))
                Text(if (total > 0) "≈ ${mmss((total - el).coerceAtLeast(0))} left" else "", color = Dim, fontSize = 14.sp)
            }
            if (ctl.phase == Phase.SKY) Text("Don't touch the phone. Stars build up in the preview.", color = Dim, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp))
        }
        Spacer(Modifier.height(16.dp))
        Pill(if (ctl.phase == Phase.ERROR) "OK" else "Cancel") { ctl.cancel() }
    }
}

fun mmss(ms: Long): String { val s = (ms / 1000).toInt(); return "%d:%02d".format(s / 60, s % 60) }

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ResultsOverlay(ctl: NightController) {
    val ctx = LocalContext.current
    val res = ctl.results
    val pager = rememberPagerState { res.size }
    Column(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(pager, Modifier.weight(1f).fillMaxWidth()) { i ->
            Box(Modifier.fillMaxSize()) {
                Image(res[i].thumb.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                Text(res[i].look.label, color = Amber, fontWeight = FontWeight.Bold, fontSize = 16.sp,
                    modifier = Modifier.align(Alignment.TopStart).padding(12.dp).clip(RoundedCornerShape(8.dp)).background(Color(0x99000000)).padding(horizontal = 10.dp, vertical = 4.dp))
            }
        }
        Text(ctl.title + " · swipe for the other looks", color = Dim, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp))
        Row(Modifier.padding(10.dp)) {
            Pill("Open in Photos") {
                res.getOrNull(pager.currentPage)?.uri?.let { u ->
                    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, "image/jpeg").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                }
            }
            Pill("Share") {
                res.getOrNull(pager.currentPage)?.uri?.let { u ->
                    runCatching { ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share")) }
                }
            }
            Pill("New shot", true) { ctl.reset() }
        }
    }
}

/* ------------------------------------------------------------------ Develop */

@Composable
fun DevelopScreen(ctl: NightController) {
    var sky by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var person by remember { mutableStateOf<Uri?>(null) }
    val pickSky = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(40)) { if (it.isNotEmpty()) sky = it }
    val pickPerson = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { person = it }
    if (ctl.busy || ctl.phase == Phase.ERROR) { ProgressPanel(ctl); return }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Shot the stars in OnePlus Pro mode? Stack and develop them here.", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Text("Same framing, tripod, 4–15 photos. Stars are aligned, the mountain stays sharp, satellites vanish.", color = Dim, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
        Spacer(Modifier.height(16.dp))
        Pill(if (sky.isEmpty()) "1 · Pick sky photos" else "1 · ${sky.size} sky photos ✓", sky.isNotEmpty()) {
            pickSky.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        Spacer(Modifier.height(10.dp))
        Pill(if (person == null) "2 · Optional: people photo (same framing, torch-lit)" else "2 · People photo ✓", person != null) {
            pickPerson.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        if (person != null) Text("Clear people photo", color = Dim, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp, start = 6.dp).clickable { person = null })
        Spacer(Modifier.height(18.dp))
        Pill("3 · Develop Natural · Vivid · Dramatic", sky.isNotEmpty(), enabled = sky.isNotEmpty()) { ctl.developImported(sky, person) }
        Spacer(Modifier.height(24.dp))
        Text("Pro-mode settings that work on the Nord CE4", color = Amber, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        Text(
            "ISO 3200 · shutter 10 s · focus at the far end (∞, the setting that gave you sharp stars) · WB 4000–4600 K · " +
                "2 s self-timer · take 8 in a row without moving the phone.\nPeople: same tripod spot, ISO 3200, 1/4–1/2 s, light them with a phone torch from 2–3 m, stand 4+ m away.",
            color = Dim, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp)
        )
    }
}

/* ------------------------------------------------------------------ Guide */

@Composable
fun GuideScreen() {
    val items = listOf(
        "Before you start" to "Tripod or a rock — the phone must not move for 2 minutes. Lens wiped. Screen brightness down. Nobody in the frame for the sky part.",
        "Framing Kinner Kailash" to "Put the ridge on the lower third line so two-thirds is sky. Keep street lamps out of the frame — one lamp washes out half the stars.",
        "What the app does" to "Tests 8 focus positions on the stars and keeps the sharpest. Reads the light. Then shoots back-to-back 10 s exposures at ISO 3200 (no gaps), aligns the stars frame by frame (they drift and rotate), keeps the mountain from the un-aligned frames so it stays razor sharp, drops each pixel's brightest sample (satellites, planes) and develops three looks.",
        "People" to "After the sky, you get a countdown to walk in. Stand 3–6 m from the phone, side by side, still for 3 seconds. The phone light (or a friend's torch held high, 45° to the side) lights you; the app finds you, develops you separately and places you under the stars.",
        "Best times in Kalpa (mid-Dec)" to "Darkest: after moonset (see the moon line on the viewfinder). Alpenglow on the peak ≈ 17:15–17:35, then blue hour ≈ 17:35–18:00 — Kinner Kailash with the first stars; the app shortens exposures automatically. Mornings are back-lit (the sun rises behind the range).",
        "If a result looks soft" to "Re-run ★ focus on a clear night, or tap + / − to nudge it. Wind shake shows as doubled stars — shelter the tripod.",
        "No manual exposure?" to "If the app says the camera blocks long exposures, shoot in OnePlus Pro mode (see Develop tab settings) and develop the photos in the Develop tab — same processing."
    )
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        items.forEach { (t, b) ->
            Column(Modifier.fillMaxWidth().padding(vertical = 5.dp).clip(RoundedCornerShape(14.dp)).background(CardBg).padding(14.dp)) {
                Text(t, color = Amber, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Text(b, color = Color.White, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
}
