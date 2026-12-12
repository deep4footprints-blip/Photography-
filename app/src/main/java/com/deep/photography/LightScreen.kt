package com.deep.photography

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

class Place(val name: String, val lat: Double, val lng: Double)

private val timeFmt = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
private val dayFmt = DateTimeFormatter.ofPattern("EEE d MMM", Locale.US)

private fun fmt(ms: Long?): String =
    if (ms == null) "—" else Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(timeFmt)

private fun range(a: Long?, b: Long?): String = "${fmt(a)} – ${fmt(b)}"

private fun inFuture(mins: Long): String = when {
    mins < 60 -> "in $mins min"
    else -> "in ${mins / 60} h ${mins % 60} min"
}

@SuppressLint("MissingPermission")
private fun locate(ctx: Context, onPlace: (Place) -> Unit) {
    val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    val last = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
        .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
        .maxByOrNull { it.time }
    if (last != null) onPlace(Place("My location", last.latitude, last.longitude))
    if (Build.VERSION.SDK_INT >= 30) {
        val provider = if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) LocationManager.GPS_PROVIDER
        else LocationManager.NETWORK_PROVIDER
        runCatching {
            lm.getCurrentLocation(provider, null, ContextCompat.getMainExecutor(ctx)) { loc ->
                if (loc != null) onPlace(Place("My location", loc.latitude, loc.longitude))
            }
        }
    }
}

@Composable
fun LightScreen(initial: Spot?) {
    val ctx = LocalContext.current
    val presets = remember { Content.spots.map { Place(it.name.substringBefore(" —"), it.lat, it.lng) } }
    var place by remember {
        mutableStateOf(initial?.let { Place(it.name.substringBefore(" —"), it.lat, it.lng) } ?: presets[0])
    }
    var dayOffset by remember { mutableIntStateOf(0) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            now = System.currentTimeMillis()
        }
    }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res.values.any { it }) locate(ctx) { place = it }
    }

    val zone = ZoneId.systemDefault()
    val date = LocalDate.now(zone).plusDays(dayOffset.toLong())
    val noonMs = date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
    val t = remember(place, dayOffset) { SunCalc.times(noonMs, place.lat, place.lng) }
    val sunNow = SunCalc.position(now, place.lat, place.lng)
    val riseMs = t.rise[SunCalc.RISE]
    val setMs = t.set[SunCalc.RISE]
    val riseBearing = riseMs?.let { SunCalc.position(it, place.lat, place.lng).bearing }
    val setBearing = setMs?.let { SunCalc.position(it, place.lat, place.lng).bearing }
    val noonAlt = SunCalc.position(t.noon, place.lat, place.lng).altitude
    val moonPhase = SunCalc.moonPhase(noonMs + 9 * 3_600_000L)
    val moonLit = SunCalc.moonLit(moonPhase)

    val events = listOf(
        "Morning blue hour" to t.rise[SunCalc.BLUE_START],
        "Morning golden hour" to t.rise[SunCalc.GOLDEN_START],
        "Sunrise" to riseMs,
        "Evening golden hour" to t.set[SunCalc.GOLDEN_END],
        "Sunset" to setMs,
        "Evening blue hour" to t.set[SunCalc.GOLDEN_START]
    )
    val next = if (dayOffset == 0) events.firstOrNull { (_, ms) -> ms != null && ms > now } else null

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 14.dp)) {
        item {
            Text("Light planner", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 14.dp))
            Text("Offline sun & moon times. The light decides the photo.", color = Muted, fontSize = 13.sp)
            SectionTitle("Where")
            LazyRow {
                item {
                    Pill("📍 My location", place.name == "My location") {
                        val granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                        if (granted) locate(ctx) { place = it }
                        else permLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                    }
                }
                items(presets) { p -> Pill(p.name, p.name == place.name) { place = p } }
            }
            SectionTitle("When")
            LazyRow {
                items((0..6).toList()) { d ->
                    val label = when (d) {
                        0 -> "Today"
                        1 -> "Tomorrow"
                        else -> LocalDate.now(zone).plusDays(d.toLong()).format(dayFmt)
                    }
                    Pill(label, d == dayOffset) { dayOffset = d }
                }
            }
        }
        item {
            Card(Modifier.padding(top = 14.dp)) {
                Text("${place.name} · ${date.format(dayFmt)}", color = Muted, fontSize = 12.sp)
                if (dayOffset == 0) {
                    Text(
                        "Now: ${SunCalc.phaseOf(sunNow.altitude)}",
                        color = Amber, fontSize = 22.sp, fontWeight = FontWeight.Bold
                    )
                    Text(
                        "Sun ${sunNow.altitude.roundToInt()}° high, toward ${sunNow.bearing.roundToInt()}° ${SunCalc.compass(sunNow.bearing)}",
                        color = Color.White, fontSize = 14.sp
                    )
                    next?.let { (label, ms) ->
                        val mins = ((ms ?: now) - now) / 60_000
                        Text("Next: $label ${inFuture(mins)} (${fmt(ms)})", color = Color.White, fontSize = 14.sp, modifier = Modifier.padding(top = 4.dp))
                    }
                }
                DayBar(place, date, zone, if (dayOffset == 0) now else null)
            }
        }
        item {
            Card {
                LightRow("🌌 Blue hour (AM)", range(t.rise[SunCalc.BLUE_START], t.rise[SunCalc.GOLDEN_START]), Color(0xFF6FA8FF))
                LightRow("🌅 Golden hour (AM)", range(t.rise[SunCalc.GOLDEN_START], t.rise[SunCalc.GOLDEN_END]), Amber)
                LightRow(
                    "☀ Sunrise", fmt(riseMs) + (riseBearing?.let { "  ·  ${it.roundToInt()}° ${SunCalc.compass(it)}" } ?: ""),
                    Color.White
                )
                LightRow("Solar noon", "${fmt(t.noon)}  ·  sun ${noonAlt.roundToInt()}° high (harsh)", Muted)
                LightRow(
                    "☀ Sunset", fmt(setMs) + (setBearing?.let { "  ·  ${it.roundToInt()}° ${SunCalc.compass(it)}" } ?: ""),
                    Color.White
                )
                LightRow("🌇 Golden hour (PM)", range(t.set[SunCalc.GOLDEN_END], t.set[SunCalc.GOLDEN_START]), Amber)
                LightRow("🌌 Blue hour (PM)", range(t.set[SunCalc.GOLDEN_START], t.set[SunCalc.BLUE_START]), Color(0xFF6FA8FF))
            }
        }
        item {
            Card {
                Text("🌙 ${SunCalc.moonName(moonPhase)} · ${(moonLit * 100).roundToInt()}% lit tonight", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    when {
                        moonLit < 0.3 -> "Dark sky: good for stars. Use the Stars recipe."
                        moonLit < 0.7 -> "Some moonlight: stars are best after moonset or before moonrise."
                        else -> "Bright moon: fewer stars, but moonlit snow peaks look great (Night mode)."
                    },
                    color = Muted, fontSize = 13.sp
                )
            }
        }
        item {
            Card {
                Text("Mountain reality check", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    "These times are for a flat horizon. In deep valleys (Chitkul, Sangla) ridges hide the sun, so direct light arrives later and leaves earlier. " +
                        "High peaks keep the light longest, which is why snow summits glow after the valley falls into shade. " +
                        "Use the sunrise/sunset direction to work out which peak faces the light.",
                    color = Muted, fontSize = 13.sp
                )
            }
            Text(" ", modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
private fun LightRow(label: String, value: String, color: Color) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = color, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Text(value, color = Color.White, fontSize = 13.sp)
    }
}

/** 24-hour strip coloured by light quality, with a marker for now. */
@Composable
private fun DayBar(place: Place, date: LocalDate, zone: ZoneId, now: Long?) {
    val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
    val colors = remember(place, date) {
        (0 until 144).map { i ->
            val alt = SunCalc.position(start + i * 600_000L, place.lat, place.lng).altitude
            when {
                alt < -6 -> Color(0xFF0B1026)
                alt < -4 -> Color(0xFF2F5BD3)
                alt < 6 -> Color(0xFFFFA726)
                else -> Color(0xFF8EC9FF)
            }
        }
    }
    Column(Modifier.padding(top = 12.dp)) {
        Canvas(Modifier.fillMaxWidth().height(22.dp)) {
            val w = size.width / colors.size
            colors.forEachIndexed { i, c -> drawRect(c, Offset(i * w, 0f), Size(w + 1f, size.height)) }
            if (now != null) {
                val f = ((now - start) / 86_400_000f).coerceIn(0f, 1f)
                drawRect(Color.White, Offset(f * size.width - 2f, -4f), Size(4f, size.height + 8f))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            listOf("12a", "6a", "12p", "6p", "12a").forEach { Text(it, color = Muted, fontSize = 10.sp) }
        }
    }
}
