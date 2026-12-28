package dev.daniel.jigsaw.source

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.IOException

class ImmichShareSourceTest {

    private val server = MockWebServer()

    @BeforeEach
    fun start() = server.start()

    @AfterEach
    fun stop() = server.close()

    /**
     * Serves fixed bodies by path, a later search page as `path?cursor`. Anything without a route is
     * answered with [otherwise].
     */
    private fun serve(routes: Map<String, String>, otherwise: Int = 404) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val cursor = if (request.method == "POST") cursor(request) else null
                val body = routes[if (cursor == null) path else "$path?$cursor"]
                return when {
                    body != null -> MockResponse.Builder().body(body).build()
                    else -> MockResponse.Builder().code(otherwise).build()
                }
            }

            private fun cursor(search: RecordedRequest): String? =
                Json.parseToJsonElement(search.body!!.utf8()).jsonObject["cursor"]?.jsonPrimitive?.content
        }
    }

    private fun TestScope.source(sharePath: String) =
        ImmichShareSource(server.url(sharePath).toString(), OkHttpClient(), StandardTestDispatcher(testScheduler))

    /** Every request the server saw, in order. */
    private fun requests(): List<HttpUrl> = List(server.requestCount) { server.takeRequest().url }

    /**
     * The picture [listImages][ImmichShareSource.listImages] should report for [id]; [api] is the expected
     * API path and auth query, e.g. `/api?key=k3y`.
     */
    private fun image(
        id: String,
        name: String = id,
        takenAt: Long? = null,
        thumbhash: String? = null,
        api: String = "/api?key=k3y",
    ): RemoteImage {
        val (path, auth) = api.split('?')
        return RemoteImage(
            id = ImageId(id),
            name = name,
            thumbnail = HttpResource(
                server.url("$path/assets/$id/thumbnail?$auth&size=thumbnail").toString(),
                revision = thumbhash,
            ),
            full = HttpResource(
                server.url("$path/assets/$id/thumbnail?$auth&size=preview").toString(),
                revision = thumbhash,
            ),
            takenAt = takenAt,
        )
    }

    @Test
    fun `an individual-assets share uses its own assets without asking for an album`() = runTest {
        serve(
            mapOf(
                "/api/shared-links/me" to
                    """{"assets":[
                        {"id":"a","type":"IMAGE","originalFileName":"a.jpg","fileCreatedAt":"2024-05-01T12:00:00.000Z","thumbhash":"h1"},
                        {"id":"v","type":"VIDEO","originalFileName":"v.mp4"}],
                       "album":{"id":"al1"}}""",
            ),
        )
        assertEquals(
            listOf(image("a", "a.jpg", millis("2024-05-01T12:00:00Z"), "h1")),
            source("/share/k3y").listImages(),
        )
        assertEquals(listOf("/api/shared-links/me"), requests().map { it.encodedPath })
    }

    @Test
    fun `an album share searches the album page by page, leaving out trashed pictures`() = runTest {
        serve(
            mapOf(
                "/api/shared-links/me" to """{"assets":[],"album":{"id":"al1"}}""",
                "/api/search/metadata" to
                    """{"assets":{"count":1,"items":[{"id":"c","type":"IMAGE","originalFileName":"c.jpg",
                        "fileCreatedAt":"2026-10-13T09:58:52.749Z","thumbhash":"hc"}],
                        "nextPage":null,"nextCursor":"p\"2"}}""",
                "/api/search/metadata?p\"2" to
                    """{"assets":{"count":1,"items":[{"id":"d","type":"IMAGE","thumbhash":null,
                        "localDateTime":"2026-10-02T10:00:00.000Z"}],"nextPage":null,"nextCursor":null}}""",
            ),
        )
        assertEquals(
            listOf(
                image("c", "c.jpg", millis("2026-10-13T09:58:52.749Z"), "hc"),
                image("d", "2026-10-02 10:00", millis("2026-10-02T10:00:00Z")),
            ),
            source("/share/k3y").listImages(),
        )
        val requests = List(server.requestCount) { server.takeRequest() }
        assertEquals(
            listOf("/api/shared-links/me", "/api/search/metadata", "/api/search/metadata"),
            requests.map { it.url.encodedPath },
        )
        assertEquals(List(3) { "k3y" }, requests.map { it.url.queryParameter("key") })
        val filter = """{"albumIds":{"any":["al1"]},"type":{"eq":"IMAGE"},"trashedAt":{"eq":null}}"""
        assertEquals(
            listOf("""{"filter":$filter,"size":1000}""", """{"filter":$filter,"size":1000,"cursor":"p\"2"}""")
                .map(Json::parseToJsonElement),
            requests.takeLast(2).map { Json.parseToJsonElement(it.body!!.utf8()) },
        )
    }

    @Test
    fun `a custom link on a server under a sub-path searches its album with the slug`() = runTest {
        serve(
            mapOf(
                "/immich/api/shared-links/me" to """{"assets":[],"album":{"id":"al1"}}""",
                "/immich/api/search/metadata" to
                    """{"assets":{"items":[{"id":"b","type":"IMAGE","originalFileName":"b.png"}],"nextCursor":null}}""",
            ),
        )
        assertEquals(
            listOf(image("b", "b.png", api = "/immich/api?slug=summer")),
            source("/immich/s/summer").listImages(),
        )
        val requests = requests()
        assertEquals(
            listOf("/immich/api/shared-links/me", "/immich/api/search/metadata"),
            requests.map { it.encodedPath },
        )
        assertEquals(listOf("summer", "summer"), requests.map { it.queryParameter("slug") })
    }

    @Test
    fun `a failing search is reported rather than read as an empty album`() = runTest {
        serve(
            mapOf(
                "/api/shared-links/me" to """{"assets":[],"album":{"id":"al1"}}""",
            ),
        )
        val failure = runCatching { source("/share/k3y").listImages() }.exceptionOrNull()
        assertEquals(404, assertInstanceOf(HttpStatusException::class.java, failure).code)
    }

    @Test
    fun `a server refusing the album search is reported as too old`() = runTest {
        for (code in listOf(400, 403)) {
            serve(mapOf("/api/shared-links/me" to """{"assets":[],"album":{"id":"al1"}}"""), otherwise = code)
            val failure = runCatching { source("/share/k3y").listImages() }.exceptionOrNull()
            assertInstanceOf(UnsupportedServerException::class.java, failure, "for $code")
        }
    }

    @Test
    fun `a refused link or later search page is not blamed on the server's version`() = runTest {
        val refused = listOf(
            emptyMap(),
            mapOf(
                "/api/shared-links/me" to """{"assets":[],"album":{"id":"al1"}}""",
                "/api/search/metadata" to """{"assets":{"items":[],"nextCursor":"p2"}}""",
            ),
        )
        for (routes in refused) {
            for (code in listOf(400, 403)) {
                serve(routes, otherwise = code)
                val failure = runCatching { source("/share/k3y").listImages() }.exceptionOrNull()
                assertEquals(code, assertInstanceOf(HttpStatusException::class.java, failure, "for $routes").code)
            }
        }
    }

    @Test
    fun `a malformed answer at any step is reported as an IO failure`() = runTest {
        val malformed = listOf(
            mapOf("/api/shared-links/me" to "<html>login</html>"),
            mapOf(
                "/api/shared-links/me" to """{"assets":[],"album":{"id":"al1"}}""",
                "/api/search/metadata" to """{"albums":{}}""",
            ),
        )
        for (routes in malformed) {
            serve(routes)
            val failure = runCatching { source("/share/k3y").listImages() }.exceptionOrNull()
            assertInstanceOf(IOException::class.java, failure, "for $routes")
            assertInstanceOf(UnexpectedResponseException::class.java, failure, "for $routes")
        }
    }
}
