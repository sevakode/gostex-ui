package dev.gostex.desktop.platform

import dev.gostex.core.LaunchTarget
import dev.gostex.core.RomEmulator
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import javax.imageio.ImageIO
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DesktopPortableImportTest {
    @Test
    fun `portable presentation honors cover choice favorite order and independent opt outs`() {
        val directory = Files.createTempDirectory("gostex-portable-covers-")
        try {
            val original = testPng(Color.RED, 900, 450)
            val wide = testPng(Color.BLUE, 960, 480)
            val fixture = writePortableFixture(directory, manualImage = original, wideImage = wide, withFavorite = true)
            val review = DesktopPortableImport.inspect(fixture.commit)
            val game = review.games.single()
            assertEquals(fixtureSha(original), game.cover?.hash)
            val ids = setOf(game.id)
            val covers = DesktopCoverStore(directory.resolve("local"))
            val presentation = DesktopPortableImport.preparePresentation(review, ids, covers, importFavorites = true)
            assertEquals(listOf(game.id), presentation.favorites)
            val digest = presentation.covers.getValue(game.id)
            val preview = assertNotNull(covers.load(digest))
            assertEquals(640 to 320, preview.width to preview.height)
            assertEquals(emptyMap(), DesktopPortableImport.preparePresentation(review, ids, null, true).covers)
            assertEquals(emptyList(), DesktopPortableImport.preparePresentation(review, ids, covers, false).favorites)
            assertEquals(0, DesktopPortableImport.preparePresentation(review, emptySet(), covers, true).covers.size)
            Files.writeString(game.cover!!.path.fold(review.commit.parent, Path::resolve), "damaged")
            val damaged = DesktopPortableImport.preparePresentation(review, ids, covers, true)
            assertEquals(1, damaged.skippedCovers)
            assertTrue(damaged.covers.isEmpty())
            assertEquals(listOf(game.id), damaged.favorites)
            // The thumbnail is independent of the source copy.
            assertNotNull(covers.load(digest))
            val auto = writePortableFixture(directory, manualImage = original, wideImage = wide, coverChoice = "auto")
            assertEquals(fixtureSha(wide), DesktopPortableImport.inspect(auto.commit).games.single().cover?.hash)
            val bundled = writePortableFixture(directory, manualImage = original, wideImage = wide, coverChoice = "original")
            assertEquals(null, DesktopPortableImport.inspect(bundled.commit).games.single().cover)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
    @Test
    fun `multidisc import verifies every indexed track and preserves the launch guard after reload`() {
        val directory = Files.createTempDirectory("gostex-portable-discs-")
        try {
            val fixture = writeDiscFixture(directory)
            val review = DesktopPortableImport.inspect(fixture.commit)
            val game = review.games.single()
            assertEquals(listOf("Library.m3u", "Alternative.chd"), game.variants.map { it.path.last() })
            val emulator = RomEmulator.Native("/usr/bin/true")
            assertFails { DesktopPortableImport.verifiedCards(review, setOf(game.id), emulator, emptyList()) }
            val selected = mapOf(game.id to game.variants.first().path)
            fun import() = DesktopPortableImport.verifiedCards(review, setOf(game.id), emulator, emptyList(), variants = selected).single()
            val item = import()
            val target = assertIs<LaunchTarget.Rom>(item.target)
            assertEquals(fixture.entry.toRealPath(), Path.of(target.path).toRealPath())
            assertEquals(listOf("Library.m3u", "One.cue", "Дорожка 1.bin", "Two.cue", "Track 2.bin"),
                target.disc?.files?.map { it.path.last() })
            val store = DesktopSettingsStore(directory.resolve("settings.properties"))
            store.save(DesktopSettings(items = listOf(item)))
            assertEquals(item, store.load().items.single())
            assertTrue(Files.readString(store.path).contains("schema.version=3"))
            val reloaded = assertIs<LaunchTarget.Rom>(store.load().items.single().target)
            val launcher = ProcessLauncher()
            runBlocking { assertEquals(0, launcher.awaitExit(launcher.launch(reloaded))) }
            Files.writeString(fixture.track, "bad")
            assertFails { import() } // Track contents changed without size changing.
            Files.delete(fixture.track)
            val missing = assertFailsWith<RomLaunchException> { runBlocking { launcher.launch(reloaded) } }
            assertEquals("disc_changed", missing.messageKey)
            Files.writeString(fixture.track, "two")
            Files.writeString(fixture.entry, Files.readString(fixture.entry).replace("Two.cue", "One.cue"))
            val changed = assertFailsWith<RomLaunchException> { runBlocking { launcher.launch(reloaded) } }
            assertEquals("disc_changed", changed.messageKey)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `Dreamcast verifies named GDI tracks and refuses unindexed neighboring files and escape paths`() {
        val directory = Files.createTempDirectory("gostex-portable-gdi-")
        try {
            val emulator = RomEmulator.Flatpak("org.flycast.Flycast")
            fun import(backup: DiscFixture): LaunchTarget.Rom {
                val review = DesktopPortableImport.inspect(backup.commit)
                return assertIs(DesktopPortableImport.verifiedCards(review, setOf(review.games.single().id),
                    emulator, emptyList()).single().target)
            }
            assertEquals(4, import(writeDiscFixture(directory, gdi = true)).disc?.files?.size)
            assertFails { import(writeDiscFixture(directory, gdi = true, omitTrackFromIndex = true)) }
            assertFails { import(writeDiscFixture(directory, gdi = true, escapeReference = true)) }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `one portable snapshot yields verified stable cards and identifies unsupported games`() = withBackup { backup ->
        val preview = DesktopPortableImport.inspect(backup.commit)
        assertEquals(listOf("game:psp-test"), preview.games.map { it.id })
        assertEquals(1, preview.unsupportedCount)
        val emulator = RomEmulator.Flatpak("org.ppsspp.PPSSPP")
        val cards = DesktopPortableImport.verifiedCards(preview, setOf("game:psp-test"), emulator, listOf("--fullscreen"))
        val rom = assertIs<LaunchTarget.Rom>(cards.single().target)
        assertEquals(backup.rom.toRealPath(), Path.of(rom.path).toRealPath())
        assertEquals(emulator, rom.emulator)
        assertEquals(listOf("--fullscreen"), rom.arguments)
        assertTrue(Files.isRegularFile(backup.commit))
        assertEquals("disc", Files.readString(backup.rom))
    }

    @Test
    fun `checksum and containment reject corruption and symbolic links before adding any card`() = withBackup { backup ->
        val preview = DesktopPortableImport.inspect(backup.commit)
        val emulator = RomEmulator.Flatpak("org.ppsspp.PPSSPP")
        fun verify() = DesktopPortableImport.verifiedCards(preview, setOf("game:psp-test"), emulator, emptyList())
        Files.writeString(backup.rom, "junk") // Same size.
        assertFails { verify() }
        val outside = Files.writeString(backup.rom.parent.parent.resolve("unindexed.cso"), "disc")
        Files.delete(backup.rom)
        Files.createSymbolicLink(backup.rom, outside)
        assertFails { verify() }
        Files.delete(backup.rom)
        Files.writeString(backup.rom, "disc")
        Files.writeString(backup.state, "{}")
        assertFails { verify() }
    }

    @Test
    fun `checked envelope rejects a duplicate field and relative traversal`() = withBackup { backup ->
        val bad = Files.readString(backup.commit).replace("\"version\":1", "\"version\":1,\"version\":1")
        Files.writeString(backup.commit, bad)
        assertFails { DesktopPortableImport.inspect(backup.commit) }
        writePortableFixture(backup.commit.parent, path = listOf("gostex-content-0123456789abcdef0123456789abcdef", "..", "Example.cso"))
        assertFails { DesktopPortableImport.inspect(backup.commit) }
    }

    private fun withBackup(block: (PortableFixture) -> Unit) {
        val root = Files.createTempDirectory("gostex-portable-index-")
        try {
            block(writePortableFixture(root))
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}

internal data class PortableFixture(val commit: Path, val state: Path, val rom: Path)
internal data class DiscFixture(val commit: Path, val entry: Path, val track: Path)

internal fun writeDiscFixture(
    root: Path, gdi: Boolean = false, omitTrackFromIndex: Boolean = false, escapeReference: Boolean = false
): DiscFixture {
    val prefix = listOf("gostex-content-0123456789abcdef0123456789abcdef", "games", "source-0001")
    val indexed = JSONArray()
    fun add(id: String, relative: String, contents: String): Path {
        val components = prefix + relative.split('/')
        val file = components.fold(root, Path::resolve)
        Files.createDirectories(file.parent)
        Files.writeString(file, contents)
        if (id != "test-track" || !omitTrackFromIndex) {
            indexed.put(JSONObject().put("id", id).put("path", JSONArray(components))
                .put("bytes", Files.size(file)).put("sha256", fixtureSha(contents)))
        }
        return file
    }
    val entry: Path
    val track: Path
    if (gdi) {
        add("data-1", "Disc/Track 1.bin", "one")
        add("audio", "Disc/Audio.raw", "raw")
        track = add("test-track", "Disc/Track 3.bin", "two")
        val lastTrack = if (escapeReference) "../../Track 3.bin" else "Track 3.bin"
        entry = add("entry", "Disc/Library.gdi", """
            3
            1 0 4 2352 "Track 1.bin" 0
            2 150 0 2352 Audio.raw 0
            3 45000 4 2352 "$lastTrack" 0
        """.trimIndent())
    } else {
        add("first-track", "Tracks/Дорожка 1.bin", "one")
        track = add("test-track", "Set/Track 2.bin", "two")
        add("first-cue", "Set/One.cue", "FILE \"../Tracks/Дорожка 1.bin\" BINARY\n  TRACK 01 MODE2/2352\n    INDEX 01 00:00:00\n")
        add("second-cue", "Set/Two.cue", "FILE \"Track 2.bin\" BINARY\n  TRACK 01 MODE2/2352\n    INDEX 01 00:00:00\n")
        add("alt", "Set/Alternative.chd", "alt")
        entry = add("entry", "Set/Library.m3u", "#EXTM3U\nOne.cue\nTwo.cue\n")
    }
    val game = JSONObject().put("id", "test-disc").put("title", "Test disc set")
        .put("platform", if (gdi) "Dreamcast" else "PlayStation").put("description", "")
        .put("variants", JSONArray(if (gdi) listOf("entry") else listOf("entry", "alt")))
    val index = JSONObject().put("version", 2).put("files", indexed).put("games", JSONArray(listOf(game))).toString()
    val pair = writeIndexFixture(root, index)
    return DiscFixture(pair.first, entry, track)
}

internal fun writePortableFixture(
    root: Path,
    path: List<String> = listOf("gostex-content-0123456789abcdef0123456789abcdef", "PSP", "Example game.cso"),
    manualImage: ByteArray? = null,
    wideImage: ByteArray? = null,
    coverChoice: String = "manual",
    withFavorite: Boolean = false
): PortableFixture {
    // The actual source always lives within the root; malformed values are metadata only.
    val rom = root.resolve("gostex-content-0123456789abcdef0123456789abcdef/PSP/Example game.cso")
    Files.createDirectories(rom.parent)
    Files.writeString(rom, "disc")
    fun data(path: List<String>, hash: String) = JSONObject()
        .put("id", "rom").put("path", JSONArray(path)).put("bytes", 4).put("sha256", hash)
    fun game(id: String, title: String, platform: String) = JSONObject()
        .put("id", id).put("title", title).put("platform", platform)
        .put("emulator", "PPSSPP").put("component", "org.ppsspp.ppsspp/.PpssppActivity")
        .put("variants", JSONArray(listOf("rom"))).put("genre", "").put("year", "").put("developer", "")
        .put("players", "").put("description", "From Android backup").put("demo", false)
        .put("manualCover", JSONObject.NULL).put("originalCover", JSONObject.NULL)
        .put("wideCover", JSONObject.NULL).put("coverChoice", "auto").put("baseCover", "")
        .put("scene", "").put("coverSourceName", "").put("coverSourceUrl", "").put("coverAuthor", "")
    val files = JSONArray(listOf(data(path, fixtureSha("disc"))))
    val portableGame = game("psp-test", "PSP test game", "PSP").put("coverChoice", coverChoice)
    for ((slot, image) in listOf("manual" to manualImage, "wide" to wideImage)) {
        if (image == null) continue
        val hash = fixtureSha(image)
        val parts = listOf(path.first(), "covers", "$hash.image")
        val output = parts.fold(root, Path::resolve)
        Files.createDirectories(output.parent)
        Files.write(output, image)
        files.put(JSONObject().put("id", slot).put("path", JSONArray(parts)).put("bytes", image.size).put("sha256", hash))
        portableGame.put(slot + "Cover", slot)
    }
    val games = JSONArray(listOf(portableGame, game("unsupported", "Unsupported", "3DS")))
    val index = JSONObject().put("version", 2)
        .put("files", files).put("games", games).toString()
    val (commit, state) = writeIndexFixture(root, index, if (withFavorite) listOf("app:android", "game:psp-test") else emptyList())
    return PortableFixture(commit, state, rom)
}

internal fun testPng(color: Color = Color.RED, width: Int = 40, height: Int = 20): ByteArray {
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
    val graphics = image.createGraphics()
    try {
        graphics.color = color
        graphics.fillRect(0, 0, width, height)
    } finally {
        graphics.dispose()
    }
    return ByteArrayOutputStream().use { output ->
        check(ImageIO.write(image, "png", output))
        output.toByteArray()
    }
}

private fun fixtureSha(content: String) = fixtureSha(content.toByteArray(Charsets.UTF_8))
private fun fixtureSha(content: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content))

private fun writeIndexFixture(root: Path, index: String, favorites: List<String> = emptyList()): Pair<Path, Path> {
    val id = "01234567-89ab-cdef-0123-456789abcdef"
    val suffix = id.replace("-", "")
    fun section(content: String) = JSONObject().put("content", content).put("sha256", fixtureSha(content))
    val home = JSONObject().put("version", 1).put("sections", JSONArray()).put("favorites", JSONArray(favorites))
    val stateText = JSONObject().put("version", 1).put("id", id).put("index", section(index))
        .put("home", section(home.toString())).put("settings", section("{}")).toString()
    val state = Files.writeString(root.resolve("gostex-state-$suffix.json"), stateText)
    val marker = JSONObject().put("version", 1).put("id", id).put("state", state.fileName.toString())
        .put("sha256", fixtureSha(stateText)).put("bytes", Files.size(state)).toString()
    val commit = Files.writeString(root.resolve("gostex-commit-$suffix.json"), marker)
    return commit to state
}
