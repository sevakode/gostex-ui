package tv.orbit.shield

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed

private val vlcReleaseTag = Regex("""vlc-gostex-(\d+\.\d+\.\d+)-(\d+)""")

/** Describes the download on offer, independent of the version already on the TV. */
@Composable internal fun vlcReleaseHint(): String {
    val pin = OfficialApkPolicy.pinFor(OfficialApkPolicy.VLC_PACKAGE) ?: return tr(R.string.vlc_install_source)
    val version = vlcReleaseTag.matchEntire(pin.tag)?.destructured?.let { (base, revision) ->
        "$base-gostex.$revision"
    } ?: pin.tag
    return tr(if (pin.versionCode < VLC_RECOVERY_VERSION) R.string.vlc_install_version_no_recovery
        else R.string.vlc_install_version, version)
}

@Composable internal fun appInstallProgress(percent: Int, fallback: Int): String = when (percent) {
    in 0..99 -> tr(R.string.app_install_progress, percent)
    100 -> tr(R.string.app_install_verifying)
    else -> tr(fallback)
}

@Composable internal fun vlcInstallHint(
    status: OfficialEmulatorApk.InstallStatus?, downloading: Boolean, installing: Boolean, permission: Boolean,
    percent: Int = -1,
): String = when {
    downloading -> appInstallProgress(percent, R.string.vlc_install_cancel_hint)
    installing -> tr(R.string.app_install_confirm)
    permission -> tr(R.string.vlc_install_permission_hint)
    status == OfficialEmulatorApk.InstallStatus.CURRENT -> tr(R.string.vlc_install_installed)
    status == OfficialEmulatorApk.InstallStatus.UNTRUSTED -> tr(R.string.vlc_install_conflict)
    else -> vlcReleaseHint()
}

/** Uses the existing on-demand installer; opening/installing never selects a playback default. */
@Composable internal fun VlcGostexInstallSetting(activity: MainActivity, modifier: Modifier = Modifier) {
    val pkg = OfficialEmulatorApk.VLC_PACKAGE
    val installer = activity.emulatorInstall
    val owner = LocalLifecycleOwner.current
    var revision by remember { mutableIntStateOf(0) }
    val focus = remember { FocusRequester() }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) revision++ }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    val resultRevision = installer.revision
    val status = remember(activity, revision, resultRevision) { OfficialEmulatorApk.installStatus(activity, pkg) }
    val downloading = installer.downloadingPackage == pkg
    val installing = installer.installingPackage == pkg
    val permission = installer.permissionPackage == pkg
    val returnFocus = installer.returnFocusPackage == pkg
    LaunchedEffect(returnFocus, revision, resultRevision) {
        if (returnFocus) repeat(3) {
            withFrameNanos { }
            val focused = owner.lifecycle.withResumed {
                installer.returnFocusPackage == pkg && runCatching { focus.requestFocus() }.getOrDefault(false)
            }
            if (focused) {
                installer.clearReturnFocus(pkg)
                return@LaunchedEffect
            }
        }
    }
    val title = when {
        downloading || installing || permission -> R.string.vlc_install_name
        status == OfficialEmulatorApk.InstallStatus.MISSING -> R.string.vlc_install_title
        status == OfficialEmulatorApk.InstallStatus.CURRENT -> R.string.vlc_install_open
        status == OfficialEmulatorApk.InstallStatus.UPDATE_AVAILABLE -> R.string.vlc_install_update
        else -> R.string.vlc_install_name
    }
    val hint = vlcInstallHint(status, downloading, installing, permission, if (downloading) installer.downloadPercent else -1)
    SettingRow(tr(title), hint, modifier.focusRequester(focus)) {
        when {
            downloading -> installer.cancelDownload(pkg)
            installing -> { activity.notice = activity.getString(R.string.app_install_confirm) }
            permission -> installer.abandonPermission(pkg)
            status == OfficialEmulatorApk.InstallStatus.UNTRUSTED -> { activity.notice = activity.getString(R.string.vlc_install_conflict) }
            status == OfficialEmulatorApk.InstallStatus.CURRENT -> {
                val intent = runCatching {
                    activity.packageManager.getLeanbackLaunchIntentForPackage(pkg)
                        ?: activity.packageManager.getLaunchIntentForPackage(pkg)
                }.getOrNull()
                val current = OfficialEmulatorApk.installStatus(activity, pkg)
                val error = when {
                    current == OfficialEmulatorApk.InstallStatus.UNTRUSTED -> R.string.vlc_install_conflict
                    current != status -> R.string.app_catalog_changed
                    intent == null || intent.component?.packageName != pkg ||
                        (intent.`package` != null && intent.`package` != pkg) -> R.string.vlc_install_failed
                    runCatching { activity.startActivity(intent) }.isFailure -> R.string.vlc_install_failed
                    else -> null
                }
                if (error != null) {
                    revision++
                    activity.notice = activity.getString(error)
                }
            }
            else -> installer.download(pkg, status)
        }
    }
}
