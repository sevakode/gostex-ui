package dev.gostex.desktop.platform

import dev.gostex.core.LaunchTarget
import dev.gostex.core.RomEmulator
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import org.json.JSONArray
import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DesktopPortableImportTest {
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

internal fun writePortableFixture(
    root: Path,
    path: List<String> = listOf("gostex-content-0123456789abcdef0123456789abcdef", "PSP", "Example game.cso")
): PortableFixture {
    val id = "01234567-89ab-cdef-0123-456789abcdef"
    val suffix = id.replace("-", "")
    // The actual source always lives within the root; malformed values are metadata only.
    val rom = root.resolve("gostex-content-0123456789abcdef0123456789abcdef/PSP/Example game.cso")
    Files.createDirectories(rom.parent)
    Files.writeString(rom, "disc")
    fun sha(content: String) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
        .digest(content.toByteArray(Charsets.UTF_8)))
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
    val games = JSONArray(listOf(game("psp-test", "PSP test game", "PSP"), game("unsupported", "Unsupported", "3DS")))
    val index = JSONObject().put("version", 2)
        .put("files", JSONArray(listOf(data(path, sha("disc"))))).put("games", games).toString()
    fun section(content: String) = JSONObject().put("content", content).put("sha256", sha(content))
    val stateText = JSONObject().put("version", 1).put("id", id).put("index", section(index))
        .put("home", section("{}")).put("settings", section("{}")).toString()
    val state = Files.writeString(root.resolve("gostex-state-$suffix.json"), stateText)
    val marker = JSONObject().put("version", 1).put("id", id).put("state", state.fileName.toString())
        .put("sha256", sha(stateText)).put("bytes", Files.size(state)).toString()
    val commit = Files.writeString(root.resolve("gostex-commit-$suffix.json"), marker)
    return PortableFixture(commit, state, rom)
}
