package dev.gostex.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import dev.gostex.core.RomEmulator
import dev.gostex.desktop.platform.DesktopPortableImport
import dev.gostex.desktop.platform.DesktopPortablePreview
import dev.gostex.desktop.platform.validFlatpakId
import kotlinx.coroutines.*
import java.nio.file.Path

@Composable
internal fun PortableImportUi(model: LauncherState, s: Strings, chooseFile: ((String) -> Unit) -> Unit) {
    val scope = rememberCoroutineScope()
    var preview by remember { mutableStateOf<DesktopPortablePreview?>(null) }
    var platform by remember { mutableStateOf<String?>(null) }
    var executable by remember { mutableStateOf("") }
    var appId by remember { mutableStateOf("") }
    var useFlatpak by remember { mutableStateOf(false) }
    var arguments by remember { mutableStateOf(emptyList<String>()) }
    var variants by remember { mutableStateOf(emptyMap<String, List<String>>()) }
    var variantPage by remember { mutableIntStateOf(0) }
    var operation by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var includeCovers by remember { mutableStateOf(true) }
    var includeFavorites by remember { mutableStateOf(true) }
    val pickerFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current

    LaunchedEffect(operation) {
        if (operation == null) {
            withFrameNanos { }
            runCatching { pickerFocus.requestFocus() }
        }
    }

    Column(Modifier.onPreviewKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        when (event.key) {
            Key.DirectionUp -> focusManager.moveFocus(FocusDirection.Previous)
            Key.DirectionDown -> focusManager.moveFocus(FocusDirection.Next)
            else -> false
        }
    }, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(s["portable_intro"], color = GostexBrand.Muted)
        message?.let { Text(it, color = GostexBrand.Lime) }
        val pending = operation
        if (pending != null) {
            Text(s[pending], color = GostexBrand.Muted)
            progress?.let { (position, total) -> Text("$position / $total", color = GostexBrand.Muted) }
            Action(s["back"]) { model.portablePage = false }
            return@Column
        }
        Action(s["portable_choose"], Modifier.focusRequester(pickerFocus)) {
            chooseFile { path ->
                preview = null
                platform = null
                variants = emptyMap()
                variantPage = 0
                message = null
                operation = "portable_reading"
                scope.launch {
                    try {
                        preview = withContext(Dispatchers.IO) {
                            val worker = currentCoroutineContext()
                            DesktopPortableImport.inspect(Path.of(path)) { worker.ensureActive() }
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        message = s["portable_invalid"]
                    } finally {
                        operation = null
                    }
                }
            }
        }
        val review = preview ?: return@Column
        Text(s["portable_summary"].format(review.games.size, review.unsupportedCount), color = GostexBrand.Muted)
        val platforms = remember(review) { review.games.groupingBy { it.platform }.eachCount().toSortedMap() }
        platforms.entries.chunked(2).forEach { entries ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                entries.forEach { (key, count) ->
                    Action("${if (platform == key) "✓  " else ""}$key · $count") {
                        if (platform != key) {
                            platform = key
                            executable = ""
                            appId = ""
                            arguments = emptyList()
                            variantPage = 0
                            message = null
                        }
                    }
                }
            }
        }
        val chosenPlatform = platform ?: return@Column
        val existing = remember(model.settings.items) { model.settings.items.mapTo(HashSet()) { it.id } }
        val games = remember(review, existing, chosenPlatform) {
            review.games.filter { it.platform == chosenPlatform && it.id !in existing }
        }
        Text(s["portable_new"].format(games.size, platforms.getValue(chosenPlatform) - games.size), color = GostexBrand.Muted)
        if (games.isEmpty()) return@Column
        games.take(6).forEach { Text(it.title, color = GostexBrand.White, maxLines = 1) }
        if (games.size > 6) Text(s["portable_more"].format(games.size - 6), color = GostexBrand.Muted)
        val multi = games.filter { it.variants.size > 1 }
        if (multi.isNotEmpty()) {
            Text(s["portable_variants_hint"], color = GostexBrand.Muted)
            val pageSize = 12
            val lastPage = (multi.size - 1) / pageSize
            val page = variantPage.coerceIn(0, lastPage)
            multi.subList(page * pageSize, minOf((page + 1) * pageSize, multi.size)).forEach { game ->
                val current = game.variants.indexOfFirst { it.path == variants[game.id] }
                Text(game.title, color = GostexBrand.White, maxLines = 1)
                val label = if (current < 0) s["portable_choose_variant"] else {
                    val selected = game.variants[current].path
                    "${current + 1}/${game.variants.size} · ${selected.drop(3).ifEmpty { selected.takeLast(1) }.joinToString("/")}"
                }
                Action(label) {
                    val next = (current + 1) % game.variants.size
                    variants = variants + (game.id to game.variants[next].path)
                }
            }
            if (lastPage > 0) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (page > 0) Action(s["portable_previous_variants"]) { variantPage = page - 1 }
                    if (page < lastPage) Action(s["portable_next_variants"]) { variantPage = page + 1 }
                }
            }
        }
        val ready = games.filter { it.variants.size == 1 || it.id in variants }
        if (ready.isEmpty()) return@Column
        val readyIds = ready.mapTo(HashSet()) { it.id }
        val coverCount = ready.count { it.cover != null }
        val favoriteCount = review.favorites.count { it in readyIds }
        if (coverCount > 0) Toggle(s["portable_covers"].format(coverCount), includeCovers) { includeCovers = !includeCovers }
        if (favoriteCount > 0) Toggle(s["portable_favorites"].format(favoriteCount), includeFavorites) { includeFavorites = !includeFavorites }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Action(if (useFlatpak) s["emulator_native"] else "✓  ${s["emulator_native"]}") { useFlatpak = false }
            Action(if (useFlatpak) "✓  Flatpak" else "Flatpak") { useFlatpak = true }
        }
        if (useFlatpak) {
            OutlinedTextField(appId, { appId = it }, label = { Text(s["flatpak_id"]) },
                modifier = Modifier.fillMaxWidth(), singleLine = true)
        } else {
            OutlinedTextField(executable, { executable = it }, label = { Text(s["emulator_path"]) },
                modifier = Modifier.fillMaxWidth(), singleLine = true)
            Action(s["choose_emulator"]) { chooseFile { executable = it } }
        }
        ArgumentFields(arguments, s, title = "rom_arguments") { arguments = it }
        Action(s["portable_apply"].format(ready.size)) {
            val emulator = if (useFlatpak) {
                appId.trim().takeIf(::validFlatpakId)?.let { RomEmulator.Flatpak(it) }
            } else {
                executable.takeIf(::isAbsolutePath)?.let { RomEmulator.Native(it) }
            }
            if (emulator == null) {
                message = s[if (useFlatpak) "validation_flatpak" else "validation_emulator"]
                return@Action
            }
            val ids = readyIds
            val selections = variants.filterKeys { it in ids }
            val args = arguments.toList()
            val artwork = model.covers.takeIf { includeCovers }
            val addFavorites = includeFavorites
            message = null
            operation = "portable_verifying"
            scope.launch {
                try {
                    val (cards, presentation) = withContext(Dispatchers.IO) {
                        val worker = currentCoroutineContext()
                        val verified = DesktopPortableImport.verifiedCards(review, ids, emulator, args, { worker.ensureActive() }, selections) { n, total ->
                            progress = n to total
                        }
                        verified to DesktopPortableImport.preparePresentation(review, ids, artwork, addFavorites) { worker.ensureActive() }
                    }
                    ensureActive()
                    if (!model.drawer || !model.portablePage) return@launch
                    var count = 0
                    val saved = model.saveSettings { old ->
                        val previous = old.items.mapTo(HashSet()) { it.id }
                        val added = cards.filter { it.id !in previous }
                        count = added.size
                        val addedIds = added.mapTo(HashSet()) { it.id }
                        old.copy(items = old.items + added,
                            coverDigests = old.coverDigests + presentation.covers.filterKeys { it in addedIds },
                            favorites = old.favorites + presentation.favorites.filter { it in addedIds })
                    }
                    message = if (saved) {
                        val result = s["portable_added"].format(count)
                        if (presentation.skippedCovers == 0) result
                        else "$result ${s["portable_skipped_covers"].format(presentation.skippedCovers)}"
                    } else s["save_failed"]
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    message = s["portable_invalid_files"]
                } finally {
                    progress = null
                    operation = null
                }
            }
        }
    }
}
