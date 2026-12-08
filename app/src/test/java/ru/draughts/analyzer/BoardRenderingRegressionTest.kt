package ru.draughts.analyzer

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class BoardRenderingRegressionTest {
    private val bounds = BoardBounds(24, 140, 488)

    @Test
    fun recognizesPositionsWithOverlappingGuidanceArrows() {
        val recognizer = BoardRecognizer()
        val initial = Draughts.initial()
        val afterWhite = Draughts.apply(initial, Draughts.legalMoves(initial, 1).first())

        for ((pieces, side) in listOf(initial to 1, afterWhite to -1)) {
            val result = checkNotNull(recognizer.recognize(render(pieces, side)))
            assertArrayEquals(pieces, result.pieces)
        }
    }

    @Test
    fun recognizesDarkPiecesWhenGridIsOffsetNearDecorativeRim() {
        val initial = Draughts.initial()
        val offsetBounds = bounds.copy(left = bounds.left - 2, top = bounds.top - 1)
        val board = checkNotNull(BoardRecognizer().recognize(render(initial, 1), manual = offsetBounds))
        assertArrayEquals(initial, board.pieces)
    }

    private fun render(pieces: IntArray, side: Int): PixelFrame {
        val width = 540
        val height = 960
        val (left, top, size) = bounds
        val cell = size / 8
        val pixels = IntArray(width * height) { 0x141e24 }
        for (index in pieces.indices) {
            val row = index / 8
            val col = index % 8
            val x = left + col * cell
            val y = top + row * cell
            val squareColor = if ((row + col) % 2 == 0) 0xe8ddc6 else 0x57756b
            for (dy in 0 until cell) {
                for (dx in 0 until cell) {
                    val pixel = (y + dy) * width + x + dx
                    val radius = hypot(dx + .5 - cell * .5, dy + .5 - cell * .5)
                    pixels[pixel] = squareColor
                    val piece = pieces[index]
                    if (piece == 0) continue
                    val face = if (piece > 0) 0xf5eede else 0x19242b
                    val rim = if (piece > 0) 0xb49e79 else 0x8ca19d
                    val coverage = (cell * .38 + .5 - radius).coerceIn(0.0, 1.0)
                    pixels[pixel] = blend(pixels[pixel], face, coverage)
                    val ring = (cell * .0175 + .5 - kotlin.math.abs(radius - cell * .28)).coerceIn(0.0, 1.0)
                    pixels[pixel] = blend(pixels[pixel], rim, ring)
                }
            }
        }

        val colors = intArrayOf(0xca39ed85.toInt(), 0xaa42c8fa.toInt(), 0xaaffba52.toInt())
        val moves = Draughts.legalMoves(pieces, side).take(colors.size)
        val frame = PixelFrame(width, height, pixels)
        for ((rank, move) in moves.withIndex().reversed()) {
            val (source, target) = move.path
            val x1 = left + (source % 8 + .5) * cell
            val y1 = top + (source / 8 + .5) * cell
            val x2 = left + (target % 8 + .5) * cell
            val y2 = top + (target / 8 + .5) * cell
            val angle = atan2(y2 - y1, x2 - x1)
            val color = colors[rank]
            val radius = cell * .045
            line(frame, x1, y1, x2, y2, radius, color)
            for (offset in doubleArrayOf(-.55, .55)) {
                line(frame, x2, y2, x2 - cell * .27 * cos(angle + offset),
                    y2 - cell * .27 * sin(angle + offset), radius, color)
            }
        }
        return frame
    }

    private fun line(
        frame: PixelFrame,
        x1: Double, y1: Double, x2: Double, y2: Double,
        radius: Double, color: Int,
    ) {
        val vx = x2 - x1
        val vy = y2 - y1
        val lengthSquared = vx * vx + vy * vy
        val left = (minOf(x1, x2) - radius - 1).toInt().coerceAtLeast(0)
        val right = (maxOf(x1, x2) + radius + 1).toInt().coerceAtMost(frame.width - 1)
        val top = (minOf(y1, y2) - radius - 1).toInt().coerceAtLeast(0)
        val bottom = (maxOf(y1, y2) + radius + 1).toInt().coerceAtMost(frame.height - 1)
        val opacity = (color ushr 24) / 255.0
        for (y in top..bottom) {
            for (x in left..right) {
                val dx = x + .5 - x1
                val dy = y + .5 - y1
                val projection = ((dx * vx + dy * vy) / lengthSquared).coerceIn(0.0, 1.0)
                val distance = hypot(dx - projection * vx, dy - projection * vy)
                val coverage = (radius + .5 - distance).coerceIn(0.0, 1.0) * opacity
                val index = y * frame.width + x
                frame.pixels[index] = blend(frame.pixels[index], color, coverage)
            }
        }
    }

    private fun blend(background: Int, foreground: Int, opacity: Double): Int {
        var result = 0
        for (shift in 0..16 step 8) {
            val behind = (background shr shift) and 255
            val ahead = (foreground shr shift) and 255
            val channel = (behind + (ahead - behind) * opacity).roundToInt()
            result = result or (channel shl shift)
        }
        return result
    }
}
