package ru.draughts.analyzer

/** Accepts a position only after two matching samples, and infers the turn from legal moves. */
internal class PositionTracker {
    private var candidate: IntArray? = null
    private var current: IntArray? = null
    private var turn: Int? = null

    data class Update(val pieces: IntArray, val turn: Int?)

    fun reset() {
        candidate = null
        current = null
        turn = null
    }

    fun interrupt() {
        candidate = null
    }

    fun seed(side: Int) {
        turn = side
    }

    fun offer(pieces: IntArray): Update? {
        if (pieces.contentEquals(current)) {
            candidate = null
            return null
        }
        if (!pieces.contentEquals(candidate)) {
            candidate = pieces.copyOf()
            return null
        }
        val previous = current
        turn = when {
            pieces.contentEquals(Draughts.initial()) -> Draughts.WHITE
            previous == null -> turn
            else -> {
                val sides = turn?.let(::listOf) ?: listOf(Draughts.WHITE, Draughts.BLACK)
                sides.singleOrNull { side ->
                    Draughts.legalMoves(previous, side).any {
                        Draughts.apply(previous, it).contentEquals(pieces)
                    }
                }?.let { -it }
            }
        }
        current = pieces.copyOf()
        candidate = null
        return Update(pieces, turn)
    }
}
