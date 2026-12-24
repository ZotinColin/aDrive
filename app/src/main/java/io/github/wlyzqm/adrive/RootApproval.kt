package io.github.wlyzqm.adrive

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import io.github.wlyzqm.adrive.control.CommandAccess
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.*

// Keep a foreground host for the system prompt without bringing the main task forward.
class RootApprovalActivity : ComponentActivity() {
    companion object {
        internal fun review(context: Context, session: SessionState) =
            Intent(context, RootApprovalActivity::class.java)
                .setIdentifier("${session.id}/${session.rootRequest}")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
    }

    private val signal = CancellationSignal()
    private val lock by lazy { getSystemService(KeyguardManager::class.java)!! }
    private var verifying by mutableStateOf(false)
    private var answered = false

    private fun matches(state: SessionState) = state.rootState == "pending" &&
        state.phase == Phase.ACTIVE && state.backend == "root" && state.commands &&
        intent.identifier == "${state.id}/${state.rootRequest}"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val session = SessionService.state.value
        if (!matches(session)) {
            finish()
            return
        }
        enableEdgeToEdge()
        window.decorView.filterTouchesWhenObscured = true
        // Continue observing while the system credential UI is on top, even if stopped.
        lifecycleScope.launch {
            SessionService.state.first { !matches(it) }
            answered = true
            signal.cancel()
            finish()
        }
        setContent {
            MiuixTheme(if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                BackHandler { decide(false) }
                if (!verifying) ApprovalCard(session, { decide(false) }, ::verify)
            }
        }
    }

    private fun decide(verified: Boolean) {
        if (answered) return
        answered = true
        val session = SessionService.state.value
        if (matches(session)) {
            val allow = verified && lifecycle.currentState == Lifecycle.State.RESUMED &&
                !isFinishing && !isChangingConfigurations && lock.isDeviceSecure &&
                !lock.isDeviceLocked && !lock.isKeyguardLocked
            val action = if (allow) SessionService.ROOT_ALLOW else SessionService.ROOT_DENY
            startService(Intent(this, SessionService::class.java).setAction(action)
                .putExtra("id", session.id).putExtra("rootRequest", session.rootRequest))
        }
        finish()
    }

    private fun verify() {
        val session = SessionService.state.value
        if (verifying || answered || !matches(session)) return
        if (!lock.isDeviceSecure) {
            Toast.makeText(this, "请先设置手机锁屏密码", Toast.LENGTH_SHORT).show()
            decide(false)
            return
        }
        verifying = true
        try {
            BiometricPrompt.Builder(this)
                .setTitle("允许本次受控使用高级 Root 命令")
                .setSubtitle(session.peer)
                .setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL)
                .build()
                .authenticate(signal, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        lifecycleScope.launch {
                            lifecycle.currentStateFlow.first { it == Lifecycle.State.RESUMED }
                            decide(true)
                        }
                    }
                    // A single unmatched fingerprint is retryable within the system prompt.
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = decide(false)
                })
        } catch (_: RuntimeException) {
            Toast.makeText(this, "无法启动系统验证，已拒绝申请", Toast.LENGTH_SHORT).show()
            decide(false)
        }
    }

    override fun onDestroy() {
        if (verifying && !answered) decide(false)
        signal.cancel()
        super.onDestroy()
    }
}

@Composable
private fun ApprovalCard(session: SessionState, deny: () -> Unit, verify: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .42f)).safeDrawingPadding().padding(24.dp),
        contentAlignment = Alignment.Center) {
        Card(Modifier.widthIn(max = 380.dp).fillMaxWidth(), insideMargin = PaddingValues(20.dp)) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("允许高级 Root 命令？", fontSize = 21.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(14.dp))
                Text(session.agent, fontWeight = FontWeight.Medium)
                Text(session.peer, color = colors.onBackgroundVariant, fontSize = 14.sp)
                Spacer(Modifier.height(12.dp))
                BasicText(session.rootCommand, modifier = Modifier.fillMaxWidth()
                    .background(colors.background, RoundedCornerShape(10.dp)).padding(12.dp),
                    style = TextStyle(fontFamily = FontFamily.Monospace, color = colors.onBackgroundVariant,
                        fontSize = 14.sp, lineHeight = 20.sp))
                Spacer(Modifier.height(12.dp))
                Text("本次受控可用 Root 诊断设备、强停或预编译第三方应用。后续命令不再逐条确认。", lineHeight = 23.sp)
                var seconds by remember { mutableLongStateOf((CommandAccess.remainingMs(session.rootRequest) + 999) / 1000) }
                LaunchedEffect(session.rootRequest) {
                    while (seconds > 0) {
                        delay(1_000)
                        seconds = (CommandAccess.remainingMs(session.rootRequest) + 999) / 1000
                    }
                }
                Hint("命令尚未执行 · ${seconds} 秒后自动拒绝")
                Spacer(Modifier.height(20.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton("拒绝", deny, Modifier.weight(1f))
                    TextButton("验证身份", verify, Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
                }
            }
        }
    }
}
