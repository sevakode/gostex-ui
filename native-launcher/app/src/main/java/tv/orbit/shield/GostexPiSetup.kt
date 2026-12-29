package tv.orbit.shield

import android.content.ComponentName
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

private const val TERMUX_GUIDE = "https://github.com/termux/termux-app#installation"
private const val PREFIX = "/data/data/com.termux/files/usr/bin"
private const val HOME = "/data/data/com.termux/files/home"
private const val ROOT = "$HOME/.gostex-pi"
private const val SDK = "@earendil-works/pi-coding-agent"
private const val VERSION = "1.12.0"

private enum class SetupPage(val title: Int) {
    MAIN(R.string.gostex_agent_pi_setup), LOGIN(R.string.pi_account), KEY(R.string.pi_api),
    REMOVE(R.string.pi_logout), INSTALL(R.string.pi_install)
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
            listOf("env", "PI_CODING_AGENT_DIR=$ROOT/agent", "$PREFIX/node",
                "$ROOT/node_modules/$SDK/dist/bundle/cli.js", "auth") + auth
        }
        SetupPage.MAIN -> return false
    }
    val service = ComponentName("com.termux", "com.termux.app.RunCommandService")
    val intent = Intent("com.termux.RUN_COMMAND").apply {
        component = service
        putExtra("com.termux.RUN_COMMAND_PATH", "$PREFIX/${command.first()}")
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

@Composable
internal fun GostexPiSetup(
    activity: MainActivity,
    installed: Boolean,
    onAccountChange: (String) -> Unit,
    onDone: () -> Unit,
) {
    var page by remember { mutableStateOf(SetupPage.MAIN) }
    var pending by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableIntStateOf(0) }
    fun open(target: SetupPage) { pending = null; status = 0; page = target }
    fun run(id: String) {
        val started = activity.startPiSetup(page, id)
        // The CLI may replace a login without changing the selected provider/model.
        if (started && page != SetupPage.INSTALL) onAccountChange(id)
        status = if (started) R.string.pi_requested else R.string.gostex_agent_pi_failed
        pending = null
    }
    val back: () -> Unit = {
        when {
            pending != null -> pending = null
            page != SetupPage.MAIN -> open(SetupPage.MAIN)
            else -> onDone()
        }
    }
    key(page, pending, installed) {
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
                page == SetupPage.MAIN -> {
                    Text(tr(R.string.pi_setup_intro), color = Color.White, fontSize = 14.sp)
                    SettingRow(tr(R.string.pi_install), modifier = first) { open(SetupPage.INSTALL) }
                    SettingRow(tr(R.string.pi_account)) { open(SetupPage.LOGIN) }
                    SettingRow(tr(R.string.pi_api)) { open(SetupPage.KEY) }
                    SettingRow(tr(R.string.pi_logout)) { open(SetupPage.REMOVE) }
                }
                page == SetupPage.INSTALL -> {
                    Text(tr(R.string.pi_setup_steps), color = Color.White, fontSize = 14.sp)
                    SettingRow(tr(R.string.pi_terminal), modifier = first) {
                        if (!activity.openTermux()) status = R.string.gostex_agent_pi_failed
                    }
                    SettingRow(tr(R.string.pi_node)) { run("node") }
                    SettingRow(tr(R.string.pi_package, VERSION)) { run("pi") }
                }
                pending != null -> {
                    val id = pending!!
                    Text(tr(R.string.pi_remove_confirm, id), color = Color.White, fontSize = 14.sp)
                    SettingRow(tr(R.string.cancel), modifier = first) { pending = null }
                    SettingRow(tr(R.string.pi_logout)) { run(id) }
                }
                else -> {
                    Text(tr(R.string.pi_login_help), color = Color.White, fontSize = 14.sp)
                    val providers = when (page) {
                        SetupPage.LOGIN -> plans
                        SetupPage.KEY -> apiProviders
                        else -> plans + apiProviders
                    }
                    providers.entries.forEachIndexed { index, (id, title) ->
                        SettingRow(title, id, if (index == 0) first else Modifier) {
                            if (page == SetupPage.REMOVE) pending = id else run(id)
                        }
                    }
                }
            }
            if (installed && page != SetupPage.MAIN) SettingRow(tr(R.string.back)) { open(SetupPage.MAIN) }
            SettingRow(tr(R.string.close), onClick = onDone)
            LaunchedEffect(Unit) {
                withFrameNanos { }
                initialFocus.requestFocus()
            }
        }
    }
}
