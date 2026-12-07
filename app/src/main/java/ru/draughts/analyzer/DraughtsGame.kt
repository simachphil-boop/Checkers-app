package ru.draughts.analyzer

import kotlin.math.abs

/** Local game history and board-based adjudication under the IDF draughts-64 rules, §7. */
class DraughtsGame(start: IntArray = Draughts.initial(), initialSide: Int = Draughts.WHITE) {
    enum class Outcome {
        IN_PROGRESS, WHITE_WINS, BLACK_WINS, DRAW_AGREEMENT, DRAW_REPETITION,
        DRAW_KING_MOVES, DRAW_MATERIAL_LIMIT, DRAW_LONE_KING_LIMIT, DRAW_REGULATION
    }

    private data class State(
        val board: IntArray,
        val side: Int,
        val move: Draughts.Move? = null,
        val quietKingPlies: Int = 0,
        val sameMaterialPlies: Int = 0,
        val materialStart: Int = 0,
        val regulationStart: Int = 0,
        val regulationSide: Int = 0,
        val agreed: Outcome? = null
    )

    init {
        require(initialSide == Draughts.WHITE || initialSide == Draughts.BLACK)
        require(start.size == 64 && start.indices.all {
            start[it] in -2..2 && (start[it] == 0 || Draughts.isPlayable(it))
        })
    }

    private val states = arrayListOf(State(start.copyOf(), initialSide, regulationSide = regulationSide(start)))
    private val state get() = states.last()
    val board: IntArray get() = state.board.copyOf()
    val side: Int get() = state.side
    val moves: List<Draughts.Move> get() = states.mapNotNull { it.move }
    val canUndo: Boolean get() = states.size > 1

    fun legalMoves(): List<Draughts.Move> = if (outcome() == Outcome.IN_PROGRESS) {
        Draughts.legalMoves(state.board, side)
    } else emptyList()

    fun play(move: Draughts.Move): Boolean {
        if (move !in legalMoves()) return false
        val before = state
        val after = Draughts.apply(before.board, move)
        val regulation = regulationSide(after)
        val changedMaterial = move.captures.isNotEmpty() || move.promotes
        states.add(State(
            board = after,
            side = -before.side,
            move = move,
            quietKingPlies = if (move.captures.isEmpty() && abs(before.board[move.path.first()]) == 2) {
                before.quietKingPlies + 1
            } else 0,
            sameMaterialPlies = if (changedMaterial) 0 else before.sameMaterialPlies + 1,
            materialStart = if (changedMaterial) states.size else before.materialStart,
            regulationStart = if (regulation != before.regulationSide || changedMaterial) {
                states.size
            } else before.regulationStart,
            regulationSide = regulation
        ))
        return true
    }

    fun undo(): Boolean {
        if (!canUndo) return false
        states.removeAt(states.lastIndex)
        return true
    }

    fun outcome(): Outcome {
        state.agreed?.let { return it }
        if (Draughts.legalMoves(state.board, side).isEmpty()) {
            return if (side == Draughts.WHITE) Outcome.BLACK_WINS else Outcome.WHITE_WINS
        }
        // Earlier positions before a capture or promotion cannot match this board.
        val current = state
        var repetitions = 0
        for (index in states.lastIndex downTo current.materialStart step 2) {
            if (states[index].board.contentEquals(current.board) && ++repetitions == 3) {
                return Outcome.DRAW_REPETITION
            }
        }
        if (current.quietKingPlies >= 30) return Outcome.DRAW_KING_MOVES
        val whiteKings = current.board.count { it == Draughts.WHITE_KING }
        val blackKings = current.board.count { it == Draughts.BLACK_KING }
        val whiteMen = current.board.count { it == Draughts.WHITE }
        val blackMen = current.board.count { it == Draughts.BLACK }
        val pieces = whiteKings + blackKings + whiteMen + blackMen
        if (whiteKings > 0 && blackKings > 0) {
            val threshold = when (pieces) {
                4, 5 -> 60
                6, 7 -> 120
                else -> Int.MAX_VALUE
            }
            if (current.sameMaterialPlies >= threshold) return Outcome.DRAW_MATERIAL_LIMIT
        }
        if (whiteKings >= 3 && blackKings == 1 && blackMen == 0 &&
            movesSince(current.materialStart, Draughts.WHITE) >= 15 ||
            blackKings >= 3 && whiteKings == 1 && whiteMen == 0 &&
            movesSince(current.materialStart, Draughts.BLACK) >= 15
        ) return Outcome.DRAW_LONE_KING_LIMIT
        return Outcome.IN_PROGRESS
    }

    /** IDF §7.2.7–8 leave an exception for a demonstrably winning position. */
    fun regulationDrawAvailable(): Boolean = state.regulationSide != 0 &&
        movesSince(state.regulationStart, if (state.regulationSide == BOTH) -side else state.regulationSide) >= 5 &&
        outcome() == Outcome.IN_PROGRESS

    fun agreeDraw(): Boolean = setDraw(Outcome.DRAW_AGREEMENT)

    fun claimRegulationDraw(): Boolean =
        regulationDrawAvailable() && setDraw(Outcome.DRAW_REGULATION)

    private fun setDraw(outcome: Outcome): Boolean {
        if (outcome() != Outcome.IN_PROGRESS) return false
        states[states.lastIndex] = state.copy(agreed = outcome)
        return true
    }

    private fun movesSince(start: Int, bySide: Int): Int {
        val plies = states.lastIndex - start
        return (plies + if (states[start].side == bySide) 1 else 0) / 2
    }

    private companion object {
        const val BOTH = 3

        fun regulationSide(board: IntArray): Int {
            val white = board.indices.filter { board[it] > 0 }
            val black = board.indices.filter { board[it] < 0 }
            if (white.size == 1 && board[white.single()] == Draughts.WHITE_KING &&
                black.size == 1 && board[black.single()] == Draughts.BLACK_KING
            ) return BOTH
            if (eligible(board, white, black)) return Draughts.WHITE
            if (eligible(board, black, white)) return Draughts.BLACK
            return 0
        }

        fun eligible(board: IntArray, strong: List<Int>, weak: List<Int>): Boolean {
            if (weak.size != 1 || abs(board[weak.single()]) != 2 || strong.none { abs(board[it]) == 2 }) return false
            val loneKing = weak.single()
            return strong.size == 2 || strong.size == 3 && loneKing / 8 + loneKing % 8 == 7
        }
    }
}
