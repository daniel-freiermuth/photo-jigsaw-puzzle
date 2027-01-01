package dev.daniel.jigsaw.ui

import dev.daniel.jigsaw.source.HttpResource
import dev.daniel.jigsaw.source.ImageId
import dev.daniel.jigsaw.source.ImageListStore
import dev.daniel.jigsaw.source.RemoteImage
import dev.daniel.jigsaw.source.SourceConfig
import dev.daniel.jigsaw.source.SourceId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

@OptIn(ExperimentalCoroutinesApi::class)
class GalleryFeedTest {
    @TempDir
    lateinit var tmp: File

    private val source = SourceConfig.ImmichShare(SourceId("im"), "Immich", "https://p/share/k")

    private fun remote(id: String) =
        RemoteImage(ImageId(id), id, HttpResource("https://p/$id"), HttpResource("https://p/$id"))

    private fun TestScope.store() = ImageListStore(
        File(tmp, "listings.json"),
        StandardTestDispatcher(testScheduler),
    )

    /** A feed whose single source answers via [list]; times are the test's virtual milliseconds. */
    private fun TestScope.feed(list: suspend (SourceConfig) -> List<RemoteImage>) = GalleryFeed(
        scope = backgroundScope,
        sources = { listOf(source) },
        imageLists = store(),
        clock = { testScheduler.currentTime },
        list = list,
    )

    @Test
    fun `while visible the gallery is relisted every minute, while hidden never`() = runTest {
        val listedAt = mutableListOf<Long>()
        val feed = feed {
            listedAt += testScheduler.currentTime
            listOf(remote("a"))
        }

        val visible = launch { feed.keepFresh() }
        advanceTimeBy(150_000)
        assertEquals(listOf(0L, 60_000L, 120_000L), listedAt)

        visible.cancel()
        advanceTimeBy(300_000)
        assertEquals(3, listedAt.size)

        // Back after five minutes away: listed at once.
        val again = launch { feed.keepFresh() }
        runCurrent()
        assertEquals(450_000L, listedAt.last())
        again.cancel()
    }

    @Test
    fun `coming back within the minute waits until the list is a minute old`() = runTest {
        val listedAt = mutableListOf<Long>()
        val feed = feed {
            listedAt += testScheduler.currentTime
            emptyList()
        }

        val first = launch { feed.keepFresh() }
        advanceTimeBy(20_000)
        first.cancel()
        advanceTimeBy(20_000)

        val back = launch { feed.keepFresh() }
        advanceTimeBy(19_000)
        assertEquals(listOf(0L), listedAt)
        advanceTimeBy(2_000)
        assertEquals(listOf(0L, 60_000L), listedAt)
        back.cancel()
    }

    @Test
    fun `after a source is added the gallery is relisted as soon as it is visible again`() = runTest {
        val listedAt = mutableListOf<Long>()
        val feed = feed {
            listedAt += testScheduler.currentTime
            emptyList()
        }

        val first = launch { feed.keepFresh() }
        advanceTimeBy(5_000)
        first.cancel()
        feed.invalidate()
        advanceTimeBy(5_000)

        val back = launch { feed.keepFresh() }
        runCurrent()
        assertEquals(listOf(0L, 10_000L), listedAt)
        back.cancel()
    }

    @Test
    fun `a source added while a listing is still running is listed as soon as the gallery is visible`() = runTest {
        val added = SourceConfig.ImmichShare(SourceId("im2"), "Immich 2", "https://p/share/k2")
        var sources = listOf(source)
        val slowAnswer = CompletableDeferred<List<RemoteImage>>()
        val listed = mutableListOf<SourceId>()
        val feed = GalleryFeed(
            scope = backgroundScope,
            sources = { sources },
            imageLists = store(),
            clock = { testScheduler.currentTime },
            list = {
                listed += it.id
                if (it == source) slowAnswer.await() else listOf(remote("new"))
            },
        )

        // The gallery is left while the first source is still being listed.
        val first = launch { feed.keepFresh() }
        runCurrent()
        first.cancel()
        sources = listOf(source, added)
        feed.invalidate()
        slowAnswer.complete(listOf(remote("old")))
        runCurrent()

        val back = launch { feed.keepFresh() }
        advanceTimeBy(5_000)
        assertEquals(true, added.id in listed)
        assertEquals(
            setOf("old", "new"),
            (feed.state as Load.Ready).value.images.map { it.image.id.value }.toSet(),
        )
        back.cancel()
    }

    @Test
    fun `a source added while a listing is blocked in a source is listed without waiting for it`() = runTest {
        val added = SourceConfig.ImmichShare(SourceId("im2"), "Immich 2", "https://p/share/k2")
        var sources = listOf(source)
        // Like OkHttp's execute() on the I/O thread: blocks a thread and ignores coroutine cancellation.
        val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val slowServerAsked = CountDownLatch(1)
        val slowServer = CountDownLatch(1)
        val listed = mutableListOf<SourceId>()
        val feed = GalleryFeed(
            scope = backgroundScope,
            sources = { sources },
            imageLists = store(),
            clock = { testScheduler.currentTime },
            list = {
                listed += it.id
                if (it == source) {
                    withContext(io) {
                        slowServerAsked.countDown()
                        slowServer.await()
                    }
                }
                emptyList()
            },
        )

        try {
            // The gallery is left while the first source is still being listed.
            val first = launch { feed.keepFresh() }
            runCurrent()
            slowServerAsked.await()
            first.cancel()
            sources = listOf(source, added)
            feed.invalidate()

            val back = launch { feed.keepFresh() }
            advanceTimeBy(5_000)
            assertEquals(true, added.id in listed)
            back.cancel()
        } finally {
            slowServer.countDown()
            io.close()
        }
    }

    @Test
    fun `the first source added is loading, not empty, until it is listed`() = runTest {
        var sources = emptyList<SourceConfig>()
        val answer = CompletableDeferred<List<RemoteImage>>()
        val feed = GalleryFeed(
            scope = backgroundScope,
            sources = { sources },
            imageLists = store(),
            clock = { testScheduler.currentTime },
            list = { answer.await() },
        )
        val first = launch { feed.keepFresh() }
        runCurrent()
        first.cancel()
        assertEquals(Load.Ready(GalleryContent(emptyList(), emptyList())), feed.state)

        sources = listOf(source)
        feed.invalidate()
        val back = launch { feed.keepFresh() }
        runCurrent()
        assertEquals(Load.Loading, feed.state)

        // Listed and really empty: now it says so.
        answer.complete(emptyList())
        runCurrent()
        assertEquals(Load.Ready(GalleryContent(emptyList(), emptyList())), feed.state)
        back.cancel()
    }

    @Test
    fun `a source not listed yet is loading, not empty, once the only listed one is removed`() = runTest {
        val added = SourceConfig.ImmichShare(SourceId("im2"), "Immich 2", "https://p/share/k2")
        var sources = listOf(source)
        val feed = GalleryFeed(
            scope = backgroundScope,
            sources = { sources },
            imageLists = store(),
            clock = { testScheduler.currentTime },
            list = { listOf(remote("a")) },
        )
        feed.refresh()
        runCurrent()

        sources = listOf(source, added)
        feed.invalidate()
        assertEquals(listOf("a"), (feed.state as Load.Ready).value.images.map { it.image.id.value })

        sources = listOf(added)
        feed.forgetSource(source.id)
        assertEquals(Load.Loading, feed.state)
    }

    @Test
    fun `a source that failed before a restart is loading, not empty, once the only other one is removed`() = runTest {
        val down = SourceConfig.ImmichShare(SourceId("down"), "Down", "https://p/share/down")
        var sources = listOf(source, down)
        fun start(list: suspend (SourceConfig) -> List<RemoteImage>) = GalleryFeed(
            scope = backgroundScope,
            sources = { sources },
            imageLists = store(),
            clock = { testScheduler.currentTime },
            list = list,
        )
        start { if (it == down) throw IOException("offline") else listOf(remote("a")) }.refresh()
        runCurrent()

        // Restarted: the saved list shows while the server that was down is asked again.
        val answer = CompletableDeferred<List<RemoteImage>>()
        val feed = start { answer.await() }
        val first = launch { feed.keepFresh() }
        runCurrent()
        first.cancel()
        assertEquals(listOf("a"), (feed.state as Load.Ready).value.images.map { it.image.id.value })

        sources = listOf(down)
        feed.forgetSource(source.id)
        val back = launch { feed.keepFresh() }
        runCurrent()
        assertEquals(Load.Loading, feed.state)
        back.cancel()
    }

    @Test
    fun `a source listed but not shown yet is loading, not empty, once the only shown one is removed`() = runTest {
        val added = SourceConfig.ImmichShare(SourceId("im2"), "Immich 2", "https://p/share/k2")
        var sources = listOf(source)
        val feed = GalleryFeed(
            scope = backgroundScope,
            sources = { sources },
            imageLists = store(),
            clock = { testScheduler.currentTime },
            list = { listOf(remote("a")) },
            beforeShow = { content -> if (content.images.any { it.source == added }) awaitCancellation() },
        )
        feed.refresh()
        runCurrent()

        sources = listOf(source, added)
        feed.invalidate()
        feed.refresh()
        runCurrent()
        sources = listOf(added)
        feed.forgetSource(source.id)
        assertEquals(Load.Loading, feed.state)
    }

    @Test
    fun `the saved list is shown while the sources are still being asked`() = runTest {
        store().save(mapOf(source.id to listOf(remote("saved"))))
        val answer = CompletableDeferred<List<RemoteImage>>()
        val feed = feed { answer.await() }

        val visible = launch { feed.keepFresh() }
        runCurrent()
        assertEquals(listOf("saved"), (feed.state as Load.Ready).value.images.map { it.image.id.value })

        answer.complete(listOf(remote("fresh")))
        runCurrent()
        assertEquals(listOf("fresh"), (feed.state as Load.Ready).value.images.map { it.image.id.value })
        visible.cancel()
    }

    @Test
    fun `a removed source that failed to list is no longer reported as failing`() = runTest {
        val broken = SourceConfig.ImmichShare(SourceId("bad"), "Broken", "https://p/share/bad")
        var sources = listOf(source, broken)
        val feed = GalleryFeed(
            scope = backgroundScope,
            sources = { sources },
            imageLists = store(),
            clock = { testScheduler.currentTime },
            list = { if (it == broken) throw IOException("wrong password") else listOf(remote("a")) },
        )

        feed.refresh()
        runCurrent()
        assertEquals(listOf("Broken"), (feed.state as Load.Ready).value.failures.map { it.label })

        sources = listOf(source)
        feed.forgetSource(broken.id)
        val visible = launch { feed.keepFresh() }
        advanceTimeBy(30_000)
        assertEquals(emptyList<SourceFailure>(), (feed.state as Load.Ready).value.failures)
        visible.cancel()
    }
}
