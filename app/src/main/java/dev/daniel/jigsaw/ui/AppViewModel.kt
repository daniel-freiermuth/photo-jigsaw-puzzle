package dev.daniel.jigsaw.ui

import android.app.Application
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.core.net.toUri
import androidx.datastore.core.DataStore
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dev.daniel.jigsaw.AppConfig
import dev.daniel.jigsaw.WireJson
import dev.daniel.jigsaw.appConfig
import dev.daniel.jigsaw.puzzle.BitmapPicture
import dev.daniel.jigsaw.puzzle.CutPuzzle
import dev.daniel.jigsaw.puzzle.Grid
import dev.daniel.jigsaw.puzzle.JigsawCut
import dev.daniel.jigsaw.puzzle.PieceCount
import dev.daniel.jigsaw.puzzle.PuzzleKey
import dev.daniel.jigsaw.puzzle.PuzzlePicture
import dev.daniel.jigsaw.puzzle.PuzzleSettings
import dev.daniel.jigsaw.puzzle.PuzzleStore
import dev.daniel.jigsaw.puzzle.SavedPuzzle
import dev.daniel.jigsaw.puzzle.cutNew
import dev.daniel.jigsaw.puzzle.cutSaved
import dev.daniel.jigsaw.puzzle.decodeSampled
import dev.daniel.jigsaw.source.ImageListStore
import dev.daniel.jigsaw.source.ImageResource
import dev.daniel.jigsaw.source.ImageSource
import dev.daniel.jigsaw.source.RemoteImage
import dev.daniel.jigsaw.source.SourceConfig
import dev.daniel.jigsaw.source.SourceId
import dev.daniel.jigsaw.source.read
import dev.daniel.jigsaw.source.toImageSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import java.io.File
import java.io.IOException
import kotlin.random.Random

/**
 * Where the app is; the gallery is always beneath the other two. Serializable, so the screen on show
 * survives the process being killed in the background.
 */
@Serializable
sealed interface Screen {
    @Serializable
    data object Gallery : Screen

    @Serializable
    data object Settings : Screen

    /**
     * By key, not image: the image holds the source's config (an Immich share key, for one), which stays
     * out of the saved instance state. Restored, the key is looked up in the gallery's listings again.
     */
    @Serializable
    data class Puzzle(val key: PuzzleKey) : Screen
}

sealed interface Load<out T> {
    data object Loading : Load<Nothing>
    data class Failed(val reason: UiText) : Load<Nothing>
    data class Ready<T>(val value: T) : Load<T>
}

/** What [AppViewModel.addSource] did with a source. */
sealed interface AddSourceResult {
    data object Added : AddSourceResult

    /** The link or folder isn't one of the source's kind: the user has to change it. */
    data object Invalid : AddSourceResult

    /** The folder is fine, but its provider refused to keep read access across restarts. */
    data object FolderAccessDenied : AddSourceResult
}

/** An image plus the source it came from; ids are only unique within one source. */
data class GalleryImage(val source: SourceConfig, val image: RemoteImage) {
    /** Plain-string id, for list item keys (which must be Bundle-saveable) and [seed]. */
    val key get() = "${source.id.value}/${image.id.value}"

    val puzzleKey get() = PuzzleKey(sourceId = source.id, imageId = image.id)

    /** Seed of the puzzle a first opening cuts and scatters, so the untouched gallery tile can show it ahead. */
    val seed get() = key.hashCode().toLong()
}

/** What the puzzle screen shows for an image. */
sealed interface PuzzleContent {
    class Playing(val game: PuzzleGame) : PuzzleContent

    /** Solved earlier: just the picture. */
    class Finished(val picture: ImageBitmap) : PuzzleContent
}

/**
 * A puzzle in progress. [seed] regenerates the same cut on resume. [random] made the cut; the starting
 * scatter continues it, so a new puzzle is laid out exactly like its untouched gallery tile.
 * [version] bumps on every board mutation so Compose redraws. [scattered] is false until the pieces
 * got their starting positions.
 */
class PuzzleGame(
    val image: GalleryImage,
    val seed: Long,
    /** The piece count setting this puzzle was cut for. */
    val pieces: PieceCount,
    val cut: CutPuzzle,
    val random: Random,
    var scattered: Boolean,
) {
    var version by mutableIntStateOf(0)
    var showHint by mutableStateOf(false)
    var solved by mutableStateOf(false)

    /** The pieces of the group being dragged, drawn lifted; empty when nothing is. */
    var lifted by mutableStateOf(emptySet<Int>())
}

// Everything after savedState is a test seam with the production default: the system creates it from app and
// savedState alone.
@Suppress("LongParameterList")
class AppViewModel @JvmOverloads constructor(
    app: Application,
    /** Keeps [screen] across the process being killed in the background. */
    private val savedState: SavedStateHandle,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    /** Monotonic milliseconds, for deciding when the gallery is due for a refresh. */
    clock: () -> Long = SystemClock::elapsedRealtime,
    /** Reads a puzzle's picture or thumbnail; blocking, run on [ioDispatcher]. */
    private val fetchImage: (ImageResource) -> ByteArray = { it.read(app.contentResolver) },
    /** Decodes downloaded bytes to at most the given longest side; CPU-heavy, run on [computeDispatcher]. */
    private val decodePicture: (ByteArray, Int) -> PuzzlePicture = { bytes, maxSide ->
        BitmapPicture(decodeSampled(bytes, maxSide))
    },
    /** The stored sources and settings. */
    private val configStore: DataStore<AppConfig> = app.appConfig,
    /** Opens a source to list it; throws [IllegalArgumentException] if the config isn't one of its kind. */
    private val openSource: (SourceConfig) -> ImageSource = { it.toImageSource(app.contentResolver) },
    /** Keeps read access to a picked folder tree URI across restarts; throws [SecurityException] if refused. */
    private val keepFolderAccess: (String) -> Unit = {
        app.contentResolver.takePersistableUriPermission(it.toUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
    },
) : AndroidViewModel(app) {
    private val puzzles = PuzzleStore(File(app.filesDir, "puzzles"))

    /** All puzzle-file access runs here, one at a time, so a load always sees the latest save. */
    private val puzzleIo = ioDispatcher.limitedParallelism(1)

    /** False until the stored [sources] and [settings] are read; until then they are empty and the defaults. */
    var loaded by mutableStateOf(false)
        private set
    var sources by mutableStateOf(emptyList<SourceConfig>())
        private set

    /** The screen on show; every change is written to [savedState]. */
    private var shown by mutableStateOf(restoredScreen())
    var screen: Screen
        get() = shown
        private set(value) {
            shown = value
            savedState[SCREEN] = WireJson.encodeToString<Screen>(value)
        }

    /** The screens to go back through, [screen] last. */
    val backStack: List<Screen>
        get() = if (screen == Screen.Gallery) listOf(screen) else listOf(Screen.Gallery, screen)

    /** The image of the [Screen.Puzzle] on show; null while a restored one is still being looked up. */
    var puzzleImage by mutableStateOf<GalleryImage?>(null)
        private set

    var puzzle by mutableStateOf<Load<PuzzleContent>>(Load.Loading)
        private set

    /** Saved puzzle state per [GalleryImage.puzzleKey], for the gallery tiles; absent means never opened. */
    var tiles by mutableStateOf<Map<PuzzleKey, SavedPuzzle>>(emptyMap())
        private set

    var settings by mutableStateOf(PuzzleSettings())
        private set

    private var puzzleJob: Job? = null

    /** Counts [saveCurrentPuzzle] calls, so a failed save can tell whether a later one superseded it. */
    private var saves = 0

    /** True once the stored sources were read; after a failed read, [sources] holds only those added since. */
    private var sourcesRead = false

    /** The gallery's images, kept current while it is on screen. */
    val feed = GalleryFeed(
        scope = viewModelScope,
        sources = { sources },
        imageLists = ImageListStore(File(app.filesDir, "gallery/listings.json"), ioDispatcher),
        clock = clock,
        list = { openSource(it).listImages() },
        beforeShow = { content ->
            tiles = withContext(puzzleIo) {
                content.images.mapNotNull { image ->
                    puzzles.load(image.puzzleKey)?.let { image.puzzleKey to it }
                }.toMap()
            }
        },
        sourcesRead = { sourcesRead },
    )

    init {
        viewModelScope.launch {
            val stored = try {
                configStore.data.first()
            } catch (e: IOException) {
                Log.w(TAG, "Could not read the stored sources and settings, starting without", e)
                null
            }
            if (stored != null) {
                sources = stored.sources
                settings = stored.settings
            }
            // Not after a failed read or from a corrupt file: that would delete the saves of every source.
            if (stored != null && stored.sourcesRead) {
                sourcesRead = true
                // Sources dropped on load (types an update removed) never pass through removeSource. Queued
                // before anything can be added, so it runs before any save of a source added from here on.
                // Not once a corrupt file was saved over: the saves of the sources it held would go.
                if (stored.unreadable == null) {
                    val kept = stored.sources.map { it.id }
                    launch(puzzleIo) { puzzles.keepOnlySources(kept) }
                }
            }
            loaded = true
            (screen as? Screen.Puzzle)?.let { reopen(it.key) }
        }
    }

    private fun restoredScreen(): Screen = savedState.get<String>(SCREEN)?.let {
        try {
            WireJson.decodeFromString<Screen>(it)
        } catch (e: SerializationException) {
            // Saved by another version of the app: start where a fresh start does.
            Log.w(TAG, "Could not restore the screen (${e::class.simpleName})")
            null
        }
    } ?: Screen.Gallery

    /**
     * Opens the puzzle under [key] that was on show when the process was killed, once its image is found in
     * the gallery's saved listings; the gallery if it is gone (source removed, picture no longer listed).
     * Runs as [puzzleJob], so going back meanwhile stops it.
     */
    private fun reopen(key: PuzzleKey) {
        puzzleJob = viewModelScope.launch {
            val image = feed.find(key)
            // openImage cancels this job, which has nothing left to suspend on, and starts the load as the next.
            if (image != null) openImage(image) else screen = Screen.Gallery
        }
    }

    /**
     * Applies [change] (e.g. `{ it.copy(snapToBoard = true) }`) to the settings on screen and, separately, to
     * the stored ones, so a change to one setting never overwrites the others on disk with what is on screen.
     */
    fun updateSettings(change: (PuzzleSettings) -> PuzzleSettings) {
        settings = change(settings)
        persist { it.copy(settings = change(it.settings)) }
    }

    /**
     * Stores [transform] of the stored config; the state on screen already shows the change. Applied to what
     * is on disk, not to the state on screen, so nothing stored is lost after a failed read. Finishes even
     * when the view model is cleared right after, and writes land in call order.
     */
    private fun persist(transform: (AppConfig) -> AppConfig) {
        viewModelScope.launch {
            withContext(NonCancellable) {
                try {
                    configStore.updateData(transform)
                } catch (e: IOException) {
                    // Nothing to show: the change stays in effect until the app is closed.
                    Log.w(TAG, "Could not save the sources and settings", e)
                }
            }
        }
    }

    /**
     * Validates [config] (link shape or folder) and saves it if it is a source of that kind.
     * A folder's read access is kept across restarts until the source is removed.
     */
    fun addSource(config: SourceConfig): AddSourceResult {
        val result = acceptSource(config)
        if (result == AddSourceResult.Added) {
            sources = sources + config
            persist { it.copy(sources = it.sources + config) }
            feed.invalidate()
        }
        return result
    }

    /** Checks [config] and, for a folder, keeps its read access; only the grant throws [SecurityException]. */
    private fun acceptSource(config: SourceConfig): AddSourceResult = try {
        openSource(config).let { } // Called only to validate; the opened source is discarded.
        if (config is SourceConfig.LocalFolder) keepFolderAccess(config.uri)
        AddSourceResult.Added
    } catch (_: IllegalArgumentException) {
        // Not logged: the message holds the link, and an Immich link's key grants access to the album.
        AddSourceResult.Invalid
    } catch (e: SecurityException) {
        Log.w(TAG, "The folder's provider refused to keep read access", e)
        AddSourceResult.FolderAccessDenied
    }

    fun removeSource(id: SourceId) {
        val removed = sources.find { it.id == id } ?: return
        sources = sources - removed
        persist { stored -> stored.copy(sources = stored.sources.filterNot { it.id == id }) }
        val folder = (removed as? SourceConfig.LocalFolder)?.uri
        if (folder != null && sources.none { it is SourceConfig.LocalFolder && it.uri == folder }) releaseFolder(folder)
        tiles = tiles.filterKeys { it.sourceId != id }
        feed.forgetSource(id)
        viewModelScope.launch(puzzleIo) { puzzles.clearSource(id) }
    }

    private fun releaseFolder(uri: String) {
        try {
            getApplication<Application>().contentResolver
                .releasePersistableUriPermission(uri.toUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: SecurityException) {
            // Already gone (e.g. revoked in the system settings): nothing left to release.
            Log.w(TAG, "Folder access was already released", e)
        }
    }

    fun openSettings() {
        screen = Screen.Settings
    }

    /** Opens [image]'s puzzle where it was left, the finished picture if solved, or a new puzzle. */
    fun openImage(image: GalleryImage) = openImage(image, newSeed = image.seed)

    /** Like [openImage], cutting a new puzzle from [newSeed] if there is none to resume. */
    private fun openImage(image: GalleryImage, newSeed: Long) {
        saveCurrentPuzzle()
        screen = Screen.Puzzle(image.puzzleKey)
        puzzleImage = image
        puzzleJob?.cancel()
        puzzle = Load.Loading
        puzzleJob = viewModelScope.launch {
            puzzle = try {
                Load.Ready(loadPuzzle(image, newSeed))
            } catch (e: IOException) {
                Load.Failed(e.toUiText())
            }
        }
    }

    /** Starts a puzzle for another random image of the gallery. */
    fun openRandomImage() {
        val images = (feed.state as? Load.Ready)?.value?.images ?: return
        val current = (screen as? Screen.Puzzle)?.key
        val pool = images.filter { it.puzzleKey != current }.ifEmpty { images }
        if (pool.isNotEmpty()) openImage(pool.random())
    }

    /** Forgets the current image's puzzle (solved or not) and cuts a fresh one. */
    fun restartPuzzle() {
        val onScreen = puzzleImage ?: return
        // The gallery may have relisted the picture since it was opened (e.g. edited, so with a new revision).
        val image = (feed.state as? Load.Ready)?.value?.images?.find { it.puzzleKey == onScreen.puzzleKey } ?: onScreen
        puzzle = Load.Loading // so openImage doesn't save the state being discarded
        tiles = tiles - image.puzzleKey
        viewModelScope.launch(puzzleIo) { puzzles.clear(image.puzzleKey) }
        openImage(image, newSeed = Random.nextLong())
    }

    /**
     * Persists the board of the puzzle on screen. Called after every move so progress survives the
     * app being killed; a solved puzzle is stored as just "solved".
     */
    fun saveCurrentPuzzle() {
        val game = ((puzzle as? Load.Ready)?.value as? PuzzleContent.Playing)?.game ?: return
        if (!game.scattered) return
        val board = game.cut.board
        val saved = if (board.isSolved) {
            SavedPuzzle.Solved
        } else {
            SavedPuzzle.InProgress(board.grid, game.seed, board.snapshot, game.pieces)
        }
        val image = game.image
        val key = image.puzzleKey
        // The gallery renders its tile from this state, so it is current even before the write lands.
        tiles = tiles + (key to saved)
        val save = ++saves
        viewModelScope.launch {
            val persisted = withContext(puzzleIo) {
                try {
                    puzzles.save(key, saved)
                    saved
                } catch (e: IOException) {
                    // Losing one save only costs the moves since the previous one; nothing to show the user.
                    Log.w(TAG, "Could not save puzzle ${image.key}", e)
                    puzzles.load(key)
                }
            }
            // Put the tile back to what is on disk, unless a later save, restart or reload replaced it.
            if (persisted !== saved && save == saves && tiles[key] === saved) {
                tiles = if (persisted == null) tiles - key else tiles + (key to persisted)
            }
        }
    }

    fun back() {
        when (screen) {
            is Screen.Puzzle -> {
                saveCurrentPuzzle()
                puzzleJob?.cancel()
                puzzle = Load.Loading
                puzzleImage = null
            }

            Screen.Settings, Screen.Gallery -> Unit
        }
        screen = Screen.Gallery
    }

    private suspend fun loadPuzzle(image: GalleryImage, newSeed: Long): PuzzleContent {
        // Read on the main thread: the settings in force when the puzzle was opened.
        val chosen = settings
        val saved = withContext(puzzleIo) { puzzles.load(image.puzzleKey) }
        val bytes = withContext(ioDispatcher) { fetchImage(image.image.full) }
        return withContext(computeDispatcher) {
            val picture = decodePicture(bytes, MAX_PUZZLE_SIDE)
            when (saved) {
                SavedPuzzle.Solved -> PuzzleContent.Finished(picture.asImageBitmap())

                is SavedPuzzle.InProgress -> saved.takeUnless { it.needsRecut(chosen) }
                    ?.let { resume(image, picture, it, chosen.rotatePieces) }
                    ?: newGame(image, bytes, picture, chosen, newSeed)

                null -> newGame(image, bytes, picture, chosen, newSeed)
            }
        }
    }

    private suspend fun newGame(
        image: GalleryImage,
        bytes: ByteArray,
        picture: PuzzlePicture,
        chosen: PuzzleSettings,
        seed: Long,
    ): PuzzleContent.Playing {
        val (cut, random) = picture.cutNew(chosen, seed, tileGrid(image, bytes, picture, chosen.pieces))
        return PuzzleContent.Playing(PuzzleGame(image, seed, chosen.pieces, cut, random, scattered = false))
    }

    /**
     * The grid [image]'s untouched gallery tile shows, which a new puzzle is cut into so it matches the tile.
     * The tile picks it from the thumbnail: a separately rounded rendition whose aspect can differ from
     * [picture]'s ([bytes] decoded) just enough to land [JigsawCut.gridFor] on another grid. [picture]
     * decides when the thumbnail can't be downloaded or decoded, so the puzzle still opens.
     */
    private suspend fun tileGrid(
        image: GalleryImage,
        bytes: ByteArray,
        picture: PuzzlePicture,
        pieces: PieceCount,
    ): Grid {
        val resource = image.image.thumbnail
        val thumbnail = try {
            val thumbnailBytes = if (resource == image.image.full) {
                bytes
            } else {
                withContext(ioDispatcher) { fetchImage(resource) }
            }
            decodePicture(thumbnailBytes, MAX_SIDE)
        } catch (e: IOException) {
            Log.w(TAG, "Could not load thumbnail of ${image.key}; grid follows the full picture", e)
            picture
        }
        return JigsawCut.gridFor(thumbnail.width, thumbnail.height, pieces)
    }

    /** A puzzle with nothing on the board yet takes on the current rotation setting. */
    private fun resume(
        image: GalleryImage,
        picture: PuzzlePicture,
        saved: SavedPuzzle.InProgress,
        rotatePieces: Boolean,
    ): PuzzleContent.Playing {
        val (cut, random) = picture.cutSaved(saved, rotatePieces)
        return PuzzleContent.Playing(PuzzleGame(image, saved.seed, saved.pieces, cut, random, scattered = true))
    }

    private companion object {
        const val TAG = "AppViewModel"
        const val SCREEN = "screen"
        const val MAX_PUZZLE_SIDE = 1600
    }
}
