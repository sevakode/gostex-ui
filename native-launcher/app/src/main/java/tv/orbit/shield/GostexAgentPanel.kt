package tv.orbit.shield

import tv.orbit.shield.GostexPiTransport.TermuxStatus
import android.content.Context
import android.content.SharedPreferences
import android.view.KeyEvent as AndroidKeyEvent
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.tv.material3.Text
import kotlinx.coroutines.*
import org.json.JSONObject

private val agentAccent = Color(0xFFCCFF00)
private enum class PiRoute { CATALOG, SETUP, DISCONNECT }
private enum class Editor { KEY, MODEL, CHAT, DISCONNECT, ACCESS }
private class Approval(val title: Int, val target: String, val decision: CompletableDeferred<Boolean>)

private fun errorText(error: GostexAgentError) = when (error) {
    GostexAgentError.PI_SETUP -> R.string.gostex_agent_pi_failed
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

private const val VOICE_IN_PANEL = "agent.voiceInPanel"

private fun SharedPreferences.voiceOverride(): Boolean? = try {
    if (contains(VOICE_IN_PANEL)) getBoolean(VOICE_IN_PANEL, false) else null
} catch (_: ClassCastException) {
    null
}

// Owned by the drawer. Neither chat nor secrets are serialized into saved state.
private class AgentSession(
    val activity: MainActivity,
    val scope: CoroutineScope,
    val speak: (String) -> Unit,
    val playback: () -> MediaPlaybackState,
) {
    var credentials by mutableStateOf<GostexAgentCredentials?>(null)
    var model by mutableStateOf(GostexAgentConnection.DEFAULT_MODEL)
    private var selection by mutableStateOf<GostexPiSelection>(GostexPiSelection.None)
    val pi get() = (selection as? GostexPiSelection.Active)?.item
    val needsPiRecovery get() = selection == GostexPiSelection.Invalid
    val setupFocus = FocusRequester()
    val catalogFocus = FocusRequester()
    val accessFocus = FocusRequester()
    var restoreAccessFocus = false
    var access by mutableStateOf(AgentAccessMode.read(activity))
        private set
    val needsLogin get() = status == R.string.gostex_agent_pi_empty || status == R.string.gostex_agent_pi_reconnect
    val needsModel get() = termuxCompatible && termuxPermitted && status == R.string.gostex_agent_pi_reselect
    var reconnectProvider by mutableStateOf<String?>(null)
        private set
    val needsSetup get() = needsLogin ||
        status == R.string.gostex_agent_pi_failed || status == R.string.gostex_agent_pi_denied
    var catalog by mutableStateOf(emptyList<GostexPiModel>())
    var route by mutableStateOf<PiRoute?>(null)
    var history by mutableStateOf(emptyList<GostexAgentMessage>())
    var newPiContext by mutableStateOf(false)
        private set
    var status by mutableIntStateOf(0)
    var directSetup by mutableStateOf(false)
    var editor by mutableStateOf<Editor?>(null)
    var approval by mutableStateOf<Approval?>(null)
    var busy by mutableStateOf(true)
    var cancellable by mutableStateOf(false)
    private var request: Job? = null
    val termuxCompatible get() = termuxStatus == TermuxStatus.SUPPORTED
    var termuxStatus by mutableStateOf(GostexPiTransport.termuxStatus(activity))
        private set
    var termuxPermitted by mutableStateOf(GostexPiTransport.permitted(activity))
        private set

    fun refreshTermux() {
        termuxStatus = GostexPiTransport.termuxStatus(activity)
        termuxPermitted = GostexPiTransport.permitted(activity)
        if ((!termuxCompatible || !termuxPermitted) &&
            (needsLogin || status == R.string.gostex_agent_pi_reselect)) status = 0
        if ((!termuxCompatible || termuxPermitted) && status == R.string.gostex_agent_pi_denied) status = 0
    }

    suspend fun load() {
        selection = withContext(Dispatchers.IO) { GostexAgentPi.selected(activity) }
        credentials = withContext(Dispatchers.IO) { GostexAgentConnection.read(activity) }
        model = credentials?.model ?: withContext(Dispatchers.IO) { GostexAgentConnection.selectedModel(activity) }
        if (credentials != null || selection != GostexPiSelection.None) directSetup = false
        if (connected && inputHint == R.string.agent_hub_needs_ai) inputHint = 0
        busy = false
    }

    fun stop() {
        editor = null
        if (cancellable) request?.cancel()
    }

    fun refreshAccess() {
        val current = AgentAccessMode.read(activity)
        if (current == access) return
        if (cancellable) request?.cancel()
        access = current
        pendingLocal = null
        local = null
        inputHint = 0
        draft = ""
        history = emptyList()
        newPiContext = false
    }

    fun closeAccess(mode: AgentAccessMode? = null) {
        restoreAccessFocus = true
        editor = null
        if (mode == null || mode == access) return
        runTask(0) {
            withContext(Dispatchers.IO) { AgentAccessMode.save(activity, mode) }
            refreshAccess()
        }
    }

    fun background() {
        stop()
        local = null
        pendingLocal = null
        // Termux can switch accounts independently while the drawer is off screen.
        // Keep the last reply readable without resending it to a different account.
        if (pi != null && history.isNotEmpty()) newPiContext = true
    }

    private fun runTask(
        progress: Int,
        piRequest: Boolean = false,
        provider: String? = null,
        task: suspend () -> Unit,
    ) {
        if (busy) return
        busy = true
        status = progress
        reconnectProvider = null
        cancellable = progress != 0
        request = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                task()
            } catch (e: CancellationException) {
                status = R.string.gostex_agent_stopped
                throw e
            } catch (e: GostexAgentException) {
                val recovery = if (piRequest) piRecovery(e.reason, provider != null) else null
                status = when (recovery) {
                    PiRecovery.ACCOUNT -> {
                        reconnectProvider = provider
                        R.string.gostex_agent_pi_reconnect
                    }
                    PiRecovery.MODELS -> R.string.gostex_agent_pi_reselect
                    null -> errorText(e.reason)
                }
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
        val current = credentials
        if (save && (current == null || candidate.model != current.model || candidate.apiKey != current.apiKey)) {
            commit { GostexAgentConnection.save(activity, candidate.apiKey, candidate.model) }
        }
        status = R.string.gostex_agent_ok
    }

    fun disconnect() = runTask(0) {
        commit { GostexAgentConnection.disconnect(activity) }
    }

    fun fetchCatalog() = runTask(R.string.gostex_agent_pi_loading, piRequest = true) {
        val items = GostexAgentPi.catalog(activity)
        currentCoroutineContext().ensureActive()
        catalog = items.sortedWith(compareBy({ it.provider != pi?.provider }, { it.provider },
            { it != pi }, { it.model != model }, { it.model }))
        status = if (items.isEmpty()) R.string.gostex_agent_pi_empty else 0
    }

    fun verifyPi(item: GostexPiModel, save: Boolean) = runTask(
        R.string.gostex_agent_checking, piRequest = true, provider = item.provider,
    ) {
        GostexAgentPi.verify(activity, item)
        currentCoroutineContext().ensureActive()
        if (save && item != pi) commit { GostexAgentPi.select(activity, item) }
        status = R.string.pi_configured
    }

    fun leavePi() = runTask(0) {
        commit { GostexAgentPi.select(activity, null) }
    }

    // Ephemeral only. Never put transcripts or drafts in SavedState or in a provider's history.
    var draft by mutableStateOf("")
    var connect by mutableStateOf(false)
    var localRequest by mutableIntStateOf(0)
        private set
    var local by mutableStateOf<AgentLocalCommand?>(null)
    var pendingLocal by mutableStateOf<AgentLocalCommand?>(null)
    var inputHint by mutableIntStateOf(0)
    val connected get() = pi != null || selection.directIfAllowed(credentials) != null

    fun safeInput(text: String) = text.isNotBlank() && text.length <= 1200 &&
        credentials?.let { text.contains(it.apiKey) } != true && !text.contains("sk-", true)
    fun safeMessage(text: String) = connected && safeInput(text)

    fun acceptCommand(text: String, spoken: Boolean) {
        if (busy || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        refreshAccess()
        inputHint = 0
        local = null
        if (!safeInput(text)) {
            inputHint = R.string.gostex_agent_invalid
            return
        }
        val command = parseAgentLocalCommand(text)
        localRequest++
        when {
            command != null -> {
                draft = ""
                when {
                    access == AgentAccessMode.CHAT -> inputHint = R.string.agent_hub_locked
                    command is AgentLocalCommand.Open || access == AgentAccessMode.ASK -> pendingLocal = command
                    else -> local = command
                }
            }
            !connected -> {
                draft = text
                inputHint = R.string.agent_hub_needs_ai
            }
            spoken -> {
                // Read back and explicitly submit anything destined for the remote provider.
                draft = text
                editor = Editor.CHAT
            }
            else -> {
                draft = ""
                ask(text)
            }
        }
    }

    fun confirmLocal(command: AgentLocalCommand, approved: Boolean) {
        if (pendingLocal != command) return
        pendingLocal = null
        if (!approved || access == AgentAccessMode.CHAT || access != AgentAccessMode.read(activity) ||
            !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (command is AgentLocalCommand.Open) {
            if (!activity.openAgentTab(command.tab)) inputHint = R.string.agent_hub_hidden
        } else local = command
    }

    private suspend fun confirm(title: Int, label: String) {
        val pending = Approval(title, label, CompletableDeferred())
        approval = pending
        if (!pending.decision.await()) throw CancellationException()
        approval = null
    }

    fun ask(text: String) = runTask(R.string.gostex_agent_waiting, piRequest = pi != null, provider = pi?.provider) {
        if (!safeMessage(text)) throw GostexAgentException(GostexAgentError.INPUT)
        val mode = access
        if (mode != AgentAccessMode.read(activity)) throw CancellationException()
        val item = pi
        val owner = selection.directIfAllowed(credentials)
        val actions = GostexAgentActions(activity, playback)
        val tools = mode.availableTools(actions.tools)
        val context = if (item != null && newPiContext) emptyList() else history.takeLast(6)
        val messages = context + GostexAgentMessage("user", text)
        val execute: suspend (String, JSONObject) -> JSONObject = { name, args ->
            withContext(Dispatchers.Main.immediate) {
                val read = mode.checkCall(name, args)
                if (read != null) {
                    confirm(read.prompt, activity.getString(R.string.gostex_agent_read_provider, item?.provider ?: "OpenAI"))
                } else if (actions.needsConfirmation(name)) {
                    val target = actions.confirmationTarget(name, args)
                        ?: throw GostexAgentException(GostexAgentError.INPUT)
                    val label = if (name == "open_screen") activity.getString(screenLabel(target)) else target
                    confirm(approvalTitle(name), label)
                }
                ensureActive()
                if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) throw CancellationException()
                if (mode != AgentAccessMode.read(activity)) throw CancellationException()
                val result = actions.execute(name, args)
                if (mode != AgentAccessMode.read(activity)) throw CancellationException()
                result
            }
        }
        val answer = try {
            when {
                item != null -> GostexAgentPi.respond(activity, item, messages, tools, execute)
                owner != null -> GostexAgentRuntime.respond(owner, messages, tools, execute)
                else -> throw GostexAgentException(GostexAgentError.AUTH)
            }
        } catch (_: GostexAgentNavigation) {
            activity.getString(R.string.gostex_agent_launch_requested)
        }
        currentCoroutineContext().ensureActive()
        val safeAnswer = credentials?.let { answer.replace(it.apiKey, "•••") } ?: answer
        history = messages + GostexAgentMessage("assistant", boundedReply(safeAnswer))
        newPiContext = false
        status = 0
        speak(safeAnswer)
    }
}

@Composable
internal fun GostexAgentPanel(
    activity: MainActivity,
    initialFocus: FocusRequester,
    mediaPlayback: MediaPlaybackState,
    voiceShortcut: Boolean,
) {
    val playback = rememberUpdatedState(mediaPlayback)
    val scope = rememberCoroutineScope()
    val replyVoice = rememberAgentVoiceReply(activity)
    val session = remember(activity) { AgentSession(activity, scope, replyVoice::speak) { playback.value } }
    val compatible = session.termuxCompatible
    val prefs = remember(activity) { activity.getSharedPreferences("orbit", Context.MODE_PRIVATE) }
    var inPanel by remember(prefs) { mutableStateOf(prefs.voiceOverride()) }
    LaunchedEffect(session) { session.load() }
    DisposableEffect(session) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == AgentAccessMode.KEY) session.refreshAccess()
            if (key == null || key == VOICE_IN_PANEL) inPanel = prefs.voiceOverride()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        inPanel = prefs.voiceOverride()
        session.refreshAccess()
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) session.background()
            if (event == Lifecycle.Event.ON_RESUME) session.refreshTermux()
        }
        activity.lifecycle.addObserver(observer)
        onDispose {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
            activity.lifecycle.removeObserver(observer)
            session.stop()
        }
    }
    val voice = rememberAgentVoiceInput(activity,
        onText = { session.acceptCommand(it, spoken = true) },
        onError = { session.inputHint = it })
    var startOnce by rememberSaveable { mutableStateOf(voiceShortcut) }
    val first = Modifier.focusRequester(initialFocus)
    val accountFocus = remember { FocusRequester() }
    val keyboardFocus = remember { FocusRequester() }
    val route = voiceRoute(session.connected, BuildConfig.LOCAL_WHISPER, inPanel)
    val engine = tr(if (route == VoiceRoute.WHISPER) R.string.agent_voice_whisper else R.string.agent_hub_speech)
    val account = session.pi?.let { if (it.provider == "openai-codex") tr(R.string.agent_voice_chatgpt) else it.provider }
        ?: if (session.connected) tr(R.string.agent_voice_openai) else null
    var options by remember { mutableStateOf(false) }
    fun speak(selected: VoiceRoute) {
        replyVoice.stop()
        session.inputHint = 0
        session.local = null
        voice.start(selected)
    }
    val retryFocus = remember { FocusRequester() }
    val offerAndroid = route == VoiceRoute.WHISPER && when (session.inputHint) {
        R.string.agent_voice_audio, R.string.agent_voice_unavailable, R.string.agent_voice_no_match,
        R.string.agent_voice_permission, R.string.agent_voice_retry -> true
        else -> false
    }
    val showAccount = session.connect && !session.busy
    val isChatOnly = session.access == AgentAccessMode.CHAT
    if (session.busy) {
        if (session.status != 0) AgentNote(tr(session.status))
        if (session.cancellable) SettingRow(tr(R.string.cancel), modifier = first, onClick = session::stop)
        else Text(tr(R.string.gostex_agent_title) + "…", first.focusable(), color = agentAccent)
    } else if (voice.listening) {
        HubButton(CompactIcon.Mic, tr(voice.phase), first, tr(R.string.cancel), true, onClick = voice::cancel)
    } else {
        val hint = session.inputHint
        AgentInputBar(first, keyboardFocus, session.draft, engine,
            speak = { speak(route) }, type = { replyVoice.stop(); session.editor = Editor.CHAT })
        if (hint != 0) {
            Text(tr(hint), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = agentAccent)
            if (offerAndroid) {
                // A second recording with a system provider always takes a separate press.
                HubButton(CompactIcon.Mic, tr(R.string.agent_voice_android_retry),
                    Modifier.focusRequester(retryFocus)) { speak(VoiceRoute.DIALOG) }
            }
        }
        if (session.status != 0 && !showAccount) AgentNote(tr(session.status))
        if (!isChatOnly) {
            AgentExamples { replyVoice.stop(); session.acceptCommand(it, spoken = false) }
            session.local?.let { command ->
                key(session.localRequest) { AgentLocalStatus(command, mediaPlayback, replyVoice::speak) }
            }
        }
        if (session.history.isNotEmpty()) {
            if (session.pi != null && session.newPiContext) AgentNote(tr(R.string.gostex_agent_pi_new_context))
            for ((question, reply) in session.history.chunked(2).asReversed()) {
                AgentMessage(question.text, agentAccent)
                AgentMessage(reply.text, Color.White)
            }
            SettingRow(tr(R.string.gostex_agent_clear)) { session.history = emptyList() }
        }
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HubButton(CompactIcon.Account, account ?: tr(R.string.agent_hub_connect),
                Modifier.weight(1f).fillMaxHeight().focusRequester(accountFocus),
                if (account != null) tr(R.string.agent_hub_account) else "") { session.connect = true }
            HubButton(CompactIcon.Settings, tr(R.string.settings),
                Modifier.weight(1f).fillMaxHeight()) { options = true }
        }
    }
    if (options && session.editor == null && !session.busy) {
        val firstOption = remember { FocusRequester() }
        val dismiss = { options = false }
        AgentDialog(dismiss, sensitive = false) {
            val label = when (inPanel) {
                null -> tr(R.string.agent_voice_auto, engine)
                true -> tr(R.string.agent_voice_panel)
                false -> tr(R.string.agent_voice_dialog)
            }
            SettingRow(tr(R.string.agent_voice_mode), label, Modifier.focusRequester(firstOption),
                leadingIcon = CompactIcon.Mic) {
                val edit = prefs.edit()
                when (inPanel) {
                    null -> edit.putBoolean(VOICE_IN_PANEL, false)
                    false -> edit.putBoolean(VOICE_IN_PANEL, true)
                    true -> edit.remove(VOICE_IN_PANEL)
                }.apply()
            }
            AgentReplySetting(replyVoice)
            val visible = rememberVoiceShortcut()
            SettingRow(tr(R.string.agent_hub_shortcut), tr(if (visible) R.string.enabled else R.string.disabled),
                isSelected = visible, leadingIcon = CompactIcon.Layout, trailing = if (visible) "✓" else "—") {
                prefs.edit().putBoolean(VOICE_SHORTCUT, !visible).apply()
            }
            SettingRow(tr(R.string.agent_hub_access), tr(session.access.title),
                Modifier.focusRequester(session.accessFocus), leadingIcon = CompactIcon.Shield) {
                session.editor = Editor.ACCESS
            }
            SettingRow(tr(R.string.close), onClick = dismiss)
            LaunchedEffect(Unit) {
                if (session.restoreAccessFocus) {
                    session.restoreAccessFocus = false
                    session.accessFocus.requestFocus()
                } else firstOption.requestFocus()
            }
        }
    }
    LaunchedEffect(session.busy, session.cancellable, voice.listening, session.editor == Editor.ACCESS, session.inputHint) {
        withFrameNanos { }
        if (!options && session.editor == null && session.route == null && !showAccount) {
            when {
                session.busy || voice.listening -> initialFocus.requestFocus()
                session.inputHint == R.string.agent_hub_needs_ai && !session.connected -> accountFocus.requestFocus()
                offerAndroid -> retryFocus.requestFocus()
                session.inputHint != 0 -> keyboardFocus.requestFocus()
                else -> initialFocus.requestFocus()
            }
            if (startOnce && !session.busy) {
                startOnce = false
                speak(route)
            }
        }
    }
    if (showAccount) AccountDialog(session, compatible)
    if (session.directSetup && !session.busy) DirectSetup(session)
    session.pendingLocal?.let { command ->
        val navigation = command is AgentLocalCommand.Open
        val target = when (command) {
            is AgentLocalCommand.Open -> screenLabel(command.tab)
            AgentLocalCommand.Downloads -> R.string.agent_hub_downloads
            AgentLocalCommand.Player -> R.string.agent_hub_player
        }
        AgentConfirm(if (navigation) R.string.gostex_agent_open_screen else R.string.agent_hub_read,
            tr(target), if (navigation) R.string.gostex_agent_approve else R.string.agent_hub_show) {
            session.confirmLocal(command, it)
        }
    }
    PiDialogs(session, compatible)
    session.approval?.let { pending ->
        key(pending) {
            AgentConfirm(pending.title, pending.target, R.string.gostex_agent_approve) {
                pending.decision.complete(it)
            }
        }
    }
    when (val editor = session.editor) {
        null -> Unit
        Editor.ACCESS -> AgentAccessDialog(session.access, session::closeAccess)
        Editor.DISCONNECT -> AgentConfirm(R.string.gostex_agent_forget, "", R.string.gostex_agent_disconnect) {
            session.editor = null
            if (it) session.disconnect()
        }
        else -> AgentEditor(editor, session)
    }
}

@Composable
private fun AccountDialog(session: AgentSession, compatible: Boolean) {
    val owner = session.credentials
    val pi = session.pi
    val first = remember { FocusRequester() }
    val firstGrant = compatible && !session.termuxPermitted
    val direct = owner != null && pi == null && !session.needsPiRecovery
    val dismiss = { session.connect = false }
    AgentDialog(dismiss, sensitive = false) {
        Text(tr(if (session.connected) R.string.agent_hub_account else R.string.agent_hub_connect),
            color = Color.White, fontSize = 20.sp)
        if (session.status != 0 && !session.needsSetup && !session.needsModel) AgentNote(tr(session.status))
        if (session.needsPiRecovery) AgentNote(tr(R.string.gostex_agent_pi_invalid))
        if (direct) {
            SettingRow(tr(R.string.gostex_agent_model), session.model, Modifier.focusRequester(first)) {
                session.editor = Editor.MODEL
            }
            SettingRow(tr(R.string.gostex_agent_check)) { session.verify(owner, save = false) }
            SettingRow(tr(R.string.gostex_agent_replace), leadingIcon = CompactIcon.Key) { session.editor = Editor.KEY }
            SettingRow(tr(R.string.gostex_agent_disconnect)) { session.editor = Editor.DISCONNECT }
        }
        PiRows(session, compatible, if (direct) Modifier else Modifier.focusRequester(first), firstGrant)
        if (pi != null || session.needsPiRecovery) {
            if (pi != null) SettingRow(tr(R.string.pi_check)) { session.verifyPi(pi, save = false) }
            val leave = when {
                owner != null -> R.string.gostex_agent_pi_direct
                session.needsPiRecovery -> R.string.gostex_agent_pi_reset
                else -> R.string.gostex_agent_pi_leave
            }
            SettingRow(tr(leave)) { session.route = PiRoute.DISCONNECT }
        } else if (owner == null) {
            HubButton(CompactIcon.Key, tr(R.string.gostex_agent_connect), detail = tr(R.string.agent_hub_direct_hint)) {
                session.status = 0
                session.directSetup = true
            }
        }
        if (session.connected) {
            AgentNote(tr(if (pi != null) R.string.gostex_agent_pi_privacy else R.string.gostex_agent_privacy))
        }
        SettingRow(tr(R.string.back), onClick = dismiss)
        LaunchedEffect(compatible, session.needsModel, session.needsSetup) {
            withFrameNanos { }
            if (session.route == null && session.editor == null && !session.directSetup) {
                when {
                    session.needsSetup -> session.setupFocus
                    session.needsModel -> session.catalogFocus
                    else -> first
                }.requestFocus()
            }
        }
    }
}

@Composable
private fun DirectSetup(session: AgentSession) {
    val dismiss = { session.directSetup = false }
    AgentDialog(dismiss) {
        val initial = remember { FocusRequester() }
        Text(tr(R.string.gostex_agent_connect), color = Color.White, fontSize = 18.sp)
        if (session.status != 0) AgentNote(tr(session.status))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Image(painterResource(R.drawable.gostex_agent_keys), tr(R.string.gostex_agent_key), Modifier.size(111.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                AgentNote(tr(R.string.gostex_agent_intro))
                Text(tr(R.string.gostex_agent_url).removePrefix("https://"), color = agentAccent, fontSize = 13.sp)
            }
        }
        SettingRow(tr(R.string.gostex_agent_enter), modifier = Modifier.focusRequester(initial)) {
            session.editor = Editor.KEY
        }
        SettingRow(tr(R.string.gostex_agent_model), session.model) { session.editor = Editor.MODEL }
        AgentNote(tr(R.string.gostex_agent_privacy))
        SettingRow(tr(R.string.back), onClick = dismiss)
        LaunchedEffect(Unit) {
            withFrameNanos { }
            initial.requestFocus()
        }
    }
}

@Composable
private fun PiRows(
    session: AgentSession,
    compatible: Boolean,
    modifier: Modifier = Modifier,
    firstGrant: Boolean = false,
) {
    fun open(route: PiRoute) {
        session.refreshTermux()
        // Keep the sign-in hint across Back, even with a previously selected model.
        if (route != PiRoute.SETUP || !session.needsLogin) session.status = 0
        when {
            !session.termuxCompatible || (!session.termuxPermitted && TermuxFirstRun.pending(session.activity)) ->
                session.route = PiRoute.SETUP
            route == PiRoute.CATALOG && session.termuxPermitted -> session.fetchCatalog()
            else -> session.route = route
        }
    }
    if (compatible) {
        SettingRow(tr(R.string.gostex_agent_pi_choose),
            if (session.needsModel) tr(session.status) else session.pi?.model.orEmpty(),
            (if (firstGrant) Modifier else modifier).focusRequester(session.catalogFocus)) {
            open(PiRoute.CATALOG)
        }
        HubButton(CompactIcon.Account, tr(R.string.gostex_agent_pi_setup),
            (if (firstGrant) modifier else Modifier).focusRequester(session.setupFocus),
            if (session.needsSetup) tr(session.status) else tr(R.string.agent_hub_pi_hint)) { open(PiRoute.SETUP) }
    } else {
        HubButton(CompactIcon.Account, tr(R.string.agent_hub_subscription),
            modifier.focusRequester(session.setupFocus), tr(when (session.termuxStatus) {
                TermuxStatus.UNSUPPORTED -> R.string.pi_termux_no_commands
                TermuxStatus.DISABLED -> R.string.pi_termux_disabled
                TermuxStatus.UNKNOWN -> R.string.pi_termux_unknown
                else -> R.string.agent_hub_pi_hint
            })) {
            open(PiRoute.SETUP)
        }
    }
}

@Composable
private fun PiDialogs(session: AgentSession, compatible: Boolean) {
    val context = session.activity
    val route = session.route
    val scope = rememberCoroutineScope()
    val dismiss: () -> Unit = {
        session.route = null
        // Installing Termux replaces the originating row while the dialog is
        // visible. Android cannot restore focus to the removed button.
        if (route == PiRoute.SETUP) scope.launch {
            withFrameNanos { }
            if (session.route == null && !session.busy && session.catalog.isEmpty()) {
                session.setupFocus.requestFocus()
            }
        }
    }
    if (session.catalog.isNotEmpty()) PiCatalog(session)
    if (route == null) return
    if (route == PiRoute.DISCONNECT) {
        val action = when {
            session.credentials != null -> R.string.gostex_agent_pi_direct
            session.needsPiRecovery -> R.string.gostex_agent_pi_reset
            else -> R.string.gostex_agent_pi_leave
        }
        val detail = if (session.credentials != null) tr(R.string.gostex_agent_pi_switch, session.model)
            else tr(R.string.gostex_agent_pi_forget)
        AgentConfirm(action, detail, action) {
            dismiss()
            if (it) session.leavePi()
        }
        return
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        session.refreshTermux()
        if (session.route == route) {
            if (!granted || !session.termuxPermitted) {
                dismiss()
                session.status = R.string.gostex_agent_pi_denied
            } else if (route == PiRoute.CATALOG) {
                dismiss()
                session.fetchCatalog()
            }
        }
    }
    // Entering the wizard without Termux is different from opening an existing
    // installation. Let Android finish first, then let the owner start Termux.
    var firstLaunch by remember(route) {
        mutableStateOf(route == PiRoute.SETUP && (!compatible ||
            (!session.termuxPermitted && TermuxFirstRun.pending(context))))
    }
    if (!compatible && session.termuxStatus != TermuxStatus.MISSING) {
        TermuxCompatibilityDialog(context, session.termuxStatus, dismiss,
            useApi = if (session.connected || session.needsPiRecovery) null else ({
                session.route = null
                session.status = 0
                session.directSetup = true
            }))
    } else if (compatible && firstLaunch) {
        TermuxFirstLaunch(context, dismiss) {
            TermuxFirstRun.done(context)
            firstLaunch = false
        }
    } else if (compatible && !session.termuxPermitted) {
        AgentConfirm(R.string.gostex_agent_pi_access, tr(R.string.gostex_agent_pi_permission),
            R.string.gostex_agent_pi_access) {
            if (!it) dismiss() else try {
                permission.launch("com.termux.permission.RUN_COMMAND")
            } catch (_: RuntimeException) {
                dismiss()
                session.status = R.string.gostex_agent_pi_denied
            }
        }
    } else if (route == PiRoute.CATALOG) {
        // Installation or the grant changed while opening the prompt. Allow a manual retry.
        LaunchedEffect(Unit) { dismiss() }
    } else if (route == PiRoute.SETUP) {
        GostexPiSetup(
            context, compatible,
            preferLogin = session.needsLogin,
            preferredProvider = if (session.needsLogin) session.reconnectProvider ?: session.pi?.provider else null,
            onAccountChange = { provider ->
                if (session.pi?.provider == provider) session.history = emptyList()
            },
            onChooseModel = {
                session.route = null
                session.fetchCatalog()
            },
            onDone = dismiss,
        )
    }
}

@Composable
private fun TermuxFirstLaunch(activity: MainActivity, dismiss: () -> Unit, proceed: () -> Unit) {
    var opened by remember { mutableStateOf(TermuxFirstRun.opened(activity)) }
    var failed by remember { mutableStateOf(false) }
    AgentDialog(dismiss, sensitive = false) {
        val first = remember { FocusRequester() }
        val next = remember { FocusRequester() }
        Text(tr(R.string.pi_termux_installed), color = Color.White, fontSize = 18.sp)
        AgentNote(tr(if (failed) R.string.pi_termux_unavailable else R.string.pi_termux_first_launch))
        SettingRow(tr(R.string.pi_terminal), modifier = Modifier.focusRequester(first)) {
            failed = !activity.openTermux()
            if (!failed) {
                TermuxFirstRun.markOpened(activity)
                opened = true
            }
        }
        if (opened) SettingRow(tr(R.string.pi_termux_continue), modifier = Modifier.focusRequester(next), onClick = proceed)
        SettingRow(tr(R.string.close), onClick = dismiss)
        LaunchedEffect(opened) {
            if (!opened) TermuxFirstRun.begin(activity)
            activity.emulatorInstall.clearReturnFocus(OfficialApkPolicy.TERMUX_PACKAGE)
            withFrameNanos { }
            if (opened) next.requestFocus() else first.requestFocus()
        }
    }
}

@Composable
private fun PiCatalog(session: AgentSession) {
    val grouped = remember(session.catalog) { session.catalog.groupBy { it.provider } }
    var provider by remember { mutableStateOf<String?>(null) }
    var returnProvider by remember { mutableStateOf<String?>(null) }
    var providersPage by remember { mutableIntStateOf(0) }
    var modelsPage by remember { mutableIntStateOf(0) }
    val back: () -> Unit = {
        if (provider == null) session.catalog = emptyList() else provider = null
    }
    val items = provider?.let { grouped[it] }
    val labels = items?.map { it.model } ?: grouped.keys.toList()
    val pageSize = 8
    val lastPage = labels.lastIndex / pageSize
    val page = if (items == null) providersPage else modelsPage
    fun go(to: Int) {
        if (items == null) providersPage = to else modelsPage = to
    }
    AgentDialog(back) {
        val first = remember { FocusRequester() }
        val title = provider ?: tr(R.string.gostex_agent_pi_provider)
        Text(if (lastPage > 0) "$title · ${page + 1}/${lastPage + 1}" else title,
            color = Color.White, fontSize = 18.sp)
        if (page > 0) SettingRow(tr(R.string.gostex_agent_pi_prev)) { go(page - 1) }
        val offset = page * pageSize
        val visibleLabels = labels.drop(offset).take(pageSize)
        val focusIndex = if (items == null) visibleLabels.indexOfFirst { it == returnProvider }.coerceAtLeast(0) else 0
        visibleLabels.forEachIndexed { index, label ->
            val item = items?.get(offset + index)
            val selected = if (item == null) label == session.pi?.provider else item == session.pi
            SettingRow(label, modifier = if (index == focusIndex) Modifier.focusRequester(first) else Modifier,
                isSelected = selected, trailing = if (selected) "✓" else "›", titleMaxLines = Int.MAX_VALUE) {
                if (item == null) {
                    modelsPage = 0
                    returnProvider = label
                    provider = label
                } else {
                    session.catalog = emptyList()
                    session.verifyPi(item, save = true)
                }
            }
        }
        if (page < lastPage) SettingRow(tr(R.string.gostex_agent_pi_next)) { go(page + 1) }
        SettingRow(tr(if (items == null) R.string.cancel else R.string.back), onClick = back)
        LaunchedEffect(provider, page) {
            withFrameNanos { }
            first.requestFocus()
        }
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
internal fun AgentDialog(
    dismiss: () -> Unit,
    sensitive: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val policy = if (sensitive) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(securePolicy = policy)) {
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
    val dismiss = {
        session.editor = null
        if (editor == Editor.CHAT) {
            session.draft = ""
            session.inputHint = 0
        }
    }
    AgentDialog(dismiss) {
        // Deliberately avoid rememberTextFieldState, whose saver can persist drafts.
        val review = editor == Editor.CHAT && session.draft.isNotEmpty()
        val draft = remember { TextFieldState(when {
            model -> session.model
            review -> session.draft
            else -> ""
        }) }
        val input = remember { FocusRequester() }
        val submit = remember { FocusRequester() }
        val cancel = remember { FocusRequester() }
        val keyboard = LocalSoftwareKeyboardController.current
        val dialogView = LocalView.current
        val ime = dialogView.context.getSystemService(InputMethodManager::class.java)
        fun finishTyping(target: FocusRequester) {
            target.requestFocus()
            keyboard?.hide()
            // Floating TV keyboards can ignore the insets request. Use this dialog's window.
            ime?.hideSoftInputFromWindow(dialogView.windowToken, 0)
        }
        var focused by remember { mutableStateOf(false) }
        var invalid by remember { mutableStateOf(false) }
        Text(label, color = Color.White, fontSize = 18.sp)
        if (secret) AgentNote(tr(R.string.gostex_agent_paste))
        if (editor == Editor.CHAT) {
            val provider = session.pi?.provider ?: "OpenAI"
            if (session.connected) {
                Text(provider, color = agentAccent, fontSize = 15.sp)
                AgentNote(tr(if (session.pi != null) R.string.gostex_agent_pi_privacy else R.string.gostex_agent_privacy))
            } else AgentNote(tr(R.string.agent_hub_example))
        }
        if (invalid) AgentNote(tr(R.string.gostex_agent_invalid))
        val field = Modifier.fillMaxWidth().focusRequester(input).onFocusChanged { focused = it.isFocused }
            .onPreInterceptKeyBeforeSoftKeyboard { event ->
                if (event.key != Key.Back) false else {
                    if (event.type == KeyEventType.KeyUp) finishTyping(cancel)
                    true
                }
            }
            .onPreviewKeyEvent { event ->
                // A remote can focus the field again without the IME opening automatically.
                when (event.nativeKeyEvent.keyCode) {
                    AndroidKeyEvent.KEYCODE_DPAD_CENTER, AndroidKeyEvent.KEYCODE_BUTTON_A -> {
                        if (event.type == KeyEventType.KeyUp) {
                            keyboard?.show()
                            ime?.showSoftInput(dialogView, 0)
                        }
                        true
                    }
                    else -> false
                }
            }
            .semantics { contentDescription = label }
            .border(2.dp, if (focused) agentAccent else Color.Gray).padding(12.dp)
        val style = TextStyle(color = Color.White, fontSize = 17.sp)
        if (secret) {
            BasicSecureTextField(state = draft, modifier = field, textStyle = style,
                textObfuscationMode = TextObfuscationMode.Hidden, cursorBrush = SolidColor(agentAccent),
                inputTransformation = InputTransformation.maxLength(512),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password,
                    autoCorrectEnabled = false, imeAction = ImeAction.Done),
                onKeyboardAction = { finishTyping(submit) })
        } else {
            BasicTextField(state = draft, modifier = field, textStyle = style,
                cursorBrush = SolidColor(agentAccent), lineLimits = TextFieldLineLimits.SingleLine,
                inputTransformation = InputTransformation.maxLength(if (model) 128 else 1200),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                onKeyboardAction = { finishTyping(submit) })
        }
        SettingRow(tr(when {
            editor == Editor.CHAT && (!session.connected || parseAgentLocalCommand(draft.text.toString()) != null) ->
                R.string.agent_hub_run
            editor == Editor.CHAT -> R.string.gostex_agent_send
            model && owner == null -> R.string.gostex_agent_apply
            else -> R.string.gostex_agent_verify
        }), modifier = Modifier.focusRequester(submit)) {
            val text = draft.text.toString().trim()
            val valid = when {
                secret -> text.isNotEmpty() && text.all { it in '!'..'~' } && text != session.model
                model -> validAgentModel(text) && text != owner?.apiKey
                else -> session.safeInput(text)
            }
            if (!valid) {
                invalid = true
                input.requestFocus()
            } else {
                dismiss()
                when {
                    secret -> session.verify(GostexAgentCredentials(text, session.model), save = true)
                    editor == Editor.CHAT -> session.acceptCommand(text, spoken = false)
                    owner == null -> session.selectModel(text)
                    else -> session.verify(GostexAgentCredentials(owner.apiKey, text), save = true)
                }
            }
        }
        SettingRow(tr(R.string.cancel), modifier = Modifier.focusRequester(cancel), onClick = dismiss)
        LaunchedEffect(Unit) {
            withFrameNanos { }
            if (review) submit.requestFocus() else input.requestFocus()
        }
        LaunchedEffect(focused) {
            if (focused) {
                withFrameNanos { }
                if (focused) keyboard?.show()
            }
        }
    }
}
