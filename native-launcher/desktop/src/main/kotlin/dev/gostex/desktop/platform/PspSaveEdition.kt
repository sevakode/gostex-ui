package dev.gostex.desktop.platform

import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.HexFormat

private const val SECTOR = 2048
internal const val MAX_PSP_SFO_BYTES = 1024 * 1024
internal val pspDiscId = Regex("[A-Z]{4}[0-9]{5}")

internal data class PspFileStamp(val bytes: Long, val modified: FileTime, val key: Any?)
internal data class PspSaveEdition(val iso: Path, val discId: String, val sha: String, val stamp: PspFileStamp)

internal fun pspFileStamp(path: Path): PspFileStamp {
    val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    require(attrs.isRegularFile)
    return PspFileStamp(attrs.size(), attrs.lastModifiedTime(), attrs.fileKey())
}

internal fun shaHex(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

/** Read the native ISO metadata used by PPSSPP and hash the exact user's edition.
 * No mount, archive extraction, child process or on-disk writes. */
internal fun readPspEdition(input: Path, checkpoint: () -> Unit): PspSaveEdition {
    require(Files.isRegularFile(input, NOFOLLOW_LINKS))
    val iso = input.toRealPath()
    val stamp = pspFileStamp(iso)
    require(stamp.bytes in (17L * SECTOR)..(4L * 1024 * 1024 * 1024))
    val digest = MessageDigest.getInstance("SHA-256")
    FileChannel.open(iso, READ, NOFOLLOW_LINKS).use { file ->
        val primary = (16..79).firstNotNullOfOrNull { sector ->
            checkpoint()
            val data = file.block(sector.toLong() * SECTOR, SECTOR)
            require(String(data, 1, 5, Charsets.US_ASCII) == "CD001" && data[6].toInt() == 1)
            require(data[0].toInt() != 255) { "Missing ISO volume descriptor" }
            data.takeIf { it[0].toInt() == 1 }
        } ?: error("Missing ISO volume descriptor")
        require(primary.le().getShort(128).toInt() == SECTOR)
        val root = record(primary, 156)
        require(root.directory)
        val game = file.find(root, "PSP_GAME", true, checkpoint)
        val sfo = file.find(game, "PARAM.SFO", false, checkpoint)
        require(sfo.bytes in 20..MAX_PSP_SFO_BYTES)
        val discId = readPspSfoText(file.block(sfo.offset, sfo.bytes), "DISC_ID")
        require(pspDiscId.matches(discId))
        file.position(0)
        val buffer = ByteBuffer.allocate(512 * 1024)
        var count = 0L
        while (true) {
            checkpoint()
            val n = file.read(buffer)
            if (n < 0) break
            require(n > 0 && n <= stamp.bytes - count)
            count += n
            buffer.flip()
            digest.update(buffer)
            buffer.clear()
        }
        require(count == stamp.bytes && pspFileStamp(iso) == stamp) { "ISO changed while reading" }
        return PspSaveEdition(iso, discId, HexFormat.of().formatHex(digest.digest()), stamp)
    }
}

private data class IsoEntry(val offset: Long, val bytes: Int, val directory: Boolean, val name: String)
private fun ByteArray.le(): ByteBuffer = ByteBuffer.wrap(this).order(LITTLE_ENDIAN)

private fun FileChannel.block(offset: Long, count: Int): ByteArray {
    require(offset >= 0 && count > 0 && offset <= size() - count)
    val block = ByteBuffer.allocate(count)
    var position = offset
    while (block.hasRemaining()) {
        val n = read(block, position)
        require(n > 0)
        position += n
    }
    return block.array()
}

private fun record(bytes: ByteArray, at: Int): IsoEntry {
    val span = bytes[at].toInt() and 255
    require(span >= 34 && span <= bytes.size - at)
    val nameSize = bytes[at + 32].toInt() and 255
    require(nameSize in 1..span - 33)
    // Extended attributes, interleaved files or multiple extents are unnecessary for PSP metadata.
    require(bytes[at + 1].toInt() == 0 && bytes[at + 26].toInt() == 0 && bytes[at + 27].toInt() == 0 &&
        (bytes[at + 25].toInt() and 0x80) == 0)
    val le = bytes.le()
    val offset = (le.getInt(at + 2).toLong() and 0xffffffffL) * SECTOR
    val count = le.getInt(at + 10)
    require(count > 0)
    val name = String(bytes, at + 33, nameSize, Charsets.US_ASCII).substringBefore(';')
    return IsoEntry(offset, count, (bytes[at + 25].toInt() and 2) != 0, name)
}

private fun FileChannel.find(
    directory: IsoEntry, name: String, expectedDirectory: Boolean, checkpoint: () -> Unit
): IsoEntry {
    require(directory.directory && directory.bytes in 34..(4 * 1024 * 1024))
    val listing = block(directory.offset, directory.bytes)
    var at = 0
    var found: IsoEntry? = null
    while (at < listing.size) {
        checkpoint()
        val span = listing[at].toInt() and 255
        if (span == 0) {
            at = (at / SECTOR + 1) * SECTOR
            continue
        }
        require(span <= SECTOR - at % SECTOR)
        val entry = record(listing, at)
        if (entry.name.equals(name, ignoreCase = true)) {
            require(found == null && entry.directory == expectedDirectory)
            found = entry
        }
        at += span
    }
    return checkNotNull(found) { "Missing PSP ISO metadata" }
}

/** Parse one strictly bounded NUL-terminated UTF-8 value from a PSP PARAM.SFO. */
internal fun readPspSfoText(bytes: ByteArray, requested: String): String {
    require(bytes.size in 20..MAX_PSP_SFO_BYTES)
    val data = bytes.le()
    require(data.getInt(0) == 0x46535000)
    val keys = data.getInt(8)
    val values = data.getInt(12)
    val count = data.getInt(16)
    require(count in 1..1024 && keys in (20 + 16 * count)..bytes.size && values in (keys + 1)..bytes.size)
    var found: String? = null
    repeat(count) { index ->
        val at = 20 + index * 16
        val key = keys + (data.getShort(at).toInt() and 0xffff)
        require(key < values)
        val keyEnd = (key until values).firstOrNull { bytes[it].toInt() == 0 } ?: error("Unterminated SFO key")
        if (String(bytes, key, keyEnd - key, Charsets.US_ASCII) == requested) {
            require(found == null && (data.getShort(at + 2).toInt() and 0xffff) == 0x0204)
            val length = data.getInt(at + 4)
            val capacity = data.getInt(at + 8)
            val relative = data.getInt(at + 12)
            require(length in 2..4096 && capacity >= length && relative in 0..bytes.size - values &&
                capacity <= bytes.size - values - relative)
            val start = values + relative
            val end = (start until start + length).firstOrNull { bytes[it].toInt() == 0 }
                ?: error("Unterminated SFO value")
            found = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, start, end - start)).toString()
        }
    }
    return checkNotNull(found) { "Missing PSP save metadata" }
}
