package com.yagay.yplugins.ytaskmanager

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row as ComposeRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items as lazyItems
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.yagay.yplugins.shared.HostedPluginHost
import com.yagay.yplugins.shared.PluginBackup
import com.yagay.yplugins.shared.PluginHost
import com.yagay.yplugins.shared.SplittablePlugin
import com.yagay.yplugins.shared.PluginFeatureStatus
import com.yagay.yplugins.shared.PluginStatusGroup
import com.yagay.yplugins.shared.PluginStatusHost
import com.yagay.yplugins.shared.PluginStatusMetric
import com.yagay.yplugins.shared.PluginStatusModel
import com.yagay.yplugins.shared.PluginStatusOverview
import com.yagay.yplugins.shared.PluginStatusRow
import com.yagay.yplugins.shared.PluginStatusState
import com.yagay.yplugins.shared.boundDiagnosticSnapshot
import com.yagay.common.compose.*
import com.yagay.common.hosted.YHostedAction
import com.yagay.common.hosted.YHostedFilterChip
import com.yagay.common.hosted.YHostedMediaItem
import com.yagay.common.hosted.YHostedNavItem
import com.yagay.common.hosted.YHostedMetric
import com.yagay.common.hosted.YHostedChartSeries
import com.yagay.common.hosted.YHostedListItem
import com.yagay.common.hosted.YHostedTone
import com.yagay.common.sdk.YCommon
import com.yagay.common.sdk.concurrent.YTaskScope
import com.yagay.common.sdk.config.YConfigStore
import com.yagay.common.sdk.plugin.hosted.YHostedPluginAccess
import com.yagay.common.services.hosted.YHostedServices
import com.yagay.common.services.device.YDeviceTelemetry
import com.yagay.hook.CommonRootCommand
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

import org.json.JSONObject

/** Hosted process list, system/GPU/network telemetry and interval CPU accounting; privileged execution uses Common. */
class TaskManagerPlugin : YHostedComposePlugin, SplittablePlugin {
    private data class Row(
        val pid: Int, val ppid: Int, val uid: String, val rss: Long, val name: String,
        val cpu: Float? = null, val pkg: String? = null, val label: String? = null, val kind: Int = 2,
        val uidInt: Int = -1, val rx: Long? = null, val tx: Long? = null, val netSampled: Boolean = false,
        val user: String = "", val vsz: Long = 0L, val stat: String = "", val nice: Int = 0,
        val threads: Int = 0, val startTicks: Long = 0L, val elapsedSec: Long = 0L,
        val oom: Int = 0, val cgroup: String = "", val exe: String = "", val cmdline: String = "",
        val foreground: Boolean = false
    ) {
        val display: String get() = label?.takeIf { it.isNotBlank() } ?: pkg?.takeIf { it.isNotBlank() } ?: name
        val kindLabel: String get() = when (kind) { 0 -> "user"; 1 -> "system"; else -> "linux" }
    }

    private data class NetRow(val uid: Int, val label: String, val packages: String, val system: Boolean, val rx: Long, val tx: Long)
    private data class DetailField(val label: String, val value: String)

    private data class UiState(
        val status: String = "",
        val framework: String = "",
        val rows: List<Row> = emptyList(),
        val systemLines: List<String> = emptyList(),
        val detailTitle: String? = null,
        val detailText: String = "",
        val detailFields: List<DetailField>? = null,
        val networkRows: List<NetRow> = emptyList(),
        val icons: Map<String, Bitmap> = emptyMap(),
        val busy: Boolean = false,
        val cpuHistory: List<Float> = emptyList(),
        val ramHistory: List<Float> = emptyList(),
        val swapHistory: List<Float> = emptyList(),
        val gpuHistory: List<Float> = emptyList(),
        val networkHistory: List<Long> = emptyList()
    )

    private lateinit var common: YCommon
    private lateinit var services: YHostedServices
    private lateinit var config: YConfigStore
    private lateinit var worker: YTaskScope
    private lateinit var application: Context
    private val active = AtomicBoolean()
    private val sampling = AtomicBoolean()
    private val cpu = ProcessCpuEstimator()
    private lateinit var telemetry: YDeviceTelemetry
    private val state = MutableStateFlow(UiState())
    private val cpuHistory = ArrayList<Float>()
    private val ramHistory = ArrayList<Float>()
    private val swapHistory = ArrayList<Float>()
    private val gpuHistory = ArrayList<Float>()
    private val networkHistory = ArrayList<Long>()
    private val iconCache = HashMap<String, Bitmap>()
    private var lastNetworkRows: List<NetRow> = emptyList()

    override fun start(application: Context, common: YCommon, access: YHostedPluginAccess): AutoCloseable =
        attach(application, HostedPluginHost("ytaskmanager", common, access, application))

    private lateinit var pluginHost: PluginHost

    override fun attach(application: Context, host: PluginHost): AutoCloseable {
        pluginHost = host
        pluginHost.log("INFO", "Plugin attached")

        this.application = application
        this.common = host.common ?: throw IllegalStateException("ytaskmanager requires YCommon from PluginHost")
        services = host.services ?: throw IllegalStateException("ytaskmanager requires YHostedServices from PluginHost")
        config = services.config("ytaskmanager", mapOf(
            "sort" to "memory", "page" to 0, "auto" to true, "pinned" to "",
            "interval" to 5000L, "showUser" to true, "showSystem" to true, "showLinux" to false,
            "confirmKill" to true, "sortDesc" to true
        ))
        telemetry = YDeviceTelemetry(application, services)
        worker = YTaskScope("ytaskmanager", 1, 2)
        active.set(true)
        return AutoCloseable { active.set(false); worker.close() }
    }

    private fun rootReady(): Boolean {
        if (services.permissions().root() == "unknown") runCatching { services.probeRootExplicitly() }
        return services.permissions().root() == "authorized"
    }

    private fun classify(row: Row): Row {
        val pkg = row.name.substringBefore(':')
        if (!pkg.contains('.')) return row.copy(kind = 2)
        return try {
            val info = application.packageManager.getApplicationInfo(pkg, 0)
            val system = info.flags and ApplicationInfo.FLAG_SYSTEM != 0
            val label = application.packageManager.getApplicationLabel(info).toString()
            row.copy(pkg = pkg, label = label, kind = if (system) 1 else 0, uidInt = info.uid)
        } catch (_: Exception) {
            row.copy(kind = 2)
        }
    }

    private fun processes(): List<Row> {
        if (!rootReady()) return emptyList()
        val list = services.runRoot("ps -A -w -o PID,PPID,UID,RSS,VSZ,STAT,NI,USER,NAME,ARGS", 8, 768 * 1024, false)
        if (!list.ok()) error("process listing unavailable: ${list.status()}")
        if (list.truncated()) { common.log(5, "ytaskmanager.ps_truncated", null); pluginHost.log("WARN", "ps_truncated") }
        val rows = list.output().lineSequence().drop(1).mapNotNull { line ->
            val f = line.trim().split(Regex("\\s+"), limit = 10)
            if (f.size < 9) return@mapNotNull null
            val pid = f[0].toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            Row(
                pid = pid, ppid = f[1].toIntOrNull() ?: 0, uid = f[2], rss = f[3].toLongOrNull() ?: 0L,
                name = f[8], vsz = f[4].toLongOrNull() ?: 0L, stat = f[5],
                nice = f[6].toIntOrNull() ?: 0, user = f[7],
                cmdline = if (f.size >= 10) f[9].trim() else "", uidInt = f[2].toIntOrNull() ?: -1
            )
        }.take(3000).toList()
        if (rows.isEmpty()) return rows
        val pids = rows.sortedByDescending { it.rss }.take(260).map { it.pid }
        val detailPids = rows.sortedByDescending { it.rss }.take(140).map { it.pid }
        val script = StringBuilder()
        script.append("echo __HZ__; getconf CLK_TCK 2>/dev/null || echo 100; ")
        script.append("echo __UP__; cut -d' ' -f1 /proc/uptime 2>/dev/null; ")
        script.append("echo __RESUMED__; dumpsys activity activities 2>/dev/null | grep -m1 'ResumedActivity:'; ")
        script.append("echo __STATS__; for p in ").append(pids.joinToString(" ")).append("; do cat /proc/\$p/stat 2>/dev/null; done; ")
        script.append("echo __DETAIL__; for p in ").append(detailPids.joinToString(" ")).append("; do echo \"D|\$p|\$(readlink /proc/\$p/exe 2>/dev/null)|\$(cat /proc/\$p/cmdline 2>/dev/null)|\$(cat /proc/\$p/oom_score_adj 2>/dev/null)|\$(paste -sd';' /proc/\$p/cgroup 2>/dev/null)\"; done")
        val result = services.runRoot(script.toString(), 12, 512 * 1024, false)
        if (!result.ok()) return rows.map { classify(it) }
        val out = result.output()
        fun section(start: String, end: String) = out.substringAfter(start, "").substringBefore(end, "")
        val hz = section("__HZ__", "__UP__").trim().toLongOrNull()?.takeIf { it > 0 } ?: 100L
        val uptime = section("__UP__", "__RESUMED__").trim().toDoubleOrNull() ?: 0.0
        val resumedRaw = section("__RESUMED__", "__STATS__").trim()
        val resumed = resumedRaw.substringAfter(" u0 ", "").substringBefore("/").trim()
        data class StatInfo(val ticks: ProcessCpuEstimator.Ticks, val state: String, val nice: Int,
                            val threads: Int, val start: Long, val vsize: Long)
        val stats = HashMap<Int, StatInfo>()
        for (line in section("__STATS__", "__DETAIL__").lineSequence()) {
            val pid = line.substringBefore(' ').toIntOrNull() ?: continue
            val f = line.substringAfterLast(')').trim().split(Regex("\\s+"))
            if (f.size < 20) continue
            val user = f[11].toLongOrNull() ?: continue
            val system = f[12].toLongOrNull() ?: continue
            val start = f[19].toLongOrNull() ?: continue
            stats[pid] = StatInfo(
                ProcessCpuEstimator.Ticks(start, user + system), f[0],
                f[16].toIntOrNull() ?: 0, f[17].toIntOrNull() ?: 0, start,
                f[20].toLongOrNull() ?: 0L
            )
        }
        val details = HashMap<Int, Array<String>>()
        for (line in section("__DETAIL__", "__END__").lineSequence()) {
            if (!line.startsWith("D|")) continue
            val f = line.split('|', limit = 6)
            if (f.size < 6) continue
            val pid = f[1].toIntOrNull() ?: continue
            details[pid] = f.drop(2).toTypedArray()
        }
        val measured = cpu.sample(stats.mapValues { it.value.ticks }, SystemClock.elapsedRealtime(), hz)
        return rows.map { row ->
            val info = stats[row.pid]
            val d = details[row.pid]
            val classified = classify(row)
            val elapsed = if (info != null && uptime > 0.0) (uptime - info.start.toDouble() / hz).coerceAtLeast(0.0).toLong() else 0L
            val foreground = resumed.isNotEmpty() && (classified.pkg == resumed || classified.name == resumed || classified.name.startsWith("$resumed:"))
            classified.copy(
                cpu = measured[row.pid], stat = info?.state ?: classified.stat,
                nice = info?.nice ?: classified.nice, threads = info?.threads ?: classified.threads,
                startTicks = info?.start ?: 0L, elapsedSec = elapsed,
                oom = d?.getOrNull(2)?.trim()?.toIntOrNull() ?: 0,
                cgroup = d?.getOrNull(3)?.trim() ?: "", exe = d?.getOrNull(0)?.trim() ?: "",
                cmdline = (d?.getOrNull(1)?.replace('\u0000', ' ')?.trim()?.takeIf { it.isNotEmpty() } ?: classified.cmdline),
                foreground = foreground
            )
        }
    }

    private fun loadIcons(rows: List<Row>): Map<String, Bitmap> {
        val out = HashMap<String, Bitmap>()
        for (row in rows) {
            val pkg = row.pkg ?: continue
            if (out.size >= 100) break
            val cached = iconCache[pkg]
            if (cached != null) { out[pkg] = cached; continue }
            try {
                val drawable = application.packageManager.getApplicationIcon(pkg)
                val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                drawable.setBounds(0, 0, 96, 96)
                drawable.draw(canvas)
                iconCache[pkg] = bitmap
                out[pkg] = bitmap
            } catch (_: Exception) { }
        }
        return out
    }

    private fun sparkline(values: List<Float>, maxValue: Float = 100f): String {
        if (values.isEmpty()) return "—"
        val blocks = "▁▂▃▄▅▆▇█"
        return values.takeLast(48).joinToString("") { raw ->
            val ratio = (raw.coerceIn(0f, maxValue) / maxValue) * (blocks.length - 1)
            blocks[ratio.toInt().coerceIn(0, blocks.length - 1)].toString()
        }
    }

    private fun remember(history: MutableList<Float>, value: Float) {
        history.add(value.coerceAtLeast(0f))
        while (history.size > 48) history.removeAt(0)
    }

    private fun formatPercent(v: Float?) = v?.let { String.format(Locale.ROOT, "%.1f%%", it) } ?: "—"
    private fun frequency(v: Long?) = v?.let { "${it / 1000000} MHz" } ?: "—"
    private fun speed(bytes: Long) = when {
        bytes >= 1048576 -> String.format(Locale.ROOT, "%.2f MiB/s", bytes / 1048576.0)
        bytes >= 1024 -> String.format(Locale.ROOT, "%.1f KiB/s", bytes / 1024.0)
        else -> "$bytes B/s"
    }

    @Volatile private var uiZh: Boolean? = null
    private fun zh() = uiZh ?: (application.resources.configuration.locales[0].language == "zh")
    private fun tr(en: String, cn: String) = if (zh()) cn else en
    private fun kindText(kind: Int) = when (kind) { 0 -> tr("user", "用户"); 1 -> tr("system", "系统"); else -> "Linux" }

    private fun patch(values: Map<String, Any>) {
        try {
            worker.submit {
                try {
                    val old = config.refresh()
                    config.patch(old.revision(), values)
                } catch (_: Exception) { }
                null
            }
        } catch (_: RuntimeException) { }
    }

    private fun detectLsposed(): String {
        if (!rootReady()) return tr("LSPosed: root not authorized", "LSPosed：未授权 Root")
        return try {
            val result = services.runRoot(
                "for d in /data/adb/lspd /data/adb/modules/*lsposed* /data/adb/modules/*LSPosed*; do [ -e \"\$d\" ] && echo \"found:\$d\"; done; " +
                    "ls -ld /data/adb/lspd 2>/dev/null; getprop ro.build.version.sdk 2>/dev/null", 6, 8192, false)
            if (!result.ok()) return tr("LSPosed: probe failed", "LSPosed：检测失败")
            val text = result.output()
            when {
                text.contains("/data/adb/lspd") || text.contains("lsposed", true) -> tr("LSPosed: detected", "LSPosed：已检测到")
                else -> tr("LSPosed: not detected", "LSPosed：未检测到")
            }
        } catch (_: Exception) { tr("LSPosed: probe failed", "LSPosed：检测失败") }
    }

    private fun formatElapsed(seconds: Long): String {
        val s = seconds.coerceAtLeast(0L)
        val d = s / 86400; val h = (s % 86400) / 3600; val m = (s % 3600) / 60; val sec = s % 60
        return when {
            d > 0 -> "${d}d ${h}h ${m}m"
            h > 0 -> "${h}h ${m}m ${sec}s"
            m > 0 -> "${m}m ${sec}s"
            else -> "${sec}s"
        }
    }

    private fun detailFields(row: Row): List<DetailField> {
        val out = ArrayList<DetailField>()
        fun add(label: String, value: String?) { out.add(DetailField(label, value?.takeIf { it.isNotBlank() } ?: "—")) }
        add(tr("Package", "包名"), row.pkg)
        add(tr("Application label", "应用名称"), row.label)
        add(tr("Process name", "进程名"), row.name)
        add("PID", row.pid.toString())
        add("PPID", row.ppid.toString())
        add("UID", row.uid)
        add(tr("User", "用户"), row.user)
        add(tr("Kind", "类型"), kindText(row.kind))
        add(tr("State", "状态"), row.stat)
        add(tr("Nice", "Nice"), row.nice.toString())
        add(tr("Threads", "线程数"), row.threads.toString())
        val start = if (row.elapsedSec > 0) SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(System.currentTimeMillis() - row.elapsedSec * 1000L)) else "—"
        add(tr("Start time", "启动时间"), start)
        add(tr("Elapsed", "运行时长"), formatElapsed(row.elapsedSec))
        add(tr("Resident memory", "常驻内存"), "${row.rss / 1024} MiB")
        add(tr("Virtual memory", "虚拟内存"), if (row.vsz > 0) "${row.vsz / 1024} MiB" else "—")
        add(tr("Foreground", "前台"), if (row.foreground) tr("yes (top resumed)", "是（顶层 Activity）") else tr("no", "否"))
        add("OOM score adj", row.oom.toString())
        add("cgroup", row.cgroup)
        add(tr("Executable", "可执行文件"), row.exe)
        add(tr("Command line", "命令行"), row.cmdline)
        add("CPU", formatPercent(row.cpu))
        if (row.netSampled) add(tr("Network", "网络"), "↓ ${speed(row.rx ?: 0L)} · ↑ ${speed(row.tx ?: 0L)}")
        return out
    }

    private fun rawProc(row: Row): String {
        val out = StringBuilder()
        try {
            val result = services.runRoot(
                "cat /proc/${row.pid}/status 2>/dev/null | head -n 45; echo ---; cat /proc/${row.pid}/cmdline 2>/dev/null | tr '\\0' ' '; echo; echo ---; " +
                    "awk '{print \"state=\"$3\" ppid=\"$4\" nice=\"$19\" threads=\"$20\" starttime=\"$22\" vmsize=\"$23\"}' /proc/${row.pid}/stat 2>/dev/null; " +
                    "echo ---; readlink /proc/${row.pid}/exe 2>/dev/null; echo; echo ---; ls -l /proc/${row.pid}/fd 2>/dev/null | wc -l; echo ---; " +
                    "cat /proc/${row.pid}/oom_score_adj 2>/dev/null; echo ---; cat /proc/${row.pid}/cgroup 2>/dev/null; echo ---; " +
                    "cat /proc/${row.ppid}/cmdline 2>/dev/null | tr '\\0' ' '; echo",
                6, 48 * 1024, false)
            if (result.ok()) out.append(result.output()) else out.append(tr("detail unavailable", "详情不可用") + ": ${result.status()}")
        } catch (_: Exception) {
            out.append(tr("detail failed", "详情读取失败"))
        }
        return out.toString().take(4000)
    }

    private fun detailText(row: Row): String {
        val out = StringBuilder()
        for (field in detailFields(row)) out.append(field.label).append(": ").append(field.value).append('\n')
        out.append("\n--- /proc ---\n").append(rawProc(row))
        return out.toString().take(6000)
    }

    private fun sampleDetails(index: Int): Pair<String, List<String>> = when (index) {
        1 -> telemetry.system().let { v ->
            val cpuPct = v.cpuPercent
            val ramRatio = if (v.ramTotalBytes > 0) (v.ramUsedBytes.toFloat() / v.ramTotalBytes) * 100f else 0f
            val swapRatio = if (v.swapTotalBytes > 0) (v.swapUsedBytes.toFloat() / v.swapTotalBytes) * 100f else 0f
            if (cpuPct != null) remember(cpuHistory, cpuPct)
            remember(ramHistory, ramRatio)
            remember(swapHistory, swapRatio)
            val lines = ArrayList<String>()
            lines.add("CPU ${formatPercent(cpuPct)} · ${v.cpuCoreCount} ${tr("cores", "核心")} · ${tr("Load", "负载")} ${String.format(Locale.ROOT, "%.2f", v.load1)}")
            lines.add("CPU ${tr("history", "历史")}: ${sparkline(cpuHistory)}")
            lines.add("${tr("RAM", "内存")} ${v.ramUsedBytes / 1048576} / ${v.ramTotalBytes / 1048576} MiB (${String.format(Locale.ROOT, "%.1f%%", ramRatio)})")
            lines.add("RAM ${tr("history", "历史")}: ${sparkline(ramHistory)}")
            lines.add("${tr("Available", "可用")} ${v.ramAvailableBytes / 1048576} MiB")
            lines.add("${tr("Cache / buffers", "缓存 / 缓冲")} ${v.cachedBytes / 1048576} / ${v.buffersBytes / 1048576} MiB")
            lines.add("Swap ${v.swapUsedBytes / 1048576} / ${v.swapTotalBytes / 1048576} MiB (${String.format(Locale.ROOT, "%.1f%%", swapRatio)})")
            lines.add("Swap ${tr("history", "历史")}: ${sparkline(swapHistory)}")
            lines.add("SoC ${v.soc.ifEmpty { "—" }} · ${v.architecture} ${v.abi}")
            lines.add("${tr("CPU temperature", "CPU 温度")} ${v.cpuTemperatureC?.let { "$it °C" } ?: "—"}")
            lines.add("${tr("Governor", "调度策略")} ${v.governor.ifEmpty { "—" }}")
            lines.add("${tr("Uptime", "运行时间")} ${v.uptimeMillis / 1000} s")
            try {
                val extra = services.runRoot("cat /proc/loadavg 2>/dev/null; echo; cat /proc/uptime 2>/dev/null", 4, 4096, false)
                if (extra.ok()) {
                    val avg = extra.output().lineSequence().firstOrNull().orEmpty().trim().split(Regex("\\s+"))
                    if (avg.size >= 4) {
                        lines.add("${tr("Load average 1/5/15", "平均负载 1/5/15")}: ${avg.getOrNull(0)} / ${avg.getOrNull(1)} / ${avg.getOrNull(2)}")
                        lines.add("${tr("Threads running/total", "线程 运行/总计")}: ${avg.getOrNull(3)}")
                    }
                }
            } catch (_: Exception) { }
            lines.addAll(v.cpuCores.map { c ->
                "CPU ${c.core} · ${frequency(c.currentKHz?.times(1000))} · ${frequency(c.minKHz?.times(1000))} – ${frequency(c.maxKHz?.times(1000))}"
            })
            tr("System metrics", "系统指标") to lines
        }
        2 -> telemetry.gpu().let { v ->
            v.usagePercent?.let { remember(gpuHistory, it) }
            tr("GPU", "GPU") to (listOf(
                "${v.vendor ?: "—"} · ${v.renderer ?: "—"}",
                "OpenGL ${v.openGlVersion ?: "—"}", "GLSL ${v.glslVersion ?: "—"}",
                "Vulkan ${if (v.vulkanSupported) v.vulkanApiVersion ?: "supported" else "—"}",
                "${tr("Load", "负载")} ${formatPercent(v.usagePercent)}",
                "${tr("Load history", "负载历史")} ${sparkline(gpuHistory)}",
                "${tr("Current frequency", "当前频率")} ${frequency(v.currentHz)}",
                "${tr("Frequency range", "频率范围")} ${frequency(v.minHz)} – ${frequency(v.maxHz)}"
            ))
        }
        else -> telemetry.network(emptySet()).let { v ->
            val total = v.totalRxBytesPerSecond + v.totalTxBytesPerSecond
            networkHistory.add(total)
            while (networkHistory.size > 48) networkHistory.removeAt(0)
            val entries = v.entries.sortedByDescending { it.rxBytesPerSecond + it.txBytesPerSecond }.take(60)
            lastNetworkRows = entries.map { e ->
                NetRow(e.uid, e.label, e.packageNames.joinToString(", "), e.system, e.rxBytesPerSecond, e.txBytesPerSecond)
            }
            val lines = ArrayList<String>()
            lines.add("↓ ${speed(v.totalRxBytesPerSecond)}   ↑ ${speed(v.totalTxBytesPerSecond)}")
            lines.add("${tr("Total history", "总量历史")}: ${sparkline(networkHistory.map { it.toFloat() }, maxOf(1f, networkHistory.maxOrNull()?.toFloat() ?: 1f))}")
            lines.add(if (v.uidCountersAvailable) tr("Cross-UID counters available", "应用 UID 计数可用") else tr("Cross-UID counters unavailable; device total or own UID only", "应用 UID 计数不可用；仅设备总量或本应用"))
            if (entries.isEmpty()) lines.add(tr("Waiting for interval sample / no active traffic", "等待间隔采样 / 暂无活跃流量"))
            else {
                lines.add(tr("Active traffic", "活跃流量") + " (${entries.size})")
                entries.forEach { e ->
                    lines.add("${e.label} · UID ${e.uid}\n↓ ${speed(e.rxBytesPerSecond)}   ↑ ${speed(e.txBytesPerSecond)}")
                }
            }
            v.backend to lines
        }
    }

    private fun collect(selected: Int, sort: String, autoSample: Boolean, interval: Long,
                        showUser: Boolean, showSystem: Boolean, showLinux: Boolean, confirmKill: Boolean, sortDesc: Boolean) {
        if (!active.get() || !sampling.compareAndSet(false, true)) return
        state.update { it.copy(busy = true) }
        try {
            worker.submit {
                try {
                    val old = config.refresh()
                    val effective = if (selected < 0) 0 else selected
                    config.patch(old.revision(), mapOf(
                        "sort" to sort, "page" to effective, "auto" to autoSample,
                        "interval" to interval, "showUser" to showUser,
                        "showSystem" to showSystem, "showLinux" to showLinux,
                        "confirmKill" to confirmKill, "sortDesc" to sortDesc
                    ))
                    val overviewLines = ArrayList<String>()
                    if (selected < 0) {
                        overviewLines.addAll(sampleDetails(1).second)
                        overviewLines.addAll(sampleDetails(2).second)
                        overviewLines.addAll(sampleDetails(3).second)
                    }
                    if (effective != 0) {
                        val data = sampleDetails(effective)
                        state.update {
                            it.copy(
                                status = data.first,
                                systemLines = data.second,
                                networkRows = lastNetworkRows,
                                busy = false,
                                cpuHistory = cpuHistory.toList(),
                                ramHistory = ramHistory.toList(),
                                swapHistory = swapHistory.toList(),
                                gpuHistory = gpuHistory.toList(),
                                networkHistory = networkHistory.toList()
                            )
                        }
                        return@submit null
                    }
                    val mem = ActivityManager.MemoryInfo()
                    application.getSystemService(ActivityManager::class.java)?.getMemoryInfo(mem)
                    val memory = "${tr("RAM", "内存")}: ${(mem.totalMem - mem.availMem).coerceAtLeast(0) / 1048576} / ${mem.totalMem / 1048576} MiB"
                    val authorized = rootReady()
                    val baseRows = processes()
                    val network = try { telemetry.network(emptySet()) } catch (_: Exception) { null }
                    val byUid = network?.entries?.associateBy { it.uid }.orEmpty()
                    val result = baseRows.map { row ->
                        val entry = byUid[row.uidInt]
                        if (entry == null) row else row.copy(rx = entry.rxBytesPerSecond, tx = entry.txBytesPerSecond, netSampled = true)
                    }
                    val framework = detectLsposed()
                    val icons = loadIcons(result)
                    lastNetworkRows = network?.entries?.map { e ->
                        NetRow(e.uid, e.label, e.packageNames.joinToString(", "), e.system, e.rxBytesPerSecond, e.txBytesPerSecond)
                    }.orEmpty()
                    val summary = memory + "\n" + if (authorized)
                        "${result.size} ${tr("processes", "个进程")} · ${result.count { it.kind == 0 }} ${tr("user", "用户")} · ${result.count { it.kind == 1 }} ${tr("system", "系统")} · ${result.count { it.kind == 2 }} Linux"
                    else tr("Authorize Root in YPlugs first", "请先在 YPlugs 授权 Root")
                    state.update {
                        it.copy(
                            status = summary,
                            framework = framework,
                            rows = result,
                            icons = state.value.icons + icons,
                            systemLines = if (selected < 0) overviewLines else it.systemLines,
                            networkRows = lastNetworkRows,
                            busy = false,
                            cpuHistory = cpuHistory.toList(),
                            ramHistory = ramHistory.toList(),
                            swapHistory = swapHistory.toList(),
                            gpuHistory = gpuHistory.toList(),
                            networkHistory = networkHistory.toList()
                        )
                    }
                    common.log(4, "ytaskmanager.sample_complete", null); pluginHost.log("INFO", "sample_complete")
                } catch (e: Exception) {
                    common.log(5, "ytaskmanager.sample_failed", e); pluginHost.log("ERROR", "sample_failed ${e.javaClass.simpleName}")
                    state.update { it.copy(status = tr("Sampling failed", "采样失败"), busy = false) }
                } finally {
                    sampling.set(false)
                }
                null
            }
        } catch (_: RuntimeException) {
            sampling.set(false)
            state.update { it.copy(busy = false) }
        }
    }

    private fun doKill(row: Row) {
        if (!active.get() || !rootReady()) return
        runCatching {
            worker.submit {
                val result = services.runRoot("kill -9 ${row.pid}", 6, 4096, false)
                common.log(4, "ytaskmanager.kill_" + result.status().name.lowercase(Locale.ROOT), null); pluginHost.log("INFO", "kill_" + result.status().name.lowercase(Locale.ROOT))
                state.update {
                    it.copy(status = if (result.ok()) tr("Killed PID ${row.pid}", "已结束 PID ${row.pid}")
                    else tr("Kill failed: ${result.status()}", "结束失败: ${result.status()}"))
                }
                null
            }
        }
    }

    private fun forceStop(row: Row, pkg: String) {
        if (!active.get() || !rootReady()) return
        runCatching {
            worker.submit {
                val result = services.stopPackage(pkg, setOf(pkg), true)
                common.log(4, "ytaskmanager.force_stop_" + result.status().name, null); pluginHost.log("INFO", "force_stop_" + result.status().name)
                state.update { it.copy(status = result.status().name) }
                null
            }
        }
    }

    private fun copyText(label: String, text: String) {
        try {
            if (pluginHost.writeClipboard(label, text)) {
                state.update { it.copy(status = tr("Copied to clipboard", "已复制到剪贴板")) }
            } else {
                state.update { it.copy(status = tr("Grant clipboard access in YPlugs", "请在 YPlugs 授权剪贴板")) }
            }
        } catch (_: Exception) {
            state.update { it.copy(status = tr("Grant clipboard access in YPlugs", "请在 YPlugs 授权剪贴板")) }
        }
    }

    private fun launchApp(context: Context, pkg: String) {
        try {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: Exception) {
            state.update { it.copy(status = tr("Cannot launch app", "无法启动应用")) }
        }
    }

    private fun openAppInfo(context: Context, pkg: String) {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null))
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: Exception) {
            state.update { it.copy(status = tr("Cannot open app info", "无法打开应用信息")) }
        }
    }

    private fun openAppNotificationSettings(context: Context, pkg: String) {
        try {
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, pkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: Exception) {
            try {
                val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(fallback)
            } catch (_: Exception) { state.update { it.copy(status = tr("Cannot open notification settings", "无法打开通知设置")) } }
        }
    }

    private fun togglePin(name: String, current: Set<String>): Set<String> {
        val next = current.toMutableSet()
        if (!next.add(name)) next.remove(name)
        val joined = next.take(64).joinToString(",")
        patch(mapOf("pinned" to joined))
        return next
    }

    @Composable
    override fun YHostedContent(access: YHostedPluginAccess) {
        PluginContent(pluginHost)
    }

    override fun diagnosticSnapshot(): String = boundDiagnosticSnapshot(buildString {
        appendLine("YTaskManager diagnostic snapshot")
        val current = state.value
        appendLine("status=" + current.status)
        appendLine("framework=" + current.framework)
        appendLine("processes=" + current.rows.size)
        appendLine("networkRows=" + current.networkRows.size)
        appendLine("busy=" + current.busy)
        if (current.systemLines.isNotEmpty()) {
            appendLine("systemLines:")
            for (line in current.systemLines.takeLast(120)) appendLine(line)
        }
        try {
            appendLine("config=" + JSONObject(config.snapshot().values().snapshot()).toString(2))
        } catch (_: Exception) { appendLine("config=(unavailable)") }
    })

    private val backupRuntimeKeys = setOf("page")

    override fun backupData(): String =
        PluginBackup.create("ytaskmanager", config, excludeKeys = backupRuntimeKeys)

    override fun restoreData(backup: String): String = try {
        val payload = PluginBackup.payload(backup, "ytaskmanager")
        val changed = PluginBackup.restoreConfig(payload, config, excludeKeys = backupRuntimeKeys)
        PluginBackup.success(configKeys = changed)
    } catch (error: Exception) {
        PluginBackup.failure(error.message ?: error.javaClass.simpleName)
    }

    @Composable
    override fun PluginContent(host: PluginHost) {
        val context = LocalContext.current
        uiZh = context.resources.configuration.locales[0].language == "zh"
        val lifecycleOwner = LocalLifecycleOwner.current
        val current by state.collectAsState()
        val snapshot = remember { config.snapshot().values() }
        var tab by rememberSaveable { mutableIntStateOf(9) }
        val intervalValues = listOf(1000L, 2000L, 5000L, 10000L)
        var auto by rememberSaveable { mutableStateOf(snapshot.flag("auto", true)) }
        var interval by rememberSaveable { mutableLongStateOf(snapshot.longValue("interval", 5000L)) }
        var query by rememberSaveable { mutableStateOf("") }
        var showUser by rememberSaveable { mutableStateOf(snapshot.flag("showUser", true)) }
        var showSystem by rememberSaveable { mutableStateOf(snapshot.flag("showSystem", true)) }
        var showLinux by rememberSaveable { mutableStateOf(snapshot.flag("showLinux", false)) }
        var confirmKill by rememberSaveable { mutableStateOf(snapshot.flag("confirmKill", true)) }
        val sortModes = listOf("memory", "cpu", "download", "upload", "name", "pid")
        var sort by rememberSaveable { mutableStateOf(snapshot.text("sort", "memory")) }
        var sortDesc by rememberSaveable { mutableStateOf(snapshot.flag("sortDesc", true)) }
        var pinned by remember { mutableStateOf(snapshot.text("pinned", "").split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()) }
        var netDetail by remember { mutableStateOf<NetRow?>(null) }
        var actionRow by remember { mutableStateOf<Row?>(null) }
        var confirmKillRow by remember { mutableStateOf<Row?>(null) }
        var confirmStopRow by remember { mutableStateOf<Pair<Row, String>?>(null) }
        var confirmRestoreDefaults by remember { mutableStateOf(false) }

        fun refresh() = collect(if (tab == 9) -1 else tab, sort, auto, interval, showUser, showSystem, showLinux, confirmKill, sortDesc)

        var resumed by remember { mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, _ ->
                resumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
        LaunchedEffect(tab, resumed) { if (resumed) refresh() }
        LaunchedEffect(tab, auto, interval, resumed) {
            if (!resumed) return@LaunchedEffect
            while (active.get()) {
                delay(interval)
                if (auto && resumed) refresh()
            }
        }

        val visible = remember(current.rows, query, showUser, showSystem, showLinux, sort, sortDesc, pinned) {
            val filtered = current.rows.filter { row ->
                if (query.isNotEmpty() && !(row.name.contains(query, true) || row.display.contains(query, true)
                        || row.pid.toString().contains(query) || (row.pkg?.contains(query, true) == true))) return@filter false
                when (row.kind) {
                    0 -> showUser
                    1 -> showSystem
                    else -> showLinux
                }
            }
            val sorted = when (sort) {
                "cpu" -> filtered.sortedBy { it.cpu ?: -1f }
                "download" -> filtered.sortedBy { it.rx ?: -1L }
                "upload" -> filtered.sortedBy { it.tx ?: -1L }
                "name" -> filtered.sortedBy { it.display.lowercase(Locale.ROOT) }
                "pid" -> filtered.sortedBy { it.pid }
                else -> filtered.sortedBy { it.rss }
            }
            val ordered = if (sortDesc) sorted.reversed() else sorted
            if (pinned.isEmpty()) ordered else ordered.sortedBy { if (it.name in pinned) 0 else 1 }
        }

        val labels = listOf(tr("Processes", "进程"), tr("System", "系统"), "GPU", tr("Network", "网络"))
        val cpuValue = when (tab) {
            1 -> current.cpuHistory.lastOrNull() ?: 0f
            2 -> current.gpuHistory.lastOrNull() ?: 0f
            else -> current.rows.mapNotNull { it.cpu }.average().takeIf { !it.isNaN() }?.toFloat() ?: 0f
        }
        val ramValue = when (tab) {
            1 -> current.ramHistory.lastOrNull() ?: 0f
            else -> current.rows.sumOf { it.rss }.toFloat() / (1024f * 1024f)
        }

        val navItems = listOf(
            YHostedNavItem("9", tr("Overview", "概览"), "home"),
            YHostedNavItem("0", tr("Processes", "进程"), "apps"),
            YHostedNavItem("1", tr("System", "系统"), "settings"),
            YHostedNavItem("2", "GPU", "tune"),
            YHostedNavItem("3", tr("Network", "网络"), "network"),
            YHostedNavItem("4", tr("Settings", "设置"), "save"),
        )
        val sortLabels = if (zh()) listOf("内存", "CPU", "下载速率", "上传速率", "名称", "PID") else listOf("Memory", "CPU", "Download", "Upload", "Name", "PID")
        val kindCounts = listOf(
            current.rows.count { it.kind == 0 },
            current.rows.count { it.kind == 1 },
            current.rows.count { it.kind == 2 }
        )
        val gpuNow = current.gpuHistory.lastOrNull() ?: 0f
        val gpuPeak = current.gpuHistory.maxOrNull() ?: 0f
        val trafficNow = current.networkHistory.lastOrNull() ?: 0L
        val trafficPeak = current.networkHistory.maxOrNull() ?: 0L
        val cpuNow = current.cpuHistory.lastOrNull() ?: 0f
        val ramNow = current.ramHistory.lastOrNull() ?: 0f

        YHostedNavigationShell(navItems, tab.toString(), onSelect = { selected ->
            tab = selected.id.toInt()
            refresh()
        }) {
            when (tab) {
                9 -> YPage {
                    val rootState = services.permissions().root()
                    val rootStateText = when (rootState) {
                        "authorized" -> tr("Authorized", "已授权")
                        "denied" -> tr("Denied", "未授权")
                        "unknown" -> tr("Not checked", "未检测")
                        else -> rootState
                    }
                    val rootAuthorized = rootState == "authorized"
                    val frameworkFailed = current.framework.contains("not authorized", true) || current.framework.contains("未授权") || current.framework.contains("unavailable", true)
                    val overall = when {
                        !rootAuthorized -> PluginStatusState.NEEDS_SETUP
                        current.rows.isEmpty() -> PluginStatusState.READY
                        else -> PluginStatusState.VERIFIED
                    }
                    val summary = when (overall) {
                        PluginStatusState.NEEDS_SETUP -> tr("Root authorization is required for process sampling", "进程采样需要 Root 授权")
                        PluginStatusState.VERIFIED -> tr("Sampling is active · ${current.rows.size} process(es) observed", "采样运行中 · 已观察 ${current.rows.size} 个进程")
                        else -> tr("Sampling is configured; waiting for the first sample", "采样已配置，等待首次采样")
                    }
                    PluginStatusOverview(
                        model = PluginStatusModel(
                            title = tr("Runtime status", "运行状态"),
                            summary = summary,
                            state = overall,
                            stateDetail = tr(
                                "${current.rows.size} process(es) · CPU ${formatPercent(cpuValue)} · RAM ${ramValue.toInt()} MiB · Root $rootStateText",
                                "${current.rows.size} 个进程 · CPU ${formatPercent(cpuValue)} · 内存 ${ramValue.toInt()} MiB · Root $rootStateText"
                            ),
                            features = listOf(
                                PluginFeatureStatus(
                                    "process",
                                    tr("Process sampling", "进程采样"),
                                    when {
                                        !rootAuthorized -> PluginStatusState.NEEDS_SETUP
                                        current.rows.isNotEmpty() -> PluginStatusState.VERIFIED
                                        else -> PluginStatusState.READY
                                    },
                                    when {
                                        !rootAuthorized -> tr("Requires Root authorization in YPlugs", "需在 YPlugs 授权 Root")
                                        current.rows.isNotEmpty() -> tr("${current.rows.size} process(es) sampled", "已采样 ${current.rows.size} 个进程")
                                        else -> tr("Waiting for the first process sample", "等待首次进程采样")
                                    }
                                ),
                                PluginFeatureStatus(
                                    "framework",
                                    tr("LSPosed framework", "LSPosed 框架"),
                                    when {
                                        frameworkFailed -> PluginStatusState.NEEDS_SETUP
                                        current.framework.isNotBlank() -> PluginStatusState.READY
                                        else -> PluginStatusState.UNKNOWN
                                    },
                                    current.framework.ifBlank { tr("Not detected yet", "尚未检测") }
                                ),
                                PluginFeatureStatus(
                                    "sampling",
                                    tr("Automatic sampling", "自动采样"),
                                    if (!auto) PluginStatusState.OFF else if (resumed) PluginStatusState.READY else PluginStatusState.PARTIAL,
                                    when {
                                        !auto -> tr("Automatic sampling is disabled", "自动采样已关闭")
                                        resumed -> tr("Every ${interval / 1000}s while resumed", "前台时每 ${interval / 1000} 秒采样")
                                        else -> tr("Paused while the host is in background", "宿主退到后台时暂停")
                                    }
                                ),
                                PluginFeatureStatus(
                                    "telemetry",
                                    tr("System telemetry", "系统遥测"),
                                    if (current.cpuHistory.isEmpty() && current.ramHistory.isEmpty()) PluginStatusState.UNKNOWN else PluginStatusState.LOCAL,
                                    tr(
                                        "CPU ${formatPercent(cpuNow)} · RAM ${formatPercent(ramNow)} · GPU ${formatPercent(gpuNow)} · ${current.cpuHistory.size} sample(s)",
                                        "CPU ${formatPercent(cpuNow)} · 内存 ${formatPercent(ramNow)} · GPU ${formatPercent(gpuNow)} · ${current.cpuHistory.size} 个采样点"
                                    )
                                )
                            ),
                            groups = listOf(
                                PluginStatusGroup(
                                    "sampling",
                                    tr("Sampling status", "采样状态"),
                                    tr("${current.rows.size} process(es) · ${current.cpuHistory.size} sample(s)", "${current.rows.size} 个进程 · ${current.cpuHistory.size} 个采样点"),
                                    listOf(
                                        PluginStatusRow(tr("Processes", "进程"), current.rows.size.toString(), tr("${visible.size} visible with current filters", "当前筛选可见 ${visible.size} 个"), YHostedTone.ACCENT),
                                        PluginStatusRow(tr("Process kinds", "进程分类"), "${kindCounts[0]} · ${kindCounts[1]} · ${kindCounts[2]}", tr("User · System · Linux", "用户 · 系统 · Linux"), YHostedTone.INFO),
                                        PluginStatusRow(tr("Pinned", "已置顶"), pinned.size.toString(), pinned.take(6).joinToString(", ").ifBlank { tr("none", "无") }, if (pinned.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.ACCENT),
                                        PluginStatusRow(tr("CPU average", "CPU 均值"), formatPercent(cpuValue), tr("Current process sample", "当前进程采样"), YHostedTone.INFO),
                                        PluginStatusRow(tr("Process RSS", "进程内存"), "${ramValue.toInt()} MiB", tr("Sum of sampled processes", "已采样进程内存合计"), YHostedTone.INFO),
                                        PluginStatusRow(tr("Framework", "框架"), current.framework.ifBlank { "—" }, tr("LSPosed detection result", "LSPosed 检测结果"), if (frameworkFailed) YHostedTone.WARNING else if (current.framework.isNotBlank()) YHostedTone.SUCCESS else YHostedTone.NEUTRAL),
                                        PluginStatusRow(tr("Sampling busy", "采样忙碌"), if (current.busy) tr("Yes", "是") else tr("No", "否"), tr("Worker sampling state", "采样工作线程状态"), if (current.busy) YHostedTone.WARNING else YHostedTone.NEUTRAL),
                                        PluginStatusRow(tr("Recent status", "最近状态"), current.status.lineSequence().firstOrNull().orEmpty().ifBlank { "—" }, current.status.lineSequence().drop(1).take(2).joinToString(" · "), if (current.status.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO)
                                    )
                                ),
                                PluginStatusGroup(
                                    "telemetry",
                                    tr("System telemetry", "系统遥测"),
                                    tr("CPU ${formatPercent(cpuNow)} · RAM ${formatPercent(ramNow)} · GPU ${formatPercent(gpuNow)}", "CPU ${formatPercent(cpuNow)} · 内存 ${formatPercent(ramNow)} · GPU ${formatPercent(gpuNow)}"),
                                    listOf(
                                        PluginStatusRow("CPU", formatPercent(cpuNow), tr("Latest system sample", "最近系统采样"), YHostedTone.ACCENT),
                                        PluginStatusRow("RAM", formatPercent(ramNow), tr("Memory usage", "内存占用"), YHostedTone.INFO),
                                        PluginStatusRow("SWAP", formatPercent(current.swapHistory.lastOrNull()), tr("Swap usage", "交换分区占用"), YHostedTone.WARNING),
                                        PluginStatusRow("GPU", formatPercent(gpuNow), tr("Latest GPU sample", "最近 GPU 采样"), YHostedTone.ACCENT),
                                        PluginStatusRow(tr("Network", "网络"), speed(trafficNow), tr("Peak ${speed(trafficPeak)}", "峰值 ${speed(trafficPeak)}"), YHostedTone.INFO),
                                        PluginStatusRow(tr("Automatic sampling", "自动采样"), if (auto) tr("Enabled", "已开启") else tr("Disabled", "已关闭"), tr("Interval ${interval / 1000}s · resumed $resumed", "间隔 ${interval / 1000} 秒 · 前台 $resumed"), if (auto) YHostedTone.SUCCESS else YHostedTone.NEUTRAL),
                                        PluginStatusRow(tr("History samples", "历史采样点"), current.cpuHistory.size.toString(), tr("CPU / RAM / SWAP / GPU / network history", "CPU / 内存 / 交换 / GPU / 网络历史"), if (current.cpuHistory.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                        PluginStatusRow("Root", rootStateText, tr("Supplied by the YPlugs host", "由 YPlugs 宿主提供"), if (rootAuthorized) YHostedTone.SUCCESS else YHostedTone.WARNING)
                                    )
                                )
                            ),
                            metrics = listOf(
                                PluginStatusMetric(tr("Processes", "进程"), current.rows.size.toString(), tr("${visible.size} visible", "当前筛选可见 ${visible.size}"), YHostedTone.ACCENT),
                                PluginStatusMetric("CPU", formatPercent(cpuNow), tr("${current.cpuHistory.size} samples", "${current.cpuHistory.size} 个采样点"), YHostedTone.INFO),
                                PluginStatusMetric("RAM", formatPercent(ramNow), tr("${current.ramHistory.size} samples", "${current.ramHistory.size} 个采样点"), YHostedTone.INFO),
                                PluginStatusMetric("SWAP", formatPercent(current.swapHistory.lastOrNull()), tr("${current.swapHistory.size} samples", "${current.swapHistory.size} 个采样点"), YHostedTone.WARNING),
                                PluginStatusMetric("GPU", formatPercent(gpuNow), tr("peak ${formatPercent(gpuPeak)}", "峰值 ${formatPercent(gpuPeak)}"), YHostedTone.ACCENT),
                                PluginStatusMetric(tr("Network", "网络"), speed(trafficNow), tr("peak ${speed(trafficPeak)}", "峰值 ${speed(trafficPeak)}"), YHostedTone.INFO),
                                PluginStatusMetric(tr("Pinned", "已置顶"), pinned.size.toString(), pinned.take(4).joinToString(", ").ifBlank { tr("none", "无") }, YHostedTone.NEUTRAL),
                                PluginStatusMetric(tr("Framework", "框架"), current.framework.ifBlank { "—" }, tr("LSPosed detection", "LSPosed 检测"), if (frameworkFailed) YHostedTone.WARNING else if (current.framework.isNotBlank()) YHostedTone.SUCCESS else YHostedTone.NEUTRAL)
                            ),
                        ),
                        zh = zh(),
                        pluginId = "ytaskmanager",
                        onRefresh = { refresh() }
                    )
                }
                0 -> Column(Modifier.fillMaxSize()) {
                    if (current.status.isNotBlank()) {
                        YHostedBanner(text = current.status, tone = YHostedTone.INFO, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                    }
                    YHostedSwitchRow(tr("Confirm before kill", "结束前确认"), confirmKill, { confirmKill = it; patch(mapOf("confirmKill" to it)) })
                    YHostedSwitchRow(tr("Descending order", "降序排列"), sortDesc, { sortDesc = it; patch(mapOf("sortDesc" to it)) })
                    YHostedActionRow(tr("Refresh now", "立即刷新"), icon = "refresh", enabled = !current.busy, onClick = { refresh() })
                    YHostedSearchBar(
                        query = query,
                        onQueryChange = { query = it },
                        chips = listOf(
                            YHostedFilterChip("all", tr("All", "全部"), showUser && showSystem && showLinux, current.rows.size),
                            YHostedFilterChip("user", tr("User", "用户"), showUser && !showSystem && !showLinux, kindCounts[0]),
                            YHostedFilterChip("system", tr("System", "系统"), !showUser && showSystem && !showLinux, kindCounts[1]),
                            YHostedFilterChip("linux", "Linux", !showUser && !showSystem && showLinux, kindCounts[2])
                        ),
                        onFilter = { id ->
                            showUser = id == "all" || id == "user"
                            showSystem = id == "all" || id == "system"
                            showLinux = id == "all" || id == "linux"
                        },
                        sortOptions = sortLabels,
                        onSort = { label ->
                            val index = sortLabels.indexOf(label).coerceAtLeast(0)
                            sort = sortModes[index]
                            patch(mapOf("sort" to sort))
                        },
                        selectedSort = sortLabels.getOrNull(sortModes.indexOf(sort))
                    )
                    if (visible.isEmpty()) {
                        YHostedEmptyState(
                            title = tr("No matching processes", "没有匹配的进程"),
                            summary = tr("Adjust filters or refresh sampling", "调整筛选条件或刷新采样"),
                            modifier = Modifier.padding(16.dp)
                        )
                    } else {
                        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                            lazyItems(visible.take(300), key = { "${it.pid}-${it.name}" }) { row ->
                                val mark = if (row.name in pinned) "★ " else ""
                                val title = if (row.display != row.name) "${row.display} (${row.name})" else row.name
                                val icon = row.pkg?.let { current.icons[it] }
                                ComposeRow(
                                    modifier = Modifier.fillMaxWidth().clickable { actionRow = row }
                                        .padding(horizontal = 16.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier.size(42.dp).clip(RoundedCornerShape(10.dp)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (icon != null) {
                                            Image(
                                                bitmap = icon.asImageBitmap(),
                                                contentDescription = row.display,
                                                modifier = Modifier.size(42.dp).clip(RoundedCornerShape(10.dp))
                                            )
                                        } else {
                                            Text(
                                                text = if (row.kind == 0) "A" else if (row.kind == 1) "S" else "L",
                                                style = MaterialTheme.typography.titleMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                        ComposeRow(verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                text = mark + title,
                                                style = MaterialTheme.typography.bodyLarge,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            if (row.foreground) {
                                                Spacer(Modifier.size(6.dp))
                                                Text(
                                                    text = tr("FG", "前台"),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.primary
                                                )
                                            }
                                        }
                                        Text(
                                            text = "PID ${row.pid} · ${row.threads} ${tr("threads", "线程")} · ${row.rss / 1024} MiB · ${kindText(row.kind)}" +
                                                if (row.elapsedSec > 0) " · ${formatElapsed(row.elapsedSec)}" else "",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1
                                        )
                                        if (row.netSampled) {
                                            Text(
                                                text = "↓${speed(row.rx ?: 0L)}  ↑${speed(row.tx ?: 0L)}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        Text(
                                            text = formatPercent(row.cpu),
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.SemiBold,
                                            color = when {
                                                (row.cpu ?: 0f) >= 50f -> MaterialTheme.colorScheme.error
                                                (row.cpu ?: 0f) >= 15f -> MaterialTheme.colorScheme.tertiary
                                                else -> MaterialTheme.colorScheme.onSurface
                                            }
                                        )
                                        Text(
                                            text = row.stat.ifBlank { "—" },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                1 -> YPage {
                    if (current.status.isNotBlank()) YHostedBanner(text = current.status, tone = YHostedTone.INFO)
                    YSection(tr("System overview", "系统概览")) {
                        YHostedGauge(value = cpuNow, max = 100f, label = tr("CPU usage", "CPU 使用率"), unit = "%")
                        YHostedLineChart(listOf(
                            YHostedChartSeries("CPU %", current.cpuHistory),
                            YHostedChartSeries("RAM %", current.ramHistory),
                            YHostedChartSeries("SWAP %", current.swapHistory)
                        ))
                    }
                    YSection(tr("System details", "系统信息")) {
                        if (current.systemLines.isEmpty()) YHostedEmptyState(title = tr("Waiting for sample", "等待采样"), summary = tr("Enable automatic sampling or refresh", "开启自动采样或点击刷新"))
                        else YHostedLogView(current.systemLines.joinToString("\n"))
                    }
                }
                2 -> YPage {
                    YSection("GPU") {
                        YHostedGauge(value = gpuNow, max = 100f, label = tr("GPU usage", "GPU 使用率"), unit = "%")
                        YHostedSparkline(values = current.gpuHistory, maxValue = 100f)
                        YHostedLineChart(listOf(YHostedChartSeries("GPU %", current.gpuHistory)))
                    }
                    YSection(tr("GPU details", "GPU 详情")) {
                        if (current.systemLines.isEmpty()) YHostedEmptyState(title = tr("Waiting for GPU sample", "等待 GPU 采样"), summary = tr("Refresh GPU telemetry", "点击刷新 GPU 遥测"))
                        else YHostedLogView(current.systemLines.joinToString("\n"))
                    }
                }
                3 -> YPage {
                    if (current.status.isNotBlank()) YHostedBanner(text = current.status, tone = YHostedTone.INFO)
                    YSection(tr("Network traffic", "网络流量")) {
                        YHostedLineChart(listOf(YHostedChartSeries(tr("Traffic B/s", "流量 B/s"), current.networkHistory.map { it.toFloat() })))
                        if (current.networkHistory.isNotEmpty()) {
                            YSummary(tr("Recent traffic distribution", "最近流量分布"))
                            YHostedBarChart(current.networkHistory.takeLast(24).map { it.toFloat() })
                        }
                    }
                    YSection(tr("App traffic (Root eBPF / qtaguid / device fallback)", "应用流量（Root eBPF / qtaguid / 设备回退）")) {
                        if (current.networkRows.isEmpty()) {
                            if (current.systemLines.isEmpty()) YHostedEmptyState(title = tr("Waiting for network sample", "等待网络采样"), summary = tr("Refresh network telemetry", "点击刷新网络遥测"))
                            else YHostedLogView(current.systemLines.joinToString("\n"))
                        } else {
                            current.networkRows.take(60).forEach { row ->
                                ComposeRow(
                                    modifier = Modifier.fillMaxWidth().clickable { netDetail = row }
                                        .padding(horizontal = 4.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = row.label + if (row.system) " · ${tr("system", "系统")}" else "",
                                            style = MaterialTheme.typography.bodyLarge,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Text(
                                            text = "UID ${row.uid}" + if (row.packages.isNotBlank()) " · ${row.packages}" else "",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2
                                        )
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        Text("↓ ${speed(row.rx)}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                        Text("↑ ${speed(row.tx)}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.tertiary)
                                    }
                                }
                            }
                        }
                    }
                }
                4 -> YPage {
                    if (current.status.isNotBlank()) YHostedBanner(text = current.status, tone = YHostedTone.INFO)
                    YSection(tr("Sampling defaults", "采样默认值")) {
                        YHostedSwitchRow(tr("Automatic sampling", "自动采样"), auto, { auto = it; refresh() })
                        YHostedChoiceRow(
                            tr("Interval", "采样间隔"),
                            if (zh()) listOf("1 秒", "2 秒", "5 秒", "10 秒") else listOf("1s", "2s", "5s", "10s"),
                            intervalValues.indexOf(interval).coerceAtLeast(0),
                            onSelect = { index ->
                                interval = intervalValues[index]
                                patch(mapOf("interval" to interval))
                            }
                        )
                        YSummary(tr("Process filters, sort direction and refresh are available on the Processes tab.", "进程筛选、排序方向与刷新操作位于“进程”页。"))
                    }
                    YSection(tr("Defaults & maintenance", "默认与维护")) {
                        YHostedActionRow(tr("Restore default settings", "恢复默认设置"), icon = "restore", tone = YHostedTone.WARNING, onClick = { confirmRestoreDefaults = true })
                    }
                }
                else -> Unit

            }
        }

        current.detailTitle?.let { title ->
            val allText = current.detailText
            YHostedBottomSheet(
                title = title,
                onDismiss = { state.update { it.copy(detailTitle = null, detailText = "", detailFields = null) } },
                actions = listOf(YHostedAction(tr("Copy all", "复制全部"), "copy", onClick = Runnable {
                    worker.submit { copyText(title, allText); null }
                }))
            ) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    current.detailFields.orEmpty().forEach { field ->
                        Column(
                            modifier = Modifier.fillMaxWidth().clickable {
                                worker.submit { copyText(field.label, field.value); null }
                            }.padding(vertical = 6.dp)
                        ) {
                            Text(
                                text = field.label,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = field.value,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                    if (current.detailText.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "/proc",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = current.detailText.take(2600),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
        netDetail?.let { row ->
            YHostedBottomSheet(title = row.label, onDismiss = { netDetail = null }) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    listOf(
                        tr("Label", "名称") to row.label,
                        "UID" to row.uid.toString(),
                        tr("Packages sharing UID", "共享 UID 的包") to row.packages.ifBlank { "—" },
                        tr("Category", "类别") to if (row.system) tr("system", "系统") else tr("user app", "用户应用"),
                        tr("Download rate", "下载速率") to speed(row.rx),
                        tr("Upload rate", "上传速率") to speed(row.tx)
                    ).forEach { (label, value) ->
                        Column(
                            modifier = Modifier.fillMaxWidth().clickable {
                                worker.submit { copyText(label, value); null }
                            }.padding(vertical = 6.dp)
                        ) {
                            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                        }
                    }
                }
            }
        }
        actionRow?.let { row ->
            val pkg = row.pkg
            val eligible = rootReady() && pkg != null && pkg != context.packageName && CommonRootCommand.validPackage(pkg) && row.kind == 0
            val actions = ArrayList<YHostedAction>()
            actions.add(YHostedAction(tr("Process details", "进程详情"), "info", onClick = Runnable {
                actionRow = null
                worker.submit {
                    val fields = detailFields(row)
                    val raw = rawProc(row)
                    state.update { it.copy(detailTitle = row.display, detailFields = fields, detailText = raw) }
                    null
                }
            }))
            actions.add(YHostedAction(tr("Copy details", "复制详情"), "copy", onClick = Runnable {
                actionRow = null
                worker.submit { copyText(row.display, detailText(row)); null }
            }))
            actions.add(YHostedAction(tr("Copy package", "复制包名"), "copy", enabled = !pkg.isNullOrBlank(), onClick = Runnable {
                actionRow = null
                worker.submit { copyText("package", pkg ?: ""); null }
            }))
            actions.add(YHostedAction(tr("Copy PID", "复制 PID"), "copy", onClick = Runnable {
                actionRow = null
                worker.submit { copyText("PID", row.pid.toString()); null }
            }))
            actions.add(YHostedAction(tr("Copy UID", "复制 UID"), "copy", onClick = Runnable {
                actionRow = null
                worker.submit { copyText("UID", row.uid); null }
            }))
            actions.add(YHostedAction(tr("Copy process name", "复制进程名"), "copy", onClick = Runnable {
                actionRow = null
                worker.submit { copyText("process", row.name); null }
            }))
            actions.add(YHostedAction(tr("Copy command line", "复制命令行"), "copy", enabled = row.cmdline.isNotBlank(), onClick = Runnable {
                actionRow = null
                worker.submit { copyText("command", row.cmdline); null }
            }))
            actions.add(YHostedAction(tr("Kill -9 (PID)", "结束进程 (kill -9)"), "close", YHostedTone.DANGER, onClick = Runnable {
                actionRow = null
                if (!rootReady()) state.update { it.copy(status = tr("Authorize Root in YPlugs first", "请先在 YPlugs 授权 Root")) }
                else if (confirmKill) confirmKillRow = row else doKill(row)
            }))
            if (row.ppid > 1) actions.add(YHostedAction(tr("Show parent process", "查看父进程"), "search", onClick = Runnable {
                actionRow = null
                query = row.ppid.toString()
            }))
            actions.add(YHostedAction(if (row.name in pinned) tr("Unpin", "取消置顶") else tr("Pin to top", "置顶"), "star", onClick = Runnable {
                actionRow = null
                pinned = togglePin(row.name, pinned)
            }))
            if (pkg != null) {
                if (row.kind == 0) actions.add(YHostedAction(tr("Launch app", "启动应用"), "open", onClick = Runnable { actionRow = null; launchApp(context, pkg) }))
                actions.add(YHostedAction(tr("App info", "应用信息"), "info", onClick = Runnable { actionRow = null; openAppInfo(context, pkg) }))
                actions.add(YHostedAction(tr("Notification settings", "通知设置"), "settings", onClick = Runnable { actionRow = null; openAppNotificationSettings(context, pkg) }))
            }
            if (eligible && pkg != null) actions.add(YHostedAction(tr("Force stop app", "强制停止应用"), "close", YHostedTone.DANGER, onClick = Runnable {
                actionRow = null
                confirmStopRow = row to pkg
            }))
            YHostedActionSheet(row.display, actions, onDismiss = { actionRow = null })
        }
        if (confirmRestoreDefaults) {
            YHostedConfirmDialog(
                title = tr("Restore default settings?", "恢复默认设置？"),
                message = tr("This resets automatic sampling, interval, process filters, sort order and kill confirmation.", "将重置自动采样、采样间隔、进程筛选、排序方式与结束前确认。"),
                danger = true,
                onConfirm = {
                    confirmRestoreDefaults = false
                    auto = true
                    interval = 5000L
                    showUser = true
                    showSystem = true
                    showLinux = false
                    confirmKill = true
                    sort = "memory"
                    sortDesc = true
                    patch(mapOf(
                        "auto" to true, "interval" to 5000L, "showUser" to true, "showSystem" to true,
                        "showLinux" to false, "confirmKill" to true, "sort" to "memory", "sortDesc" to true
                    ))
                    refresh()
                },
                onDismiss = { confirmRestoreDefaults = false }
            )
        }
        confirmKillRow?.let { row ->
            YHostedConfirmDialog(
                title = row.display,
                message = tr("Send SIGKILL to PID ${row.pid}?", "向 PID ${row.pid} 发送 SIGKILL？"),
                onConfirm = { confirmKillRow = null; doKill(row) },
                onDismiss = { confirmKillRow = null },
                danger = true
            )
        }
        confirmStopRow?.let { (row, pkg) ->
            YHostedConfirmDialog(
                title = row.display,
                message = tr("Force stop this app for the current Android user?", "确认强制停止当前 Android 用户的此应用？"),
                onConfirm = { confirmStopRow = null; forceStop(row, pkg) },
                onDismiss = { confirmStopRow = null },
                danger = true
            )
        }
    }
}
