package tv.orbit.shield

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import tv.orbit.shield.GostexPiTransport.TermuxStatus
import androidx.core.net.toUri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.withResumed
import tv.orbit.shield.GostexPiTermux.BIN
import tv.orbit.shield.GostexPiTermux.CLI
import tv.orbit.shield.GostexPiTermux.HOME
import tv.orbit.shield.GostexPiTermux.ROOT
import tv.orbit.shield.GostexPiTermux.SDK
import tv.orbit.shield.GostexPiTermux.VERSION

private const val TERMUX_GUIDE = "https://github.com/termux/termux-app#installation"

private enum class SetupPage(val title: Int) {
    MAIN(R.string.gostex_agent_pi_setup), LOGIN(R.string.pi_account), KEY(R.string.pi_api),
    REMOVE(R.string.pi_logout), INSTALL(R.string.pi_install), ACCESS(R.string.pi_access),
    REMOTE(R.string.pi_remote_setup)
}

private enum class PiStep(val label: Int) {
    INSTALL(R.string.pi_step_setup), ACCOUNT(R.string.pi_step_account), MODEL(R.string.pi_step_model)
}

@Composable
private fun PiHeading(title: String, step: PiStep?) {
    if (step != null) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // The highlighted step is a location, never a claim that login succeeded.
            for (item in PiStep.entries) {
                val current = item == step
                Column(Modifier.weight(1f).semantics { selected = current },
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Box(Modifier.fillMaxWidth().height(3.dp)
                        .background(if (current) Color(0xFFCCFF00) else Color(0xFF39393B)))
                    Text(tr(item.label), color = if (current) Color(0xFFCCFF00) else Color(0xFFC1C1C6),
                        fontWeight = if (current) FontWeight.Bold else FontWeight.Normal, fontSize = 12.sp)
                }
            }
        }
    }
    Text(title, color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun PiDetails(label: Int, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    SettingRow(tr(label), modifier = modifier, trailing = if (expanded) "−" else "+") { expanded = !expanded }
    if (expanded) content()
}

// Shortcuts to Pi's interactive login. The model catalog is discovered from the SDK.
private val plans = linkedMapOf(
    "openai-codex" to "ChatGPT · Codex", "github-copilot" to "GitHub Copilot",
    "google-ai-ultra" to "Google AI Ultra", "kimi-coding" to "Kimi Code",
    "meta" to "Meta Muse", "xai" to "SuperGrok / X Premium", "openai" to "ChatGPT · OpenAI",
)
private val apiProviders = linkedMapOf(
    "openai" to "OpenAI", "anthropic" to "Anthropic · Claude", "google" to "Google · Gemini",
    "openrouter" to "OpenRouter", "deepseek" to "DeepSeek", "mistral" to "Mistral",
    "groq" to "Groq", "kimi-coding" to "Kimi Code", "xai" to "xAI", "zai" to "Z.AI",
)

// Subscription and API credentials can share a Pi storage ID. Keep both names in the removal list.
private val connections = plans + apiProviders.mapValues { (id, name) ->
    plans[id]?.let { "$it / $name" } ?: name
}

private val SetupPage.providers get() = when (this) {
    SetupPage.LOGIN -> plans
    SetupPage.KEY -> apiProviders
    SetupPage.REMOVE -> connections
    else -> emptyMap()
}

// Only public addresses. The one-time code stays in Pi and is never sent to the launcher.
private fun SetupPage.deviceLogin(id: String) = when {
    this != SetupPage.LOGIN -> null
    id == "openai-codex" -> R.drawable.gostex_agent_codex to "auth.openai.com/codex/device"
    id == "github-copilot" -> R.drawable.gostex_agent_copilot to "github.com/login/device"
    else -> null
}

private fun accountPage(provider: String?) =
    if (provider in apiProviders && provider !in plans) SetupPage.KEY else SetupPage.LOGIN

@Composable
private fun SignInGuide(page: SetupPage, id: String, focus: FocusRequester, start: () -> Unit, back: () -> Unit) {
    val key = page == SetupPage.KEY
    val instructions = when {
        key -> R.string.pi_key_in_termux
        id == "openai-codex" -> R.string.pi_codex_phone
        id == "github-copilot" -> R.string.pi_copilot_phone
        id == "openai" || id == "google-ai-ultra" -> R.string.pi_browser_return
        else -> R.string.pi_follow_prompt
    }
    Text(tr(instructions), color = Color.White, fontSize = 14.sp, lineHeight = 19.sp)
    val devicePage = page.deviceLogin(id)
    if (devicePage != null) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Image(painterResource(devicePage.first), devicePage.second)
            Text(devicePage.second, color = Color.White, fontSize = 14.sp)
        }
    }
    val note = when {
        id == "openai-codex" -> tr(R.string.pi_codex_separate)
        id == "openai" && !key -> tr(R.string.pi_openai_replace)
        else -> tr(R.string.pi_replace_connection, id)
    }
    Text(note, color = Color(0xFFCCFF00), fontSize = 14.sp, lineHeight = 19.sp)
    SettingRow(tr(R.string.pi_continue_termux), modifier = Modifier.focusRequester(focus),
        leadingIcon = CompactIcon.Open, onClick = start)
    SettingRow(tr(R.string.back), onClick = back)
}

internal fun MainActivity.openTermux(): Boolean {
    val launch = packageManager.getLaunchIntentForPackage("com.termux") ?: return false
    return runCatching { startActivity(launch) }.isSuccess
}

// Only called by the setup UI. No model input, secrets, user text or shell evaluation.
private fun MainActivity.startPiSetup(page: SetupPage, provider: String): Boolean {
    if (!GostexPiTransport.supportsCommands(this) || !GostexPiTransport.permitted(this)) return false
    val command = when (page) {
        SetupPage.INSTALL -> when (provider) {
            "node" -> listOf("pkg", "install", "nodejs", "npm", "openssl", "libc++", "git")
            "pi" -> listOf("npm", "install", "--prefix", ROOT, "--ignore-scripts", "--no-audit", "--no-fund",
                "--save-exact", "$SDK@$VERSION", "@earendil-works/pi-ai@$VERSION")
            else -> return false
        }
        SetupPage.LOGIN, SetupPage.KEY, SetupPage.REMOVE -> {
            if (provider !in page.providers) return false
            val auth = when (page) {
                SetupPage.LOGIN -> listOf("login", provider, "--no-browser")
                SetupPage.KEY -> listOf("login", provider, "--api-key")
                else -> listOf("logout", provider)
            }
            listOf("env", "PI_CODING_AGENT_DIR=$ROOT/agent", "$BIN/node",
                CLI, "auth") + auth
        }
        SetupPage.MAIN, SetupPage.ACCESS, SetupPage.REMOTE -> return false
    }
    val service = GostexPiTermux.service
    val intent = Intent("com.termux.RUN_COMMAND").apply {
        component = service
        putExtra("com.termux.RUN_COMMAND_PATH", "$BIN/${command.first()}")
        putExtra("com.termux.RUN_COMMAND_ARGUMENTS", command.drop(1).toTypedArray())
        putExtra("com.termux.RUN_COMMAND_WORKDIR", HOME)
        putExtra("com.termux.RUN_COMMAND_BACKGROUND", false)
        putExtra("com.termux.RUN_COMMAND_SESSION_ACTION", "0")
    }
    val sent = runCatching { startForegroundService(intent) == service }.getOrDefault(false)
    // Newer Android releases may block a service from bringing its own activity forward.
    if (sent) openTermux()
    return sent
}

private fun MainActivity.copyAccessLine(): Boolean = runCatching {
    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Termux", TERMUX_ACCESS_LINE))
    openTermux()
}.getOrDefault(false)

private enum class AccessStage { OPTIONS, PREVIEW, SENDING, OFFERED }

@Composable
private fun AccessStep(
    activity: MainActivity, focus: FocusRequester, remote: Boolean,
    onRemote: () -> Unit, onReady: () -> Unit,
) {
    var checking by remember { mutableStateOf(false) }
    var status by remember { mutableIntStateOf(0) }
    var stage by remember { mutableStateOf(if (remote) AccessStage.PREVIEW else AccessStage.OPTIONS) }
    var file by remember { mutableStateOf(PiAccessFile()) }
    var target by remember { mutableIntStateOf(when {
        remote -> R.string.pi_send_file
        else -> R.string.pi_remote_setup
    }) }
    var returnCount by remember { mutableIntStateOf(0) }
    fun row(id: Int) = if (id == target) Modifier.focusRequester(focus) else Modifier
    fun refocus(id: Int) {
        target = id
        returnCount++
    }
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) checking = false
        }
        activity.lifecycle.addObserver(observer)
        onDispose { activity.lifecycle.removeObserver(observer) }
    }
    if (checking) LaunchedEffect(Unit) {
        val ok = GostexPiAccess.check(activity)
        if (!checking || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@LaunchedEffect
        checking = false
        if (ok) onReady() else status = R.string.pi_access_failed
    }
    if (stage == AccessStage.SENDING) LaunchedEffect(Unit) {
        // Opening the save dialog proves neither a save nor a permission grant.
        if (activity.sharePiAccess(file)) {
            stage = AccessStage.OFFERED
            refocus(R.string.pi_terminal)
        } else {
            status = R.string.pi_share_failed
            stage = AccessStage.PREVIEW
        }
    }
    if (returnCount > 0) LaunchedEffect(returnCount) {
        withFrameNanos { }
        activity.lifecycle.withResumed { focus.requestFocus() }
    }
    if (stage != AccessStage.OFFERED && !checking) {
        Text(tr(R.string.pi_access_help), color = Color.White, fontSize = 14.sp, lineHeight = 19.sp)
        if (remote) {
            Text(TERMUX_ACCESS_LINE, color = Color(0xFFC1C1C6), fontSize = 13.sp, lineHeight = 17.sp)
            Text(tr(R.string.pi_remote_save, file.name), color = Color.White, fontSize = 14.sp, lineHeight = 19.sp)
        }
    }
    if (stage == AccessStage.OFFERED && !checking) {
        Text(file.command, color = Color(0xFFCCFF00), fontSize = 20.sp)
        Text(tr(R.string.pi_remote_run), color = Color.White, fontSize = 14.sp, lineHeight = 19.sp)
    }
    if (status != 0) Text(tr(status), color = Color(0xFFCCFF00), fontSize = 14.sp, lineHeight = 18.sp)
    if (stage == AccessStage.PREVIEW || stage == AccessStage.SENDING) {
        val sending = stage == AccessStage.SENDING
        SettingRow(tr(if (sending) R.string.cancel else R.string.pi_send_file), modifier = row(R.string.pi_send_file)) {
            status = 0
            stage = if (sending) AccessStage.PREVIEW else AccessStage.SENDING
        }
        return
    }
    if (!checking) {
        if (remote) {
            SettingRow(tr(R.string.pi_terminal), modifier = row(R.string.pi_terminal), leadingIcon = CompactIcon.Open) {
                status = if (activity.openTermux()) 0 else R.string.gostex_agent_pi_failed
                refocus(R.string.pi_test_access)
            }
        } else {
            SettingRow(tr(R.string.pi_remote_setup), modifier = row(R.string.pi_remote_setup),
                leadingIcon = CompactIcon.Control, onClick = onRemote)
        }
    }
    SettingRow(tr(if (checking) R.string.cancel else R.string.pi_test_access),
        if (checking) tr(R.string.gostex_agent_checking) else "", row(R.string.pi_test_access)) {
        status = 0
        checking = !checking
        refocus(R.string.pi_test_access)
    }
    if (checking) return
    if (remote) {
        SettingRow(tr(R.string.pi_share_retry)) {
            file = PiAccessFile()
            stage = AccessStage.PREVIEW
            status = 0
            refocus(R.string.pi_send_file)
        }
    } else {
        PiDetails(R.string.pi_manual_command) {
            Text(TERMUX_ACCESS_LINE, color = Color(0xFFC1C1C6), fontSize = 13.sp, lineHeight = 17.sp)
            Text(tr(R.string.pi_paste), color = Color.White, fontSize = 14.sp, lineHeight = 19.sp)
            SettingRow(tr(R.string.pi_copy_open)) {
                status = if (activity.copyAccessLine()) 0 else R.string.pi_copy_failed
                refocus(R.string.pi_test_access)
            }
            SettingRow(tr(R.string.pi_terminal), leadingIcon = CompactIcon.Open) {
                if (!activity.openTermux()) status = R.string.gostex_agent_pi_failed
                refocus(R.string.pi_test_access)
            }
        }
    }
}

@Composable
internal fun TermuxCompatibilityDialog(
    activity: MainActivity, status: TermuxStatus, dismiss: () -> Unit, useApi: (() -> Unit)?,
) {
    AgentDialog(dismiss, sensitive = false) {
        val first = remember { FocusRequester() }
        val heading = when (status) {
            TermuxStatus.DISABLED -> R.string.pi_termux_disabled
            TermuxStatus.UNSUPPORTED -> R.string.pi_termux_installed
            else -> R.string.pi_termux_unknown
        }
        PiHeading(tr(heading), null)
        if (status == TermuxStatus.UNSUPPORTED) {
            Text(tr(R.string.pi_termux_compatibility), color = Color.White, fontSize = 15.sp, lineHeight = 20.sp)
        }
        if (status == TermuxStatus.DISABLED) {
            SettingRow(tr(R.string.settings), modifier = Modifier.focusRequester(first)) {
                runCatching {
                    activity.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        "package:com.termux".toUri()))
                }
            }
        }
        if (useApi != null) {
            SettingRow(tr(R.string.gostex_agent_connect), tr(R.string.agent_hub_direct_hint),
                if (status != TermuxStatus.DISABLED) Modifier.focusRequester(first) else Modifier, onClick = useApi)
        }
        SettingRow(tr(R.string.back), modifier = if (status != TermuxStatus.DISABLED && useApi == null)
            Modifier.focusRequester(first) else Modifier, onClick = dismiss)
        LaunchedEffect(status, useApi != null) { withFrameNanos { }; first.requestFocus() }
    }
}

@Composable
private fun TermuxInstallDialog(activity: MainActivity, onDone: () -> Unit) {
    val pkg = OfficialApkPolicy.TERMUX_PACKAGE
    val installer = activity.emulatorInstall
    val downloading = installer.downloadingPackage == pkg
    val permission = installer.permissionPackage == pkg
    val installing = installer.installingPackage == pkg
    val returning = installer.returnFocusPackage == pkg
    var resumed by remember { mutableIntStateOf(0) }
    var attempted by remember { mutableStateOf(false) }
    var guideFailed by remember { mutableStateOf(false) }
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumed++
        }
        activity.lifecycle.addObserver(observer)
        onDispose { activity.lifecycle.removeObserver(observer) }
    }
    // A missing RUN_COMMAND service does not mean that no Termux package is installed.
    val missing = remember(activity, resumed, installer.revision) {
        OfficialEmulatorApk.installStatus(activity, pkg) == OfficialEmulatorApk.InstallStatus.MISSING
    }
    fun cancel() {
        attempted = false
        installer.cancelDownload(pkg)
        installer.abandonPermission(pkg)
    }
    fun close() {
        cancel()
        onDone()
    }
    AgentDialog(::close, sensitive = false) {
        val focus = remember { FocusRequester() }
        val first = Modifier.focusRequester(focus)
        PiHeading(tr(R.string.pi_termux_heading), PiStep.INSTALL)
        when {
            downloading || permission -> {
                val percent = installer.downloadPercent
                val detail = when {
                    permission -> tr(R.string.emulator_install_permission)
                    percent == 100 -> tr(R.string.pi_termux_verifying)
                    percent >= 0 -> tr(R.string.pi_termux_progress, percent)
                    else -> tr(R.string.pi_termux_downloading)
                }
                SettingRow(tr(R.string.cancel), detail, first, onClick = ::cancel)
                if (downloading) {
                    Box(Modifier.fillMaxWidth().height(4.dp).background(Color(0xFF39393B))) {
                        if (percent > 0) Box(Modifier.fillMaxWidth(percent / 100f).height(4.dp).background(Color(0xFFCCFF00)))
                    }
                }
            }
            installing -> Text(tr(R.string.app_install_confirm), color = Color.White, fontSize = 14.sp)
            else -> {
                val message = when {
                    !missing -> R.string.pi_termux_unavailable
                    attempted || returning -> R.string.pi_termux_failed
                    else -> 0
                }
                if (message != 0) Text(tr(message), color = Color(0xFFCCFF00), fontSize = 14.sp)
                if (missing) Text(tr(R.string.pi_termux_tip), color = Color.White, fontSize = 14.sp, lineHeight = 19.sp)
                if (missing) SettingRow(tr(R.string.pi_termux_installer), tr(R.string.pi_termux_source),
                    first, leadingIcon = CompactIcon.Download) {
                    guideFailed = false
                    if (OfficialEmulatorApk.installStatus(activity, pkg) == OfficialEmulatorApk.InstallStatus.MISSING) {
                        attempted = true
                        installer.download(pkg)
                    } else resumed++
                }
                PiDetails(R.string.pi_termux_manual, if (missing) Modifier else first) {
                    Image(painterResource(R.drawable.gostex_agent_termux), tr(R.string.pi_get),
                        Modifier.align(Alignment.CenterHorizontally))
                    if (guideFailed) Text(tr(R.string.pi_guide_failed), color = Color(0xFFCCFF00), fontSize = 14.sp)
                    Text(TERMUX_GUIDE.removePrefix("https://"), color = Color.White, fontSize = 14.sp)
                    SettingRow(tr(R.string.pi_get), leadingIcon = CompactIcon.Open) {
                        guideFailed = runCatching {
                            activity.startActivity(Intent(Intent.ACTION_VIEW, TERMUX_GUIDE.toUri()))
                        }.isFailure
                    }
                }
            }
        }
        SettingRow(tr(R.string.close), modifier = if (installing) first else Modifier, onClick = ::close)
        LaunchedEffect(missing, installing, returning, downloading, permission) {
            withFrameNanos { }
            activity.lifecycle.withResumed {
                if (focus.requestFocus() && returning && missing) {
                    attempted = true
                    installer.clearReturnFocus(pkg)
                }
            }
        }
    }
}

@Composable
private fun InstallAction(id: Int, modifier: Modifier, choose: (Int) -> Unit) {
    val access = id == R.string.pi_access
    val title = if (id == R.string.pi_package) tr(id, VERSION) else tr(id)
    SettingRow(title, modifier = modifier, leadingIcon = if (access) CompactIcon.Shield else CompactIcon.Download) {
        choose(id)
    }
}

@Composable
internal fun GostexPiSetup(
    activity: MainActivity,
    installed: Boolean,
    preferLogin: Boolean,
    preferredProvider: String?,
    onAccountChange: (String) -> Unit,
    onChooseModel: () -> Unit,
    onDone: () -> Unit,
) {
    if (!installed) {
        TermuxInstallDialog(activity, onDone)
        return
    }
    var page by remember { mutableStateOf(SetupPage.MAIN) }
    var mainRow by remember {
        mutableStateOf(if (preferLogin) accountPage(preferredProvider) else SetupPage.INSTALL)
    }
    var installRow by remember { mutableIntStateOf(R.string.pi_test_install) }
    var providerRow by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<String?>(null) }
    var sent by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableIntStateOf(0) }
    var inspecting by remember { mutableStateOf(false) }
    fun open(target: SetupPage) {
        if (page == SetupPage.MAIN) {
            mainRow = target
            providerRow = preferredProvider?.takeIf { target != SetupPage.REMOVE && it in target.providers }
        }
        pending = null
        sent = null
        status = 0
        page = target
    }
    fun run(id: String) {
        if (sent != null) return
        pending = null
        if (!activity.startPiSetup(page, id)) {
            status = R.string.gostex_agent_pi_failed
            return
        }
        // Sending a request does not prove success. On return, focus a safe
        // continuation instead of repeating the interactive command.
        if (page != SetupPage.INSTALL) onAccountChange(id)
        status = 0
        sent = id
    }
    val back: () -> Unit = {
        when {
            inspecting -> inspecting = false
            pending != null -> pending = null
            sent != null -> sent = null
            page == SetupPage.REMOTE -> open(SetupPage.ACCESS)
            page == SetupPage.ACCESS -> open(SetupPage.INSTALL)
            page != SetupPage.MAIN -> open(SetupPage.MAIN)
            else -> onDone()
        }
    }
    if (inspecting) {
        DisposableEffect(activity) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) inspecting = false
            }
            activity.lifecycle.addObserver(observer)
            onDispose { activity.lifecycle.removeObserver(observer) }
        }
        LaunchedEffect(activity) {
            val result = GostexPiAccess.inspect(activity)
            if (!inspecting || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@LaunchedEffect
            inspecting = false
            fun nextStep(row: Int, message: Int) {
                open(SetupPage.INSTALL)
                installRow = row
                status = message
            }
            when (result) {
                PiInstallStatus.CHECK_ACCESS -> nextStep(R.string.pi_access, R.string.pi_access_failed)
                PiInstallStatus.CHECK_NODE -> nextStep(R.string.pi_node, R.string.pi_node_missing)
                PiInstallStatus.CHECK_PI -> nextStep(R.string.pi_package, R.string.pi_package_missing)
                PiInstallStatus.READY -> {
                    installRow = R.string.pi_test_install
                    mainRow = accountPage(preferredProvider)
                    open(SetupPage.MAIN)
                    status = R.string.pi_install_ready
                }
            }
        }
    }
    key(page, pending, sent, inspecting, installRow) {
        val sensitive = page == SetupPage.LOGIN || page == SetupPage.KEY || page == SetupPage.REMOVE
        AgentDialog(back, sensitive = sensitive) {
            val initialFocus = remember { FocusRequester() }
            val first = Modifier.focusRequester(initialFocus)
            var focusedStep by remember {
                mutableStateOf(if (mainRow == SetupPage.INSTALL) PiStep.INSTALL else PiStep.ACCOUNT)
            }
            val step = when {
                page == SetupPage.REMOVE -> null
                page == SetupPage.MAIN -> focusedStep
                page == SetupPage.LOGIN || page == SetupPage.KEY -> if (sent == null) PiStep.ACCOUNT else PiStep.MODEL
                else -> PiStep.INSTALL
            }
            PiHeading((pending ?: sent)?.let { page.providers[it] } ?: tr(page.title), step)
            if (status != 0) Text(tr(status), color = Color(0xFFCCFF00), fontSize = 14.sp)
            when {
                inspecting -> {
                    Text(tr(R.string.pi_install_checking), color = Color.White, fontSize = 14.sp)
                    SettingRow(tr(R.string.cancel), modifier = first, onClick = back)
                }
                sent != null -> {
                    val message = if (page == SetupPage.INSTALL) R.string.pi_install_wait else R.string.pi_requested
                    Text(tr(message), color = Color.White, fontSize = 14.sp, lineHeight = 19.sp)
                    when (page) {
                        SetupPage.INSTALL -> SettingRow(tr(R.string.pi_test_install), modifier = first) {
                            status = 0
                            inspecting = true
                        }
                        SetupPage.LOGIN, SetupPage.KEY ->
                            SettingRow(tr(R.string.pi_model), modifier = first, onClick = onChooseModel)
                        else -> SettingRow(tr(R.string.pi_continue), modifier = first) {
                            mainRow = SetupPage.LOGIN
                            open(SetupPage.MAIN)
                        }
                    }
                    SettingRow(tr(R.string.pi_terminal), leadingIcon = CompactIcon.Open) {
                        if (!activity.openTermux()) status = R.string.gostex_agent_pi_failed
                    }
                }
                page == SetupPage.MAIN -> {
                    fun row(target: SetupPage?, stage: PiStep = PiStep.ACCOUNT) =
                        (if (target == mainRow) first else Modifier).onFocusChanged { if (it.isFocused) focusedStep = stage }
                    SettingRow(tr(R.string.pi_install), modifier = row(SetupPage.INSTALL, PiStep.INSTALL),
                        leadingIcon = CompactIcon.Settings) {
                        open(SetupPage.INSTALL)
                    }
                    SettingRow(tr(R.string.pi_account), modifier = row(SetupPage.LOGIN), leadingIcon = CompactIcon.Account) {
                        open(SetupPage.LOGIN)
                    }
                    SettingRow(tr(R.string.pi_api), modifier = row(SetupPage.KEY), leadingIcon = CompactIcon.Key) {
                        open(SetupPage.KEY)
                    }
                    SettingRow(tr(R.string.pi_model), modifier = row(null, PiStep.MODEL),
                        leadingIcon = CompactIcon.Search, onClick = onChooseModel)
                    SettingRow(tr(R.string.pi_logout), modifier = row(SetupPage.REMOVE)) {
                        open(SetupPage.REMOVE)
                    }
                }
                page == SetupPage.ACCESS || page == SetupPage.REMOTE -> AccessStep(
                    activity, initialFocus, page == SetupPage.REMOTE,
                    onRemote = { open(SetupPage.REMOTE) },
                ) {
                    installRow = R.string.pi_test_install
                    open(SetupPage.INSTALL)
                    status = R.string.pi_access_ready
                }
                page == SetupPage.INSTALL -> {
                    if (status == 0 && installRow == R.string.pi_test_install) {
                        Text(tr(R.string.pi_setup_steps), color = Color.White, fontSize = 14.sp)
                    }
                    fun install(id: Int) {
                        installRow = id
                        when (id) {
                            R.string.pi_access -> open(SetupPage.ACCESS)
                            R.string.pi_node -> run("node")
                            R.string.pi_package -> run("pi")
                        }
                    }
                    val checkFirst = installRow == R.string.pi_test_install
                    if (!checkFirst) InstallAction(installRow, first, ::install)
                    SettingRow(tr(R.string.pi_test_install), modifier = if (checkFirst) first else Modifier,
                        leadingIcon = CompactIcon.Search) {
                        status = 0
                        inspecting = true
                    }
                    PiDetails(R.string.pi_manual_install) {
                        for (id in listOf(R.string.pi_access, R.string.pi_node, R.string.pi_package)) {
                            if (id != installRow) InstallAction(id, Modifier, ::install)
                        }
                        SettingRow(tr(R.string.pi_terminal), leadingIcon = CompactIcon.Open) {
                            if (!activity.openTermux()) status = R.string.gostex_agent_pi_failed
                        }
                    }
                }
                pending != null && page != SetupPage.REMOVE -> {
                    val id = requireNotNull(pending)
                    SignInGuide(page, id, initialFocus, { run(id) }, back)
                }
                pending != null -> {
                    val id = requireNotNull(pending)
                    Text(tr(R.string.pi_remove_confirm, id), color = Color.White, fontSize = 14.sp)
                    SettingRow(tr(R.string.cancel), modifier = first, onClick = back)
                    SettingRow(tr(R.string.pi_logout)) { run(id) }
                }
                else -> {
                    val help = when (page) {
                        SetupPage.REMOVE -> R.string.pi_logout_help
                        SetupPage.KEY -> R.string.pi_key_help
                        else -> R.string.pi_login_help
                    }
                    Text(tr(help), color = Color.White, fontSize = 14.sp, lineHeight = 19.sp)
                    val providers = page.providers
                    val focus = providerRow ?: providers.keys.first()
                    for ((id, title) in providers) {
                        val qr = page.deviceLogin(id) != null
                        SettingRow(title, if (page == SetupPage.REMOVE) id else "", if (id == focus) first else Modifier,
                            trailing = if (qr) tr(R.string.pi_phone_qr) else "›", titleMaxLines = Int.MAX_VALUE) {
                            providerRow = id
                            status = 0
                            pending = id
                        }
                    }
                }
            }
            if (!inspecting && page != SetupPage.MAIN && pending == null) SettingRow(tr(R.string.back), onClick = back)
            SettingRow(tr(R.string.close), onClick = onDone)
            LaunchedEffect(Unit) {
                withFrameNanos { }
                initialFocus.requestFocus()
            }
        }
    }
}
