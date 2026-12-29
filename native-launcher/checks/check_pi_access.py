"""Exercise the unmodified setup probe against an in-memory Termux callback."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import xml.etree.ElementTree as ET

from kotlin_toolchain import COMPILER, JAVA, ROOT

project = ROOT / "native-launcher"
main = project / "app/src/main"
attr = "{http://schemas.android.com/apk/res/android}"
receiver, = [el for el in ET.parse(main / "AndroidManifest.xml").iter("receiver")
             if el.get(attr + "name") == ".GostexPiAccessReceiver"]
assert receiver.get(attr + "exported") == "false" and not list(receiver)
shared, = [el for el in ET.parse(main / "res/xml/torrserve_install_paths.xml").getroot()
           if el.get("name") == "pi-access"]
assert shared.tag == "cache-path" and shared.get("path") == "pi-access/"

platform = {
    "Build": """
package android.os
object Build { object VERSION { var SDK_INT = 28 } }
class Bundle(val values: Map<String, Any>) {
    fun getInt(name: String, default: Int) = values[name] as? Int ?: default
}
""",
    "Context": """
package android.content
import android.os.Bundle
abstract class BroadcastReceiver { abstract fun onReceive(context: Context, intent: Intent) }
data class ComponentName(val pkg: String, val cls: String)
open class Context(val start: (Intent) -> Unit) {
    val applicationContext get() = this
    fun startForegroundService(intent: Intent): ComponentName? {
        start(intent)
        return intent.component
    }
}
data class ClipData(val label: String, val uri: String) {
    companion object { fun newRawUri(label: String, uri: String) = ClipData(label, uri) }
}
class Intent(var action: String? = null) {
    companion object {
        const val ACTION_SEND = "android.intent.action.SEND"
        const val EXTRA_STREAM = "android.intent.extra.STREAM"
        const val FLAG_GRANT_READ_URI_PERMISSION = 1
    }
    var type: String? = null
    var clipData: ClipData? = null
    var flags = 0
    fun addFlags(value: Int) = apply { flags = flags or value }
    var component: ComponentName? = null
    var target: Class<*>? = null
    val extras = mutableMapOf<String, Any?>()
    constructor(context: Context, cls: Class<*>) : this() { target = cls }
    fun setAction(name: String) = apply { action = name }
    fun putExtra(key: String, value: Any?) = apply { extras[key] = value }
    fun getBundleExtra(key: String) = extras[key] as? Bundle
}
""",
    "Lifecycle": """
package androidx.lifecycle
class Lifecycle {
    enum class State { RESUMED, STARTED }
    var currentState = State.RESUMED
}
""",
    "Sharing": """
package androidx.core.content
import tv.orbit.shield.MainActivity
import java.io.File
object FileProvider {
    fun getUriForFile(activity: MainActivity, authority: String, file: File, name: String): String {
        check(authority == "tv.orbit.shield.torrserve-installer")
        check(file == File(activity.cacheDir, "pi-access/access.txt"))
        return "content://$authority/pi-access/access.txt?displayName=$name"
    }
}
""",
    "PendingIntent": """
package android.app
import android.content.*
object Activity { const val RESULT_OK = -1 }
class PendingIntent(val intent: Intent, val flags: Int) {
    var cancelled = false
    fun cancel() { cancelled = true }
    companion object {
        const val FLAG_ONE_SHOT = 1
        const val FLAG_MUTABLE = 2
        fun getBroadcast(context: Context, code: Int, intent: Intent, flags: Int) = PendingIntent(intent, flags)
    }
}
""",
}

def cp(items):
    return os.pathsep.join(map(str, items))


def check_sdk_probe(script, home):
    # The SDK can import successfully while individual worker dependencies are missing.
    # Supply only local ES modules. Any attempt to open a store or start a runtime fails.
    node = shutil.which("node")
    assert node, "Node.js is required for the Pi readiness check"
    root = home / ".gostex-pi"
    modules = root / "node_modules/@earendil-works"
    sdk = modules / "pi-coding-agent"
    ai = modules / "pi-ai"
    for package in (sdk, ai):
        package.mkdir(parents=True)
        (package / "package.json").write_text('{"type":"module","exports":"./index.js"}')
    (sdk / "core").mkdir()
    fixtures = {
        sdk / "index.js": """
            export const VERSION = '1.12.0'
            export function readStoredCredential() { process.exit(2) }
            export class ModelRuntime { static create() { process.exit(2) } dispose() {} }
            export class ModelRegistry { constructor() { process.exit(2) } getAvailable() {} streamSimple() {} }
        """,
        ai / "index.js": "export const PI_AI_VERSION = '1.12.0'; export function validateToolCall() {}",
        sdk / "core/auth-storage.js": """
            export class AuthStorage { static create() { process.exit(2) } list() {} modify() {} }
        """,
        sdk / "core/models-store.js": """
            export class FileModelsStore { constructor() { process.exit(2) } read() {} write() {} delete() {} }
        """,
    }

    def expect(code, label):
        result = subprocess.run([node, "--input-type=module", "-"], input=script, cwd=root,
                                env={"HOME": str(home), "TMPDIR": str(home)}, timeout=15)
        assert result.returncode == code, (label, result.returncode)
        assert not (root / "agent").exists()

    for path, source in fixtures.items():
        path.write_text(source)
    expect(0, "complete SDK")
    for path, source in fixtures.items():
        if path.parent == sdk / "core":
            path.unlink()
            expect(1, path.name)
            path.write_text(source)
        for symbol in ("readStoredCredential", "create", "dispose", "getAvailable", "streamSimple",
                       "validateToolCall", "AuthStorage", "list", "modify", "FileModelsStore", "read", "write", "delete"):
            if symbol + "(" not in source and "class " + symbol not in source:
                continue
            path.write_text(source.replace(symbol, "missing" + symbol))
            expect(1, symbol)
            path.write_text(source)
    print("PASS: Pi SDK probe rejects incomplete worker imports and APIs without opening a profile")


with tempfile.TemporaryDirectory(prefix="gostex-pi-access-") as tmp:
    out = Path(tmp)
    for name, source in platform.items():
        (out / (name + ".kt")).write_text(source)
    # Compile the literal as Kotlin so the check exercises the same escapes as the clipboard.
    setup = (main / "java/tv/orbit/shield/GostexPiSetup.kt").read_text()
    (out / "Preview.kt").write_text("""
import tv.orbit.shield.PiAccessFile
import tv.orbit.shield.TERMUX_ACCESS_LINE

fun main() {
    check(PiAccessFile::class.java.constructors.single().parameterCount == 0)
    val file = PiAccessFile()
    val name = file.name
    val command = file.command
    check(Regex("gx[0-9]{6}").matches(name) && command == "sh $name")
    repeat(8) { check(file.name == name && file.command == command) }
    println(command)
    print(TERMUX_ACCESS_LINE)
}
""")
    dependencies = [COMPILER[1], COMPILER[-2], COMPILER[-1]]
    subprocess.run([JAVA, "-cp", cp(COMPILER), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-no-stdlib", "-no-reflect", "-classpath", cp(dependencies), "-d", out,
                    main / "java/tv/orbit/shield/GostexPiAccess.kt",
                    main / "java/tv/orbit/shield/GostexPiShare.kt",
                    main / "java/tv/orbit/shield/GostexPiTermux.kt", *out.glob("*.kt"),
                    project / "hostchecks/GostexPiAccessCheck.kt"], check=True)
    scripts = Path(os.environ.get("GOSTEX_PROBE_FIXTURES") or out)
    subprocess.run([JAVA, "-cp", cp([out, *dependencies]), "tv.orbit.shield.GostexPiAccessCheckKt"],
                   check=True, timeout=15, env=dict(os.environ, GOSTEX_PROBE_FIXTURES=str(scripts)))
    check_sdk_probe((scripts / "pi.mjs").read_bytes(), out)
    preview = subprocess.check_output([JAVA, "-cp", cp([out, *dependencies]), "PreviewKt"], text=True)
    command, line = preview.split("\n", 1)
    assert line.isascii() and line.isprintable() and line == line.strip()
    assert "Text(TERMUX_ACCESS_LINE," in setup
    assert 'ClipData.newPlainText("Termux", TERMUX_ACCESS_LINE)' in setup
    # No real Termux configuration, user profile or reload command is involved.
    env = {"HOME": tmp, "PATH": os.defpath}
    config = out / ".termux/termux.properties"
    config.parent.mkdir()
    original = b"# allow-external-apps = true\nextra-keys = []\nallow-external-apps=false"
    config.write_bytes(original)
    for attempt in (1, 2):
        subprocess.run(["bash", "--noprofile", "--norc", "-c",
                        'termux-reload-settings() { echo reload >> "$HOME/count"; }\n' + line],
                       cwd=out, env=env, check=True, timeout=5)
        assert config.read_bytes() == original + b"\nallow-external-apps=true\n"
        assert (out / "count").read_text().splitlines() == ["reload"] * attempt
    print("PASS: one visible line, existing properties retained, repeated paste is idempotent")

    # Run the exact short command in a fresh HOME without relying on Bash functions.
    home = out / "access-file"
    config = home / ".termux/termux.properties"
    config.parent.mkdir(parents=True)
    config.write_bytes(original)
    mock = home / "bin/termux-reload-settings"
    mock.parent.mkdir()
    mock.write_text('#!/bin/sh\necho reload >> "$HOME/count"\n')
    mock.chmod(0o700)
    env = {"HOME": str(home), "PATH": str(mock.parent) + os.pathsep + os.defpath}
    argv = command.split(" ")
    script = home / argv[1]
    script.write_bytes(line.encode("ascii"))  # No shebang, extra newline or executable bit.
    for attempt in (1, 2):
        subprocess.run(argv, cwd=home, env=env, check=True, timeout=5)
        assert config.read_bytes() == original + b"\nallow-external-apps=true\n"
        assert (home / "count").read_text().splitlines() == ["reload"] * attempt
    print("PASS: stable sh gxNNNNNN command, exact clipboard bytes, properties preserved on repeat")
