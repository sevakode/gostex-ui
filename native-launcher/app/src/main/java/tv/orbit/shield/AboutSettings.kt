package tv.orbit.shield

import android.view.KeyEvent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun AboutSettings(initialFocus: FocusRequester) {
    val apk = LocalContext.current.applicationInfo.sourceDir
    val documents by produceState<Result<List<ReleaseDocument>>?>(null, apk) {
        value = withContext(Dispatchers.IO) { runCatching { ReleaseDocument.index(apk) } }
    }
    var reading by remember { mutableStateOf<ReleaseDocument?>(null) }
    var privacy by remember { mutableStateOf(false) }
    SettingRow(tr(R.string.about_privacy), modifier = Modifier.focusRequester(initialFocus)) { privacy = true }
    Text(tr(R.string.about_licenses), Modifier.padding(top = 10.dp), color = Color(0xFFC1C1C6),
        fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    val entries = documents?.getOrNull()
    if (entries == null) LoadingNotice(documents != null)
    else for (entry in entries) SettingRow(entry.title()) { reading = entry }
    reading?.let { entry ->
        DocumentReader(entry.title(), { reading = null }) {
            val text by produceState<Result<String>?>(null, apk, entry) {
                value = withContext(Dispatchers.IO) { runCatching { entry.read(apk) } }
            }
            val content = text?.getOrNull()
            if (content == null) LoadingNotice(text != null)
            else Text(content, color = Color.White, fontSize = 16.sp, lineHeight = 23.sp)
        }
    }
    if (privacy) {
        DocumentReader(tr(R.string.about_privacy), { privacy = false }) {
            PrivacyParagraph(R.string.about_local_title, R.string.about_local_body)
            PrivacyParagraph(R.string.about_network_title, R.string.about_network_body)
            PrivacyParagraph(R.string.about_browser_title, R.string.about_browser_body)
            PrivacyParagraph(R.string.about_assistant_title, R.string.about_assistant_body)
            PrivacyParagraph(R.string.about_updates_title, R.string.about_updates_body)
        }
    }
}

@Composable
private fun ReleaseDocument.title() = when (label) {
    ReleaseDocument.DESCRIPTIONS -> tr(R.string.about_game_descriptions)
    ReleaseDocument.SERVER_SOURCE -> tr(R.string.about_torrserver_source)
    ReleaseDocument.SERVER_LICENSE -> tr(R.string.about_torrserver_license)
    else -> label
}

@Composable
private fun LoadingNotice(failed: Boolean) {
    Text(tr(if (failed) R.string.about_read_error else R.string.about_loading), color = Color.White, fontSize = 15.sp)
}

@Composable
private fun PrivacyParagraph(title: Int, body: Int) {
    Text(tr(title), color = Color(0xFFCCFF00), fontSize = 17.sp, fontWeight = FontWeight.Bold)
    Text(tr(body), Modifier.padding(top = 5.dp, bottom = 18.dp), color = Color.White,
        fontSize = 17.sp, lineHeight = 24.sp)
}

@Composable
private fun DocumentReader(title: String, dismiss: () -> Unit, content: @Composable () -> Unit) {
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val close = remember { FocusRequester() }
        val scroll = rememberScrollState()
        val scope = rememberCoroutineScope()
        Column(Modifier.fillMaxWidth(.82f).fillMaxHeight(.86f).background(Color(0xFF101011))
            .padding(horizontal = 30.dp, vertical = 22.dp).onPreviewKeyEvent {
                val key = it.nativeKeyEvent
                val fraction = when (key.keyCode) {
                    KeyEvent.KEYCODE_DPAD_DOWN -> .33f
                    KeyEvent.KEYCODE_DPAD_UP -> -.33f
                    KeyEvent.KEYCODE_PAGE_DOWN -> .9f
                    KeyEvent.KEYCODE_PAGE_UP -> -.9f
                    else -> return@onPreviewKeyEvent false
                }
                if (key.action == KeyEvent.ACTION_DOWN) {
                    scope.launch { scroll.scrollBy(scroll.viewportSize * fraction) }
                }
                true
            }) {
            Text(title, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(16.dp))
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll)) { content() }
            Spacer(Modifier.height(16.dp))
            Canvas(Modifier.fillMaxWidth().height(3.dp).background(Color(0xFF353537))) {
                val extent = scroll.maxValue
                if (extent > 0 && extent != Int.MAX_VALUE) {
                    val progress = (scroll.value + scroll.viewportSize).toFloat() / (extent + scroll.viewportSize)
                    drawRect(Color(0xFFCCFF00), size = size.copy(width = size.width * progress))
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(tr(R.string.about_read_hint), Modifier.weight(1f), color = Color(0xFFC1C1C6), fontSize = 15.sp)
                Action(tr(R.string.close), Modifier.focusRequester(close), onClick = dismiss)
            }
        }
        LaunchedEffect(Unit) { withFrameNanos { }; close.requestFocus() }
    }
}
