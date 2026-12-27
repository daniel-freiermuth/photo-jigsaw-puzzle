package dev.daniel.jigsaw.source

import dev.daniel.jigsaw.AppConfigSerializer
import dev.daniel.jigsaw.WireJson
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream

class SourceParsingTest {

    @Test
    fun `immich share url picks key or slug auth`() {
        with(ImmichShareSource.parseShareUrl("https://photos.example.com/share/k3y")) {
            assertEquals("https://photos.example.com/", base.toString())
            assertEquals("key" to "k3y", authParam to authValue)
        }
        with(ImmichShareSource.parseShareUrl("https://ex.org/immich/s/summer")) {
            assertEquals("https://ex.org/immich/", base.toString())
            assertEquals("slug" to "summer", authParam to authValue)
        }
    }

    @Test
    fun `immich assets keep images only, with their capture time and thumbnail digest`() {
        val assets = WireJson.decodeFromString<List<ImmichShareSource.Asset>>(
            """[{"id":"a","type":"IMAGE","originalFileName":"a.jpg","fileCreatedAt":"2024-05-01T12:00:00.000Z","thumbhash":"h1"},
                {"id":"v","type":"VIDEO","originalFileName":"v.mp4"},
                {"id":"b","type":"IMAGE"},
                {"id":"c","type":"IMAGE","originalFileName":null,"fileCreatedAt":null,"thumbhash":null}]""",
        )
        assertEquals(
            listOf(
                ImmichShareSource.ImmichAsset("a", "a.jpg", millis("2024-05-01T12:00:00Z"), "h1"),
                ImmichShareSource.ImmichAsset("b", "b", null),
                // Explicit nulls are absent values, not the text "null" (as Android's org.json read them).
                ImmichShareSource.ImmichAsset("c", "c", null),
            ),
            ImmichShareSource.parseAssets(assets),
        )
    }

    @Test
    fun `immich assets of a share that hides metadata are named and dated by local capture time`() {
        val assets = WireJson.decodeFromString<List<ImmichShareSource.Asset>>(
            """[{"id":"a","type":"IMAGE","thumbhash":"h1","localDateTime":"2024-05-01T14:00:00.000Z",
                "hasMetadata":false}]""",
        )
        assertEquals(
            listOf(ImmichShareSource.ImmichAsset("a", "2024-05-01 14:00", millis("2024-05-01T14:00:00Z"), "h1")),
            ImmichShareSource.parseAssets(assets),
        )
    }

    @Test
    fun `immich capture time out of range reads as absent`() {
        val assets = WireJson.decodeFromString<List<ImmichShareSource.Asset>>(
            """[{"id":"a","type":"IMAGE","fileCreatedAt":"+999999999-01-01T00:00:00Z"},
                {"id":"b","type":"IMAGE","fileCreatedAt":"-999999999-01-01T00:00:00"}]""",
        )
        assertEquals(listOf(null, null), ImmichShareSource.parseAssets(assets).map { it.takenAt })
    }

    @Test
    fun `immich timeline bucket keeps live images only, named and dated by capture time`() {
        val bucket = WireJson.decodeFromString<ImmichShareSource.TimelineBucket>(
            """{"id":["a","v","t","b"],
                "isImage":[true,false,true,true],
                "isTrashed":[false,false,true,false],
                "fileCreatedAt":["2026-10-13T09:58:52.749",null,"2026-10-01T00:00:00","x"],
                "thumbhash":["h1",null,"h3",null]}""",
        )
        assertEquals(
            listOf(
                ImmichShareSource.ImmichAsset("a", "2026-10-13 09:58", millis("2026-10-13T09:58:52.749Z"), "h1"),
                ImmichShareSource.ImmichAsset("b", "b", null),
            ),
            ImmichShareSource.parseTimelineBucket(bucket),
        )
    }

    @Test
    fun `stored sources read what earlier versions saved and write the same format back`() {
        val camera = "content://com.android.externalstorage.documents/tree/primary%3ADCIM"
        val sources = listOf(
            SourceConfig.ImmichShare("2", "Im", "https://p/share/k"),
            SourceConfig.LocalFolder("3", "Camera", camera),
        )
        // The Immich entry byte for byte as the org.json encoder wrote it on a device (Android escapes `/`).
        val saved = """[{"type":"immich","id":"2","label":"Im","url":"https:\/\/p\/share\/k"},""" +
            """{"type":"folder","id":"3","label":"Camera",""" +
            """"uri":"content:\/\/com.android.externalstorage.documents\/tree\/primary%3ADCIM"}]"""
        assertEquals(sources, StoredSources.decode(saved))
        assertEquals(Json.parseToJsonElement(saved), StoredSources.encode(sources))
    }

    @Test
    fun `stored sources survive unreadable data`() {
        assertEquals(emptyList<SourceConfig>(), StoredSources.decode("not json"))
        assertEquals(emptyList<SourceConfig>(), StoredSources.decode("""{"id": "1"}"""))
    }

    @Test
    fun `stored sources drop malformed, unknown and no longer supported entries and keep the rest`() {
        val json = """
            [
              {"type": "immich", "id": "1", "label": "Im", "url": "https://p/share/k"},
              {"type": "urllist", "id": "2", "label": "List", "url": "https://e/l.txt"},
              42,
              {"type": "smugmug", "id": "3", "label": "Smug", "url": "https://s/g"},
              {"id": "5", "label": "Untyped", "url": "https://u/x"},
              {"type": "folder", "id": "6", "label": "No URI"},
              {"type": "nextcloud", "id": "4", "label": "NC", "url": "https://c/s/t", "password": "pw"},
              {"type": "folder", "id": "7", "label": "Pics", "uri": "content://p/tree/x"}
            ]
        """.trimIndent()
        assertEquals(
            listOf(
                SourceConfig.ImmichShare("1", "Im", "https://p/share/k"),
                SourceConfig.LocalFolder("7", "Pics", "content://p/tree/x"),
            ),
            StoredSources.decode(json),
        )
    }

    @Test
    fun `stored sources drop entries whose link or folder can't become a source`() {
        val json = """
            [
              {"type": "immich", "id": "1", "label": "No share", "url": "https://p/photos"},
              {"type": "immich", "id": "2", "label": "Not a URL", "url": "not a url"},
              {"type": "folder", "id": "3", "label": "Not a tree", "uri": "content://p/document/x"},
              {"type": "folder", "id": "4", "label": "Pics", "uri": "content://p/tree/x"},
              {"type": "folder", "id": "5", "label": "Query in authority", "uri": "content://p?x/tree/y"},
              {"type": "folder", "id": "6", "label": "Fragment in authority", "uri": "content://p#/tree/y"},
              {"type": "folder", "id": "7", "label": "Opaque", "uri": "content:tree/y"},
              {"type": "folder", "id": "8", "label": "Empty segments", "uri": "content://p//tree//x"},
              {"type": "folder", "id": "9", "label": "Encoded", "uri": "content://p/%74ree/x"},
              {"type": "folder", "id": "10", "label": "Backslash in authority", "uri": "content://p\\/tree/x"},
              {"type": "folder", "id": "11", "label": "Non-ASCII digits", "uri": "content://p/%\u0667\u0664ree/x"},
              {"type": "folder", "id": "12", "label": "Fullwidth digits", "uri": "content://p/%\uFF17\uFF14ree/x"}
            ]
        """.trimIndent()
        assertEquals(
            listOf(
                SourceConfig.LocalFolder("4", "Pics", "content://p/tree/x"),
                SourceConfig.LocalFolder("8", "Empty segments", "content://p//tree//x"),
                SourceConfig.LocalFolder("9", "Encoded", "content://p/%74ree/x"),
            ),
            StoredSources.decode(json),
        )
    }

    @Test
    fun `stored sources keep only the first of entries sharing an id`() {
        val json = """
            [
              {"type": "immich", "id": "1", "label": "First", "url": "https://p/share/a"},
              {"type": "folder", "id": "2", "label": "Pics", "uri": "content://p/tree/x"},
              {"type": "immich", "id": "1", "label": "Second", "url": "https://p/share/b"}
            ]
        """.trimIndent()
        assertEquals(
            listOf(
                SourceConfig.ImmichShare("1", "First", "https://p/share/a"),
                SourceConfig.LocalFolder("2", "Pics", "content://p/tree/x"),
            ),
            StoredSources.decode(json),
        )
    }

    @Test
    fun `dropped stored sources keep their links and passwords out of the log`() {
        val stderr = System.err
        val logged = ByteArrayOutputStream()
        System.setErr(PrintStream(logged, true, Charsets.UTF_8.name()))
        try {
            StoredSources.decode(
                """[{"type": "nextcloud", "id": "4", "label": "NC", "url": "https://c/s/SHARETOKEN", "password": "hunter2pw"},
                    {"type": "immich", "id": "5", "label": "Im", "url": 5, "note": "https://p/share/SHAREKEY"},
                    {"type": "immich", "id": "6", "label": "Im", "url": "https://p/shared/SHAREKEY"}]""",
            )
            StoredSources.decode("""[{"type": "immich", "url": "https://p/share/SHAREKEY"} oops""")
            // The live config file, unparseable, and a listings file from before format 2 (typeless resources).
            AppConfigSerializer.decode("""{"sources": [{"type": "immich", "url": "https://p/share/SHAREKEY"}] oops""")
            ImageListStore.decode(
                """{"version":1,"sources":{"im":[{"id":"a","name":"a",""" +
                    """"thumbnail":{"url":"https://p/api/assets/a/thumbnail?key=SHAREKEY&size=thumbnail"},""" +
                    """"full":{"url":"https://p/api/assets/a/thumbnail?key=SHAREKEY"}}]}}""",
            )
        } finally {
            System.setErr(stderr)
        }
        val log = logged.toString(Charsets.UTF_8.name())
        for (secret in listOf("SHARETOKEN", "hunter2pw", "SHAREKEY")) assertFalse(secret in log, log)
    }
}
