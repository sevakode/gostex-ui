package tv.orbit.shield

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text

internal val AgentRead.prompt get() = when (this) {
    AgentRead.APPS -> R.string.gostex_agent_read_apps
    AgentRead.GAMES -> R.string.gostex_agent_read_games
    AgentRead.MOVIES -> R.string.gostex_agent_read_movies
    AgentRead.DOWNLOADS -> R.string.gostex_agent_read_downloads
    AgentRead.PLAYER -> R.string.gostex_agent_read_player
}

internal val AgentAccessMode.title get() = when (this) {
    AgentAccessMode.CHAT -> R.string.gostex_agent_access_chat
    AgentAccessMode.ASK -> R.string.gostex_agent_access_ask
    AgentAccessMode.ALLOW -> R.string.gostex_agent_access_allow
}

private val AgentAccessMode.detail get() = when (this) {
    AgentAccessMode.CHAT -> R.string.gostex_agent_access_chat_detail
    AgentAccessMode.ASK -> R.string.gostex_agent_access_ask_detail
    AgentAccessMode.ALLOW -> R.string.gostex_agent_access_allow_detail
}

@Composable
internal fun AgentAccessDialog(current: AgentAccessMode, close: (AgentAccessMode?) -> Unit) {
    AgentDialog({ close(null) }) {
        val focus = remember { FocusRequester() }
        Text(tr(R.string.gostex_agent_access), color = Color.White, fontSize = 18.sp)
        Text(tr(R.string.gostex_agent_access_note), color = Color.White, fontSize = 14.sp, lineHeight = 19.sp)
        for (mode in AgentAccessMode.entries) {
            val selected = mode == current
            SettingRow(tr(mode.title), tr(mode.detail),
                if (selected) Modifier.focusRequester(focus) else Modifier,
                isSelected = selected, trailing = if (selected) "✓" else "") { close(mode) }
        }
        val details = remember { mutableStateOf(false) }
        SettingRow(tr(R.string.agent_hub_details), trailing = if (details.value) "−" else "+") {
            details.value = !details.value
        }
        if (details.value) {
            Text(tr(R.string.gostex_agent_reads), color = Color(0xFFC1C1C6), fontSize = 14.sp, lineHeight = 19.sp)
            Text(tr(R.string.gostex_agent_access_history), color = Color(0xFFC1C1C6), fontSize = 14.sp, lineHeight = 19.sp)
        }
        SettingRow(tr(R.string.back)) { close(null) }
        LaunchedEffect(current) {
            withFrameNanos { }
            focus.requestFocus()
        }
    }
}
