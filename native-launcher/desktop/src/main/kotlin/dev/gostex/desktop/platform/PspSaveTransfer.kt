package dev.gostex.desktop.platform

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONParserConfiguration
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.text.Normalizer
import java.util.HexFormat
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

private const val SAVE_FORMAT = "gostex.ppsspp.savedata"
private const val MANIFEST = "manifest.json"
private const val DATA = "savedata/"
private const val MAX_ENTRIES = 256
private const val MAX_LIBRARY_ENTRIES = 16_384
private const val MAX_MANIFEST_BYTES = 256 * 1024
private const val MAX_DATA_BYTES = 128L * 1024 * 1024
private const val MAX_ARCHIVE_BYTES = MAX_DATA_BYTES + 4L * 1024 * 1024
private val slotName = Regex("[A-Z]{4}[0-9]{5}[A-Za-z0-9_\\-]{0,31}")
private val shaPattern = Regex("[a-f0-9]{64}")
private val reservedDosName = Regex("CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]")
private val json = JSONParserConfiguration().withStrictMode().withMaxNestingDepth(8)

internal data class PspSavedFile(val name: String, val bytes: Long, val sha: String)
internal data class PspSaveSnapshot(val slot: String, val discId: String, val romSha: String, val files: List<PspSavedFile>) {
    val bytes get() = files.sumOf { it.bytes }
}
internal data class PspExportPlan(val edition: PspSaveEdition, val source: Path, val output: Path, val snapshot: PspSaveSnapshot)
internal enum class PspRestoreDestination { MISSING, IDENTICAL, CONFLICT }
internal data class PspRestorePlan(
    val edition: PspSaveEdition, val archive: Path, val archiveStamp: PspFileStamp,
    val root: Path, val target: Path, val snapshot: PspSaveSnapshot, val destination: PspRestoreDestination
)

/** One ordinary PPSSPP save slot. No mutation during preview and no replacement
 * of an existing destination slot. The savedata directory and ROM are explicit. */
internal object PspSaveTransfer {
    fun previewExport(iso: Path, sfo: Path, folder: Path, checkpoint: () -> Unit = {}): PspExportPlan {
        require(sfo.fileName.toString() == "PARAM.SFO" && Files.isRegularFile(sfo, NOFOLLOW_LINKS))
        val edition = readPspEdition(iso, checkpoint)
        val source = plainDirectory(sfo.toAbsolutePath().parent)
        require(source.parent?.fileName.toString().equals("SAVEDATA", ignoreCase = true))
        val output = plainDirectory(folder)
        require(!output.startsWith(source))
        return PspExportPlan(edition, source, output, inspectSlot(source, edition, checkpoint))
    }

    fun export(plan: PspExportPlan, checkpoint: () -> Unit = {}): Path {
        requireEdition(plan.edition)
        val before = directoryFiles(plan.source)
        require(before.keys == plan.snapshot.files.mapTo(HashSet()) { it.name })
        val temporary = Files.createTempFile(plan.output, ".gostex-save-", ".partial")
        try {
            ZipOutputStream(Files.newOutputStream(temporary)).use { zip ->
                zip.putNextEntry(ZipEntry(MANIFEST))
                zip.write(encode(plan.snapshot))
                zip.closeEntry()
                for (file in plan.snapshot.files) {
                    checkpoint()
                    zip.putNextEntry(ZipEntry(DATA + file.name))
                    val source = plan.source.resolve(file.name)
                    val copied = Files.newInputStream(source, NOFOLLOW_LINKS).use { transfer(it, file.bytes, zip, checkpoint) }
                    require(copied == file.sha)
                    zip.closeEntry()
                }
            }
            require(directoryFiles(plan.source) == before) { "Save slot changed during export" }
            requireEdition(plan.edition)
            force(temporary)
            require(readArchive(temporary, checkpoint) == plan.snapshot)
            checkpoint()
            val archive = plan.output.resolve("gostex-${plan.snapshot.slot}-${UUID.randomUUID()}.gostexsave")
            publishNew(temporary, archive)
            return archive
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    fun previewRestore(iso: Path, input: Path, savedata: Path, checkpoint: () -> Unit = {}): PspRestorePlan {
        require(Files.isRegularFile(input, NOFOLLOW_LINKS))
        val archive = input.toRealPath()
        val archiveStamp = pspFileStamp(archive)
        val snapshot = readArchive(archive, checkpoint)
        val edition = readPspEdition(iso, checkpoint)
        require(snapshot.discId == edition.discId && snapshot.romSha == edition.sha) { "PSP edition differs" }
        val root = plainDirectory(savedata)
        require(root.fileName.toString().equals("SAVEDATA", ignoreCase = true))
        val collision = findSlot(root, snapshot.slot)
        val destination = if (collision == null) PspRestoreDestination.MISSING else {
            val same = if (collision.fileName.toString() == snapshot.slot && Files.isDirectory(collision, NOFOLLOW_LINKS)) {
                try {
                    inspectSlot(collision, edition, checkpoint) == snapshot
                } catch (cancel: java.util.concurrent.CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    checkpoint()
                    false
                }
            } else false
            if (same) PspRestoreDestination.IDENTICAL else PspRestoreDestination.CONFLICT
        }
        require(pspFileStamp(archive) == archiveStamp)
        return PspRestorePlan(edition, archive, archiveStamp, root, root.resolve(snapshot.slot), snapshot, destination)
    }

    fun restore(plan: PspRestorePlan, checkpoint: () -> Unit = {}): Path {
        require(plan.destination == PspRestoreDestination.MISSING)
        require(plainDirectory(plan.root) == plan.root && findSlot(plan.root, plan.snapshot.slot) == null)
        requireEdition(plan.edition)
        require(pspFileStamp(plan.archive) == plan.archiveStamp)
        val staging = Files.createTempDirectory(plan.root, ".gostex-restore-")
        try {
            val unpacked = readArchive(plan.archive, checkpoint, staging, plan.snapshot)
            require(unpacked == plan.snapshot && pspFileStamp(plan.archive) == plan.archiveStamp)
            val verified = inspectFiles(staging, checkpoint)
            require(verified == plan.snapshot.files) { "Could not verify the copied save" }
            requireEdition(plan.edition)
            require(findSlot(plan.root, plan.snapshot.slot) == null)
            checkpoint()
            publishNew(staging, plan.target)
            return plan.target
        } finally {
            // Only this operation's own staging folder and its known payload.
            for (file in plan.snapshot.files) {
                if (Files.isDirectory(staging, NOFOLLOW_LINKS)) Files.deleteIfExists(staging.resolve(file.name))
            }
            Files.deleteIfExists(staging)
        }
    }

    private fun inspectSlot(slot: Path, edition: PspSaveEdition, checkpoint: () -> Unit): PspSaveSnapshot {
        val name = slot.fileName.toString()
        require(slotName.matches(name) && name.startsWith(edition.discId)) { "Save slot doesn't match the PSP game ID" }
        val files = inspectFiles(slot, checkpoint)
        val sfo = files.single { it.name == "PARAM.SFO" }
        require(sfo.bytes in 20..MAX_PSP_SFO_BYTES.toLong())
        val bytes = Files.newInputStream(slot.resolve(sfo.name), NOFOLLOW_LINKS).use { it.readNBytes(MAX_PSP_SFO_BYTES + 1) }
        require(shaHex(bytes) == sfo.sha && readPspSfoText(bytes, "SAVEDATA_DIRECTORY") == name) {
            "Save metadata doesn't match its slot"
        }
        return PspSaveSnapshot(name, edition.discId, edition.sha, files)
    }

    private fun inspectFiles(directory: Path, checkpoint: () -> Unit): List<PspSavedFile> {
        val before = directoryFiles(directory)
        val files = before.map { (name, stamp) ->
            checkpoint()
            val sha = Files.newInputStream(directory.resolve(name), NOFOLLOW_LINKS).use { transfer(it, stamp.bytes, null, checkpoint) }
            PspSavedFile(name, stamp.bytes, sha)
        }
        require(directoryFiles(directory) == before) { "Save slot changed while reading" }
        return files
    }

    private fun directoryFiles(directory: Path): Map<String, PspFileStamp> {
        require(plainDirectory(directory) == directory)
        val files = Files.list(directory).use { entries ->
            entries.limit((MAX_ENTRIES + 1).toLong()).toList().sortedBy { it.fileName.toString() }
        }
        require(files.size in 1..MAX_ENTRIES)
        val names = HashSet<String>()
        var size = 0L
        return files.associate { path ->
            val name = path.fileName.toString()
            require(safeFileName(name) && names.add(canonicalName(name)))
            val stamp = pspFileStamp(path)
            require(stamp.bytes in 0..MAX_DATA_BYTES - size)
            size += stamp.bytes
            name to stamp
        }
    }

    private fun readArchive(
        archive: Path, checkpoint: () -> Unit, destination: Path? = null, expected: PspSaveSnapshot? = null
    ): PspSaveSnapshot {
        val before = pspFileStamp(archive)
        require(before.bytes in 1..MAX_ARCHIVE_BYTES)
        return ZipFile(archive.toFile(), Charsets.UTF_8).use { zip ->
            require(zip.size() in 2..MAX_ENTRIES + 1)
            val entries = zip.entries().toList().associateBy { it.name }
            require(entries.size == zip.size() && entries.values.none { it.isDirectory })
            val manifest = entries.getValue(MANIFEST)
            require(manifest.size in 1..MAX_MANIFEST_BYTES.toLong())
            val bytes = zip.getInputStream(manifest).use { it.readNBytes(MAX_MANIFEST_BYTES + 1) }
            require(bytes.size.toLong() == manifest.size)
            val snapshot = decode(bytes)
            require(expected == null || snapshot == expected) { "Save archive changed after preview" }
            require(entries.keys == snapshot.files.mapTo(HashSet()) { DATA + it.name } + MANIFEST)
            for (file in snapshot.files) {
                checkpoint()
                val entry = entries.getValue(DATA + file.name)
                require(entry.size == file.bytes)
                val sfo = if (file.name == "PARAM.SFO") ByteArrayOutputStream() else null
                val output = destination?.resolve(file.name)
                val sha = zip.getInputStream(entry).use { input ->
                    if (output != null) {
                        Files.newOutputStream(output, CREATE_NEW, WRITE).use { transfer(input, file.bytes, it, checkpoint, sfo) }
                    } else transfer(input, file.bytes, null, checkpoint, sfo)
                }
                require(sha == file.sha)
                if (sfo != null) require(readPspSfoText(sfo.toByteArray(), "SAVEDATA_DIRECTORY") == snapshot.slot)
                if (output != null) force(output)
            }
            require(pspFileStamp(archive) == before)
            snapshot
        }
    }

    private fun encode(state: PspSaveSnapshot): ByteArray = JSONObject().put("format", SAVE_FORMAT).put("version", 1)
        .put("slot", state.slot).put("discId", state.discId).put("romSha256", state.romSha)
        .put("files", JSONArray(state.files.map { JSONObject().put("name", it.name).put("bytes", it.bytes).put("sha256", it.sha) }))
        .toString().toByteArray(Charsets.UTF_8).also { require(it.size <= MAX_MANIFEST_BYTES) }

    private fun decode(bytes: ByteArray): PspSaveSnapshot {
        val root = JSONObject(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString(), json)
        require(root.keySet() == setOf("format", "version", "slot", "discId", "romSha256", "files"))
        require(root.opt("format") == SAVE_FORMAT && root.opt("version") == 1)
        val disc = root.getString("discId")
        val slot = root.getString("slot")
        val rom = root.getString("romSha256")
        require(pspDiscId.matches(disc) && slotName.matches(slot) && slot.startsWith(disc) && shaPattern.matches(rom))
        val rows = root.getJSONArray("files")
        require(rows.length() in 1..MAX_ENTRIES)
        var bytesRead = 0L
        val names = HashSet<String>()
        val files = List(rows.length()) { index ->
            val item = rows.getJSONObject(index)
            require(item.keySet() == setOf("name", "bytes", "sha256"))
            val name = item.getString("name")
            require(safeFileName(name) && names.add(canonicalName(name)))
            val value = item.opt("bytes")
            require(value is Int || value is Long)
            val size = (value as Number).toLong()
            val hash = item.getString("sha256")
            require(size in 0..MAX_DATA_BYTES - bytesRead && shaPattern.matches(hash))
            bytesRead += size
            PspSavedFile(name, size, hash)
        }.sortedBy { it.name }
        require(files.single { it.name == "PARAM.SFO" }.bytes in 20..MAX_PSP_SFO_BYTES.toLong())
        return PspSaveSnapshot(slot, disc, rom, files)
    }

    private fun transfer(input: InputStream, size: Long, out: OutputStream?, checkpoint: () -> Unit,
                         copy: OutputStream? = null): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(128 * 1024)
        var read = 0L
        while (true) {
            checkpoint()
            val n = input.read(buffer)
            if (n < 0) break
            require(n > 0 && n <= size - read)
            read += n
            digest.update(buffer, 0, n)
            out?.write(buffer, 0, n)
            copy?.write(buffer, 0, n)
        }
        require(read == size)
        return HexFormat.of().formatHex(digest.digest())
    }

    private fun findSlot(root: Path, name: String): Path? = Files.list(root).use { entries ->
        val names = entries.limit(MAX_LIBRARY_ENTRIES + 1L).toList()
        require(names.size <= MAX_LIBRARY_ENTRIES)
        names.firstOrNull { canonicalName(it.fileName.toString()) == canonicalName(name) }
    }

    private fun plainDirectory(path: Path): Path {
        require(Files.isDirectory(path, NOFOLLOW_LINKS))
        return path.toRealPath()
    }

    private fun requireEdition(edition: PspSaveEdition) {
        require(pspFileStamp(edition.iso) == edition.stamp) { "Selected ISO changed after preview" }
    }

    private fun canonicalName(name: String) = Normalizer.normalize(name, Normalizer.Form.NFC).uppercase(Locale.ROOT)
    private fun safeFileName(name: String): Boolean =
        name.length in 1..128 && !name.startsWith('.') && name.trim() == name && !name.endsWith('.') &&
            name.none { it in "/\\:*?\"<>|" || it.isISOControl() } &&
            !reservedDosName.matches(name.substringBefore('.').uppercase(Locale.ROOT))

    private fun force(file: Path) = FileChannel.open(file, WRITE, NOFOLLOW_LINKS).use { it.force(true) }

    private fun publishNew(source: Path, target: Path) {
        val program = requireNotNull(javaClass.getResourceAsStream("/tools/ppsspp-publish.py")).use { it.reader().readText() }
        val child = ProcessBuilder("/usr/bin/python3", "-I", "-c", program, source.toString(), target.toString())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        child.outputStream.close()
        when (child.waitFor()) {
            0 -> Unit
            10 -> throw FileAlreadyExistsException(target.toString())
            else -> throw IOException("Atomic no-replace publication is unavailable on this filesystem")
        }
    }
}
