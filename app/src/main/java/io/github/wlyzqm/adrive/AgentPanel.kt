package io.github.wlyzqm.adrive

import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.extra.SuperArrow
import top.yukonga.miuix.kmp.extra.SuperSwitch

internal val SavedPair.label: String
    get() = name.ifBlank { "Agent · " + Pairing(code).fingerprint.takeLast(8) }

@Composable
internal fun AgentPanel(
    pairs: List<SavedPair>,
    selected: SavedPair?,
    idle: Boolean,
    busy: Boolean,
    onUse: (SavedPair, Boolean) -> Unit,
    onRevoke: (String) -> Unit,
    onRename: (String, String) -> Unit,
    onForget: (String) -> Unit
) {
    val context = LocalContext.current
    val clipboard = remember { context.getSystemService(ClipboardManager::class.java)!! }
    // Never put a credential in saved instance state or in a navigation route.
    var detail by remember { mutableStateOf<SavedPair?>(null) }
    val record = pairs.find { it.code == detail?.code }
    val agent = record ?: detail
    fun message(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    fun importCode(value: String) {
        val code = value.filterNot(Char::isWhitespace)
        if (!Pairing.valid(code)) {
            message("未识别到 aDrive 配对码")
            return
        }
        detail = pairs.find { it.code == code } ?: SavedPair(code, null)
    }
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let(::importCode)
    }
    BackHandler(agent != null) { detail = null }

    if (agent == null) {
        Section("添加 Agent")
        Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(16.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton("扫码配对", onClick = {
                    scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                        .setOrientationLocked(false).setBeepEnabled(false).setPrompt("扫描 aDrive 配对二维码"))
                }, modifier = Modifier.weight(1f), enabled = idle && !busy,
                    colors = ButtonDefaults.textButtonColorsPrimary())
                TextButton("粘贴配对码", onClick = {
                    val clip = clipboard.primaryClip
                    val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).text else null
                    importCode(text?.toString().orEmpty())
                }, modifier = Modifier.weight(1f), enabled = idle && !busy)
            }
            Hint(if (idle) "在主机运行 node mcp/dist/index.js --qr" else "断开连接后可添加 Agent")
        }
        Section("已保存 · ${pairs.size}")
        Card(Modifier.fillMaxWidth()) {
            if (pairs.isEmpty()) BasicComponent(title = "暂无 Agent")
            pairs.forEach { item ->
                val address = when {
                    item.passive -> "手机监听 ${item.port}"
                    item.host.isBlank() -> "未设置地址"
                    else -> "${item.host}:${item.port}"
                }
                SuperArrow(title = item.label, summary = "$address  ·  ${Pairing(item.code).fingerprint}", enabled = !busy,
                    rightText = if (item.code == selected?.code) "当前" else null,
                    onClick = { detail = item })
            }
        }
        return
    }

    var name by remember(agent.code, agent.name) { mutableStateOf(agent.name) }
    var keep by remember(agent.code) { mutableStateOf(true) }
    var confirmDelete by remember(agent.code) { mutableStateOf(false) }
    Section(if (record == null) "新 Agent" else "Agent 详情")
    Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(16.dp)) {
        TextField(name, { name = it.take(36) }, Modifier.fillMaxWidth(),
            label = "名称（可选）", singleLine = true, enabled = idle && !busy)
        Hint("TLS 指纹  ${Pairing(agent.code).fingerprint}")
        if (record != null && name.trim() != agent.name) {
            Spacer(Modifier.height(12.dp))
            TextButton("保存名称", { onRename(agent.code, name.trim()) },
                Modifier.fillMaxWidth(), enabled = idle && !busy)
        }
    }
    Spacer(Modifier.height(14.dp))
    Card(Modifier.fillMaxWidth()) {
        if (record == null) {
            SuperSwitch(checked = keep, onCheckedChange = { keep = it }, title = "记住配对码")
        } else {
            val backend = agent.trustedBackend
            if (backend == null) {
                BasicComponent(title = "自动受控", summary = "已关闭，每次连接都需确认")
            } else {
                val mode = backendName(backend)
                BasicComponent(title = "取消自动受控", summary = "下次连接需要确认，保留 $mode 权限",
                    enabled = idle && !busy, onClick = { onRevoke(agent.code) })
            }
        }
        BasicComponent(title = "复制配对码", enabled = idle && !busy, onClick = {
            val clip = ClipData.newPlainText("aDrive", agent.code)
            clip.description.extras = PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
            clipboard.setPrimaryClip(clip)
            if (android.os.Build.VERSION.SDK_INT < 33) message("配对码已复制")
        })
    }
    if (!idle) Hint("请先在「连接」中断开当前会话")
    Spacer(Modifier.height(20.dp))
    TextButton(if (record == null && keep) "保存并使用" else "使用此 Agent",
        onClick = { onUse(agent.copy(name = name.trim()), keep) },
        modifier = Modifier.fillMaxWidth(), enabled = idle && !busy,
        colors = ButtonDefaults.textButtonColorsPrimary())
    if (record != null) {
        Spacer(Modifier.height(12.dp))
        TextButton(if (confirmDelete) "确认移除配对和信任" else "移除 Agent", onClick = {
            if (confirmDelete) {
                onForget(agent.code)
                detail = null
            } else confirmDelete = true
        }, modifier = Modifier.fillMaxWidth(), enabled = idle && !busy, colors = stopColors())
    }
    Spacer(Modifier.height(12.dp))
    TextButton("返回列表", { detail = null }, Modifier.fillMaxWidth())
}
