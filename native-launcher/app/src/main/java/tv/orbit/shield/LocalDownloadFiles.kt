package tv.orbit.shield

import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.TreeSet

/** Private to the provider. Only this instance creates or changes entries in the directory. */
internal class LocalDownloadFiles(private val root: File, private val rootId: String) {
    data class Entry(val id: String, val file: File, val directory: Boolean, val partial: Boolean)

    private val partialName = Regex("\\.gostex-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.partial")

    private fun valid(test: Boolean) {
        if (!test) throw FileNotFoundException("Invalid local download document")
    }

    private fun checkName(name: String) {
        valid(name.isNotBlank() && name != "." && name != ".." &&
            name.none { it == '/' || it == '\\' || it.isISOControl() } &&
            name.toByteArray().size <= 255 && name.toByteArray().decodeToString() == name)
    }

    private fun inspect(id: String, file: File): Entry {
        val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        valid(attrs.isDirectory || attrs.isRegularFile)
        return Entry(id, file, attrs.isDirectory, !attrs.isDirectory && partialName.matches(file.name))
    }

    @Synchronized fun get(id: String): Entry {
        valid(id.length <= 4096 && (id == rootId || id.startsWith("$rootId/")))
        if (!root.exists()) valid(root.mkdir())
        var current = inspect(rootId, root)
        valid(current.directory)
        if (id == rootId) return current
        for (name in id.substring(rootId.length + 1).split('/')) {
            checkName(name)
            valid(current.directory)
            current = inspect(current.id + "/" + name, File(current.file, name))
        }
        return current
    }

    @Synchronized fun children(id: String): List<Entry> {
        val parent = get(id)
        valid(parent.directory)
        val files = parent.file.listFiles() ?: throw FileNotFoundException("Cannot list local downloads")
        val names = TreeSet(String.CASE_INSENSITIVE_ORDER)
        return files.map { file ->
            checkName(file.name)
            valid(names.add(file.name))
            inspect("$id/${file.name}", file)
        }
    }

    @Synchronized fun isChild(parent: String, child: String): Boolean =
        child.startsWith("$parent/") && get(parent).directory && get(child).id == child

    private fun destination(parent: String, name: String): File {
        checkName(name)
        valid(parent.length + 1 + name.length <= 4096)
        valid(children(parent).none { it.file.name.equals(name, ignoreCase = true) })
        return File(get(parent).file, name)
    }

    @Synchronized fun create(parent: String, name: String, directory: Boolean): String {
        valid(directory != partialName.matches(name))
        val target = destination(parent, name)
        valid(if (directory) target.mkdir() else target.createNewFile())
        return "$parent/$name"
    }

    @Synchronized fun finish(id: String, name: String): String {
        val source = get(id)
        valid(source.partial && !partialName.matches(name))
        val parent = id.substringBeforeLast('/')
        val target = destination(parent, name)
        Files.move(source.file.toPath(), target.toPath())
        return "$parent/$name"
    }

    @Synchronized fun delete(id: String) {
        val entry = get(id)
        valid(!entry.directory && entry.file.delete())
    }
}
