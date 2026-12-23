package io.github.wlyzqm.adrive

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
    modifier: Modifier, last: SavedPair?, session: SessionState, busy: Boolean, onToggle: () -> Unit
) {
    val idle = session.phase == Phase.IDLE
    val colors = MiuixTheme.colorScheme
    val accent = when (session.phase) {
        Phase.ACTIVE -> Color(0xFFE34B47)
        Phase.PAUSED -> Color(0xFFC4770B)
        else -> colors.primary
    }
    val action = when {
        session.phase == Phase.LISTENING -> "停止监听"
        session.phase == Phase.DIALING -> "取消连接"
        !idle -> "断开连接"
        last == null -> "添加连接"
        last.passive -> "开始监听"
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
        Box(Modifier.size(216.dp).background(accent.copy(alpha = 0.07f), CircleShape), contentAlignment = Alignment.Center) {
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
        if (idle && last?.trusted == true) Text("已信任 · 连接后自动受控", color = colors.onBackgroundVariant, fontSize = 14.sp)
        if (idle && session.message.isNotBlank()) Hint(session.message)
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
    Prompt("允许受控？", "启动受控", onCancel, { onApprove(trust) }) {
        Text(session.agent, fontWeight = FontWeight.Medium)
        Hint("${session.peer}  ·  ${names[modes.indexOf(session.backend)]}\nTLS  ${session.fingerprint}")
        Spacer(Modifier.height(14.dp))
        Text("对方可以读取屏幕、截图、打开应用、点击和输入文字。", lineHeight = 24.sp)
        if (session.rememberCode) {
            SuperSwitch(checked = trust, onCheckedChange = { trust = it }, title = "信任此 Agent",
                summary = "下次连接自动进入受控模式")
        }
    }
}
