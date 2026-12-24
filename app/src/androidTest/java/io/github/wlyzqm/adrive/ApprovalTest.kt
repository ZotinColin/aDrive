package io.github.wlyzqm.adrive

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import io.github.wlyzqm.adrive.control.Commands
import io.github.wlyzqm.adrive.control.ControlEngine
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ApprovalTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)

    @Test fun launchesAnAppWithNoDefaultCategory() {
        // aDrive itself has a MAIN/LAUNCHER entry without CATEGORY_DEFAULT.
        device.pressHome()
        val target = ControlEngine.launcher(context.packageManager, context.packageName)
        val command = Commands.arguments("launch", target)
        assertEquals("-n", command[command.lastIndex - 1])
        val output = device.executeShellCommand(command.joinToString(" "))
        assertTrue(output, device.wait(Until.hasObject(By.pkg(context.packageName)), 6000))
        assertNull(Commands.launchFailure(0, output))
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun shieldShowsOnlyTheReviewCardThenReturnsToHome() {
        device.pressHome()
        device.waitForIdle()
        val home = device.currentPackageName
        assertNotEquals(context.packageName, home)
        // Test-only state in the isolated emulator process. No control connection or su.
        val field = SessionService::class.java.getDeclaredField("current").apply { isAccessible = true }
        val current = field.get(null) as MutableStateFlow<SessionState>
        val session = SessionState(phase = Phase.ACTIVE, agent = "Studio", peer = "192.0.2.1",
            id = 7, backend = "root", commands = true, rootCommand = "dumpsys battery",
            rootRequest = System.nanoTime(), rootState = "pending")
        lateinit var bar: ControlBar
        instrumentation.runOnMainSync {
            current.value = session
            bar = ControlBar(context, {}, {}) {
                context.startActivity(RootApprovalActivity.review(context, session))
            }
            bar.show()
            bar.update(paused = false, pending = true)
        }
        try {
            val shield = device.wait(Until.findObject(By.desc("查看 Root 授权申请")), 5000)
            assertNotNull("missing shield", shield)
            shield!!.click()
            assertTrue(device.wait(Until.hasObject(By.text("验证身份")), 6000))
            assertTrue(device.hasObject(By.text("dumpsys battery")))
            assertFalse(device.hasObject(By.text("开始")))
            assertTrue(device.takeScreenshot(File(context.getExternalFilesDir(null), "approval.png")))
            checkNotNull(device.findObject(By.text("拒绝"))).click()
            assertTrue(device.wait(Until.gone(By.text("验证身份")), 5000))
            device.waitForIdle()
            assertEquals(home, device.currentPackageName)
        } finally {
            instrumentation.runOnMainSync { current.value = SessionState(); bar.hide() }
        }
    }
}
