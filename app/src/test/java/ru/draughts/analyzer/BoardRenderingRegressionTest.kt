package ru.draughts.analyzer

import java.awt.BasicStroke
import java.awt.Color
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Line2D
import java.awt.geom.Rectangle2D
import java.awt.image.BufferedImage
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class BoardRenderingRegressionTest {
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

    private fun render(pieces: IntArray, side: Int): PixelFrame {
        val width = 540
        val height = 960
        val left = 24
        val top = 140
        val cell = 61
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val canvas = image.createGraphics()
        try {
            canvas.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            canvas.color = Color(0x141e24)
            canvas.fillRect(0, 0, width, height)
            for (index in pieces.indices) {
                val row = index / 8
                val col = index % 8
                val x = left + col * cell
                val y = top + row * cell
                canvas.color = Color(if ((row + col) % 2 == 0) 0xe8ddc6 else 0x57756b)
                canvas.fill(Rectangle2D.Double(x.toDouble(), y.toDouble(), cell.toDouble(), cell.toDouble()))
                val piece = pieces[index]
                if (piece == 0) continue
                canvas.color = Color(if (piece > 0) 0xf5eede else 0x19242b)
                canvas.fill(Ellipse2D.Double(x + cell * .12, y + cell * .12, cell * .76, cell * .76))
                canvas.color = Color(if (piece > 0) 0xb49e79 else 0x8ca19d)
                canvas.stroke = BasicStroke(cell * .035f)
                canvas.draw(Ellipse2D.Double(x + cell * .22, y + cell * .22, cell * .56, cell * .56))
            }

            val colors = intArrayOf(0xca39ed85.toInt(), 0xaa42c8fa.toInt(), 0xaaffba52.toInt())
            val moves = Draughts.legalMoves(pieces, side).take(colors.size)
            canvas.stroke = BasicStroke(cell * .09f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            for ((rank, move) in moves.withIndex().reversed()) {
                val (source, target) = move.path
                val x1 = left + (source % 8 + .5) * cell
                val y1 = top + (source / 8 + .5) * cell
                val x2 = left + (target % 8 + .5) * cell
                val y2 = top + (target / 8 + .5) * cell
                canvas.color = Color(colors[rank], true)
                canvas.draw(Line2D.Double(x1, y1, x2, y2))
                val angle = atan2(y2 - y1, x2 - x1)
                for (offset in doubleArrayOf(-.55, .55)) {
                    canvas.draw(Line2D.Double(
                        x2, y2, x2 - cell * .27 * cos(angle + offset),
                        y2 - cell * .27 * sin(angle + offset),
                    ))
                }
            }
        } finally {
            canvas.dispose()
        }
        return PixelFrame(width, height, image.getRGB(0, 0, width, height, null, 0, width))
    }
}
