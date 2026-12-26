package com.gernalix.common.backup

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import java.io.File
import java.io.InputStream

internal interface ExportFile {
    val identity: String
    val name: String?
    fun delete(): Boolean
}

internal interface ExportPublisher {
    fun create(name: String): ExportFile
    fun open(identity: String): ExportFile?
    fun rename(source: ExportFile, newName: String): ExportFile
    fun writeFrom(source: File, target: ExportFile)
    fun openRead(source: ExportFile): InputStream
}

internal class DocumentFileExportPublisher(private val context: Context, private val treeUri: Uri) : ExportPublisher {
    private val resolver = context.contentResolver
    private val rootDocumentId = DocumentsContract.getTreeDocumentId(treeUri)
    private val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocumentId)
    private val metadataColumns = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
    )

    private fun queryDocument(uri: Uri): DocumentExportFile? {
        repeat(2) { attempt ->
            resolver.query(uri, metadataColumns, null, null, null).use { cursor ->
                if (cursor != null && cursor.moveToFirst()) {
                    val id = cursor.getString(0)
                    val name = if (cursor.isNull(1)) null else cursor.getString(1)
                    return DocumentExportFile(uri, id, name)
                }
            }
            if (attempt == 0) SystemClock.sleep(50)
        }
        return null
    }

    override fun create(name: String): ExportFile {
        val uri = requireNotNull(
            DocumentsContract.createDocument(resolver, rootUri, "application/octet-stream", name)
        ) { "Provider returned no URI for $name" }
        return requireNotNull(queryDocument(uri)) { "Provider returned an unreadable URI for $name" }
    }

    override fun open(identity: String): ExportFile? {
        val uri = Uri.parse(identity)
        val storedRoot = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        if (uri.authority != treeUri.authority || storedRoot != rootDocumentId) return null
        return queryDocument(uri)
    }

    override fun rename(source: ExportFile, newName: String): ExportFile {
        val file = source as DocumentExportFile
        val renamedUri = requireNotNull(
            DocumentsContract.renameDocument(resolver, file.uri, newName)
        ) { "Provider could not rename ${file.name} to $newName" }
        val renamed = requireNotNull(queryDocument(renamedUri)) {
            "Provider returned an unreadable URI after renaming to $newName"
        }
        require(renamed.name == newName) {
            "Provider renamed ${file.name} to ${renamed.name} instead of $newName"
        }
        return renamed
    }

    override fun writeFrom(source: File, target: ExportFile) {
        val file = target as DocumentExportFile
        resolver.openOutputStream(file.uri, "wt").use { out ->
            source.inputStream().use { it.copyTo(requireNotNull(out)) }
        }
    }
    override fun openRead(source: ExportFile): InputStream {
        val file = source as DocumentExportFile
        return requireNotNull(resolver.openInputStream(file.uri)) { "Provider returned no backup stream" }
    }
    private inner class DocumentExportFile(
        val uri: Uri,
        @Suppress("unused") val documentId: String,
        override val name: String?,
    ) : ExportFile {
        override val identity: String get() = uri.toString()
        override fun delete() = DocumentsContract.deleteDocument(resolver, uri)
    }
}
