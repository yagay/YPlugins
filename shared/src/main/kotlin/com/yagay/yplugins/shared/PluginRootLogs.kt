package com.yagay.yplugins.shared

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.yagay.common.compose.YHostedActionRow
import com.yagay.common.compose.YHostedLogcatView
import com.yagay.common.compose.YSection
import com.yagay.common.compose.YSummary
import com.yagay.common.hosted.YHostedLogEntry
import com.yagay.common.hosted.YHostedLogLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Bounded readers for LSPosed and root-owned logs through the shared [PluginHost] root boundary. */
object PluginRootLogs {
    private const val TIMEOUT_SECONDS = 15
    private const val MAX_BYTES = 512 * 1024

    fun lsposed(host: PluginHost): String {
        val command = """
            echo '=== LSPosed paths ==='
            ls -ld /data/adb/lspd /data/adb/lspd/log /data/adb/modules 2>/dev/null || true
            echo
            echo '=== LSPosed log files (newest first) ==='
            ls -t /data/adb/lspd/log/*.log /data/adb/lspd/log/old/*.log 2>/dev/null | head -n 4 | while IFS= read -r f; do
              [ -f "${'$'}f" ] || continue
              echo
              echo "=== ${'$'}f ==="
              tail -n 300 "${'$'}f"
            done
            echo
            echo '=== logcat LSPosed / Xposed ==='
            logcat -d -t 800 -v threadtime 2>/dev/null | grep -iE 'lsposed|xposed' | tail -n 600 || true
        """.trimIndent()
        return format("LSPosed", host.runRoot(command, TIMEOUT_SECONDS, MAX_BYTES))
    }

    fun root(host: PluginHost): String {
        val command = """
            echo '=== root identity ==='
            id 2>&1 || true
            echo
            echo '=== logcat root / modules / plugins ==='
            logcat -d -t 1000 -v threadtime 2>/dev/null | grep -iE 'lsposed|xposed|magisk|kernelsu|ksu|apatch|superuser|YPlugs|YDiag|YGuard|YNfc|YNotify|YPower|YEntry|YFloat|YDownload|YFiles|YTask' | tail -n 800 || true
            echo
            echo '=== logcat tail ==='
            logcat -d -t 300 -v threadtime 2>/dev/null | tail -n 300 || true
            echo
            echo '=== dmesg tail ==='
            dmesg 2>/dev/null | tail -n 300 || true
            echo
            echo '=== root manager logs (newest first) ==='
            ls -t /cache/magisk.log /data/adb/magisk.log /data/adb/ksud.log /data/adb/ksu/log/*.log /data/adb/ksu/log/modules_info /data/adb/ap/log/*.log /data/adb/modules/*/log*.txt 2>/dev/null | head -n 4 | while IFS= read -r f; do
              [ -f "${'$'}f" ] || continue
              echo
              echo "=== ${'$'}f ==="
              tail -n 300 "${'$'}f"
            done
        """.trimIndent()
        return format("Root", host.runRoot(command, TIMEOUT_SECONDS, MAX_BYTES))
    }

    fun all(host: PluginHost): String = lsposed(host) + "\n\n" + root(host)

    private fun format(label: String, result: HostCommandResult): String {
        if (!result.ok) {
            val detail = result.output.trim()
            return "$label logs unavailable: ${result.status}" + if (detail.isEmpty()) "" else "\n$detail"
        }
        return result.output.ifBlank { "$label logs: no output" }
    }
}

/** Shared UI section for reading LSPosed and root-owned logs from any plugin page. */
@Composable
fun PluginRootLogPanel(host: PluginHost, zh: Boolean) {
    var busy by remember { mutableStateOf(false) }
    var entries by remember { mutableStateOf<List<YHostedLogEntry>>(emptyList()) }
    var status by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    fun load(labelZh: String, labelEn: String, reader: () -> String) {
        if (busy) return
        busy = true
        status = if (zh) "正在读取${labelZh}日志…" else "Reading $labelEn logs…"
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching { reader() }.getOrElse { error ->
                    "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
                }
            }
            val loaded = text.lines().map { line ->
                val level = when {
                    line.contains("FATAL", true) || line.contains("ERROR", true) ||
                        line.contains("denied", true) || line.contains("unavailable", true) -> YHostedLogLevel.ERROR
                    line.contains("WARN", true) -> YHostedLogLevel.WARN
                    else -> YHostedLogLevel.INFO
                }
                YHostedLogEntry("", level, "RootLog", line)
            }
            entries = loaded
            status = if (zh) "已读取${labelZh}日志（${loaded.size} 行）" else "$labelEn logs loaded (${loaded.size} lines)"
            busy = false
        }
    }

    YSection(if (zh) "LSPosed 与 Root 日志" else "LSPosed & root logs") {
        YSummary(if (zh) {
            "通过已授权的 Root 读取 LSPosed 日志、LSPosed/Xposed logcat、Root/模块 logcat、dmesg 及 Magisk/KernelSU/APatch 日志。"
        } else {
            "Read LSPosed logs, LSPosed/Xposed logcat, root/module logcat, dmesg and Magisk/KernelSU/APatch logs through granted Root."
        })
        YHostedActionRow(
            if (zh) "读取 LSPosed 日志" else "Read LSPosed logs",
            icon = "search",
            enabled = !busy,
            onClick = { load("LSPosed ", "LSPosed", { PluginRootLogs.lsposed(host) }) }
        )
        YHostedActionRow(
            if (zh) "读取 Root 日志" else "Read root logs",
            icon = "search",
            enabled = !busy,
            onClick = { load(" Root ", "Root", { PluginRootLogs.root(host) }) }
        )
        YHostedActionRow(
            if (zh) "读取全部（LSPosed + Root）" else "Read all (LSPosed + root)",
            icon = "layers",
            enabled = !busy,
            onClick = { load("全部", "All", { PluginRootLogs.all(host) }) }
        )
        if (status.isNotBlank()) YSummary(status)
        if (entries.isNotEmpty()) {
            YHostedLogcatView(
                entries = entries,
                onClear = {
                    entries = emptyList()
                    status = ""
                }
            )
        }
    }
}
