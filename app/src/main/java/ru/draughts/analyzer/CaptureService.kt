package ru.draughts.analyzer

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.roundToInt

class CaptureService : Service() {
    private val ui = Handler(Looper.getMainLooper())
    private val captureThread = HandlerThread("Board recognition")
    private lateinit var worker: Handler
    private val search = Executors.newSingleThreadExecutor()
    private val generation = AtomicInteger()
    private val tracker = PositionTracker()
    private val recognizer = BoardRecognizer()
    private lateinit var preferences: SharedPreferences
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var overlay: CaptureOverlay? = null
    @Volatile private var closed = false

    // Owned by the capture thread.
    private var frame: PixelFrame? = null
    private var detected: RecognizedBoard? = null
    private var current: PositionTracker.Update? = null
    private var manual: BoardBounds? = null
    private var style: BoardStyle? = null
    private var explicitRotation: Boolean? = null
    private var knownRotation: Boolean? = null
    private var sideOverride = 0
    private var lastRead = 0L
    private var failedReads = 0
    private var calibrating = false
    private var alignmentSize = Point()
    private var pixels = IntArray(0)
    private var analysisInvalidated = true
    private var scheduledRead = false
    private var confirmation: Runnable? = null

    private val callback = object : MediaProjection.Callback() {
        override fun onStop() = fail("Захват экрана завершён")
        override fun onCapturedContentResize(width: Int, height: Int) {
            if (closed || width <= 0 || height <= 0) return
            val newSize = Point(width, height)
            if (alignmentSize == newSize) return
            try {
                resize(newSize)
            } catch (_: RuntimeException) {
                fail("Не удалось обновить захват экрана")
            }
        }
    }

    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == KEY_LIVE_SIDE) {
            worker.post {
                val selected = preferences.getInt(KEY_LIVE_SIDE, 0)
                if (sideOverride != selected) {
                    sideOverride = selected
                    updateAnalysis()
                }
            }
        } else {
            overlay?.refreshStyle()
        }
    }

    override fun onCreate() {
        super.onCreate()
        captureThread.start()
        worker = Handler(captureThread.looper)
        preferences = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
        preferences.registerOnSharedPreferenceChangeListener(preferenceListener)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (overlay != null) return START_NOT_STICKY
        val data = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_DATA)
        }
        if (data == null || !Settings.canDrawOverlays(this)) {
            fail("Для запуска разрешите показ поверх других окон и захват экрана")
            return START_NOT_STICKY
        }
        try {
            val notification = notification()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            overlay = CaptureOverlay(this, preferences,
                stop = { stopSelf() },
                calibrate = ::selectBounds,
                clearBounds = { worker.post { clearCalibration() } },
                sample = ::selectSample,
                rotate = { worker.post { cycleRotation() } },
                chooseSide = { side -> worker.post { chooseSide(side) } }
            ).also(CaptureOverlay::show)
            val initialSize = screenSize()
            worker.post {
                if (closed) return@post
                try {
                    initialize(intent.getIntExtra(EXTRA_RESULT, Activity.RESULT_CANCELED), data, initialSize)
                } catch (_: RuntimeException) {
                    fail("Не удалось начать запись экрана. Повторите запрос разрешения.")
                }
            }
        } catch (_: RuntimeException) {
            fail("Не удалось открыть окно анализа")
        }
        return START_NOT_STICKY
    }

    private fun initialize(result: Int, data: Intent, size: Point) {
        val manager = getSystemService(MediaProjectionManager::class.java)
        val session = requireNotNull(manager.getMediaProjection(result, data))
        projection = session
        session.registerCallback(callback, worker)
        style = preferences.getString(KEY_STYLE, null)?.let {
            runCatching { BoardStyle.decode(it) }.getOrNull()
        }
        sideOverride = preferences.getInt(KEY_LIVE_SIDE, 0)
        explicitRotation = preferences.getInt(KEY_ROTATION, 0).let {
            if (it == 0) null else it == 2
        }
        val target = createReader(size)
        display = session.createVirtualDisplay(
            "Локальный анализ доски", target.width, target.height, density(target.width, size.x),
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, target.surface, null, worker
        )
        check(display != null)
    }

    private fun density(width: Int, sourceWidth: Int): Int =
        (resources.displayMetrics.densityDpi.toFloat() * width / sourceWidth).roundToInt().coerceAtLeast(1)

    private fun resize(size: Point) {
        val output = display ?: return
        val old = reader
        val next = createReader(size)
        try {
            output.setSurface(null)
            output.resize(next.width, next.height, density(next.width, size.x))
            output.setSurface(next.surface)
        } finally {
            old?.close()
        }
        resetTracking()
    }

    private fun createReader(size: Point): ImageReader {
        alignmentSize = size
        val scale = minOf(1f, 960f / max(size.x, size.y))
        val next = ImageReader.newInstance(
            (size.x * scale).roundToInt().coerceAtLeast(1),
            (size.y * scale).roundToInt().coerceAtLeast(1),
            PixelFormat.RGBA_8888, 2
        )
        reader = next
        manual = readBounds(next.width, next.height)
        next.setOnImageAvailableListener(::consume, worker)
        return next
    }

    private fun consume(source: ImageReader) {
        if (closed || source !== reader) return
        val now = SystemClock.elapsedRealtime()
        val delay = FRAME_INTERVAL - (now - lastRead)
        if (!calibrating && delay > 0) {
            if (!scheduledRead) {
                scheduledRead = true
                worker.postDelayed({
                    scheduledRead = false
                    consume(source)
                }, delay)
            }
            return
        }
        try {
            source.acquireLatestImage()?.use { image ->
                if (calibrating) return
                lastRead = now
                if (Build.VERSION.SDK_INT < 34 && screenSize() != alignmentSize) {
                    worker.post {
                        if (!closed) {
                            try {
                                resize(screenSize())
                            } catch (_: RuntimeException) {
                                fail("Не удалось обновить захват экрана")
                            }
                        }
                    }
                    return
                }
                recognize(image)
            }
        } catch (_: RuntimeException) {
            if (!closed) missingBoard()
        }
    }

    private fun recognize(image: Image) {
        clearConfirmation()
        val plane = image.planes.first()
        if (plane.pixelStride < 4) return
        val width = image.width
        val height = image.height
        if (pixels.size != width * height) pixels = IntArray(width * height)
        val buffer = plane.buffer.order(ByteOrder.BIG_ENDIAN)
        val stride = plane.pixelStride
        for (y in 0 until height) {
            var offset = y * plane.rowStride
            val rowStart = y * width
            for (x in 0 until width) {
                val rgba = buffer.getInt(offset)
                pixels[rowStart + x] = (rgba ushr 8) or 0xff000000.toInt()
                offset += stride
            }
        }
        val sample = PixelFrame(width, height, pixels)
        frame = sample
        val lock = explicitRotation ?: knownRotation
        val result = recognizer.recognize(sample, manual, lock, style)
        if (Log.isLoggable(LOG_TAG, Log.DEBUG)) {
            val recognized = result?.let { board ->
                "${board.bounds}, orientation=${board.orientationKnown}, white=${board.pieces.count { it > 0 }}, black=${board.pieces.count { it < 0 }}"
            } ?: "no board"
            Log.d(LOG_TAG, "${width}×${height}: $recognized")
        }
        if (result == null) {
            missingBoard()
            return
        }
        failedReads = 0
        detected = result
        if (result.orientationKnown && explicitRotation == null) knownRotation = result.rotated
        if (lock == null && !result.orientationKnown) {
            tracker.interrupt()
            current = null
            analysisInvalidated = true
            generation.incrementAndGet()
            showStatus("Ориентация неясна. Выберите её в меню.")
            return
        }
        val update = tracker.offer(result.pieces)
        val unchanged = current?.pieces?.contentEquals(result.pieces) == true
        if (update != null) {
            current = update
            updateAnalysis()
        } else if (!unchanged) {
            // A static virtual display may produce no second buffer. Allow the latest sample
            // to settle after a full read interval with no newer capture to replace it.
            confirmation = Runnable {
                if (!closed && !calibrating && detected === result) {
                    tracker.offer(result.pieces)?.let {
                        current = it
                        updateAnalysis()
                    }
                }
            }.also { worker.postDelayed(it, FRAME_INTERVAL + 120L) }
            if (current != null && !analysisInvalidated) {
                analysisInvalidated = true
                generation.incrementAndGet()
                showStatus("Проверяю изменение позиции…")
            }
        } else if (current != null) {
            if (analysisInvalidated) updateAnalysis()
            else {
                val geometry = uiGeometry(result, sample)
                ui.post { overlay?.relocate(geometry) }
            }
        }
    }

    private fun clearConfirmation() {
        confirmation?.let { worker.removeCallbacks(it) }
        confirmation = null
    }

    private fun missingBoard() {
        clearConfirmation()
        failedReads++
        tracker.interrupt()
        if (failedReads < 2) return
        if (detected != null || failedReads == 2) {
            analysisInvalidated = true
            generation.incrementAndGet()
            if (failedReads == 2) showStatus("Доска не распознана. Укажите её границы в меню.")
            detected = null
        }
    }

    private fun updateAnalysis() {
        if (closed) return
        val token = generation.incrementAndGet()
        val position = current ?: return
        val board = detected ?: return
        val sample = frame ?: return
        analysisInvalidated = false
        val side = sideOverride.takeIf { it != 0 } ?: position.turn
        if (side == null) {
            showStatus("Выберите чей ход или дождитесь следующего хода.")
            return
        }
        val geometry = uiGeometry(board, sample)
        showStatus(if (side == Draughts.WHITE) "Анализ хода белых…" else "Анализ хода чёрных…")
        val pieces = position.pieces.copyOf()
        search.submit {
            if (closed || generation.get() != token) return@submit
            try {
                val result = DraughtsEngine().analyze(pieces, side, timeMillis = 380L,
                    cancelled = { closed || generation.get() != token })
                if (closed || generation.get() != token) return@submit
                if (Log.isLoggable(LOG_TAG, Log.DEBUG)) Log.d(LOG_TAG, "Variants: ${result.variants.size}, side: $side")
                ui.post {
                    if (generation.get() == token) {
                        overlay?.result(geometry, board.rotated, result.variants.map { it.move.path },
                            result.variants.map { it.move.toString() to it.score })
                    }
                }
            } catch (_: RuntimeException) {
                if (generation.get() == token) showStatus("Не удалось проанализировать позицию")
            }
        }
    }

    private fun uiGeometry(board: RecognizedBoard, sample: PixelFrame) = Area(
        board.bounds.left.toFloat() / sample.width,
        board.bounds.top.toFloat() / sample.height,
        board.bounds.size.toFloat() / sample.width,
        board.bounds.size.toFloat() / sample.height,
        alignmentSize.x.toFloat() / alignmentSize.y
    )

    private fun showStatus(message: String) {
        if (Log.isLoggable(LOG_TAG, Log.DEBUG)) Log.d(LOG_TAG, message)
        ui.post { overlay?.status(message) }
    }

    private fun resetTracking() {
        clearConfirmation()
        detected = null
        current = null
        failedReads = 0
        analysisInvalidated = true
        knownRotation = null
        tracker.reset()
        generation.incrementAndGet()
        showStatus("Ищу доску 8×8…")
    }

    private fun chooseSide(side: Int) {
        if (side == 0) {
            sideOverride = 0
            preferences.edit().putInt(KEY_LIVE_SIDE, 0).apply()
        } else {
            sideOverride = side
            tracker.seed(side)
            current = current?.copy(turn = side)
            preferences.edit().putInt(KEY_LIVE_SIDE, side).apply()
        }
        updateAnalysis()
    }

    private fun cycleRotation() {
        explicitRotation = when (explicitRotation) {
            null -> false
            false -> true
            true -> null
        }
        val rotation = explicitRotation
        preferences.edit().putInt(KEY_ROTATION, if (rotation == null) 0 else if (rotation) 2 else 1).apply()
        resetTracking()
        showStatus(when (rotation) {
            null -> "Автоматическая ориентация"
            true -> "Чёрные снизу"
            false -> "Белые снизу"
        })
    }

    private fun selectBounds() {
        worker.post {
            calibrating = true
            clearConfirmation()
            analysisInvalidated = true
            generation.incrementAndGet()
            ui.post {
                overlay?.select("Протяните от одного угла доски к противоположному") { x, y, endX, endY ->
                    worker.post acceptBounds@{
                        calibrating = false
                        val latest = frame ?: return@acceptBounds
                        if (x != null && y != null && endX != null && endY != null) {
                            val left = (minOf(x, endX) * latest.width).roundToInt().coerceAtLeast(0)
                            val top = (minOf(y, endY) * latest.height).roundToInt().coerceAtLeast(0)
                            val requested = ((kotlin.math.abs(x - endX) * latest.width +
                                kotlin.math.abs(y - endY) * latest.height) / 2f).roundToInt()
                            val size = minOf(requested, latest.width - left, latest.height - top)
                            if (size >= 64) {
                                manual = BoardBounds(left, top, size)
                                preferences.edit()
                                    .putFloat(KEY_BOUNDS_LEFT, left.toFloat() / latest.width)
                                    .putFloat(KEY_BOUNDS_TOP, top.toFloat() / latest.height)
                                    .putFloat(KEY_BOUNDS_SIZE, size.toFloat() / latest.width)
                                    .putFloat(KEY_BOUNDS_ASPECT, latest.width.toFloat() / latest.height)
                                    .apply()
                                resetTracking()
                            } else {
                                showStatus("Границы слишком малы")
                            }
                        } else {
                            updateAnalysis()
                        }
                    }
                }
            }
        }
    }

    private fun selectSample(piece: Int) {
        worker.post {
            val latest = frame
            val source = detected
            if (latest == null || source == null) {
                showStatus("Сначала укажите границы доски")
                return@post
            }
            calibrating = true
            clearConfirmation()
            analysisInvalidated = true
            generation.incrementAndGet()
            ui.post {
                overlay?.select("Коснитесь нужной тёмной клетки") { x, y, _, _ ->
                    worker.post {
                        calibrating = false
                        if (x != null && y != null) {
                            val bounds = source.bounds
                            val col = ((x * latest.width - bounds.left) * 8 / bounds.size).toInt()
                            val row = ((y * latest.height - bounds.top) * 8 / bounds.size).toInt()
                            if (x * latest.width >= bounds.left && y * latest.height >= bounds.top &&
                                row in 0..7 && col in 0..7 && (row + col) % 2 == 1) {
                                val configured = style ?: BoardStyle().also { style = it }
                                if (runCatching {
                                    configured.setSample(piece, latest, bounds, row * 8 + col)
                                }.isSuccess) {
                                    preferences.edit().putString(KEY_STYLE, configured.encode()).apply()
                                    resetTracking()
                                } else showStatus("Не удалось сохранить образец этой клетки")
                            } else {
                                showStatus("Выберите тёмную клетку внутри доски")
                            }
                        } else {
                            updateAnalysis()
                        }
                    }
                }
            }
        }
    }

    private fun readBounds(width: Int, height: Int): BoardBounds? {
        val aspect = width.toFloat() / height
        if (kotlin.math.abs(preferences.getFloat(KEY_BOUNDS_ASPECT, 0f) - aspect) > 0.02f) return null
        val left = (preferences.getFloat(KEY_BOUNDS_LEFT, 0f) * width).roundToInt()
        val top = (preferences.getFloat(KEY_BOUNDS_TOP, 0f) * height).roundToInt()
        val size = (preferences.getFloat(KEY_BOUNDS_SIZE, 0f) * width).roundToInt()
        return BoardBounds(left, top, size).takeIf {
            size >= 64 && left >= 0 && top >= 0 && left + size <= width && top + size <= height
        }
    }

    private fun clearCalibration() {
        manual = null
        style = null
        preferences.edit().remove(KEY_STYLE).remove(KEY_BOUNDS_ASPECT).apply()
        resetTracking()
    }

    private fun screenSize(): Point {
        val manager = getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= 30) {
            val bounds = manager.maximumWindowMetrics.bounds
            return Point(bounds.width(), bounds.height())
        }
        @Suppress("DEPRECATION")
        return Point().also { manager.defaultDisplay.getRealSize(it) }
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Анализ экрана", NotificationManager.IMPORTANCE_LOW))
        val pendingStop = PendingIntent.getService(this, 0, Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Анализ шашечной доски")
            .setContentText("Захват экрана активен")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Остановить", pendingStop).build())
            .build()
    }

    private fun fail(message: String) {
        ui.post {
            if (!closed) {
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                stopSelf()
            }
        }
    }

    override fun onDestroy() {
        closed = true
        generation.incrementAndGet()
        preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        overlay?.close()
        overlay = null
        worker.post {
            clearConfirmation()
            search.shutdownNow()
            projection?.unregisterCallback(callback)
            display?.release()
            reader?.close()
            projection?.stop()
            captureThread.quitSafely()
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    internal data class Area(
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float,
        val screenAspect: Float
    )

    companion object {
        const val PREFERENCES = "analyzer"
        const val KEY_ARROW_COLOR = "arrow_color"
        const val KEY_ARROW_ALPHA = "arrow_alpha"
        const val KEY_ARROW_WIDTH = "arrow_width"
        const val KEY_LIVE_SIDE = "live_side"
        private const val KEY_BOUNDS_LEFT = "bounds_left"
        private const val KEY_BOUNDS_TOP = "bounds_top"
        private const val KEY_BOUNDS_SIZE = "bounds_size"
        private const val KEY_BOUNDS_ASPECT = "bounds_aspect"
        private const val KEY_ROTATION = "board_rotation"
        private const val KEY_STYLE = "board_style"
        private const val ACTION_START = "ru.draughts.analyzer.START"
        private const val ACTION_STOP = "ru.draughts.analyzer.STOP"
        private const val EXTRA_RESULT = "projection.result"
        private const val EXTRA_DATA = "projection.data"
        private const val LOG_TAG = "DraughtsCapture"
        private const val CHANNEL_ID = "board_capture"
        private const val NOTIFICATION_ID = 30
        private const val FRAME_INTERVAL = 320L

        fun consentIntent(context: Context): Intent {
            val manager = context.getSystemService(MediaProjectionManager::class.java)
            return if (Build.VERSION.SDK_INT >= 34) {
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else manager.createScreenCaptureIntent()
        }

        fun start(context: Context, resultCode: Int, data: Intent) {
            if (resultCode != Activity.RESULT_OK) return
            context.startForegroundService(Intent(context, CaptureService::class.java)
                .setAction(ACTION_START).putExtra(EXTRA_RESULT, resultCode).putExtra(EXTRA_DATA, data))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, CaptureService::class.java))
        }
    }
}
