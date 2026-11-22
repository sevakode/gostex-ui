package dev.gostex.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import dev.gostex.desktop.platform.PspExportPlan
import dev.gostex.desktop.platform.PspRestoreDestination
import dev.gostex.desktop.platform.PspRestorePlan
import dev.gostex.desktop.platform.PspSaveSnapshot
import dev.gostex.desktop.platform.PspSaveTransfer
import kotlinx.coroutines.*
import java.nio.file.Path

@Composable
internal fun PspSavesUi(
    model: LauncherState,
    s: Strings,
    chooseFile: ((String) -> Unit) -> Unit,
    chooseDirectory: ((String) -> Unit) -> Unit
) {
    val scope = rememberCoroutineScope()
    var exporting by remember { mutableStateOf(true) }
    var iso by remember { mutableStateOf<String?>(null) }
    var source by remember { mutableStateOf<String?>(null) }
    var folder by remember { mutableStateOf<String?>(null) }
    var emulatorClosed by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var exportPlan by remember { mutableStateOf<PspExportPlan?>(null) }
    var restorePlan by remember { mutableStateOf<PspRestorePlan?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    val initial = remember { FocusRequester() }
    val back = remember { FocusRequester() }
    val focus = LocalFocusManager.current
    LaunchedEffect(working, exportPlan, restorePlan) {
        withFrameNanos { }
        runCatching { (if (working || exportPlan != null || restorePlan != null) back else initial).requestFocus() }
    }

    fun resetPreview() {
        exportPlan = null
        restorePlan = null
        notice = null
    }

    Column(Modifier.onPreviewKeyEvent {
        if (it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        when (it.key) {
            Key.DirectionUp -> focus.moveFocus(FocusDirection.Previous)
            Key.DirectionDown -> focus.moveFocus(FocusDirection.Next)
            else -> false
        }
    }, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(s["psp_saves_intro"], color = GostexBrand.Muted)
        notice?.let { Text(it, color = GostexBrand.Lime) }
        if (working) {
            Text(s["psp_working"], color = GostexBrand.Muted)
            Action(s["back"], Modifier.focusRequester(back)) { model.savesPage = false }
            return@Column
        }
        val toExport = exportPlan
        val toRestore = restorePlan
        if (toExport != null || toRestore != null) {
            val snapshot = toExport?.snapshot ?: requireNotNull(toRestore).snapshot
            PspSaveSummary(snapshot, s)
            Text(s["psp_source"].format((toExport?.source ?: toRestore?.archive).toString()), color = GostexBrand.Muted)
            Text(s["psp_destination"].format((toExport?.output ?: toRestore?.target).toString()), color = GostexBrand.Muted)
            when (toRestore?.destination) {
                PspRestoreDestination.IDENTICAL -> Text(s["psp_identical"], color = GostexBrand.Lime)
                PspRestoreDestination.CONFLICT -> Text(s["psp_conflict"], color = GostexBrand.Lime)
                else -> if (!model.busy) Action(s[if (toExport != null) "psp_make_copy" else "psp_apply_restore"]) {
                    working = true
                    notice = null
                    scope.launch {
                        try {
                            val result = withContext(Dispatchers.IO) {
                                val job = currentCoroutineContext()
                                val checkpoint = { job.ensureActive() }
                                if (toExport != null) PspSaveTransfer.export(toExport, checkpoint)
                                else PspSaveTransfer.restore(requireNotNull(toRestore), checkpoint)
                            }
                            resetPreview()
                            notice = s[if (toExport != null) "psp_exported" else "psp_restored"].format(result.toString())
                            emulatorClosed = false
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            notice = s["psp_write_failed"]
                        } finally {
                            working = false
                        }
                    }
                }
            }
            Action(s["back"], Modifier.focusRequester(back), onClick = ::resetPreview)
            return@Column
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Action(s["psp_export"], Modifier.focusRequester(initial)) {
                if (!exporting) { exporting = true; source = null; folder = null; resetPreview() }
            }
            Action(s["psp_restore"]) {
                if (exporting) { exporting = false; source = null; folder = null; resetPreview() }
            }
        }
        Text(s[if (exporting) "psp_export_hint" else "psp_restore_hint"], color = GostexBrand.Muted)
        Action(s["psp_choose_iso"]) { chooseFile { iso = it; resetPreview() } }
        iso?.let { Text(Path.of(it).fileName.toString(), color = GostexBrand.White) }
        Action(s[if (exporting) "psp_choose_sfo" else "psp_choose_archive"]) {
            chooseFile { source = it; resetPreview() }
        }
        source?.let { Text(it, color = GostexBrand.White) }
        Action(s[if (exporting) "psp_choose_output" else "psp_choose_savedata"]) {
            chooseDirectory { folder = it; resetPreview() }
        }
        folder?.let { Text(it, color = GostexBrand.White) }
        Toggle(s["psp_emulator_closed"], emulatorClosed) { emulatorClosed = !emulatorClosed }
        if (model.busy) Text(s["psp_busy"], color = GostexBrand.Muted)
        val rom = iso
        val input = source
        val output = folder
        if (rom != null && input != null && output != null && emulatorClosed && !model.busy) {
            Action(s["psp_preview"]) {
                working = true
                resetPreview()
                val mode = exporting
                scope.launch {
                    try {
                        if (mode) exportPlan = withContext(Dispatchers.IO) {
                            val job = currentCoroutineContext()
                            PspSaveTransfer.previewExport(Path.of(rom), Path.of(input), Path.of(output)) { job.ensureActive() }
                        } else restorePlan = withContext(Dispatchers.IO) {
                            val job = currentCoroutineContext()
                            PspSaveTransfer.previewRestore(Path.of(rom), Path.of(input), Path.of(output)) { job.ensureActive() }
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        notice = s["psp_preview_failed"]
                    } finally {
                        working = false
                    }
                }
            }
        }
    }
}

@Composable
private fun PspSaveSummary(snapshot: PspSaveSnapshot, s: Strings) {
    Text("${snapshot.discId} · ${snapshot.slot}", color = GostexBrand.White)
    Text(s["psp_files"].format(snapshot.files.size, snapshot.bytes), color = GostexBrand.Muted)
    Text(s["psp_iso_digest"].format(snapshot.romSha), color = GostexBrand.Muted, softWrap = true)
}
