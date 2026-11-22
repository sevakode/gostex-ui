package dev.gostex.desktop

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import dev.gostex.core.ContentItem
import dev.gostex.core.ContentKind
import dev.gostex.core.LaunchTarget
import dev.gostex.core.ReturnAnchor
import dev.gostex.core.RomEmulator
import dev.gostex.desktop.platform.ArgvFixture
import dev.gostex.desktop.platform.DesktopSettings
import dev.gostex.desktop.platform.DesktopSettingsStore
import dev.gostex.desktop.platform.DesktopUpdates
import dev.gostex.desktop.platform.PspSaveFixture
import dev.gostex.desktop.platform.testPng
import dev.gostex.desktop.platform.writePortableFixture
import dev.gostex.desktop.platform.writeDiscFixture
import dev.gostex.desktop.platform.writeSteamApp
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Rendered Compose tests: no native OS input, window activation, or Deck claims. */
@OptIn(ExperimentalTestApi::class)
class LauncherUiTest {
    @Test
    fun `Steam import reviews installed cards across libraries pages and search`() {
        val directory = Files.createTempDirectory("gostex-steam-import-ui-").toRealPath()
        try {
            val library = directory.resolve("Default Steam")
            val custom = directory.resolve("Games on SD card")
            for (index in 1..12) writeSteamApp(library, (100 + index).toUInt(), "Game ${index.toString().padStart(2, '0')}")
            writeSteamApp(library, 100u, "Steam store title")
            writeSteamApp(custom, 700u, "Extra library game")
            val manual = ContentItem("my-steam-card", "My Steam title", "My notes", ContentKind.GAME, LaunchTarget.Steam(100u))
            val initial = DesktopSettings(language = "en", showDemo = false, items = listOf(manual),
                selectedId = manual.id, favorites = listOf(manual.id))
            val launched = AtomicReference<ContentItem?>()
            withLauncher(initial, chooseFolder = { custom.resolve("steamapps").toString() },
                steamRoots = { listOf(library) }, onCardLaunch = launched::set) { model, _ ->
                onRoot().performKeyInput { pressKey(Key.F1) }
                val entry = onNodeWithText("Steam library")
                entry.performScrollTo().performClick()
                fun awaitText(text: String) = waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
                }
                awaitText("Found: 13 · Already added: 1")
                onNodeWithText("Choose Steam library folder").assertIsFocused()
                onRoot().performKeyInput { pressKey(Key.DirectionDown) }
                onNodeWithText("Rescan libraries").assertIsFocused()
                onNodeWithText("○  Steam store title").assertDoesNotExist()
                onNodeWithText("Page 1 / 2").assertExists()
                onNodeWithText("Next page").performScrollTo().performClick()
                onNodeWithText("Page 2 / 2").assertExists()
                onNodeWithText("○  Game 11").performScrollTo().performClick()
                val search = onNodeWithText("Find by name or App ID")
                search.performScrollTo().performTextInput("101")
                onNodeWithText("✓  Game 11").assertDoesNotExist()
                onNodeWithText("○  Game 01").performScrollTo().performClick()
                onNodeWithText("Add selected (2)").assertExists()
                assertEquals(initial.items, model.store.load().items)

                onNodeWithText("Choose Steam library folder").performScrollTo().performClick()
                awaitText("Found: 14 · Already added: 1")
                search.performScrollTo().performTextReplacement("extra")
                onNodeWithText("○  Extra library game").performScrollTo().performClick()
                onNodeWithText("Add selected (3)").performScrollTo().performClick()
                awaitText("Cards added: 3")
                awaitText("Found: 14 · Already added: 4")
                val persisted = model.store.load()
                assertEquals(manual, persisted.items.first())
                assertEquals(initial.favorites, persisted.favorites)
                assertEquals(listOf(100u, 700u, 101u, 111u), persisted.items.map { (it.target as LaunchTarget.Steam).appId })

                onRoot().performKeyInput { pressKey(Key.Escape) }
                entry.assertIsFocused()
                onRoot().performKeyInput { pressKey(Key.Escape) }
                card(manual).assertIsFocused()
                onRoot().performKeyInput { pressKey(Key.DirectionRight) }
                card(persisted.items[1]).assertIsFocused()
                onRoot().performKeyInput { pressKey(Key.Enter) }
                waitUntil(timeoutMillis = 5_000) { launched.get() != null }
                assertEquals(LaunchTarget.Steam(700u), launched.get()?.target)
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `PPSSPP save page reviews before writing and returns focus to its drawer entry`() {
        val directory = Files.createTempDirectory("gostex-psp-save-ui-").toRealPath()
        try {
            val fixture = PspSaveFixture(directory)
            val choices = ArrayDeque(listOf(fixture.iso, fixture.sfo))
            val folders = ArrayDeque(listOf(fixture.copies, fixture.savedata))
            val initial = cards.take(1)
            withLauncher(DesktopSettings(language = "en", showDemo = false, items = initial),
                choosePath = { choices.removeFirst().toString() },
                chooseFolder = { folders.removeFirst().toString() }) { _, _ ->
                onRoot().performKeyInput { pressKey(Key.F1) }
                onNodeWithText("PPSSPP saves").performScrollTo().performClick()
                onNodeWithText("Make a copy").assertIsFocused()
                onRoot().performKeyInput { pressKey(Key.DirectionDown) }
                onNodeWithText("Restore a copy").assertIsFocused()
                onNodeWithText("Choose game ISO").performScrollTo().performClick()
                onNodeWithText("Choose save PARAM.SFO").performScrollTo().performClick()
                onNodeWithText("Choose copy folder").performScrollTo().performClick()
                onNodeWithText("Review save").assertDoesNotExist()
                onNodeWithText("○  PPSSPP is closed").performScrollTo().performClick()
                onNodeWithText("Review save").performScrollTo().performClick()
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Create save copy").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText("Back").assertIsFocused()
                onNodeWithText("ULUS12345 · ULUS12345DATA").assertExists()
                Files.list(fixture.copies).use { assertEquals(0L, it.count()) }
                onNodeWithText("Create save copy").performScrollTo().performClick()
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("Copy saved to", substring = true).fetchSemanticsNodes().isNotEmpty()
                }
                val archive = Files.list(fixture.copies).use { it.toList().single() }
                choices.addLast(archive)
                onNodeWithText("Restore a copy").performScrollTo().performClick()
                onNodeWithText("Choose save copy").performScrollTo().performClick()
                onNodeWithText("Choose SAVEDATA folder").performScrollTo().performClick()
                val closed = onNodeWithText("○  PPSSPP is closed")
                closed.performScrollTo().performClick()
                val review = onNodeWithText("Review save")
                review.performScrollTo().performClick()
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("Restore into free slot").fetchSemanticsNodes().isNotEmpty()
                }
                Files.list(fixture.savedata).use { assertEquals(0L, it.count()) }
                onNodeWithText("Restore into free slot").performScrollTo().performClick()
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("Save restored to", substring = true).fetchSemanticsNodes().isNotEmpty()
                }
                Files.list(fixture.savedata).use { assertEquals(1L, it.count()) }
                closed.performScrollTo().performClick()
                review.performScrollTo().performClick()
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("This save is already in the destination folder.").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText("Restore into free slot").assertDoesNotExist()
                onRoot().performKeyInput { pressKey(Key.Escape) }
                onNodeWithText("PPSSPP saves").assertIsFocused()
                onRoot().performKeyInput { pressKey(Key.Escape) }
                card(initial.single()).assertIsFocused()
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `portable import prompts for a variant before enabling the batch`() {
        val directory = Files.createTempDirectory("gostex-portable-variant-ui-")
        try {
            val backup = writeDiscFixture(directory)
            withLauncher(DesktopSettings(language = "en", showDemo = false, items = cards.take(1)),
                choosePath = { backup.commit.toString() }) { model, _ ->
                onRoot().performKeyInput { pressKey(Key.F1) }
                onNodeWithText("Import games from TV").performScrollTo().performClick()
                onNodeWithText("Choose portable copy").performClick()
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("PlayStation · 1").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText("PlayStation · 1").performScrollTo().performClick()
                onNodeWithText("Verify and add 1 games").assertDoesNotExist()
                val choose = onNodeWithText("Choose a game file")
                choose.performScrollTo().performClick()
                onNodeWithText("1/2 · Set/Library.m3u").assertExists()
                onNodeWithText("Flatpak").performScrollTo().performClick()
                onNodeWithText("Flatpak application ID").performTextInput("org.libretro.RetroArch")
                onNodeWithText("Verify and add 1 games").performScrollTo().performClick()
                waitUntil(timeoutMillis = 5_000) { model.settings.items.size == 2 }
                val imported = model.store.load().items.last().target as LaunchTarget.Rom
                assertEquals(backup.entry.toRealPath().toString(), imported.path)
                assertEquals(5, imported.disc?.files?.size)
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `portable import reviews games and appends verified cards without replacing existing items`() {
        val directory = Files.createTempDirectory("gostex-portable-ui-")
        try {
            val backup = writePortableFixture(directory, manualImage = testPng(), withFavorite = true)
            val initial = cards.take(1)
            withLauncher(DesktopSettings(language = "en", showDemo = false, items = initial),
                choosePath = { backup.commit.toString() }) { model, _ ->
                onRoot().performKeyInput { pressKey(Key.F1) }
                onNodeWithText("Import games from TV").performScrollTo().performClick()
                onNodeWithText("Choose portable copy").assertIsFocused().performClick()
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("PSP · 1").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText("1 supported games · 1 skipped").assertExists()
                onNodeWithText("PSP · 1").performScrollTo().performClick()
                onNodeWithText("PSP test game").assertExists()
                onNodeWithText("✓  Import covers (1)").assertExists()
                onNodeWithText("✓  Import favorites (1)").assertExists()
                assertEquals(initial, model.store.load().items)
                onNodeWithText("Flatpak").performScrollTo().performClick()
                onNodeWithText("Flatpak application ID").performScrollTo().performTextInput("org.ppsspp.PPSSPP")
                onNodeWithText("Verify and add 1 games").performScrollTo().performClick()
                waitUntil(timeoutMillis = 5_000) { model.settings.items.size == 2 }
                assertEquals(initial, model.store.load().items.take(1))
                val imported = model.store.load().items.last()
                assertEquals("game:psp-test", imported.id)
                assertEquals(listOf(imported.id), model.store.load().favorites)
                val cover = model.store.load().coverDigests.getValue(imported.id)
                assertTrue(Files.isRegularFile(model.store.path.parent.resolve("covers/$cover.png")))
                assertEquals(LaunchTarget.Rom(backup.rom.toRealPath().toString(),
                    RomEmulator.Flatpak("org.ppsspp.PPSSPP")), imported.target)
                onNodeWithText("0 new · 1 already in the library").assertExists()
                onRoot().performKeyInput { pressKey(Key.Escape) }
                onNodeWithText("Import games from TV").assertIsFocused()
                onRoot().performKeyInput { pressKey(Key.Escape) }
                card(initial.single()).assertIsFocused()
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithContentDescription("Game cover").fetchSemanticsNodes().isNotEmpty() }
                onRoot().performKeyInput { pressKey(Key.F1) }
                onNodeWithText("○  Show only favorites").performScrollTo().performClick()
                waitUntil(timeoutMillis = 5_000) { model.settings.favoritesOnly }
                onRoot().performKeyInput { pressKey(Key.Escape) }
                card(imported).assertIsFocused()
                card(initial.single()).assertDoesNotExist()
                assertTrue(model.store.load().favoritesOnly)
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `editor adds web and Steam cards and retains existing executable cards`() {
        val initial = DesktopSettings(language = "en", showDemo = false, items = cards.take(1))
        withLauncher(initial) { model, _ ->
            onRoot().performKeyInput { pressKey(Key.F1) }
            onNodeWithText("Add card").performScrollTo().performClick()
            onNodeWithText("✓  Application").assertIsFocused()
            onRoot().performKeyInput { pressKey(Key.DirectionDown) }
            onNodeWithText("Web link").assertIsFocused()
            onNodeWithText("Web link").performClick()
            onNodeWithText("Name").performTextInput("Video")
            val address = onNodeWithText("Web address (HTTP or HTTPS)")
            address.performTextInput("file:///tmp/video")
            onNodeWithText("Save").performScrollTo().performClick()
            onNodeWithText("Enter a valid HTTP or HTTPS address.").assertExists()
            address.performTextReplacement("https://example.org/watch?v=123")
            onNodeWithText("Save").performScrollTo().performClick()
            waitUntil(timeoutMillis = 5_000) { model.settings.items.size == 2 }
            onNodeWithText("Add card").assertIsFocused().performClick()
            onNodeWithText("Steam game").performClick()
            onNodeWithText("Name").performTextInput("My Steam game")
            val steamAddress = onNodeWithText("Steam App ID or store link")
            steamAddress.performTextInput("steam://run/12345//-console")
            onNodeWithText("Save").performScrollTo().performClick()
            onNodeWithText("Enter a Steam App ID or a link to a Steam game.").assertExists()
            steamAddress.performTextReplacement("https://store.steampowered.com/app/12345/Example/")
            onNodeWithText("Save").performScrollTo().performClick()
            waitUntil(timeoutMillis = 5_000) { model.settings.items.size == 3 }
            val persisted = model.store.load().items
            assertEquals(initial.items.single(), persisted[0])
            assertEquals(LaunchTarget.Web("https://example.org/watch?v=123"), persisted[1].target)
            assertEquals(LaunchTarget.Steam(12345u), persisted[2].target)
            onRoot().performKeyInput { pressKey(Key.Escape) }
            card(initial.items.single()).assertIsFocused()
        }
    }

    @Test
    fun `ROM card saves the selected file and Flatpak emulator and can be edited`() {
        val rom = "/games/Folder with spaces/Example.cso"
        withLauncher(DesktopSettings(language = "en", showDemo = false, items = cards.take(1)),
            choosePath = { rom }) { model, _ ->
            onRoot().performKeyInput { pressKey(Key.F1) }
            onNodeWithText("Add card").performScrollTo().performClick()
            repeat(3) { onRoot().performKeyInput { pressKey(Key.DirectionDown) } }
            onNodeWithText("Emulator game").assertIsFocused().performClick()
            onNodeWithText("Choose game file").performScrollTo().performClick()
            onNodeWithText("Flatpak").performScrollTo().performClick()
            val application = onNodeWithText("Flatpak application ID")
            application.performTextInput("--command=sh")
            onNodeWithText("Save").performScrollTo().performClick()
            onNodeWithText("Enter a Flatpak application ID", substring = true).assertExists()
            application.performTextReplacement("org.ppsspp.PPSSPP")
            onNodeWithText("Save").performScrollTo().performClick()
            waitUntil(timeoutMillis = 5_000) { model.settings.items.size == 2 }
            val item = model.store.load().items.last()
            assertEquals("Example", item.title)
            assertEquals(ContentKind.GAME, item.kind)
            assertEquals(LaunchTarget.Rom(rom, RomEmulator.Flatpak("org.ppsspp.PPSSPP")), item.target)
            onAllNodesWithText("Edit")[1].performScrollTo().performClick()
            onNodeWithText("✓  Flatpak").assertExists()
            onNodeWithText("Executable file").performScrollTo().performClick()
            onRoot().performKeyInput { pressKey(Key.Escape) }
            onAllNodesWithText("Edit")[1].assertIsFocused()
            assertEquals(item, model.store.load().items.last())
        }
    }

    @Test fun `diagnostic choice persists and Back returns through the update panel`() {
        withLauncher(DesktopSettings(showDemo = false, items = cards, selectedId = cards[0].id), withUpdates = true) { model, _ ->
            onRoot().performKeyInput { pressKey(Key.F1) }
            onNodeWithText("Updates and diagnostics").performScrollTo().performClick()
            onNodeWithText("Check now").assertIsFocused()
            screenshot("desktop-updates.png")
            onNodeWithText("✓  Development debug mode").performScrollTo().performClick()
            waitUntil(timeoutMillis = 5_000) { !model.settings.debugEnabled }
            assertFalse(model.store.load().debugEnabled)
            onRoot().performKeyInput { pressKey(Key.Escape) }
            onNodeWithText("Updates and diagnostics").assertIsFocused()
            onRoot().performKeyInput { pressKey(Key.Escape) }
            card(cards[0]).assertIsFocused()
        }
    }
    private val cards = List(10) { index ->
        ContentItem("app:test:$index", "Test app ${index + 1}", "Description ${index + 1}",
            ContentKind.APP, LaunchTarget.Process(javaExecutable()))
    }

    @Test
    fun `initial focus never rewrites invalid or future settings`() {
        listOf("schema.version=1\nlanguage=unknown\nitems.count=0\n", "schema.version=99\nprivate.custom=preserved\n").forEach { raw ->
            withLauncher(DesktopSettings(), rawConfig = raw) { model, directory ->
                runOnIdle { assertTrue(model.store.warnings.isNotEmpty()) }
                mainClock.advanceTimeBy(1000)
                waitForIdle()
                assertEquals(raw, Files.readString(directory.resolve("desktop.properties")))
            }
        }
    }

    @Test
    fun `normal close flushes the current selection before exiting`() {
        withLauncher(DesktopSettings(showDemo = false, items = cards, selectedId = cards[0].id)) { model, _ ->
            var closed = false
            runOnIdle { model.selectedId = cards[7].id; model.close { closed = true } }
            waitUntil(timeoutMillis = 5_000) { closed }
            assertEquals(cards[7].id, model.store.load().selectedId)
        }
    }

    @Test
    fun `saved offscreen card receives focus and keyboard navigation survives drawer`() {
        withLauncher(DesktopSettings(language = "en", showDemo = false,
            selectedId = cards[8].id, items = cards)) { model, _ ->
            card(cards[8]).assertIsDisplayed().assertIsFocused()
            screenshot("desktop-library.png")

            onRoot().performKeyInput { pressKey(Key.DirectionRight) }
            card(cards[9]).assertIsDisplayed().assertIsFocused()
            waitUntil(timeoutMillis = 5_000) { model.settings.selectedId == cards[9].id }
            assertEquals(cards[9].id, model.store.load().selectedId)

            onRoot().performKeyInput { pressKey(Key.DirectionLeft) }
            card(cards[8]).assertIsDisplayed().assertIsFocused()
            onRoot().performKeyInput { pressKey(Key.F1) }
            onNodeWithText("Close").assertIsDisplayed().assertIsFocused()
            runOnIdle { assertTrue(model.drawer) }
            screenshot("desktop-settings.png")
            onRoot().performKeyInput { pressKey(Key.Escape) }
            runOnIdle { assertFalse(model.drawer) }
            card(cards[8]).assertIsDisplayed().assertIsFocused()
        }
    }

    @Test
    fun `return anchor follows identity after reorder and nearby card after removal`() {
        withLauncher(DesktopSettings(language = "en", showDemo = false,
            selectedId = cards[8].id, items = cards)) { model, _ ->
            card(cards[8]).assertIsFocused()
            val reordered = cards.reversed()
            runOnIdle {
                model.returnAnchor = ReturnAnchor("desktop:library", cards[8].id, 8)
                model.save { it.copy(items = reordered) }
            }
            waitUntil(timeoutMillis = 5_000) { model.settings.items == reordered }
            card(cards[8]).assertIsDisplayed().assertIsFocused()

            val remaining = reordered.filterNot { it.id == cards[8].id }
            runOnIdle {
                model.returnAnchor = ReturnAnchor("desktop:library", cards[8].id, 1)
                model.save { it.copy(items = remaining) }
            }
            waitUntil(timeoutMillis = 5_000) { model.settings.items == remaining }
            card(remaining[1]).assertIsDisplayed().assertIsFocused()
            runOnIdle { assertEquals(remaining[1].id, model.selectedId) }
        }
    }

    @Test
    fun `hiding selected demo restores an available card`() {
        withLauncher(DesktopSettings(language = "en", showDemo = true,
            selectedId = "demo:second", items = cards.take(2))) { model, _ ->
            onNode(hasText("Second return test") and hasClickAction()).assertIsFocused()
            screenshot("desktop-brand-preview.png")
            onRoot().performKeyInput { pressKey(Key.F1) }
            onNodeWithText("✓  Show test apps").performClick()
            waitUntil(timeoutMillis = 5_000) { !model.settings.showDemo }
            onRoot().performKeyInput { pressKey(Key.Escape) }
            card(cards[0]).assertIsDisplayed().assertIsFocused()
            onNode(hasText("Second return test") and hasClickAction()).assertDoesNotExist()
        }
    }

    @Test
    fun `Enter launches the selected ROM with a real child process and exit restores focus`() {
        val directory = Files.createTempDirectory("gostex-ui-child-")
        try {
            val result = directory.resolve("argv.bin")
            val rom = Files.writeString(directory.resolve("Example игра with spaces;.rom"), "fixture")
            val classpath = listOf(ArgvFixture::class.java, Unit::class.java)
                .map { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }
                .distinct().joinToString(File.pathSeparator)
            val launched = cards[8].copy(kind = ContentKind.GAME,
                target = LaunchTarget.Rom(rom.toString(), RomEmulator.Native(javaExecutable()),
                    listOf("-cp", classpath, ArgvFixture::class.java.name, "argv", result.toString(), "UI return test")))
            val items = cards.toMutableList().apply { set(8, launched) }
            withLauncher(DesktopSettings(language = "en", showDemo = false,
                selectedId = launched.id, items = items), realLaunch = true) { model, _ ->
                card(launched).assertIsFocused()
                onRoot().performKeyInput { pressKey(Key.Enter) }
                waitUntil(timeoutMillis = 15_000) { model.restore > 0 && !model.busy }
                runOnIdle {
                    assertEquals("returned", model.notice)
                    assertEquals(launched.id, model.selectedId)
                }
                card(launched).assertIsDisplayed().assertIsFocused()
                assertTrue(Files.isRegularFile(result), "The child JVM must actually run")
                DataInputStream(Files.newInputStream(result)).use {
                    it.readUTF() // Child working directory.
                    assertEquals(2, it.readInt())
                    assertEquals("UI return test", it.readUTF())
                    assertEquals(rom.toString(), it.readUTF())
                }
                Files.delete(rom)
                onRoot().performKeyInput { pressKey(Key.Enter) }
                waitUntil(timeoutMillis = 5_000) { model.notice == "rom_unavailable" && !model.busy }
                card(launched).assertIsFocused()
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun withLauncher(
        initial: DesktopSettings,
        realLaunch: Boolean = false,
        rawConfig: String? = null,
        withUpdates: Boolean = false,
        choosePath: () -> String = { error("Native file dialog is outside this test") },
        chooseFolder: () -> String = { error("Native directory dialog is outside this test") },
        steamRoots: () -> List<Path> = { emptyList() },
        onCardLaunch: (ContentItem) -> Unit = { error("Unexpected process launch") },
        block: ComposeUiTest.(LauncherState, Path) -> Unit
    ) {
        val directory = Files.createTempDirectory("gostex-ui-settings-")
        try {
            val store = DesktopSettingsStore(directory.resolve("desktop.properties"))
            store.save(initial)
            if (rawConfig != null) Files.writeString(store.path, rawConfig)
            val loaded = store.load()
            runComposeUiTest {
                lateinit var model: LauncherState
                setContent {
                    val scope = rememberCoroutineScope()
                    model = remember { LauncherState(store, loaded, scope, if (withUpdates) DesktopUpdates(directory.resolve("runtime")) else null) }
                    val strings = remember { Strings("en") }
                    MaterialTheme(colorScheme = darkColorScheme()) {
                        Launcher(model, strings, active = true,
                            onLaunch = { item, items ->
                                if (realLaunch) model.launch(item, items) {}
                                else onCardLaunch(item)
                            },
                            chooseFile = { selected -> selected(choosePath()) },
                            chooseDirectory = { selected -> selected(chooseFolder()) },
                            steamRoots = steamRoots,
                            onQuit = { error("Unexpected quit") })
                    }
                }
                waitForIdle()
                block(model, directory)
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun ComposeUiTest.card(item: ContentItem): SemanticsNodeInteraction =
        onNode(hasText(item.title) and hasClickAction())

    private fun ComposeUiTest.screenshot(name: String) {
        val workspace = generateSequence(Path.of(System.getProperty("user.dir")).toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("AGENTS.md")) }
        val destination = workspace.resolve(".reports/universal").resolve(name)
        Files.createDirectories(destination.parent)
        Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).use { image ->
            requireNotNull(image.encodeToData(EncodedImageFormat.PNG)).use { data ->
                Files.write(destination, data.bytes)
            }
        }
    }

    private fun javaExecutable(): String = Path.of(System.getProperty("java.home"), "bin", "java").toString()
}
