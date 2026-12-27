package dev.daniel.jigsaw.source

import dev.daniel.jigsaw.WireJson
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

/**
 * Lists images in an Immich shared link (album or individual-assets share).
 *
 * Uses `GET /api/shared-links/me`; for album shares the assets come from `GET /api/albums/{id}` on
 * Immich 2 and older, or `POST /api/search/metadata` on servers whose album response no longer embeds
 * assets. Immich 3.0 and 3.1 can't answer that search, so there the timeline API lists the album. Every
 * request carries the share `key` (or custom-URL `slug`) query parameter instead of a user session.
 */
class ImmichShareSource(
    shareUrl: String,
    private val client: OkHttpClient,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ImageSource {

    private val share = parseShareUrl(shareUrl)

    override suspend fun listImages(): List<RemoteImage> = withContext(ioDispatcher) {
        val assets = try {
            val link = WireJson.decodeFromString<SharedLink>(get(api("shared-links/me")))
            val direct = link.assets.orEmpty()
            val albumId = link.album?.id
            if (direct.isEmpty() && albumId != null) albumAssets(albumId) else parseAssets(direct)
        } catch (e: SerializationException) {
            throw UnexpectedResponseException("Unexpected response from Immich", e)
        }
        assets.map { asset ->
            RemoteImage(
                id = asset.id,
                name = asset.name,
                thumbnail = rendition(asset, "thumbnail"),
                // "preview" is a server-rendered, EXIF-rotated JPEG (~1440px): ideal puzzle resolution.
                full = rendition(asset, "preview"),
                takenAt = asset.takenAt,
            )
        }
    }

    private fun rendition(asset: ImmichAsset, size: String) =
        HttpResource(api("assets/${asset.id}/thumbnail").withQuery("size", size), revision = asset.thumbhash)

    private fun get(url: String) = Http.getText(HttpResource(url), client)

    private fun albumAssets(albumId: String): List<ImmichAsset> {
        WireJson.decodeFromString<Album>(get(api("albums/$albumId"))).assets?.let { return parseAssets(it) }
        return try {
            searchAlbum(albumId)
        } catch (e: HttpStatusException) {
            if (e.code !in SEARCH_UNSUPPORTED) throw e
            albumTimeline(albumId)
        }
    }

    private fun searchAlbum(albumId: String): List<ImmichAsset> = buildList {
        val url = api("search/metadata")
        var cursor: String? = null
        do {
            val answer = Http.postJson(url, albumQuery(albumId, cursor), client)
            val page = WireJson.decodeFromString<SearchResult>(answer).assets
            addAll(parseAssets(page.items))
            cursor = page.nextCursor
        } while (cursor != null)
    }

    /** The timeline API is internal to Immich: only for the released 3.0 and 3.1 servers, which won't change. */
    private fun albumTimeline(albumId: String): List<ImmichAsset> {
        val buckets = api("timeline/buckets").withQuery("albumId", albumId)
        return WireJson.decodeFromString<List<TimeBucketKey>>(get(buckets)).flatMap { key ->
            val bucket = api("timeline/bucket").withQuery("albumId", albumId).withQuery("timeBucket", key.timeBucket)
            parseTimelineBucket(WireJson.decodeFromString(get(bucket)))
        }
    }

    private fun api(path: String): String = share.base.newBuilder()
        .addPathSegments("api/$path")
        .addQueryParameter(share.authParam, share.authValue)
        .build()
        .toString()

    private fun String.withQuery(name: String, value: String) =
        toHttpUrl().newBuilder().addQueryParameter(name, value).build().toString()

    /** [authParam] is `key` for `/share/<key>` links and `slug` for custom `/s/<slug>` links. */
    data class Share(val base: HttpUrl, val authParam: String, val authValue: String)

    /**
     * An image in the share; [takenAt] is the capture time in epoch milliseconds, if known. [thumbhash]
     * is a digest of the rendered thumbnail: it changes when the picture is edited, so it versions the cache.
     */
    data class ImmichAsset(val id: String, val name: String, val takenAt: Long?, val thumbhash: String? = null)

    // Immich API responses, reduced to the fields read here. Every field the server may send as null or
    // leave out is nullable, so a JSON null reads as null on the device and in tests alike.

    /** `GET /api/shared-links/me`: the assets of an individual-assets share, or the album of an album share. */
    @Serializable
    private class SharedLink(val assets: List<Asset>? = null, val album: AlbumRef? = null)

    @Serializable
    private class AlbumRef(val id: String)

    /** `GET /api/albums/{id}`; newer servers no longer embed [assets]. */
    @Serializable
    private class Album(val assets: List<Asset>? = null)

    /** `POST /api/search/metadata`, one page; [Page.nextCursor] is null on the last. */
    @Serializable
    private class SearchResult(val assets: Page) {
        @Serializable
        class Page(val items: List<Asset>, val nextCursor: String? = null)
    }

    /** One entry of `GET /api/timeline/buckets`. */
    @Serializable
    private class TimeBucketKey(val timeBucket: String)

    /**
     * An `AssetResponseDto`. When the share hides metadata, the server leaves out [originalFileName] and
     * [fileCreatedAt] but still sends [localDateTime], the capture time on the camera's clock.
     */
    @Serializable
    internal class Asset(
        val id: String,
        val type: String? = null,
        val originalFileName: String? = null,
        val fileCreatedAt: String? = null,
        val localDateTime: String? = null,
        val thumbhash: String? = null,
    )

    /** `GET /api/timeline/bucket`: columnar, one parallel list per field. */
    @Serializable
    internal class TimelineBucket(
        val id: List<String>? = null,
        val isImage: List<Boolean?>? = null,
        val isTrashed: List<Boolean?>? = null,
        val fileCreatedAt: List<String?>? = null,
        val thumbhash: List<String?>? = null,
    )

    companion object {
        fun parseShareUrl(url: String): Share {
            val parsed = url.trim().toHttpUrl()
            val segments = parsed.pathSegments
            val index = segments.indexOfFirst { it == "share" || it == "s" }
            require(index >= 0 && index + 1 < segments.size && segments[index + 1].isNotEmpty()) {
                "Not an Immich shared link (expected …/share/<key> or …/s/<slug>): $url"
            }
            val base = parsed.baseWithPath(segments.subList(0, index))
            val param = if (segments[index] == "share") "key" else "slug"
            return Share(base, param, segments[index + 1])
        }

        /**
         * This URL's scheme/host/port with the path replaced by the non-empty [segments] plus a trailing
         * slash (so relative path appends work uniformly); query and fragment are dropped.
         */
        private fun HttpUrl.baseWithPath(segments: List<String>): HttpUrl = newBuilder()
            .query(null)
            .fragment(null)
            .encodedPath("/")
            .apply { segments.filter { it.isNotEmpty() }.forEach { addPathSegment(it) } }
            .addPathSegment("")
            .build()

        /** The most `POST /api/search/metadata` returns at once. */
        private const val SEARCH_PAGE_SIZE = 1000

        /**
         * How servers without the `filter` search answer a share: Immich 3.0.0 and 3.0.1 forbid shares to
         * search (403), 3.0.2 to 3.1 ignore `filter` and then miss the album restriction (400).
         */
        private val SEARCH_UNSUPPORTED = setOf(400, 403)

        /** Search body for the album's pictures. Without `trashedAt` the server includes trashed ones. */
        internal fun albumQuery(albumId: String, cursor: String?): String = buildJsonObject {
            putJsonObject("filter") {
                putJsonObject("albumIds") { putJsonArray("any") { add(albumId) } }
                putJsonObject("type") { put("eq", "IMAGE") }
                putJsonObject("trashedAt") { put("eq", JsonNull) }
            }
            put("size", SEARCH_PAGE_SIZE)
            if (cursor != null) put("cursor", cursor)
        }.toString()

        /** Every image asset; videos and other types are skipped. */
        internal fun parseAssets(assets: List<Asset>): List<ImmichAsset> =
            assets.filter { it.type == "IMAGE" }.map {
                ImmichAsset(
                    id = it.id,
                    name = it.originalFileName ?: captureLabel(it.localDateTime) ?: it.id,
                    takenAt = parseIsoTimestamp(it.fileCreatedAt ?: it.localDateTime),
                    thumbhash = it.thumbhash?.ifEmpty { null },
                )
            }

        /**
         * Timeline buckets are columnar: parallel arrays per field. Returns every non-trashed image,
         * named by capture time since filenames aren't part of this payload.
         */
        internal fun parseTimelineBucket(bucket: TimelineBucket): List<ImmichAsset> {
            val ids = bucket.id ?: return emptyList()
            return ids.indices
                .filter { bucket.isImage?.getOrNull(it) == true && bucket.isTrashed?.getOrNull(it) != true }
                .map { i ->
                    val id = ids[i]
                    val createdAt = bucket.fileCreatedAt?.getOrNull(i)
                    val thumbhash = bucket.thumbhash?.getOrNull(i)?.ifEmpty { null }
                    ImmichAsset(id, captureLabel(createdAt) ?: id, parseIsoTimestamp(createdAt), thumbhash)
                }
        }

        /** `YYYY-MM-DD HH:MM` of an ISO [timestamp], to name a picture whose filename isn't known. */
        private fun captureLabel(timestamp: String?): String? =
            timestamp?.takeIf { it.length >= TIMESTAMP_TO_MINUTE }?.take(TIMESTAMP_TO_MINUTE)?.replace('T', ' ')

        /** Length of an ISO timestamp up to the minute: `YYYY-MM-DDTHH:MM`. */
        private const val TIMESTAMP_TO_MINUTE = 16
    }
}
