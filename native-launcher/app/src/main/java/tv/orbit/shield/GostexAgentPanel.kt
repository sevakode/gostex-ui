package tv.orbit.shield

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.tv.material3.Text
import kotlinx.coroutines.*

private val agentAccent = Color(0xFFCCFF00)
private enum class Editor { KEY, MODEL, CHAT, DISCONNECT }
private class Approval(val title: Int, val target: String, val decision: CompletableDeferred<Boolean>)

private fun errorText(error: GostexAgentError) = when (error) {
    GostexAgentError.INPUT -> R.string.gostex_agent_invalid
    GostexAgentError.AUTH -> R.string.gostex_agent_auth
    GostexAgentError.MODEL -> R.string.gostex_agent_bad_model
    GostexAgentError.RATE_LIMIT -> R.string.gostex_agent_rate
    GostexAgentError.NETWORK -> R.string.gostex_agent_network
    GostexAgentError.STORAGE -> R.string.gostex_agent_storage
    GostexAgentError.LIMIT -> R.string.gostex_agent_limit
    GostexAgentError.RESPONSE -> R.string.gostex_agent_error
}

private fun approvalTitle(name: String) = when (name) {
    "play_media" -> R.string.gostex_agent_play_media
    "pause_media" -> R.string.gostex_agent_pause_media
    "next_media" -> R.string.gostex_agent_next_media
    "previous_media" -> R.string.gostex_agent_previous_media
    "open_screen" -> R.string.gostex_agent_open_screen
    "open_app" -> R.string.gostex_agent_open_app
    "launch_game" -> R.string.gostex_agent_launch_game
    "open_movie" -> R.string.gostex_agent_open_movie
    "pause_download" -> R.string.gostex_agent_pause_download
    "resume_download" -> R.string.gostex_agent_resume_download
    else -> throw GostexAgentException(GostexAgentError.INPUT)
}

private fun screenLabel(screen: String) = when (screen) {
    "home" -> R.string.home
    "library" -> R.string.library
    "apps" -> R.string.apps
    "movies" -> R.string.media_tab_title
    "downloads" -> R.string.torr_download_channel
    "android_settings" -> R.string.gostex_agent_android
    "network_settings" -> R.string.network_settings
    else -> throw GostexAgentException(GostexAgentError.INPUT)
}

// Owned by the drawer. Neither chat nor secrets are serialized into saved state.
private class AgentSession(
    val activity: MainActivity,
    val scope: CoroutineScope,
    val playback: () -> MediaPlaybackState,
) {
    var credentials by mutableStateOf<GostexAgentCredentials?>(null)
    var model by mutableStateOf(GostexAgentConnection.DEFAULT_MODEL)
    var history by mutableStateOf(emptyList<GostexAgentMessage>())
    var status by mutableIntStateOf(0)
    var editor by mutableStateOf<Editor?>(null)
    var approval by mutableStateOf<Approval?>(null)
    var busy by mutableStateOf(true)
    var cancellable by mutableStateOf(false)
    private var request: Job? = null

    suspend fun load() {
        credentials = withContext(Dispatchers.IO) { GostexAgentConnection.read(activity) }
        model = credentials?.model ?: withContext(Dispatchers.IO) { GostexAgentConnection.selectedModel(activity) }
        busy = false
    }

    fun stop() {
        editor = null
        if (cancellable) request?.cancel()
    }

    private fun runTask(progress: Int, task: suspend () -> Unit) {
        if (busy) return
        busy = true
        status = progress
        cancellable = progress != 0
        request = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                task()
            } catch (e: CancellationException) {
                status = R.string.gostex_agent_stopped
                throw e
            } catch (e: GostexAgentException) {
                status = errorText(e.reason)
            } catch (_: Exception) {
                status = R.string.gostex_agent_error
            } finally {
                approval = null
                cancellable = false
                busy = false
                request = null
            }
        }
    }

    // Never split a local commit from its UI update if cancellation arrives mid-write.
    private suspend fun commit(write: () -> Unit) {
        currentCoroutineContext().ensureActive()
        cancellable = false
        withContext(NonCancellable) {
            try {
                withContext(Dispatchers.IO) { write() }
            } finally {
                load()
                history = emptyList()
            }
        }
    }

    fun selectModel(value: String) = runTask(0) {
        commit { GostexAgentConnection.selectModel(activity, value) }
    }

    fun verify(candidate: GostexAgentCredentials, save: Boolean) = runTask(R.string.gostex_agent_checking) {
        GostexAgentRuntime.verify(candidate)
        currentCoroutineContext().ensureActive()
        if (save) {
            commit { GostexAgentConnection.save(activity, candidate.apiKey, candidate.model) }
        }
        status = R.string.gostex_agent_ok
    }

    fun disconnect() = runTask(0) {
        commit { GostexAgentConnection.disconnect(activity) }
    }

    fun ask(text: String, owner: GostexAgentCredentials) = runTask(R.string.gostex_agent_waiting) {
        val actions = GostexAgentActions(activity, playback)
        val messages = history.takeLast(6) + GostexAgentMessage("user", text)
        val answer = GostexAgentRuntime.respond(owner, messages, actions.tools) { name, args ->
            withContext(Dispatchers.Main.immediate) {
                if (actions.needsConfirmation(name)) {
                    val target = actions.confirmationTarget(name, args)
                        ?: throw GostexAgentException(GostexAgentError.INPUT)
                    val label = if (name == "open_screen") activity.getString(screenLabel(target)) else target
                    val pending = Approval(approvalTitle(name), label, CompletableDeferred())
                    approval = pending
                    if (!pending.decision.await()) throw CancellationException()
                    approval = null
                }
                ensureActive()
                if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) throw CancellationException()
                actions.execute(name, args)
            }
        }
        currentCoroutineContext().ensureActive()
        history = messages + GostexAgentMessage("assistant", boundedReply(answer.replace(owner.apiKey, "•••")))
        status = 0
    }
}

@Composable
internal fun GostexAgentPanel(
    activity: MainActivity,
    initialFocus: FocusRequester,
    mediaPlayback: MediaPlaybackState,
) {
    val playback = rememberUpdatedState(mediaPlayback)
    val scope = rememberCoroutineScope()
    val session = remember(activity) { AgentSession(activity, scope) { playback.value } }
    LaunchedEffect(session) { session.load() }
    DisposableEffect(session) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) session.stop()
        }
        activity.lifecycle.addObserver(observer)
        onDispose {
            activity.lifecycle.removeObserver(observer)
            session.stop()
        }
    }
    val owner = session.credentials
    val first = Modifier.focusRequester(initialFocus)
    if (session.status != 0) {
        Text(tr(session.status), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = agentAccent)
    }
    if (session.busy) {
        if (session.cancellable) SettingRow(tr(R.string.cancel), modifier = first, onClick = session::stop)
        else Text(tr(R.string.gostex_agent_title) + "…", first.focusable(), color = agentAccent)
    } else {
        if (owner == null) {
            SettingRow(tr(R.string.gostex_agent_connect), modifier = first) { session.editor = Editor.KEY }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Image(painterResource(R.drawable.gostex_agent_keys), tr(R.string.gostex_agent_key), Modifier.size(111.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    AgentNote(tr(R.string.gostex_agent_intro))
                    Text(tr(R.string.gostex_agent_url).removePrefix("https://"), color = agentAccent, fontSize = 13.sp)
                }
            }
            AgentNote(tr(R.string.gostex_agent_billing))
        } else {
            SettingRow(tr(R.string.gostex_agent_chat), session.model, first) { session.editor = Editor.CHAT }
            if (session.history.isEmpty()) AgentNote(tr(R.string.gostex_agent_hint))
            else {
                for ((question, reply) in session.history.chunked(2).asReversed()) {
                    AgentMessage(question.text, agentAccent)
                    AgentMessage(reply.text, Color.White)
                }
                SettingRow(tr(R.string.gostex_agent_clear)) { session.history = emptyList() }
            }
        }
        SettingRow(tr(R.string.gostex_agent_model), session.model) { session.editor = Editor.MODEL }
        if (owner != null) {
            SettingRow(tr(R.string.gostex_agent_check)) { session.verify(owner, save = false) }
            SettingRow(tr(R.string.gostex_agent_replace)) { session.editor = Editor.KEY }
            SettingRow(tr(R.string.gostex_agent_disconnect)) { session.editor = Editor.DISCONNECT }
        }
        // Keep the last disclosure reachable on short screens and with larger fonts.
        AgentMessage(tr(R.string.gostex_agent_privacy), Color(0xFFCCCCCC))
    }
    // Fast local operations can finish within one frame, skipping the busy composition.
    LaunchedEffect(session.busy, session.cancellable, session.history, owner, session.model) {
        withFrameNanos { }
        initialFocus.requestFocus()
    }
    session.approval?.let { pending ->
        key(pending) {
            AgentConfirm(pending.title, pending.target, R.string.gostex_agent_approve) {
                pending.decision.complete(it)
            }
        }
    }
    when (val editor = session.editor) {
        null -> Unit
        Editor.DISCONNECT -> AgentConfirm(R.string.gostex_agent_forget, "", R.string.gostex_agent_disconnect) {
            session.editor = null
            if (it) session.disconnect()
        }
        else -> AgentEditor(editor, session)
    }
}

@Composable
private fun AgentNote(text: String) {
    Text(text, color = Color(0xFFCCCCCC), fontSize = 14.sp, lineHeight = 19.sp)
}

private fun boundedReply(text: String): String {
    if (text.length <= 4000) return text
    return text.take(if (text[3999].isHighSurrogate()) 3999 else 4000) + "…"
}

private fun focusStops(text: String) = buildList {
    var start = 0
    while (start < text.length) {
        var end = minOf(start + 200, text.length)
        if (end < text.length) {
            val space = text.lastIndexOf(' ', end - 1)
            if (space >= start + 120) end = space + 1
            if (text[end - 1].isHighSurrogate()) end--
        }
        add(text.substring(start, end))
        start = end
    }
}

@Composable
private fun AgentMessage(text: String, color: Color) {
    // Short focus stops make long answers readable with just the D-pad.
    remember(text) { focusStops(text) }.forEach { part ->
        var focused by remember { mutableStateOf(false) }
        Text(part, Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }.focusable()
            .border(1.dp, if (focused) agentAccent else Color.Transparent).padding(6.dp),
            color = color, fontSize = 15.sp, lineHeight = 20.sp)
    }
}

@Composable
private fun AgentDialog(dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Column(Modifier.widthIn(max = 420.dp).imePadding().background(Color(0xFF101011))
            .verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

@Composable
private fun AgentConfirm(title: Int, target: String, accept: Int, choose: (Boolean) -> Unit) {
    AgentDialog({ choose(false) }) {
        val first = remember { FocusRequester() }
        Text(tr(title), color = Color.White, fontSize = 20.sp)
        if (target.isNotEmpty()) AgentNote(target)
        SettingRow(tr(R.string.cancel), modifier = Modifier.focusRequester(first)) { choose(false) }
        SettingRow(tr(accept)) { choose(true) }
        LaunchedEffect(Unit) { first.requestFocus() }
    }
}

@Composable
private fun AgentEditor(editor: Editor, session: AgentSession) {
    val owner = session.credentials
    val secret = editor == Editor.KEY
    val model = editor == Editor.MODEL
    val label = tr(when {
        secret -> R.string.gostex_agent_key
        model -> R.string.gostex_agent_model
        else -> R.string.gostex_agent_chat
    })
    val dismiss = { session.editor = null }
    AgentDialog(dismiss) {
        // Deliberately avoid rememberTextFieldState, whose saver can persist drafts.
        val draft = remember { TextFieldState(if (model) session.model else "") }
        val input = remember { FocusRequester() }
        val submit = remember { FocusRequester() }
        val keyboard = LocalSoftwareKeyboardController.current
        fun finishTyping() {
            submit.requestFocus()
            keyboard?.hide()
        }
        var focused by remember { mutableStateOf(false) }
        var invalid by remember { mutableStateOf(false) }
        Text(label, color = Color.White, fontSize = 18.sp)
        if (secret) AgentNote(tr(R.string.gostex_agent_paste))
        if (invalid) AgentNote(tr(R.string.gostex_agent_invalid))
        val field = Modifier.fillMaxWidth().focusRequester(input).onFocusChanged { focused = it.isFocused }
            .onPreInterceptKeyBeforeSoftKeyboard { event ->
                if (event.key != Key.Back) false else {
                    if (event.type == KeyEventType.KeyUp) finishTyping()
                    true
                }
            }
            .semantics { contentDescription = label }
            .border(2.dp, if (focused) agentAccent else Color.Gray).padding(12.dp)
        val style = TextStyle(color = Color.White, fontSize = 17.sp)
        if (secret) {
            BasicSecureTextField(state = draft, modifier = field, textStyle = style,
                textObfuscationMode = TextObfuscationMode.Hidden, cursorBrush = SolidColor(agentAccent),
                inputTransformation = InputTransformation.maxLength(512),
                onKeyboardAction = { finishTyping() })
        } else {
            BasicTextField(state = draft, modifier = field, textStyle = style,
                cursorBrush = SolidColor(agentAccent), lineLimits = TextFieldLineLimits.SingleLine,
                inputTransformation = InputTransformation.maxLength(if (model) 128 else 1200),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                onKeyboardAction = { finishTyping() })
        }
        SettingRow(tr(when {
            editor == Editor.CHAT -> R.string.gostex_agent_send
            model && owner == null -> R.string.gostex_agent_apply
            else -> R.string.gostex_agent_verify
        }), modifier = Modifier.focusRequester(submit)) {
            val text = draft.text.toString().trim()
            val valid = when {
                secret -> text.isNotEmpty() && text.all { it in '!'..'~' } && text != session.model
                model -> validAgentModel(text) && text != owner?.apiKey
                else -> text.isNotEmpty() && owner != null && !text.contains(owner.apiKey) && !text.contains("sk-", true)
            }
            if (!valid) {
                invalid = true
                input.requestFocus()
            } else {
                dismiss()
                when {
                    secret -> session.verify(GostexAgentCredentials(text, session.model), save = true)
                    owner == null -> session.selectModel(text)
                    model -> session.verify(GostexAgentCredentials(owner.apiKey, text), save = true)
                    else -> session.ask(text, owner)
                }
            }
        }
        SettingRow(tr(R.string.cancel), onClick = dismiss)
        LaunchedEffect(Unit) { input.requestFocus() }
    }
}
