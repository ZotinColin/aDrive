package io.github.wlyzqm.adrive.control

import android.content.pm.PackageManager
import rikka.shizuku.Shizuku
import java.util.concurrent.TimeUnit

object AccessState {
    fun accessibilityReady() = DriveAccessibilityService.active != null

    fun shizukuReady() = runCatching {
        Shizuku.pingBinder() && !Shizuku.isPreV11() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun requestShizuku() {
        check(Shizuku.pingBinder() && !Shizuku.isPreV11()) { "请先启动 Shizuku 并更新至最新版本" }
        if (!shizukuReady()) Shizuku.requestPermission(1)
    }

    /** Only called on an explicit request from the phone user. */
    fun checkRoot(): Boolean = runCatching {
        val child = ProcessBuilder("su", "-c", "id -u").start()
        try {
            child.waitFor(30, TimeUnit.SECONDS) && child.exitValue() == 0 &&
                child.inputStream.bufferedReader().use { it.readText().trim() == "0" }
        } finally {
            child.destroyForcibly()
        }
    }.getOrDefault(false)
}
