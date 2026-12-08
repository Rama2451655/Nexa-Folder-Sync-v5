package com.triovision.foldersync

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document

/**
 * Fast directory access. One ContentResolver query returns every child with its name, type and
 * size (DocumentFile.listFiles() does a separate query per property, which is very slow).
 */
object LocalFs {

    class Entry(val docId: String, val name: String, val isDir: Boolean, val size: Long, val modified: Long)

    private val COLUMNS = arrayOf(
        Document.COLUMN_DOCUMENT_ID,
        Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE,
        Document.COLUMN_LAST_MODIFIED
    )

    fun list(resolver: ContentResolver, tree: Uri, parentDocId: String): List<Entry> {
        val out = ArrayList<Entry>()
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocId)
        try {
            resolver.query(children, COLUMNS, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2)
                    val size = if (c.isNull(3)) 0L else c.getLong(3)
                    val modified = if (c.isNull(4)) 0L else c.getLong(4)
                    out.add(Entry(id, name, mime == Document.MIME_TYPE_DIR, size, modified))
                }
            }
        } catch (e: Exception) {
            throw java.io.IOException("Cannot read folder (permission lost?): ${e.message}")
        }
        return out
    }

    /** Same as [list] but returns null instead of throwing (used by the picker UI). */
    fun listOrEmpty(resolver: ContentResolver, tree: Uri, parentDocId: String): List<Entry> =
        try { list(resolver, tree, parentDocId) } catch (_: Exception) { emptyList() }

    fun docUri(tree: Uri, docId: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, docId)

    fun rootDocId(tree: Uri): String = DocumentsContract.getTreeDocumentId(tree)

    fun displayName(resolver: ContentResolver, tree: Uri, docId: String): String {
        try {
            resolver.query(docUri(tree, docId), arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getString(0)
                    if (!n.isNullOrEmpty()) return n
                }
            }
        } catch (_: Exception) {
        }
        return docId.substringAfterLast('/').substringAfterLast(':').ifEmpty { "Folder" }
    }
}
