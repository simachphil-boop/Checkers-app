package ru.draughts.analyzer

import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.File
import java.util.regex.Pattern

class ProjectionSmokeTest {
    @Test
    fun acceptsSystemConsentAndAnalyzesLiveBoard() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        // The emulator grants the analyzer's overlay AppOp. MediaProjection still uses the real dialog.
        device.executeShellCommand("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            val captureButton = By.text("Анализ экрана").pkg(context.packageName)
            val scrollSelector = By.clazz("android.widget.ScrollView").pkg(context.packageName)
            if (!device.wait(Until.hasObject(captureButton), 3_000)) {
                val scrollView = device.findObject(scrollSelector)
                scrollView?.scroll(Direction.DOWN, 0.4f)
            }
            val capture = device.wait(Until.findObject(captureButton), 5_000)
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

            device.findObject(scrollSelector)?.scroll(Direction.UP, 1f)
            assertNotNull("Оверлей не показал ход белых с захваченной начальной доски", recommendation(device, 3))

            val board = device.wait(Until.findObject(By.desc("Шашечная доска")), 5_000)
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
            val screenshot = File(context.cacheDir, "projection-smoke.png")
            val hierarchy = File(context.cacheDir, "projection-smoke.xml")
            runCatching { device.takeScreenshot(screenshot) }
            runCatching { device.dumpWindowHierarchy(hierarchy) }
            runCatching {
                val visibleLabels = Regex("(?:text|content-desc)=\"([^\"]+)\"")
                    .findAll(hierarchy.readText()).map { it.groupValues[1] }.distinct().take(24)
                val projection = device.executeShellCommand("dumpsys media_projection").trim()
                failure.addSuppressed(AssertionError("Видимые элементы: ${visibleLabels.joinToString(" | ")}\n$projection"))
            }
            for (file in listOf(screenshot, hierarchy)) {
                if (file.exists()) {
                    runCatching {
                        device.executeShellCommand(
                            "run-as ${context.packageName} cat cache/${file.name} > /data/local/tmp/${file.name}"
                        )
                    }
                }
            }
            throw failure
        } finally {
            CaptureService.stop(context)
        }
    }

    private fun recommendation(device: UiDevice, sourceRank: Int) = device.wait(
        Until.findObject(By.desc(Pattern.compile("Рекомендация на экране: [a-h]$sourceRank.*"))),
        20_000
    )
}
