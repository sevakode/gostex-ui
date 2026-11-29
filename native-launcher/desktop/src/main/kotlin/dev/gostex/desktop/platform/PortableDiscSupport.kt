package dev.gostex.desktop.platform

import dev.gostex.core.RomDiscFile
import dev.gostex.core.RomDiscGuard
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale

internal const val MAX_DISC_FILES = 1024
private const val MAX_DESCRIPTOR_BYTES = 128 * 1024
private val descriptorExtensions = setOf("cue", "gdi", "m3u")
private val cueFile = Regex("""FILE[ \t]+(?:"([^"]+)"|([^ \t"]+))[ \t]+(BINARY|WAVE)""", RegexOption.IGNORE_CASE)
private val cueCommands = setOf(
    "REM", "TRACK", "INDEX", "PREGAP", "POSTGAP", "FLAGS", "CATALOG", "ISRC", "TRACK_ISRC",
    "TITLE", "PERFORMER", "SONGWRITER", "COMPOSER", "ARRANGER", "MESSAGE", "DISC_ID", "GENRE",
    "COPY", "PRE_EMPHASIS", "FOUR_CHANNEL_AUDIO", "TWO_CHANNEL_AUDIO", "NO",
    "CD_DA", "CD_ROM", "CD_ROM_XA", "CD_TEXT", "TOC_INFO1", "TOC_INFO2", "UPC_EAN", "SIZE_INFO"
)
private val gdiTrack = Regex("""(\d+)[ \t]+(\d+)[ \t]+(\d+)[ \t]+(\d+)[ \t]+(?:"([^"]+)"|([^ \t"]+))[ \t]+(\d+)""")
private val hashPattern = Regex("[a-f0-9]{64}")
private val generationName = Regex("gostex-content-[a-f0-9]{32}")
private val sourceName = Regex("source-[0-9]{4,}")

internal val RomDiscFile.extension get() = path.last().substringAfterLast('.', "").lowercase(Locale.ROOT)
internal val RomDiscFile.isDescriptor get() = extension in descriptorExtensions

internal fun validPortableComponent(value: String): Boolean =
    value.length in 1..255 && value != "." && value != ".." &&
        value.none { it == '/' || it == '\\' || it.code < 32 || it.code == 127 }

internal fun validDiscGuard(guard: RomDiscGuard, entry: String): Boolean = runCatching {
    val root = Path.of(guard.root)
    val first = guard.files.first()
    root.isAbsolute && root.normalize() == root && guard.files.size <= MAX_DISC_FILES && first.isDescriptor &&
        guard.files.all { file ->
            file.path.size in 4..128 && file.path.take(3) == first.path.take(3) &&
                validDiscNamespace(file.path) && file.path.all(::validPortableComponent) &&
                file.path.sumOf { it.length + 1 } <= 4096 && file.bytes > 0 && hashPattern.matches(file.hash)
        } && guard.files.map { it.path }.distinct().size == guard.files.size &&
        first.path.fold(root, Path::resolve) == Path.of(entry)
}.getOrDefault(false)

private fun validDiscNamespace(path: List<String>): Boolean =
    path.size >= 4 && generationName.matches(path[0]) && path[1] == "games" && sourceName.matches(path[2])

/** Paths come only from the index. Neither an unindexed neighboring file nor a
 * symbolic link can satisfy a descriptor reference. */
internal class PortableDiscVerifier(
    private val root: Path,
    private val files: Map<List<String>, RomDiscFile>,
    private val verifyPayload: Boolean,
    private val checkActive: () -> Unit
) {
    private val checkedPayloads = HashMap<RomDiscFile, Path>()

    fun payload(file: RomDiscFile): Path = checkedPayloads.getOrPut(file) { checkedFile(file).first }
    fun cover(file: RomDiscFile): ByteArray = requireNotNull(checkedFile(file, MAX_PORTABLE_COVER_BYTES).second)

    fun disc(entry: RomDiscFile): RomDiscGuard {
        require(entry.isDescriptor && validDiscNamespace(entry.path))
        val namespace = entry.path.take(3)
        val verified = LinkedHashSet<RomDiscFile>()
        fun visit(file: RomDiscFile) {
            checkActive()
            require(file.path.take(3) == namespace && file.bytes > 0)
            if (!verified.add(file)) return
            require(verified.size <= MAX_DISC_FILES)
            if (!file.isDescriptor) {
                payload(file)
                return
            }
            val bytes = requireNotNull(checkedFile(file).second)
            val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
            for (reference in descriptorReferences(file.extension, text)) {
                checkActive()
                val child = resolveReference(file, namespace, reference)
                val allowed = when (file.extension) {
                    "m3u" -> child.extension in setOf("cue", "chd", "pbp")
                    else -> child.extension !in descriptorExtensions && child.extension !in setOf("chd", "pbp", "cdi", "exe")
                }
                require(allowed) { "Unsupported disc dependency" }
                visit(child)
            }
        }
        visit(entry)
        return RomDiscGuard(root.toString(), verified.toList())
    }

    private fun resolveReference(owner: RomDiscFile, namespace: List<String>, reference: String): RomDiscFile {
        require(reference.isNotEmpty() && reference.length <= 4096 && !reference.startsWith('/') &&
            reference.none { it == '\\' || it == ':' || it == '"' || it.code < 32 || it.code == 127 }) {
            "Unsafe disc reference"
        }
        val result = owner.path.dropLast(1).toMutableList()
        val segments = reference.split('/')
        require(validPortableComponent(segments.last()))
        segments.forEachIndexed { index, segment ->
            when (segment) {
                "", "." -> Unit
                ".." -> {
                    require(result.size > namespace.size) { "Disc reference escaped its source folder" }
                    result.removeAt(result.lastIndex)
                }
                else -> {
                    require(validPortableComponent(segment) && result.size < 128)
                    result += segment
                    // Path components that a later '..' cancels still participate in
                    // the emulator's filesystem traversal and must be regular dirs.
                    if (index < segments.lastIndex) requireDirectory(result)
                }
            }
        }
        return files[result] ?: error("Unindexed disc dependency")
    }

    private fun requireDirectory(components: List<String>) {
        var path = root
        require(Files.isDirectory(root, NOFOLLOW_LINKS) && root.toRealPath() == root)
        for (component in components) {
            require(validPortableComponent(component) && (root.fileSystem.separator != "\\" || ':' !in component))
            path = path.resolve(component)
            require(Files.isDirectory(path, NOFOLLOW_LINKS)) { "Unavailable directory in portable backup" }
        }
    }

    private fun checkedFile(file: RomDiscFile, captureLimit: Int = if (file.isDescriptor) MAX_DESCRIPTOR_BYTES else 0): Pair<Path, ByteArray?> {
        checkActive()
        requireDirectory(file.path.dropLast(1))
        val name = file.path.last()
        require(validPortableComponent(name) && (root.fileSystem.separator != "\\" || ':' !in name))
        val path = file.path.fold(root, Path::resolve)
        val before = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        require(before.isRegularFile && Files.isReadable(path) && before.size() == file.bytes &&
            path.toRealPath().startsWith(root)) { "Invalid portable file" }
        if (!verifyPayload && captureLimit == 0) return path to null
        val captured = if (captureLimit > 0) {
            require(file.bytes in 1..captureLimit.toLong())
            ByteArrayOutputStream(file.bytes.toInt())
        } else null
        val digest = MessageDigest.getInstance("SHA-256")
        var read = 0L
        Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(minOf(file.bytes.coerceAtLeast(1), 128 * 1024L).toInt())
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count == -1) break
                require(count > 0 && count <= file.bytes - read) { "Portable file changed while reading" }
                read += count
                digest.update(buffer, 0, count)
                captured?.write(buffer, 0, count)
            }
        }
        val after = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        require(read == file.bytes && HexFormat.of().formatHex(digest.digest()) == file.hash &&
            after.isRegularFile && after.size() == before.size() && after.fileKey() == before.fileKey() &&
            after.lastModifiedTime() == before.lastModifiedTime() && path.toRealPath().startsWith(root)) {
            "Portable file changed or failed verification"
        }
        return path to captured?.toByteArray()
    }
}

private fun descriptorReferences(extension: String, text: String): List<String> {
    require(!text.startsWith('\uFEFF') && '\uFFFD' !in text &&
        text.none { it.code < 32 && it !in "\t\r\n" }) { "Malformed disc descriptor" }
    val lines = text.lineSequence().map { it.trim(' ', '\t') }.filter(String::isNotEmpty)
    return when (extension) {
        "m3u" -> lines.filterNot { it.startsWith('#') }.take(65).toList().also {
            require(it.size in 1..64)
        }
        "cue" -> lines.filterNot { it.startsWith(';') || it.startsWith("//") }.mapNotNull { line ->
            val command = line.takeWhile { it != ' ' && it != '\t' }.uppercase(Locale.ROOT)
            if (command == "FILE") {
                val match = cueFile.matchEntire(line) ?: error("Malformed CUE file reference")
                match.groupValues[1].ifEmpty { match.groupValues[2] }
            } else {
                require(command in cueCommands) { "Unsupported CUE directive" }
                null
            }
        }.take(100).toList().also { require(it.size in 1..99) }
        "gdi" -> {
            require(text.toByteArray(Charsets.UTF_8).size < 16_384)
            val rows = lines.take(101).toList()
            val count = rows.firstOrNull()?.toIntOrNull()
            require(count != null && count in 3..99 && rows.size == count + 1)
            var previousLba = -1
            rows.drop(1).mapIndexed { index, row ->
                val match = gdiTrack.matchEntire(row) ?: error("Malformed GDI track")
                val (number, lba, type, sector) = (1..4).map { match.groupValues[it].toInt() }
                val offset = match.groupValues[7].toInt()
                require(number == index + 1 && lba > previousLba && type in setOf(0, 4) &&
                    sector in setOf(2048, 2352) && offset >= 0)
                require((index != 0 || type == 4) && (index != 1 || type == 0) &&
                    (index != 2 || (type == 4 && lba == 45_000)))
                previousLba = lba
                match.groupValues[5].ifEmpty { match.groupValues[6] }
            }
        }
        else -> error("Unknown disc descriptor")
    }
}
