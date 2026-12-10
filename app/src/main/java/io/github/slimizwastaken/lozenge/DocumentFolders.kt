package io.github.slimizwastaken.lozenge

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.util.UUID

object DocumentFolders {
    fun importShare(context: Context, uri: Uri): File {
        val destination = context.filesDir.resolve("shares").resolve(UUID.randomUUID().toString())
        check(destination.mkdirs())
        try {
            copyTree(context, uri, DocumentsContract.getTreeDocumentId(uri), destination)
            return destination
        } catch (error: Exception) {
            destination.deleteRecursively()
            throw error
        }
    }

    private fun copyTree(context: Context, tree: Uri, documentId: String, directory: File) {
        val resolver = context.contentResolver
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, documentId)
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE)
        val cursor = checkNotNull(resolver.query(children, columns, null, null, null)) { "Cannot read folder" }
        cursor.use {
            while (it.moveToNext()) {
                val childId = it.getString(0)
                val name = it.getString(1)
                val mime = it.getString(2)
                require(!name.isNullOrBlank() && name != "." && name != ".." && '/' !in name && '\\' !in name) { "Invalid file name in shared folder" }
                val target = File(directory, name)
                check(!target.exists()) { "Duplicate file name in shared folder" }
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    check(target.mkdir())
                    copyTree(context, tree, childId, target)
                } else {
                    val child = DocumentsContract.buildDocumentUriUsingTree(tree, childId)
                    checkNotNull(resolver.openInputStream(child)).use { input -> target.outputStream().use { output -> input.copyTo(output) } }
                }
            }
        }
    }

    fun exportDownload(context: Context, tree: Uri, source: File, downloadRoot: File) {
        require(source.isFile) { "Downloaded file is unavailable" }
        val relative = source.canonicalFile.relativeTo(downloadRoot.canonicalFile)
        require(!relative.isAbsolute && relative.toPath().none { it.toString() == ".." }) { "Download is outside app storage" }
        val resolver = context.contentResolver
        var parentId = DocumentsContract.getTreeDocumentId(tree)
        for (name in relative.parentFile?.toPath()?.map { it.toString() }.orEmpty()) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
            val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE)
            val existing = checkNotNull(resolver.query(children, columns, null, null, null)) { "Cannot read download folder" }.use { cursor ->
                var id: String? = null
                while (cursor.moveToNext()) {
                    if (cursor.getString(1) == name && cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        id = cursor.getString(0)
                        break
                    }
                }
                id
            }
            parentId = existing ?: DocumentsContract.getDocumentId(checkNotNull(DocumentsContract.createDocument(
                resolver, DocumentsContract.buildDocumentUriUsingTree(tree, parentId), DocumentsContract.Document.MIME_TYPE_DIR, name
            )) { "Cannot create download folder" })
        }
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, parentId)
        val target = checkNotNull(DocumentsContract.createDocument(resolver, parent, "application/octet-stream", source.name)) { "Cannot create file in download folder" }
        try {
            checkNotNull(resolver.openOutputStream(target, "w")).use { output -> source.inputStream().use { input -> input.copyTo(output) } }
        } catch (error: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, target) }
            throw error
        }
    }
}
