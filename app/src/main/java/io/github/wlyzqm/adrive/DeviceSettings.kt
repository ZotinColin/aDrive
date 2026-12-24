package io.github.wlyzqm.adrive

import android.Manifest
import android.app.NotificationManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.extra.SuperArrow
import top.yukonga.miuix.kmp.extra.SuperSwitch

@Composable
internal fun DeviceSettings(
    mode: Int, ready: Boolean, checking: Boolean, editable: Boolean, hasTrust: Boolean,
    revision: Int, overlay: Boolean, commands: Boolean, onMode: (Int) -> Unit,
    onCommands: (Boolean) -> Unit, onAuthorize: () -> Unit,
    onOverlay: (Boolean) -> Unit, onSettings: (String, Boolean) -> Unit
) {
    val context = LocalContext.current
    val notifications = remember(revision) { context.getSystemService(NotificationManager::class.java)!!.areNotificationsEnabled() }
    val exempt = remember(revision) {
        context.getSystemService(PowerManager::class.java)!!.isIgnoringBatteryOptimizations(context.packageName)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) onSettings(Settings.ACTION_APP_NOTIFICATION_SETTINGS, false)
    }
    var pending by remember { mutableStateOf<Int?>(null) }
    Section("操控方式")
    Card(Modifier.fillMaxWidth()) {
        Box(Modifier.padding(horizontal = 14.dp).padding(top = 14.dp)) {
            TabRowWithContour(names, mode, height = 46.dp, minWidth = 74.dp,
                onTabSelected = if (!editable) null else ({ index ->
                    if (index != mode) {
                        if (hasTrust) pending = index else onMode(index)
                    }
                }))
        }
        BasicComponent(title = when {
            checking -> "等待授权"
            ready -> "${names[mode]}已授权"
            else -> "授权${names[mode]}"
        }, summary = when (mode) {
            0 -> "支持控件读屏和中文输入"
            1 -> "需先启动 Shizuku"
            else -> "通过 su 管理器授权"
        }, enabled = editable || ready, onClick = if (editable && (!ready || mode == 0)) onAuthorize else null)
        if (mode != 0) {
            SuperSwitch(checked = commands, onCheckedChange = onCommands, title = "允许设备命令",
                summary = if (mode == 2) "普通查询免确认。高级 Root 命令每次受控验证一次"
                    else "受控期间可直接查询设备和应用信息",
                enabled = editable)
        }
    }
    pending?.let { next ->
        Prompt("切换到 ${names[next]}？", "切换", { pending = null }, {
            if (editable) onMode(next)
            pending = null
        }) {
            Text("所有连接都会使用新的操控方式，已信任的 Agent 申请操控时仍免确认。" +
                if (commands) "切换后将关闭设备命令。" else "")
        }
    }
    Section("权限与提醒")
    Card(Modifier.fillMaxWidth()) {
        SuperSwitch(checked = overlay, onCheckedChange = onOverlay, title = "悬浮控制条",
            summary = if (mode == 2 && commands) "暂停、断开，点盾牌查看 Root 申请" else "暂停、继续或断开连接", enabled = editable)
        SuperArrow(title = "常驻通知", summary = "接收操控申请，随时暂停或断开",
            rightText = if (notifications) "已开启" else "未开启", onClick = {
            if (!notifications && Build.VERSION.SDK_INT >= 33) launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
            else onSettings(Settings.ACTION_APP_NOTIFICATION_SETTINGS, false)
        })
        SuperArrow(title = "电池优化", rightText = if (exempt) "无限制" else "系统管理",
            onClick = { onSettings(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, false) })
        SuperArrow(title = "应用设置", summary = "后台活动、自启动和其他权限",
            onClick = { onSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, true) })
    }
}
