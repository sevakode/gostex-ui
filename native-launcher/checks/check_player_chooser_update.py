"""Exercise the production chooser with synthetic players, focus targets and asynchronous installer state."""
import os
from pathlib import Path
import subprocess
import tempfile

from kotlin_toolchain import COMPILER, JAVA, ROOT

source = (ROOT / "native-launcher/app/src/main/java/tv/orbit/shield/VideoPlayerChooser.kt").read_text()


def part(start, end):
    index = source.index(start)
    return source[index:source.index(end, index)]


policy = part("private fun vlcInstallTitle(", "internal class VideoPlayerChooser(")
models = part("    private data class Player(", "    fun takeCompletedPlayerPackage(")
opening = part("    private fun vlcStatus(", "    private fun launch(")
dismiss = part("        fun dismiss(cancelled:", "        Dialog(onDismissRequest")
click = part("                        if (request !== current) return@SettingRow", "\n                    }")
refresh = part("                if (request !== current || (busy", "\n            }\n        }\n    }")
assert "val returning = waitingForInstall && !busy" in source
assert "LaunchedEffect(current, revision, busy, returning)" in source
assert "if (dismiss(cancelled = false)) launch(current, player, rememberDefault)" in source
assert "if (dismiss()) current.onError()" in source

checks = r'''
private object R { object string {
    const val vlc_install_title = 1
    const val vlc_install_update = 2
} }
private object OfficialEmulatorApk {
    const val VLC_PACKAGE = "tv.gostex.vlc"
    enum class InstallStatus { MISSING, CURRENT, UPDATE_AVAILABLE, UNTRUSTED }
    fun installStatus(activity: Device, pkg: String): InstallStatus {
        check(pkg == VLC_PACKAGE)
        activity.lookups++
        return activity.status
    }
}
private typealias Status = OfficialEmulatorApk.InstallStatus
private class Device(var status: Status) { var lookups = 0 }
private class Intent(val type: String?) { constructor(other: Intent) : this(other.type) }
private class ComponentName(val packageName: String) { fun flattenToString() = packageName }
private class Installer {
    var revision = 0
    var downloading = false
    var installing = false
    var permission = false
    var requests = 0
    fun download(pkg: String) { requests++; downloading = true }
    fun cancelDownload(pkg: String) { downloading = false }
    fun abandonPermission(pkg: String) { permission = false }
    fun clearReturnFocus(pkg: String) {}
}
''' + policy + r'''
private class Fixture(status: Status = Status.UPDATE_AVAILABLE) {
''' + models + r'''
    val activity = Device(status)
    val pkg = OfficialEmulatorApk.VLC_PACKAGE
    val install = Installer()
    var preferred: String? = pkg
    private val prefs = object { fun getString(key: String, fallback: String?) = preferred }
    private var request: Request? = null
    private var players = listOf(Player(ComponentName("other"), "Other"), Player(ComponentName(pkg), "VLC"))
    private fun resolvePlayers(intent: Intent, fromStart: Boolean) = players
    val events = mutableListOf<String>()
    private fun launch(req: Request, player: Player, rememberDefault: Boolean?) {
        events += "launch:" + player.label
        req.onStarted()
    }
''' + opening + r'''
    fun begin(force: Boolean = true, type: String = "video/*") {
        open(Intent(type), force, onStarted = { events += "started" }, onClosed = { events += "closed" },
            onError = { events += "error" })
    }
    fun withoutPlayers() { players = emptyList() }
    fun dialog() = Dialog()
    inner class Dialog {
        private val current = checkNotNull(request)
        private var choices = current.choices
        private var installRequested = false
        var waitingForInstall = false
        var initiallyFocused = false
        var focus = ""
        var frame: () -> Unit = {}
        private fun withFrameNanos(block: () -> Unit) { frame() }
        private inner class Focus(val name: String) {
            fun requestFocus(): Boolean { focus = name; return true }
        }
        private val playerList = object { fun scrollToItem(index: Int) { check(players[index].component.packageName == pkg) } }
        private val defaultFocus = Focus("default")
        private val closeFocus = Focus("close")
        private val installFocus = Focus("install")
        private val installedPlayerFocus = Focus("player")
        val title get() = vlcInstallTitle(choices.vlcStatus)
        val downloading get() = install.downloading
        val installing get() = install.installing
        val permission get() = install.permission
''' + dismiss + r'''
        fun play() {
            val player = choices.players.first { it.component.packageName == pkg }
            if (dismiss(cancelled = false)) launch(current, player, false)
        }
        fun clickInstall() = run SettingRow@ {
''' + click + r'''
        }
        fun refresh() {
            val busy = downloading || permission || installing
            val returning = waitingForInstall && !busy
            val revision = install.revision
            run repeatOnLifecycle@ {
''' + refresh + r'''
            }
        }
    }
}

fun main() {
    Fixture().apply {
        begin(force = false)
        check(events == listOf("launch:VLC", "started") && activity.lookups == 0 && install.requests == 0)
    }
    Fixture().apply {
        begin()
        val ui = dialog()
        check(ui.title == R.string.vlc_install_update)
        ui.play()
        ui.play()
        ui.dismiss()
        check(events == listOf("launch:VLC", "started") && install.requests == 0)
    }
    for (status in listOf(Status.CURRENT, Status.UNTRUSTED)) {
        Fixture(status).apply { begin(); check(dialog().title == null) }
    }
    Fixture().apply { begin(type = "audio/*"); check(dialog().title == null && activity.lookups == 0) }
    Fixture(Status.MISSING).apply {
        withoutPlayers()
        begin()
        val ui = dialog()
        ui.refresh()
        check(ui.title == R.string.vlc_install_title && ui.focus == "install")
    }
    Fixture().apply {
        begin()
        val ui = dialog()
        ui.refresh()
        check(ui.focus == "default")
        ui.clickInstall()
        install.revision++ // permission granted, download in progress
        ui.refresh()
        check(ui.waitingForInstall)
        ui.clickInstall() // cancel without a revision
        ui.refresh()
        check(!ui.waitingForInstall && ui.focus == "install")
        ui.clickInstall()
        install.downloading = false // network failure without a revision
        ui.refresh()
        check(ui.focus == "install" && !ui.waitingForInstall)
        ui.clickInstall()
        install.downloading = false
        install.installing = true
        ui.refresh()
        check(ui.waitingForInstall)
        install.installing = false
        install.revision++ // system installer declined
        ui.refresh()
        check(ui.title == R.string.vlc_install_update && ui.focus == "install")
        ui.clickInstall()
        activity.status = Status.CURRENT
        install.downloading = false
        install.revision++
        ui.frame = { install.revision++ } // stale refresh cannot consume the result
        ui.refresh()
        check(ui.waitingForInstall)
        ui.frame = {}
        ui.refresh()
        check(ui.focus == "player" && ui.title == null && !ui.waitingForInstall)
        check(events.isEmpty() && install.requests == 4 && preferred == pkg)
        ui.dismiss()
        ui.dismiss()
        ui.clickInstall()
        check(events == listOf("closed") && install.requests == 4)
    }
    Fixture().apply {
        preferred = null
        begin(force = false)
        val ui = dialog()
        ui.clickInstall()
        ui.dismiss()
        check(!install.downloading && events == listOf("closed"))
        begin()
        ui.refresh()
        ui.play()
        ui.dismiss()
        check(events == listOf("closed") && dialog().title == R.string.vlc_install_update)
    }
    println("PASS: optional VLC update, direct playback, installer callbacks, cancellation, retry and focus")
}
'''
with tempfile.TemporaryDirectory(prefix="gostex-chooser-") as temp:
    path = Path(temp) / "Checks.kt"
    path.write_text(checks)
    subprocess.run([JAVA, "-cp", os.pathsep.join(map(str, COMPILER)), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-no-stdlib", "-no-reflect", "-classpath", COMPILER[1], "-d", temp, path], check=True, timeout=60)
    subprocess.run([JAVA, "-cp", os.pathsep.join((temp, str(COMPILER[1]))), "ChecksKt"], check=True, timeout=15)
