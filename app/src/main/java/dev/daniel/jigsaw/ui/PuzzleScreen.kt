package dev.daniel.jigsaw.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.daniel.jigsaw.R
import dev.daniel.jigsaw.puzzle.BoardLayout
import dev.daniel.jigsaw.puzzle.CanvasSpec
import dev.daniel.jigsaw.puzzle.CutPuzzle
import dev.daniel.jigsaw.puzzle.PieceImage
import dev.daniel.jigsaw.puzzle.PuzzleBoard
import dev.daniel.jigsaw.puzzle.Side
import dev.daniel.jigsaw.puzzle.boardLayout
import dev.daniel.jigsaw.puzzle.groupMembers
import dev.daniel.jigsaw.puzzle.isJoined
import dev.daniel.jigsaw.puzzle.keepAllReachable
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private const val BOARD_FILL_ALPHA = 0.06f
private const val BOARD_STROKE_ALPHA = 0.35f
private const val PIECE_OUTLINE_ALPHA = 0.5f
private const val HINT_ALPHA = 0.3f
private const val LIFT_SHADOW_ALPHA = 0.35f

/** Peak opacity of the accent wash over pieces that just snapped; their outline peaks fully opaque. */
private const val SNAP_GLOW_FILL_ALPHA = 0.45f
private const val SNAP_GLOW_MILLIS = 450

/** Fixed rather than from the theme, whose colours follow the wallpaper: the seams are meant to be green. */
private val SeamColor = Color(0xFF43A047)
private val SeamWidth = 2.dp

/** How far a dragged group's shadow falls, down and to the right. */
private val LiftShadowOffset = 4.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PuzzleScreen(
    title: String,
    state: Load<PuzzleContent>,
    onBack: () -> Unit,
    onAnotherImage: () -> Unit,
    onStartOver: () -> Unit,
    onMoveEnd: () -> Unit,
    snapToBoard: Boolean,
    showSeams: Boolean,
    modifier: Modifier = Modifier,
) {
    val content = (state as? Load.Ready)?.value
    Scaffold(
        modifier = modifier,
        topBar = {
            BackTopBar(title, onBack) { PuzzleActions(content, onStartOver) }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.Center) {
            when (state) {
                Load.Loading -> CircularProgressIndicator()

                is Load.Failed -> Text(
                    stringResource(R.string.puzzle_load_failed) + "\n" + state.reason.resolve(),
                    Modifier.padding(24.dp),
                )

                is Load.Ready -> when (val value = state.value) {
                    is PuzzleContent.Finished -> Image(
                        value.picture,
                        contentDescription = title,
                        modifier = Modifier.fillMaxSize().padding(12.dp),
                    )

                    is PuzzleContent.Playing -> {
                        PuzzleBoardView(value.game, snapToBoard, showSeams, onMoveEnd)
                        if (value.game.solved) {
                            SolvedCard(onBack, onAnotherImage, Modifier.align(Alignment.BottomCenter))
                        }
                    }
                }
            }
        }
    }
}

/** Top-bar actions: hint toggle and a menu with "Start over" while playing, "Play again" once solved. */
@Composable
private fun PuzzleActions(content: PuzzleContent?, onStartOver: () -> Unit) {
    when (content) {
        is PuzzleContent.Playing -> PlayingActions(content.game, onStartOver)

        // Solved: nothing to lose, so no confirmation.
        is PuzzleContent.Finished -> TextButton(
            onClick = onStartOver,
        ) { Text(stringResource(R.string.puzzle_play_again)) }

        null -> Unit
    }
}

@Composable
private fun PlayingActions(game: PuzzleGame, onStartOver: () -> Unit, modifier: Modifier = Modifier) {
    var menuOpen by remember { mutableStateOf(false) }
    var confirmStartOver by remember { mutableStateOf(false) }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { game.showHint = !game.showHint }) {
            Text(stringResource(if (game.showHint) R.string.puzzle_hide_hint else R.string.puzzle_hint))
        }
        Box {
            ResourceIconButton(R.drawable.ic_more_vert, R.string.puzzle_more_options, onClick = { menuOpen = true })
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.puzzle_start_over)) },
                    onClick = {
                        menuOpen = false
                        confirmStartOver = true
                    },
                )
            }
        }
        if (confirmStartOver) {
            AlertDialog(
                onDismissRequest = { confirmStartOver = false },
                title = { Text(stringResource(R.string.puzzle_start_over_title)) },
                text = { Text(stringResource(R.string.puzzle_start_over_text)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            confirmStartOver = false
                            onStartOver()
                        },
                    ) { Text(stringResource(R.string.puzzle_start_over)) }
                },
                dismissButton = {
                    TextButton(onClick = { confirmStartOver = false }) { Text(stringResource(R.string.action_cancel)) }
                },
            )
        }
    }
}

@Composable
private fun SolvedCard(onBack: () -> Unit, onAnotherImage: () -> Unit, modifier: Modifier = Modifier) {
    Card(modifier.padding(24.dp)) {
        Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(R.string.puzzle_solved), style = MaterialTheme.typography.headlineSmall)
            Row(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = onBack) { Text(stringResource(R.string.puzzle_gallery)) }
                Button(onClick = onAnotherImage) { Text(stringResource(R.string.puzzle_another_image)) }
            }
        }
    }
}

private class PuzzleColors(
    val boardFill: Color,
    val boardStroke: Color,
    val pieceOutline: ColorFilter,
    val liftShadow: ColorFilter,
    val snapGlow: ColorFilter,
    /** For the seams between joined pieces; null leaves them unmarked. */
    val seam: Color?,
)

/** Pieces that just snapped, glowing with [strength] (1 → 0 as it fades). */
private class SnapGlow(val pieces: Set<Int>, val strength: Float)

/** Margin kept between the board and the canvas edges. */
private val BoardMargin = 12.dp

/** Height of the puzzle screen's top bar (Material 3 small top app bar). */
private val TopBarHeight = 64.dp

/**
 * The puzzle canvas size on this device, derived from the window: what the puzzle screen gets below
 * its top bar and inside the Scaffold's content insets (system bars and display cutout, on every
 * side). Lets other screens lay pieces out exactly as a puzzle would.
 */
@Composable
fun puzzleCanvasSpec(): CanvasSpec {
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val window = LocalWindowInfo.current.containerSize
    val insets = ScaffoldDefaults.contentWindowInsets
    return with(density) {
        CanvasSpec(
            width = (window.width - insets.getLeft(density, direction) - insets.getRight(density, direction))
                .toFloat(),
            height = (window.height - insets.getTop(density) - insets.getBottom(density) - TopBarHeight.roundToPx())
                .toFloat(),
            margin = BoardMargin.toPx(),
        )
    }
}

private val BoardLayout.originOffset get() = Offset(origin.x, origin.y)

@Composable
private fun PuzzleBoardView(
    game: PuzzleGame,
    snapToBoard: Boolean,
    showSeams: Boolean,
    onMoveEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val margin = with(LocalDensity.current) { BoardMargin.toPx() }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    val layout = remember(canvasSize, game) {
        if (canvasSize == IntSize.Zero) return@remember null
        val canvas = CanvasSpec(canvasSize.width.toFloat(), canvasSize.height.toFloat(), margin)
        val board = game.cut.board
        boardLayout(canvas, game.cut.source.width.toFloat(), game.cut.source.height.toFloat(), board.grid)
            .also {
                if (!game.scattered) {
                    board.scatter(it.scatter, game.random)
                    game.scattered = true
                } else {
                    // A new canvas shape (rotation, resize, resuming in the other orientation) moves the
                    // tray; move groups left on the old one into the new one.
                    board.keepAllReachable(it.screen, it.scatter, game.random)
                }
            }
    }
    val onSurface = MaterialTheme.colorScheme.onSurface
    val colors = PuzzleColors(
        boardFill = onSurface.copy(alpha = BOARD_FILL_ALPHA),
        boardStroke = onSurface.copy(alpha = BOARD_STROKE_ALPHA),
        // onSurface is dark in light mode and light in dark mode, so edges stay visible on either background.
        pieceOutline = ColorFilter.tint(onSurface.copy(alpha = PIECE_OUTLINE_ALPHA)),
        liftShadow = ColorFilter.tint(Color.Black.copy(alpha = LIFT_SHADOW_ALPHA)),
        snapGlow = ColorFilter.tint(MaterialTheme.colorScheme.primary),
        seam = SeamColor.takeIf { showSeams },
    )
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val glow = remember(game) { Animatable(0f) }
    var glowing by remember(game) { mutableStateOf(emptySet<Int>()) }
    val onSnap: (Set<Int>) -> Unit = { pieces ->
        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        glowing = pieces
        // A new snap restarts the glow; Animatable cancels the fade still running.
        scope.launch {
            glow.snapTo(1f)
            glow.animateTo(0f, tween(SNAP_GLOW_MILLIS))
        }
    }
    Canvas(
        modifier
            .fillMaxSize()
            .onSizeChanged { canvasSize = it }
            .puzzleGestures(
                game = game,
                layout = rememberUpdatedState(layout),
                snapToBoard = rememberUpdatedState(snapToBoard),
                onSnap = rememberUpdatedState(onSnap),
                onMoveEnd = rememberUpdatedState(onMoveEnd),
            ),
    ) {
        game.version // subscribe: redraw whenever the board changes
        layout?.let { drawPuzzle(game, it, colors, SnapGlow(glowing, glow.value)) }
    }
}

/**
 * Drag handling: pick up the touched group, move it, then resolve the drop on release. On rotatable
 * boards a tap turns the tapped group a quarter turn clockwise.
 */
private fun Modifier.puzzleGestures(
    game: PuzzleGame,
    layout: State<BoardLayout?>,
    snapToBoard: State<Boolean>,
    onSnap: State<(Set<Int>) -> Unit>,
    onMoveEnd: State<() -> Unit>,
): Modifier {
    val board = game.cut.board

    /** After any move: keep the group reachable, join neighbours, maybe solve, then persist. */
    fun settle(i: Int) {
        layout.value?.let { board.keepGroupReachable(i, it.screen) }
        val snapped = board.drop(i, snapToBoard.value)
        if (snapped.isNotEmpty()) onSnap.value(snapped)
        if (board.isSolved) game.solved = true
        game.version++
        onMoveEnd.value()
    }
    return pointerInput(game) { dragGroups(game, layout, ::settle) }.pointerInput(game) {
        tapToRotate(game, layout, ::settle)
    }
}

/**
 * On rotatable boards, turns the tapped group a quarter turn clockwise and [settle]s it. A solved puzzle
 * ignores taps: turning the finished picture would unsolve it under the "Solved" card and overwrite its save.
 */
internal suspend fun PointerInputScope.tapToRotate(
    game: PuzzleGame,
    layout: State<BoardLayout?>,
    settle: (Int) -> Unit,
) {
    val board = game.cut.board
    detectTapGestures { pos ->
        if (!board.rotatable || game.solved) return@detectTapGestures
        layout.value?.let { hitTest(game.cut, it, pos) }?.let {
            board.bringToFront(it)
            board.rotateGroup(it)
            settle(it)
        }
    }
}

/**
 * Picks up the group under the finger that starts a drag and moves it with that finger; [settle]s it on
 * release or cancel. Runs as a fresh `pointerInput(game)` block, so its first event is the gesture's DOWN.
 */
internal suspend fun PointerInputScope.dragGroups(
    game: PuzzleGame,
    layout: State<BoardLayout?>,
    settle: (Int) -> Unit,
) {
    val board = game.cut.board
    var dragging: Int? = null
    val touches = mutableMapOf<PointerId, Offset>()
    var downAt = Offset.Zero
    var caughtUp = false
    fun finish() {
        game.lifted = emptySet()
        dragging?.let(settle)
        dragging = null
    }
    coroutineScope {
        // detectDragGestures reports where the touch slop was crossed (~8dp from the touch); remember each
        // finger's touch. The drag may be led by a later finger if the first one lifts before the slop.
        // Undispatched, so the tracker is installed before the first event of a fresh pointerInput is delivered.
        launch(start = CoroutineStart.UNDISPATCHED) { recordTouches(touches) }
        detectDragGestures(
            orientationLock = null,
            onDragStart = { _, trigger, _ ->
                caughtUp = false
                downAt = touches.touchOf(trigger)
                dragging = layout.value?.let { hitTest(game.cut, it, downAt) }?.also {
                    board.bringToFront(it)
                    game.lifted = board.groupMembers(it)
                    game.version++
                }
            },
            onDragEnd = { _ -> finish() },
            onDragCancel = { finish() },
            onDrag = { change, amount ->
                val i = dragging
                val l = layout.value
                if (i != null && l != null) {
                    change.consume()
                    // The first call only reports the movement past the touch slop, so it moves from the touch.
                    val move = if (caughtUp) amount else change.position - downAt
                    caughtUp = true
                    board.moveGroup(i, move.x / l.cellSize.x, move.y / l.cellSize.y)
                    game.version++
                }
            },
        )
    }
}

/** Keeps [touches] holding where each finger of the current gesture touched down; see [touchOf]. */
private suspend fun PointerInputScope.recordTouches(touches: MutableMap<PointerId, Offset>) {
    awaitEachGesture {
        val first = awaitFirstDown(requireUnconsumed = false)
        touches.clear()
        touches[first.id] = first.position
        do {
            val event = awaitPointerEvent()
            event.changes.forEach { if (it.changedToDownIgnoreConsumed()) touches[it.id] = it.position }
        } while (event.changes.any { it.pressed })
    }
}

/** Where [change]'s finger touched down, per [recordTouches]; its current position if that was missed. */
private fun Map<PointerId, Offset>.touchOf(change: PointerInputChange) = get(change.id) ?: change.position

private fun DrawScope.drawPuzzle(game: PuzzleGame, layout: BoardLayout, colors: PuzzleColors, glow: SnapGlow) {
    val cut = game.cut
    val board = cut.board
    val boardSize = Size(cut.source.width * layout.scale, cut.source.height * layout.scale)
    drawRect(colors.boardFill, layout.originOffset, boardSize)
    drawRect(colors.boardStroke, layout.originOffset, boardSize, style = Stroke(width = 1.dp.toPx()))
    if (game.showHint) {
        drawImage(
            cut.source,
            dstOffset = layout.originOffset.round(),
            dstSize = IntSize(boardSize.width.roundToInt(), boardSize.height.roundToInt()),
            alpha = HINT_ALPHA,
        )
    }
    // The dragged group is drawn last, over a shadow of its own, so it reads as lifted off the table and
    // shows at a glance which pieces came along.
    val lifted = game.lifted
    for (i in board.drawOrder) if (i !in lifted) drawPiece(cut, layout, i, colors, glow)
    if (lifted.isEmpty()) return
    val shadow = LiftShadowOffset.toPx()
    translate(shadow, shadow) {
        for (i in board.drawOrder) {
            if (i in lifted) {
                placePiece(cut, layout, i) { piece, offset, size ->
                    drawImage(piece.image, dstOffset = offset, dstSize = size, colorFilter = colors.liftShadow)
                }
            }
        }
    }
    for (i in board.drawOrder) if (i in lifted) drawPiece(cut, layout, i, colors, glow)
}

/** Draws piece [i] with its outline and seams, washed in the accent colour while it [glow]s from a snap. */
private fun DrawScope.drawPiece(cut: CutPuzzle, layout: BoardLayout, i: Int, colors: PuzzleColors, glow: SnapGlow) {
    placePiece(cut, layout, i) { piece, offset, size ->
        drawImage(piece.image, dstOffset = offset, dstSize = size)
        drawImage(piece.outline, dstOffset = offset, dstSize = size, colorFilter = colors.pieceOutline)
        if (glow.strength > 0f && i in glow.pieces) {
            drawImage(
                piece.image,
                dstOffset = offset,
                dstSize = size,
                alpha = glow.strength * SNAP_GLOW_FILL_ALPHA,
                colorFilter = colors.snapGlow,
            )
            drawImage(
                piece.outline,
                dstOffset = offset,
                dstSize = size,
                alpha = glow.strength,
                colorFilter = colors.snapGlow,
            )
        }
    }
    colors.seam?.let { drawSeams(cut, layout, i, it) }
}

/**
 * Draws a line along every side of piece [i] that is joined to its neighbour. Both pieces of a pair draw their
 * common seam, so whichever is on top leaves it whole, and other groups lying over them still cover it.
 */
private fun DrawScope.drawSeams(cut: CutPuzzle, layout: BoardLayout, i: Int, color: Color) =
    placePiece(cut, layout, i) { piece, offset, _ ->
        withTransform({
            translate(offset.x.toFloat(), offset.y.toFloat())
            scale(layout.scale, layout.scale, pivot = Offset.Zero)
        }) {
            val stroke = Stroke(width = SeamWidth.toPx() / layout.scale, cap = StrokeCap.Round)
            for (side in Side.entries) {
                if (cut.board.isJoined(i, side)) drawPath(piece.edges[side.ordinal], color, style = stroke)
            }
        }
    }

/** Runs [draw] with piece [i]'s image offset and size, turned the way the piece lies on the board. */
private inline fun DrawScope.placePiece(
    cut: CutPuzzle,
    layout: BoardLayout,
    i: Int,
    draw: DrawScope.(PieceImage, IntOffset, IntSize) -> Unit,
) {
    val board = cut.board
    val piece = cut.pieces[i]
    val topLeft = layout.originOffset + Offset(
        cut.pieceLeft(board.x(i)) * layout.scale,
        cut.pieceTop(board.y(i)) * layout.scale,
    )
    val center = layout.originOffset + Offset(
        cut.pieceCenterX(board.x(i)) * layout.scale,
        cut.pieceCenterY(board.y(i)) * layout.scale,
    )
    val dstSize = IntSize(
        (piece.image.width * layout.scale).roundToInt(),
        (piece.image.height * layout.scale).roundToInt(),
    )
    rotate(degrees = board.turns(i) * PuzzleBoard.QUARTER_TURN_DEGREES, pivot = center) {
        draw(piece, topLeft.round(), dstSize)
    }
}

private fun Offset.round() = IntOffset(x.roundToInt(), y.roundToInt())

/** Topmost loose piece whose actual (tabbed, turned) shape contains the screen point. */
private fun hitTest(cut: CutPuzzle, layout: BoardLayout, pos: Offset): Int? {
    val sx = (pos.x - layout.origin.x) / layout.scale
    val sy = (pos.y - layout.origin.y) / layout.scale
    val board = cut.board
    return board.pieceAt { i ->
        // Offset from the piece centre, turned back to the piece's upright frame (counter-clockwise).
        var dx = sx - cut.pieceCenterX(board.x(i))
        var dy = sy - cut.pieceCenterY(board.y(i))
        repeat(board.turns(i)) {
            val nx = dy
            dy = -dx
            dx = nx
        }
        val lx = dx + cut.padX + cut.cellWidth * PuzzleBoard.PIECE_CENTER
        val ly = dy + cut.padY + cut.cellHeight * PuzzleBoard.PIECE_CENTER
        cut.pieces[i].region.contains(lx.toInt(), ly.toInt())
    }
}
