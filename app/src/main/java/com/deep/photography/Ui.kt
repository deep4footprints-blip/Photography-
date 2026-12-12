package com.deep.photography

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ExecutionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

val Amber = Color(0xFFFFB300)
val Muted = Color(0xFF9A9A9A)
val CardBg = Color(0xFF121212)
val Good = Color(0xFF4CFF7A)

enum class Screen { CAMERA, LIGHT, GUIDE, GALLERY, EDITOR }

/** App-wide navigation state (single activity, no nav library needed). */
object Nav {
    var screen by mutableStateOf(Screen.CAMERA)
    var editUri by mutableStateOf<Uri?>(null)
    var lightSpot by mutableStateOf<Spot?>(null)
    var cleanLensShown by mutableStateOf(false)
}

suspend fun <T> ListenableFuture<T>.await(): T = suspendCancellableCoroutine { cont ->
    addListener({
        try {
            cont.resume(get())
        } catch (e: ExecutionException) {
            cont.resumeWithException(e.cause ?: e)
        } catch (e: Throwable) {
            cont.resumeWithException(e)
        }
    }, Runnable::run)
}

@Composable
fun Pill(text: String, selected: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    Text(
        text,
        color = when {
            !enabled -> Color(0x55FFFFFF)
            selected -> Color.Black
            else -> Color.White
        },
        fontSize = 13.sp,
        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
        maxLines = 1,
        modifier = Modifier
            .padding(horizontal = 3.dp)
            .clip(RoundedCornerShape(50))
            .background(if (selected) Amber else Color(0x2EFFFFFF))
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 12.dp, vertical = 7.dp)
    )
}

@Composable
fun SectionTitle(text: String) {
    Text(
        text.uppercase(), color = Amber, fontSize = 12.sp, fontWeight = FontWeight.Bold,
        letterSpacing = 1.5.sp, modifier = Modifier.padding(top = 20.dp, bottom = 8.dp)
    )
}

@Composable
fun Card(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(CardBg)
            .padding(14.dp)
    ) { content() }
}

@Composable
fun BottomNav() {
    Row(
        Modifier
            .fillMaxWidth()
            .background(Color.Black)
            .padding(vertical = 8.dp, horizontal = 6.dp)
    ) {
        Pill("◉ Camera", Nav.screen == Screen.CAMERA) { Nav.screen = Screen.CAMERA }
        Pill("☀ Light", Nav.screen == Screen.LIGHT) { Nav.lightSpot = null; Nav.screen = Screen.LIGHT }
        Pill("📖 Guide", Nav.screen == Screen.GUIDE) { Nav.screen = Screen.GUIDE }
        Pill("▦ Photos", Nav.screen == Screen.GALLERY) { Nav.screen = Screen.GALLERY }
    }
}
