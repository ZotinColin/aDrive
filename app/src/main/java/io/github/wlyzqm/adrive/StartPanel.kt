package io.github.wlyzqm.adrive

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.extra.SuperSwitch
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun StartPanel(
    modifier: Modifier, last: SavedPair?, session: SessionState, busy: Boolean,
    onReviewRoot: () -> Unit, onRevokeRoot: () -> Unit, onToggle: () -> Unit
) {
    val idle = session.phase == Phase.IDLE
    val waiting = session.phase == Phase.DIALING || session.phase == Phase.LISTENING
    val colors = MiuixTheme.colorScheme
    val accent = when (session.phase) {
        Phase.IDLE -> Color(0xFF767D87)
        Phase.STANDBY -> Color(0xFF139866)
        Phase.ACTIVE -> Color(0xFFE34B47)
        Phase.PAUSED -> Color(0xFFC4770B)
        else -> colors.primary
    }
    // Only animate the halo while this tab is visible and still waiting for the peer.
    val pulse = if (waiting) {
        rememberInfiniteTransition(label = "等待连接").animateFloat(
            initialValue = 0f, targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1250), RepeatMode.Reverse),
            label = "连接呼吸"
        )
    } else null
    val action = when {
        waiting -> "停止等待"
        !idle -> "断开连接"
        last == null -> "添加连接"
        else -> "连接"
    }
    Column(modifier.verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        val title = if (!idle) session.agent else last?.label
        if (title != null) {
            Text(if (idle) "上次连接" else session.phase.label, color = if (idle) colors.onBackgroundVariant else accent,
                fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(10.dp))
            Text(title, fontSize = 29.sp, lineHeight = 36.sp, textAlign = TextAlign.Center, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text(if (idle) last?.endpoint.orEmpty() else session.peer,
                color = colors.onBackgroundVariant, fontSize = 16.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.height(44.dp))
        }
        Box(Modifier.size(216.dp).drawBehind {
            val amount = pulse?.value ?: 0f
            drawCircle(accent.copy(alpha = 0.07f + amount * 0.09f), size.minDimension * (0.5f - amount * 0.044f))
        }, contentAlignment = Alignment.Center) {
            Box(Modifier.size(192.dp).background(accent.copy(alpha = 0.12f), CircleShape), contentAlignment = Alignment.Center) {
                Column(Modifier.size(168.dp).clip(CircleShape).background(accent)
                    .clickable(enabled = !idle || !busy, role = Role.Button, onClick = onToggle),
                    verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                    Canvas(Modifier.size(56.dp)) {
                        val s = size.minDimension
                        val stroke = s * 0.077f
                        drawArc(Color.White, -55f, 290f, false, Offset(s * .12f, s * .18f), Size(s * .76f, s * .76f),
                            style = Stroke(stroke, cap = StrokeCap.Round))
                        drawLine(Color.White, Offset(s / 2, s * .06f), Offset(s / 2, s * .48f), stroke, StrokeCap.Round)
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(action, fontSize = 18.sp, fontWeight = FontWeight.Medium, color = Color.White)
                }
            }
        }
        Spacer(Modifier.height(34.dp))
        val hint = when {
            session.message.isNotBlank() -> session.message
            idle && last?.trusted == true -> "已信任 · 申请操控时免确认"
            session.phase == Phase.STANDBY -> if (session.trusted) "已信任 · 申请操控时免确认" else "等待 Agent 申请操控"
            else -> ""
        }
        if (hint.isNotEmpty()) Text(hint, color = colors.onBackgroundVariant, fontSize = 14.sp, textAlign = TextAlign.Center)
        if (session.rootState == "pending") {
            Card(Modifier.fillMaxWidth()) {
                BasicComponent(title = "高级 Root 命令申请", rightActions = {
                    TextButton("查看申请", onReviewRoot, colors = ButtonDefaults.textButtonColorsPrimary())
                })
            }
        } else if (session.rootState == "granted") {
            Card(Modifier.fillMaxWidth()) {
                BasicComponent(title = "本次 Root 高级命令已开启", rightActions = {
                    TextButton("收回", onRevokeRoot, colors = stopColors())
                })
            }
        }
    }
}

@Composable
internal fun Prompt(title: String, confirm: String, onCancel: () -> Unit, onConfirm: () -> Unit,
    content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = onCancel) {
        Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(20.dp)) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(title, fontSize = 21.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(14.dp))
                content()
                Spacer(Modifier.height(20.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton("取消", onCancel, Modifier.weight(1f))
                    TextButton(confirm, onConfirm, Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
                }
            }
        }
    }
}

@Composable
internal fun Approval(session: SessionState, onCancel: () -> Unit, onApprove: (Boolean) -> Unit) {
    var trust by rememberSaveable(session.id) { mutableStateOf(false) }
    Prompt("允许 Agent 操控手机？", "允许操控", onCancel, { onApprove(trust) }) {
        Text(session.agent, fontWeight = FontWeight.Medium)
        Hint("${session.peer}  ·  ${names[modes.indexOf(session.backend)]}\nTLS  ${session.fingerprint}")
        Spacer(Modifier.height(14.dp))
        Text("对方可以读取屏幕、截图、打开应用、点击和输入文字。", lineHeight = 24.sp)
        if (session.commands) {
            Spacer(Modifier.height(8.dp))
            Text("已允许指定的设备诊断和应用管理命令。", lineHeight = 24.sp)
            if (session.backend == "root") Hint("即使信任此 Agent，高级 Root 命令仍需在手机上验证身份。")
        }
        if (session.rememberCode) {
            SuperSwitch(checked = trust, onCheckedChange = { trust = it }, title = "信任此 Agent",
                summary = "共用此 Bridge 的 Agent 申请操控时均可免确认")
        }
    }
}
