package dev.daniel.jigsaw.ui

import dev.daniel.jigsaw.source.HttpResource
import dev.daniel.jigsaw.source.ImageId
import dev.daniel.jigsaw.source.RemoteImage
import dev.daniel.jigsaw.source.SourceConfig
import dev.daniel.jigsaw.source.SourceId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class GalleryOrderTest {
    private val holidays = SourceConfig.ImmichShare(SourceId("ho"), "Holidays", "https://p/share/h")
    private val immich = SourceConfig.ImmichShare(SourceId("im"), "Immich", "https://p/share/k")

    private fun image(source: SourceConfig, id: String, takenAt: Long?) =
        GalleryImage(source, remote(id, takenAt))

    private fun remote(id: String, takenAt: Long?) =
        RemoteImage(ImageId(id), id, HttpResource(id), HttpResource(id), takenAt)

    @Test
    fun `images from all sources interleave newest first, undated ones last in source order`() {
        val merged = listOf(
            image(holidays, "ho-old", 100),
            image(holidays, "ho-undated-1", null),
            image(holidays, "ho-new", 400),
            image(immich, "im-mid", 300),
            image(immich, "im-undated-2", null),
            image(immich, "im-older", 200),
        )
        assertEquals(
            listOf("ho-new", "im-mid", "im-older", "ho-old", "ho-undated-1", "im-undated-2"),
            merged.newestFirst().map { it.image.id.value },
        )
    }

    @Test
    fun `a source that fails keeps its last known images and is reported, removed sources disappear`() {
        val more = SourceConfig.ImmichShare(SourceId("u"), "Immich 2", "https://e/share/k2")
        val previous = mapOf(
            holidays.id to listOf(remote("ho-old", 100)),
            immich.id to listOf(remote("im-stale", 200)),
            SourceId("gone") to listOf(remote("gone-1", 999)),
        )
        val merged = mergeListings(
            sources = listOf(holidays, immich, more),
            results = listOf(
                Result.success(listOf(remote("ho-new", 300))),
                Result.failure(java.net.UnknownHostException("p")),
                null,
            ),
            previous = previous,
        )
        assertEquals(listOf("ho-new", "im-stale"), merged.content.images.map { it.image.id.value })
        assertEquals(listOf("Immich"), merged.content.failures.map { it.label })
        assertEquals(setOf(holidays.id, immich.id, more.id), merged.listings.keys)
        assertEquals(listOf("im-stale"), merged.listings.getValue(immich.id).map { it.id.value })
    }

    @Test
    fun `a fresh listing that repeats a picture id keeps only its first, so grid keys stay unique`() {
        fun remote(id: String, name: String) =
            RemoteImage(ImageId(id), name, HttpResource(name), HttpResource(name), 100)
        val merged = mergeListings(
            sources = listOf(holidays),
            results = listOf(Result.success(listOf(remote("x.jpg", "first"), remote("x.jpg", "second")))),
            previous = emptyMap(),
        )
        assertEquals(listOf("first"), merged.content.images.map { it.image.name })
        assertEquals(listOf("first"), merged.listings.getValue(holidays.id).map { it.name })
    }
}
