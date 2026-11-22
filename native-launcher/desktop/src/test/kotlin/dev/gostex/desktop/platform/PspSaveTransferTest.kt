package dev.gostex.desktop.platform

import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PspSaveTransferTest {
    @get:Rule val temp = TemporaryFolder()
    private val directory get() = temp.root.toPath().toRealPath()

    @Test
    fun `export and restore copies every verified file into a free slot`() {
        val fixture = PspSaveFixture(directory)
        val preview = fixture.exportPlan()
        assertEquals(fixture.slot.fileName.toString(), preview.snapshot.slot)
        assertEquals("ULUS12345", preview.snapshot.discId)
        assertEquals(shaHex(Files.readAllBytes(fixture.iso)), preview.snapshot.romSha)
        assertEquals(setOf("PARAM.SFO", "DATA.BIN", "ICON0.PNG"), preview.snapshot.files.map { it.name }.toSet())
        assertTrue(children(fixture.copies).isEmpty())

        val archive = PspSaveTransfer.export(preview)
        assertEquals(listOf(archive), children(fixture.copies))
        val restore = fixture.restorePlan(archive)
        assertEquals(PspRestoreDestination.MISSING, restore.destination)
        assertTrue(children(fixture.savedata).isEmpty())
        val published = PspSaveTransfer.restore(restore)
        assertEquals(restore.target, published)
        assertEquals(listOf(published), children(fixture.savedata))
        for (file in preview.snapshot.files) {
            val original = Files.readAllBytes(fixture.slot.resolve(file.name))
            assertEquals(file.sha, shaHex(original))
            assertContentEquals(original, Files.readAllBytes(published.resolve(file.name)))
        }
        val identical = fixture.restorePlan(archive)
        assertEquals(PspRestoreDestination.IDENTICAL, identical.destination)
        assertFails { PspSaveTransfer.restore(identical) }
    }

    @Test
    fun `a different or concurrently created save cannot be replaced`() {
        val fixture = PspSaveFixture(directory)
        val archive = PspSaveTransfer.export(fixture.exportPlan())
        val plan = fixture.restorePlan(archive)
        val target = plan.target
        var checkpoints = 0
        PspSaveTransfer.restore(plan) { checkpoints++ }
        val reference = Files.move(target, directory.resolve("reference"))
        var step = 0
        // The final checkpoint follows the JVM's collision check. This exercises the native guard.
        assertFailsWith<FileAlreadyExistsException> {
            PspSaveTransfer.restore(plan) {
                if (++step == checkpoints) Files.createDirectory(target)
            }
        }
        assertContentEquals(byteArrayOf(1, 2, 3), Files.readAllBytes(reference.resolve("DATA.BIN")))
        assertEquals(listOf(target), children(fixture.savedata))
        assertTrue(children(target).isEmpty())
        Files.writeString(target.resolve("DATA.BIN"), "other progress")
        val conflict = fixture.restorePlan(archive)
        assertEquals(PspRestoreDestination.CONFLICT, conflict.destination)
        assertFails { PspSaveTransfer.restore(conflict) }
        assertEquals("other progress", Files.readString(target.resolve("DATA.BIN")))
        assertEquals(1, children(target).size)
    }

    @Test
    fun `different ISO bytes with the same DISC ID fail and changed sources are not archived`() {
        val fixture = PspSaveFixture(directory)
        val preview = fixture.exportPlan()
        val archive = PspSaveTransfer.export(preview)
        val other = Files.write(directory.resolve("other.iso"), Files.readAllBytes(fixture.iso).apply {
            this[lastIndex] = 13
        })
        assertEquals(preview.snapshot.discId, readPspEdition(other) {}.discId)
        assertFails { PspSaveTransfer.previewRestore(other, archive, fixture.savedata) }
        Files.writeString(fixture.slot.resolve("DATA.BIN"), "changed", APPEND)
        assertFails { PspSaveTransfer.export(preview) }
        assertEquals(listOf(archive), children(fixture.copies))
        assertTrue(children(fixture.savedata).isEmpty())
    }

    @Test
    fun `damaged or unexpected ZIP members never enter SAVEDATA`() {
        val fixture = PspSaveFixture(directory)
        val archive = PspSaveTransfer.export(fixture.exportPlan())
        val altered = directory.resolve("altered.gostexsave")
        for ((path, content) in listOf("savedata/DATA.BIN" to byteArrayOf(9, 9, 9), "../wrong" to byteArrayOf(1))) {
            ZipInputStream(Files.newInputStream(archive)).use { input ->
                ZipOutputStream(Files.newOutputStream(altered)).use { output ->
                    while (true) {
                        val entry = input.nextEntry ?: break
                        output.putNextEntry(ZipEntry(entry.name))
                        if (entry.name == path) output.write(content) else input.copyTo(output)
                        output.closeEntry()
                    }
                    if (path == "../wrong") {
                        output.putNextEntry(ZipEntry(path))
                        output.write(content)
                        output.closeEntry()
                    }
                }
            }
            assertFails { fixture.restorePlan(altered) }
            assertTrue(children(fixture.savedata).isEmpty())
        }
    }

    @Test
    fun `cancelled extraction removes its staging slot and allows a retry`() {
        val fixture = PspSaveFixture(directory)
        val archive = PspSaveTransfer.export(fixture.exportPlan())
        val plan = fixture.restorePlan(archive)
        assertFailsWith<CancellationException> {
            PspSaveTransfer.restore(plan) {
                if (children(fixture.savedata).any { Files.exists(it.resolve("DATA.BIN")) }) {
                    throw CancellationException("cancel fixture after writing begins")
                }
            }
        }
        assertTrue(children(fixture.savedata).isEmpty())
        assertFalse(Files.exists(plan.target))
        assertEquals(plan.target, PspSaveTransfer.restore(plan))
    }

    @Test
    fun `save metadata and filesystem entries must belong to the selected slot`() {
        val fixture = PspSaveFixture(directory)
        Files.write(fixture.sfo, pspSfo("SAVEDATA_DIRECTORY", "ULUS12345OTHER"))
        assertFails { fixture.exportPlan() }
        Files.write(fixture.sfo, pspSfo("SAVEDATA_DIRECTORY", fixture.slot.fileName.toString()))
        assertTrue(fixture.exportPlan().snapshot.files.isNotEmpty())
        Files.createSymbolicLink(fixture.slot.resolve("OTHER.DAT"), fixture.iso)
        assertFails { fixture.exportPlan() }
        assertTrue(children(fixture.copies).isEmpty())
    }

    private fun children(path: Path): List<Path> = Files.list(path).use { it.toList() }
}

internal class PspSaveFixture(root: Path) {
    val iso: Path = Files.write(root.resolve("My PSP Edition.iso"), pspIso())
    val slot: Path = Files.createDirectories(root.resolve("source/SAVEDATA/ULUS12345DATA"))
    val sfo: Path = Files.write(slot.resolve("PARAM.SFO"), pspSfo("SAVEDATA_DIRECTORY", slot.fileName.toString()))
    val copies: Path = Files.createDirectory(root.resolve("copies"))
    val savedata: Path = Files.createDirectories(root.resolve("target/SAVEDATA"))

    init {
        Files.write(slot.resolve("DATA.BIN"), byteArrayOf(1, 2, 3))
        Files.createFile(slot.resolve("ICON0.PNG"))
    }

    fun exportPlan() = PspSaveTransfer.previewExport(iso, sfo, copies)
    fun restorePlan(archive: Path) = PspSaveTransfer.previewRestore(iso, archive, savedata)
}

private fun pspIso(): ByteArray {
    val sector = 2048
    val image = ByteArray(24 * sector)
    val data = ByteBuffer.wrap(image).order(LITTLE_ENDIAN)
    val primary = 16 * sector
    image[primary] = 1
    "CD001".toByteArray().copyInto(image, primary + 1)
    image[primary + 6] = 1
    data.putShort(primary + 128, sector.toShort())
    val sfo = pspSfo("DISC_ID", "ULUS12345")
    fun entry(at: Int, block: Int, size: Int, folder: Boolean, name: String) {
        val encoded = name.toByteArray(Charsets.US_ASCII)
        image[at] = ((34 + encoded.size) and -2).toByte()
        data.putInt(at + 2, block)
        data.putInt(at + 10, size)
        image[at + 25] = if (folder) 2 else 0
        image[at + 32] = encoded.size.toByte()
        encoded.copyInto(image, at + 33)
    }
    entry(primary + 156, 20, sector, true, "\u0000")
    entry(20 * sector, 21, sector, true, "PSP_GAME")
    entry(21 * sector, 22, sfo.size, false, "PARAM.SFO;1")
    sfo.copyInto(image, 22 * sector)
    return image
}

private fun pspSfo(key: String, value: String): ByteArray {
    val keys = 36
    val values = (keys + key.length + 4) and -4
    val length = value.length + 1
    val capacity = (length + 3) and -4
    val data = ByteBuffer.allocate(values + capacity).order(LITTLE_ENDIAN)
    data.putInt(0, 0x46535000).putInt(4, 0x101).putInt(8, keys).putInt(12, values).putInt(16, 1)
        .putShort(22, 0x0204).putInt(24, length).putInt(28, capacity)
    key.toByteArray().copyInto(data.array(), keys)
    value.toByteArray().copyInto(data.array(), values)
    return data.array()
}
