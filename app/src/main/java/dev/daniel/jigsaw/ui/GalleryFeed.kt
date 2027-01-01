package dev.daniel.jigsaw.ui

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.daniel.jigsaw.puzzle.PuzzleKey
import dev.daniel.jigsaw.source.ImageListStore
import dev.daniel.jigsaw.source.RemoteImage
import dev.daniel.jigsaw.source.SourceConfig
import dev.daniel.jigsaw.source.SourceId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException

/**
 * One timeline across all sources: newest [RemoteImage.takenAt] first; images without a date go
 * last. The sort is stable, so ties and undated images keep their source order.
 */
fun List<GalleryImage>.newestFirst(): List<GalleryImage> =
    sortedWith(compareByDescending(nullsFirst()) { it.image.takenAt })

/** A source (by [sourceId]) that couldn't be listed, and why. */
data class SourceFailure(val sourceId: SourceId, val label: String, val reason: UiText)

/** Images from every source (fresh or last known), plus a failure for each source that didn't answer. */
data class GalleryContent(val images: List<GalleryImage>, val failures: List<SourceFailure>)

/** The listings to keep per source id, and the gallery they make up. */
data class MergedListings(val listings: Map<SourceId, List<RemoteImage>>, val content: GalleryContent)

/**
 * Combines one listing attempt per source ([results], parallel to [sources]; null = not attempted)
 * with the [previous] listings: a source that answered shows its new images, one that failed or
 * wasn't asked keeps its previous ones. Sources no longer configured are dropped. A new listing
 * repeating a picture id keeps only the first, as [ImageListStore.decode] does for saved ones: the
 * gallery keys its grid by source and picture id, and two items with one key crash it.
 */
fun mergeListings(
    sources: List<SourceConfig>,
    results: List<Result<List<RemoteImage>>?>,
    previous: Map<SourceId, List<RemoteImage>>,
): MergedListings {
    val listings = sources.zip(results).associate { (source, result) ->
        source.id to (result?.getOrNull()?.distinctBy { it.id } ?: previous[source.id].orEmpty())
    }
    val images = sources.flatMap { source -> listings.getValue(source.id).map { GalleryImage(source, it) } }
    val failures = sources.zip(results).mapNotNull { (source, result) ->
        result?.exceptionOrNull()?.let {
            SourceFailure(sourceId = source.id, label = source.label, reason = it.toUiText())
        }
    }
    return MergedListings(listings, GalleryContent(images.newestFirst(), failures))
}

/**
 * The gallery's images and how they stay current. While [keepFresh] runs — only while the gallery
 * is on screen — the list is never older than [MAX_AGE_MS]; when nobody looks, nothing is listed.
 * Every source is listed concurrently; one that can't be reached keeps its last known images, and
 * each source's latest listing is saved so the gallery appears at once on the next start.
 */
@Suppress("LongParameterList") // Each one is a seam the view model wires up; the last two have defaults.
class GalleryFeed(
    private val scope: CoroutineScope,
    private val sources: () -> List<SourceConfig>,
    private val imageLists: ImageListStore,
    /** Monotonic milliseconds. */
    private val clock: () -> Long,
    private val list: suspend (SourceConfig) -> List<RemoteImage>,
    /** Runs before new content is shown (the gallery tiles are read from the saved puzzles here). */
    private val beforeShow: suspend (GalleryContent) -> Unit = {},
    /**
     * False while the stored sources couldn't be read: [sources] then isn't all of them, so the saved
     * listings are left alone instead of being replaced by those of the sources it does hold.
     */
    private val sourcesRead: () -> Boolean = { true },
) {
    var state by mutableStateOf<Load<GalleryContent>>(Load.Loading)
        private set

    /** True during a refresh the user asked for; automatic ones run without a progress indicator. */
    var refreshing by mutableStateOf(false)
        private set

    private var job: Job? = null

    /** The images shown, per source id: the latest listing that succeeded (or the saved one). */
    private var listings: Map<SourceId, List<RemoteImage>> = emptyMap()

    /** [clock] time the shown list was fetched; null when a refresh is due right away. */
    private var refreshedAt: Long? = null

    /** Shows the saved listings; started once, by the first [find] or listing that needs them. */
    private var saved: Deferred<Unit>? = null

    /** Lists the sources now, with progress shown (⟳, pull to refresh). */
    fun refresh() {
        start(showProgress = true)
    }

    /**
     * Refreshes whenever the list is due, until cancelled. Run it exactly while the gallery is
     * visible: coming back to it refreshes at once if the list is older than [MAX_AGE_MS] (or was never
     * loaded), otherwise when it reaches that age. A refresh still running when it is cancelled
     * finishes; none is started afterwards.
     */
    suspend fun keepFresh() {
        while (true) {
            // An abandoned listing is not waited for: its blocking network calls ignore cancellation.
            job?.takeUnless { it.isCancelled }?.join()
            val fetched = refreshedAt
            val wait = if (fetched == null) 0L else fetched + MAX_AGE_MS - clock()
            if (wait > 0) delay(wait) else start(showProgress = false).join()
        }
    }

    /**
     * The sources changed (one was added): refresh as soon as the gallery is visible. A listing in
     * flight is abandoned, as it lists the old sources and would mark the gallery fresh.
     */
    fun invalidate() {
        job?.cancel()
        refreshing = false
        refreshedAt = null
        loadingIfUnknown()
    }

    /**
     * Drops a removed source's images and failure now; any listing in flight is abandoned, as it would
     * bring them back.
     */
    fun forgetSource(id: SourceId) {
        if (job?.isActive == true) invalidate()
        listings = listings - id
        (state as? Load.Ready)?.value?.let { content ->
            state = Load.Ready(
                content.copy(
                    images = content.images.filterNot { it.source.id == id },
                    failures = content.failures.filterNot { it.sourceId == id },
                ),
            )
        }
        loadingIfUnknown()
    }

    /**
     * With nothing to show and a refresh due right away, the gallery is loading: it isn't known to be empty.
     * An empty entry in [listings] doesn't tell, as a source that failed, maybe before a restart, has one too.
     */
    private fun loadingIfUnknown() {
        val content = (state as? Load.Ready)?.value ?: return
        val nothingToShow = content.images.isEmpty() && content.failures.isEmpty()
        if (nothingToShow && refreshedAt == null) state = Load.Loading
    }

    /**
     * The image under [key]: from the gallery on show or, before it was first shown, from the saved
     * listings, which then become the gallery (as a puzzle restored after the process was killed needs:
     * "another image" picks from it). Lists no source.
     */
    suspend fun find(key: PuzzleKey): GalleryImage? {
        if (state !is Load.Ready) showSaved()
        return (state as? Load.Ready)?.value?.images?.find { it.puzzleKey == key }
    }

    /**
     * Shows the saved listings unless something was shown already. Runs once and is shared, so a [find]
     * and a listing in flight never both read them, nor does the saved list replace a fresher one.
     */
    private suspend fun showSaved() {
        val load = saved ?: scope.async {
            val current = sources()
            val loaded = imageLists.load()
            if (state !is Load.Ready) {
                listings = loaded
                if (current.any { loaded[it.id].orEmpty().isNotEmpty() }) {
                    show(mergeListings(current, current.map { null }, loaded).content)
                }
            }
        }.also { saved = it }
        load.await()
    }

    private fun start(showProgress: Boolean): Job {
        job?.cancel()
        val current = sources()
        refreshing = showProgress
        return scope.launch {
            if (state !is Load.Ready) showSaved()
            val results = current.map { source ->
                async {
                    try {
                        Result.success(list(source))
                    } catch (e: IOException) {
                        Result.failure(e)
                    }
                }
            }.awaitAll()
            val merged = mergeListings(current, results, listings)
            listings = merged.listings
            show(merged.content)
            refreshing = false
            refreshedAt = clock()
            if (sourcesRead()) {
                try {
                    imageLists.save(merged.listings)
                } catch (e: IOException) {
                    // Only costs the instant start next time.
                    Log.w(TAG, "Could not save gallery listings", e)
                }
            }
        }.also { job = it }
    }

    private suspend fun show(content: GalleryContent) {
        beforeShow(content)
        state = Load.Ready(content)
    }

    companion object {
        /** The gallery on screen is never older than this. */
        const val MAX_AGE_MS = 60_000L
        private const val TAG = "GalleryFeed"
    }
}
