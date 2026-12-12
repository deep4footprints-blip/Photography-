package com.deep.photography

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun GuideScreen(onApply: (Recipe) -> Unit, onLight: (Spot) -> Unit) {
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 14.dp)) {
        item {
            Text("Shoot better", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 14.dp))
            Text("Recipes set up the camera for you. Tap one, then shoot.", color = Muted, fontSize = 13.sp)
            SectionTitle("How Smart works")
            Card {
                Text(
                    "Twice a second Smart reads the viewfinder (brightness, clipped highlights and shadows, snow, sky vs subject, colour warmth, motion, faces) " +
                        "plus the sensor's real ISO and shutter speed. Then it sets EV, white balance and how to shoot:",
                    color = Color(0xFFDDDDDD), fontSize = 13.sp
                )
                listOf(
                    "❄ Snow → +0.7 EV so snow stays white",
                    "◐ High contrast / 🌄 backlit → HDR+ (3 exposures fused)",
                    "🌙 Low light / ✦ very dark → Night stack (6–8 frames), unless something is moving",
                    "☺ Faces → focuses and meters on the face, lifts exposure if the face is dark",
                    "🌅 Golden hour → daylight white balance so the warm glow isn't 'corrected' away",
                    "Highlights clipping → lowers EV step by step until they're back",
                    "Tilted shot → auto-levelled after capture (Auto-level)",
                    "Every photo is then developed (Look: Vivid / Natural): black point, shadow lift, highlight roll-off, local contrast, vibrance, scene grade, sharpening. The untouched camera original is kept in Pictures/Lumen/Originals."
                ).forEach { Text("• $it", color = Color(0xFFDDDDDD), fontSize = 13.sp, modifier = Modifier.padding(vertical = 2.dp)) }
                Text("Tap the SMART badge to lock its current choice. Your EV slider still adds on top.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
            }
            SectionTitle(if (Device.isNordCe4) "Your OnePlus Nord CE4" else "OnePlus Nord CE4 tips")
            Card {
                Device.nordCe4Tips.forEach { Text("• $it", color = Color(0xFFDDDDDD), fontSize = 13.sp, modifier = Modifier.padding(vertical = 3.dp)) }
            }
            SectionTitle("Shot recipes")
        }
        items(Content.recipes) { r -> RecipeCard(r, onApply) }
        item { SectionTitle("Your trip: Shimla → Kinnaur") }
        items(Content.spots) { s ->
            Card {
                Text(s.name, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Text("Best: ${s.best}", color = Amber, fontSize = 12.sp, modifier = Modifier.padding(bottom = 4.dp))
                s.shots.forEach { Text("• $it", color = Color(0xFFDDDDDD), fontSize = 13.sp, modifier = Modifier.padding(vertical = 2.dp)) }
                Row(Modifier.padding(top = 8.dp)) { Pill("☀ Light times here") { onLight(s) } }
            }
        }
        item { SectionTitle("10 rules for better photos, always") }
        items(Content.rules.withIndex().toList()) { (i, rule) ->
            Text("${i + 1}. $rule", color = Color(0xFFDDDDDD), fontSize = 14.sp, modifier = Modifier.padding(vertical = 5.dp))
        }
        item { SectionTitle("Cold & mountain field tips") }
        items(Content.fieldTips) { tip ->
            Text("• $tip", color = Color(0xFFDDDDDD), fontSize = 14.sp, modifier = Modifier.padding(vertical = 4.dp))
        }
        item { Text(" ", modifier = Modifier.height(30.dp)) }
    }
}

@Composable
private fun RecipeCard(r: Recipe, onApply: (Recipe) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Card(Modifier.clickable { open = !open }) {
        Row(Modifier.fillMaxWidth()) {
            Text(r.title, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Text(if (open) "▲" else "▼", color = Muted, fontSize = 13.sp)
        }
        Text(r.use, color = Muted, fontSize = 12.sp)
        if (open) {
            r.tips.forEach { Text("• $it", color = Color(0xFFDDDDDD), fontSize = 13.sp, modifier = Modifier.padding(vertical = 3.dp)) }
        }
        Row(Modifier.padding(top = 8.dp)) {
            Pill("Use this setup → ${r.mode.label}", true) { onApply(r) }
        }
    }
}
