package dev.gostex.desktop.platform

import dev.gostex.core.ContentItem
import dev.gostex.core.ContentKind
import dev.gostex.core.LaunchTarget
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SteamLibraryTest {
    @get:Rule val temporary = TemporaryFolder()
    private val root get() = temporary.root.toPath().toRealPath()

    @Test
    fun `native aliases flatpak and registered external drives are read once`() {
        val native = root.resolve(".local/share/Steam")
        val flatpak = root.resolve(".var/app/com.valvesoftware.Steam/.local/share/Steam")
        val external = root.resolve("Mounted micro SD/Игры")
        val oldFormat = root.resolve("Older Library")
        val steamAlias = Files.createDirectory(root.resolve(".steam"))
        val installed = writeSteamApp(native, 220u, "Alpha")
        writeSteamApp(flatpak, 730u, "Flatpak Game")
        writeSteamApp(external, 570u, "Game with \"quotes\" and \\")
        writeSteamApp(external, 220u, "Already seen in native")
        writeSteamApp(oldFormat, 440u, "Older format")
        Files.createSymbolicLink(steamAlias.resolve("root"), native)
        Files.createSymbolicLink(steamAlias.resolve("steam"), native)
        val manifest = Files.writeString(native.resolve("steamapps/libraryfolders.vdf"), """
            "libraryfolders" {
                // Steam lists the primary library too.
                "0" { "path" ${quoted(native.toString())} }
                "1" { "path" ${quoted(external.toString())} "apps" { "570" "1024" } }
                "2" ${quoted(oldFormat.toString())}
                "label" "Steam"
            }
        """.trimIndent())
        val original = Files.readAllBytes(manifest)
        val originalApp = Files.readAllBytes(installed)

        val result = SteamLibrary.scan(SteamLibrary.defaultRoots(root, "Linux"), null)

        assertEquals(4, result.libraryCount)
        assertFalse(result.incomplete)
        assertEquals(listOf(220u, 730u, 570u, 440u), result.apps.map { it.appId })
        assertEquals("Game with \"quotes\" and \\", result.apps[2].title)
        assertEquals("steam://run/570", result.apps[2].card().target.externalUri().toString())
        assertEquals("steam:570", result.apps[2].cardId)
        assertContentEquals(original, Files.readAllBytes(manifest))
        assertContentEquals(originalApp, Files.readAllBytes(installed))
    }

    @Test
    fun `partial manifests unplugged drives and malformed records leave valid apps visible`() {
        val library = root.resolve("Extra")
        writeSteamApp(library, 10u, "Installed, update pending", flags = 6)
        writeSteamApp(library, 11u, "Downloading", flags = 2)
        writeSteamApp(library, 12u, "No install folder", installedDirectory = false)
        val mismatched = writeSteamApp(library, 13u, "Incorrect App ID")
        Files.writeString(mismatched, Files.readString(mismatched).replace("\"appid\" \"13\"", "\"appid\" \"999\""))
        val duplicate = writeSteamApp(library, 14u, "Two names")
        Files.writeString(duplicate, Files.readString(duplicate).replace("\"AppState\" {", "\"AppState\" { \"NAME\" \"Other\""))
        val traversal = writeSteamApp(library, 15u, "Traversal")
        Files.writeString(traversal, Files.readString(traversal).replace("\"Install 15\"", "\"../common/Install 15\""))
        val steamApps = library.resolve("steamapps")
        Files.createSymbolicLink(steamApps.resolve("appmanifest_16.acf"), mismatched)
        Files.writeString(steamApps.resolve("appmanifest_17.acf"), "\"AppState\" {\"appid\" \"17\"")
        Files.writeString(steamApps.resolve("appmanifest_18.acf"), " ".repeat(260 * 1024))
        Files.writeString(steamApps.resolve("libraryfolders.vdf"), """
            ${'\uFEFF'}"LibraryFolders" {
                "0" { "path" ${quoted(root.resolve("Unmounted USB").toString())} }
                "1" "relative/path"
            }
        """.trimIndent())

        val scanned = SteamLibrary.scan(emptyList(), steamApps)
        assertEquals(1, scanned.libraryCount)
        assertTrue(scanned.incomplete)
        assertEquals(listOf(SteamInstalledApp(10u, "Installed, update pending")), scanned.apps)
    }

    @Test
    fun `missing library is separate from empty library and a scan can be cancelled`() {
        val missing = SteamLibrary.scan(listOf(root.resolve("absent")), null)
        assertEquals(SteamLibrarySnapshot(emptyList(), 0, false), missing)
        Files.createDirectories(root.resolve("steamapps"))
        assertEquals(SteamLibrarySnapshot(emptyList(), 1, false), SteamLibrary.scan(listOf(root), null))
        assertEquals(SteamLibrarySnapshot(emptyList(), 0, true), SteamLibrary.scan(emptyList(), root.resolve("absent")))
        writeSteamApp(root, 5u, "Five")
        writeSteamApp(root, 6u, "Six")
        var checkpoints = 0
        assertFailsWith<CancellationException> {
            SteamLibrary.scan(listOf(root), null) { if (++checkpoints == 4) throw CancellationException("leave drawer") }
        }
    }

    @Test
    fun `existing Steam cards retain user labels and legacy ids`() {
        val manual = ContentItem("manual:user-label", "My title", "", ContentKind.GAME, LaunchTarget.Steam(10u))
        val occupied = ContentItem("steam:11", "Something else", "", ContentKind.APP, LaunchTarget.Process("/example"))
        val missing = missingSteamApps(listOf(manual, occupied), listOf(
            SteamInstalledApp(10u, "Steam store name"), SteamInstalledApp(11u, "Eleven"), SteamInstalledApp(12u, "Twelve")
        ))
        assertEquals(listOf(SteamInstalledApp(12u, "Twelve")), missing)
        assertEquals("My title", manual.title)
    }
}

internal fun writeSteamApp(root: Path, id: UInt, title: String, flags: Int = 4, installedDirectory: Boolean = true): Path {
    val steamApps = Files.createDirectories(root.resolve("steamapps"))
    val name = "Install $id"
    if (installedDirectory) Files.createDirectories(steamApps.resolve("common").resolve(name))
    return Files.writeString(steamApps.resolve("appmanifest_$id.acf"), """
        "AppState" {
            "appid" "$id"
            "name" ${quoted(title)}
            "StateFlags" "$flags"
            "installdir" "$name"
            "InstalledDepots" { "100" { "manifest" "555" "size" "128" } }
        }
    """.trimIndent())
}

private fun quoted(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
