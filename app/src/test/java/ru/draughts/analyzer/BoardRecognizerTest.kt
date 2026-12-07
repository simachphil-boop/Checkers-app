package ru.draughts.analyzer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class BoardRecognizerTest {
    private val bounds = BoardBounds(23, 41, 232)

    @Test
    fun findsBoardWithOrdinaryAndPromotedPieces() {
        val pieces = intArrayOfPieces(1 to -1, 10 to -2, 35 to -1, 44 to 1, 53 to 2, 62 to 1)
        val result = checkNotNull(BoardRecognizer().recognize(draw(pieces)))
        assertTrue(abs(bounds.left - result.bounds.left) <= 2)
        assertTrue(abs(bounds.top - result.bounds.top) <= 2)
        assertTrue(abs(bounds.size - result.bounds.size) <= 3)
        assertArrayEquals(pieces, result.pieces)
        assertTrue(result.orientationKnown)
        assertFalse(result.rotated)
    }

    @Test
    fun transposesDisplayRotationAndDetectsPositionChanges() {
        val recognizer = BoardRecognizer()
        val pieces = intArrayOfPieces(1 to -1, 10 to -2, 44 to 1, 53 to 2)
        val frame = draw(pieces.reversedArray())
        val result = checkNotNull(recognizer.recognize(frame))
        assertTrue(result.orientationKnown)
        assertTrue(result.rotated)
        assertArrayEquals(pieces, result.pieces)
        val changed = pieces.copyOf().apply {
            this[44] = 0
            this[35] = 1
        }
        val update = checkNotNull(recognizer.recognize(draw(changed.reversedArray())))
        assertArrayEquals(changed, update.pieces)
    }

    @Test
    fun supportsManualBoundsAndExplicitRotationWhenBoardIsAmbiguous() {
        val pieces = intArrayOfPieces(35 to 2)
        val frame = draw(pieces)
        val recognizer = BoardRecognizer()
        val inferred = checkNotNull(recognizer.recognize(frame, manual = bounds))
        assertFalse(inferred.orientationKnown)
        val overridden = checkNotNull(recognizer.recognize(frame, manual = bounds, rotationOverride = true))
        assertEquals(bounds, overridden.bounds)
        assertTrue(overridden.orientationKnown)
        assertArrayEquals(pieces.reversedArray(), overridden.pieces)
        assertNull(recognizer.recognize(frame, manual = BoardBounds(-1, 60, 300)))
    }

    @Test
    fun manualBoundsRecoverBoardWithSubtleSquareColors() {
        val pieces = intArrayOfPieces(1 to -1, 62 to 1)
        val frame = draw(pieces, subtleBoard = true)
        val recognizer = BoardRecognizer()
        assertNull(recognizer.recognize(frame))
        val result = checkNotNull(recognizer.recognize(frame, manual = bounds))
        assertArrayEquals(pieces, result.pieces)
    }

    @Test
    fun persistsSamplesForAnUnusualColorAndMarkingScheme() {
        val pieces = intArrayOfPieces(1 to -1, 3 to -2, 55 to 1, 62 to 2)
        val frame = draw(pieces, custom = true)
        val style = BoardStyle()
        style.setSample(0, frame, bounds, 5)
        for (square in pieces.indices.filter { pieces[it] != 0 }) {
            style.setSample(pieces[square], frame, bounds, square)
        }
        val restored = BoardStyle.decode(style.encode())
        val result = checkNotNull(BoardRecognizer().recognize(frame, bounds, style = restored))
        assertArrayEquals(pieces, result.pieces)
    }

    @Test
    fun recognizesThinKingRingsUsedByTheInteractiveBoard() {
        val pieces = intArrayOfPieces(1 to -1, 3 to -2, 60 to 1, 62 to 2)
        val result = checkNotNull(BoardRecognizer().recognize(draw(pieces, ringed = true)))
        assertArrayEquals(pieces, result.pieces)
    }

    @Test
    fun rejectsUniformFramesAndAcceptsAnUnoccupiedBoard() {
        val recognizer = BoardRecognizer()
        assertNull(recognizer.recognize(PixelFrame(300, 450, IntArray(300 * 450))))
        val board = recognizer.recognize(draw(IntArray(64)))
        assertNotNull(board)
        assertArrayEquals(IntArray(64), board!!.pieces)
    }

    @Test
    fun kingsAloneDoNotDetermineOrientation() {
        val pieces = intArrayOfPieces(1 to -2, 62 to 2)
        val board = checkNotNull(BoardRecognizer().recognize(draw(pieces)))
        assertFalse(board.orientationKnown)
        assertArrayEquals(pieces, board.pieces)
    }

    @Test
    fun thinOverlayMarkDoesNotBecomeAPiece() {
        val pieces = intArrayOfPieces(1 to -1, 62 to 1)
        val frame = draw(pieces)
        val tile = bounds.size / 8
        val left = bounds.left + 5 * tile
        val top = bounds.top + 4 * tile
        for (i in 4 until tile - 4) {
            for (stroke in -1..1) {
                frame.pixels[(top + i) * frame.width + left + i + stroke] = 0x8be954
            }
        }
        val board = checkNotNull(BoardRecognizer().recognize(frame))
        assertArrayEquals(pieces, board.pieces)
    }

    private fun intArrayOfPieces(vararg samples: Pair<Int, Int>) =
        IntArray(64).apply { samples.forEach { (square, piece) -> this[square] = piece } }

    private fun draw(
        pieces: IntArray,
        custom: Boolean = false,
        subtleBoard: Boolean = false,
        ringed: Boolean = false,
    ): PixelFrame {
        val width = 300
        val height = 450
        val pixels = IntArray(width * height) { 0x32333d }
        val tile = bounds.size / 8
        for (y in 0 until bounds.size) {
            for (x in 0 until bounds.size) {
                val row = y / tile
                val col = x / tile
                val square = row * 8 + col
                val horizontal = (x % tile + 0.5) / tile - 0.5
                val vertical = (y % tile + 0.5) / tile - 0.5
                val radiusSquared = horizontal * horizontal + vertical * vertical
                val lightSquare = (row + col) % 2 == 0
                val boardColor = when {
                    subtleBoard && lightSquare -> 0xa67249
                    ringed && lightSquare -> 0xe8ddc6
                    ringed -> 0x57756b
                    lightSquare -> 0xf0cd91
                    else -> 0x9a663d
                }
                val piece = pieces[square]
                val radius = kotlin.math.sqrt(radiusSquared)
                val color = when {
                    piece == 0 || radiusSquared > 0.39 * 0.39 -> boardColor
                    ringed && (abs(radius - 0.28) < 0.0175 ||
                        (abs(piece) == 2 && abs(radius - 0.16) < 0.0175)) ->
                        if (piece > 0) 0xb49e79 else 0x8ca19d
                    ringed -> if (piece > 0) 0xf5eede else 0x19242b
                    abs(piece) == 2 && radiusSquared < 0.13 * 0.13 ->
                        if (custom) 0xc07d3b else if (piece > 0) 0x5c3030 else 0xe7d2a0
                    custom -> if (piece > 0) 0x334580 else 0x682b73
                    piece > 0 -> 0xeee7d7
                    else -> 0x231e21
                }
                pixels[(y + bounds.top) * width + x + bounds.left] = color
            }
        }
        return PixelFrame(width, height, pixels)
    }
}
