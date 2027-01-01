"""Run production Pi code with real loopback sockets and synthetic Android/Termux peers."""
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile

from kotlin_toolchain import COMPILER, JAVA, ROOT, jar


def classpath(entries):
    return os.pathsep.join(map(str, entries))


def main():
    sdk = Path(os.getenv('ANDROID_SDK_ROOT') or os.getenv('ANDROID_HOME') or ROOT / '.tools/native/sdk')
    android = next(iter(sorted((sdk / 'platforms').glob('android-*/android.jar'), reverse=True)), None)
    if not android:
        raise SystemExit('Set ANDROID_SDK_ROOT to an SDK with an installed Android platform')
    local_json = ROOT / '.tools/native/test-json/json-20240303.jar'
    test_json = (Path(os.environ['PORTABLE_TEST_JSON_JAR']) if os.getenv('PORTABLE_TEST_JSON_JAR')
                 else local_json if local_json.is_file() else jar('org.json', 'json', '20180813'))
    if hashlib.sha256(test_json.read_bytes()).hexdigest() not in {
        '3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed',
        '518080049ba83181914419d11a25d9bc9833a2d729b6a6e7469fa52851356da8',
    }:
        raise SystemExit('Use the verified org.json 20180813 or 20240303 test jar')
    project = ROOT / 'native-launcher'
    src = project / 'app/src/main/java/tv/orbit/shield'
    # The JDK needs real org.json classes ahead of the Android SDK stubs.
    dependencies = [COMPILER[1], COMPILER[-2], COMPILER[-1], test_json, android]
    with tempfile.TemporaryDirectory(prefix='gostex-pi-') as classes:
        # Shadow only Android service dispatch, package visibility, raw resources and preferences.
        out = Path(classes)
        (out / 'PackageManager.kt').write_text(PACKAGES)
        (out / 'Context.kt').write_text(PLATFORM)
        (out / 'R.kt').write_text('package tv.orbit.shield\nobject R { object raw { const val gostex_pi = 1 } }')
        subprocess.run([JAVA, '-cp', classpath(COMPILER), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                        '-no-stdlib', '-no-reflect', '-classpath', classpath(dependencies), '-d', classes,
                        src / 'GostexAgentConnection.kt', src / 'GostexAgentRuntime.kt',
                        src / 'GostexAgentPi.kt', src / 'GostexPiTransport.kt', src / 'GostexPiTermux.kt', *out.glob('*.kt'),
                        project / 'hostchecks/GostexPiCheck.kt'], check=True)
        subprocess.run([JAVA, '-cp', classpath([classes, *dependencies]),
                        'tv.orbit.shield.GostexPiCheckKt', project / 'app/src/main/res/raw/gostex_pi.mjs'], check=True, timeout=30)


PACKAGES = """
package android.content.pm

class PackageManager {
    companion object { const val PERMISSION_GRANTED = 0 }
    class NameNotFoundException : Exception()
    var enabled = true
    var installed = true
    var visible = true
    var hasService = true
    var exported = true
    val applicationInfo = this
    var permission = "com.termux.permission.RUN_COMMAND"
    fun getApplicationInfo(pkg: String, flags: Int): PackageManager {
        check(pkg == "com.termux")
        if (!visible) throw SecurityException()
        if (!installed) throw NameNotFoundException()
        return this
    }
    fun getServiceInfo(name: android.content.ComponentName, flags: Int): PackageManager {
        check(name == android.content.ComponentName("com.termux", "com.termux.app.RunCommandService"))
        if (!hasService) throw NameNotFoundException()
        return this
    }
}
"""

PLATFORM = """
package android.content

data class ComponentName(val owner: String, val name: String)
class Intent(val action: String) {
    var component: ComponentName? = null
    val extras = mutableMapOf<String, Any>()
    fun putExtra(key: String, value: Any) { extras[key] = value }
}

class Preferences {
    val values = mutableMapOf<String, Any>()
    var writable = true
    fun getString(key: String, fallback: String?) = (values[key] as String?) ?: fallback
    fun edit() = Editor()
    inner class Editor {
        private val updates = mutableMapOf<String, String?>()
        fun remove(key: String) = apply { updates[key] = null }
        fun putString(key: String, value: String) = apply { updates[key] = value }
        fun commit(): Boolean {
            // Android updates its in-memory map before reporting a disk write failure.
            updates.forEach { (key, value) -> if (value == null) values.remove(key) else values[key] = value }
            return writable
        }
    }
}

class Context(val script: String, val launch: (Intent) -> Unit) {
    companion object { const val MODE_PRIVATE = 0 }
    val packageManager = android.content.pm.PackageManager()
    val prefs = Preferences()
    val noBackupFilesDir: java.io.File get() = error("No local credentials expected")
    var permission = 0
    val resources = this
    fun openRawResource(id: Int) = script.byteInputStream()
    fun checkSelfPermission(name: String) = if (name == packageManager.permission) permission else -1
    fun getSharedPreferences(name: String, mode: Int): Preferences {
        check(name == "orbit" && mode == MODE_PRIVATE)
        return prefs
    }
    fun startService(intent: Intent): ComponentName? {
        launch(intent)
        return intent.component
    }
}
"""


if __name__ == '__main__':
    main()
