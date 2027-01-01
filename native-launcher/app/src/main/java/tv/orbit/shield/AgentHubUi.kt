package tv.orbit.shield

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp

@Composable
internal fun AgentInputBar(
    first: Modifier,
    keyboardFocus: FocusRequester,
    draft: String,
    engine: String,
    speak: () -> Unit,
    type: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HubButton(CompactIcon.Mic, tr(R.string.agent_hub_voice), first.weight(1f).fillMaxHeight(),
            engine, featured = true, onClick = speak)
        HubButton(CompactIcon.Keyboard, tr(if (draft.isEmpty()) R.string.agent_hub_write else R.string.agent_hub_draft),
            Modifier.weight(1f).fillMaxHeight().focusRequester(keyboardFocus), onClick = type)
    }
}

@Composable
internal fun AgentExamples(run: (String) -> Unit) {
    val downloads = tr(R.string.agent_hub_downloads)
    val player = tr(R.string.agent_hub_player)
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HubButton(CompactIcon.Download, downloads, Modifier.weight(1f).fillMaxHeight()) { run(downloads) }
        HubButton(CompactIcon.Play, player, Modifier.weight(1f).fillMaxHeight()) { run(player) }
    }
}
