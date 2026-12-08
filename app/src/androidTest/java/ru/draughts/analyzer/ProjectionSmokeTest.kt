package ru.draughts.analyzer

import android.app.UiAutomation
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.regex.Pattern

class ProjectionSmokeTest {
    @Test
    fun acceptsSystemConsentAndAnalyzesLiveBoard() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        device.executeShellCommand("setprop log.tag.DraughtsCapture DEBUG")
        // The emulator grants the analyzer's overlay AppOp. MediaProjection still uses the real dialog.
        device.executeShellCommand("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            val captureButton = By.text("Анализ экрана").pkg(context.packageName)
            val scrollSelector = By.clazz("android.widget.ScrollView").pkg(context.packageName)
            val visibleCapture = device.wait(Until.findObject(captureButton), 6_000)
            val capture = visibleCapture ?: run {
                device.findObject(scrollSelector)?.scroll(Direction.DOWN, 0.6f)
                device.wait(Until.findObject(captureButton), 5_000)
            }
            checkNotNull(capture) { "Нет кнопки захвата экрана" }.click()
            val proceed = device.wait(
                Until.findObject(By.res("android", "button1").pkg(context.packageName)),
                5_000
            ) ?: device.findObject(By.text(Pattern.compile("(?iu)продолжить")))
            checkNotNull(proceed) { "Нет подтверждения режима анализа" }.click()

            val systemConsent = Pattern.compile(
                "(?iu)start( now| recording| casting)?|share( screen)?|allow|начать( сейчас| запись)?|поделиться( экраном)?|разрешить"
            )
            val allow = device.wait(
                Until.findObject(By.pkg("com.android.systemui").text(systemConsent)),
                10_000
            ) ?: device.findObject(By.res("android", "button1").pkg("com.android.systemui"))
                ?: device.findObject(By.res("com.android.systemui", "permission_allow_button"))
            checkNotNull(allow) { "Android не показал системный диалог MediaProjection" }.click()

            val boardSelector = By.desc("Шашечная доска")
            if (visibleCapture == null) {
                val visibleBoard = device.wait(Until.findObject(boardSelector), 3_000)?.visibleBounds
                if (visibleBoard == null || visibleBoard.height() + 4 < visibleBoard.width()) {
                    device.findObject(scrollSelector)?.scroll(Direction.UP, 1f)
                }
            }
            assertNotNull("Оверлей не показал ход белых с захваченной начальной доски", recommendation(device, 3))

            val board = device.wait(Until.findObject(boardSelector), 5_000)
            val bounds = checkNotNull(board) { "Не видно интерактивной доски" }.visibleBounds
            fun tapSquare(file: Int, rank: Int) {
                val x = bounds.left + ((file + 0.5f) * bounds.width() / 8).toInt()
                val y = bounds.top + ((8 - rank + 0.5f) * bounds.height() / 8).toInt()
                device.click(x, y)
            }
            tapSquare(0, 3)
            tapSquare(1, 4)
            assertNotNull("После a3-b4 оверлей не обновился до хода чёрных", recommendation(device, 6))
        } catch (failure: Throwable) {
            val automation = instrumentation.uiAutomation
            runCatching {
                val hierarchy = ByteArrayOutputStream().also(device::dumpWindowHierarchy).toByteArray()
                val visibleLabels = Regex("(?:text|content-desc)=\"([^\"]+)\"")
                    .findAll(hierarchy.decodeToString()).map { it.groupValues[1] }.distinct().take(24)
                Log.e("CheckersProjectionTest", "Видимые элементы: ${visibleLabels.joinToString(" | ")}")
                sendDiagnostic(automation, "projection-smoke.xml", hierarchy)
            }.onFailure { Log.w("CheckersProjectionTest", "Не удалось сохранить дерево экрана", it) }
            runCatching {
                device.executeShellCommand("screencap -p /data/local/tmp/projection-smoke.png")
            }.onFailure { Log.w("CheckersProjectionTest", "Не удалось сохранить снимок экрана", it) }
            runCatching {
                Log.e("CheckersProjectionTest", device.executeShellCommand("dumpsys media_projection").trim())
            }
            throw failure
        } finally {
            CaptureService.stop(context)
        }
    }

    private fun sendDiagnostic(automation: UiAutomation, filename: String, data: ByteArray) {
        if (Build.VERSION.SDK_INT < 31) return
        val streams = automation.executeShellCommandRw("cat > /data/local/tmp/$filename")
        ParcelFileDescriptor.AutoCloseInputStream(streams[0]).use { stdout ->
            ParcelFileDescriptor.AutoCloseOutputStream(streams[1]).use { stdin -> stdin.write(data) }
            stdout.readBytes()
        }
    }

    private fun recommendation(device: UiDevice, sourceRank: Int) = device.wait(
        Until.findObject(By.desc(Pattern.compile("Рекомендация на экране: [a-h]$sourceRank.*"))),
        20_000
    )
}
