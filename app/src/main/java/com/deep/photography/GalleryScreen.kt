package com.deep.photography

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import java.util.Locale
import kotlin.math.abs

@Composable
fun GalleryScreen(onOpen: (Uri) -> Unit) {
    val ctx = LocalContext.current
    var photos by remember { mutableStateOf<List<Uri>?>(null) }
    LaunchedEffect(Unit) { photos = withContext(Dispatchers.IO) { Store.list(ctx) } }
    Column(Modifier.fillMaxSize()) {
        Text("Photos", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(14.dp))
        val list = photos
        when {
            list == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Amber) }
            list.isEmpty() -> Text("No photos yet. Go shoot something beautiful.", color = Muted, modifier = Modifier.padding(14.dp))
            else -> LazyVerticalGrid(GridCells.Fixed(3), Modifier.fillMaxSize()) {
                items(list) { uri ->
                    AsyncImage(
                        model = uri, contentDescription = null, contentScale = ContentScale.Crop,
                        modifier = Modifier.aspectRatio(1f).padding(1.dp).clickable { onOpen(uri) }
                    )
                }
            }
        }
    }
}

@Composable
fun EditorScreen(uri: Uri, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val roll = remember(uri) { Store.roll(ctx, uri) }
    val mode = remember(uri) { Store.modeOf(ctx, uri) }
    val origUri = remember(uri) { Store.originalOf(ctx, uri) }
    var src by remember { mutableStateOf<Mat?>(null) }
    var original by remember { mutableStateOf<Bitmap?>(null) }
    var shown by remember { mutableStateOf<Bitmap?>(null) }
    var p by remember { mutableStateOf(EditParams(straighten = abs(roll) > 0.3f)) }
    var look by remember { mutableStateOf("Natural") }
    var showOriginal by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf("") }

    LaunchedEffect(uri) {
        val b = withContext(Dispatchers.IO) { Store.loadBitmap(ctx, uri, 1400) }
        if (b == null) {
            info = "Couldn't open this photo."
        } else {
            original = b
            src = withContext(Dispatchers.Default) { Editor.bitmapToRgb(b) }
            if (origUri != null) {
                withContext(Dispatchers.IO) { Store.loadBitmap(ctx, origUri, 1400) }?.let { original = it }
            }
        }
    }
    LaunchedEffect(p, src) {
        val s = src ?: return@LaunchedEffect
        delay(60)
        shown = withContext(Dispatchers.Default) {
            val m = Editor.render(s, p, roll)
            val bmp = Editor.rgbToBitmap(m)
            m.release()
            bmp
        }
    }

    Column(Modifier.fillMaxSize().background(Color.Black)) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Pill("← Back") { onBack() }
            Spacer(Modifier.weight(1f))
            Pill("Share") {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "image/jpeg"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                ctx.startActivity(Intent.createChooser(send, "Share photo"))
            }
            Pill("Delete") { confirmDelete = true }
        }
        Box(
            Modifier.fillMaxWidth().weight(1f).pointerInput(Unit) {
                detectTapGestures(onPress = {
                    showOriginal = true
                    tryAwaitRelease()
                    showOriginal = false
                })
            },
            contentAlignment = Alignment.Center
        ) {
            val bmp = if (showOriginal) original else (shown ?: original)
            if (bmp != null) {
                Image(bmp.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
            } else {
                CircularProgressIndicator(color = Amber)
            }
            Text(
                if (showOriginal) (if (origUri != null) "Camera original (no Lumen look)" else "Original")
                else if (origUri != null) "Hold to see the camera original" else "Hold to compare",
                color = Color.White, fontSize = 11.sp,
                modifier = Modifier.align(Alignment.TopCenter).padding(6.dp).background(Color(0x66000000)).padding(horizontal = 6.dp, vertical = 2.dp)
            )
            if (mode.isNotEmpty()) {
                Text(mode, color = Muted, fontSize = 10.sp, modifier = Modifier.align(Alignment.TopEnd).padding(6.dp))
            }
        }
        if (info.isNotEmpty()) Text(info, color = Amber, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 12.dp))

        LazyRow(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
            item {
                Pill("✨ Auto", look == "Auto") {
                    val s = src
                    if (s != null) {
                        look = "Auto"
                        scope.launch {
                            val a = withContext(Dispatchers.Default) { Editor.auto(s) }
                            p = a.copy(straighten = p.straighten, rotate = p.rotate)
                        }
                    }
                }
            }
            items(Looks.all) { (name, params) ->
                Pill(name, look == name) {
                    look = name
                    p = params.copy(straighten = p.straighten, rotate = p.rotate)
                }
            }
        }

        Column(Modifier.fillMaxWidth().height(230.dp).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Pill(
                    if (abs(roll) > 0.05f) String.format(Locale.US, "Straighten (%.1f°)", abs(roll)) else "Straighten",
                    p.straighten, enabled = abs(roll) > 0.05f
                ) { p = p.copy(straighten = !p.straighten) }
                Pill("Mono", p.mono) { p = p.copy(mono = !p.mono) }
                Pill("Reset") { look = "Natural"; p = EditParams(straighten = p.straighten) }
            }
            EditSlider("Exposure", p.exposure, -1f..1f) { p = p.copy(exposure = it) }
            EditSlider("Contrast", p.contrast, -1f..1f) { p = p.copy(contrast = it) }
            EditSlider("Highlights", p.highlights, -1f..1f) { p = p.copy(highlights = it) }
            EditSlider("Shadows", p.shadows, -1f..1f) { p = p.copy(shadows = it) }
            EditSlider("Warmth", p.warmth, -1f..1f) { p = p.copy(warmth = it) }
            EditSlider("Tint", p.tint, -1f..1f) { p = p.copy(tint = it) }
            EditSlider("Saturation", p.saturation, -1f..1f) { p = p.copy(saturation = it) }
            EditSlider("Clarity / dehaze", p.clarity, 0f..1f) { p = p.copy(clarity = it) }
            EditSlider("Rotate", p.rotate / 10f, -1f..1f) { p = p.copy(rotate = it * 10f) }
        }

        Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.Center) {
            if (saving) {
                CircularProgressIndicator(color = Amber)
            } else {
                Pill("💾 Save as new photo", true) {
                    saving = true
                    scope.launch {
                        val newUri = withContext(Dispatchers.Default) {
                            val full = Store.loadBitmap(ctx, uri, 4608) ?: return@withContext null
                            val rgb = Editor.bitmapToRgb(full)
                            full.recycle()
                            val out = Editor.render(rgb, p, roll)
                            rgb.release()
                            val bgr = Mat()
                            Imgproc.cvtColor(out, bgr, Imgproc.COLOR_RGB2BGR)
                            out.release()
                            val bytes = Stacker.encodeJpeg(bgr, 96)
                            bgr.release()
                            Store.saveJpeg(ctx, bytes, Store.newName("EDIT"))
                        }
                        saving = false
                        if (newUri != null) {
                            Store.putMeta(ctx, newUri, 0f, "EDIT")
                            Toast.makeText(ctx, "Saved to Pictures/Lumen (original kept)", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(ctx, "Save failed", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete this photo?") },
            text = { Text(if (origUri != null) "This photo and its camera original will be removed from your phone." else "It will be removed from your phone.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    origUri?.let { Store.delete(ctx, it) }
                    if (Store.delete(ctx, uri)) onBack() else info = "Couldn't delete (Android may need your permission in Gallery)."
                }) { Text("Delete", color = Color(0xFFFF6B6B)) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun EditSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Color.White, fontSize = 12.sp, modifier = Modifier.width(110.dp))
        Slider(
            value = value, onValueChange = onChange, valueRange = range,
            colors = SliderDefaults.colors(thumbColor = Amber, activeTrackColor = Amber),
            modifier = Modifier.weight(1f)
        )
        Text(String.format(Locale.US, "%+.0f", value * 100), color = Muted, fontSize = 11.sp, modifier = Modifier.width(36.dp))
    }
}
