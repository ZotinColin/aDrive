package io.github.wlyzqm.adrive

import android.app.KeyguardManager
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.flow.first
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun RootApproval(activity: ComponentActivity, session: SessionState, resumed: Boolean, respond: (String) -> Unit) {
    // The caller keys this composition by both IDs. Never restore verification across recreation.
    val signal = remember { CancellationSignal() }
    val lock = remember { activity.getSystemService(KeyguardManager::class.java)!! }
    var verifying by remember { mutableStateOf(false) }
    var authenticated by remember { mutableStateOf(false) }
    var answered by remember { mutableStateOf(false) }

    fun matches(current: SessionState) = current.id == session.id &&
        current.rootRequest == session.rootRequest && current.rootState == "pending"

    fun finish(verified: Boolean) {
        if (answered) return
        answered = true
        if (!verified) signal.cancel()
        val current = SessionService.state.value
        if (!matches(current)) return
        val allow = verified && current.backend == "root" && current.commands && current.phase == Phase.ACTIVE &&
            activity.lifecycle.currentState == Lifecycle.State.RESUMED && !activity.isChangingConfigurations &&
            !activity.isFinishing && lock.isDeviceSecure && !lock.isDeviceLocked && !lock.isKeyguardLocked
        respond(if (allow) SessionService.ROOT_ALLOW else SessionService.ROOT_DENY)
    }
    // The system credential screen can pause or stop us. Keep watching for timeout or disconnect.
    LaunchedEffect(Unit) {
        SessionService.state.first { !matches(it) }
        finish(false)
    }
    DisposableEffect(Unit) {
        onDispose { if (verifying) finish(false) }
    }
    LaunchedEffect(authenticated) {
        if (authenticated) {
            activity.lifecycle.currentStateFlow.first { it == Lifecycle.State.RESUMED }
            finish(true)
        }
    }
    fun verify() {
        if (verifying || answered || !matches(SessionService.state.value)) return
        if (!lock.isDeviceSecure) {
            Toast.makeText(activity, "请先设置手机锁屏密码", Toast.LENGTH_SHORT).show()
            finish(false)
            return
        }
        verifying = true
        try {
            BiometricPrompt.Builder(activity)
                .setTitle("允许本次受控使用高级 Root 命令")
                .setSubtitle(session.peer)
                .setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL)
                .build()
                .authenticate(signal, activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        if (!answered) authenticated = true
                    }
                    override fun onAuthenticationFailed() = finish(false)
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = finish(false)
                })
        } catch (_: RuntimeException) {
            Toast.makeText(activity, "无法启动系统验证，已拒绝申请", Toast.LENGTH_SHORT).show()
            finish(false)
        }
    }
    if (resumed && !verifying && !answered) Prompt("允许高级 Root 命令？", "验证身份", { finish(false) }, ::verify) {
        Text(session.agent, fontWeight = FontWeight.Medium)
        Hint(session.peer)
        Spacer(Modifier.height(14.dp))
        Text("允许指定诊断命令，以及强行停止或预编译第三方应用。本次受控期间不再逐条确认。", lineHeight = 24.sp)
        Hint("首条命令尚未执行，授权后需由 Agent 重新发送。")
        Spacer(Modifier.height(8.dp))
        BasicText(session.rootCommand, modifier = Modifier.fillMaxWidth()
            .background(MiuixTheme.colorScheme.background, RoundedCornerShape(10.dp)).padding(12.dp),
            style = TextStyle(fontFamily = FontFamily.Monospace, color = MiuixTheme.colorScheme.onBackgroundVariant,
                fontSize = 14.sp, lineHeight = 20.sp))
    }
}
