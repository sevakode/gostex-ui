package tv.orbit.shield

import android.media.session.PlaybackState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import java.util.Locale
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

internal sealed interface AgentLocalCommand {
    data class Open(val tab: String) : AgentLocalCommand
    data object Downloads : AgentLocalCommand
    data object Player : AgentLocalCommand
}

private val localSpaces = Regex(" +")

/** Match whole utterances only. Never extract a target or action from free text. */
internal fun parseAgentLocalCommand(text: String): AgentLocalCommand? {
    if (text.length !in 1..96) return null
    val phrase = text.trim(' ').removePrefix("¿").removePrefix("¡").trimEnd('?', '.', '!').trim(' ')
        .lowercase(Locale.ROOT).replace('’', '\'').replace('ё', 'е')
        .replace('é', 'e').replace('á', 'a').replace(localSpaces, " ")
    return when (phrase) {
        "открой главную", "на главную", "домой", "open home", "go home", "abre inicio", "ir al inicio" ->
            AgentLocalCommand.Open("home")
        "открой библиотеку", "open library", "open the library", "abre biblioteca", "abre la biblioteca" ->
            AgentLocalCommand.Open("library")
        "открой приложения", "open apps", "open applications", "abre apps", "abre aplicaciones",
        "abre las aplicaciones" -> AgentLocalCommand.Open("apps")
        "открой медиа", "открой фильмы", "открой медиатеку", "open media", "open movies",
        "abre medios", "abre peliculas", "abre películas" -> AgentLocalCommand.Open("movies")
        "открой загрузки", "open downloads", "open the downloads", "abre descargas", "abre las descargas" ->
            AgentLocalCommand.Open("downloads")
        "что качается", "что сейчас качается", "что скачивается", "что загружается", "скорость загрузки",
        "какая скорость загрузки", "статус загрузки", "what's downloading", "what is downloading",
        "download speed", "download status", "que se descarga", "que se esta descargando",
        "velocidad de descarga", "estado de la descarga" -> AgentLocalCommand.Downloads
        "что играет", "что сейчас играет", "что воспроизводится", "что сейчас воспроизводится",
        "what's playing", "what is playing", "now playing", "que se reproduce", "que se esta reproduciendo",
        "que esta sonando", "que suena" -> AgentLocalCommand.Player
        else -> null
    }
}

internal fun localDownload(jobs: List<TorrDownloadJob>): TorrDownloadJob? =
    jobs.firstOrNull { it.state == "running" }
        ?: jobs.firstOrNull { it.state == "finalizing" }
        ?: jobs.firstOrNull { it.state == "queued" }
        ?: jobs.firstOrNull { it.state == "paused" }

// Player metadata sometimes contains the stream URL instead of a human-readable title.
private val unsafeLocalLabel = Regex("""[/\\@=?]|(?i:magnet:|bearer\s|%2f|%5c)|[\p{Cc}\p{Cf}]""")
internal fun localStatusLabel(text: String): String? =
    text.takeIf { it.length in 1..512 && !unsafeLocalLabel.containsMatchIn(it) }?.trim()?.ifEmpty { null }

// Never include a file name, stream URL, player title or app name in a spoken reply.
internal fun localDownloadSummary(status: String, percent: Int?, speed: String?): String =
    listOfNotNull(status, percent?.let { "$it%" }, speed).joinToString(". ")

internal suspend fun speakFirstLocalStatus(replies: Flow<String?>, speak: (String) -> Unit) {
    speak(replies.filterNotNull().first())
}

@Composable
internal fun AgentLocalStatus(command: AgentLocalCommand, playback: MediaPlaybackState, speak: (String) -> Unit = {}) {
    if (command is AgentLocalCommand.Open) return
    Column(Modifier.fillMaxWidth().background(Color(0xFF1F1F21), RoundedCornerShape(12.dp))) {
        val reply by rememberUpdatedState(when (command) {
            AgentLocalCommand.Downloads -> AgentLocalDownloads()
            AgentLocalCommand.Player -> AgentLocalPlayer(playback)
            is AgentLocalCommand.Open -> null
        })
        val onSpeak by rememberUpdatedState(speak)
        LaunchedEffect(command) {
            speakFirstLocalStatus(snapshotFlow { reply }) { onSpeak(it) }
        }
    }
}

@Composable
private fun AgentLocalLine(text: String, lines: Int = 1) {
    Text(text, Modifier.padding(horizontal = 16.dp, vertical = 10.dp), color = Color.White, fontSize = 17.sp,
        fontWeight = FontWeight.SemiBold, maxLines = lines, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun AgentLocalDownloads(): String? {
    val startup by TorrDownloadStartup.state.collectAsStateWithLifecycle()
    if (startup != TorrDownloadStartupState.READY) {
        val failed = startup == TorrDownloadStartupState.FAILED
        val label = tr(if (failed) R.string.agent_local_downloads_unavailable else R.string.torr_download_loading)
        AgentLocalLine(label)
        return label.takeIf { failed }
    }
    val jobs by TorrDownloadStore.jobs.collectAsStateWithLifecycle()
    val job = remember(jobs) { localDownload(jobs) }
    if (job == null) {
        val label = tr(R.string.agent_local_downloads_empty)
        AgentLocalLine(label)
        return label
    }
    val status = when (job.state) {
        "running" -> job.runningStatus()
        "finalizing" -> R.string.torr_download_finalizing
        "queued" -> {
            val hold by TorrDownloadStore.recoveryHold.collectAsStateWithLifecycle()
            hold.reason?.takeIf { job.id in hold.jobIds }?.messageResource()
                ?: if (job.error == TORR_WAITING_SERVER) R.string.torr_download_waiting_server
                else R.string.torr_download_queued
        }
        else -> R.string.torr_download_paused
    }
    val live = if (job.state == "running") TorrDownloadLiveProgress.current.collectAsStateWithLifecycle().value else null
    val rate = rememberDownloadSpeed(job)
    val meter = LocalContext.current.fileMeter(job, downloadDisplayOffset(job, live), status, rate)
    val title = remember(job.name) { localStatusLabel(job.name) }
    if (title != null) AgentLocalLine(title)
    TransferBody(meter, hint = "")
    // The first frame of a running transfer has no rate yet. Wait for the sampler, including a measured zero.
    if (job.state == "running" && job.total > 0 && rate == null) return null
    return localDownloadSummary(meter.state, meter.percent, meter.speed.takeIf { rate != null })
}

@Composable
private fun AgentLocalPlayer(playback: MediaPlaybackState): String {
    val session = playback.session
    if (!playback.accessGranted || session == null) {
        val label = tr(if (playback.accessGranted) R.string.agent_local_player_empty else R.string.agent_local_player_access)
        AgentLocalLine(label, lines = 2)
        return label
    }
    val state = tr(when (session.playbackState) {
        PlaybackState.STATE_PLAYING -> R.string.media_playing
        PlaybackState.STATE_PAUSED -> R.string.media_paused
        PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING -> R.string.movies_status_buffering
        else -> R.string.agent_local_player_changing
    })
    val app = localStatusLabel(session.appName)
    val title = localStatusLabel(session.title)
    AgentLocalLine(title ?: app ?: state)
    if (title != null || app != null) Text(
        listOfNotNull(state, app?.takeIf { title != null && title != it }).joinToString("  ·  "),
        Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp), color = Color(0xFFCECED2),
        fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    return state
}
