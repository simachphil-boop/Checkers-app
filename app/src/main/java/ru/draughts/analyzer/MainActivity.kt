package ru.draughts.analyzer

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.widget.*
import java.util.concurrent.Executors
import java.util.concurrent.Future

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private var search: Future<*>? = null
    private var board = Draughts.initial()
    private var side = Draughts.WHITE
    private var game = DraughtsGame()
    private var selected = -1
    private var editor = false
    private var piece = 1
    private var review: List<Pair<IntArray, Int>> = emptyList()
    private var reviewIndex = 0
    private var reviewText: String? = null
    private var choices: List<List<Int>> = emptyList()
    private lateinit var boardView: BoardView
    private lateinit var result: TextView
    private lateinit var status: TextView
    private lateinit var controls: LinearLayout
    private val prefs by lazy { getSharedPreferences(CaptureService.PREFERENCES, MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.getIntArray("board")?.takeIf { it.size == 64 }?.let { board = it }
        side = savedInstanceState?.getInt("side", 1) ?: 1
        editor = savedInstanceState?.getBoolean("editor") ?: false
        game = DraughtsGame(board, side)
        reviewText = savedInstanceState?.getString("review")
        reviewText?.let { review = parseGame(it) }
        reviewIndex = savedInstanceState?.getInt("review_index") ?: 0
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(28), dp(18), dp(24))
            setBackgroundColor(0xff141e24.toInt())
        }
        setContentView(ScrollView(this).apply {
            addView(root)
            if (Build.VERSION.SDK_INT >= 30) setOnApplyWindowInsetsListener { _, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                setPadding(bars.left, bars.top, bars.right, bars.bottom)
                WindowInsets.CONSUMED
            }
        })
        root.addView(label("Шашечный анализатор", 25))
        root.addView(row("Анализ экрана" to ::startCapture, "Остановить" to { CaptureService.stop(this) }))
        status = label("", 16)
        root.addView(status)
        boardView = BoardView().apply {
            contentDescription = "Шашечная доска"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        root.addView(boardView, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(12)
            bottomMargin = dp(12)
        })
        root.addView(row("Играть" to { switchMode(false) }, "Редактор" to { switchMode(true) }, "Разбор партии" to ::importGame))
        controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(controls)
        result = label("", 16).apply { setTextIsSelectable(true) }
        root.addView(result)
        root.addView(row("Настройки анализа" to ::showSettings))
        refreshControls()
        update()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun label(value: String, size: Int) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(0xffe6f0ee.toInt())
        setPadding(0, dp(5), 0, dp(5))
    }

    private fun row(vararg actions: Pair<String, () -> Unit>) = LinearLayout(this).apply {
        actions.forEach { (title, action) ->
            addView(Button(this@MainActivity).apply {
                text = title
                isAllCaps = false
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
    }

    private fun switchMode(edit: Boolean) {
        if (editor == edit && review.isEmpty()) return
        review = emptyList()
        reviewText = null
        editor = edit
        game = DraughtsGame(board, side)
        selected = -1
        refreshControls()
        update()
    }

    private fun refreshControls() {
        controls.removeAllViews()
        if (review.isNotEmpty()) {
            controls.addView(row("‹ Назад" to { showPly(reviewIndex - 1) }, "Вперёд ›" to { showPly(reviewIndex + 1) }))
            return
        }
        if (editor) {
            controls.addView(Spinner(this).apply {
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                    listOf("Белая шашка", "Белая дамка", "Чёрная шашка", "Чёрная дамка", "Пустая клетка"))
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                        piece = intArrayOf(1, 2, -1, -2, 0)[position]
                    }
                }
            })
            controls.addView(row("Сменить очередь" to { side = -side; update() }, "Очистить" to { board = IntArray(64); update() }))
        }
        controls.addView(row("Начальная позиция" to {
            game = DraughtsGame()
            syncGame()
        }))
        if (!editor) controls.addView(row("Отменить ход" to {
            if (game.undo()) syncGame()
        }, "Ничья" to ::drawDialog))
    }

    private fun update() {
        val turn = if (side == 1) "Ход белых" else "Ход чёрных"
        status.text = if (review.isEmpty()) turn else "Ход ${reviewIndex} из ${review.lastIndex} · $turn"
        choices = emptyList()
        boardView.invalidate()
        search?.cancel(true)
        val position = board.copyOf()
        val turnSide = side
        val token = ++revision
        if (!editor && review.isEmpty()) {
            val outcome = game.outcome()
            if (outcome != DraughtsGame.Outcome.IN_PROGRESS) {
                result.text = when (outcome) {
                    DraughtsGame.Outcome.WHITE_WINS -> "Белые выиграли"
                    DraughtsGame.Outcome.BLACK_WINS -> "Чёрные выиграли"
                    DraughtsGame.Outcome.DRAW_REPETITION -> "Ничья · троекратное повторение позиции"
                    else -> "Ничья"
                }
                return
            }
        }
        result.text = "Анализ позиции…"
        search = worker.submit {
            val analysis = DraughtsEngine().analyze(position, turnSide, cancelled = { Thread.currentThread().isInterrupted })
            runOnUiThread {
                if (token != revision || isDestroyed) return@runOnUiThread
                choices = analysis.variants.map { it.move.path }
                result.text = if (analysis.variants.isEmpty()) "Допустимых ходов нет"
                else analysis.variants.mapIndexed { i, variant ->
                    val evaluation = if (kotlin.math.abs(variant.score) >= 9000) {
                        if (variant.score > 0) "выигрыш" else "проигрыш"
                    } else "%+.2f".format(variant.score / 100.0)
                    "${i + 1}. $evaluation  ·  ${variant.line.joinToString("  ")}"
                }.joinToString("\n") + "\nГлубина поиска: ${analysis.depth}"
                boardView.invalidate()
            }
        }
    }

    private var revision = 0

    private fun tap(index: Int) {
        if (review.isNotEmpty() || (index / 8 + index % 8) % 2 == 0) return
        if (editor) {
            val promotionRow = (piece == 1 && index / 8 == 0) || (piece == -1 && index / 8 == 7)
            board[index] = if (promotionRow) piece * 2 else piece
            update()
            return
        }
        val moves = game.legalMoves()
        val matches = moves.filter { it.path.first() == selected && it.path.last() == index }
        if (matches.size == 1) play(matches.single())
        else if (matches.size > 1) {
            AlertDialog.Builder(this).setTitle("Выберите цепочку взятий")
                .setItems(matches.map { it.toString() }.toTypedArray()) { _, which -> play(matches[which]) }.show()
        } else {
            selected = if (moves.any { it.path.first() == index }) index else -1
            boardView.invalidate()
        }
    }

    private fun play(move: Draughts.Move) {
        if (game.play(move)) syncGame()
    }

    private fun syncGame() {
        board = game.board
        side = game.side
        selected = -1
        update()
    }

    private fun drawDialog() {
        if (game.outcome() != DraughtsGame.Outcome.IN_PROGRESS) return
        val regulated = game.regulationDrawAvailable()
        AlertDialog.Builder(this).setTitle("Оформить ничью?")
            .setMessage(if (regulated) "Подтвердите ничью по регламенту или по соглашению сторон." else "Обе стороны должны согласиться на ничью.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("По соглашению") { _, _ -> if (game.agreeDraw()) update() }
            .apply {
                if (regulated) setNeutralButton("По регламенту") { _, _ -> if (game.claimRegulationDraw()) update() }
            }.show()
    }

    private fun importGame() {
        val input = EditText(this).apply {
            hint = "1. c3-d4 f6-e5 2. d4:f6"
            minLines = 4
        }
        val dialog = AlertDialog.Builder(this).setTitle("Разбор партии").setView(input)
            .setNegativeButton("Отмена", null).setPositiveButton("Открыть", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    val text = input.text.toString()
                    review = parseGame(text)
                    reviewText = text
                    selected = -1
                    refreshControls()
                    showPly(0)
                    dialog.dismiss()
                } catch (error: IllegalArgumentException) {
                    input.error = error.message
                }
            }
        }
        dialog.show()
    }

    private fun showPly(index: Int) {
        reviewIndex = index.coerceIn(review.indices)
        val (position, turn) = review[reviewIndex]
        board = position.copyOf()
        side = turn
        update()
    }

    private fun startCapture() {
        AlertDialog.Builder(this).setTitle("Анализ экрана")
            .setMessage("Используйте подсказки в тренировках, локальных партиях и режимах, где они разрешены. Android запросит разрешение на захват.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Продолжить") { _, _ ->
                if (Settings.canDrawOverlays(this)) requestCapture()
                else startActivityForResult(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")), 41)
            }.show()
    }

    private fun requestCapture() = startActivityForResult(CaptureService.consentIntent(this), 42)

    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 41) {
            if (Settings.canDrawOverlays(this)) requestCapture()
            else Toast.makeText(this, "Для стрелок нужно разрешение на показ поверх приложений", Toast.LENGTH_LONG).show()
        }
        if (requestCode == 42 && resultCode == RESULT_OK && data != null) CaptureService.start(this, resultCode, data)
    }

    private fun showSettings() {
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), 0, dp(20), 0) }
        fun caption(text: String) = panel.addView(TextView(this).apply { this.text = text })
        fun slider(key: String, initial: Int, maxValue: Int, minValue: Int): SeekBar =
            SeekBar(this).apply {
                max = maxValue - minValue
                progress = prefs.getInt(key, initial) - minValue
                panel.addView(this)
            }
        fun selector(captionText: String, items: List<String>, index: Int) = Spinner(this).apply {
            caption(captionText)
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
            setSelection(index)
            panel.addView(this)
        }
        val sides = intArrayOf(0, 1, -1)
        val colors = intArrayOf(0xff43e58c.toInt(), 0xff4cd2ff.toInt(), 0xffffc65a.toInt(), 0xfff485c8.toInt())
        val sideList = selector("Сторона анализа экрана", listOf("Автоматически", "Белые", "Чёрные"),
            sides.indexOf(prefs.getInt(CaptureService.KEY_LIVE_SIDE, 0)).coerceAtLeast(0))
        val colorList = selector("Цвет главной стрелки", listOf("Зелёный", "Голубой", "Янтарный", "Розовый"),
            colors.indexOf(prefs.getInt(CaptureService.KEY_ARROW_COLOR, colors[0])).coerceAtLeast(0))
        caption("Непрозрачность стрелок")
        val opacity = slider(CaptureService.KEY_ARROW_ALPHA, 80, 100, 15)
        caption("Толщина стрелок")
        val width = slider(CaptureService.KEY_ARROW_WIDTH, 5, 14, 2)
        AlertDialog.Builder(this).setTitle("Настройки анализа").setView(panel)
            .setNegativeButton("Отмена", null).setPositiveButton("Сохранить") { _, _ ->
                prefs.edit().putInt(CaptureService.KEY_LIVE_SIDE, sides[sideList.selectedItemPosition])
                    .putInt(CaptureService.KEY_ARROW_COLOR, colors[colorList.selectedItemPosition])
                    .putInt(CaptureService.KEY_ARROW_ALPHA, opacity.progress + 15).putInt(CaptureService.KEY_ARROW_WIDTH, width.progress + 2).apply()
            }.show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putIntArray("board", board)
        outState.putInt("side", side)
        outState.putBoolean("editor", editor)
        outState.putString("review", reviewText)
        outState.putInt("review_index", reviewIndex)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        search?.cancel(true)
        worker.shutdownNow()
        super.onDestroy()
    }

    private inner class BoardView : View(this@MainActivity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val side = MeasureSpec.getSize(widthMeasureSpec).coerceAtMost(dp(500))
            setMeasuredDimension(side, side)
        }

        override fun onDraw(canvas: Canvas) {
            val cell = width / 8f
            for (index in board.indices) {
                val row = index / 8
                val col = index % 8
                val x = col * cell
                val y = row * cell
                paint.color = when {
                    index == selected -> 0xff4daf9c.toInt()
                    (row + col) % 2 == 0 -> 0xffe8ddc6.toInt()
                    else -> 0xff57756b.toInt()
                }
                canvas.drawRect(x, y, x + cell, y + cell, paint)
                val piece = board[index]
                if (piece == 0) continue
                paint.color = if (piece > 0) 0xfff5eede.toInt() else 0xff19242b.toInt()
                canvas.drawCircle(x + cell / 2, y + cell / 2, cell * .38f, paint)
                paint.color = if (piece > 0) 0xffb49e79.toInt() else 0xff8ca19d.toInt()
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = cell * .035f
                canvas.drawCircle(x + cell / 2, y + cell / 2, cell * .28f, paint)
                if (kotlin.math.abs(piece) == 2) canvas.drawCircle(x + cell / 2, y + cell / 2, cell * .16f, paint)
                paint.style = Paint.Style.FILL
            }
            choices.withIndex().reversed().forEach { (rank, path) ->
                paint.color = intArrayOf(0xca39ed85.toInt(), 0xaa42c8fa.toInt(), 0xaaffba52.toInt())[rank]
                paint.strokeWidth = cell * .09f
                paint.strokeCap = Paint.Cap.ROUND
                path.zipWithNext().forEach { (from, to) ->
                    val x1 = (from % 8 + .5f) * cell
                    val y1 = (from / 8 + .5f) * cell
                    val x2 = (to % 8 + .5f) * cell
                    val y2 = (to / 8 + .5f) * cell
                    canvas.drawLine(x1, y1, x2, y2, paint)
                    val angle = kotlin.math.atan2(y2 - y1, x2 - x1)
                    for (offset in floatArrayOf(-.55f, .55f)) {
                        canvas.drawLine(x2, y2, x2 - cell * .27f * kotlin.math.cos(angle + offset),
                            y2 - cell * .27f * kotlin.math.sin(angle + offset), paint)
                    }
                }
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.action == MotionEvent.ACTION_UP && event.x >= 0 && event.y >= 0 && event.x < width && event.y < height) {
                performClick()
                tap((event.y * 8 / height).toInt() * 8 + (event.x * 8 / width).toInt())
            }
            return true
        }

        override fun performClick(): Boolean = super.performClick()
    }
}
