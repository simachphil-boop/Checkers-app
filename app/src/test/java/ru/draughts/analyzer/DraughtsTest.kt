package ru.draughts.analyzer

import org.junit.Assert.*
import org.junit.Test

class DraughtsTest {
    @Test fun initialPositionHasSevenMovesAndRoundTripCoordinates() {
        val board = Draughts.initial()
        assertEquals(12, board.count { it == Draughts.WHITE })
        assertEquals(12, board.count { it == Draughts.BLACK })
        assertEquals(7, Draughts.legalMoves(board, Draughts.WHITE).size)
        assertEquals(7, Draughts.legalMoves(board, Draughts.BLACK).size)
        for (index in board.indices) assertEquals(index, Draughts.index(Draughts.square(index)))
    }

    @Test fun manMustCaptureBackwardsWhenAvailable() {
        val board = board("d4" to Draughts.WHITE, "e3" to Draughts.BLACK)
        val moves = Draughts.legalMoves(board, Draughts.WHITE)
        assertEquals(listOf("d4:f2"), moves.map { it.toString() })
        assertEquals(Draughts.WHITE, Draughts.apply(board, moves.single())[Draughts.index("f2")])
        assertEquals(Draughts.BLACK, board[Draughts.index("e3")])
    }

    @Test fun crownsMidCaptureAndContinuesAsFlyingKing() {
        val board = board("b6" to Draughts.WHITE, "c7" to Draughts.BLACK, "f6" to Draughts.BLACK)
        val moves = Draughts.legalMoves(board, Draughts.WHITE)
        assertEquals(setOf("b6:d8:g5", "b6:d8:h4"), moves.map { it.toString() }.toSet())
        for (move in moves) {
            assertTrue(move.promotes)
            val next = Draughts.apply(board, move)
            assertEquals(Draughts.WHITE_KING, next[move.path.last()])
            assertEquals(1, next.count { it != Draughts.EMPTY })
        }
    }

    @Test fun alreadyCapturedPiecesBlockKingUntilTheTurnEnds() {
        val board = board("c3" to Draughts.WHITE_KING, "d4" to Draughts.BLACK, "b2" to Draughts.BLACK)
        val moves = Draughts.legalMoves(board, Draughts.WHITE)
        assertEquals(setOf("c3:a1", "c3:e5", "c3:f6", "c3:g7", "c3:h8"), moves.map { it.toString() }.toSet())
        assertTrue(moves.all { it.captures.size == 1 })
    }

    @Test fun playerCanChooseShorterCaptureButCannotStopEarly() {
        val board = board("c3" to Draughts.WHITE, "h2" to Draughts.WHITE, "d4" to Draughts.BLACK,
            "f6" to Draughts.BLACK, "g3" to Draughts.BLACK)
        val moves = Draughts.legalMoves(board, Draughts.WHITE)
        assertEquals(setOf("c3:e5:g7", "h2:f4"), moves.map { it.toString() }.toSet())
    }

    @Test fun captureCanReturnToOriginAndEngineDoesNotRepeatEquivalentResults() {
        val game = DraughtsGame()
        val setup = listOf("c3-d4", "d6-c5", "d2-c3", "c5-b4", "a3:c5", "c7-d6", "d4-e5")
        for (notation in setup) assertTrue(game.play(game.legalMoves().single { it.toString() == notation }))
        val loops = game.legalMoves().filter { it.path.first() == it.path.last() }
        assertEquals(setOf("d6:b4:d2:f4:d6", "d6:f4:d2:b4:d6"), loops.map { it.toString() }.toSet())
        val board = game.board
        assertArrayEquals(Draughts.apply(board, loops[0]), Draughts.apply(board, loops[1]))
        val analysis = DraughtsEngine().analyze(board, game.side, maxDepth = 1)
        val results = analysis.variants.map { Draughts.apply(board, it.move).toList() }
        assertEquals(results.size, results.distinct().size)
    }

    @Test fun countsCompleteMovesFromInitialPositionToSixPlies() {
        assertEquals(37_986L, perft(Draughts.initial(), Draughts.WHITE, 6))
    }

    @Test fun thirdSamePositionEndsGameAndUndoRestoresPlay() {
        val game = DraughtsGame(board("a1" to Draughts.WHITE_KING, "h2" to Draughts.BLACK_KING))
        repeat(2) {
            for (notation in listOf("a1-b2", "h2-g1", "b2-a1", "g1-h2")) {
                assertTrue(game.play(game.legalMoves().single { it.toString() == notation }))
            }
        }
        assertEquals(DraughtsGame.Outcome.DRAW_REPETITION, game.outcome())
        assertTrue(game.legalMoves().isEmpty())
        assertTrue(game.undo())
        assertEquals(DraughtsGame.Outcome.IN_PROGRESS, game.outcome())
    }

    @Test fun regulationDrawCanBeClaimedAfterFiveMovesWithOneKingEach() {
        val game = DraughtsGame(board("a1" to Draughts.WHITE_KING, "h2" to Draughts.BLACK_KING))
        val moves = listOf("a1-b2", "h2-g1", "b2-c3", "g1-h2", "c3-b4", "h2-g1", "b4-a5", "g1-h2", "a5-b6")
        for (notation in moves) {
            assertFalse(game.regulationDrawAvailable())
            assertTrue(game.play(game.legalMoves().single { it.toString() == notation }))
        }
        assertTrue(game.regulationDrawAvailable())
        assertTrue(game.claimRegulationDraw())
        assertEquals(DraughtsGame.Outcome.DRAW_REGULATION, game.outcome())
    }

    @Test fun thirtyUninterruptedKingPliesAreDrawn() {
        val game = DraughtsGame(board("a1" to Draughts.WHITE_KING, "h2" to Draughts.BLACK_KING))
        val seen = hashSetOf(game.board.toList() to game.side)
        repeat(30) {
            val board = game.board
            val side = game.side
            val move = game.legalMoves().first { candidate ->
                val next = Draughts.apply(board, candidate)
                val reply = Draughts.legalMoves(next, -side)
                val key = next.toList() to -side
                candidate.captures.isEmpty() && reply.isNotEmpty() &&
                    reply.first().captures.isEmpty() && seen.add(key)
            }
            assertTrue(game.play(move))
        }
        assertEquals(DraughtsGame.Outcome.DRAW_KING_MOVES, game.outcome())
    }

    @Test fun stalematedSideLoses() {
        val game = DraughtsGame(board("a7" to Draughts.WHITE, "b8" to Draughts.BLACK))
        assertEquals(DraughtsGame.Outcome.BLACK_WINS, game.outcome())
    }

    @Test fun engineFindsForcedWinAndReturnsLegalContinuations() {
        val board = board("b6" to Draughts.WHITE, "c7" to Draughts.BLACK, "f6" to Draughts.BLACK)
        val result = DraughtsEngine().analyze(board, Draughts.WHITE, maxDepth = 3)
        assertEquals(2, result.variants.size)
        assertTrue(result.depth >= 1)
        assertTrue(result.variants.all { it.score >= 29_800 && it.move.captures.size == 2 })
        assertLegalLines(board, Draughts.WHITE, result)
    }

    @Test fun analysisReturnsThreeSortedLegalVariationsAndCanCancel() {
        val board = Draughts.initial()
        val engine = DraughtsEngine()
        val result = engine.analyze(board, Draughts.WHITE, timeMillis = 2_000, maxDepth = 4)
        assertEquals(4, result.depth)
        assertEquals(3, result.variants.size)
        val scores = result.variants.map { it.score }
        assertEquals(scores.sortedDescending(), scores)
        assertLegalLines(board, Draughts.WHITE, result)
        assertTrue(engine.analyze(board, Draughts.WHITE, cancelled = { true }).variants.isEmpty())
    }

    private fun assertLegalLines(board: IntArray, side: Int, result: DraughtsEngine.Analysis) {
        for (variant in result.variants) {
            assertEquals(variant.move, variant.line.first())
            var position = board
            var turn = side
            for (move in variant.line) {
                assertTrue(move in Draughts.legalMoves(position, turn))
                position = Draughts.apply(position, move)
                turn = -turn
            }
        }
    }

    private fun board(vararg positions: Pair<String, Int>): IntArray = IntArray(64).apply {
        for ((square, piece) in positions) this[Draughts.index(square)] = piece
    }

    private fun perft(board: IntArray, side: Int, depth: Int): Long {
        if (depth == 0) return 1
        val moves = Draughts.legalMoves(board, side)
        if (depth == 1) return moves.size.toLong()
        return moves.sumOf { perft(Draughts.apply(board, it), -side, depth - 1) }
    }
}
