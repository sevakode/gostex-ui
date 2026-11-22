package dev.gostex.desktop.platform

import dev.gostex.core.ContentItem
import dev.gostex.core.ContentKind
import dev.gostex.core.LaunchTarget
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Locale

private const val MAX_LIBRARIES = 64
private const val MAX_MANIFESTS = 5_000
private const val MANIFEST_BYTES = 256 * 1024
private const val LIBRARIES_BYTES = 2 * 1024 * 1024
private const val FULLY_INSTALLED = 4u
private val manifestName = Regex("appmanifest_([1-9][0-9]{0,9})\\.acf")

internal data class SteamInstalledApp(val appId: UInt, val title: String) {
    val cardId get() = "steam:$appId"
    fun card() = ContentItem(cardId, title, "", ContentKind.GAME, LaunchTarget.Steam(appId))
}

internal data class SteamLibrarySnapshot(
    val apps: List<SteamInstalledApp>,
    val libraryCount: Int,
    val incomplete: Boolean
)

internal object SteamLibrary {
    fun defaultRoots(home: Path = Path.of(System.getProperty("user.home")), os: String = System.getProperty("os.name")): List<Path> {
        val roots = when {
            os.startsWith("Linux") -> listOf(".steam/root", ".steam/steam", ".local/share/Steam",
                ".var/app/com.valvesoftware.Steam/.local/share/Steam")
            os.startsWith("Mac") -> listOf("Library/Application Support/Steam")
            else -> emptyList()
        }
        return roots.map(home::resolve)
    }

    fun scan(roots: List<Path>, selectedFolder: Path?, checkpoint: () -> Unit = {}): SteamLibrarySnapshot {
        val libraryFolders = LinkedHashSet<Path>()
        val initial = LinkedHashSet<Path>()
        var incomplete = false

        // An unavailable or briefly rewritten Steam file should not hide games from other libraries.
        fun attempt(read: () -> Unit) {
            try {
                read()
            } catch (_: IOException) {
                incomplete = true
            } catch (_: IllegalArgumentException) {
                incomplete = true
            } catch (_: SecurityException) {
                incomplete = true
            } catch (_: DirectoryIteratorException) {
                incomplete = true
            }
        }

        for (root in listOfNotNull(selectedFolder) + roots) {
            checkpoint()
            attempt {
                val folder = steamAppsFolder(root)
                if (folder != null) initial.add(folder)
                else if (root == selectedFolder) incomplete = true
            }
        }
        libraryFolders.addAll(initial)
        for (steamApps in initial) {
            checkpoint()
            val registration = steamApps.resolve("libraryfolders.vdf")
            if (Files.notExists(registration, NOFOLLOW_LINKS)) continue
            attempt {
                val folders = requireNotNull(SteamKeyValues.read(registration, LIBRARIES_BYTES).section("libraryfolders"))
                val indices = folders.keys.mapNotNull { it.toIntOrNull()?.takeIf { index -> index >= 0 }?.let { index -> index to it } }
                for ((_, key) in indices.sortedBy { it.first }) {
                    checkpoint()
                    if (libraryFolders.size >= MAX_LIBRARIES) {
                        incomplete = true
                        break
                    }
                    attempt {
                        val path = requireNotNull(folders.section(key)?.text("path") ?: folders.text(key))
                        val root = Path.of(path)
                        require(root.isAbsolute)
                        val folder = steamAppsFolder(root)
                        if (folder != null) libraryFolders.add(folder) else incomplete = true
                    }
                }
            }
        }

        val apps = LinkedHashMap<UInt, SteamInstalledApp>()
        var inspected = 0
        var opened = 0
        for (library in libraryFolders) {
            checkpoint()
            if (inspected >= MAX_MANIFESTS) {
                incomplete = true
                break
            }
            attempt {
                Files.newDirectoryStream(library, "appmanifest_*.acf").use { manifests ->
                    opened++
                    for (manifest in manifests) {
                        checkpoint()
                        if (++inspected > MAX_MANIFESTS) {
                            incomplete = true
                            break
                        }
                        val id = manifestName.matchEntire(manifest.fileName.toString())?.groupValues?.get(1)?.toUIntOrNull()
                            ?: continue
                        if (id in apps) continue
                        attempt {
                            readInstalledApp(id, manifest, library)?.let { apps[id] = it }
                        }
                    }
                }
            }
        }
        return SteamLibrarySnapshot(
            apps.values.sortedWith(compareBy({ it.title.lowercase(Locale.ROOT) }, { it.appId })),
            opened, incomplete
        )
    }

    private fun steamAppsFolder(root: Path): Path? {
        val folder = if (root.fileName?.toString().equals("steamapps", ignoreCase = true)) root else root.resolve("steamapps")
        // Steam's own root normally uses symlinks. Resolve aliases once to avoid duplicate libraries.
        return folder.takeIf { Files.isDirectory(it) }?.toRealPath()
    }

    private fun readInstalledApp(id: UInt, manifest: Path, library: Path): SteamInstalledApp? {
        val state = requireNotNull(SteamKeyValues.read(manifest, MANIFEST_BYTES).section("appstate"))
        require(state.text("appid")?.toUIntOrNull() == id)
        val flags = requireNotNull(state.text("stateflags")?.toUIntOrNull())
        if (flags and FULLY_INSTALLED == 0u) return null
        val directory = requireNotNull(state.text("installdir"))
        require(directory.isNotBlank() && directory !in setOf(".", "..") && directory.none {
            it in "/\\:" || it.isISOControl()
        })
        if (!Files.isDirectory(library.resolve("common").resolve(directory))) return null
        val title = requireNotNull(state.text("name")).trim()
        require(title.isNotEmpty() && title.length <= 256 && title.none(Char::isISOControl))
        return SteamInstalledApp(id, title)
    }
}

internal fun missingSteamApps(items: List<ContentItem>, apps: List<SteamInstalledApp>): List<SteamInstalledApp> {
    val ids = items.mapTo(HashSet()) { it.id }
    val appIds = items.mapNotNullTo(HashSet()) { (it.target as? LaunchTarget.Steam)?.appId }
    return apps.filter { it.cardId !in ids && it.appId !in appIds }
}
