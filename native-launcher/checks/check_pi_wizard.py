"""Check the TV Pi wizard with a recording Termux stub and no Android device."""
import os
from pathlib import Path
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET

from kotlin_toolchain import COMPILER, JAVA, ROOT

MAIN = ROOT / "native-launcher/app/src/main"
KOTLIN = MAIN / "java/tv/orbit/shield"
SETUP = (KOTLIN / "GostexPiSetup.kt").read_text()


def check_translations():
    defaults = None
    required = set(re.findall(r"R\.string\.(pi_\w+)", SETUP))
    for locale in ("values", "values-en", "values-es", "values-ru"):
        entries = ET.parse(MAIN / "res" / locale / "pi_setup.xml").getroot()
        formats = {}
        for item in entries:
            name = item.attrib["name"]
            assert name not in formats and (item.text or "").strip(), (locale, name)
            formats[name] = sorted(re.findall(r"%\d+\$[sd]|%%", item.text))
        assert required <= formats.keys(), (locale, required - formats.keys())
        if defaults is None:
            defaults = formats
        assert formats == defaults, locale
    print("PASS Pi wizard EN, ES, RU and default labels and placeholders")


def section(start, end):
    pos = SETUP.index(start)
    return SETUP[pos:SETUP.index(end, pos)]


# Compile the production provider routing and interactive command construction.
# No package manager, Android service or Pi process is started in this test.
STUBS = """
private object GostexPiTransport {
    fun supportsCommands(a: MainActivity) = a.installed
    fun permitted(a: MainActivity) = a.permitted
}
private class Intent(val action: String) {
    var component: ComponentName? = null
    val extras = mutableMapOf<String, Any>()
    fun putExtra(name: String, value: Any) { extras[name.removePrefix("com.termux.RUN_COMMAND_")] = value }
}
private class MainActivity {
    var installed = true
    var permitted = true
    var last: Intent? = null
    var opens = 0
    fun openTermux() { opens++ }
    fun startForegroundService(intent: Intent): ComponentName? {
        last = intent
        return intent.component
    }
}
"""

CHECKS = """
fun main() {
    check(accountPage(null) == SetupPage.LOGIN)
    check(accountPage("openai-codex") == SetupPage.LOGIN)
    check(accountPage("anthropic") == SetupPage.KEY)
    check(accountPage("unknown") == SetupPage.LOGIN)
    val urls = mapOf("openai-codex" to "auth.openai.com/codex/device", "github-copilot" to "github.com/login/device")
    check(plans.keys.containsAll(urls.keys))
    check(connections.keys == plans.keys + apiProviders.keys)
    val app = MainActivity()
    for (page in SetupPage.entries) {
        for (id in connections.keys + "unknown") {
            val url = if (page == SetupPage.LOGIN) urls[id] else null
            check(page.deviceLogin(id)?.second == url)
            app.last = null
            val before = app.opens
            val sent = app.startPiSetup(page, id)
            if (id !in page.providers) {
                check(!sent && app.last == null && app.opens == before)
                continue
            }
            check(sent && app.opens == before + 1)
            val intent = requireNotNull(app.last)
            check(intent.action == "com.termux.RUN_COMMAND" && intent.component == GostexPiTermux.service)
            val extra = intent.extras
            check(extra.keys == setOf("PATH", "ARGUMENTS", "WORKDIR", "BACKGROUND", "SESSION_ACTION"))
            check(extra["PATH"] == "$BIN/env" && extra["WORKDIR"] == HOME && extra["BACKGROUND"] == false)
            val expected = when (page) {
                SetupPage.KEY -> listOf("login", id, "--api-key")
                SetupPage.LOGIN -> listOf("login", id, "--no-browser")
                SetupPage.REMOVE -> listOf("logout", id)
                else -> error("Unexpected account action")
            }
            val args = (extra["ARGUMENTS"] as Array<*>).toList()
            check(args == listOf("PI_CODING_AGENT_DIR=$ROOT/agent", "$BIN/node", CLI, "auth") + expected)
        }
    }
    for ((installed, permitted) in listOf(true to false, false to true)) {
        app.installed = installed
        app.permitted = permitted
        app.last = null
        check(!app.startPiSetup(SetupPage.LOGIN, "openai-codex"))
        check(app.last == null)
    }
    println("PASS Pi wizard subscription, key, sign-out, public QR routing and access checks")
}
"""


def check_routes():
    kotlin = (
        section("private enum class SetupPage", "@Composable")
        + section("private val plans", "@Composable")
        + section("private fun MainActivity.startPiSetup", "private fun MainActivity.copyAccessLine")
    )
    resources = ["object R {"]
    for group in ("string", "drawable"):
        names = sorted(set(re.findall(rf"R\.{group}\.(\w+)", kotlin)))
        resources.append("object " + group + " {")
        resources.extend(f"const val {name} = {i}" for i, name in enumerate(names))
        resources.append("}")
    resources.append("}")
    imports = [line for line in SETUP.splitlines() if line.startswith("import tv.orbit.shield.GostexPiTermux.")]
    with tempfile.TemporaryDirectory(prefix="gostex-pi-wizard-") as tmp:
        out = Path(tmp)
        (out / "ComponentName.kt").write_text("package android.content\ndata class ComponentName(val pkg: String, val cls: String)")
        (out / "Wizard.kt").write_text("\n".join([
            "package tv.orbit.shield", "import android.content.ComponentName", *imports,
            *resources, STUBS, kotlin, CHECKS,
        ]))
        cp = os.pathsep.join(map(str, [out, COMPILER[1], COMPILER[-1]]))
        subprocess.run([JAVA, "-cp", os.pathsep.join(map(str, COMPILER)), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                        "-no-stdlib", "-no-reflect", "-classpath", cp, "-d", out,
                        KOTLIN / "GostexPiTermux.kt", *out.glob("*.kt")], check=True, timeout=90)
        subprocess.run([JAVA, "-cp", cp, "tv.orbit.shield.WizardKt"], check=True, timeout=15)


if __name__ == "__main__":
    check_translations()
    check_routes()
