package tv.orbit.shield

import android.app.AlertDialog
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import androidx.tv.material3.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal class SettingsCopyController(
    private val activity: MainActivity,
    private val launchPicker: (String, String?, () -> Unit) -> Boolean,
) {
    private enum class Picker { EXPORT, IMPORT }
    private data class PickerRequest(val picker: Picker, val pageRevision: Int)

    var preview by mutableStateOf<PortableSettingsTransfer.Preview?>(null)
        private set
    private var busy by mutableStateOf(false)
    private var message by mutableStateOf<Int?>(null)
    var fileName by mutableStateOf<String?>(null)
        private set
    val status: Int? get() = if (busy) R.string.settings_copy_busy else message
    private var pageRevision = 0
    private var pendingPicker: PickerRequest? = null

    private val exportPicker = activity.registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (pendingPicker?.picker == Picker.IMPORT) return@registerForActivityResult
        consumePicker(Picker.EXPORT)
        // A restored CreateDocument result already carries the user's chosen destination.
        if (uri != null) start(R.string.settings_copy_export_failed) {
            PortableSettingsTransfer.export(activity, uri)
            message = R.string.settings_copy_exported
        }
    }
    private val importPicker = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val request = consumePicker(Picker.IMPORT) ?: return@registerForActivityResult
        if (request.pageRevision != pageRevision) return@registerForActivityResult
        if (uri != null) start(R.string.settings_copy_import_failed) {
            val candidate = PortableSettingsTransfer.preview(activity, uri)
            if (request.pageRevision == pageRevision) {
                if (candidate.count == 0) message = R.string.settings_copy_no_changes
                else preview = candidate
            }
        }
    }

    fun chooseExport() {
        choose(Picker.EXPORT, Intent.ACTION_CREATE_DOCUMENT, "application/json") { exportPicker.launch("gostex-settings.json") }
    }

    fun chooseImport() {
        choose(Picker.IMPORT, Intent.ACTION_OPEN_DOCUMENT, "*/*") {
            importPicker.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
        }
    }

    fun saveToDownloads() {
        val revision = pageRevision
        start(R.string.settings_copy_export_failed) {
            val name = PortableSettingsTransfer.saveToDownloads(activity)
            if (revision == pageRevision) {
                fileName = name
                message = R.string.settings_copy_saved_download
            }
        }
    }

    fun restoreLatest() {
        val revision = pageRevision
        start(R.string.settings_copy_import_failed) {
            val copy = PortableSettingsTransfer.previewLatest(activity)
            if (revision != pageRevision) return@start
            if (copy == null) {
                message = R.string.settings_copy_not_found
            } else {
                val (name, candidate) = copy
                fileName = name
                if (candidate.count == 0) message = R.string.settings_copy_no_changes
                else preview = candidate
            }
        }
    }

    private fun choose(picker: Picker, action: String, mime: String, launch: () -> Unit) {
        if (busy || preview != null || pendingPicker != null) return
        fileName = null
        message = null
        val request = PickerRequest(picker, pageRevision)
        pendingPicker = request
        if (!launchPicker(action, mime, launch) && pendingPicker === request) pendingPicker = null
    }

    private fun consumePicker(picker: Picker): PickerRequest? {
        val request = pendingPicker?.takeIf { it.picker == picker } ?: return null
        pendingPicker = null
        return request
    }

    fun apply(candidate: PortableSettingsTransfer.Preview) {
        if (preview !== candidate) return
        preview = null
        start(R.string.settings_copy_apply_failed) {
            val applied = PortableSettingsTransfer.apply(activity, candidate)
            message = if (applied) R.string.settings_copy_applied else R.string.settings_copy_stale
            if (applied && candidate.needsRecreation) activity.recreate()
        }
    }

    fun dismiss(candidate: PortableSettingsTransfer.Preview) {
        if (preview === candidate) preview = null
    }

    fun leave() {
        pageRevision++
        preview = null
        fileName = null
        message = null
    }

    private fun start(failure: Int, operation: suspend () -> Unit) {
        if (busy || preview != null || pendingPicker != null || PortableMaintenance.running) return
        busy = true
        fileName = null
        message = null
        activity.lifecycleScope.launch {
            try {
                operation()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                message = failure
            } finally {
                busy = false
            }
        }
    }
}

@Composable
internal fun SettingsCopySettings(activity: MainActivity, modifier: Modifier, importFocus: Modifier) {
    val controller = activity.settingsCopy
    DisposableEffect(controller) { onDispose { controller.leave() } }
    val downloads = android.os.Build.VERSION.SDK_INT >= 29
    val exportPicker = androidx.compose.runtime.remember(activity) {
        activity.hasDocumentPicker(Intent.ACTION_CREATE_DOCUMENT, "application/json")
    }
    val importPicker = androidx.compose.runtime.remember(activity) {
        activity.hasDocumentPicker(Intent.ACTION_OPEN_DOCUMENT, "*/*")
    }
    if (exportPicker || !downloads) {
        SettingRow(tr(R.string.settings_copy_export), modifier = modifier, onClick = controller::chooseExport)
    }
    if (downloads) {
        SettingRow(tr(R.string.settings_copy_save_download), tr(R.string.settings_copy_download_folder),
            modifier = if (exportPicker) Modifier else modifier, onClick = controller::saveToDownloads)
        SettingRow(tr(R.string.settings_copy_latest), tr(R.string.settings_copy_latest_hint),
            onClick = controller::restoreLatest)
    }
    if (importPicker || !downloads) {
        SettingRow(tr(R.string.settings_copy_import), modifier = importFocus, onClick = controller::chooseImport)
    }
    controller.status?.let {
        val label = tr(it)
        Text(controller.fileName?.let { name -> "$label\n$name" } ?: label, color = Color(0xFFADADB0), fontSize = 13.sp)
    }
    controller.preview?.let { review ->
        DisposableEffect(activity, review) {
            val dialog = AlertDialog.Builder(activity)
                .setTitle(R.string.settings_copy_import)
                .setMessage(activity.settingsCopySummary(review))
                .setPositiveButton(R.string.settings_copy_apply) { _, _ -> controller.apply(review) }
                .setNegativeButton(R.string.cancel, null)
                .create()
            dialog.setOnDismissListener { controller.dismiss(review) }
            dialog.show()
            // DocumentsUI may return in touch mode even though the next input is a TV remote.
            val cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            cancel.isFocusableInTouchMode = true
            val focusCancel = Runnable { cancel.requestFocus() }
            cancel.post(focusCancel)
            onDispose {
                cancel.removeCallbacks(focusCancel)
                dialog.setOnDismissListener(null)
                dialog.dismiss()
            }
        }
    }
}

private fun MainActivity.settingsCopySummary(review: PortableSettingsTransfer.Preview): String {
    val groups = review.changes.keys.mapTo(mutableSetOf()) { key ->
        when (key.substringBefore('.')) {
            "language", "clock" -> R.string.settings_locale_group
            "browser" -> R.string.browser_title
            "movies" -> R.string.settings_playback_title
            "media", "library", "downloads", "video", "covers" -> R.string.settings_media_group
            "controllerIcons" -> R.string.settings_controls_group
            "apps" -> R.string.apps
            else -> R.string.settings_appearance_group
        }
    }
    val locale = resources.configuration.locales[0]
    val names = groups.map { getString(it) }.sortedWith(java.text.Collator.getInstance(locale))
    return buildString {
        settingsCopy.fileName?.let { append(it).append("\n\n") }
        append(resources.getQuantityString(R.plurals.settings_copy_confirm, review.count, review.count))
        append("\n\n").append(android.icu.text.ListFormatter.getInstance(locale).format(names))
        fun showChoice(key: String, label: Int, section: Int? = null) {
            val choice = review.changes[key] as? Boolean ?: return
            append('\n')
            if (section != null) append(getString(section)).append(" · ")
            append(getString(label)).append(" · ")
            append(getString(if (choice) R.string.enabled else R.string.disabled))
        }
        showChoice(TvBrowserHistory.ENABLED, R.string.browser_settings_history)
        showChoice(TvBrowserHistory.REOPEN_LAST, R.string.browser_settings_reopen)
        showChoice(MediaNavigation.AUTO_COVER_KEY, R.string.media_auto_cover)
        showChoice(TorrentArtwork.KEY, R.string.downloads_auto_cover, R.string.torr_download_channel)
    }
}
