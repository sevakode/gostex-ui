package dev.gostex.desktop.platform

import dev.gostex.core.ContentItem
import dev.gostex.core.ContentKind
import dev.gostex.core.LaunchTarget
import dev.gostex.core.RomEmulator
import dev.gostex.core.gameContentKey
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import org.json.JSONObject
import org.json.JSONParserConfiguration

private const val MAX_COMMIT = 4 * 1024
private const val MAX_STATE = 40 * 1024 * 1024
private const val MAX_INDEX = 8 * 1024 * 1024
private const val MAX_FILES = 32_768
private const val MAX_GAMES = 8_192

internal typealias DesktopPortableFile = dev.gostex.core.RomDiscFile
internal data class DesktopPortableGame(
    val id: String, val title: String, val platform: String, val description: String, val variants: List<DesktopPortableFile>,
    val cover: DesktopPortableFile?
)
internal data class DesktopPortablePreview(
    val commit: Path, val stateHash: String, val games: List<DesktopPortableGame>, val unsupportedCount: Int,
    val files: Map<List<String>, DesktopPortableFile>, val favorites: List<String>
)
internal data class DesktopPortablePresentation(val covers: Map<String, String>, val favorites: List<String>, val skippedCovers: Int)

/** Read the published Android envelope. This adapter never imports Android permissions,
 * emulator commands, settings or paths outside the user-selected backup. */
internal object DesktopPortableImport {
    private val commitName = Regex("gostex-commit-([a-f0-9]{32})\\.json")
    private val contentName = Regex("gostex-content-[a-f0-9]{32}")
    private val generationId = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
    private val digestPattern = Regex("[a-f0-9]{64}")
    private val parser = JSONParserConfiguration().withStrictMode().withMaxNestingDepth(16)
    private val hex = HexFormat.of()
    // Platform keys are the Android registry keys. Descriptor extensions enter the
    // same preview but their full dependency graph is checked before import.
    private val formats = mapOf(
        "PSP" to setOf("iso", "cso"),
        "NES" to setOf("nes"),
        "SNES" to setOf("sfc", "smc"),
        "Game Boy" to setOf("gb", "dmg"),
        "Game Boy Color" to setOf("gbc"),
        "Game Boy Advance" to setOf("gba", "mb"),
        "Nintendo 64" to setOf("n64", "z64", "v64"),
        "Nintendo DS" to setOf("nds"),
        "Mega Drive" to setOf("md", "gen", "smd"),
        "Master System" to setOf("sms"),
        "PC Engine" to setOf("pce"),
        "Neo Geo Pocket" to setOf("ngp", "ngc", "npc"),
        "Dreamcast" to setOf("chd", "cdi", "cue", "gdi"),
        "PlayStation" to setOf("chd", "pbp", "cue", "m3u"),
        "GameCube" to setOf("iso", "gcm", "gcz", "ciso", "rvz", "wia"),
        "Wii" to setOf("iso", "gcz", "ciso", "rvz", "wia", "wbfs"),
    )

    fun inspect(selected: Path, checkActive: () -> Unit = {}): DesktopPortablePreview {
        val selectedCommit = selected.toAbsolutePath()
        val suffix = commitName.matchEntire(selectedCommit.fileName.toString())?.groupValues?.get(1)
            ?: error("Select a portable commit record")
        val root = selectedCommit.parent.toRealPath()
        val commit = root.resolve(selectedCommit.fileName)
        val marker = objectFrom(readSmall(commit, MAX_COMMIT, checkActive))
        require(marker.keySet() == setOf("version", "id", "state", "bytes", "sha256"))
        require(marker.opt("version") == 1)
        val id = marker.string("id")
        require(generationId.matches(id) && id.replace("-", "") == suffix)
        val stateName = "gostex-state-$suffix.json"
        require(marker.string("state") == stateName)
        val size = marker.integer("bytes")
        val stateHash = marker.string("sha256")
        require(size in 1..MAX_STATE.toLong() && digestPattern.matches(stateHash))
        val bytes = readSmall(root.resolve(stateName), size.toInt(), checkActive)
        require(bytes.size.toLong() == size && digest(bytes) == stateHash) { "Damaged portable metadata" }
        val state = objectFrom(bytes)
        require(state.keySet() == setOf("version", "id", "index", "home", "settings"))
        require(state.opt("version") == 1 && state.string("id") == id)
        fun part(name: String): ByteArray {
            val section = state.getJSONObject(name)
            require(section.keySet() == setOf("sha256", "content"))
            val content = section.string("content").toByteArray(Charsets.UTF_8)
            require(digest(content) == section.string("sha256")) { "Damaged portable section" }
            return content
        }
        val home = objectFrom(part("home"))
        val favoriteRows = home.optJSONArray("favorites")?.takeIf { home.opt("version") == 1 }
        val favorites = favoriteRows?.let { rows ->
            require(rows.length() <= MAX_GAMES)
            List(rows.length()) { (rows.opt(it) as? String ?: error("Invalid favorite")).checkedId() }
                .filter { it.startsWith("game:") }.distinct()
        }.orEmpty()
        val settings = objectFrom(part("settings"))
        val coverStyle = settings.optJSONObject("values")?.opt("appearance.coverStyle")
            ?.takeIf { settings.opt("version") == 1 } as? String
        val preferWide = coverStyle == null || coverStyle == "generated"
        val indexBytes = part("index")
        require(indexBytes.size <= MAX_INDEX)
        val index = objectFrom(indexBytes)
        require(index.keySet() == setOf("version", "files", "games"))
        require(index.opt("version") in setOf(1, 2))
        val fileRows = index.getJSONArray("files")
        val gameRows = index.getJSONArray("games")
        require(fileRows.length() <= MAX_FILES && gameRows.length() <= MAX_GAMES)
        val paths = HashSet<List<String>>()
        val generations = HashSet<String>()
        val files = buildMap {
            repeat(fileRows.length()) { position ->
                checkActive()
                val row = fileRows.getJSONObject(position)
                require(row.keySet() == setOf("id", "path", "bytes", "sha256"))
                val components = row.getJSONArray("path")
                require(components.length() in 2..128)
                val path = List(components.length()) { components.opt(it) as? String ?: error("Invalid path component") }
                require(contentName.matches(path.first()) && path.all(::validPortableComponent))
                if (root.fileSystem.separator == "\\") require(path.none { ':' in it })
                generations += path.first()
                require(generations.size == 1) { "Mixed content generations" }
                require(path.sumOf { it.length + 1 } <= 4096 && paths.add(path))
                val file = DesktopPortableFile(path, row.integer("bytes"), row.string("sha256"))
                require(file.bytes >= 0 && digestPattern.matches(file.hash))
                require(put(row.string("id").checkedId(), file) == null) { "Duplicate portable file" }
            }
        }
        val ids = HashSet<String>()
        val playable = buildList {
            repeat(gameRows.length()) { position ->
                checkActive()
                val row = gameRows.getJSONObject(position)
                val gameId = row.string("id").checkedId()
                require(ids.add(gameId)) { "Duplicate portable game" }
                val variants = row.getJSONArray("variants")
                require(variants.length() in 1..256)
                val refs = List(variants.length()) { variants.opt(it) as? String ?: error("Invalid variant") }
                require(refs.distinct().size == refs.size && refs.all(files::containsKey))
                val platform = row.string("platform")
                val title = row.string("title")
                require(title.isNotBlank() && title.length <= 1024 && '\u0000' !in title)
                val description = row.string("description")
                require(description.length <= 128 * 1024 && '\u0000' !in description)
                val supported = refs.map(files::getValue)
                    .filter { it.bytes > 0 && it.extension in formats[platform].orEmpty() }
                if (supported.isNotEmpty()) {
                    fun cover(name: String): DesktopPortableFile? {
                        val ref = row.opt(name)
                        if (ref == null || ref == JSONObject.NULL) return null
                        val image = files[(ref as? String ?: error("Invalid cover reference")).checkedId()]
                            ?: error("Missing cover reference")
                        require(image.path.size == 3 && image.path[1] == "covers" &&
                            image.path[2] == "${image.hash}.image") { "Unexpected managed cover path" }
                        return image
                    }
                    val manual = cover("manualCover")
                    val original = cover("originalCover")
                    val wide = cover("wideCover")
                    val automatic = if (preferWide) wide ?: original else original
                    val selectedCover = when (row.opt("coverChoice")) {
                        "manual" -> manual ?: automatic
                        "original" -> null // Android's original choice refers to bundled artwork.
                        else -> automatic
                    }
                    add(DesktopPortableGame(gameContentKey(gameId), title, platform, description.take(16_384), supported, selectedCover))
                }
            }
        }
        return DesktopPortablePreview(commit, stateHash, playable, gameRows.length() - playable.size,
            files.values.associateBy { it.path }, favorites)
    }

    /** Call after ROM verification. Optional art failures leave the verified game
     * eligible for import, and are reported to the user separately. */
    fun preparePresentation(
        preview: DesktopPortablePreview,
        gameIds: Set<String>,
        store: DesktopCoverStore?,
        importFavorites: Boolean,
        checkActive: () -> Unit = {}
    ): DesktopPortablePresentation {
        val verifier = PortableDiscVerifier(preview.commit.parent, preview.files, verifyPayload = true, checkActive)
        val cached = HashMap<DesktopPortableFile, String?>()
        var skipped = 0
        val covers = buildMap {
            if (store != null) for (game in preview.games) {
                checkActive()
                val image = game.cover?.takeIf { game.id in gameIds } ?: continue
                val key = if (cached.containsKey(image)) cached[image] else {
                    val prepared = try {
                        store.stage(verifier.cover(image))
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        checkActive()
                        null
                    }
                    cached[image] = prepared
                    prepared
                }
                if (key != null) put(game.id, key) else skipped++
            }
        }
        return DesktopPortablePresentation(covers, if (importFavorites) preview.favorites.filter { it in gameIds } else emptyList(), skipped)
    }

    /** All requested files are verified before producing any cards. Re-read the
     * commit so changes to the backup after the preview cannot change the import. */
    fun verifiedCards(
        preview: DesktopPortablePreview,
        gameIds: Set<String>,
        emulator: RomEmulator,
        arguments: List<String>,
        checkActive: () -> Unit = {},
        variants: Map<String, List<String>> = emptyMap(),
        progress: (Int, Int) -> Unit = { _, _ -> }
    ): List<ContentItem> {
        val selected = preview.games.filter { it.id in gameIds }
        require(selected.isNotEmpty() && selected.size == gameIds.size)
        val current = inspect(preview.commit, checkActive)
        require(current == preview) { "Portable backup changed after preview" }
        val root = current.commit.parent
        val verifier = PortableDiscVerifier(root, current.files, verifyPayload = true, checkActive)
        return selected.mapIndexed { position, game ->
            checkActive()
            progress(position + 1, selected.size)
            val selectedPath = variants[game.id]
            val file = requireNotNull(if (selectedPath == null) game.variants.singleOrNull()
                else game.variants.singleOrNull { it.path == selectedPath }) { "Choose a game variant" }
            val guard = if (file.isDescriptor) verifier.disc(file) else null
            val path = if (guard == null) verifier.payload(file) else file.path.fold(root, Path::resolve)
            ContentItem(game.id, game.title, game.description, ContentKind.GAME,
                LaunchTarget.Rom(path.toString(), emulator, arguments.toList(), guard))
        }
    }

    private fun readSmall(path: Path, limit: Int, checkActive: () -> Unit): ByteArray {
        checkActive()
        require(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) <= limit)
        val buffer = ByteArray(minOf(limit, 64 * 1024))
        val result = ByteArrayOutputStream(buffer.size)
        Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count == -1) break
                if (count <= 0 || count > limit - result.size()) throw IOException("Portable metadata exceeds its limit")
                result.write(buffer, 0, count)
            }
        }
        return result.toByteArray()
    }

    private fun objectFrom(bytes: ByteArray): JSONObject =
        JSONObject(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString(), parser)

    private fun digest(bytes: ByteArray): String = hex.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun JSONObject.string(name: String) = opt(name) as? String ?: error("Expected portable text")
    private fun JSONObject.integer(name: String): Long = when (val value = opt(name)) {
        is Long -> value
        is Int -> value.toLong()
        else -> error("Expected portable integer")
    }
    private fun String.checkedId(): String = also {
        require(length in 1..512 && isNotBlank() && trim() == this && none(Char::isISOControl))
    }
}
