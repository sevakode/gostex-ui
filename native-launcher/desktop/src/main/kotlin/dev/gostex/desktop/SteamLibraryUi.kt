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
import dev.gostex.desktop.platform.DesktopSettingsStore
import dev.gostex.desktop.platform.SteamLibrary
import dev.gostex.desktop.platform.SteamLibrarySnapshot
import dev.gostex.desktop.platform.missingSteamApps
import kotlinx.coroutines.*
import java.nio.file.Path

private const val STEAM_APPS_PER_PAGE = 10

@Composable
internal fun SteamLibraryUi(
    model: LauncherState,
    s: Strings,
    roots: () -> List<Path>,
    chooseDirectory: ((String) -> Unit) -> Unit
) {
    var folder by remember { mutableStateOf<String?>(null) }
    var scan by remember { mutableIntStateOf(0) }
    var snapshot by remember { mutableStateOf<SteamLibrarySnapshot?>(null) }
    var query by remember { mutableStateOf("") }
    var page by remember { mutableIntStateOf(0) }
    var marked by remember { mutableStateOf(emptySet<UInt>()) }
    var saved by remember { mutableStateOf<Int?>(null) }
    var saveFailed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val first = remember { FocusRequester() }
    val focus = LocalFocusManager.current

    LaunchedEffect(scan) {
        snapshot = null
        saved = null
        saveFailed = false
        page = 0
        val selected = folder
        val result = withContext(Dispatchers.IO) {
            val worker = currentCoroutineContext()
            try {
                SteamLibrary.scan(roots(), selected?.let(Path::of)) { worker.ensureActive() }
            } catch (_: IllegalArgumentException) {
                SteamLibrarySnapshot(emptyList(), 0, incomplete = true)
            }
        }
        snapshot = result
        val available = missingSteamApps(model.settings.items, result.apps)
        marked = marked.intersect(available.map { it.appId }.toSet())
    }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { first.requestFocus() }
    }
    LaunchedEffect(saving) {
        if (!saving && (saved != null || saveFailed)) {
            withFrameNanos { }
            runCatching { first.requestFocus() }
        }
    }

    Column(Modifier.onPreviewKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        when (event.key) {
            Key.DirectionUp -> focus.moveFocus(FocusDirection.Previous)
            Key.DirectionDown -> focus.moveFocus(FocusDirection.Next)
            else -> false
        }
    }, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(s["steam_library_intro"], color = GostexBrand.Muted)
        Action(s["steam_library_folder"], Modifier.focusRequester(first)) {
            if (!saving) chooseDirectory { folder = it; scan++ }
        }
        Action(s["steam_library_rescan"]) { if (!saving) scan++ }
        saved?.let { Text(s["steam_library_added"].format(it), color = GostexBrand.Lime) }
        if (saveFailed) Text(s["save_failed"], color = GostexBrand.Muted)
        val result = snapshot
        if (result == null || saving) {
            Text(s[if (saving) "steam_library_saving" else "steam_library_scanning"], color = GostexBrand.Muted)
            return@Column
        }
        if (result.incomplete) Text(s["steam_library_incomplete"], color = GostexBrand.Muted)
        if (result.apps.isEmpty()) {
            Text(s[if (result.libraryCount == 0) "steam_library_missing" else "steam_library_empty"], color = GostexBrand.Muted)
            return@Column
        }

        val current = model.settings.items
        val apps = remember(result, current) { missingSteamApps(current, result.apps) }
        val chosen = remember(apps, marked) { apps.filter { it.appId in marked } }
        Text(s["steam_library_summary"].format(result.apps.size, result.apps.size - apps.size), color = GostexBrand.Muted)
        if (apps.isEmpty()) return@Column
        val space = DesktopSettingsStore.MAX_ITEMS - current.size
        if (space == 0 || chosen.size > space) {
            Text(s["steam_library_space"].format(space), color = GostexBrand.Muted)
        } else if (chosen.isNotEmpty()) {
            Action(s["steam_library_add"].format(chosen.size)) {
                saving = true
                saved = null
                saveFailed = false
                scope.launch {
                    try {
                        var count = 0
                        val accepted = model.saveSettings { existing ->
                            val additions = missingSteamApps(existing.items, chosen).map { it.card() }
                            count = additions.size
                            existing.copy(items = existing.items + additions)
                        }
                        if (accepted) {
                            marked = emptySet()
                            page = 0
                            saved = count
                        } else saveFailed = true
                    } finally {
                        saving = false
                    }
                }
            }
        }

        OutlinedTextField(query, { query = it.take(128); page = 0 },
            label = { Text(s["steam_library_search"]) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        val visible = remember(apps, query) {
            val match = query.trim()
            apps.filter { it.title.contains(match, ignoreCase = true) || it.appId.toString().contains(match) }
        }
        if (visible.isEmpty()) {
            Text(s["steam_library_no_match"], color = GostexBrand.Muted)
        } else {
            val pages = (visible.size + STEAM_APPS_PER_PAGE - 1) / STEAM_APPS_PER_PAGE
            val displayed = page.coerceAtMost(pages - 1)
            if (pages > 1) {
                Text(s["steam_library_page"].format(displayed + 1, pages), color = GostexBrand.Muted)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Action(s["steam_library_previous"]) { page = (displayed - 1 + pages) % pages }
                    Action(s["steam_library_next"]) { page = (displayed + 1) % pages }
                }
            }
            visible.drop(displayed * STEAM_APPS_PER_PAGE).take(STEAM_APPS_PER_PAGE).forEach { app ->
                key(app.appId) {
                    Toggle(app.title, app.appId in marked) {
                        val id = app.appId
                        marked = if (id in marked) marked - id else marked + id
                    }
                }
            }
        }
    }
}
