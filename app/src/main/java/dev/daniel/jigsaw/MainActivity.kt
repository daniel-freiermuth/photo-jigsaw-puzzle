package dev.daniel.jigsaw

import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.ui.NavDisplay
import dev.daniel.jigsaw.ui.AppViewModel
import dev.daniel.jigsaw.ui.GalleryScreen
import dev.daniel.jigsaw.ui.Load
import dev.daniel.jigsaw.ui.PuzzleContent
import dev.daniel.jigsaw.ui.PuzzleScreen
import dev.daniel.jigsaw.ui.Screen
import dev.daniel.jigsaw.ui.SettingsScreen

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val language = AppLocale.current(this)
        setContent { AppTheme { App(language, onLanguageChange = { AppLocale.set(this, it) }, vm = vm) } }
    }
}

// Not private: called from the Activity's lambda, which would otherwise need a synthetic accessor.
@Composable
internal fun App(
    language: AppLanguage,
    onLanguageChange: (AppLanguage) -> Unit,
    vm: AppViewModel,
) {
    // Hoisted above NavDisplay, not saved by the gallery entry: an entry that leaves composition keeps only
    // what LazyGridState's saver holds (the first item's index), while a live state follows the first item's
    // key, so the same picture stays at the top when the list changes while a puzzle or Settings is on top.
    val galleryGrid = rememberLazyGridState()
    // Nothing to show before the sources and settings are read (one small file, off the main thread), so no
    // screen ever shows or edits the empty defaults in their place.
    if (!vm.loaded) return
    // Back pops vm.backStack; NavDisplay animates it, following a predictive back gesture as it goes.
    NavDisplay(
        backStack = vm.backStack,
        onBack = vm::back,
        entryProvider = entryProvider {
            entry<Screen.Gallery> {
                // Keeps the gallery current exactly while it is visible: on screen, app in the foreground.
                val lifecycle = LocalLifecycleOwner.current
                LaunchedEffect(lifecycle) {
                    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { vm.feed.keepFresh() }
                }
                GalleryScreen(
                    state = vm.feed.state,
                    tiles = vm.tiles,
                    settings = vm.settings,
                    gridState = galleryGrid,
                    refreshing = vm.feed.refreshing,
                    hasSources = vm.sources.isNotEmpty(),
                    onRefresh = vm.feed::refresh,
                    onOpenSettings = vm::openSettings,
                    onPick = vm::openImage,
                )
            }

            entry<Screen.Settings> {
                SettingsScreen(
                    sources = vm.sources,
                    onAdd = vm::addSource,
                    onRemove = vm::removeSource,
                    settings = vm.settings,
                    onSettingsChange = vm::updateSettings,
                    language = language,
                    onLanguageChange = onLanguageChange,
                    onBack = vm::back,
                )
            }

            entry<Screen.Puzzle> { key ->
                // Going back or to another image releases the puzzle at once, while this entry still animates
                // out: it keeps showing what it showed last.
                val last = remember { LastShown(title = "", state = Load.Loading) }
                if (vm.screen == key) {
                    last.title = vm.puzzleImage?.image?.name.orEmpty()
                    last.state = vm.puzzle
                }
                PuzzleScreen(
                    title = last.title,
                    state = last.state,
                    onBack = vm::back,
                    onAnotherImage = vm::openRandomImage,
                    onStartOver = vm::restartPuzzle,
                    onMoveEnd = vm::saveCurrentPuzzle,
                    snapToBoard = vm.settings.snapToBoard,
                    showSeams = vm.settings.showSeams,
                )
            }
        },
    )
}

/**
 * What a puzzle entry showed while it was on top. Not state: it changes only in a composition that reads the
 * view model's state anyway.
 */
private class LastShown(var title: String, var state: Load<PuzzleContent>)

@Composable
internal fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)

        dark -> darkColorScheme()

        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = colors, content = content)
}
