package ru.draughts.analyzer

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.input.InputManager
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

internal class CaptureOverlay(
    private val context: Context,
    private val preferences: SharedPreferences,
    private val stop: () -> Unit,
    private val calibrate: () -> Unit,
    private val clearBounds: () -> Unit,
    private val sample: (Int) -> Unit,
    private val rotate: () -> Unit,
    private val chooseSide: (Int) -> Unit
) {
    private val manager = context.getSystemService(WindowManager::class.java)
    private val arrows = ArrowView()
    private val status = TextView(context).apply {
        text = "Ищу доску 8×8…"
        textSize = 12f
        setTextColor(Color.rgb(226, 238, 230))
        maxLines = 4
        maxWidth = dp(260)
        setPadding(dp(9), dp(3), dp(9), dp(7))
    }
    private val toolbar = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = panelBackground()
    }
    private val tools = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private val toolbarParams = params(full = false, touch = true).apply {
        x = preferences.getInt(KEY_PANEL_X, dp(8))
        y = preferences.getInt(KEY_PANEL_Y, dp(40))
    }
    private var selection: SelectionView? = null
    private val arrowsParams = params(full = true, touch = false)
    private var details: List<Pair<String, Int>> = emptyList()
    private var expanded = false

    fun show() {
        val dragHandle = control("☰", "Перетащить панель", null)
        dragHandle.setOnTouchListener(DragListener())
        tools.addView(dragHandle)
        tools.addView(control("Ходы", "Показать варианты") { toggleDetails() })
        tools.addView(control("Меню", "Настройки распознавания") { showMenu(it) })
        tools.addView(control("Стоп", "Остановить анализ") { stop() })
        toolbar.addView(tools)
        toolbar.addView(status)
        refreshStyle()
        manager.addView(arrows, arrowsParams)
        manager.addView(toolbar, toolbarParams)
        toolbar.post { clampPanel() }
        arrows.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> clampPanel() }
    }

    private fun showMenu(anchor: View) {
        PopupMenu(context, anchor).apply {
            menu.add(0, 1, 0, "Указать границы доски")
            menu.add(0, 2, 0, "Сбросить границы и образцы")
            menu.add(0, 3, 0, "Ориентация: следующий вариант")
            menu.add(0, 4, 0, "Ход белых")
            menu.add(0, 5, 0, "Ход чёрных")
            menu.add(0, 6, 0, "Определять ход автоматически")
            val styles = menu.addSubMenu("Добавить образец стиля")
            styles.add(0, 10, 0, "Пустая клетка")
            styles.add(0, 11, 0, "Белая шашка")
            styles.add(0, 12, 0, "Белая дамка")
            styles.add(0, 13, 0, "Чёрная шашка")
            styles.add(0, 14, 0, "Чёрная дамка")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> calibrate()
                    2 -> clearBounds()
                    3 -> rotate()
                    4 -> chooseSide(Draughts.WHITE)
                    5 -> chooseSide(Draughts.BLACK)
                    6 -> chooseSide(0)
                    10 -> sample(Draughts.EMPTY)
                    11 -> sample(Draughts.WHITE)
                    12 -> sample(Draughts.WHITE_KING)
                    13 -> sample(Draughts.BLACK)
                    14 -> sample(Draughts.BLACK_KING)
                    else -> return@setOnMenuItemClickListener false
                }
                true
            }
            show()
        }
    }

    fun select(instruction: String, onFinish: (Float?, Float?, Float?, Float?) -> Unit) {
        if (selection != null) return
        toolbar.visibility = View.INVISIBLE
        arrows.visibility = View.INVISIBLE
        val selector = SelectionView(instruction) { left, top, right, bottom ->
            remove(selection)
            selection = null
            toolbar.visibility = View.VISIBLE
            arrows.visibility = View.VISIBLE
            onFinish(left, top, right, bottom)
        }
        try {
            manager.addView(selector, params(full = true, touch = true))
            selection = selector
        } catch (_: RuntimeException) {
            toolbar.visibility = View.VISIBLE
            arrows.visibility = View.VISIBLE
            onFinish(null, null, null, null)
        }
    }

    fun refreshStyle() {
        // Android 12+ blocks touches through an obscuring overlay above this system threshold.
        val limit = if (Build.VERSION.SDK_INT >= 31) {
            context.getSystemService(InputManager::class.java).maximumObscuringOpacityForTouch
        } else 1f
        arrowsParams.alpha = minOf(
            preferences.getInt(CaptureService.KEY_ARROW_ALPHA, 75).coerceIn(0, 100) / 100f,
            (limit - 0.01f).coerceAtLeast(0f)
        )
        if (arrows.isAttachedToWindow) manager.updateViewLayout(arrows, arrowsParams)
        arrows.invalidate()
    }

    fun result(
        geometry: CaptureService.Area,
        rotated: Boolean,
        paths: List<List<Int>>,
        evaluations: List<Pair<String, Int>>
    ) {
        arrows.area = geometry
        arrows.rotated = rotated
        arrows.paths = paths
        arrows.invalidate()
        details = evaluations
        if (details.isEmpty()) {
            status.text = "Нет допустимых ходов"
            status.contentDescription = null
        } else updateDetails()
    }

    fun relocate(geometry: CaptureService.Area) {
        if (arrows.area != geometry) {
            arrows.area = geometry
            arrows.invalidate()
        }
    }

    fun status(message: String) {
        arrows.paths = emptyList()
        arrows.invalidate()
        details = emptyList()
        status.text = message
        status.contentDescription = null
    }

    fun close() {
        remove(selection)
        remove(toolbar)
        remove(arrows)
        selection = null
    }

    private fun remove(view: View?) {
        if (view?.isAttachedToWindow == true) {
            runCatching { manager.removeViewImmediate(view) }
        }
    }

    private fun toggleDetails() {
        expanded = !expanded
        if (details.isNotEmpty()) updateDetails()
    }

    private fun updateDetails() {
        status.text = details.take(if (expanded) 3 else 1).joinToString("\n") { (move, score) ->
            val evaluation = if (abs(score) >= 29_800) {
                if (score > 0) "выигрыш" else "проигрыш"
            } else String.format(Locale.forLanguageTag("ru"), "%+.2f", score / 100f)
            "$move  $evaluation"
        }
        status.contentDescription = "Рекомендация на экране: ${status.text}"
    }

    private fun clampPanel() {
        if (arrows.width <= 0 || arrows.height <= 0 || !toolbar.isAttachedToWindow) return
        toolbarParams.x = toolbarParams.x.coerceIn(0, (arrows.width - toolbar.width).coerceAtLeast(0))
        toolbarParams.y = toolbarParams.y.coerceIn(dp(28), (arrows.height - toolbar.height - dp(28)).coerceAtLeast(dp(28)))
        manager.updateViewLayout(toolbar, toolbarParams)
    }

    private fun control(label: String, description: String, click: ((View) -> Unit)?): TextView =
        TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 13f
            minHeight = dp(38)
            setPadding(dp(10), 0, dp(10), 0)
            setTextColor(Color.WHITE)
            contentDescription = description
            if (click != null) setOnClickListener(click)
        }

    private fun params(full: Boolean, touch: Boolean): WindowManager.LayoutParams {
        val size = if (full) WindowManager.LayoutParams.MATCH_PARENT else WindowManager.LayoutParams.WRAP_CONTENT
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            (if (full) WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS else 0) or
            (if (touch) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        return WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            if (Build.VERSION.SDK_INT >= 30 && full) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                setFitInsetsTypes(0)
            } else if (Build.VERSION.SDK_INT >= 28 && full) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun panelBackground() = GradientDrawable().apply {
        setColor(Color.rgb(22, 38, 31))
        setStroke(dp(1), Color.rgb(67, 96, 80))
        cornerRadius = dp(12).toFloat()
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density + 0.5f).toInt()

    private inner class DragListener : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = toolbarParams.x
                    startY = toolbarParams.y
                }
                MotionEvent.ACTION_MOVE -> {
                    toolbarParams.x = startX + (event.rawX - downX).toInt()
                    toolbarParams.y = startY + (event.rawY - downY).toInt()
                    clampPanel()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> preferences.edit()
                    .putInt(KEY_PANEL_X, toolbarParams.x).putInt(KEY_PANEL_Y, toolbarParams.y).apply()
                else -> return false
            }
            return true
        }
    }

    private inner class ArrowView : View(context) {
        var area: CaptureService.Area? = null
        var paths: List<List<Int>> = emptyList()
        var rotated = false
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val tip = Path()
        private val windowPosition = IntArray(2)

        override fun onDraw(canvas: Canvas) {
            val board = area ?: return
            getLocationOnScreen(windowPosition)
            val usableWidth = width + windowPosition[0]
            val usableHeight = height + windowPosition[1]
            if (usableHeight <= 0 || abs(usableWidth.toFloat() / usableHeight - board.screenAspect) > 0.025f) return
            val left = board.x * usableWidth - windowPosition[0]
            val top = board.y * usableHeight - windowPosition[1]
            val horizontalStep = board.width * usableWidth / 8
            val verticalStep = board.height * usableHeight / 8
            val thickness = dp(preferences.getInt(CaptureService.KEY_ARROW_WIDTH, 4).coerceIn(1, 12)).toFloat()
            val primaryColor = preferences.getInt(CaptureService.KEY_ARROW_COLOR, 0xff39ef86.toInt())
            paths.indices.reversed().forEach { index ->
                val path = paths[index]
                val color = when (index) {
                    0 -> primaryColor
                    1 -> 0xffffb958.toInt()
                    else -> 0xff68c6ff.toInt()
                }
                for (i in 0 until path.lastIndex) {
                    val start = if (rotated) 63 - path[i] else path[i]
                    val end = if (rotated) 63 - path[i + 1] else path[i + 1]
                    drawArrow(canvas,
                        left + (start % 8 + .5f) * horizontalStep,
                        top + (start / 8 + .5f) * verticalStep,
                        left + (end % 8 + .5f) * horizontalStep,
                        top + (end / 8 + .5f) * verticalStep,
                        horizontalStep * .22f, thickness, color)
                }
            }
        }

        private fun drawArrow(
            canvas: Canvas, startX: Float, startY: Float, endX: Float, endY: Float,
            tipLength: Float, thickness: Float, color: Int
        ) {
            val direction = atan2(endY - startY, endX - startX)
            val x = endX - cos(direction) * tipLength * .45f
            val y = endY - sin(direction) * tipLength * .45f
            paint.color = color
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = thickness
            canvas.drawLine(startX + cos(direction) * tipLength, startY + sin(direction) * tipLength, x, y, paint)
            paint.style = Paint.Style.FILL
            tip.reset()
            tip.moveTo(x, y)
            tip.lineTo(x - cos(direction - .52f) * tipLength, y - sin(direction - .52f) * tipLength)
            tip.lineTo(x - cos(direction + .52f) * tipLength, y - sin(direction + .52f) * tipLength)
            tip.close()
            canvas.drawPath(tip, paint)
        }
    }

    private inner class SelectionView(
        private val instruction: String,
        private val finish: (Float?, Float?, Float?, Float?) -> Unit
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var startX = 0f
        private var startY = 0f
        private var endX = 0f
        private var endY = 0f
        private var active = false

        init {
            contentDescription = instruction
        }

        override fun onDraw(canvas: Canvas) {
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(230, 22, 38, 31)
            canvas.drawRoundRect(dp(8).toFloat(), dp(30).toFloat(), width - dp(8).toFloat(), dp(80).toFloat(),
                dp(10).toFloat(), dp(10).toFloat(), paint)
            paint.color = Color.WHITE
            paint.textSize = dp(14).toFloat()
            val available = (width - dp(36)).coerceAtLeast(1)
            val lineLength = paint.breakText(instruction, true, available.toFloat(), null)
            canvas.drawText(instruction.substring(0, lineLength).trim(), dp(16).toFloat(), dp(50).toFloat(), paint)
            val remainder = instruction.substring(lineLength).trim()
            canvas.drawText(if (remainder.isEmpty()) "Коснитесь заголовка для отмены" else remainder,
                dp(16).toFloat(), dp(69).toFloat(), paint)
            if (active) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = dp(3).toFloat()
                paint.color = 0xff39ef86.toInt()
                canvas.drawRect(minOf(startX, endX), minOf(startY, endY),
                    maxOf(startX, endX), maxOf(startY, endY), paint)
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (event.y in dp(30).toFloat()..dp(80).toFloat()) {
                        finish(null, null, null, null)
                    } else {
                        active = true
                        startX = event.x
                        startY = event.y
                        endX = event.x
                        endY = event.y
                        invalidate()
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    endX = event.x
                    endY = event.y
                    invalidate()
                }
                MotionEvent.ACTION_UP -> if (active && width > 0 && height > 0) {
                    finish(startX / width, startY / height, event.x / width, event.y / height)
                }
                MotionEvent.ACTION_CANCEL -> finish(null, null, null, null)
            }
            return true
        }
    }

    companion object {
        private const val KEY_PANEL_X = "overlay_x"
        private const val KEY_PANEL_Y = "overlay_y"
    }
}
