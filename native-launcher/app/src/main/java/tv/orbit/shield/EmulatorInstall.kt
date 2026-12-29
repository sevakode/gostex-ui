package tv.orbit.shield

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext

/** Offer a source only for a confirmed missing package. Installation remains Android's decision. */
internal fun MainActivity.offerMissingEmulator(spec: PlatformSpec): Boolean {
    val pkg = ComponentName.unflattenFromString(spec.component)?.packageName ?: return false
    val missing = try {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(pkg, 0)
        false
    } catch (_: PackageManager.NameNotFoundException) { true }
      catch (_: Exception) { return false }
    if (!missing) return false
    val dialog = android.app.AlertDialog.Builder(this)
        .setTitle(R.string.emulator_install_title)
        .setMessage(getString(R.string.emulator_install_message, spec.emulator))
        .setPositiveButton(R.string.emulator_install_store) { _, _ ->
            val market = Uri.parse("market://details").buildUpon().appendQueryParameter("id", pkg).build()
            val web = Uri.parse("https://play.google.com/store/apps/details").buildUpon().appendQueryParameter("id", pkg).build()
            val storeIntent = Intent(Intent.ACTION_VIEW, market)
            @Suppress("DEPRECATION")
            val handlers = runCatching { packageManager.queryIntentActivities(storeIntent, PackageManager.MATCH_DEFAULT_ONLY) }.getOrDefault(emptyList())
            val opened = (handlers.isNotEmpty() && runCatching {
                if (handlers.size == 1) startActivity(storeIntent.setPackage(handlers.single().activityInfo.packageName))
                else startActivity(Intent.createChooser(storeIntent, getString(R.string.emulator_install_store)))
            }.isSuccess) || runCatching { startActivity(Intent(Intent.ACTION_VIEW, web)) }.isSuccess
            if (!opened) notice = getString(R.string.emulator_install_no_store)
        }
        .setNegativeButton(R.string.cancel, null)
    if (OfficialEmulatorApk.supports(pkg)) dialog.setNeutralButton(R.string.emulator_install_direct) { _, _ -> downloadOfficialEmulator(pkg) }
    dialog.show()
    return true
}

internal fun MainActivity.downloadOfficialEmulator(pkg: String) = emulatorInstall.download(pkg)

/** A first-run reminder belongs to this Termux install only. It is never exported. */
internal object TermuxFirstRun {
    private const val KEY = "agent.termux.pendingFirstInstall"
    private const val OPENED = "agent.termux.openedFirstInstall"
    private fun prefs(context: Context) = context.getSharedPreferences("orbit", Context.MODE_PRIVATE)
    private fun installedAt(context: Context): Long? = try {
        context.packageManager.getPackageInfo(OfficialApkPolicy.TERMUX_PACKAGE, 0).firstInstallTime.takeIf { it > 0L }
    } catch (_: PackageManager.NameNotFoundException) { null }
    catch (_: SecurityException) { null }

    fun begin(context: Context) {
        val stamp = installedAt(context) ?: return
        prefs(context).edit().putLong(KEY, stamp).apply()
    }

    private fun matches(context: Context, key: String): Boolean {
        val stamp = try { prefs(context).getLong(key, 0L) } catch (_: ClassCastException) { 0L }
        return stamp > 0L && stamp == installedAt(context)
    }

    fun pending(context: Context) = matches(context, KEY)

    // Android TV may reclaim the launcher while the user waits for the shell.
    // Launching the app never implies that command access has been granted.
    fun opened(context: Context) = matches(context, OPENED)

    fun markOpened(context: Context) {
        val stamp = installedAt(context) ?: return
        prefs(context).edit().putLong(KEY, stamp).putLong(OPENED, stamp).apply()
    }

    fun done(context: Context) {
        prefs(context).edit().remove(KEY).remove(OPENED).apply()
    }
}

/** Owns the install request and its Android results for the activity that opened it. */
internal class EmulatorInstall(
    private val activity: ComponentActivity,
    private val updateNotice: (String) -> Unit = {},
    private val currentNotice: (() -> String)? = null,
) {
    private var stagedApk: File? = null
    private var downloadJob: Job? = null
    private var downloadNotice = ""
    private var pendingPermissionPackage by mutableStateOf<String?>(null)
    private var pendingUpdate = false
    private var permissionAbandoned by mutableStateOf(false)
    var downloadingPackage by mutableStateOf<String?>(null)
        private set
    var downloadPercent by mutableIntStateOf(-1)
        private set
    var installingPackage by mutableStateOf<String?>(null)
        private set
    val permissionPackage: String? get() = pendingPermissionPackage.takeUnless { permissionAbandoned }
    var returnFocusPackage by mutableStateOf<String?>(null)
        private set
    var revision by mutableIntStateOf(0)
        private set
    var message by mutableStateOf("")
        private set

    private val permissionLauncher = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val pkg = pendingPermissionPackage ?: return@registerForActivityResult
        if (permissionAbandoned) {
            pendingPermissionPackage = null
            permissionAbandoned = false
            revision++
            replaceMessage(activity.getString(R.string.app_install_confirm), "")
        } else finishPermission(pkg)
    }
    private val apkLauncher = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        finishInstall(it.resultCode)
    }

    fun restore(state: Bundle?) {
        if (state == null) return
        pendingPermissionPackage = state.getString("pendingEmulatorPermission")?.takeIf(OfficialEmulatorApk::supports)
        pendingUpdate = pendingPermissionPackage == OfficialEmulatorApk.VLC_PACKAGE && state.getBoolean("pendingEmulatorUpdate")
        permissionAbandoned = pendingPermissionPackage != null && state.getBoolean("pendingEmulatorPermissionAbandoned")
        val pkg = state.getString("pendingEmulatorPackage")?.takeIf(OfficialEmulatorApk::supports) ?: return
        // Android still owns this result slot even if it reclaimed our cache in the meantime.
        installingPackage = pkg
        stagedApk = OfficialEmulatorApk.restoreAttempt(activity, state.getString("pendingEmulatorApk"))
    }

    fun save(state: Bundle) {
        state.putString("pendingEmulatorPermission", pendingPermissionPackage)
        state.putBoolean("pendingEmulatorUpdate", pendingUpdate)
        state.putBoolean("pendingEmulatorPermissionAbandoned", permissionAbandoned)
        state.putString("pendingEmulatorPackage", installingPackage)
        state.putString("pendingEmulatorApk", stagedApk?.name)
    }

    fun clearReturnFocus(pkg: String) {
        if (returnFocusPackage == pkg) returnFocusPackage = null
    }

    fun cancelDownload(pkg: String) {
        if (downloadingPackage != pkg || installingPackage != null) return
        val job = downloadJob ?: return
        // DNS or TLS may still be unwinding. Allow a retry with its own staging file immediately.
        replaceMessage(downloadNotice, "")
        clearDownload()
        job.cancel()
    }

    private fun clearDownload() {
        downloadJob = null
        downloadingPackage = null
        downloadNotice = ""
        downloadPercent = -1
    }

    /** Retain the result slot until Android returns so a late grant cannot resume or replace an attempt. */
    fun abandonPermission(pkg: String) {
        if (permissionPackage != pkg) return
        permissionAbandoned = true
        replaceMessage(activity.getString(R.string.emulator_install_permission), "")
    }

    private fun showMessage(value: String) {
        message = value
        updateNotice(value)
    }

    private fun replaceMessage(previous: String, value: String) {
        val visibleNotice = currentNotice?.invoke() ?: message
        if (message == previous) message = value
        if (visibleNotice == previous) updateNotice(value)
    }

    fun download(pkg: String, expected: OfficialEmulatorApk.InstallStatus = OfficialEmulatorApk.InstallStatus.MISSING) {
        if (!OfficialEmulatorApk.supports(pkg) || PortableMaintenance.running) return
        val isPlayer = pkg == "com.brouken.player"
        val isVlc = pkg == OfficialEmulatorApk.VLC_PACKAGE
        val isTermux = pkg == OfficialApkPolicy.TERMUX_PACKAGE
        fun failed() = activity.getString(when {
            isTermux -> R.string.pi_termux_failed
            isVlc -> R.string.vlc_install_failed
            isPlayer -> R.string.just_player_failed
            else -> R.string.emulator_install_failed
        })
        if (downloadJob != null || pendingPermissionPackage != null || installingPackage != null) {
            val waitingForAndroid = installingPackage != null || permissionAbandoned
            showMessage(activity.getString(if (waitingForAndroid) R.string.app_install_confirm else R.string.app_install_busy))
            return
        }
        val requested = OfficialEmulatorApk.installStatus(activity, pkg)
        if (!OfficialEmulatorApk.mayInstall(pkg, requested) || requested != expected) {
            revision++
            showMessage(activity.getString(when {
                isTermux -> R.string.pi_termux_unavailable
                isVlc && requested == OfficialEmulatorApk.InstallStatus.CURRENT -> R.string.vlc_install_installed
                isVlc && requested == OfficialEmulatorApk.InstallStatus.UNTRUSTED -> R.string.vlc_install_conflict
                requested == OfficialEmulatorApk.InstallStatus.UNTRUSTED -> R.string.app_catalog_untrusted
                else -> R.string.app_catalog_changed
            }))
            return
        }
        returnFocusPackage = null
        if (!activity.packageManager.canRequestPackageInstalls()) {
            showMessage(activity.getString(R.string.emulator_install_permission))
            pendingPermissionPackage = pkg
            pendingUpdate = requested == OfficialEmulatorApk.InstallStatus.UPDATE_AVAILABLE
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
            runCatching { permissionLauncher.launch(intent) }.onFailure {
                pendingPermissionPackage = null
                returnFocusPackage = pkg
                showMessage(failed())
            }
            return
        }
        val progress = activity.getString(when {
            isTermux -> R.string.pi_termux_downloading
            isVlc -> R.string.vlc_install_downloading
            isPlayer -> R.string.just_player_downloading
            else -> R.string.emulator_install_downloading
        })
        showMessage(progress)
        val lifecycle = activity.lifecycle
        val job = activity.lifecycleScope.launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext[Job]
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP && downloadJob === owner) cancelDownload(pkg)
            }
            lifecycle.addObserver(observer)
            var attempt: File? = null
            var handedOff = false
            try {
                // Publish at most one UI change per percent, tied to this attempt's main scope.
                var lastPercent = -1
                val progressCallback: (Long, Long) -> Unit = { written, size ->
                    val percent = (100L * written / size).toInt()
                    if (percent != lastPercent) {
                        lastPercent = percent
                        launch {
                            if (downloadJob === owner) downloadPercent = percent
                        }
                    }
                }
                val file = withContext(Dispatchers.IO) {
                    val target = OfficialEmulatorApk.createAttempt(activity)
                    attempt = target
                    OfficialEmulatorApk.download(activity, pkg, target, requested, progressCallback)
                }
                coroutineContext.ensureActive()
                val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.torrserve-installer", file)
                // A download may finish under another window. Never open the installer
                // while paused, and never delete its file merely because Home resumes us.
                lifecycle.withResumed {
                    if (downloadJob !== owner) return@withResumed
                    check(!activity.isFinishing && !activity.isDestroyed && !PortableMaintenance.running)
                    OfficialEmulatorApk.checkRequest(activity, pkg, requested)
                    stagedApk = file
                    installingPackage = pkg
                    lifecycle.removeObserver(observer)
                    @Suppress("DEPRECATION")
                    val install = Intent(Intent.ACTION_INSTALL_PACKAGE).setDataAndType(uri, "application/vnd.android.package-archive")
                        .putExtra(Intent.EXTRA_RETURN_RESULT, true).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    apkLauncher.launch(install)
                    handedOff = true
                    replaceMessage(progress, activity.getString(R.string.app_install_confirm))
                }
            } catch (e: CancellationException) {
                if (downloadJob === owner) replaceMessage(progress, "")
                throw e
            } catch (_: EmulatorApkChanged) {
                coroutineContext.ensureActive()
                revision++
                returnFocusPackage = pkg
                showMessage(activity.getString(R.string.app_catalog_changed))
            } catch (_: EmulatorApkIncompatible) {
                coroutineContext.ensureActive()
                showMessage(activity.getString(when {
                    isTermux -> R.string.pi_termux_failed
                    isVlc -> R.string.vlc_install_incompatible
                    isPlayer -> R.string.just_player_incompatible
                    else -> R.string.emulator_install_incompatible
                }))
            } catch (_: Exception) {
                coroutineContext.ensureActive()
                showMessage(failed())
            } finally {
                lifecycle.removeObserver(observer)
                if (!handedOff) {
                    OfficialEmulatorApk.discard(activity, attempt)
                    if (attempt != null && stagedApk == attempt) {
                        stagedApk = null
                        installingPackage = null
                    }
                }
                if (downloadJob === owner) clearDownload()
            }
        }
        downloadingPackage = pkg
        downloadNotice = progress
        downloadJob = job
        job.start()
    }

    /** The system installer owns the staged file until it returns, including a Home detour. */
    private fun finishInstall(resultCode: Int) {
        val pkg = installingPackage ?: return
        OfficialEmulatorApk.discard(activity, stagedApk)
        stagedApk = null
        installingPackage = null
        revision++
        returnFocusPackage = pkg
        if (pkg == OfficialApkPolicy.TERMUX_PACKAGE) {
            val installed = OfficialEmulatorApk.installStatus(activity, pkg) == OfficialEmulatorApk.InstallStatus.CURRENT
            if (installed) TermuxFirstRun.begin(activity)
            showMessage(activity.getString(if (installed) R.string.pi_termux_installed else R.string.pi_termux_failed))
            return
        }
        val status = OfficialEmulatorApk.installStatus(activity, pkg)
        val vlc = pkg == OfficialEmulatorApk.VLC_PACKAGE
        when {
            status == OfficialEmulatorApk.InstallStatus.UNTRUSTED ->
                showMessage(activity.getString(if (vlc) R.string.vlc_install_conflict else R.string.app_catalog_untrusted))
            vlc && status == OfficialEmulatorApk.InstallStatus.CURRENT ->
                showMessage(activity.getString(R.string.vlc_install_installed))
            resultCode == Activity.RESULT_CANCELED || status == OfficialEmulatorApk.InstallStatus.CURRENT ->
                replaceMessage(activity.getString(R.string.app_install_confirm), "")
            else -> showMessage(activity.getString(if (vlc) R.string.vlc_install_failed else R.string.emulator_install_failed))
        }
    }

    /** Only the Android result can release this slot and continue the original request. */
    private fun finishPermission(pkg: String) {
        if (permissionPackage != pkg) return
        pendingPermissionPackage = null
        revision++
        returnFocusPackage = pkg
        if (activity.packageManager.canRequestPackageInstalls() && !PortableMaintenance.running) {
            download(pkg, if (pendingUpdate) OfficialEmulatorApk.InstallStatus.UPDATE_AVAILABLE else OfficialEmulatorApk.InstallStatus.MISSING)
        }
        else showMessage("")
    }
}
