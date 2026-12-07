package ru.draughts.analyzer

import java.util.concurrent.TimeUnit
import kotlin.math.abs

class DraughtsEngine {
    data class Variant(val move: Draughts.Move, val score: Int, val line: List<Draughts.Move>)
    data class Analysis(val variants: List<Variant>, val depth: Int, val nodes: Int)

    /** Scores are in hundredths of a man, positive for the selected side. */
    fun analyze(
        board: IntArray,
        side: Int,
        timeMillis: Long = 450,
        maxDepth: Int = 14,
        cancelled: () -> Boolean = { false }
    ): Analysis {
        require(maxDepth in 1..64 && timeMillis in 1..60_000)
        return Search(timeMillis, cancelled).analyze(board.copyOf(), side, maxDepth)
    }

    private enum class Bound { EXACT, LOWER, UPPER }

    private data class Entry(
        val key: Long, val depth: Int, val score: Int, val bound: Bound, val move: Draughts.Move
    )

    private data class CaptureResult(val from: Int, val to: Int, val captured: Long, val promotes: Boolean)

    private class Search(timeMillis: Long, val cancelled: () -> Boolean) {
        private val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeMillis)
        private val table = arrayOfNulls<Entry>(1 shl 14)
        private var nodes = 0

        fun analyze(board: IntArray, side: Int, maxDepth: Int): Analysis {
            val moves = searchMoves(board, side)
            if (moves.isEmpty() || cancelled()) return Analysis(emptyList(), 0, nodes)
            var ranked = moves.map { move ->
                Variant(move, evaluate(Draughts.apply(board, move), side), listOf(move))
            }.sortedByDescending { it.score }
            var completed = 0
            try {
                for (depth in 1..maxDepth) {
                    checkTime()
                    ranked = ranked.map { candidate ->
                        checkTime()
                        val child = Draughts.apply(board, candidate.move)
                        // A full window at each root keeps every alternative's score exact.
                        val score = -search(child, -side, depth - 1, -INFINITY, INFINITY, 1)
                        Variant(candidate.move, score, listOf(candidate.move) + principalLine(child, -side, depth - 1))
                    }.sortedByDescending { it.score }
                    completed = depth
                    if (ranked.all { abs(it.score) >= MATE_LIMIT }) break
                }
            } catch (_: SearchStopped) {
                // Keep the last iteration that completed for every root move.
            }
            return Analysis(ranked.take(3), completed, nodes)
        }

        private fun search(board: IntArray, side: Int, depth: Int, alpha: Int, beta: Int, ply: Int): Int {
            if (++nodes and 31 == 0) checkTime()
            val key = if (depth > 0) hash(board, side) else 0L
            val slot = slot(key)
            val previous = if (depth > 0) table[slot]?.takeIf { it.key == key } else null
            if (previous != null && previous.depth >= depth) {
                val cached = fromTable(previous.score, ply)
                if (previous.bound == Bound.EXACT ||
                    previous.bound == Bound.UPPER && cached <= alpha ||
                    previous.bound == Bound.LOWER && cached >= beta
                ) return cached
            }

            val moves = searchMoves(board, side)
            if (moves.isEmpty()) return -MATE + ply
            // Extend compulsory captures at the horizon to evaluate the settled material.
            if (depth <= 0 && moves.first().captures.isEmpty()) return evaluate(board, side)

            var best = -INFINITY
            var bestMove = moves.first()
            var lower = alpha
            for (move in moves.sortedByDescending {
                if (it == previous?.move) 100 else it.captures.size * 2 + if (it.promotes) 1 else 0
            }) {
                val score = -search(Draughts.apply(board, move), -side, depth - 1, -beta, -lower, ply + 1)
                if (score > best) {
                    best = score
                    bestMove = move
                }
                lower = maxOf(lower, score)
                if (lower >= beta) break
            }
            if (depth > 0) {
                val bound = when {
                    best <= alpha -> Bound.UPPER
                    best >= beta -> Bound.LOWER
                    else -> Bound.EXACT
                }
                val occupied = table[slot]
                if (occupied == null || occupied.key != key || occupied.depth <= depth) {
                    table[slot] = Entry(key, depth, toTable(best, ply), bound, bestMove)
                }
            }
            return best
        }

        private fun principalLine(board: IntArray, side: Int, depth: Int): List<Draughts.Move> {
            val line = ArrayList<Draughts.Move>(depth)
            var position = board
            var turn = side
            repeat(depth) {
                val key = hash(position, turn)
                val next = table[slot(key)]?.takeIf { it.key == key }?.move ?: return line
                line.add(next)
                position = Draughts.apply(position, next)
                turn = -turn
            }
            return line
        }

        private fun checkTime() {
            if (System.nanoTime() - deadline >= 0 || Thread.currentThread().isInterrupted || cancelled()) {
                throw SearchStopped
            }
        }

        private fun searchMoves(board: IntArray, side: Int): List<Draughts.Move> {
            val moves = Draughts.generate(board, side)
            if (moves.size <= 1 || moves.none { it.captures.size > 1 }) return moves
            // Different sequences can capture the same pieces, even returning to their origin.
            return moves.distinctBy { move ->
                val captured = move.captures.fold(0L) { mask, square -> mask or (1L shl square) }
                CaptureResult(move.path.first(), move.path.last(), captured, move.promotes)
            }
        }
    }

    private object SearchStopped : RuntimeException(null, null, false, false)

    private companion object {
        const val MATE = 30_000
        const val MATE_LIMIT = 29_800
        const val INFINITY = 32_000
        private val playable = (0 until 64).filter(Draughts::isPlayable).toIntArray()
        private val random = java.util.Random(0x6472617567687473L)
        private val pieceKeys = Array(64) { LongArray(5) { random.nextLong() } }
        private val blackKey = random.nextLong()

        fun hash(board: IntArray, side: Int): Long {
            var key = if (side == Draughts.BLACK) blackKey else 0L
            for (index in playable) {
                val piece = board[index]
                if (piece != Draughts.EMPTY) key = key xor pieceKeys[index][piece + 2]
            }
            return key
        }

        fun slot(key: Long): Int = (key xor (key ushr 32)).toInt() and ((1 shl 14) - 1)

        fun toTable(score: Int, ply: Int): Int = when {
            score >= MATE_LIMIT -> score + ply
            score <= -MATE_LIMIT -> score - ply
            else -> score
        }

        fun fromTable(score: Int, ply: Int): Int = when {
            score >= MATE_LIMIT -> score - ply
            score <= -MATE_LIMIT -> score + ply
            else -> score
        }

        fun evaluate(board: IntArray, side: Int): Int {
            var white = 0
            for (index in playable) {
                val piece = board[index]
                if (piece == Draughts.EMPTY) continue
                val row = index / 8
                val col = index % 8
                val center = 14 - abs(2 * row - 7) - abs(2 * col - 7)
                val color = if (piece > 0) Draughts.WHITE else Draughts.BLACK
                val value = if (abs(piece) == 2) 315 + center else {
                    val progress = if (color == Draughts.WHITE) 7 - row else row
                    100 + 4 * progress + center
                }
                white += value * color
            }
            return white * side
        }
    }
}
