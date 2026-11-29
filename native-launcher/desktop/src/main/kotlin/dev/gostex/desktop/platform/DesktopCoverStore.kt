package dev.gostex.desktop.platform

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.math.roundToInt

internal const val MAX_PORTABLE_COVER_BYTES = 10 * 1024 * 1024
private const val MAX_SOURCE_PIXELS = 16_777_216L
private const val MAX_THUMBNAIL_EDGE = 640
private const val MAX_THUMBNAIL_BYTES = 2 * 1024 * 1024
private const val MAX_STORE_BYTES = 128L * 1024 * 1024
private val coverKey = Regex("[a-f0-9]{64}")
private val imageTypes = setOf(EncodedImageFormat.JPEG, EncodedImageFormat.PNG, EncodedImageFormat.WEBP)

internal fun validCoverDigest(value: String): Boolean = coverKey.matches(value)

/** Stores bounded, local thumbnails keyed by their own bytes. A card never
 * loads art directly from a removable drive or a URL. All calls run off UI. */
internal class DesktopCoverStore(private val directory: Path) {
    @Synchronized
    fun stage(bytes: ByteArray): String {
        require(bytes.size in 1..MAX_PORTABLE_COVER_BYTES)
        val thumbnail = Data.makeFromBytes(bytes).use { data ->
            Codec.makeFromData(data).use { codec ->
                require(codec.encodedImageFormat in imageTypes)
                val width = codec.width
                val height = codec.height
                require(width > 0 && height > 0 && width.toLong() * height <= MAX_SOURCE_PIXELS)
                val ratio = minOf(1.0, MAX_THUMBNAIL_EDGE.toDouble() / maxOf(width, height))
                val w = (width * ratio).roundToInt().coerceAtLeast(1)
                val h = (height * ratio).roundToInt().coerceAtLeast(1)
                codec.readPixels().use { bitmap ->
                    Image.makeFromBitmap(bitmap).use { source ->
                        Surface.makeRasterN32Premul(w, h).use { surface ->
                            surface.canvas.drawImageRect(source, Rect.makeWH(w.toFloat(), h.toFloat()))
                            surface.makeImageSnapshot().use { frame ->
                                requireNotNull(frame.encodeToData(EncodedImageFormat.PNG)).use { it.bytes }
                            }
                        }
                    }
                }
            }
        }
        require(thumbnail.size in 1..MAX_THUMBNAIL_BYTES)
        val digest = digest(thumbnail)
        Files.createDirectories(directory)
        require(Files.isDirectory(directory, NOFOLLOW_LINKS))
        val destination = file(digest)
        if (Files.exists(destination, NOFOLLOW_LINKS)) {
            require(read(digest)?.contentEquals(thumbnail) == true)
        } else {
            val used = Files.list(directory).use { entries ->
                entries.filter { it.fileName.toString().endsWith(".png") && Files.isRegularFile(it, NOFOLLOW_LINKS) }
                    .mapToLong(Files::size).sum()
            }
            require(used in 0..MAX_STORE_BYTES - thumbnail.size) { "Desktop artwork storage is full" }
            val temporary = Files.createTempFile(directory, ".thumbnail-", ".tmp")
            try {
                Files.write(temporary, thumbnail)
                Files.move(temporary, destination, ATOMIC_MOVE)
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
        return digest
    }

    fun load(digest: String): ImageBitmap? {
        val bytes = read(digest) ?: return null
        return Data.makeFromBytes(bytes).use { data ->
            Codec.makeFromData(data).use { codec ->
                require(codec.encodedImageFormat == EncodedImageFormat.PNG &&
                    codec.width in 1..MAX_THUMBNAIL_EDGE && codec.height in 1..MAX_THUMBNAIL_EDGE)
                codec.readPixels().asComposeImageBitmap()
            }
        }
    }

    private fun read(digest: String): ByteArray? {
        if (!validCoverDigest(digest)) return null
        val path = file(digest)
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) !in 1..MAX_THUMBNAIL_BYTES.toLong()) return null
        val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(MAX_THUMBNAIL_BYTES + 1) }
        return bytes.takeIf { it.size in 1..MAX_THUMBNAIL_BYTES && digest(bytes) == digest }
    }

    private fun file(digest: String): Path = directory.resolve("$digest.png")
    private fun digest(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
