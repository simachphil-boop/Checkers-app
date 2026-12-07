package ru.draughts.analyzer

import org.junit.Assert.*
import org.junit.Test

class GameImportTest {
    @Test fun replaysAnnotatedGameAndCaptures() {
        val positions = parseGame("[Event \"Учебная партия\"]\n1. c3-d4 {ход} f6-e5 2. d4xf6! 1-0")
        assertEquals(4, positions.size)
        val (board, side) = positions.last()
        assertEquals(Draughts.BLACK, side)
        assertEquals(Draughts.WHITE, board[Draughts.index("f6")])
        assertEquals(Draughts.EMPTY, board[Draughts.index("e5")])
    }

    @Test fun rejectsIllegalAndEmptyGames() {
        for (invalid in listOf("1. a1-h8", "*", "c3-d4 garbage", "1. c3-d4 1-0 f6-e5")) {
            assertThrows(IllegalArgumentException::class.java) { parseGame(invalid) }
        }
    }
}
