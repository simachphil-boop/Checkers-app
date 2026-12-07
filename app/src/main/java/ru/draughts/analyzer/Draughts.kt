package ru.draughts.analyzer

import kotlin.math.abs

/** Standard 8×8 Russian draughts. The board is stored row-major, with a8 at index 0. */
object Draughts {
    const val EMPTY = 0
    const val WHITE = 1
    const val BLACK = -1
    const val WHITE_KING = 2
    const val BLACK_KING = -2

    private val playable = (0 until 64).filter(::isPlayable).toIntArray()
    private val rays = Array(64) { start ->
        listOf(-1 to -1, -1 to 1, 1 to -1, 1 to 1).map { (dr, dc) ->
            (1..7).mapNotNull { distance ->
                val row = start / 8 + dr * distance
                val col = start % 8 + dc * distance
                if (row in 0..7 && col in 0..7) row * 8 + col else null
            }.toIntArray()
        }
    }

    data class Move(val path: List<Int>, val captures: List<Int> = emptyList(), val promotes: Boolean = false) {
        override fun toString(): String = path.joinToString(if (captures.isEmpty()) "-" else ":") { square(it) }
    }

    fun isPlayable(index: Int): Boolean = index in 0..63 && (index / 8 + index % 8) % 2 == 1

    fun initial(): IntArray = IntArray(64) { index ->
        when {
            !isPlayable(index) -> EMPTY
            index / 8 < 3 -> BLACK
            index / 8 > 4 -> WHITE
            else -> EMPTY
        }
    }

    fun square(index: Int): String {
        require(index in 0..63)
        return "${'a' + index % 8}${8 - index / 8}"
    }

    fun index(square: String): Int {
        if (square.length != 2) return -1
        val col = square[0].lowercaseChar() - 'a'
        val rank = square[1] - '0'
        return if (col in 0..7 && rank in 1..8) (8 - rank) * 8 + col else -1
    }

    fun legalMoves(board: IntArray, side: Int): List<Move> = generate(board, side)

    internal fun generate(board: IntArray, side: Int): List<Move> {
        require(board.size == 64 && (side == WHITE || side == BLACK))
        val captures = ArrayList<Move>()
        // During the turn, beaten pieces stay on their original squares and block the diagonals.
        val working = board.copyOf()
        for (start in playable) {
            val piece = working[start]
            if (piece * side > 0) capture(
                working, start, piece, 0L, arrayListOf(start), arrayListOf(), false, captures
            )
        }
        if (captures.isNotEmpty()) return captures

        val quiet = ArrayList<Move>()
        for (start in playable) {
            val piece = board[start]
            if (piece * side <= 0) continue
            for (ray in rays[start]) {
                if (abs(piece) == 1 && (ray.isEmpty() || (ray[0] / 8 - start / 8) * side >= 0)) continue
                for (destination in ray) {
                    if (board[destination] != EMPTY) break
                    quiet.add(Move(listOf(start, destination), promotes = abs(piece) == 1 && promotion(destination, side)))
                    if (abs(piece) == 1) break
                }
            }
        }
        return quiet
    }

    private fun capture(
        board: IntArray,
        from: Int,
        piece: Int,
        taken: Long,
        path: ArrayList<Int>,
        victims: ArrayList<Int>,
        promoted: Boolean,
        result: ArrayList<Move>
    ) {
        var continued = false
        for (ray in rays[from]) {
            var victimOffset = 0
            if (abs(piece) == 2) {
                while (victimOffset < ray.size && board[ray[victimOffset]] == EMPTY) victimOffset++
            }
            if (victimOffset + 1 >= ray.size) continue
            val victim = ray[victimOffset]
            val victimBit = 1L shl victim
            if (board[victim] * piece >= 0 || taken and victimBit != 0L) continue
            for (landingOffset in victimOffset + 1 until ray.size) {
                val landing = ray[landingOffset]
                if (board[landing] != EMPTY) break
                val crowns = abs(piece) == 1 && promotion(landing, piece)
                val nextPiece = if (crowns) piece * 2 else piece
                continued = true
                board[from] = EMPTY
                board[landing] = nextPiece
                path.add(landing)
                victims.add(victim)
                capture(board, landing, nextPiece, taken or victimBit, path, victims, promoted || crowns, result)
                victims.removeAt(victims.lastIndex)
                path.removeAt(path.lastIndex)
                board[landing] = EMPTY
                board[from] = piece
                if (abs(piece) == 1) break
            }
        }
        if (!continued && victims.isNotEmpty()) result.add(Move(path.toList(), victims.toList(), promoted))
    }

    private fun promotion(index: Int, side: Int): Boolean =
        (side == WHITE && index < 8) || (side == BLACK && index >= 56)

    /** Applies a move returned by [legalMoves]. */
    fun apply(board: IntArray, move: Move): IntArray = board.copyOf().also { next ->
        val piece = board[move.path.first()]
        next[move.path.first()] = EMPTY
        for (victim in move.captures) next[victim] = EMPTY
        next[move.path.last()] = if (move.promotes) piece * 2 else piece
    }
}
