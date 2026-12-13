package com.deep.photography

import android.graphics.Bitmap
import android.media.MediaActionSound
import android.net.Uri
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@Composable
fun CameraScreen(
    cc: CameraController,
    motion: Motion,
    shutter: SharedFlow<Unit>,
    lastShot: Uri?,
    onShot: (Uri) -> Unit,
    onOpen: (Uri) -> Unit
) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val previewView = remember {
        PreviewView(ctx).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    val sound = remember { MediaActionSound().apply { load(MediaActionSound.SHUTTER_CLICK) } }
    var busy by remember { mutableStateOf<String?>(null) }
    var countdown by remember { mutableIntStateOf(0) }
    var live by remember { mutableStateOf<Live?>(null) }
    var focusPoint by remember { mutableStateOf<Offset?>(null) }
    var locked by remember { mutableStateOf(false) }
    var review by remember { mutableStateOf<Review?>(null) }
    var flashBlack by remember { mutableStateOf(false) }
    var faces by remember { mutableStateOf<List<FaceBox>>(emptyList()) }
    val prevGray = remember { arrayOfNulls<ByteArray>(1) }

    LaunchedEffect(Unit) { cc.start(owner, previewView) }

    DisposableEffect(Unit) {
        motion.start()
        cc.shakeProbe = { motion.shake }
        val listener = object : OrientationEventListener(ctx) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                cc.targetRotation = when (o) {
                    in 45 until 135 -> Surface.ROTATION_270
                    in 135 until 225 -> Surface.ROTATION_180
                    in 225 until 315 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
            }
        }
        listener.enable()
        onDispose {
            listener.disable()
            motion.stop()
            cc.stop()
        }
    }

    // Live scene analysis of what the lens sees, twice a second. Feeds the histogram, hints and the Smart engine.
    LaunchedEffect(Unit) {
        var tick = 0
        var lastFaceMeter = 0L
        while (isActive) {
            delay(500)
            if (busy != null) continue
            val bmp: Bitmap = runCatching { previewView.bitmap }.getOrNull() ?: continue
            val vw = previewView.width.toFloat()
            val vh = previewView.height.toFloat()
            val nominal = (motion.roll - motion.deviation).roundToInt()
            val smart = cc.mode == Mode.SMART
            val findFaces = smart && tick % 2 == 0
            tick++
            val result = withContext(Dispatchers.Default) {
                val small = Bitmap.createScaledBitmap(bmp, 96, 128, true)
                val f = if (findFaces) Smart.faces(bmp, nominal) else null
                val l = Coach.live(small)
                val (stats, gray) = Smart.analyze(small, prevGray[0], nominal, f ?: faces)
                prevGray[0] = gray
                if (small !== bmp) small.recycle()
                bmp.recycle()
                Triple(l, stats, f)
            }
            live = result.first
            result.third?.let { faces = it }
            if (smart) {
                val stats = result.second
                val d = Smart.decide(stats, cc.sceneEv(), cc.sunAltitude(), motion.shake)
                cc.onSmart(d, stats)
                val face = faces.maxByOrNull { it.r }
                val now = System.currentTimeMillis()
                if (face != null && now - lastFaceMeter > 2500 && vw > 0f) {
                    lastFaceMeter = now
                    cc.faceMeter(face.x * vw, face.y * vh)
                }
            } else if (faces.isNotEmpty()) {
                faces = emptyList()
            }
        }
    }

    val shoot: () -> Unit = shoot@{
        if (busy != null || countdown > 0) return@shoot
        scope.launch {
            try {
                val startDelay = if (cc.mode == Mode.STARS) maxOf(cc.timer, 3) else cc.timer
                for (s in startDelay downTo 1) {
                    countdown = s
                    delay(1000)
                }
                countdown = 0
                val stack = cc.multiFrame
                val dim = cc.mode == Mode.SMART && (cc.sceneEv() ?: 10f) < 7f
                if (cc.steady || stack || dim) {
                    busy = "Hold still…"
                    motion.waitSteady(if (cc.mode == Mode.STARS) 4000 else if (stack) 2500 else 1500)
                }
                val roll = motion.deviation
                busy = if (stack) "Capturing…" else null
                sound.play(MediaActionSound.SHUTTER_CLICK)
                flashBlack = true
                val shot = cc.capture(roll) { msg -> busy = msg }
                busy = null
                if (shot != null) {
                    val left = if (shot.straightened) 0f else roll
                    Store.putMeta(ctx, shot.uri, left, cc.mode.name)
                    onShot(shot.uri)
                    review = Coach.review(ctx, shot.uri, left, cc.mode, shot.how, shot.straightened, roll)
                }
            } catch (e: Exception) {
                cc.message = "Capture failed: ${e.message}"
            } finally {
                busy = null
                countdown = 0
            }
        }
    }

    val developPro: (List<Uri>) -> Unit = dev@{ uris ->
        if (busy != null) return@dev
        scope.launch {
            try {
                busy = "Developing…"
                val shot = cc.developImported(uris) { msg -> busy = msg }
                busy = null
                if (shot != null) {
                    Store.putMeta(ctx, shot.uri, 0f, "STARS")
                    onShot(shot.uri)
                    review = Review(shot.uri, listOf(shot.how, "Open Photos to see all 4 looks"), true)
                } else {
                    cc.message = "Couldn't read those photos."
                }
            } catch (e: Throwable) {
                cc.message = "Develop failed: ${e.message}"
            } finally {
                busy = null
            }
        }
    }

    LaunchedEffect(Unit) { shutter.collect { shoot() } }
    LaunchedEffect(flashBlack) { if (flashBlack) { delay(90); flashBlack = false } }
    LaunchedEffect(review) { if (review != null) { delay(7000); review = null } }
    LaunchedEffect(cc.message) { if (cc.message != null) { delay(4000); cc.message = null } }
    LaunchedEffect(focusPoint, locked) { if (focusPoint != null && !locked) { delay(1500); focusPoint = null } }

    Column(Modifier.fillMaxSize().background(Color.Black)) {
        // ---------------- top bar: shooting aids
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 6.dp, horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Pill(cc.look.label, cc.look != LookStyle.OFF, enabled = cc.mode != Mode.PRO && cc.mode.ext == null) { cc.cycleLook() }
            if (cc.hasFlash) {
                val f = when (cc.flash) {
                    androidx.camera.core.ImageCapture.FLASH_MODE_AUTO -> "⚡Auto"
                    androidx.camera.core.ImageCapture.FLASH_MODE_ON -> "⚡On"
                    else -> "⚡Off"
                }
                Pill(f) { cc.cycleFlash() }
            }
            Pill(cc.grid.label, cc.grid != Grid.OFF) {
                cc.grid = Grid.entries[(cc.grid.ordinal + 1) % Grid.entries.size]
            }
            Pill("⏱ ${cc.timer}s", cc.timer > 0) {
                cc.timer = when (cc.timer) { 0 -> 2; 2 -> 5; 5 -> 10; else -> 0 }
            }
            Pill("Level", cc.showLevel) { cc.showLevel = !cc.showLevel }
            Pill("Steady", cc.steady) { cc.steady = !cc.steady }
            Pill("Auto-level", cc.autoStraighten) { cc.autoStraighten = !cc.autoStraighten }
            Pill("Keep original", cc.keepOriginal, enabled = cc.lookActive) { cc.keepOriginal = !cc.keepOriginal }
            Pill("MAX MP", cc.highRes, enabled = cc.mode == Mode.PHOTO || cc.mode == Mode.PRO || cc.mode == Mode.SMART) { cc.toggleHighRes() }
            if (cc.mode == Mode.NIGHT && cc.minFocus > 0f) {
                Pill("∞ Focus", cc.infinityFocus) {
                    cc.infinityFocus = !cc.infinityFocus
                    cc.applyManual()
                }
            }
        }

        // ---------------- viewfinder (4:3 = exactly what the photo will contain)
        Box(Modifier.fillMaxWidth().aspectRatio(3f / 4f)) {
            AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())

            Canvas(Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val line = Color(0x73FFFFFF)
                fun lines(a: Float, b: Float) {
                    drawLine(line, Offset(w * a, 0f), Offset(w * a, h), 1.5f)
                    drawLine(line, Offset(w * b, 0f), Offset(w * b, h), 1.5f)
                    drawLine(line, Offset(0f, h * a), Offset(w, h * a), 1.5f)
                    drawLine(line, Offset(0f, h * b), Offset(w, h * b), 1.5f)
                }
                when (cc.grid) {
                    Grid.THIRDS -> lines(1 / 3f, 2 / 3f)
                    Grid.PHI -> lines(0.382f, 0.618f)
                    Grid.CROSS -> {
                        drawLine(line, Offset(w / 2 - 40f, h / 2), Offset(w / 2 + 40f, h / 2), 2f)
                        drawLine(line, Offset(w / 2, h / 2 - 40f), Offset(w / 2, h / 2 + 40f), 2f)
                    }
                    Grid.OFF -> {}
                }
                if (cc.showLevel && abs(motion.pitch) < 60f) {
                    val dev = motion.deviation
                    val ok = abs(dev) < 1f
                    val c = if (ok) Good else Amber
                    val center = Offset(w / 2, h / 2)
                    rotate(-motion.roll, center) {
                        drawLine(c, Offset(w / 2 - w * 0.26f, h / 2), Offset(w / 2 + w * 0.26f, h / 2), if (ok) 5f else 3f)
                    }
                    rotate(-(motion.roll - dev), center) {
                        drawLine(Color.White, Offset(w / 2 - w * 0.36f, h / 2), Offset(w / 2 - w * 0.29f, h / 2), 3f)
                        drawLine(Color.White, Offset(w / 2 + w * 0.29f, h / 2), Offset(w / 2 + w * 0.36f, h / 2), 3f)
                    }
                }
                focusPoint?.let { drawCircle(if (locked) Good else Amber, 64f, it, style = Stroke(3f)) }
                faces.forEach { f ->
                    val r = (f.r * w).coerceAtLeast(30f)
                    drawRoundRect(
                        Good, Offset(f.x * w - r, f.y * h - r * 1.15f), Size(2 * r, 2.3f * r),
                        CornerRadius(18f, 18f), style = Stroke(3f)
                    )
                }
            }

            // gestures: tap = focus + meter, long-press = lock, pinch = zoom
            Box(
                Modifier.fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onTap = { o ->
                                focusPoint = o
                                locked = false
                                cc.focusAt(o.x, o.y, false)
                            },
                            onLongPress = { o ->
                                focusPoint = o
                                locked = true
                                cc.focusAt(o.x, o.y, true)
                            }
                        )
                    }
                    .pointerInput(Unit) {
                        detectTransformGestures { _, _, zoomChange, _ ->
                            if (zoomChange != 1f) cc.setZoomRatio(cc.zoom * zoomChange)
                        }
                    }
            )

            // top-left: level readout / lock badge; top-right: histogram
            Column(Modifier.align(Alignment.TopStart).padding(8.dp)) {
                if (cc.showLevel && abs(motion.pitch) < 60f) {
                    val dev = abs(motion.deviation)
                    Text(
                        String.format(Locale.US, "%.1f°", dev),
                        color = if (dev < 1f) Good else Color.White, fontSize = 12.sp,
                        modifier = Modifier.background(Color(0x66000000), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
                if (locked) {
                    Text(
                        "AE/AF LOCK", color = Color.Black, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(top = 4.dp).background(Good, RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
            live?.let { Histogram(it, Modifier.align(Alignment.TopEnd).padding(8.dp)) }

            // top-centre: messages
            Column(Modifier.align(Alignment.TopCenter).padding(top = 40.dp, start = 24.dp, end = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (cc.mode == Mode.SMART) {
                    val ev = cc.smartEv + cc.evIndex * cc.evStep
                    val evTxt = if (kotlin.math.abs(ev) > 0.05f) String.format(Locale.US, " · EV %+.1f", ev) else ""
                    Column(
                        Modifier.padding(bottom = 6.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xCC000000))
                            .clickable { cc.smartFrozen = !cc.smartFrozen }.padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            "${if (cc.smartFrozen) "🔒" else "◎"} SMART · ${cc.scene.icon} ${cc.scene.label}$evTxt · ${cc.plan.label}",
                            color = if (cc.plan == Plan.SINGLE) Color.White else Amber, fontSize = 12.sp, fontWeight = FontWeight.Bold
                        )
                        if (cc.smartWhy.isNotEmpty()) Text(cc.smartWhy, color = Muted, fontSize = 11.sp, textAlign = TextAlign.Center)
                    }
                }
                if (!Nav.cleanLensShown) {
                    Text(
                        "🧽 Wipe your lens first. Smudges cause most hazy, flary phone photos.  (tap to hide)",
                        color = Color.Black, fontSize = 13.sp, textAlign = TextAlign.Center,
                        modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(Amber)
                            .clickable { Nav.cleanLensShown = true }.padding(10.dp)
                    )
                }
                cc.message?.let {
                    Text(
                        it, color = Color.White, fontSize = 13.sp, textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 6.dp).background(Color(0xCC8B0000), RoundedCornerShape(10.dp)).padding(10.dp)
                    )
                }
            }

            // bottom: post-shot review, otherwise live coaching hint
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(8.dp)) {
                val r = review
                if (r != null) {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xE6101010))
                            .clickable { onOpen(r.uri) }.padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AsyncImage(
                            model = r.uri, contentDescription = null, contentScale = ContentScale.Crop,
                            modifier = Modifier.size(52.dp).clip(RoundedCornerShape(8.dp))
                        )
                        Column(Modifier.padding(start = 10.dp).weight(1f)) {
                            r.tips.forEach {
                                Text(it, color = if (r.good) Good else Color.White, fontSize = 12.sp)
                            }
                            Text("Tap to edit →", color = Amber, fontSize = 11.sp)
                        }
                    }
                } else if (busy == null) {
                    val l = live
                    val hint = if (l != null) Coach.hint(l, cc, motion.shake) else null
                    if (hint != null) {
                        Text(
                            hint.text, color = Color.Black, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.align(Alignment.CenterHorizontally).clip(RoundedCornerShape(50))
                                .background(Color(0xE6FFFFFF))
                                .clickable { hint.mode?.let { cc.selectMode(it) } }
                                .padding(horizontal = 14.dp, vertical = 7.dp)
                        )
                    }
                }
            }

            if (busy != null) {
                Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = Amber)
                        Spacer(Modifier.height(12.dp))
                        Text(busy ?: "", color = Color.White, fontSize = 15.sp, textAlign = TextAlign.Center, lineHeight = 22.sp)
                    }
                }
            }
            if (countdown > 0) {
                Text(
                    "$countdown", color = Color.White, fontSize = 96.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.align(Alignment.Center)
                )
            }
            if (flashBlack) Box(Modifier.fillMaxSize().background(Color.Black))
        }

        // ---------------- controls
        Column(Modifier.fillMaxWidth().weight(1f)) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                ZoomRow(cc)
                LazyRow(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    items(cc.availableModes) { m -> Pill(m.label, m == cc.mode) { cc.selectMode(m) } }
                }
                Text(
                    cc.mode.blurb + if (cc.captureMp.isNotEmpty()) "  ·  ${cc.captureMp}" else "",
                    color = Muted, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 10.dp)
                )
                when (cc.mode) {
                    Mode.PRO -> ProPanel(cc)
                    Mode.STARS -> StarsPanel(cc) { uris -> developPro(uris) }
                    else -> EvRow(cc)
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier.size(54.dp).clip(RoundedCornerShape(10.dp)).border(1.dp, Color(0x66FFFFFF), RoundedCornerShape(10.dp))
                        .clickable { if (lastShot != null) onOpen(lastShot) else Nav.screen = Screen.GALLERY }
                ) {
                    if (lastShot != null) {
                        AsyncImage(model = lastShot, contentDescription = "Last photo", contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    }
                }
                Box(
                    Modifier.size(78.dp).border(4.dp, Color.White, CircleShape).padding(8.dp).clip(CircleShape)
                        .background(if (busy != null) Muted else if (cc.multiFrame) Amber else Color.White)
                        .clickable { shoot() }
                )
                Pill("⟲ Flip") { cc.flipLens() }
            }
            Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.Center) {
                Pill("☀ Light") { Nav.lightSpot = null; Nav.screen = Screen.LIGHT }
                Pill("📖 Guide") { Nav.screen = Screen.GUIDE }
                Pill("▦ Photos") { Nav.screen = Screen.GALLERY }
            }
        }
    }
}

@Composable
private fun Histogram(l: Live, modifier: Modifier) {
    Canvas(modifier.size(width = 96.dp, height = 44.dp).background(Color(0x66000000), RoundedCornerShape(6.dp))) {
        val bw = size.width / l.hist.size
        l.hist.forEachIndexed { i, v ->
            val bh = v * size.height
            drawRect(Color(0xCCFFFFFF), Offset(i * bw, size.height - bh), Size(bw, bh))
        }
        if (l.clipHigh > 0.02f) drawRect(Color.Red, Offset(size.width - 5f, 0f), Size(5f, size.height))
        if (l.clipLow > 0.04f) drawRect(Color(0xFF4FC3F7), Offset(0f, 0f), Size(5f, size.height))
    }
}

@Composable
private fun ZoomRow(cc: CameraController) {
    val stops = buildList {
        if (cc.minZoom < 0.95f) add(cc.minZoom)
        add(1f)
        listOf(2f, 3f, 5f, 10f).forEach { if (cc.maxZoom >= it) add(it) }
    }
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        stops.forEach { z ->
            val label = if (z < 1f) String.format(Locale.US, "%.1fx", z) else "${z.roundToInt()}x"
            Pill(label, abs(cc.zoom - z) < 0.05f) { cc.setZoomRatio(z) }
        }
        Text(String.format(Locale.US, "  %.1fx", cc.zoom), color = Muted, fontSize = 11.sp)
    }
}

@Composable
private fun EvRow(cc: CameraController) {
    if (cc.evStep <= 0f || cc.evMax <= cc.evMin) return
    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("EV", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        Slider(
            value = cc.evIndex.toFloat(),
            onValueChange = { cc.setEv(it.roundToInt()) },
            valueRange = cc.evMin.toFloat()..cc.evMax.toFloat(),
            steps = (cc.evMax - cc.evMin - 1).coerceAtLeast(0),
            colors = SliderDefaults.colors(thumbColor = Amber, activeTrackColor = Amber),
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
        )
        Text(
            String.format(Locale.US, "%+.1f", cc.evIndex * cc.evStep),
            color = Color.White, fontSize = 13.sp, modifier = Modifier.width(40.dp)
        )
        Pill("0") { cc.setEv(0) }
    }
}

private val isoStops = listOf(50, 100, 200, 400, 800, 1600, 3200, 6400)
private val shutterStops = listOf(
    1_000_000_000L / 4000, 1_000_000_000L / 2000, 1_000_000_000L / 1000, 1_000_000_000L / 500,
    1_000_000_000L / 250, 1_000_000_000L / 125, 1_000_000_000L / 60, 1_000_000_000L / 30,
    1_000_000_000L / 15, 1_000_000_000L / 8, 1_000_000_000L / 4, 1_000_000_000L / 2,
    1_000_000_000L, 2_000_000_000L, 4_000_000_000L, 8_000_000_000L
)

private fun shutterLabel(ns: Long): String =
    if (ns >= 1_000_000_000L) "${ns / 1_000_000_000L}s" else "1/${(1e9 / ns).roundToLong()}"

@Composable
private fun ProPanel(cc: CameraController) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 6.dp)) {
        if (!cc.proSupported) {
            Text("This camera doesn't expose manual sensor controls to apps.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(6.dp))
            return@Column
        }
        val isoR = cc.isoRange
        val shR = cc.shutterRange
        ProRow("ISO") {
            Pill("Auto", cc.iso == null) { cc.iso = null; cc.applyManual() }
            isoStops.filter { isoR == null || it in isoR.lower..isoR.upper }.forEach { v ->
                Pill("$v", cc.iso == v) { cc.iso = v; cc.applyManual() }
            }
        }
        ProRow("Shutter") {
            Pill("Auto", cc.shutterNs == null) { cc.shutterNs = null; cc.applyManual() }
            shutterStops.filter { shR == null || it in shR.lower..shR.upper }.forEach { v ->
                Pill(shutterLabel(v), cc.shutterNs == v) { cc.shutterNs = v; cc.applyManual() }
            }
        }
        if ((cc.iso == null) != (cc.shutterNs == null)) {
            Text("Manual exposure uses both ISO and shutter; set the other one too.", color = Amber, fontSize = 11.sp, modifier = Modifier.padding(start = 8.dp))
        }
        ProRow("WB") {
            WB.entries.forEach { w -> Pill(w.label, cc.wb == w) { cc.wb = w; cc.applyManual() } }
        }
        if (cc.minFocus > 0f) {
            ProRow("Focus") {
                Pill("Auto", cc.focusDist == null) { cc.focusDist = null; cc.applyManual() }
                Pill("∞", cc.focusDist == 0f) { cc.focusDist = 0f; cc.applyManual() }
            }
            val fd = cc.focusDist
            if (fd != null) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("far", color = Muted, fontSize = 11.sp)
                    Slider(
                        value = fd, onValueChange = { cc.focusDist = it; cc.applyManual() },
                        valueRange = 0f..cc.minFocus,
                        colors = SliderDefaults.colors(thumbColor = Amber, activeTrackColor = Amber),
                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                    )
                    Text("near", color = Muted, fontSize = 11.sp)
                }
            }
        }
    }
}

private fun openPhoneCamera(ctx: android.content.Context) {
    val pm = ctx.packageManager
    val launch = listOf("com.oplus.camera", "com.oneplus.camera", "com.android.camera")
        .firstNotNullOfOrNull { pm.getLaunchIntentForPackage(it) }
        ?: android.content.Intent(android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
    runCatching { ctx.startActivity(launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

@Composable
private fun StarsPanel(cc: CameraController, onDevelop: (List<Uri>) -> Unit) {
    val ctx = LocalContext.current
    val plan = cc.astroPlan()
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia(10)
    ) { uris -> if (uris.isNotEmpty()) onDevelop(uris) }
    val maxExp = cc.shutterRange?.upper
    val limited = maxExp == null || maxExp < 2_000_000_000L
    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)) {
        // ---- Best route on phones that cap apps' exposure (most OnePlus/Samsung)
        Column(
            Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(12.dp))
                .background(if (limited) Color(0xFF2A1F00) else Color(0xFF151515)).padding(10.dp)
        ) {
            Text(
                if (limited) "★ Best stars: shoot in OnePlus Pro mode, develop here" else "★ Pro-mode route (often still the best)",
                color = Amber, fontSize = 13.sp, fontWeight = FontWeight.Bold
            )
            if (maxExp != null) {
                Text(
                    "This phone lets apps expose at most ${shutterLabel(maxExp)} per frame; its own Pro mode goes to 30 s.",
                    color = Color.White, fontSize = 11.sp
                )
            }
            Text(
                "Pro mode: 1x lens · Shutter 15 s (longer = star streaks) · ISO 3200 · Focus ∞ · WB 4000K · 12.5MP (not 50MP) · 3 s timer · phone resting still · no lamps in frame. Take 4–6 identical shots without moving the phone, then develop them together.",
                color = Color(0xFFDDDDDD), fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp)
            )
            Row(Modifier.padding(top = 6.dp)) {
                Pill("📷 Open phone camera") { openPhoneCamera(ctx) }
                Pill("✨ Develop Pro photos", true) {
                    picker.launch(
                        androidx.activity.result.PickVisualMediaRequest(
                            androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly
                        )
                    )
                }
            }
            Text("Pick 1 shot, or several of the same scene to stack them (less noise).", color = Muted, fontSize = 10.sp)
        }

        // ---- In-app capture
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
            Text("In-app", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.width(58.dp))
            listOf(30 to "30 s", 60 to "1 min", 120 to "2 min", 180 to "3 min").forEach { (sec, label) ->
                Pill(label, cc.astroSeconds == sec) { cc.astroSeconds = sec }
            }
        }
        Text(
            if (plan.manual) "${shutterLabel(plan.expNs)} × ${plan.frames} frames · ISO ${plan.iso} · stacked + denoised"
            else "No manual exposure for apps here: Lumen will stack ${plan.frames} auto frames (weak for stars).",
            color = Muted, fontSize = 11.sp, modifier = Modifier.padding(top = 2.dp)
        )
        Text(cc.skyStatus(), color = Color.White, fontSize = 12.sp, modifier = Modifier.padding(top = 2.dp))
        if (cc.minFocus > 0f) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Focus", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.width(58.dp))
                Text("∞", color = Muted, fontSize = 12.sp)
                Slider(
                    value = cc.astroFocus,
                    onValueChange = { cc.astroFocus = it; cc.applyManual() },
                    valueRange = 0f..minOf(0.6f, cc.minFocus),
                    colors = SliderDefaults.colors(thumbColor = Amber, activeTrackColor = Amber),
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                )
                Pill("Reset") { cc.astroFocus = 0f; cc.applyManual() }
            }
        }
    }
}

@Composable
private fun ProRow(label: String, content: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.width(58.dp).padding(start = 6.dp))
        Row(Modifier.horizontalScroll(rememberScrollState())) { content() }
    }
}
