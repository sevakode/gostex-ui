"""Exercise the unmodified setup probe against an in-memory Termux callback."""
import os
from pathlib import Path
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
class Context(val start: (Intent) -> Unit) {
    val applicationContext get() = this
    fun startForegroundService(intent: Intent): ComponentName? {
        start(intent)
        return intent.component
    }
}
class Intent(var action: String? = null) {
    var component: ComponentName? = null
    var target: Class<*>? = null
    val extras = mutableMapOf<String, Any?>()
    constructor(context: Context, cls: Class<*>) : this() { target = cls }
    fun setAction(name: String) = apply { action = name }
    fun putExtra(key: String, value: Any?) = apply { extras[key] = value }
    fun getBundleExtra(key: String) = extras[key] as? Bundle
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


with tempfile.TemporaryDirectory(prefix="gostex-pi-access-") as tmp:
    out = Path(tmp)
    for name, source in platform.items():
        (out / (name + ".kt")).write_text(source)
    # Compile the literal as Kotlin so the check exercises the same escapes as the clipboard.
    setup = (main / "java/tv/orbit/shield/GostexPiSetup.kt").read_text()
    (out / "Preview.kt").write_text("import tv.orbit.shield.TERMUX_ACCESS_LINE\nfun main() = print(TERMUX_ACCESS_LINE)\n")
    dependencies = [COMPILER[1], COMPILER[-2], COMPILER[-1]]
    subprocess.run([JAVA, "-cp", cp(COMPILER), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-no-stdlib", "-no-reflect", "-classpath", cp(dependencies), "-d", out,
                    main / "java/tv/orbit/shield/GostexPiAccess.kt",
                    main / "java/tv/orbit/shield/GostexPiTermux.kt", *out.glob("*.kt"),
                    project / "hostchecks/GostexPiAccessCheck.kt"], check=True)
    subprocess.run([JAVA, "-cp", cp([out, *dependencies]), "tv.orbit.shield.GostexPiAccessCheckKt"],
                   check=True, timeout=15)
    line = subprocess.check_output([JAVA, "-cp", cp([out, *dependencies]), "PreviewKt"], text=True)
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
