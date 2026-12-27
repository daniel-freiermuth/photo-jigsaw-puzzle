package dev.daniel.jigsaw.source

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME
import android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID
import android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED
import android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE
import android.provider.DocumentsContract.Document.COLUMN_SIZE
import android.provider.DocumentsContract.Document.MIME_TYPE_DIR
import android.util.Log
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/**
 * Lists the pictures in a folder on the device, including its subfolders. The folder comes from the
 * system folder picker (Storage Access Framework), so the app needs no storage permission; files and
 * folders whose names start with `.` (Android's trash, thumbnail caches) are skipped.
 */
class LocalFolderSource(
    private val tree: DocumentTree,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ImageSource {

    override suspend fun listImages(): List<RemoteImage> = withContext(ioDispatcher) {
        val pending = ArrayDeque(listOf(tree.rootId))
        val images = mutableListOf<RemoteImage>()
        var visited = 0
        while (pending.isNotEmpty() && visited < MAX_FOLDERS) {
            visited++
            val id = pending.removeFirst()
            val children = try {
                tree.children(id)
            } catch (e: FileNotFoundException) {
                // A subfolder deleted since its parent was listed holds no pictures; the picked folder must exist.
                if (id == tree.rootId) throw e
                emptyList()
            }
            for (document in children) {
                when {
                    document.name.startsWith(".") -> Unit
                    document.isFolder -> pending.addLast(document.id)
                    document.mimeType.isPuzzleImage() -> images += image(document)
                }
            }
        }
        if (pending.isNotEmpty()) throw TooManyFoldersException(MAX_FOLDERS)
        images.sortedBy { it.name.lowercase() }
    }

    private fun image(document: Document): RemoteImage {
        // A file changed in place keeps its URI; its modification time and size tell the versions apart.
        val resource =
            DocumentResource(uri = tree.uri(document.id), revision = "${document.lastModified}:${document.size}")
        return RemoteImage(
            id = ImageId(document.id),
            name = document.name,
            thumbnail = resource,
            full = resource,
            takenAt = document.lastModified,
        )
    }

    private companion object {
        /** Like a share: walking more folders than this takes too long to be worth waiting for. */
        const val MAX_FOLDERS = 200
    }
}

/** One entry of a folder; [lastModified] in epoch milliseconds, absent fields null. */
data class Document(
    val id: String,
    val name: String,
    val mimeType: String,
    val isFolder: Boolean,
    val lastModified: Long? = null,
    val size: Long? = null,
)

/** A folder tree, addressed by document ids. Blocking. */
interface DocumentTree {
    val rootId: String

    /**
     * The folder's direct children; throws [FileNotFoundException] if the folder is gone while the tree's root is
     * still there, any other [IOException] if it can't be read.
     */
    fun children(documentId: String): List<Document>

    /** The `content://` URI a document's bytes are read from. */
    fun uri(documentId: String): String
}

/**
 * The document tree under [treeUri], read through the [resolver]. Throws [IllegalArgumentException]
 * if [treeUri] isn't a tree URI.
 */
class ResolverDocumentTree(private val resolver: ContentResolver, treeUri: String) : DocumentTree {
    private val tree = treeUri.toUri()
    override val rootId: String = DocumentsContract.getTreeDocumentId(tree)

    override fun children(documentId: String): List<Document> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, documentId)
        val cursor = queryFolder(documentId, isRoot = documentId == rootId, rootReadable = {
            resolver.treeRootReadable(tree)
        }) { resolver.query(children, COLUMNS, null, null, null) }
        return documents(cursor)
    }

    override fun uri(documentId: String): String =
        DocumentsContract.buildDocumentUriUsingTree(tree, documentId).toString()

    internal companion object {
        private const val TAG = "ResolverDocumentTree"

        /**
         * The documents in a children [cursor] queried with [COLUMNS], which is closed. Moving the cursor can call the
         * provider again; whatever it throws then means [FolderUnavailableException], never a missing folder, because
         * the provider already found the folder.
         */
        @Suppress("TooGenericExceptionCaught") // Whatever a provider throws, callers only handle IOException.
        fun documents(cursor: Cursor): List<Document> = try {
            cursor.use(::rows)
        } catch (e: RuntimeException) {
            throw FolderUnavailableException(e)
        }

        /**
         * Providers are third-party code: a row without a document id can't be addressed, so it is skipped rather than
         * failing the whole folder.
         */
        private fun rows(cursor: Cursor): List<Document> = buildList {
            while (cursor.moveToNext()) {
                val id = cursor.getString(ID)
                if (id == null) {
                    Log.w(TAG, "Skipping a document without an id at row ${cursor.position}")
                    continue
                }
                val mimeType = cursor.getString(MIME_TYPE).orEmpty()
                add(
                    Document(
                        id = id,
                        name = cursor.getString(NAME).orEmpty(),
                        mimeType = mimeType,
                        isFolder = mimeType == MIME_TYPE_DIR,
                        lastModified = number(cursor, LAST_MODIFIED),
                        size = number(cursor, SIZE),
                    ),
                )
            }
        }

        /**
         * The number in the current row's [column]; null if it is absent or the provider put something else there.
         * Checks the type because getLong on a provider's cursor reads any text as a number ("abc" as 0, "2024-05-01"
         * as 2024) and throws on a blob.
         */
        private fun number(cursor: Cursor, column: Int): Long? {
            val number = when (cursor.getType(column)) {
                Cursor.FIELD_TYPE_NULL -> return null
                Cursor.FIELD_TYPE_INTEGER, Cursor.FIELD_TYPE_FLOAT -> cursor.getLong(column)
                Cursor.FIELD_TYPE_STRING -> cursor.getString(column)?.toLongOrNull()
                else -> null
            }
            if (number == null) Log.w(TAG, "Ignoring ${COLUMNS[column]} at row ${cursor.position}: not a number")
            return number
        }

        private val COLUMNS = arrayOf(
            COLUMN_DOCUMENT_ID,
            COLUMN_DISPLAY_NAME,
            COLUMN_MIME_TYPE,
            COLUMN_LAST_MODIFIED,
            COLUMN_SIZE,
        )
        private const val ID = 0
        private const val NAME = 1
        private const val MIME_TYPE = 2
        private const val LAST_MODIFIED = 3
        private const val SIZE = 4
    }
}

/**
 * The children cursor [query] gives for the folder [documentId]. A subfolder that is gone shows up as no cursor, or
 * on ExternalStorageProvider as an IllegalArgumentException from its isChildDocument check, the same way a missing
 * tree does, so [rootReadable] tells the missing subfolder ([FileNotFoundException]) apart from the missing tree
 * ([FolderUnavailableException]). A lost grant (SecurityException) means the folder is unavailable, and so does any
 * other exception: providers are third-party code, and binder re-throws what they throw in this process.
 */
@Suppress("TooGenericExceptionCaught") // Whatever a provider throws, callers only handle IOException.
internal fun <T : Any> queryFolder(
    documentId: String,
    isRoot: Boolean,
    rootReadable: () -> Boolean,
    query: () -> T?,
): T = try {
    query()
} catch (e: IllegalArgumentException) {
    if (!isRoot && rootReadable()) throw FileNotFoundException(documentId).apply { initCause(e) }
    throw FolderUnavailableException(e)
} catch (e: RuntimeException) {
    throw FolderUnavailableException(e)
}
    // DocumentsProvider.query returns no cursor when queryChildDocuments can't find the folder.
    ?: throw if (!isRoot && rootReadable()) FileNotFoundException(documentId) else FolderUnavailableException()

/** The folder is gone, or the app lost its access to it (e.g. the storage holding it was removed). */
class FolderUnavailableException(cause: Throwable? = null) : IOException("The folder can't be read", cause)

/** The document's bytes, from [uri]. */
internal fun readDocument(resolver: ContentResolver, uri: String): ByteArray =
    readDocument(uri, folderReadable = { resolver.treeRootReadable(uri.toUri()) }) {
        resolver.openInputStream(uri.toUri())
    }

/**
 * The bytes [open] gives for [uri]. On a tree URI, ExternalStorageProvider reports a document it can't resolve
 * with an IllegalArgumentException (its isChildDocument check fails), whether the document, the picked folder or
 * the storage holding it is gone, so [folderReadable] tells the missing file apart from the missing folder.
 * A lost grant (SecurityException) means the folder is unavailable. Any other exception a provider throws is a
 * failed read of this one file if the folder is still readable.
 */
@Suppress("TooGenericExceptionCaught") // Whatever a provider throws, callers only handle IOException.
internal fun readDocument(uri: String, folderReadable: () -> Boolean, open: () -> InputStream?): ByteArray = try {
    open()?.use { it.readBytes() }
} catch (e: SecurityException) {
    throw FolderUnavailableException(e)
} catch (e: IllegalArgumentException) {
    if (!folderReadable()) throw FolderUnavailableException(e)
    throw FileNotFoundException(uri).apply { initCause(e) }
} catch (e: RuntimeException) {
    if (!folderReadable()) throw FolderUnavailableException(e)
    throw IOException("The file can't be read", e)
} ?: throw FileNotFoundException(uri)

/**
 * Whether the root of the tree [uri] (a tree URI or a document URI under one) belongs to still resolves. A
 * provider returns no cursor for a root document that is gone (DocumentsProvider.query swallows queryDocument's
 * FileNotFoundException); one that throws anything can't be read either.
 */
@Suppress("TooGenericExceptionCaught") // Whatever a provider throws, callers only handle IOException.
internal fun ContentResolver.treeRootReadable(uri: Uri): Boolean = try {
    val root = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
    query(root, arrayOf(COLUMN_DOCUMENT_ID), null, null, null)?.use { it.moveToFirst() } == true
} catch (_: RuntimeException) {
    false
}

/**
 * A MIME type the puzzle can decode on API [sdkInt]: the raster formats BitmapFactory reads (no TIFF, PSD or SVG).
 * HEIF decodes from Android 9 and AVIF from Android 12.
 */
internal fun String.isPuzzleImage(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
    when (substringBefore(';').trim().lowercase()) {
        in decodableImageTypes -> true
        "image/heic", "image/heif" -> sdkInt >= Build.VERSION_CODES.P
        "image/avif" -> sdkInt >= Build.VERSION_CODES.S
        else -> false
    }

private val decodableImageTypes = setOf(
    "image/jpeg", "image/jpg", "image/pjpeg", "image/png", "image/gif", "image/webp",
    "image/bmp", "image/x-ms-bmp", "image/vnd.wap.wbmp", "image/x-icon", "image/vnd.microsoft.icon",
    "image/x-adobe-dng", "image/x-canon-cr2", "image/x-fuji-raf", "image/x-nikon-nef", "image/x-nikon-nrw",
    "image/x-olympus-orf", "image/x-panasonic-rw2", "image/x-pentax-pef", "image/x-samsung-srw", "image/x-sony-arw",
)

/** The folder's path for display, e.g. `primary:DCIM/Camera`; [treeUri] as given if it isn't a tree URI. */
fun folderPath(treeUri: String): String = try {
    DocumentsContract.getTreeDocumentId(treeUri.toUri())
} catch (_: IllegalArgumentException) {
    treeUri
}
