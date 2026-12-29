package tv.orbit.shield

import android.content.Context
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract as Docs
import android.util.AtomicFile
import androidx.compose.runtime.*
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

internal data class ManagedCoverOptions(val folder: String = "", val automatic: Boolean = true,
    val choices: Map<String, CoverChoice> = emptyMap())
internal val LocalManagedCovers = staticCompositionLocalOf<Map<String, ManagedCover>> { emptyMap() }
internal val LocalCoverRenderRevision = compositionLocalOf { 0L }
internal val LocalManagedCoverOptions = staticCompositionLocalOf { ManagedCoverOptions() }

internal object ManagedCoverPreferences {
    private const val PREFIX = "covers."
    private fun prefs(context: Context) = context.getSharedPreferences("orbit", Context.MODE_PRIVATE)
    fun read(context: Context): ManagedCoverOptions {
        val p = prefs(context)
        val folder = p.readStringOrDefault(PREFIX + "folder", "").orEmpty().takeIf {
            it.length <= 4096 && (it.isEmpty() || runCatching { Docs.isTreeUri(Uri.parse(it)) }.getOrDefault(false))
        }.orEmpty()
        val choices = p.all.mapNotNull { (key, value) ->
            key.removePrefix(PREFIX + "choice.").takeIf { key.startsWith(PREFIX + "choice.") && it.isNotBlank() }
                ?.let { it to CoverChoice.read(value as? String) }
        }.toMap()
        return ManagedCoverOptions(folder, p.readBooleanOrDefault(PREFIX + "automatic", true), choices)
    }
    fun folder(context: Context, uri: String) { prefs(context).edit().putString(PREFIX + "folder", uri).apply() }
    fun automatic(context: Context, enabled: Boolean) { prefs(context).edit().putBoolean(PREFIX + "automatic", enabled).apply() }
    fun choice(context: Context, id: String, choice: CoverChoice) {
        prefs(context).edit().putString(PREFIX + "choice." + id, choice.id).apply()
    }
    fun affects(key: String?) = key == null || key.startsWith(PREFIX)
}

@Composable internal fun rememberManagedCoverOptions(): ManagedCoverOptions {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("orbit", Context.MODE_PRIVATE) }
    var options by remember(context) { mutableStateOf(ManagedCoverPreferences.read(context)) }
    DisposableEffect(context, prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (ManagedCoverPreferences.affects(key)) options = ManagedCoverPreferences.read(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        options = ManagedCoverPreferences.read(context)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return options
}

internal data class CoverSyncResult(val entries: Map<String, ManagedCover>, val applied: Int, val rejected: Int, val imagesWritten: Boolean)

/** Images are immutable and content-addressed, so decoded cards cannot show a stale overwrite.
 * A failed batch leaves both the prior index and its original images available. */
internal object ManagedCoverStore {
    class InvalidImage : IllegalArgumentException()
    class StorageFull : IllegalArgumentException()
    private const val MAX_IMAGE_BYTES = 10 * 1024 * 1024
    private const val MAX_TREE_CHILDREN = 4096
    private const val STORE_BUDGET = 128L * 1024 * 1024
    private val gate = CoverOperationGate()
    private var lastImport = ""
    private var lastExport = ""
    private fun directory(context: Context) = File(context.filesDir, "covers").apply { mkdirs() }
    fun imageFile(context: Context, key: String): File? = managedCoverDigest(key)?.let { File(directory(context), "$it.image") }
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun index(context: Context) = AtomicFile(File(directory(context), "index.json"))
    fun read(context: Context): Map<String, ManagedCover> = runCatching {
        ManagedCoverManifest.decodeIndex(index(context).openRead().use { bounded(it, ManagedCoverManifest.MAX_BYTES).toString(Charsets.UTF_8) })
    }.getOrElse {
        runCatching { ManagedCoverManifest.decodeIndex(File(directory(context), "previous.json").readText()) }.getOrDefault(emptyMap())
    }
    private fun save(context: Context, entries: Map<String, ManagedCover>) {
        require(entries.size <= ManagedCoverManifest.MAX_ENTRIES)
        val bytes = ManagedCoverManifest.encodeIndex(entries).toByteArray()
        require(bytes.size <= ManagedCoverManifest.MAX_BYTES)
        val target = index(context)
        if (target.baseFile.exists()) {
            val previous = AtomicFile(File(directory(context), "previous.json"))
            val backup = previous.startWrite()
            try { backup.write(target.readFully()); previous.finishWrite(backup) }
            catch (e: Exception) { previous.failWrite(backup); throw e }
        }
        val stream = target.startWrite()
        try { stream.write(bytes); target.finishWrite(stream) }
        catch (e: Exception) { target.failWrite(stream); throw e }
    }
    private fun bounded(input: InputStream, max: Int): ByteArray {
        val bytes = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            require(bytes.size() + n <= max) { "File exceeds size limit" }
            bytes.write(buffer, 0, n)
        }
        return bytes.toByteArray()
    }
    private fun validateImage(bytes: ByteArray, expected: String?, wide: Boolean = false): String {
        require(bytes.isNotEmpty() && bytes.size <= MAX_IMAGE_BYTES)
        val sha = digest(bytes)
        require(expected == null || expected == sha) { "Image checksum mismatch" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outMimeType in setOf("image/png", "image/jpeg", "image/webp") &&
            bounds.outWidth in 32..8192 && bounds.outHeight in 32..8192 &&
            bounds.outWidth.toLong() * bounds.outHeight <= 33_554_432L) { "Unsupported or invalid image" }
        if (wide) require(kotlin.math.abs(bounds.outWidth.toFloat() / bounds.outHeight - TileLayout.aspectRatio) <= .04f) { "Wide cover does not match tile proportions" }
        var sample = 1
        while (bounds.outWidth.toLong() * bounds.outHeight / sample / sample > 2_097_152) sample *= 2
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw InvalidImage()
        bitmap.recycle()
        return sha
    }
    private fun putImage(context: Context, bytes: ByteArray, expected: String? = null): String =
        storeImage(context, bytes, validateImage(bytes, expected))

    // Call under the mutation gate so the budget check and write are serialized together.
    private fun storeImage(context: Context, bytes: ByteArray, sha: String, onWritten: () -> Unit = {}): String {
        val key = managedCoverKey(sha)
        val file = imageFile(context, key)!!
        if (!file.exists() || file.length() != bytes.size.toLong() ||
            runCatching { digest(file.readBytes()) != sha }.getOrDefault(true)) {
            val used = directory(context).listFiles().orEmpty().sumOf { it.length() }
            if (used - file.length() + bytes.size > STORE_BUDGET) throw StorageFull()
            val target = AtomicFile(file)
            val stream = target.startWrite()
            try { stream.write(bytes); target.finishWrite(stream); onWritten() }
            catch (e: Exception) { target.failWrite(stream); throw e }
        }
        return key
    }
    /** Stage only the selected images. Index and user choices remain untouched;
     * an interruption may leave reusable content-addressed files behind. */
    suspend fun stagePortable(context: Context, source: PortableContentTree, files: List<PortableRestoreCover>,
                              requiredKeys: Set<String>, onFile: (Int, Int) -> Unit = { _, _ -> }) = withContext(Dispatchers.IO) {
        val byDigest = files.associateBy { it.digest }
        require(byDigest.size == files.size && files.all { coverDigestValid(it.digest) && it.documentId.isNotBlank() && it.bytes in 1..MAX_IMAGE_BYTES.toLong() })
        val required = requiredKeys.map { managedCoverDigest(it) ?: error("Invalid cover key") }.toSortedSet()
        require(required.all { it in byDigest }) { "Missing portable cover" }
        gate.mutate {
            val scope = currentCoroutineContext()
            required.forEachIndexed { index, digest ->
                scope.ensureActive()
                val item = byDigest.getValue(digest)
                onFile(index, required.size)
                val output = java.io.ByteArrayOutputStream(item.bytes.toInt())
                source.openRead(item.documentId).use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        scope.ensureActive()
                        val count = input.read(buffer)
                        if (count == -1) break
                        require(count > 0 && count <= item.bytes - output.size()) { "Portable cover size changed" }
                        output.write(buffer, 0, count)
                    }
                }
                require(output.size().toLong() == item.bytes) { "Portable cover size changed" }
                scope.ensureActive()
                check(putImage(context, output.toByteArray(), expected = digest) == managedCoverKey(digest))
            }
        }
    }
    suspend fun importManual(context: Context, gameId: String, uri: Uri): Map<String, ManagedCover> {
        val bytes = context.contentResolver.openInputStream(uri)?.use {
            try { bounded(it, MAX_IMAGE_BYTES) } catch (_: IllegalArgumentException) { throw InvalidImage() }
        } ?: error("Image unavailable")
        currentCoroutineContext().ensureActive()
        return gate.mutate {
            val sha = try { validateImage(bytes, expected = null) }
                catch (_: IllegalArgumentException) { throw InvalidImage() }
            val key = storeImage(context, bytes, sha)
            val entries = read(context).toMutableMap()
            entries[gameId] = (entries[gameId] ?: ManagedCover()).copy(manual = key, sourceName = "", sourceUrl = "", author = "")
            currentCoroutineContext().ensureActive()
            save(context, entries)
            entries.toMap()
        }
    }
    /** A late automatic result must never replace a cover chosen by the owner. */
    suspend fun importTorrentAutomatic(context: Context, id: String, bytes: ByteArray, sourceName: String, sourceUrl: String): Map<String, ManagedCover> = gate.mutate {
        val target = index(context)
        val base = target.baseFile
        val exists = base.exists() || File(base.path + ".bak").exists() || File(base.path + ".new").exists()
        // Unlike a read-only display fallback, an automatic write must fail closed
        // if the index cannot be read; never replace damaged user data with an empty map.
        val entries = if (exists) ManagedCoverManifest.decodeIndex(target.openRead().use {
            bounded(it, ManagedCoverManifest.MAX_BYTES).toString(Charsets.UTF_8)
        }).toMutableMap() else mutableMapOf()
        val current = entries[id] ?: ManagedCover()
        if (current.manual.isEmpty() && current.original.isEmpty()) {
            currentCoroutineContext().ensureActive()
            entries[id] = current.copy(original = putImage(context, bytes), sourceName = sourceName.take(100), sourceUrl = sourceUrl.take(1000))
            save(context, entries)
        }
        entries.toMap()
    }
    suspend fun importOnline(context: Context, gameId: String, bytes: ByteArray, image: OnlineCoverImage): Map<String, ManagedCover> = gate.mutate {
        currentCoroutineContext().ensureActive()
        val key = putImage(context, bytes)
        val entries = read(context).toMutableMap()
        entries[gameId] = (entries[gameId] ?: ManagedCover()).copy(manual = key,
            sourceName = image.provider.label, sourceUrl = image.sourceUrl.take(1000), author = image.author.take(120))
        currentCoroutineContext().ensureActive()
        save(context, entries)
        entries.toMap()
    }
    private data class Document(val uri: Uri, val name: String, val mime: String)
    private class Tree(val context: Context, val root: Uri) {
        val resolver = context.contentResolver
        val rootDoc = Docs.buildDocumentUriUsingTree(root, Docs.getTreeDocumentId(root))
        fun children(parent: Uri): List<Document> {
            val query = Docs.buildChildDocumentsUriUsingTree(root, Docs.getDocumentId(parent))
            return resolver.query(query, arrayOf(Docs.Document.COLUMN_DOCUMENT_ID, Docs.Document.COLUMN_DISPLAY_NAME, Docs.Document.COLUMN_MIME_TYPE), null, null, null)?.use { cursor ->
                fun requireComplete() {
                    val extras = cursor.extras
                    check(!extras.getBoolean(Docs.EXTRA_LOADING) && extras.getString(Docs.EXTRA_ERROR) == null) {
                        context.getString(R.string.folder_unavailable)
                    }
                }
                requireComplete()
                val documents = buildList {
                    while (cursor.moveToNext()) {
                        check(size < MAX_TREE_CHILDREN) { "Folder contains too many files" }
                        add(Document(Docs.buildDocumentUriUsingTree(root, cursor.getString(0)), cursor.getString(1), cursor.getString(2)))
                    }
                }
                requireComplete()
                documents
            } ?: error("Folder unavailable")
        }
        fun find(path: String, namedChildren: (Uri, String) -> List<Document> = { parent, name ->
            children(parent).filter { it.name == name }
        }): Uri? {
            require(ManagedCoverManifest.imagePath(path) || path in setOf("updates.json", "library.json"))
            var parent = rootDoc
            val parts = path.split('/')
            parts.forEachIndexed { i, name ->
                val matches = namedChildren(parent, name)
                require(matches.size <= 1) { "Ambiguous file name" }
                val item = matches.firstOrNull() ?: return null
                require(i == parts.lastIndex || item.mime == Docs.Document.MIME_TYPE_DIR)
                parent = item.uri
            }
            return parent
        }
        // Keep only the root and most recently visited folder for one read-only import.
        fun importReader(): (String, Int) -> ByteArray? {
            val rootListing by lazy { children(rootDoc).groupBy(Document::name) }
            var lastFolder: Pair<Uri, Map<String, List<Document>>>? = null
            fun namedChildren(parent: Uri, name: String): List<Document> {
                if (parent == rootDoc) return rootListing[name].orEmpty()
                if (lastFolder?.first != parent) {
                    lastFolder = null
                    lastFolder = parent to children(parent).groupBy(Document::name)
                }
                return lastFolder?.second?.get(name).orEmpty()
            }
            return { path, max ->
                find(path, ::namedChildren)?.let { resolver.openInputStream(it)?.use { stream -> bounded(stream, max) } }
            }
        }
        suspend fun folder(name: String): Uri {
            val before = children(rootDoc)
            currentCoroutineContext().ensureActive()
            val matches = before.filter { it.name == name }
            if (matches.isEmpty()) return createUnique(rootDoc, name, Docs.Document.MIME_TYPE_DIR, before)
            val folder = matches.singleOrNull()
            require(folder?.mime == Docs.Document.MIME_TYPE_DIR) { "Ambiguous export folder" }
            return folder.uri
        }
        private fun createUnique(parent: Uri, name: String, mime: String, before: List<Document>): Uri {
            check(before.size < MAX_TREE_CHILDREN) { "Folder contains too many files" }
            val uri = Docs.createDocument(resolver, parent, mime, name) ?: error("Cannot create export document")
            check(before.none { it.uri == uri }) { "Provider reused an existing export document" }
            val created = children(parent).singleOrNull { it.name == name || it.uri == uri }
            check(created?.name == name && created.uri == uri &&
                (created.mime == Docs.Document.MIME_TYPE_DIR) == (mime == Docs.Document.MIME_TYPE_DIR)) {
                "Provider did not create the requested export document"
            }
            return uri
        }
        private fun hasExportBytes(uri: Uri, bytes: ByteArray): Boolean =
            resolver.openInputStream(uri)?.use { stream ->
                val buffer = ByteArray(8192)
                var offset = 0
                while (offset < bytes.size) {
                    val size = stream.read(buffer, 0, minOf(buffer.size, bytes.size - offset))
                    if (size <= 0) return@use false
                    for (index in 0 until size) if (buffer[index] != bytes[offset + index]) return@use false
                    offset += size
                }
                stream.read() == -1
            } ?: false

        suspend fun ensureExportImage(parent: Uri, existing: Map<String, List<Document>>, hash: String, ext: String, bytes: ByteArray): String {
            for (suffix in 0..MAX_TREE_CHILDREN) {
                currentCoroutineContext().ensureActive()
                val name = if (suffix == 0) "$hash.$ext" else "$hash-$suffix.$ext"
                val listed = existing[name].orEmpty()
                val before = if (listed.isEmpty()) children(parent) else null
                val matches = before?.filter { it.name == name } ?: listed
                if (matches.isEmpty() && before != null) {
                    currentCoroutineContext().ensureActive()
                    val mime = if (ext == "jpg") "image/jpeg" else "image/$ext"
                    val uri = createUnique(parent, name, mime, before)
                    currentCoroutineContext().ensureActive()
                    writeBytes(uri, bytes)
                    check(hasExportBytes(uri, bytes)) { "Export image write was incomplete" }
                    return name
                }
                val document = matches.singleOrNull() ?: continue
                if (document.mime != Docs.Document.MIME_TYPE_DIR && hasExportBytes(document.uri, bytes)) return name
            }
            error("No unambiguous export image name available")
        }
        suspend fun writeManifest(bytes: ByteArray) {
            val name = "library.json"
            val before = children(rootDoc)
            currentCoroutineContext().ensureActive()
            val matches = before.filter { it.name == name }
            require(matches.size <= 1 && matches.none { it.mime == Docs.Document.MIME_TYPE_DIR }) {
                context.getString(R.string.folder_unavailable)
            }
            val uri = matches.singleOrNull()?.uri ?: createUnique(rootDoc, name, "application/json", before)
            currentCoroutineContext().ensureActive()
            writeBytes(uri, bytes)
            check(hasExportBytes(uri, bytes)) { context.getString(R.string.folder_unavailable) }
        }
        private fun writeBytes(uri: Uri, bytes: ByteArray) {
            resolver.openOutputStream(uri, "wt")?.use { it.write(bytes) } ?: error("Cannot write file")
        }
    }
    suspend fun images(context: Context, folder: String): List<Pair<String, Uri>> {
        val tree = Tree(context, Uri.parse(folder))
        val found = mutableListOf<Pair<String, Uri>>()
        var visited = 0
        suspend fun walk(parent: Uri, prefix: String, depth: Int) {
            for (child in tree.children(parent)) {
                currentCoroutineContext().ensureActive()
                check(++visited <= 4096) { "Folder contains too many files" }
                val path = prefix + child.name
                if (child.mime == Docs.Document.MIME_TYPE_DIR && depth < 3 && child.name !in setOf(".", ".."))
                    walk(child.uri, "$path/", depth + 1)
                else if (child.mime != Docs.Document.MIME_TYPE_DIR && ManagedCoverManifest.imagePath(path)) {
                    check(found.size < ManagedCoverManifest.MAX_ENTRIES) { "Folder contains too many images" }
                    found += path to child.uri
                }
            }
        }
        walk(tree.rootDoc, "", 0)
        return found.sortedWith(compareBy<Pair<String, Uri>> { !it.first.startsWith("incoming/") }.thenBy { it.first })
    }
    private data class PreparedUpdate(val gameId: String, val original: String?, val wide: String?)

    suspend fun sync(context: Context, games: List<Game>, folder: String, importUpdates: Boolean, forceExport: Boolean = false): CoverSyncResult = gate.synchronize {
        currentCoroutineContext().ensureActive()
        val tree = Tree(context, Uri.parse(folder))
        var applied = 0
        var rejected = 0
        var imagesWritten = false
        if (importUpdates) {
            val readShared = tree.importReader()
            val bytes = readShared("updates.json", ManagedCoverManifest.MAX_BYTES)
            currentCoroutineContext().ensureActive()
            if (bytes != null) {
                val fingerprint = digest(bytes) + games.map { it.id }.sorted().joinToString("|") + folder
                if (fingerprint != lastImport) {
                    val updates = try { ManagedCoverManifest.parse(bytes.toString(Charsets.UTF_8)) }
                    catch (_: Exception) { rejected++; emptyList() }
                    val ids = games.filterNot { it.demo }.map { it.id }.toSet()
                    val prepared = mutableListOf<PreparedUpdate>()
                    for (update in updates) {
                        currentCoroutineContext().ensureActive()
                        if (update.gameId !in ids) { rejected++; continue }
                        try {
                            suspend fun load(path: String, sha: String, wide: Boolean = false): String? = path.takeIf { it.isNotEmpty() }?.let {
                                val image = readShared(it, MAX_IMAGE_BYTES) ?: error("Image missing")
                                currentCoroutineContext().ensureActive()
                                val validatedSha = validateImage(image, sha, wide)
                                gate.mutate {
                                    currentCoroutineContext().ensureActive()
                                    storeImage(context, image, validatedSha) { imagesWritten = true }
                                }
                            }
                            prepared += PreparedUpdate(update.gameId, load(update.original, update.originalSha256),
                                load(update.wide, update.wideSha256, wide = true))
                        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (_: Exception) { rejected++ }
                    }
                    // Merge into the latest index so a manual choice made during slow
                    // shared-folder IO cannot be overwritten by an older snapshot.
                    gate.mutate {
                        val current = read(context)
                        val next = current.toMutableMap()
                        prepared.forEach { update ->
                            val old = next[update.gameId] ?: ManagedCover()
                            val updated = mergeSharedCover(old, update.original, update.wide)
                            if (updated != old) { next[update.gameId] = updated; applied++ }
                        }
                        currentCoroutineContext().ensureActive()
                        if (next != current) save(context, next)
                    }
                    // Invalid/missing image entries can be retried after their files become ready.
                    if (rejected == 0) lastImport = fingerprint
                }
            }
        }
        // Read after the import attempt so export sees manual edits made during provider IO.
        val entries = gate.mutate { read(context) }
        export(context, tree, games, entries, forceExport)
        CoverSyncResult(entries, applied, rejected, imagesWritten)
    }
    private suspend fun export(context: Context, tree: Tree, games: List<Game>, entries: Map<String, ManagedCover>, force: Boolean) {
        val options = ManagedCoverPreferences.read(context)
        val fingerprint = digest(("cover-export-v2|" + tree.root.toString() + games.filterNot { it.demo }.joinToString { "${it.id}|${it.title}|${it.platform}|${it.cover}|${it.scene}" } +
            ManagedCoverManifest.encodeIndex(entries) + options.choices.toSortedMap()).toByteArray())
        val cache = File(context.cacheDir, "cover-export-fingerprint")
        if (!force && (fingerprint == lastExport || runCatching { cache.readText().take(128) == fingerprint }.getOrDefault(false)) && tree.find("library.json") != null) return
        // Invalidate both success records before any operation can change the shared output.
        lastExport = ""
        check(!cache.exists() || cache.delete()) { context.getString(R.string.folder_unavailable) }
        currentCoroutineContext().ensureActive()
        val originals = tree.folder("originals")
        val existing = tree.children(originals).groupBy(Document::name)
        val exportedNames = mutableMapOf<String, String>()
        val rows = JSONArray()
        for (game in games.filterNot { it.demo }) {
            currentCoroutineContext().ensureActive()
            val base = game.cover.ifEmpty { game.scene }
            val entry = entries[game.id]
            val choice = options.choices[game.id] ?: CoverChoice.AUTO
            val selected = selectManagedCover(base, entry, choice)
            suspend fun exportImage(path: String): String? {
                if (path.isEmpty()) return null
                val bytes = runCatching {
                    val file = imageFile(context, path)
                    if (file != null) file.inputStream().use { bounded(it, MAX_IMAGE_BYTES) }
                    else context.assets.open(path).use { bounded(it, MAX_IMAGE_BYTES) }
                }.getOrNull() ?: return null
                val hash = digest(bytes)
                val ext = when {
                    bytes.size > 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() -> "png"
                    bytes.size > 12 && bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" -> "webp"
                    else -> "jpg"
                }
                val name = exportedNames.getOrPut("$hash.$ext") { tree.ensureExportImage(originals, existing, hash, ext, bytes) }
                return "originals/$name"
            }
            val original = exportImage(base)
            val current = if (selected.original == base) original else exportImage(selected.original)
            val bundledWide = if (selected.original == base && choice != CoverChoice.ORIGINAL)
                CoverExtensions.find(context, base)?.image else null
            val wide = exportImage(selected.wide.ifEmpty { bundledWide.orEmpty() })
            val row = JSONObject().put("id", game.id).put("title", game.title).put("platform", game.platform)
                .put("choice", choice.id)
                .put("source", when {
                    choice == CoverChoice.MANUAL && !entry?.manual.isNullOrEmpty() -> "manual"
                    choice == CoverChoice.ORIGINAL -> "bundled-original"
                    !entry?.original.isNullOrEmpty() || !entry?.wide.isNullOrEmpty() -> "shared-folder"
                    else -> "bundled"
                })
                .put("original", original ?: JSONObject.NULL)
                .put("current", current ?: JSONObject.NULL).put("wide", wide ?: JSONObject.NULL)
                .put("needsCover", current == null).put("hasWideCover", wide != null)
                .put("manualOverride", choice == CoverChoice.MANUAL && !entry?.manual.isNullOrEmpty())
                .put("selectedCredit", if (choice == CoverChoice.MANUAL && !entry?.sourceName.isNullOrEmpty()) JSONObject()
                    .put("source",entry.sourceName).put("url",entry.sourceUrl).put("author",entry.author) else JSONObject.NULL)
            rows.put(row)
        }
        val payload = JSONObject().put("version", 1).put("tileAspectRatio", TileLayout.aspectRatio.toDouble())
            .put("games", rows).toString(2).toByteArray()
        currentCoroutineContext().ensureActive()
        tree.writeManifest(payload)
        lastExport = fingerprint
        runCatching { cache.writeText(fingerprint) }
    }
}
