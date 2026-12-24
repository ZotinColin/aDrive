package io.github.wlyzqm.adrive

import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.extra.SuperSwitch
import java.net.NetworkInterface

internal val SavedPair.label: String
    get() = name.ifBlank { "Agent · " + Pairing(code).fingerprint.takeLast(8) }

internal val SavedPair.endpoint: String
    get() = when {
        passive -> "端口 $port"
        host.isBlank() -> "未设置地址"
        ':' in host -> "[$host]:$port"
        else -> "$host:$port"
    }

// Keep edits across tabs without putting a credential into saved instance state.
internal class ConnectionDraft(val offer: PairingOffer) {
    val pair = offer.pair
    val expanded = mutableStateOf(!pair.configured)
    val name = mutableStateOf(pair.name)
    val passive = mutableStateOf(pair.passive)
    val host = mutableStateOf(pair.host)
    val port = mutableStateOf(pair.port.toString())
    val keep = mutableStateOf(true)
}

@Composable
internal fun AgentPanel(
    pairs: List<SavedPair>, draft: ConnectionDraft?, session: SessionState, busy: Boolean,
    onEdit: (ConnectionDraft?) -> Unit, onSave: (SavedPair, Boolean) -> Unit,
    onConnect: (SavedPair, Boolean, Long) -> Unit, onRevoke: (String) -> Unit, onForget: (String) -> Unit,
    onCommand: (String) -> Unit
) {
    val context = LocalContext.current
    val clipboard = remember { context.getSystemService(ClipboardManager::class.java)!! }
    val idle = session.phase == Phase.IDLE
    val enabled = !busy && idle
    fun message(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    fun importCode(value: String) {
        val offer = pairingOffer(value, pairs)
        when {
            offer == null -> message("未识别到 aDrive 配对码")
            offer.expired() -> message("配对码已过期，请重新获取")
            else -> onEdit(ConnectionDraft(offer))
        }
    }
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let(::importCode)
    }

    if (draft == null) {
        PageTitle("Agent")
        if (!idle) {
            Section(session.phase.label)
            Card(Modifier.fillMaxWidth()) {
                BasicComponent(title = session.agent, summary = session.peer, rightActions = {
                    if (session.rootState != "pending" && (session.phase == Phase.ACTIVE || session.phase == Phase.PAUSED)) {
                        val paused = session.phase == Phase.PAUSED
                        TextButton(if (paused) "继续" else "暂停", {
                            onCommand(if (paused) SessionService.RESUME else SessionService.PAUSE)
                        })
                    }
                })
            }
        } else {
            Section("新建连接")
            Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(16.dp)) {
                if (pairs.isEmpty()) {
                    Text("向 Agent 获取配对码")
                    Hint("也可在主机终端运行 adrive pair")
                    Spacer(Modifier.height(18.dp))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton("扫码配对", onClick = {
                        scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                            .setOrientationLocked(false).setBeepEnabled(false).setPrompt("扫描 aDrive 配对二维码"))
                    }, modifier = Modifier.weight(1f), enabled = enabled, colors = ButtonDefaults.textButtonColorsPrimary())
                    TextButton("粘贴配对码", onClick = {
                        val clip = clipboard.primaryClip
                        val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).text else null
                        importCode(text?.toString().orEmpty())
                    }, modifier = Modifier.weight(1f), enabled = enabled)
                }
            }
        }
        if (pairs.isNotEmpty()) {
            Section("已保存的连接")
            Card(Modifier.fillMaxWidth()) {
                pairs.forEach { pair ->
                    val badge = if (pair.trusted) "  ·  自动受控" else ""
                    val direction = if (pair.passive) "被动连接" else "主动连接"
                    BasicComponent(title = pair.label, summary = "$direction · ${pair.endpoint}$badge",
                        onClick = if (enabled) ({ onEdit(ConnectionDraft(PairingOffer(pair))) }) else null, rightActions = {
                            if (idle) {
                                TextButton("连接", { onConnect(pair, true, 0L) }, enabled = enabled)
                            }
                        })
                }
            }
            if (idle) Hint("点连接名称可修改设置")
        }
        return
    }

    val edit = draft.pair
    val ticket = draft.offer.oneTime
    val record = pairs.find { !ticket && it.code == edit.code }
    var expanded by draft.expanded
    var name by draft.name
    var passive by draft.passive
    var host by draft.host
    var port by draft.port
    var keep by draft.keep
    var confirmDelete by remember(edit.code) { mutableStateOf(false) }

    fun submit(connect: Boolean) {
        if (draft.offer.expired()) {
            message("配对码已过期，请重新获取")
            return
        }
        val number = port.toIntOrNull()
        if (number == null || number !in 1..65535) {
            expanded = true
            message("端口范围为 1–65535")
            return
        }
        val pair = (record ?: edit).copy(name = name.trim(), host = host.trim().removeSurrounding("[", "]"),
            port = number, passive = passive)
        if (!pair.configured) {
            expanded = true
            message("请填写 Bridge 的 IP 地址或主机名")
            return
        }
        if (ticket || !keep || (connect && pair == record)) onConnect(pair, keep, draft.offer.expiresAt)
        else onSave(pair, connect)
    }

    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        PageTitle(if (record == null) "新建连接" else "编辑连接")
        Spacer(Modifier.weight(1f))
        TextButton("返回", { onEdit(null) })
    }
    Section("连接信息")
    Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(14.dp)) {
        TextField(name, { name = it.take(36) }, Modifier.fillMaxWidth(), label = "连接名称",
            singleLine = true, enabled = enabled)
        val summary = if (passive) "被动连接 · 端口 $port" else "主动连接 · $host:$port"
        BasicComponent(title = "高级设置", summary = if (expanded) null else summary,
            insideMargin = PaddingValues(horizontal = 4.dp, vertical = 12.dp),
            rightActions = { Text(if (expanded) "收起" else "展开") }, onClick = { expanded = !expanded })
        if (expanded) {
            TabRowWithContour(listOf("主动连接", "被动连接"), if (passive) 1 else 0,
                minWidth = 100.dp, height = 46.dp) { passive = it == 1 }
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!passive) {
                    TextField(host, { host = it.take(253) }, Modifier.weight(1f), label = "Bridge 地址",
                        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                }
                TextField(port, { port = it.filter(Char::isDigit).take(5) },
                    if (passive) Modifier.fillMaxWidth() else Modifier.width(105.dp), label = "端口",
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            }
            if (passive) LocalAddresses()
        }
    }
    Section("配对")
    Card(Modifier.fillMaxWidth()) {
        BasicComponent(title = "TLS 指纹", summary = Pairing(edit.code).fingerprint, rightActions = {
            if (!ticket) TextButton("复制配对码", {
                val clip = ClipData.newPlainText("aDrive", edit.code)
                clip.description.extras = PersistableBundle().apply {
                    putBoolean("android.content.extra.IS_SENSITIVE", true)
                }
                clipboard.setPrimaryClip(clip)
                if (android.os.Build.VERSION.SDK_INT < 33) message("配对码已复制")
            }, enabled = enabled)
        })
        when {
            record == null -> SuperSwitch(checked = keep, onCheckedChange = { keep = it }, title = "保存此连接")
            record.trusted -> BasicComponent(title = "取消自动受控", summary = "下次申请操控需要手机确认",
                enabled = enabled, onClick = { onRevoke(edit.code) })
            else -> BasicComponent(title = "自动受控", summary = "未开启，可在 Agent 申请操控时信任")
        }
    }
    Spacer(Modifier.height(20.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (keep && !ticket) TextButton("仅保存", { submit(false) }, Modifier.weight(1f), enabled = enabled)
        TextButton(if (keep) "保存并连接" else "临时连接", { submit(true) },
            Modifier.weight(1f), enabled = enabled, colors = ButtonDefaults.textButtonColorsPrimary())
    }
    if (record != null) {
        Spacer(Modifier.height(14.dp))
        TextButton("删除连接", { confirmDelete = true }, Modifier.fillMaxWidth(), enabled = enabled, colors = stopColors())
    }
    if (confirmDelete) {
        Prompt("删除连接？", "删除", { confirmDelete = false }, {
            confirmDelete = false
            onForget(edit.code)
        }) { Text("将删除「${edit.label}」的连接设置、配对码和自动受控授权。") }
    }
}

@Composable
private fun LocalAddresses() {
    val addresses by produceState("") {
        value = withContext(Dispatchers.IO) {
            runCatching {
                NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                    .flatMap { it.inetAddresses.toList() }
                    .filterNot { it.isLinkLocalAddress || it.isLoopbackAddress }
                    .mapNotNull { it.hostAddress }.distinct().sortedBy { ':' in it }.joinToString("\n")
            }.getOrNull().orEmpty()
        }
    }
    if (addresses.isNotEmpty()) Hint("本机地址\n$addresses")
}
