package tv.orbit.shield

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.core.net.toUri
import androidx.compose.foundation.Image
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import tv.orbit.shield.GostexPiTermux.BIN
import tv.orbit.shield.GostexPiTermux.CLI
import tv.orbit.shield.GostexPiTermux.HOME
import tv.orbit.shield.GostexPiTermux.ROOT
import tv.orbit.shield.GostexPiTermux.SDK
import tv.orbit.shield.GostexPiTermux.VERSION

private const val TERMUX_GUIDE = "https://github.com/termux/termux-app#installation"

private enum class SetupPage(val title: Int) {
    MAIN(R.string.gostex_agent_pi_setup), LOGIN(R.string.pi_account), KEY(R.string.pi_api),
    REMOVE(R.string.pi_logout), INSTALL(R.string.pi_install), ACCESS(R.string.pi_access)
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

private fun MainActivity.openTermux(): Boolean {
    val launch = packageManager.getLaunchIntentForPackage("com.termux") ?: return false
    return runCatching { startActivity(launch) }.isSuccess
}

// Only called by the setup UI. No model input, secrets, user text or shell evaluation.
private fun MainActivity.startPiSetup(page: SetupPage, provider: String): Boolean {
    if (!GostexPiTransport.installed(this) || !GostexPiTransport.permitted(this)) return false
    val command = when (page) {
        SetupPage.INSTALL -> when (provider) {
            "node" -> listOf("pkg", "install", "nodejs", "npm", "openssl", "libc++", "git")
            "pi" -> listOf("npm", "install", "--prefix", ROOT, "--ignore-scripts", "--no-audit", "--no-fund",
                "--save-exact", "$SDK@$VERSION", "@earendil-works/pi-ai@$VERSION")
            else -> return false
        }
        SetupPage.LOGIN, SetupPage.KEY, SetupPage.REMOVE -> {
            if (provider !in plans && provider !in apiProviders) return false
            val auth = when (page) {
                SetupPage.LOGIN -> listOf("login", provider, "--no-browser")
                SetupPage.KEY -> listOf("login", provider, "--api-key")
                else -> listOf("logout", provider)
            }
            listOf("env", "PI_CODING_AGENT_DIR=$ROOT/agent", "$BIN/node",
                CLI, "auth") + auth
        }
        SetupPage.MAIN, SetupPage.ACCESS -> return false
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

@Composable
private fun AccessStep(activity: MainActivity, focus: FocusRequester, onReady: () -> Unit) {
    var checking by remember { mutableStateOf(false) }
    var status by remember { mutableIntStateOf(0) }
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) checking = false
        }
        activity.lifecycle.addObserver(observer)
        onDispose { activity.lifecycle.removeObserver(observer) }
    }
    if (checking) LaunchedEffect(Unit) {
        if (GostexPiAccess.check(activity)) onReady()
        else status = R.string.pi_access_failed
        checking = false
    }
    Text(tr(R.string.pi_access_help), color = Color.White, fontSize = 14.sp, lineHeight = 19.sp)
    Text(TERMUX_ACCESS_LINE, color = Color(0xFFC1C1C6), fontSize = 13.sp, lineHeight = 17.sp)
    if (status != 0) Text(tr(status), color = Color(0xFFCCFF00), fontSize = 14.sp, lineHeight = 18.sp)
    SettingRow(tr(if (checking) R.string.cancel else R.string.pi_test_access),
        if (checking) tr(R.string.gostex_agent_checking) else "", Modifier.focusRequester(focus)) {
        status = 0
        checking = !checking
    }
    if (!checking) {
        SettingRow(tr(R.string.pi_copy_open)) {
            status = if (activity.copyAccessLine()) R.string.pi_paste else R.string.pi_copy_failed
        }
        SettingRow(tr(R.string.pi_terminal)) {
            if (!activity.openTermux()) status = R.string.gostex_agent_pi_failed
        }
    }
    LaunchedEffect(status) {
        if (status != 0) {
            withFrameNanos { }
            focus.requestFocus()
        }
    }
}

@Composable
internal fun GostexPiSetup(
    activity: MainActivity,
    installed: Boolean,
    preferLogin: Boolean,
    onAccountChange: (String) -> Unit,
    onChooseModel: () -> Unit,
    onDone: () -> Unit,
) {
    var page by remember { mutableStateOf(SetupPage.MAIN) }
    var mainRow by remember { mutableStateOf(if (preferLogin) SetupPage.LOGIN else SetupPage.INSTALL) }
    var installRow by remember { mutableIntStateOf(R.string.pi_access) }
    var providerRow by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<String?>(null) }
    var sent by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableIntStateOf(0) }
    var inspecting by remember { mutableStateOf(false) }
    fun open(target: SetupPage) {
        if (page == SetupPage.MAIN) {
            mainRow = target
            providerRow = null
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
            page == SetupPage.ACCESS -> open(SetupPage.INSTALL)
            page != SetupPage.MAIN -> open(SetupPage.MAIN)
            else -> onDone()
        }
    }
    if (inspecting && installed) {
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
                    mainRow = SetupPage.LOGIN
                    open(SetupPage.MAIN)
                    status = R.string.pi_install_ready
                }
            }
        }
    }
    key(page, pending, sent, installed, inspecting) {
        AgentDialog(back) {
            val initialFocus = remember { FocusRequester() }
            val first = Modifier.focusRequester(initialFocus)
            Text(tr(page.title), color = Color.White, fontSize = 18.sp)
            if (status != 0) Text(tr(status), color = Color(0xFFCCFF00), fontSize = 14.sp)
            when {
                !installed -> {
                    Image(painterResource(R.drawable.gostex_agent_termux), tr(R.string.pi_get),
                        Modifier.align(Alignment.CenterHorizontally))
                    Text(tr(R.string.gostex_agent_pi_missing), color = Color.White, fontSize = 14.sp, lineHeight = 20.sp)
                    Text(TERMUX_GUIDE.removePrefix("https://"), color = Color(0xFFCCFF00), fontSize = 14.sp)
                    SettingRow(tr(R.string.pi_get), modifier = first) {
                        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, TERMUX_GUIDE.toUri())) }
                            .onFailure { status = R.string.pi_guide_failed }
                    }
                }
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
                            SettingRow(tr(R.string.gostex_agent_pi_choose), modifier = first, onClick = onChooseModel)
                        else -> SettingRow(tr(R.string.pi_continue), modifier = first) {
                            mainRow = SetupPage.LOGIN
                            open(SetupPage.MAIN)
                        }
                    }
                    SettingRow(tr(R.string.pi_terminal)) {
                        if (!activity.openTermux()) status = R.string.gostex_agent_pi_failed
                    }
                }
                page == SetupPage.MAIN -> {
                    if (status == 0 && !preferLogin) {
                        Text(tr(R.string.pi_setup_intro), color = Color.White, fontSize = 14.sp)
                    }
                    for (target in listOf(SetupPage.INSTALL, SetupPage.LOGIN, SetupPage.KEY)) {
                        SettingRow(tr(target.title), modifier = if (target == mainRow) first else Modifier) { open(target) }
                    }
                    SettingRow(tr(R.string.gostex_agent_pi_choose), onClick = onChooseModel)
                    SettingRow(tr(R.string.pi_logout), modifier = if (mainRow == SetupPage.REMOVE) first else Modifier) {
                        open(SetupPage.REMOVE)
                    }
                }
                page == SetupPage.ACCESS -> AccessStep(activity, initialFocus) {
                    installRow = R.string.pi_test_install
                    open(SetupPage.INSTALL)
                    status = R.string.pi_access_ready
                }
                page == SetupPage.INSTALL -> {
                    if (status == 0 || status == R.string.pi_access_ready) {
                        Text(tr(R.string.pi_setup_steps), color = Color.White, fontSize = 14.sp)
                    }
                    fun row(id: Int) = if (installRow == id) first else Modifier
                    SettingRow(tr(R.string.pi_access), modifier = row(R.string.pi_access)) {
                        installRow = R.string.pi_access
                        open(SetupPage.ACCESS)
                    }
                    SettingRow(tr(R.string.pi_test_install), modifier = row(R.string.pi_test_install)) {
                        status = 0
                        installRow = R.string.pi_test_install
                        inspecting = true
                    }
                    SettingRow(tr(R.string.pi_node), modifier = row(R.string.pi_node)) {
                        installRow = R.string.pi_node
                        run("node")
                    }
                    SettingRow(tr(R.string.pi_package, VERSION), modifier = row(R.string.pi_package)) {
                        installRow = R.string.pi_package
                        run("pi")
                    }
                    SettingRow(tr(R.string.pi_terminal)) {
                        if (!activity.openTermux()) status = R.string.gostex_agent_pi_failed
                    }
                }
                pending != null -> {
                    val id = requireNotNull(pending)
                    Text(tr(R.string.pi_remove_confirm, id), color = Color.White, fontSize = 14.sp)
                    SettingRow(tr(R.string.cancel), modifier = first, onClick = back)
                    SettingRow(tr(R.string.pi_logout)) { run(id) }
                }
                else -> {
                    val help = if (page == SetupPage.REMOVE) R.string.pi_logout_help else R.string.pi_login_help
                    Text(tr(help), color = Color.White, fontSize = 14.sp, lineHeight = 19.sp)
                    val providers = when (page) {
                        SetupPage.LOGIN -> plans
                        SetupPage.KEY -> apiProviders
                        else -> plans + apiProviders
                    }
                    val focus = providerRow ?: providers.keys.first()
                    for ((id, title) in providers) {
                        SettingRow(title, id, if (id == focus) first else Modifier, titleMaxLines = Int.MAX_VALUE) {
                            providerRow = id
                            if (page == SetupPage.REMOVE) pending = id else run(id)
                        }
                    }
                }
            }
            if (installed && !inspecting && page != SetupPage.MAIN && pending == null) SettingRow(tr(R.string.back), onClick = back)
            SettingRow(tr(R.string.close), onClick = onDone)
            LaunchedEffect(Unit) {
                withFrameNanos { }
                initialFocus.requestFocus()
            }
        }
    }
}
