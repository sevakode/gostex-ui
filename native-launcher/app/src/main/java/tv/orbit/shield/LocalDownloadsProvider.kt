package tv.orbit.shield

import android.content.Intent
import android.content.pm.PackageManager
import android.database.MatrixCursor
import android.os.Binder
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Locale

/** Internal queue destination. External readers need a grant for a single completed document. */
class LocalDownloadsProvider : DocumentsProvider() {
    companion object {
        const val AUTHORITY = LOCAL_DOWNLOAD_AUTHORITY
        const val ROOT_ID = LOCAL_DOWNLOAD_ROOT
        val treeUri get() = DocumentsContract.buildTreeDocumentUri(AUTHORITY, ROOT_ID)
    }

    private val files by lazy { LocalDownloadFiles(File(requireNotNull(context).filesDir, "local-downloads"), ROOT_ID) }
    private val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_FLAGS, Document.COLUMN_LAST_MODIFIED)

    override fun onCreate() = true
    override fun queryRoots(projection: Array<String>?) =
        MatrixCursor(projection ?: arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID), 0)

    private fun owner() = Binder.getCallingUid() == Process.myUid()
    private fun requireOwner() {
        if (!owner()) throw SecurityException("Local download management is private")
    }

    private fun checkReader(id: String) {
        if (owner()) return
        val app = requireNotNull(context)
        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
        if (app.checkCallingUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED &&
            app.checkCallingUriPermission(DocumentsContract.buildDocumentUri(AUTHORITY, id),
                Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Missing document grant")
        }
    }

    private fun readable(id: String): LocalDownloadFiles.Entry {
        checkReader(id)
        val entry = files.get(id)
        if (entry.directory || entry.partial) requireOwner()
        return entry
    }

    private inline fun <T> document(block: () -> T): T = try {
        block()
    } catch (error: IOException) {
        throw FileNotFoundException("Cannot access local download").apply { initCause(error) }
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        checkReader(documentId)
        return try { files.isChild(parentDocumentId, documentId) } catch (_: IOException) { false }
    }

    override fun queryDocument(documentId: String, projection: Array<String>?) = document {
        MatrixCursor(projection ?: columns, 1).apply { addEntry(readable(documentId)) }
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<String>?, sortOrder: String?) = document {
        requireOwner()
        val children = files.children(parentDocumentId)
        MatrixCursor(projection ?: columns, children.size).apply { children.forEach { addEntry(it) } }
    }

    private fun MatrixCursor.addEntry(entry: LocalDownloadFiles.Entry) {
        val file = entry.file
        val row = newRow()
        for (column in columnNames) row.add(when (column) {
            Document.COLUMN_DOCUMENT_ID -> entry.id
            Document.COLUMN_DISPLAY_NAME -> if (entry.id == ROOT_ID) requireNotNull(context).getString(R.string.local_downloads_title) else file.name
            Document.COLUMN_MIME_TYPE -> if (entry.directory) Document.MIME_TYPE_DIR
                else MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase(Locale.ROOT)) ?: "application/octet-stream"
            Document.COLUMN_SIZE -> if (entry.directory) null else file.length()
            Document.COLUMN_LAST_MODIFIED -> file.lastModified()
            Document.COLUMN_FLAGS -> when {
                !owner() -> 0
                entry.directory -> Document.FLAG_DIR_SUPPORTS_CREATE
                entry.partial -> Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_RENAME or Document.FLAG_SUPPORTS_DELETE
                else -> Document.FLAG_SUPPORTS_DELETE
            }
            else -> null
        })
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String) = document {
        requireOwner()
        files.create(parentDocumentId, displayName, mimeType == Document.MIME_TYPE_DIR)
    }

    override fun renameDocument(documentId: String, displayName: String) = document {
        requireOwner()
        files.finish(documentId, displayName)
    }

    override fun deleteDocument(documentId: String) = document {
        requireOwner()
        synchronized(files) {
            // The same name may be used for a later download. Revoke the exact tree URI
            // handed to an external player before allowing that name to be reused.
            val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
            requireNotNull(context).revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            files.delete(documentId)
        }
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor = document {
        signal?.throwIfCanceled()
        synchronized(files) {
            val entry = readable(documentId)
            if (entry.directory) throw FileNotFoundException("Directory")
            val flags = when {
                mode == "r" -> ParcelFileDescriptor.MODE_READ_ONLY
                mode == "rw" && owner() && entry.partial -> ParcelFileDescriptor.MODE_READ_WRITE
                else -> throw FileNotFoundException("Unsupported download mode")
            }
            ParcelFileDescriptor.open(entry.file, flags)
        }
    }
}
