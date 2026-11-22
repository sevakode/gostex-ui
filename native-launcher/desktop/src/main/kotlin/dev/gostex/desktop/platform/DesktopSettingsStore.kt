package dev.gostex.desktop.platform

import dev.gostex.core.ContentItem
import dev.gostex.core.ContentKind
import dev.gostex.core.LaunchTarget
import dev.gostex.core.RomEmulator
import dev.gostex.core.RomDiscFile
import dev.gostex.core.RomDiscGuard
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Locale
import java.util.Properties

data class DesktopSettings(
    val language: String = "system",
    val fullscreen: Boolean = false,
    val showDemo: Boolean = true,
    val selectedId: String? = null,
    val items: List<ContentItem> = emptyList(),
    val feedUrl: String = "",
    val updatesEnabled: Boolean = true,
    val autoDownload: Boolean = true,
    val debugEnabled: Boolean = true,
    val updateIntervalHours: Int = 6,
    val gamingFullscreen: Boolean = true,
    val coverDigests: Map<String, String> = emptyMap(),
    val favorites: List<String> = emptyList(),
    val favoritesOnly: Boolean = false,
    val showCovers: Boolean = true
)

fun defaultConfigPath(): Path {
    val home = Path.of(System.getProperty("user.home"))
    return if (System.getProperty("os.name").lowercase(Locale.ROOT).contains("mac")) {
        home.resolve("Library/Application Support/GOSTEX/desktop.properties")
    } else {
        val xdg = System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Path.of(it) }.getOrNull() }?.takeIf { it.isAbsolute }
        (xdg ?: home.resolve(".config")).resolve("gostex/desktop.properties")
    }
}

/**
 * Desktop-only preferences. Android's orbit preferences are not read or migrated here.
 * Call load/save off the UI thread. Loading never writes, including invalid/future files.
 */
class DesktopSettingsStore(val path: Path = defaultConfigPath()) {
    @Volatile
    var warnings: List<String> = emptyList()
        private set

    @Synchronized
    fun load(): DesktopSettings {
        warnings = emptyList()
        if (!Files.exists(path)) return DesktopSettings()
        val properties = try {
            readProperties()
        } catch (_: InvalidConfigException) {
            warnings = listOf("config.malformed")
            return DesktopSettings()
        }
        if (properties.getProperty("schema.version") !in SUPPORTED_SCHEMAS) {
            warnings = listOf("config.unsupported")
            return DesktopSettings()
        }
        var invalid = false
        fun text(key: String, default: String, allowed: Set<String>): String {
            val value = properties.getProperty(key) ?: return default
            return value.takeIf { it in allowed } ?: default.also { invalid = true }
        }
        fun boolean(key: String, default: Boolean): Boolean =
            text(key, default.toString(), setOf("true", "false")).toBoolean()

        val language = text("language", "system", LANGUAGES)
        val fullscreen = boolean("fullscreen", false)
        val showDemo = boolean("showDemo", true)
        val feedUrl = properties.getProperty("updates.feedUrl", "").let {
            if (validFeed(it)) it else "".also { invalid = true }
        }
        val checks = boolean("updates.checksEnabled", true)
        val autoDownload = boolean("updates.autoDownload", true)
        val debug = boolean("updates.debugEnabled", true)
        val gamingFullscreen = boolean("appearance.gamingFullscreen", true)
        val interval = properties.getProperty("updates.intervalHours", "6").toIntOrNull()
            ?.takeIf { it in setOf(1, 6, 24) } ?: 6.also { invalid = true }
        val selectedId = properties.getProperty("selectedId")?.let {
            if (validText(it, 4096, allowBlank = false)) it else null.also { invalid = true }
        }
        val count = properties.getProperty("items.count")?.toIntOrNull()
            ?.takeIf { it in 0..MAX_ITEMS }
        if (count == null) invalid = true
        val seenIds = mutableSetOf<String>()
        val items = (0 until (count ?: 0)).mapNotNull { index ->
            readItem(properties, "item.$index.")?.takeIf { seenIds.add(it.id) }
                .also { if (it == null) invalid = true }
        }
        val coverDigests = buildMap {
            for (index in 0 until (count ?: 0)) {
                val prefix = "item.$index."
                val digest = properties.getProperty(prefix + "cover") ?: continue
                val id = properties.getProperty(prefix + "id")
                if (id != null && id in seenIds && validCoverDigest(digest) && id !in this) put(id, digest)
                else invalid = true
            }
        }
        val favoriteCount = properties.getProperty("favorites.count", "0").toIntOrNull()
            ?.takeIf { it in 0..MAX_ITEMS } ?: 0.also { invalid = true }
        val favorites = buildList {
            val distinct = HashSet<String>()
            repeat(favoriteCount) { index ->
                val id = properties.getProperty("favorites.$index")
                if (id != null && id in seenIds && distinct.add(id)) add(id) else invalid = true
            }
        }
        val favoritesOnly = boolean("appearance.favoritesOnly", false)
        val showCovers = boolean("appearance.showCovers", true)
        warnings = if (invalid) listOf("config.invalid-values") else emptyList()
        return DesktopSettings(language, fullscreen, showDemo, selectedId, items, feedUrl, checks, autoDownload,
            debug, interval, gamingFullscreen, coverDigests, favorites, favoritesOnly, showCovers)
    }

    @Synchronized
    fun save(settings: DesktopSettings) {
        // Recheck the current file: another app/version may have replaced it after load().
        var schema = LEGACY_SCHEMA
        if (Files.exists(path)) {
            val existing = try {
                readProperties()
            } catch (error: InvalidConfigException) {
                throw IOException("Refusing to overwrite malformed desktop settings", error)
            }
            schema = existing.getProperty("schema.version").orEmpty()
            if (schema !in SUPPORTED_SCHEMAS) {
                throw IOException("Refusing to overwrite an unsupported desktop settings version")
            }
        }
        require(settings.language in LANGUAGES) { "Unsupported language" }
        require(validFeed(settings.feedUrl) && settings.updateIntervalHours in setOf(1, 6, 24)) { "Invalid update settings" }
        require(settings.items.size <= MAX_ITEMS) { "Too many items" }
        val availableIds = settings.items.mapTo(HashSet()) { it.id }
        require(settings.coverDigests.keys.all { it in availableIds } && settings.coverDigests.values.all(::validCoverDigest))
        require(settings.favorites.size <= MAX_ITEMS && settings.favorites.distinct().size == settings.favorites.size &&
            settings.favorites.all { it in availableIds })
        require(settings.selectedId == null || validText(settings.selectedId, 4096, false)) {
            "Invalid selected item identity"
        }
        val properties = Properties().apply {
            // Older launchers must not discard disc guards on rollback.
            if (settings.coverDigests.isNotEmpty() || settings.favorites.isNotEmpty() ||
                settings.favoritesOnly || !settings.showCovers) schema = PRESENTATION_SCHEMA
            else if (schema != PRESENTATION_SCHEMA && settings.items.any { (it.target as? LaunchTarget.Rom)?.disc != null }) schema = DISC_SCHEMA
            else if (schema == LEGACY_SCHEMA && settings.items.any { it.target !is LaunchTarget.Process }) schema = TARGET_SCHEMA
            setProperty("schema.version", schema)
            setProperty("language", settings.language)
            setProperty("fullscreen", settings.fullscreen.toString())
            setProperty("showDemo", settings.showDemo.toString())
            setProperty("updates.feedUrl", settings.feedUrl)
            setProperty("updates.checksEnabled", settings.updatesEnabled.toString())
            setProperty("updates.autoDownload", settings.autoDownload.toString())
            setProperty("updates.debugEnabled", settings.debugEnabled.toString())
            setProperty("updates.intervalHours", settings.updateIntervalHours.toString())
            setProperty("appearance.gamingFullscreen", settings.gamingFullscreen.toString())
            if (schema == PRESENTATION_SCHEMA) {
                setProperty("appearance.favoritesOnly", settings.favoritesOnly.toString())
                setProperty("appearance.showCovers", settings.showCovers.toString())
                setProperty("favorites.count", settings.favorites.size.toString())
                settings.favorites.forEachIndexed { index, id -> setProperty("favorites.$index", id) }
            }
            settings.selectedId?.let { setProperty("selectedId", it) }
            setProperty("items.count", settings.items.size.toString())
        }
        val seenIds = mutableSetOf<String>()
        settings.items.forEachIndexed { index, item ->
            require(seenIds.add(item.id)) { "Duplicate content identity" }
            writeItem(properties, "item.$index.", item)
            settings.coverDigests[item.id]?.let { properties.setProperty("item.$index.cover", it) }
        }
        val parent = path.toAbsolutePath().parent
        Files.createDirectories(parent)
        val temporary = Files.createTempFile(parent, ".desktop-", ".tmp")
        try {
            Files.newBufferedWriter(temporary, UTF_8).use { properties.store(it, "GOSTEX desktop preferences") }
            require(Files.size(temporary) <= MAX_CONFIG_BYTES) { "Desktop settings are too large" }
            try {
                Files.move(temporary, path.toAbsolutePath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (error: AtomicMoveNotSupportedException) {
                // Keep the last valid configuration if the filesystem cannot replace atomically.
                throw IOException("The settings filesystem does not support atomic replacement", error)
            }
            warnings = emptyList()
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun readProperties(): Properties {
        if (Files.size(path) > MAX_CONFIG_BYTES) throw InvalidConfigException()
        return try {
            Properties().also { properties -> Files.newBufferedReader(path, UTF_8).use(properties::load) }
        } catch (error: IllegalArgumentException) {
            throw InvalidConfigException(error)
        } catch (error: CharacterCodingException) {
            throw InvalidConfigException(error)
        }
    }

    private fun readItem(properties: Properties, prefix: String): ContentItem? = runCatching {
        fun field(name: String): String = requireNotNull(properties.getProperty(prefix + name))
        fun arguments(): List<String> {
            val count = field("target.arguments.count").toInt().also { require(it in 0..MAX_ARGUMENTS) }
            return (0 until count).map { field("target.argument.$it").also { require(validText(it, 32_768)) } }
        }
        val id = field("id").also { require(validText(it, 4096, false)) }
        val title = field("title").also { require(validText(it, 1024, false)) }
        val description = field("description").also { require(validText(it, 16_384)) }
        val kind = ContentKind.valueOf(field("kind"))
        val targetType = field("target.type")
        val target = when (targetType) {
            "process" -> {
                val executable = field("target.executable").also { require(validPath(it)) }
                val directory = properties.getProperty(prefix + "target.directory")?.also { require(validPath(it)) }
                LaunchTarget.Process(executable, arguments(), directory)
            }
            "web" -> LaunchTarget.Web(field("target.url").also { requireNotNull(webAddress(it)) })
            "steam" -> LaunchTarget.Steam(field("target.appId").toUInt().also { require(it != 0u) })
            "rom", "disc" -> {
                val path = field("target.path").also { require(validPath(it)) }
                val emulator = when (field("target.emulator.type")) {
                    "native" -> RomEmulator.Native(field("target.emulator.executable").also { require(validPath(it)) })
                    "flatpak" -> RomEmulator.Flatpak(field("target.emulator.appId").also { require(validFlatpakId(it)) })
                    else -> error("Unsupported ROM emulator")
                }
                val disc = if (targetType == "disc") {
                    val count = field("target.disc.count").toInt().also { require(it in 1..MAX_DISC_FILES) }
                    val files = List(count) { index ->
                        val stem = "target.disc.$index."
                        RomDiscFile(field(stem + "path").split('/'), field(stem + "bytes").toLong(), field(stem + "hash"))
                    }
                    RomDiscGuard(field("target.disc.root"), files).also { require(validDiscGuard(it, path)) }
                } else null
                LaunchTarget.Rom(path, emulator, arguments(), disc)
            }
            else -> error("Unsupported desktop launch target")
        }
        ContentItem(id, title, description, kind, target)
    }.getOrNull()

    private fun writeItem(properties: Properties, prefix: String, item: ContentItem) {
        require(validText(item.id, 4096, false) && validText(item.title, 1024, false)) { "Invalid content title or identity" }
        require(validText(item.description, 16_384)) { "Invalid content description" }
        fun field(name: String, value: String) { properties.setProperty(prefix + name, value) }
        fun arguments(values: List<String>) {
            require(values.size <= MAX_ARGUMENTS && values.all { validText(it, 32_768) }) {
                "Invalid process arguments"
            }
            field("target.arguments.count", values.size.toString())
            values.forEachIndexed { index, value -> field("target.argument.$index", value) }
        }
        field("id", item.id)
        field("title", item.title)
        field("description", item.description)
        field("kind", item.kind.name)
        when (val target = item.target) {
            is LaunchTarget.Process -> {
                require(validPath(target.executable)) { "Invalid executable path" }
                target.workingDirectory?.let {
                    require(validPath(it)) { "Invalid working directory" }
                }
                field("target.type", "process")
                field("target.executable", target.executable)
                arguments(target.arguments)
                target.workingDirectory?.let { field("target.directory", it) }
            }
            is LaunchTarget.Web -> {
                requireNotNull(webAddress(target.url)) { "Invalid web address" }
                field("target.type", "web")
                field("target.url", target.url)
            }
            is LaunchTarget.Steam -> {
                require(target.appId != 0u) { "Invalid Steam App ID" }
                field("target.type", "steam")
                field("target.appId", target.appId.toString())
            }
            is LaunchTarget.Rom -> {
                require(validPath(target.path)) { "Invalid ROM path" }
                field("target.type", if (target.disc == null) "rom" else "disc")
                field("target.path", target.path)
                when (val emulator = target.emulator) {
                    is RomEmulator.Native -> {
                        require(validPath(emulator.executable)) { "Invalid emulator path" }
                        field("target.emulator.type", "native")
                        field("target.emulator.executable", emulator.executable)
                    }
                    is RomEmulator.Flatpak -> {
                        require(validFlatpakId(emulator.appId)) { "Invalid Flatpak application ID" }
                        field("target.emulator.type", "flatpak")
                        field("target.emulator.appId", emulator.appId)
                    }
                }
                target.disc?.let { guard ->
                    require(validDiscGuard(guard, target.path))
                    field("target.disc.root", guard.root)
                    field("target.disc.count", guard.files.size.toString())
                    guard.files.forEachIndexed { index, file ->
                        val stem = "target.disc.$index."
                        field(stem + "path", file.path.joinToString("/"))
                        field(stem + "bytes", file.bytes.toString())
                        field(stem + "hash", file.hash)
                    }
                }
                arguments(target.arguments)
            }
        }
    }

    private class InvalidConfigException(cause: Throwable? = null) : Exception(cause)

    companion object {
        private const val LEGACY_SCHEMA = "1"
        private const val TARGET_SCHEMA = "2"
        private const val DISC_SCHEMA = "3"
        private const val PRESENTATION_SCHEMA = "4"
        private val SUPPORTED_SCHEMAS = setOf(LEGACY_SCHEMA, TARGET_SCHEMA, DISC_SCHEMA, PRESENTATION_SCHEMA)
        internal const val MAX_ITEMS = 500
        private const val MAX_ARGUMENTS = 128
        private const val MAX_CONFIG_BYTES = 1_048_576L
        private val LANGUAGES = setOf("system", "en", "es", "ru")
        private fun validFeed(value: String): Boolean = value.isEmpty() || runCatching {
            val uri = java.net.URI(value)
            value.length <= 2048 && uri.scheme == "https" && !uri.host.isNullOrBlank() &&
                uri.userInfo == null && uri.fragment == null && uri.query == null
        }.getOrDefault(false)
        private fun validText(value: String, maxLength: Int, allowBlank: Boolean = true): Boolean =
            value.length <= maxLength && '\u0000' !in value && (allowBlank || value.isNotBlank())
        private fun validPath(value: String): Boolean = validText(value, 32_768, false) &&
            runCatching { Path.of(value).isAbsolute }.getOrDefault(false)
    }
}
