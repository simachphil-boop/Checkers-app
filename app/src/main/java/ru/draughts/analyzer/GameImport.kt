package ru.draughts.analyzer

internal fun parseGame(text: String): List<Pair<IntArray, Int>> {
    val cleaned = text.lowercase()
        .replace(Regex("""(?m);[^\n]*"""), " ")
        .replace(Regex("""\{[^}]*}"""), " ")
        .replace(Regex("""(?m)^\s*\[[^\n]*]"""), " ")
        .replace(Regex("""\b\d+\.{1,3}"""), " ")
        .replace(Regex("""[!?]+"""), "")
    val tokens = cleaned.trim().split(Regex("""\s+""")).filter { it.isNotBlank() }
    val moveToken = Regex("""[a-h][1-8](?:[-:x][a-h][1-8])+|\d{1,2}(?:[-:x]\d{1,2})+""")
    var board = Draughts.initial()
    var side = Draughts.WHITE
    val positions = mutableListOf(board to side)
    for ((index, token) in tokens.withIndex()) {
        if (token in setOf("1-0", "0-1", "1/2-1/2", "½-½", "*") && index == tokens.lastIndex) break
        require(moveToken.matches(token)) { "Не удалось прочитать ход «$token»" }
        val squares = token.split('-', ':', 'x').map { square ->
            val number = square.toIntOrNull()
            if (number == null) Draughts.index(square)
            else if (number in 1..32) {
                val row = (number - 1) / 4
                row * 8 + ((number - 1) % 4) * 2 + (row + 1) % 2
            } else -1
        }
        val capture = ':' in token || 'x' in token
        val moves = Draughts.legalMoves(board, side).filter {
            (it.captures.isNotEmpty() == capture) && (it.path == squares ||
                (squares.size == 2 && it.path.first() == squares.first() && it.path.last() == squares.last()))
        }
        require(moves.isNotEmpty()) { "Недопустимый ход «$token»" }
        require(moves.size == 1) { "Укажите все клетки цепочки «$token»" }
        board = Draughts.apply(board, moves.single())
        side = -side
        positions.add(board to side)
    }
    require(positions.size > 1) { "Добавьте хотя бы один ход" }
    return positions
}
