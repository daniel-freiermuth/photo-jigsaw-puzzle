package dev.daniel.jigsaw.source

import android.database.Cursor
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.lang.reflect.Proxy

class LocalFolderSourceTest {

    /**
     * Folders by document id; a document's URI is `content://t/<id>`. Listing a folder in [gone] fails as missing,
     * one in [unavailable] as unreadable (revoked grant, removed storage).
     */
    private class FakeTree(
        private val folders: Map<String, List<Document>>,
        private val gone: Set<String> = emptySet(),
        private val unavailable: Set<String> = emptySet(),
    ) : DocumentTree {
        val listed = mutableListOf<String>()
        override val rootId = "root"

        override fun children(documentId: String): List<Document> {
            listed += documentId
            if (documentId in gone) throw java.io.FileNotFoundException(documentId)
            if (documentId in unavailable) throw FolderUnavailableException(SecurityException("Permission Denial"))
            return folders.getValue(documentId)
        }

        override fun uri(documentId: String) = "content://t/$documentId"
    }

    private fun folder(id: String) = Document(id, id.substringAfterLast('/'), "vnd.android.document/directory", true)

    private fun file(id: String, mimeType: String, lastModified: Long? = 1, size: Long? = 2) =
        Document(id, id.substringAfterLast('/'), mimeType, false, lastModified, size)

    private fun TestScope.list(tree: DocumentTree) =
        LocalFolderSource(tree, StandardTestDispatcher(testScheduler))

    @Test
    fun `pictures in the folder and its subfolders are listed by name, other files and hidden entries skipped`() =
        runTest {
            val tree = FakeTree(
                mapOf(
                    "root" to listOf(
                        file("root/b.JPG", "image/jpeg", lastModified = 300, size = 7),
                        file("root/notes.txt", "text/plain"),
                        file("root/logo.svg", "image/svg+xml"),
                        file("root/scan.tif", "image/tiff"),
                        file("root/layers.psd", "image/vnd.adobe.photoshop"),
                        file("root/.trashed-1-x.jpg", "image/jpeg"),
                        folder("root/.thumbnails"),
                        folder("root/sub"),
                    ),
                    "root/sub" to listOf(
                        file("root/sub/A.png", "image/png; charset=binary", lastModified = null, size = null),
                        folder("root/sub/deep"),
                    ),
                    "root/sub/deep" to listOf(file("root/sub/deep/c.webp", "image/webp")),
                ),
            )
            val images = list(tree).listImages()
            assertEquals(listOf("A.png", "b.JPG", "c.webp"), images.map { it.name })
            assertEquals(listOf("root", "root/sub", "root/sub/deep"), tree.listed)

            val b = images[1]
            assertEquals("root/b.JPG", b.id)
            assertEquals(300L, b.takenAt)
            assertEquals(DocumentResource("content://t/root/b.JPG", "300:7"), b.full)
            assertEquals(b.full, b.thumbnail)
            assertEquals(null, images[0].takenAt)
        }

    @Test
    fun `a picture changed in place gets a new revision`() = runTest {
        fun revision(lastModified: Long, size: Long) =
            list(FakeTree(mapOf("root" to listOf(file("root/a.jpg", "image/jpeg", lastModified, size)))))

        val before = revision(1, 100).listImages().single().full
        val edited = revision(2, 100).listImages().single().full
        val resized = revision(1, 101).listImages().single().full
        assertEquals(3, setOf(before.revision, edited.revision, resized.revision).size)
        assertEquals(before.location, edited.location)
    }

    @Test
    fun `a folder with more than 200 subfolders is refused rather than listed in part`() = runTest {
        val tree = folderChain(depth = 201)
        assertEquals(200, assertThrows<TooManyFoldersException> { list(tree).listImages() }.limit)
        assertEquals(200, tree.listed.size)
    }

    @Test
    fun `a folder with exactly 200 folders is listed in full`() = runTest {
        assertEquals(200, list(folderChain(depth = 200)).listImages().size)
    }

    @Test
    fun `a subfolder deleted while the folder is walked is skipped, the rest still listed`() = runTest {
        val tree = FakeTree(
            mapOf(
                "root" to listOf(folder("root/gone"), folder("root/sub"), file("root/a.jpg", "image/jpeg")),
                "root/sub" to listOf(file("root/sub/b.jpg", "image/jpeg")),
            ),
            gone = setOf("root/gone"),
        )
        assertEquals(listOf("a.jpg", "b.jpg"), list(tree).listImages().map { it.name })
    }

    @Test
    fun `a picked folder that is gone still fails the listing`() = runTest {
        val tree = FakeTree(emptyMap(), gone = setOf("root"))
        assertThrows<java.io.FileNotFoundException> { list(tree).listImages() }
    }

    @Test
    fun `a picked folder that can't be read fails the listing`() = runTest {
        val tree = FakeTree(emptyMap(), unavailable = setOf("root"))
        assertThrows<FolderUnavailableException> { list(tree).listImages() }
    }

    @Test
    fun `a subfolder that can't be read deep in the walk fails the listing rather than leaving it partial`() =
        runTest {
            val tree = FakeTree(
                mapOf(
                    "root" to listOf(file("root/a.jpg", "image/jpeg"), folder("root/sub")),
                    "root/sub" to listOf(file("root/sub/b.jpg", "image/jpeg"), folder("root/sub/deep")),
                ),
                unavailable = setOf("root/sub/deep"),
            )
            assertThrows<FolderUnavailableException> { list(tree).listImages() }
            assertEquals(listOf("root", "root/sub", "root/sub/deep"), tree.listed)
        }

    /** [depth] nested folders (the root included), each holding one picture and the next folder. */
    private fun folderChain(depth: Int): FakeTree {
        val ids = List(depth) { if (it == 0) "root" else "f$it" }
        return FakeTree(
            ids.mapIndexed { level, id ->
                id to listOfNotNull(
                    file("$id/p.jpg", "image/jpeg"),
                    ids.getOrNull(level + 1)?.let(::folder),
                )
            }.toMap(),
        )
    }
}

/** What Parcel.readException re-throws from a remote provider, besides the exceptions with a meaning of their own. */
private val providerFailures = listOf(
    IllegalStateException("not ready"),
    UnsupportedOperationException("Search not supported"),
    NullPointerException("provider bug"),
)

class ReadDocumentTest {

    /** ExternalStorageProvider's isChildDocument check on a tree URI fails this way when it can't resolve a file. */
    private val notAChild = IllegalArgumentException("Failed to determine if primary:a.jpg is child of primary:")

    @Test
    fun `a picture deleted since the listing is reported as a missing file, not an unreadable folder`() {
        val e = assertThrows<java.io.IOException> {
            readDocument("content://t/primary%3Aa.jpg", folderReadable = { true }) { throw notAChild }
        }
        assertEquals(java.io.FileNotFoundException::class.java, e.javaClass)
    }

    @Test
    fun `a picture whose folder or storage is gone is reported as an unavailable folder`() {
        assertThrows<FolderUnavailableException> {
            readDocument("content://t/primary%3Aa.jpg", folderReadable = { false }) { throw notAChild }
        }
    }

    @Test
    fun `a revoked grant is still reported as an unavailable folder`() {
        assertThrows<FolderUnavailableException> {
            readDocument("content://t/a", folderReadable = { true }) { throw SecurityException("Permission Denial") }
        }
    }

    @Test
    fun `a provider failing on one picture of a readable folder is reported as a failed read, not a crash`() {
        for (failure in providerFailures) {
            val e = assertThrows<java.io.IOException> {
                readDocument("content://t/a", folderReadable = { true }) { throw failure }
            }
            assertEquals(java.io.IOException::class.java, e.javaClass)
            assertSame(failure, e.cause)
        }
    }

    @Test
    fun `a provider failing on a picture and on its folder is reported as an unavailable folder`() {
        for (failure in providerFailures) {
            val e = assertThrows<FolderUnavailableException> {
                readDocument("content://t/a", folderReadable = { false }) { throw failure }
            }
            assertSame(failure, e.cause)
        }
    }

    @Test
    fun `a provider failing while the picture's bytes are read is reported as a failed read`() {
        val failure = IllegalStateException("closed")
        val stream = object : java.io.InputStream() {
            override fun read(): Int = throw failure
        }
        val e = assertThrows<java.io.IOException> {
            readDocument("content://t/a", folderReadable = { true }) { stream }
        }
        assertSame(failure, e.cause)
    }
}

class ResolverDocumentTreeTest {

    /**
     * A children cursor over [rows] in ResolverDocumentTree's column order (id, name, MIME type, last modified,
     * size). android.jar's cursors are stubs, so this proxies the Cursor interface with the calls the parsing makes.
     * It answers like the CursorWindow a provider's rows arrive in: getLong gives the leading digits of a text (0 if
     * there are none) and throws on a blob.
     */
    private fun cursor(vararg rows: List<Any?>): Cursor {
        var position = -1
        return Proxy.newProxyInstance(Cursor::class.java.classLoader, arrayOf(Cursor::class.java)) { _, method, args ->
            val column = args?.firstOrNull() as? Int
            when (method.name) {
                "moveToNext" -> ++position < rows.size
                "getPosition" -> position
                "getString" -> rows[position][column!!] as String?
                "getType" -> fieldType(rows[position][column!!])
                "getLong" -> windowLong(rows[position][column!!])
                "close" -> Unit
                else -> error("Unexpected cursor call ${method.name}")
            }
        } as Cursor
    }

    /** A cursor whose provider throws [failure] when asked for its rows. */
    private fun failingCursor(failure: RuntimeException): Cursor =
        Proxy.newProxyInstance(Cursor::class.java.classLoader, arrayOf(Cursor::class.java)) { _, method, _ ->
            if (method.name == "close") Unit else throw failure
        } as Cursor

    @Test
    fun `a subfolder whose rows can't be read is reported as an unavailable folder, not as missing`() {
        for (failure in providerFailures + IllegalArgumentException("bad row")) {
            val e = assertThrows<java.io.IOException> {
                queryFolder<Any>("primary:sub", isRoot = false, rootReadable = { true }) {
                    ResolverDocumentTree.documents(failingCursor(failure))
                }
            }
            assertEquals(FolderUnavailableException::class.java, e.javaClass)
            assertSame(failure, e.cause)
        }
    }

    private fun fieldType(value: Any?): Int = when (value) {
        null -> Cursor.FIELD_TYPE_NULL
        is Long -> Cursor.FIELD_TYPE_INTEGER
        is Double -> Cursor.FIELD_TYPE_FLOAT
        is String -> Cursor.FIELD_TYPE_STRING
        else -> Cursor.FIELD_TYPE_BLOB
    }

    private fun windowLong(value: Any?): Long = when (value) {
        null -> 0
        is Number -> value.toLong()
        is String -> value.takeWhile(Char::isDigit).toLongOrNull() ?: 0
        else -> throw IllegalStateException("Unable to convert BLOB to long")
    }

    @Test
    fun `a provider row without a document id is skipped, the folder's other documents still listed`() {
        val documents = ResolverDocumentTree.documents(
            cursor(
                listOf("primary:a.jpg", "a.jpg", "image/jpeg", 300L, 7L),
                listOf(null, "ghost.jpg", "image/jpeg", 1L, 2L),
                listOf("primary:sub", null, "vnd.android.document/directory", null, null),
            ),
        )
        assertEquals(
            listOf(
                Document("primary:a.jpg", "a.jpg", "image/jpeg", isFolder = false, lastModified = 300, size = 7),
                Document("primary:sub", "", "vnd.android.document/directory", isFolder = true),
            ),
            documents,
        )
    }

    @Test
    fun `a modification time or size that isn't a number counts as absent, the document still listed`() {
        val documents = ResolverDocumentTree.documents(
            cursor(
                listOf("primary:a.jpg", "a.jpg", "image/jpeg", "abc", 7L),
                listOf("primary:b.jpg", "b.jpg", "image/jpeg", "2024-05-01", ""),
            ),
        )
        assertEquals(
            listOf(
                Document("primary:a.jpg", "a.jpg", "image/jpeg", isFolder = false, lastModified = null, size = 7),
                Document("primary:b.jpg", "b.jpg", "image/jpeg", isFolder = false, lastModified = null, size = null),
            ),
            documents,
        )
    }

    @Test
    fun `a modification time or size given as a blob counts as absent rather than failing the folder`() {
        val documents = ResolverDocumentTree.documents(
            cursor(listOf("primary:a.jpg", "a.jpg", "image/jpeg", byteArrayOf(1), byteArrayOf(2))),
        )
        assertEquals(listOf(Document("primary:a.jpg", "a.jpg", "image/jpeg", isFolder = false)), documents)
    }

    @Test
    fun `a modification time or size given as text or a fraction still counts`() {
        val document = ResolverDocumentTree.documents(
            cursor(listOf("primary:a.jpg", "a.jpg", "image/jpeg", "300", 7.0)),
        ).single()
        assertEquals(300L, document.lastModified)
        assertEquals(7L, document.size)
    }
}

class QueryFolderTest {

    /** ExternalStorageProvider's isChildDocument check on a tree URI fails this way when it can't resolve a folder. */
    private val notAChild = IllegalArgumentException("Failed to determine if primary:a is child of primary:")

    @Test
    fun `a subfolder the provider has no children for, under a readable root, is reported as missing`() {
        // DocumentsProvider.query swallows queryChildDocuments' FileNotFoundException and returns no cursor.
        val e = assertThrows<java.io.IOException> {
            queryFolder<Any>("primary:a", isRoot = false, rootReadable = { true }) { null }
        }
        assertEquals(java.io.FileNotFoundException::class.java, e.javaClass)
    }

    @Test
    fun `a subfolder with no children cursor whose root is gone is reported as an unavailable folder`() {
        assertThrows<FolderUnavailableException> {
            queryFolder<Any>("primary:a", isRoot = false, rootReadable = { false }) { null }
        }
    }

    @Test
    fun `a picked folder with no children cursor is reported as an unavailable folder`() {
        assertThrows<FolderUnavailableException> {
            queryFolder<Any>("primary:", isRoot = true, rootReadable = { true }) { null }
        }
    }

    @Test
    fun `a subfolder failing the provider's child check under a readable root is reported as missing`() {
        val e = assertThrows<java.io.IOException> {
            queryFolder<Any>("primary:a", isRoot = false, rootReadable = { true }) { throw notAChild }
        }
        assertEquals(java.io.FileNotFoundException::class.java, e.javaClass)
        assertSame(notAChild, e.cause)
    }

    @Test
    fun `a subfolder failing the provider's child check whose root is gone is reported as an unavailable folder`() {
        val e = assertThrows<FolderUnavailableException> {
            queryFolder<Any>("primary:a", isRoot = false, rootReadable = { false }) { throw notAChild }
        }
        assertSame(notAChild, e.cause)
    }

    @Test
    fun `the picked folder failing the provider's child check is reported as unavailable even if its root reads`() {
        assertThrows<FolderUnavailableException> {
            queryFolder<Any>("primary:", isRoot = true, rootReadable = { true }) { throw notAChild }
        }
    }

    @Test
    fun `a revoked grant is reported as an unavailable folder, for the picked folder and a subfolder alike`() {
        val denied = SecurityException("Permission Denial")
        for (isRoot in listOf(true, false)) {
            val e = assertThrows<FolderUnavailableException> {
                queryFolder<Any>("primary:a", isRoot = isRoot, rootReadable = { true }) { throw denied }
            }
            assertSame(denied, e.cause)
        }
    }

    @Test
    fun `any other provider failure is reported as an unavailable folder, for the picked folder and a subfolder`() {
        for (failure in providerFailures) {
            for (isRoot in listOf(true, false)) {
                val e = assertThrows<FolderUnavailableException> {
                    queryFolder<Any>("primary:a", isRoot = isRoot, rootReadable = { true }) { throw failure }
                }
                assertSame(failure, e.cause)
            }
        }
    }
}

class PuzzleImageTypeTest {
    @Test
    fun `HEIF and AVIF count as pictures only on the API levels BitmapFactory decodes them`() {
        assertEquals(listOf(false, true, true), listOf(26, 28, 31).map { "image/heic".isPuzzleImage(it) })
        assertEquals(listOf(false, true), listOf(27, 28).map { "image/heif".isPuzzleImage(it) })
        assertEquals(listOf(false, true), listOf(30, 31).map { "image/avif".isPuzzleImage(it) })
        assertEquals(true, "image/jpeg".isPuzzleImage(26))
    }

    @Test
    fun `camera RAW types the platform decoder reads count as pictures, like DNG`() {
        val raw = listOf(
            "image/x-adobe-dng", "image/x-canon-cr2", "image/x-fuji-raf", "image/x-nikon-nef", "image/x-nikon-nrw",
            "image/x-olympus-orf", "image/x-panasonic-rw2", "image/x-pentax-pef", "image/x-samsung-srw",
            "image/x-sony-arw",
        )
        assertEquals(raw.map { it to true }, raw.map { it to it.isPuzzleImage(26) })
    }
}
