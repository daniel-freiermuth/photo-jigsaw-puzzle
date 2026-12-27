package dev.daniel.jigsaw.source

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

class ImageListStoreTest {
    @TempDir
    lateinit var tmp: File

    private val listings = mapOf(
        SourceId("im") to listOf(
            RemoteImage(
                id = ImageId("a1"),
                name = "a b.jpg",
                thumbnail = HttpResource("https://p/api/assets/a1/thumbnail?key=k&size=thumbnail", revision = "h1"),
                full = HttpResource("https://p/api/assets/a1/thumbnail", "h1"),
                takenAt = 1_714_564_800_000,
            ),
        ),
        SourceId("folder") to listOf(
            RemoteImage(
                id = ImageId("d"),
                name = "d.png",
                thumbnail = DocumentResource("content://p/d", "5:9"),
                full = DocumentResource("content://p/d"),
            ),
        ),
        SourceId("empty") to emptyList(),
    )

    @Test
    fun `saved listings come back intact, including revisions and missing dates`() = runTest {
        val store = ImageListStore(File(tmp, "gallery/listings.json"), StandardTestDispatcher(testScheduler))
        store.save(listings)
        assertEquals(listings, store.load())
    }

    @Test
    fun `the file format tags each picture with its kind`() {
        val v2 = """{"version":2,"sources":{"im":[{"id":"a1","name":"a b.jpg",""" +
            """"thumbnail":{"type":"http","url":"https://p/api/assets/a1/thumbnail?key=k&size=thumbnail",""" +
            """"revision":"h1"},""" +
            """"full":{"type":"http","url":"https://p/api/assets/a1/thumbnail",""" +
            """"revision":"h1"},"takenAt":1714564800000}],""" +
            """"folder":[{"id":"d","name":"d.png","thumbnail":{"type":"document","uri":"content://p/d",""" +
            """"revision":"5:9"},"full":{"type":"document","uri":"content://p/d"}}],"empty":[]}}"""
        assertEquals(listings, ImageListStore.decode(v2))
        assertEquals(Json.parseToJsonElement(v2), Json.parseToJsonElement(ImageListStore.encode(listings)))
    }

    @Test
    fun `files from builds that saved request headers still load`() {
        // As written before the headers field was removed: every http resource carries "headers":{}.
        val v2 = """{"version":2,"sources":{"im":[{"id":"a1","name":"a b.jpg",""" +
            """"thumbnail":{"type":"http","url":"https://p/api/assets/a1/thumbnail?key=k&size=thumbnail",""" +
            """"headers":{},"revision":"h1"},""" +
            """"full":{"type":"http","url":"https://p/api/assets/a1/thumbnail","headers":{},""" +
            """"revision":"h1"},"takenAt":1714564800000}],""" +
            """"folder":[{"id":"d","name":"d.png","thumbnail":{"type":"document","uri":"content://p/d",""" +
            """"revision":"5:9"},"full":{"type":"document","uri":"content://p/d"}}],"empty":[]}}"""
        assertEquals(listings, ImageListStore.decode(v2))
    }

    @Test
    fun `listings of the previous format are dropped, to be listed anew`() {
        val v1 = """{"version":1,"sources":{"u":[{"id":"u","name":"u",""" +
            """"thumbnail":{"url":"https://e/u.png","headers":{}},"full":{"url":"https://e/u.png","headers":{}}}]}}"""
        assertEquals(emptyMap<SourceId, List<RemoteImage>>(), ImageListStore.decode(v1))
    }

    @Test
    fun `pictures whose URL can't make a request are dropped`() {
        fun image(id: String, thumbnail: String, full: String = """{"type":"http","url":"https://e/$id.png"}""") =
            """{"id":"$id","name":"$id","thumbnail":$thumbnail,"full":$full}"""
        val good = """{"type":"http","url":"https://e/g.png"}"""
        val json = """{"version":2,"sources":{"s":[""" +
            image("ok", """{"type":"http","url":"https://e/ok.png"}""") + "," +
            image("url", """{"type":"http","url":"not a url"}""") + "," +
            image("fullUrl", good, """{"type":"http","url":"not a url"}""") +
            """]}}"""
        val decoded = ImageListStore.decode(json)
        assertEquals(listOf("ok"), decoded.getValue(SourceId("s")).map { it.id.value })
        decoded.getValue(SourceId("s")).forEach {
            Http.request(it.thumbnail as HttpResource)
            Http.request(it.full as HttpResource)
        }
    }

    @Test
    fun `dropping a picture whose URL can't make a request keeps its share key out of the log`() {
        // An Immich rendition URL carries the album-granting key; these two fail toHttpUrl differently.
        val json = """{"version":2,"sources":{"s":[{"id":"a","name":"a",""" +
            """"thumbnail":{"type":"http","url":"htps://p/api/assets/a/thumbnail?key=SHAREKEY&size=thumbnail"},""" +
            """"full":{"type":"http","url":"https://p/api/assets/a/thumbnail?key=SHAREKEY"}},""" +
            """{"id":"b","name":"b","thumbnail":{"type":"http","url":"https://p q/api/assets/b?key=SHAREKEY"},""" +
            """"full":{"type":"http","url":"https://p/api/assets/b?key=SHAREKEY"}}]}}"""
        val stderr = System.err
        val logged = ByteArrayOutputStream()
        System.setErr(PrintStream(logged, true, Charsets.UTF_8.name()))
        val decoded = try {
            ImageListStore.decode(json)
        } finally {
            System.setErr(stderr)
        }
        assertEquals(emptyList<RemoteImage>(), decoded.getValue(SourceId("s")))
        val log = logged.toString(Charsets.UTF_8.name())
        assertFalse("SHAREKEY" in log, log)
    }

    @Test
    fun `documents whose uri isn't a content uri are dropped`() {
        fun image(id: String, uri: String) =
            """{"id":"$id","name":"$id","thumbnail":{"type":"document","uri":"$uri"},""" +
                """"full":{"type":"document","uri":"content://p/$id"}}"""
        val json = """{"version":2,"sources":{"s":[""" +
            image("ok", "content://p/ok") + "," + image("file", "file:x.jpg") + "," +
            image("bare", "file:") + "," + image("path", "file:///data/x.jpg") + """]}}"""
        assertEquals(listOf("ok"), ImageListStore.decode(json).getValue(SourceId("s")).map { it.id.value })
    }

    @Test
    fun `a picture repeating an id within its source is dropped, keeping the first`() {
        fun image(id: String, name: String) =
            """{"id":"$id","name":"$name","thumbnail":{"type":"http","url":"https://e/$name.png"},""" +
                """"full":{"type":"http","url":"https://e/$name.png"}}"""
        val json = """{"version":2,"sources":{"s":[""" +
            image("a", "first") + "," + image("b", "b") + "," + image("a", "second") +
            """],"t":[""" + image("a", "other") + """]}}"""
        val decoded = ImageListStore.decode(json)
        assertEquals(listOf("a" to "first", "b" to "b"), decoded.getValue(SourceId("s")).map { it.id.value to it.name })
        assertEquals(listOf("a"), decoded.getValue(SourceId("t")).map { it.id.value })
    }

    @Test
    fun `a missing or corrupt file means no saved listings`() = runTest {
        val file = File(tmp, "listings.json")
        val store = ImageListStore(file, StandardTestDispatcher(testScheduler))
        assertEquals(emptyMap<SourceId, List<RemoteImage>>(), store.load())
        file.writeText("{not json")
        assertEquals(emptyMap<SourceId, List<RemoteImage>>(), store.load())
    }
}
