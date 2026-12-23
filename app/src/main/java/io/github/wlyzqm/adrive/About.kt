package io.github.wlyzqm.adrive

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.extra.SuperArrow
import java.net.URL
import javax.net.ssl.HttpsURLConnection

private const val PROJECT = "https://github.com/wlyzqm/aDrive"
private const val LATEST_API = "https://api.github.com/repos/wlyzqm/aDrive/releases/latest"

internal sealed interface ReleaseCheck {
    data object Current : ReleaseCheck
    data object Unavailable : ReleaseCheck
    data class Available(val version: String) : ReleaseCheck
}

private fun versionParts(value: String): List<Int>? {
    val parts = value.removePrefix("v").split('.')
    if (parts.size != 3) return null
    return parts.map { part ->
        val number = part.toIntOrNull() ?: return null
        if (number < 0 || number.toString() != part) return null
        number
    }
}

internal fun checkRelease(installed: String, response: String): ReleaseCheck {
    val release = try {
        JSONObject(response)
    } catch (_: JSONException) {
        return ReleaseCheck.Unavailable
    }
    if (release.optBoolean("draft") || release.optBoolean("prerelease")) return ReleaseCheck.Unavailable
    val current = versionParts(installed) ?: return ReleaseCheck.Unavailable
    val latest = versionParts(release.optString("tag_name")) ?: return ReleaseCheck.Unavailable
    for (i in latest.indices) {
        if (latest[i] > current[i]) return ReleaseCheck.Available(latest.joinToString("."))
        if (latest[i] < current[i]) return ReleaseCheck.Current
    }
    return ReleaseCheck.Current
}

private fun queryRelease(): ReleaseCheck {
    val connection = URL(LATEST_API).openConnection() as HttpsURLConnection
    try {
        connection.connectTimeout = 6000
        connection.readTimeout = 6000
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        connection.setRequestProperty("User-Agent", "aDrive/${BuildConfig.VERSION_NAME}")
        if (connection.responseCode != 200) return ReleaseCheck.Unavailable
        val response = connection.inputStream.bufferedReader().use { it.readText() }
        return checkRelease(BuildConfig.VERSION_NAME, response)
    } finally {
        connection.disconnect()
    }
}

@Composable
internal fun AboutSection(onCredits: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<ReleaseCheck?>(null) }
    fun open(path: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PROJECT + path)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "未找到可用的浏览器", Toast.LENGTH_SHORT).show()
        }
    }

    Section("关于 aDrive")
    Card(Modifier.fillMaxWidth()) {
        SuperArrow(title = "检查更新", summary = "当前版本 v${BuildConfig.VERSION_NAME}",
            rightText = if (checking) "检查中…" else when (val state = result) {
                ReleaseCheck.Current -> "已是最新版本"
                ReleaseCheck.Unavailable -> "检查失败"
                is ReleaseCheck.Available -> "发现 v${state.version}"
                null -> null
            },
            enabled = !checking, onClick = {
                checking = true
                scope.launch {
                    result = withContext(Dispatchers.IO) {
                        runCatching { queryRelease() }.getOrDefault(ReleaseCheck.Unavailable)
                    }
                    checking = false
                }
            })
        SuperArrow(title = if (result is ReleaseCheck.Available) "查看新版本" else "版本发布页",
            rightText = "GitHub Releases", onClick = { open("/releases/latest") })
        SuperArrow(title = "项目主页", rightText = "GitHub", onClick = { open("") })
        SuperArrow(title = "开源致谢", onClick = onCredits)
        SuperArrow(title = "开源许可", rightText = "MITNC-1.0", onClick = { open("/blob/main/LICENSE") })
    }
}

@Composable
internal fun Credits(modifier: Modifier, onBack: () -> Unit) {
    val context = LocalContext.current
    val projects = remember {
        context.assets.open("projects.tsv").bufferedReader().useLines { lines ->
            lines.drop(1).map { it.split('\t') }.groupBy { it.first() }
        }
    }
    var license by remember { mutableStateOf<String?>(null) }
    val back: () -> Unit = { if (license != null) license = null else onBack() }
    BackHandler(onBack = back)
    Column(modifier.padding(horizontal = 18.dp, vertical = 20.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            PageTitle(license ?: "开源致谢")
            Spacer(Modifier.weight(1f))
            TextButton("返回", back)
        }
        val file = license
        if (file != null) {
            val notice = remember(file) { context.assets.open("$file.txt").bufferedReader().use { it.readText() } }
            Card(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), insideMargin = PaddingValues(16.dp)) {
                Text(notice)
            }
        } else {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                projects.forEach { (section, entries) ->
                    Section(section)
                    Card(Modifier.fillMaxWidth()) {
                        entries.forEach { (_, name, purpose, type, url) ->
                            SuperArrow(title = name, summary = "$purpose  ·  $type", onClick = {
                                try {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                } catch (_: ActivityNotFoundException) {
                                    Toast.makeText(context, "未找到可用的浏览器", Toast.LENGTH_SHORT).show()
                                }
                            })
                        }
                    }
                }
                Section("许可声明")
                Card(Modifier.fillMaxWidth()) {
                    listOf("MIT", "Apache-2.0").forEach { type ->
                        SuperArrow(title = type, onClick = { license = type })
                    }
                }
            }
        }
    }
}
