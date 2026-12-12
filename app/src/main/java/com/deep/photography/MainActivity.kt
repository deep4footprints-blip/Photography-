package com.deep.photography

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.withContext
import org.opencv.android.OpenCVLoader

class MainActivity : ComponentActivity() {
    private val shutterEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        OpenCVLoader.initLocal()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { App(shutterEvents) }
    }

    /** Volume buttons fire the shutter, like a real camera (steadier than tapping the screen). */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (Nav.screen == Screen.CAMERA &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP)
        ) {
            if (event?.repeatCount == 0) shutterEvents.tryEmit(Unit)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}

@Composable
fun App(shutter: MutableSharedFlow<Unit>) {
    val ctx = LocalContext.current
    val cc = remember { CameraController(ctx.applicationContext) }
    val motion = remember { Motion(ctx.applicationContext) }
    var hasCam by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val perms = arrayOf(Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        hasCam = ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (res[Manifest.permission.ACCESS_FINE_LOCATION] == true || res[Manifest.permission.ACCESS_COARSE_LOCATION] == true) cc.refreshLocation()
    }
    LaunchedEffect(Unit) {
        val locOk = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasCam || !locOk) launcher.launch(perms)
    }
    var lastShot by remember { mutableStateOf<Uri?>(null) }
    LaunchedEffect(Unit) { lastShot = withContext(Dispatchers.IO) { runCatching { Store.list(ctx).firstOrNull() }.getOrNull() } }

    MaterialTheme(colorScheme = darkColorScheme(primary = Amber, background = Color.Black, surface = Color(0xFF151515))) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            when (Nav.screen) {
                Screen.CAMERA ->
                    if (hasCam) {
                        CameraScreen(
                            cc, motion, shutter, lastShot,
                            onShot = { lastShot = it },
                            onOpen = { Nav.editUri = it; Nav.screen = Screen.EDITOR }
                        )
                    } else {
                        Column(
                            Modifier.fillMaxSize().padding(24.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text("Lumen needs the camera to take photos.", color = Color.White, fontSize = 16.sp)
                            Pill("Allow camera", true) { launcher.launch(perms) }
                        }
                    }
                Screen.LIGHT -> Shell { LightScreen(Nav.lightSpot) }
                Screen.GUIDE -> Shell {
                    GuideScreen(
                        onApply = { cc.applyRecipe(it); Nav.screen = Screen.CAMERA },
                        onLight = { Nav.lightSpot = it; Nav.screen = Screen.LIGHT }
                    )
                }
                Screen.GALLERY -> Shell { GalleryScreen(onOpen = { Nav.editUri = it; Nav.screen = Screen.EDITOR }) }
                Screen.EDITOR -> {
                    val u = Nav.editUri
                    if (u != null) {
                        EditorScreen(u, onBack = { Nav.screen = Screen.GALLERY })
                    } else {
                        LaunchedEffect(Unit) { Nav.screen = Screen.GALLERY }
                    }
                }
            }
        }
        BackHandler(enabled = Nav.screen != Screen.CAMERA) {
            Nav.screen = if (Nav.screen == Screen.EDITOR) Screen.GALLERY else Screen.CAMERA
        }
    }
}

@Composable
private fun Shell(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f)) { content() }
        BottomNav()
    }
}
