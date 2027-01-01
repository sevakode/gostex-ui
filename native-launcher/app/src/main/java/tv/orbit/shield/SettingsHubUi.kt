package tv.orbit.shield

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.Surface
import androidx.tv.material3.Text

internal const val VOICE_SHORTCUT = "agent.voiceShortcut"

@Composable
internal fun rememberVoiceShortcut(): Boolean {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("orbit", 0) }
    fun read() = prefs.readBooleanOrDefault(VOICE_SHORTCUT, true)
    var visible by remember(prefs) { mutableStateOf(read()) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == VOICE_SHORTCUT) visible = read()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        visible = read()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return visible
}

@Composable
internal fun HubButton(
    icon: CompactIcon, title: String, modifier: Modifier = Modifier,
    detail: String = "", featured: Boolean = false, suffix: String = "", onClick: () -> Unit,
) {
    Surface(
        onClick = onClick, modifier = modifier.touchSurface(onClick = onClick),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(10.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (featured) Color(0xFF252B18) else Color(0xFF212124),
            contentColor = if (featured) Color(0xFFCCFF00) else Color(0xFFF5F5F5),
            focusedContainerColor = Color(0xFFCCFF00), focusedContentColor = Color(0xFF0A0A0A)
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f)
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = if (featured) 68.dp else 54.dp)
            .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val tint = LocalContentColor.current
            CompactGlyph(icon, Modifier.size(if (featured) 28.dp else 22.dp), tint)
            Column(Modifier.weight(1f)) {
                Text(title, color = tint, fontSize = if (featured) 18.sp else 15.sp,
                    lineHeight = if (featured) 22.sp else 19.sp, fontWeight = FontWeight.SemiBold)
                if (detail.isNotBlank()) Text(detail, color = tint.copy(alpha = .81f), fontSize = 13.sp, lineHeight = 17.sp)
            }
            if (suffix.isNotBlank()) Text(suffix, color = tint.copy(alpha = .8f), fontSize = 13.sp)
        }
    }
}

private val groups = listOf(
    "homeOptions" to CompactIcon.Layout, "appearanceGroup" to CompactIcon.Contrast,
    "mediaGroup" to CompactIcon.Play, "controller" to CompactIcon.Control,
    "localeGroup" to CompactIcon.Clock, "systemGroup" to CompactIcon.Settings
)
internal val hubRoutes = listOf("gostexAgent") + groups.map { it.first } + "updates"

@Composable
internal fun SettingsHub(version: String, focus: (String) -> Modifier, open: (String) -> Unit) {
    HubButton(CompactIcon.Mic, tr(R.string.gostex_agent_title), focus("gostexAgent"),
        detail = tr(R.string.hub_tagline), featured = true) { open("gostexAgent") }
    for (pair in groups.chunked(2)) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((route, icon) in pair) {
                val title = if (route == "homeOptions") R.string.hub_home else settingsTitle(route)
                HubButton(icon, tr(title), focus(route).weight(1f).fillMaxHeight()) { open(route) }
            }
        }
    }
    HubButton(CompactIcon.Update, tr(R.string.hub_updates), focus("updates"), suffix = version) { open("updates") }
}

@Composable
internal fun VoiceShortcut(activity: MainActivity, onClick: () -> Unit) {
    if (rememberVoiceShortcut()) {
        CompactIconButton(CompactIcon.Mic, tr(R.string.agent_hub_voice),
            Modifier.focusRequester(activity.voiceShortcutFocus), active = true, onClick = onClick)
    }
}
