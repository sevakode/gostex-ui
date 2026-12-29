"""Exercise the production chooser with synthetic players, focus targets and asynchronous installer state."""
import os
from pathlib import Path
import subprocess
import tempfile
import xml.etree.ElementTree as ET

from kotlin_toolchain import COMPILER, JAVA, ROOT

main = ROOT / "native-launcher/app/src/main"
sources = main / "java/tv/orbit/shield"
source = (sources / "VideoPlayerChooser.kt").read_text()
memory = (sources / "VideoChoiceMemory.kt").read_text()
memory = memory[memory.index("internal sealed interface VideoChoiceSource"):].replace("internal ", "private ")
settings = (sources / "VlcGostexInstall.kt").read_text()
catalog = (sources / "InstallableAppCatalogUi.kt").read_text()
preferences = (sources / "TorrPlaybackPreferences.kt").read_text()
threshold = next(line for line in preferences.splitlines() if line.startswith("internal const val VLC_RECOVERY_VERSION"))
hints = settings[settings.index("private val vlcReleaseTag"):settings.index("/** Uses the existing on-demand installer")]
assert "if (downloading) install.downloadPercent else -1" in source
assert "if (downloading) installer.downloadPercent else -1" in settings
assert "if (downloading) appInstallProgress(installer.downloadPercent, statusText)" in catalog
assert "if (statusText == R.string.app_catalog_not_installed) add(vlcReleaseHint())" in catalog
assert 'value = if (isVlc) vlcReleaseHint() else ""' in catalog
for locale in ("values", "values-en", "values-es", "values-ru"):
    labels = ET.parse(main / "res" / locale / "app_catalog.xml")
    assert labels.findtext("string[@name='app_catalog_disabled']"), locale
    xml = ET.parse(main / "res" / locale / "vlc_install.xml")
    assert xml.findtext("string[@name='app_install_progress']").count("%1$d%%") == 1, locale
    assert xml.findtext("string[@name='app_install_verifying']"), locale
    for key in ("vlc_install_version", "vlc_install_version_no_recovery"):
        match = xml.findall(f"string[@name='{key}']")
        assert len(match) == 1 and match[0].text.count("%1$s") == 1, (locale, key)


def part(start, end):
    index = source.index(start)
    return source[index:source.index(end, index)]


policy = part("private fun vlcInstallTitle(", "internal class VideoPlayerChooser(")
observer = part("    init {\n        activity.lifecycle.addObserver(", "    private data class Player(")
is_open = part("    val isOpen:", "    private var onPlayerReturned:")
models = part("    private data class Player(", "    fun takeCompletedPlayerPackage(")
opening = part("    private fun vlcStatus(", "    private fun launch(")
resume = part("            fun decide(choice:", "            return\n        }")
save_default = part("            if (rememberDefault == true)", "            req.onStarted()")
player_closed = part("        onPlayerClosed.also", "        val navigate =")
dialog_state = part("        var waitingForInstall by remember(current)", "        val defaultFocus =")
dialog_state = dialog_state.replace(" by remember(current) { mutableStateOf(", " = ").replace(") }\n", "\n")
dialog_state = dialog_state.replace("var choices =", "private var choices =")
toggle = part("isSelected = rememberDefault, trailing =", "\n                    }").split(") {", 1)[1]
play = part("                            if (dismiss(cancelled = false))", "\n                        }")
for locale in ("values", "values-en", "values-es", "values-ru"):
    assert ET.parse(main / "res" / locale / "movies.xml").findtext("string[@name='movies_growing_retry_open']")
dismiss = part("        fun dismiss(cancelled:", "        Dialog(onDismissRequest")
offer = part("                val offeredStatus = choices.vlcStatus", "                if (actionTitle != null")
click = part("SettingRow(tr(title), hint, Modifier.focusRequester(installFocus)) {", "\n                    }").split("{", 1)[1]
cancel = part("                    SettingRow(tr(R.string.cancel), modifier = Modifier.focusRequester(closeFocus)) {",
              "\n                    }").split("{", 1)[1]
settings_click = settings.split("SettingRow(tr(title), hint, modifier.focusRequester(focus)) {", 1)[1].split("\n    }", 1)[0]
package_state = catalog[catalog.index("internal data class CatalogPackageState"):catalog.index("/** A bounded, on-demand catalog")]
package_state = (package_state.replace("internal ", "private ").replace("MainActivity", "Device")
                 .replace("Intent?", "Launch?").replace("CancellationException", "java.util.concurrent.CancellationException"))
settings_focus = settings.split("LaunchedEffect(returnFocus, revision, resultRevision) {", 1)[1].split("\n    }", 1)[0]
refresh = part("                if (request !== current || (busy", "\n            }\n        }\n    }")
assert "val returning = waitingForInstall && !busy" in source
assert "LaunchedEffect(current, revision, busy, returning)" in source
assert "Dialog(onDismissRequest = { dismiss() })" in source

checks = r'''
private object R { object string {
    const val vlc_install_title = 1
    const val vlc_install_update = 2
    const val vlc_install_source = 3
    const val vlc_install_version = 4
    const val vlc_install_version_no_recovery = 5
    const val vlc_install_cancel_hint = 6
    const val app_install_confirm = 7
    const val vlc_install_permission_hint = 8
    const val vlc_install_installed = 9
    const val vlc_install_conflict = 10
    const val app_install_progress = 11
    const val app_install_verifying = 12
    const val prefetch_resume_question = 13
    const val prefetch_resume = 14
    const val prefetch_from_start = 15
    const val cancel = 16
    const val app_catalog_changed = 17
    const val app_catalog_no_screen = 18
    const val app_catalog_disabled = 19
    const val app_catalog_open_failed = 20
    const val vlc_install_name = 21
} }
private class AlertDialog {
    lateinit var resume: () -> Unit
    lateinit var start: () -> Unit
    lateinit var cancel: () -> Unit
    var dismissed = false
    fun dismiss() { dismissed = true }
    fun show() {}
    class Builder(device: Device) {
        val prompt = AlertDialog()
        fun setTitle(id: Int) = this
        fun setPositiveButton(id: Int, action: (Any, Int) -> Unit) = apply { prompt.resume = { action(prompt, id) } }
        fun setNeutralButton(id: Int, action: (Any, Int) -> Unit) = apply { prompt.start = { action(prompt, id) } }
        fun setNegativeButton(id: Int, action: (Any, Int) -> Unit) = this
        fun setOnCancelListener(action: (Any) -> Unit) = apply { prompt.cancel = { action(prompt) } }
        fun create() = prompt
    }
}
private annotation class Composable
private fun tr(id: Int, vararg args: Any) = listOf(id, *args).joinToString("|")
private object OfficialApkPolicy {
    const val VLC_PACKAGE = "tv.gostex.vlc"
    data class Pin(val tag: String, val versionCode: Long)
    var pin: Pin? = null
    fun pinFor(pkg: String): Pin? { check(pkg == VLC_PACKAGE); return pin }
}
''' + threshold + '\nprivate object Hints {\n' + hints + r'''
}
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
private class Lifecycle {
    enum class Event { ON_RESUME, ON_STOP, ON_DESTROY }
    private lateinit var observer: LifecycleEventObserver
    fun addObserver(value: LifecycleEventObserver) { observer = value }
    fun send(event: Event) = observer.onStateChanged(this, event)
}
private fun interface LifecycleEventObserver { fun onStateChanged(owner: Lifecycle, event: Lifecycle.Event) }
private typealias ComponentActivity = Device
private object PortableRestoreStartup { var ready = true }
private object PortableMaintenance { var running = false }
private open class ViewModel { open fun onCleared() {} }
private class Uri(val scheme: String)
private class Application { val closed = mutableListOf<Uri>() }
private object TorrGrowingVideo {
    fun close(app: Application, uri: Uri) { app.closed += uri }
}
''' + memory + r'''
// Only an immutable description crosses windows. All actions bind to the replacement.
private class Video(val uri: Uri = Uri("content"), val resume: Boolean = false) : VideoChoiceSource {
    override fun reopen(owner: ComponentActivity) {
        owner.reopened += this
        if (owner.valid) owner.chooser.begin(force = false, video = this)
    }
}
private class Launch(val component: ComponentName?, val `package`: String? = null)
private class Device(var status: Status) {
    val lifecycle = Lifecycle()
    var isChangingConfigurations = false
    var isFinishing = false
    var isDestroyed = false
    var valid = true
    val reopened = mutableListOf<Video>()
    lateinit var chooser: Fixture
    var lookups = 0
    var notice = 0
    fun getString(id: Int, vararg values: Int): Int {
        if (id == R.string.app_catalog_open_failed) check(values.single() == R.string.vlc_install_name)
        return id
    }
    var enabled = true
    var launchFails = false
    fun getApplicationInfo(pkg: String, flags: Int) = this
    val packageManager get() = this
    var leanback: Launch? = Launch(ComponentName(OfficialEmulatorApk.VLC_PACKAGE))
    var fallback: Launch? = null
    var resolve: () -> Unit = {}
    fun getLeanbackLaunchIntentForPackage(pkg: String): Launch? { resolve(); return leanback }
    fun getLaunchIntentForPackage(pkg: String) = fallback
    val opened = mutableListOf<Launch>()
    fun startActivity(intent: Launch) { check(!launchFails); opened += intent }
}
''' + package_state + r'''
private class Intent(val type: String?, val data: Uri? = null) {
    constructor(other: Intent) : this(other.type, other.data)
}
private class ComponentName(val packageName: String) { fun flattenToString() = packageName }
private class Installer {
    var revision = 0
    var downloading = false
    var installing = false
    var permission = false
    val expected = mutableListOf<Status>()
    val requests get() = expected.size
    var returnFocusPackage: String? = null
    fun download(pkg: String, status: Status) {
        check(pkg == OfficialEmulatorApk.VLC_PACKAGE)
        expected += status
        downloading = true
    }
    fun cancelDownload(pkg: String) { downloading = false }
    fun abandonPermission(pkg: String) { permission = false }
    fun clearReturnFocus(pkg: String) { if (returnFocusPackage == pkg) returnFocusPackage = null }
}
private class Settings(val status: Status = Status.CURRENT) {
    val activity = Device(status)
    val installer = Installer()
    val pkg = OfficialEmulatorApk.VLC_PACKAGE
    var snapshot = catalogPackageState(activity, pkg)
    var revision = 0
    fun click() {
        val downloading = installer.downloading
        val installing = installer.installing
        val permission = installer.permission
''' + settings_click + r'''
    }
    var attempts = 0
    var readyAt = 2
    private fun withFrameNanos(block: () -> Unit) { block() }
    private fun withResumed(block: () -> Boolean) = block()
    private fun requestFocus() = ++attempts >= readyAt
    fun restore() = run LaunchedEffect@ {
        val returnFocus = installer.returnFocusPackage == pkg
        val owner = this
        val focus = this
''' + settings_focus + r'''
    }
    private val lifecycle get() = this
}
''' + policy + r'''
private class Windows {
    val app = Application()
    val memory = VideoChoiceMemory(app)
    val install = Installer()
}
private class Fixture(status: Status = Status.UPDATE_AVAILABLE, val windows: Windows = Windows()) {
''' + models + r'''
    val activity = Device(status).also { it.chooser = this }
    val pkg = OfficialEmulatorApk.VLC_PACKAGE
    val install = windows.install
    var preferred: String? = pkg
    private val prefs = object {
        fun getString(key: String, fallback: String?) = preferred
        fun edit() = this
        fun putString(key: String, value: String?) = apply { check(key == "video.default_player"); preferred = value }
        fun remove(key: String) = putString(key, null)
        fun apply() {}
    }
    private val memory = windows.memory
    private var restoring: VideoChoiceState? = null
    private var request: Request? = null
    private var resumePrompt: Pair<AlertDialog, Request>? = null
    private var onPlayerClosed: (() -> Unit)? = null
''' + is_open + observer + r'''
    fun prompt() = checkNotNull(resumePrompt).first
    fun resume() = activity.lifecycle.send(Lifecycle.Event.ON_RESUME)
    fun destroy(changing: Boolean = false) {
        activity.isChangingConfigurations = changing
        activity.isDestroyed = true
        activity.lifecycle.send(Lifecycle.Event.ON_DESTROY)
    }
    fun finishPlayer() {
''' + player_closed + r'''
    }
    private var players = listOf(Player(ComponentName("other"), "Other"), Player(ComponentName(pkg), "VLC"))
    private fun resolvePlayers(intent: Intent, fromStart: Boolean) = players
    val events = mutableListOf<String>()
    private fun launch(req: Request, player: Player, rememberDefault: Boolean?) {
        if (req.askResume) {
''' + resume + r'''
            return
        }
        if (req.fromStart) events += "from-start"
        events += "launch:" + player.label
        onPlayerClosed = req.onClosed
''' + save_default + r'''
        req.onStarted()
    }
''' + opening + r'''
    fun begin(force: Boolean = true, type: String = "video/*", video: Video? = null, resume: Boolean = video?.resume == true) {
        open(Intent(type, video?.uri), force, askResume = resume, reopen = video,
            onStarted = { events += "started" }, onError = { events += "error" }, onClosed = {
                events += "closed"
                if (video?.uri?.scheme == "content") TorrGrowingVideo.close(windows.app, video.uri)
            })
    }
    fun withoutPlayers() { players = emptyList() }
    fun dialog() = Dialog()
    inner class Dialog {
        private val current = checkNotNull(request)
''' + dialog_state + r'''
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
        fun toggleDefault() = run SettingRow@ {
''' + toggle + r'''
        }
        fun play() {
            val player = choices.players.first { it.component.packageName == pkg }
''' + play + r'''
        }
        fun cancel() {
''' + cancel + r'''
        }
        fun installAction(): () -> Unit {
''' + offer + r'''
            val downloading = this.downloading
            val installing = this.installing
            val permission = this.permission
            return SettingRow@ {
''' + click + r'''
            }
        }
        fun clickInstall() = installAction().invoke()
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

private fun checkWindowTransfer() {
    val video = Video()
    val windows = Windows()
    val first = Fixture(windows = windows)
    first.begin(video = video)
    val old = first.dialog()
    old.toggleDefault()
    old.clickInstall()
    first.activity.lifecycle.send(Lifecycle.Event.ON_STOP)
    check(first.isOpen && windows.memory.take() == null && windows.app.closed.isEmpty())
    first.destroy(changing = true)
    old.toggleDefault()
    old.play()
    old.cancel()
    old.clickInstall()
    check(!first.isOpen && first.events.isEmpty() && windows.app.closed.isEmpty())
    check(windows.install.downloading && windows.install.requests == 1)

    // A transient window destroyed before RESUME must leave the handoff intact.
    Fixture(windows = windows).destroy(changing = true)
    val second = Fixture(windows = windows)
    second.resume()
    second.resume()
    check(second.activity.reopened == listOf(video) && second.isOpen && second.events.isEmpty())
    val restored = second.dialog()
    check(restored.rememberDefault && restored.waitingForInstall && restored.installRequested)
    restored.refresh()
    check(restored.waitingForInstall)
    windows.install.downloading = false
    windows.install.revision++
    second.activity.status = Status.CURRENT
    restored.refresh()
    check(restored.focus == "player" && !restored.waitingForInstall && second.events.isEmpty())
    second.destroy(changing = true)

    val third = Fixture(Status.CURRENT, windows)
    third.preferred = "other"
    third.resume()
    val latest = third.dialog()
    check(latest.rememberDefault && !latest.waitingForInstall && !latest.installRequested)
    restored.play()
    restored.dismiss()
    check(first.events.isEmpty() && second.events.isEmpty() && third.events.isEmpty())
    check(third.preferred == "other" && windows.app.closed.isEmpty())
    latest.play()
    third.resume()
    check(!third.isOpen && third.activity.reopened == listOf(video))
    check(third.events == listOf("launch:VLC", "started") && third.preferred == third.pkg)
    windows.memory.onCleared()
    check(windows.app.closed.isEmpty())
    third.finishPlayer()
    third.finishPlayer()
    check(third.events == listOf("launch:VLC", "started", "closed"))
    check(windows.app.closed == listOf(video.uri))

    // A prompt may be showing even when a default player skipped the first chooser.
    val previous = Fixture()
    val episode = Video(resume = true)
    previous.begin(force = false, video = episode)
    val stale = previous.prompt()
    previous.destroy(changing = true)
    val current = Fixture(windows = previous.windows)
    current.resume()
    val dialog = current.dialog()
    check(stale.dismissed && !dialog.rememberDefault && current.events.isEmpty())
    dialog.play()
    stale.resume()
    stale.start()
    stale.cancel()
    check(previous.events.isEmpty() && current.windows.app.closed.isEmpty() && current.preferred == current.pkg)
    current.prompt().start()
    check(current.events == listOf("from-start", "launch:VLC", "started") && current.preferred == null)
    current.finishPlayer()
    check(current.windows.app.closed == listOf(episode.uri))
    println("PASS: single chooser handoff across rotations, stale actions, installer focus, default and resume prompt")
}

private fun checkGrantCleanup() {
    val video = Video()
    for (finishing in listOf(false, true)) {
        val window = Fixture()
        window.begin(video = video)
        window.activity.isFinishing = finishing
        window.destroy(changing = finishing)
        check(window.events == listOf("closed") && window.windows.memory.take() == null)
        check(window.windows.app.closed == listOf(video.uri))
    }
    for (reason in listOf("cancel", "invalid", "busy", "startup", "newer", "unavailable", "cleared")) {
        val previous = Fixture()
        previous.begin(video = video)
        previous.destroy(changing = true)
        val windows = previous.windows
        val next = Fixture(Status.CURRENT, windows)
        when (reason) {
            "invalid" -> next.activity.valid = false
            "busy" -> PortableMaintenance.running = true
            "startup" -> PortableRestoreStartup.ready = false
            "newer" -> next.begin()
            "unavailable" -> next.withoutPlayers()
            "cleared" -> windows.memory.onCleared()
        }
        next.resume()
        PortableMaintenance.running = false
        PortableRestoreStartup.ready = true
        if (reason == "cancel") {
            check(windows.app.closed.isEmpty())
            val ui = next.dialog()
            ui.cancel()
            ui.cancel()
        }
        next.activity.valid = true
        next.resume()
        check(next.isOpen == (reason == "newer"))
        val reopened = reason in listOf("invalid", "unavailable", "cancel")
        check(next.activity.reopened == if (reopened) listOf(video) else emptyList<Video>())
        check(previous.events.isEmpty())
        check(next.events == when (reason) {
            "unavailable" -> listOf("closed", "error")
            "cancel" -> listOf("closed")
            else -> emptyList()
        })
        windows.memory.onCleared()
        check(windows.app.closed == listOf(video.uri)) { reason }
    }
    val windows = Windows()
    val stream = Video(Uri("https"))
    val replacement = VideoChoiceState(stream)
    windows.memory.hold(VideoChoiceState(video), video.uri)
    windows.memory.hold(replacement, stream.uri)
    check(windows.memory.take() === replacement && windows.memory.take() == null)
    windows.memory.onCleared()
    check(windows.app.closed == listOf(video.uri))
    println("PASS: exactly one release on finish, rejection, cancellation, supersession or ViewModel clearance")
}

fun main() {
    checkWindowTransfer()
    checkGrantCleanup()
    tv.orbit.shield.checkHttpOpening()
    for (status in listOf(Status.MISSING, Status.UPDATE_AVAILABLE)) {
        fun offer() = Hints.vlcInstallHint(status, false, false, false)
        OfficialApkPolicy.pin = OfficialApkPolicy.Pin("vlc-gostex-3.7.2-3", 13070220L)
        check(offer() == tr(R.string.vlc_install_version_no_recovery, "3.7.2-gostex.3"))
        check(Hints.vlcInstallHint(status, true, false, false) == tr(R.string.vlc_install_cancel_hint))
        for (percent in listOf(0, 42, 99)) {
            check(Hints.vlcInstallHint(status, true, false, false, percent) == tr(R.string.app_install_progress, percent))
        }
        check(Hints.vlcInstallHint(status, true, false, false, 100) == tr(R.string.app_install_verifying))
        check(Hints.vlcInstallHint(status, true, false, false, 101) == tr(R.string.vlc_install_cancel_hint))
        check(Hints.vlcInstallHint(status, false, true, false, 100) == tr(R.string.app_install_confirm))
        check(Hints.vlcInstallHint(status, false, false, false, 42) == offer())
        check(Hints.vlcInstallHint(status, false, true, false) == tr(R.string.app_install_confirm))
        check(Hints.vlcInstallHint(status, false, false, true) == tr(R.string.vlc_install_permission_hint))
        OfficialApkPolicy.pin = OfficialApkPolicy.Pin("vlc-gostex-3.7.2-5", 13070240L)
        check(offer() == tr(R.string.vlc_install_version, "3.7.2-gostex.5"))
        OfficialApkPolicy.pin = OfficialApkPolicy.Pin("vlc-gostex-3.7.2-8", 13070270L)
        check(offer() == tr(R.string.vlc_install_version, "3.7.2-gostex.8"))
        OfficialApkPolicy.pin = OfficialApkPolicy.Pin("future-tag", 13070250L)
        check(offer() == tr(R.string.vlc_install_version, "future-tag"))
    }
    check(Hints.vlcInstallHint(Status.CURRENT, false, false, false) == tr(R.string.vlc_install_installed))
    check(Hints.vlcInstallHint(Status.UNTRUSTED, false, false, false) == tr(R.string.vlc_install_conflict))
    println("PASS: VLC offer version, recovery threshold, installer status and translations")
    for ((shown, changed) in listOf(Status.MISSING to Status.UPDATE_AVAILABLE, Status.UPDATE_AVAILABLE to Status.MISSING)) {
        Fixture(shown).apply {
            begin()
            val ui = dialog()
            val pressed = ui.installAction()
            activity.status = changed
            ui.refresh()
            pressed()
            check(install.expected == listOf(shown))
        }
        Settings(shown).apply {
            activity.status = changed
            click()
            check(installer.expected == listOf(shown) && activity.opened.isEmpty())
        }
    }
    for (changed in listOf(Status.MISSING, Status.UPDATE_AVAILABLE, Status.UNTRUSTED)) {
        Settings().apply {
            activity.resolve = { activity.status = changed }
            click()
            check(activity.opened.isEmpty() && installer.requests == 0 && revision == 1)
            check(activity.notice == if (changed == Status.UNTRUSTED) R.string.vlc_install_conflict else R.string.app_catalog_changed)
        }
    }
    val vlc = OfficialEmulatorApk.VLC_PACKAGE
    for (target in listOf(null, Launch(null), Launch(ComponentName("other")), Launch(ComponentName(vlc), "other"))) {
        Settings().apply {
            activity.leanback = target
            click()
            check(activity.opened.isEmpty() && activity.notice == R.string.app_catalog_no_screen)
            check(installer.requests == 0)
        }
    }
    Settings().apply {
        activity.leanback = null
        activity.enabled = false
        snapshot = catalogPackageState(activity, pkg)
        click()
        check(activity.notice == R.string.app_catalog_disabled && activity.opened.isEmpty())
        activity.enabled = true
        activity.leanback = Launch(ComponentName(pkg))
        click()
        check(activity.notice == R.string.app_catalog_changed && activity.opened.isEmpty())
        snapshot = catalogPackageState(activity, pkg)
        activity.launchFails = true
        click()
        check(activity.notice == R.string.app_catalog_open_failed && activity.opened.isEmpty())
        check(installer.requests == 0)
        activity.launchFails = false
        click()
        check(activity.opened.single() == activity.leanback)
    }
    Settings().apply {
        click()
        activity.fallback = Launch(ComponentName(pkg), pkg)
        activity.leanback = null
        click()
        check(activity.opened.size == 2 && activity.opened.last() == activity.fallback && revision == 0)
        installer.returnFocusPackage = pkg
        restore()
        check(attempts == 2 && installer.returnFocusPackage == null)
    }
    Settings().apply {
        readyAt = 4
        installer.returnFocusPackage = pkg
        restore()
        check(attempts == 3 && installer.returnFocusPackage == pkg)
        restore()
        check(attempts == 4 && installer.returnFocusPackage == null)
    }
    println("PASS: preserved VLC actions, Settings launch validation and bounded focus retry")
    Fixture().apply {
        begin(resume = true)
        dialog().play()
        val old = prompt()
        check(events.isEmpty())
        begin(resume = true, force = false)
        check(old.dismissed)
        old.resume()
        old.cancel()
        val replaced = prompt()
        check(events == listOf("closed"))
        replaced.start()
        replaced.resume()
        destroy()
        check(events == listOf("closed", "from-start", "launch:VLC", "started"))
    }
    Fixture().apply {
        begin(resume = true, force = false)
        val first = prompt()
        first.cancel()
        first.resume()
        begin(resume = true, force = false)
        val last = prompt()
        destroy()
        last.start()
        check(last.dismissed && events == listOf("closed", "closed"))
        begin(resume = true, force = false)
        prompt().resume()
        check(events.takeLast(2) == listOf("launch:VLC", "started"))
    }
    Fixture().apply {
        begin()
        val old = dialog()
        destroy()
        old.play()
        check(events == listOf("closed"))
    }
    println("PASS: resume choice, cancellation, replacement, destruction and stale confirmation")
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
        Fixture(status).apply {
            begin()
            val ui = dialog()
            ui.clickInstall()
            check(ui.title == null && install.requests == 0 && !ui.waitingForInstall)
        }
    }
    Fixture().apply {
        begin(type = "audio/*")
        val ui = dialog()
        ui.clickInstall()
        check(ui.title == null && activity.lookups == 0 && install.requests == 0 && !ui.waitingForInstall)
    }
    Fixture(Status.MISSING).apply {
        withoutPlayers()
        begin()
        val ui = dialog()
        ui.refresh()
        check(ui.title == R.string.vlc_install_title && ui.focus == "install")
        activity.status = Status.UNTRUSTED
        ui.refresh()
        check(ui.title == null && ui.focus == "close")
        ui.cancel()
        ui.cancel()
        check(events == listOf("closed"))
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
# Compile the HTTP handoff and extension policy intact. The fake verifier can invalidate
# the UI or the journal while the production function is suspended on Dispatchers.IO.
http_fixtures = {
    "Content.kt": r'''package android.content
object ClipData { fun newRawUri(label: String, document: String) = document }
class Intent(val action: String) {
    companion object { const val ACTION_VIEW = "view"; const val FLAG_GRANT_READ_URI_PERMISSION = 1 }
    var data = ""; var type = ""; var clipData = ""; var flags = 0
    fun setDataAndType(uri: String, mime: String) = apply { data = uri; type = mime }
    fun addFlags(value: Int) = apply { flags = flags or value }
}
''',
    "Mime.kt": r'''package android.webkit
object MimeTypeMap {
    fun getSingleton() = this
    fun getMimeTypeFromExtension(ext: String) = if (ext == "pdf") "application/pdf" else null
}
''',
    "Lifecycle.kt": r'''package androidx.lifecycle
class Lifecycle {
    enum class State { STARTED, RESUMED; fun isAtLeast(state: State) = this >= state }
    var currentState = State.RESUMED
}
''',
    "HttpChecks.kt": r'''package tv.orbit.shield
import android.content.Intent
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking

data class TorrDownloadJob(val id: String, val finalName: String)
object TorrDownloadStore { val jobs = MutableStateFlow(emptyList<TorrDownloadJob>()) }
object PortableMaintenance { var running = false }
object TorrDownloadDocuments {
    const val uri = "content://tv.orbit.shield.local-downloads/tree/local/document/local%2Fsample"
    fun verifyCompletedHttp(activity: MainActivity, job: TorrDownloadJob): String {
        check(job == activity.job && !activity.verified)
        activity.afterCheck(activity)
        activity.verified = true
        return uri
    }
}
class MainActivity(val job: TorrDownloadJob, val afterCheck: MainActivity.() -> Unit) {
    val lifecycle = Lifecycle()
    var isFinishing = false; var isDestroyed = false; var verified = false
    val contentResolver = this
    fun getType(uri: String) = if (job.finalName == "noext") null else "text/plain"
    val opened = mutableListOf<Pair<String?, String>>()
    private fun record(intent: Intent, id: String?) {
        check(verified && intent.action == Intent.ACTION_VIEW)
        check(intent.data == TorrDownloadDocuments.uri && intent.clipData == intent.data)
        check(intent.flags == Intent.FLAG_GRANT_READ_URI_PERMISSION)
        opened += id to intent.type
    }
    fun openDownloadedVideo(intent: Intent, jobId: String) = record(intent, jobId)
    fun startActivity(intent: Intent) = record(intent, null)
}
fun checkHttpOpening() = runBlocking {
    suspend fun open(name: String, change: MainActivity.() -> Unit = {}): List<Pair<String?, String>> {
        val job = TorrDownloadJob("item-42", name)
        val activity = MainActivity(job, change)
        TorrDownloadStore.jobs.value = listOf(job)
        PortableMaintenance.running = false
        val result = runCatching { openCompletedHttpDownload(activity, job) }
        if (activity.verified) result.getOrThrow()
        else check(result.exceptionOrNull() is java.io.IOException)
        return activity.opened
    }
    for (name in listOf("show.MKV", "episode.mp4", "film.m2ts"))
        check(open(name) == listOf("item-42" to "video/*"))
    check(open("movie.mkv.PDF") == listOf(null to "application/pdf"))
    check(open("notes.custom") == listOf(null to "text/plain"))
    check(open("noext") == listOf(null to "application/octet-stream"))
    for (name in listOf("show.mkv", "file.pdf")) {
        check(open(name) { throw java.io.IOException("File changed") }.isEmpty())
        check(open(name) { lifecycle.currentState = Lifecycle.State.STARTED }.isEmpty())
        check(open(name) { isFinishing = true }.isEmpty())
        check(open(name) { isDestroyed = true }.isEmpty())
        check(open(name) { PortableMaintenance.running = true }.isEmpty())
        check(open(name) { TorrDownloadStore.jobs.value = emptyList() }.isEmpty())
        check(open(name) { TorrDownloadStore.jobs.value = listOf(job.copy(finalName = "new.mp4")) }.isEmpty())
    }
    println("PASS: verified HTTP video goes to the chooser, other documents use VIEW, stale results never launch")
}
''',
}
with tempfile.TemporaryDirectory(prefix="gostex-chooser-") as temp:
    path = Path(temp) / "Checks.kt"
    path.write_text(checks)
    for name, body in http_fixtures.items():
        (Path(temp) / name).write_text(body)
    cp = os.pathsep.join(map(str, (COMPILER[1], COMPILER[4])))
    subprocess.run([JAVA, "-cp", os.pathsep.join(map(str, COMPILER)), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-no-stdlib", "-no-reflect", "-classpath", cp, "-d", temp, path,
                    sources / "HttpDownloadFileView.kt", sources / "TorrPlayback.kt",
                    *(Path(temp) / name for name in http_fixtures)], check=True, timeout=60)
    subprocess.run([JAVA, "-cp", os.pathsep.join((temp, cp)), "ChecksKt"], check=True, timeout=15)
