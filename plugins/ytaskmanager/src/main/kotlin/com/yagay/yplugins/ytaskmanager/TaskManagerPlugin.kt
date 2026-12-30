package com.yagay.yplugins.ytaskmanager

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.widget.*
import androidx.core.widget.doAfterTextChanged
import com.yagay.common.YHostedViews
import com.yagay.common.hosted.YHostedChartSeries
import com.yagay.common.sdk.YCommon
import com.yagay.common.sdk.concurrent.YTaskScope
import com.yagay.common.sdk.config.YConfigStore
import com.yagay.common.sdk.plugin.hosted.YHostedPlugin
import com.yagay.common.sdk.plugin.hosted.YHostedPluginAccess
import com.yagay.common.services.hosted.YHostedServices
import com.yagay.common.services.device.YDeviceTelemetry
import com.yagay.hook.CommonRootCommand
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Hosted process list, system/GPU/network telemetry and interval CPU accounting; privileged execution uses Common. */
class TaskManagerPlugin : YHostedPlugin {
    private data class Row(
        val pid: Int, val ppid: Int, val uid: String, val rss: Long, val name: String,
        val cpu: Float? = null, val pkg: String? = null, val label: String? = null, val kind: Int = 2
    ) {
        val display: String get() = label?.takeIf { it.isNotBlank() } ?: pkg?.takeIf { it.isNotBlank() } ?: name
        val kindLabel: String get() = when (kind) { 0 -> "user"; 1 -> "system"; else -> "linux" }
    }

    private lateinit var common: YCommon
    private lateinit var services: YHostedServices
    private lateinit var config: YConfigStore
    private lateinit var worker: YTaskScope
    private lateinit var application: Context
    private val active = AtomicBoolean()
    private val cpu = ProcessCpuEstimator()
    private lateinit var telemetry: YDeviceTelemetry
    private val cpuHistory = ArrayList<Float>()
    private val ramHistory = ArrayList<Float>()
    private val swapHistory = ArrayList<Float>()
    private val gpuHistory = ArrayList<Float>()
    private val networkHistory = ArrayList<Long>()

    override fun start(application: Context, common: YCommon, access: YHostedPluginAccess): AutoCloseable {
        this.application = application
        this.common = common
        services = YHostedServices.forPlugin(common, access)
        config = services.config("ytaskmanager", mapOf(
            "sort" to "memory", "page" to 0, "auto" to true, "pinned" to "",
            "interval" to 5000, "showUser" to true, "showSystem" to true, "showLinux" to false,
            "confirmKill" to true, "sortDesc" to true
        ))
        telemetry = YDeviceTelemetry(application, services)
        worker = YTaskScope("ytaskmanager", 1, 2)
        active.set(true)
        return AutoCloseable { active.set(false); worker.close() }
    }

    private fun rootReady() = services.permissions().root() == "authorized"

    private fun classify(row: Row): Row {
        val pkg = row.name.substringBefore(':')
        if (!pkg.contains('.')) return row.copy(kind = 2)
        return try {
            val info = application.packageManager.getApplicationInfo(pkg, 0)
            val system = info.flags and ApplicationInfo.FLAG_SYSTEM != 0
            val label = application.packageManager.getApplicationLabel(info).toString()
            row.copy(pkg = pkg, label = label, kind = if (system) 1 else 0)
        } catch (_: Exception) {
            row.copy(kind = 2)
        }
    }

    private fun processes(): List<Row> {
        if (!rootReady()) return emptyList()
        val list = services.runRoot("ps -A -o PID,PPID,UID,RSS,NAME", 6, 512 * 1024, false)
        if (!list.ok()) error("process listing unavailable: ${list.status()}")
        if (list.truncated()) common.log(5, "ytaskmanager.ps_truncated", null)
        val rows = list.output().lineSequence().drop(1).mapNotNull { line ->
            val f = line.trim().split(Regex("\\s+"), limit = 5)
            if (f.size != 5) return@mapNotNull null
            val pid = f[0].toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            Row(pid, f[1].toIntOrNull() ?: 0, f[2], f[3].toLongOrNull() ?: 0L, f[4])
        }.take(3000).toList()
        // Preserve the original PID-reuse-aware interval estimator; only sample a bounded set.
        val pids = rows.sortedByDescending { it.rss }.take(200).map { it.pid }
        if (pids.isEmpty()) return rows
        val script = "getconf CLK_TCK 2>/dev/null || echo 100; for p in " +
            pids.joinToString(" ") + "; do cat /proc/\$p/stat 2>/dev/null; done"
        val result = services.runRoot(script, 8, 256 * 1024, false)
        if (!result.ok()) return rows
        val lines = result.output().lineSequence().toList()
        val hz = lines.firstOrNull()?.trim()?.toLongOrNull()?.takeIf { it > 0 } ?: 100L
        val ticks = lines.drop(1).mapNotNull { line ->
            val pid = line.substringBefore(' ').toIntOrNull() ?: return@mapNotNull null
            val f = line.substringAfterLast(')').trim().split(Regex("\\s+"))
            if (f.size < 20) return@mapNotNull null
            val user = f[11].toLongOrNull() ?: return@mapNotNull null
            val system = f[12].toLongOrNull() ?: return@mapNotNull null
            val start = f[19].toLongOrNull() ?: return@mapNotNull null
            pid to ProcessCpuEstimator.Ticks(start, user + system)
        }.toMap()
        val measured = cpu.sample(ticks, SystemClock.elapsedRealtime(), hz)
        return rows.map { classify(it.copy(cpu = measured[it.pid])) }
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

    override fun createPage(context: Context): View {
        val zh = context.resources.configuration.locales[0].language == "zh"
        fun tr(en: String, cn: String) = if (zh) cn else en
        val ui = YHostedViews(context)
        val page = ui.page()
        val status = ui.summary("")
        val refresh = ui.button(tr("Refresh", "刷新"), Runnable {})
        val mode = ui.choices(listOf(tr("Processes", "进程"), tr("System", "系统"), "GPU", tr("Network", "网络")))
        mode.setSelection(config.snapshot().values().integer("page", 0).coerceIn(0, 3))
        val auto = ui.switchControl(tr("Automatic sampling", "自动采样"), config.snapshot().values().flag("auto", true))
        val intervalValues = listOf(1000L, 2000L, 5000L, 10000L)
        val intervalPicker = ui.choices(if (zh) listOf("采样间隔：1 秒", "采样间隔：2 秒", "采样间隔：5 秒", "采样间隔：10 秒")
            else listOf("Interval: 1s", "Interval: 2s", "Interval: 5s", "Interval: 10s"))
        intervalPicker.setSelection(intervalValues.indexOf(config.snapshot().values().longValue("interval", 5000L)).coerceAtLeast(0))
        val filter = ui.search(tr("Filter process name, app or PID", "筛选进程名称、应用或 PID"))
        val showUser = ui.switchControl(tr("User apps", "用户应用"), config.snapshot().values().flag("showUser", true))
        val showSystem = ui.switchControl(tr("System apps", "系统应用"), config.snapshot().values().flag("showSystem", true))
        val showLinux = ui.switchControl(tr("Linux processes", "Linux 进程"), config.snapshot().values().flag("showLinux", false))
        val confirmKill = ui.switchControl(tr("Confirm before kill", "结束前确认"), config.snapshot().values().flag("confirmKill", true))
        val modes = listOf("memory", "cpu", "name", "pid")
        val labels = listOf(tr("Memory", "内存"), "CPU", tr("Name", "名称"), "PID")
        val sorter = ui.choices(labels)
        sorter.setSelection(modes.indexOf(config.snapshot().values().text("sort", "memory")).coerceAtLeast(0))
        val sortDesc = ui.switchControl(tr("Descending order", "降序排列"), config.snapshot().values().flag("sortDesc", true))
        val list = ui.list()
        val controls = ui.card(page)
        val charts = ui.card(page)
        val cpuGauge = ui.gauge(0f, 100f, tr("CPU", "CPU"), "%")
        val ramGauge = ui.gauge(0f, 100f, tr("RAM", "内存"), "%")
        val historyChart = ui.lineChart()
        charts.addView(cpuGauge); charts.addView(ramGauge); charts.addView(historyChart)
        val frameworkStatus = ui.summary(tr("LSPosed: not checked", "LSPosed：未检测"))
        controls.addView(mode); controls.addView(status); controls.addView(frameworkStatus); controls.addView(refresh); controls.addView(auto)
        controls.addView(intervalPicker); controls.addView(filter)
        controls.addView(showUser); controls.addView(showSystem); controls.addView(showLinux)
        controls.addView(sorter); controls.addView(sortDesc); controls.addView(confirmKill)
        ui.body(page, list)
        var rows = emptyList<Row>()
        var visible = emptyList<Row>()
        var pollInterval = intervalValues[intervalPicker.selectedItemPosition.coerceIn(0, intervalValues.lastIndex)]

        fun pinnedNames(): Set<String> = config.snapshot().values().text("pinned", "")
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

        fun render() {
            if (!active.get() || mode.selectedItemPosition != 0) return
            val query = filter.text.toString().trim()
            val filtered = rows.filter { row ->
                if (!query.isEmpty() && !(row.name.contains(query, true) || row.display.contains(query, true)
                        || row.pid.toString().contains(query) || (row.pkg?.contains(query, true) == true))) return@filter false
                when (row.kind) {
                    0 -> showUser.isChecked
                    1 -> showSystem.isChecked
                    else -> showLinux.isChecked
                }
            }
            val descending = sortDesc.isChecked
            val sorted = when (sorter.selectedItemPosition) {
                1 -> filtered.sortedBy { it.cpu ?: -1f }
                2 -> filtered.sortedBy { it.display.lowercase(Locale.ROOT) }
                3 -> filtered.sortedBy { it.pid }
                else -> filtered.sortedBy { it.rss }
            }
            visible = if (descending) sorted.reversed() else sorted
            val pinned = pinnedNames()
            if (pinned.isNotEmpty()) visible = visible.sortedBy { if (it.name in pinned) 0 else 1 }
            ui.setRows(list, visible.map {
                val mark = if (it.name in pinned) "★ " else ""
                val title = if (it.display != it.name) "${it.display} (${it.name})" else it.name
                "$mark$title  [${it.kindLabel}]\nPID ${it.pid} · PPID ${it.ppid} · ${it.rss / 1024} MiB · CPU " +
                    (it.cpu?.let { value -> String.format(Locale.ROOT, "%.1f%%", value) } ?: "—")
            })
        }

        fun patch(values: Map<String, Any>, after: () -> Unit = {}) {
            try {
                worker.submit {
                    try {
                        val old = config.refresh()
                        config.patch(old.revision(), values)
                        page.post { if (active.get()) after() }
                    } catch (_: Exception) { }
                    null
                }
            } catch (_: RuntimeException) { }
        }

        fun togglePin(row: Row) {
            val current = pinnedNames().toMutableSet()
            if (!current.add(row.name)) current.remove(row.name)
            val joined = current.take(64).joinToString(",")
            patch(mapOf("pinned" to joined)) { render() }
        }

        fun copyText(label: String, text: String) {
            try {
                if (services.device().writeClipboard(label, text)) {
                    status.text = tr("Copied to clipboard", "已复制到剪贴板")
                } else {
                    status.text = tr("Grant clipboard access in YPlugs", "请在 YPlugs 授权剪贴板")
                }
            } catch (_: Exception) {
                status.text = tr("Grant clipboard access in YPlugs", "请在 YPlugs 授权剪贴板")
            }
        }

        fun launchApp(pkg: String) {
            try {
                val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            } catch (_: Exception) {
                status.text = tr("Cannot launch app", "无法启动应用")
            }
        }

        fun openAppInfo(pkg: String) {
            try {
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null))
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            } catch (_: Exception) {
                status.text = tr("Cannot open app info", "无法打开应用信息")
            }
        }

        fun openAppNotificationSettings(pkg: String) {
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
                } catch (_: Exception) { status.text = tr("Cannot open notification settings", "无法打开通知设置") }
            }
        }

        fun detectLsposed(): String {
            if (!rootReady()) return tr("LSPosed: root not authorized", "LSPosed：未授权 Root")
            return try {
                val result = services.runRoot(
                    "for d in /data/adb/lspd /data/adb/modules/*lsposed* /data/adb/modules/*LSPosed*; do [ -e \"\$d\" ] && echo \"found:\$d\"; done; " +
                        "ls -ld /data/adb/lspd 2>/dev/null; getprop ro.build.version.sdk 2>/dev/null", 6, 8192, false)
                if (!result.ok()) return tr("LSPosed: probe failed", "LSPosed：检测失败")
                val text = result.output()
                when {
                    text.contains("/data/adb/lspd") || text.contains("lsposed", true) -> tr("LSPosed: detected", "LSPosed：已检测到") + "\n" + text.lineSequence().take(4).joinToString(" | ")
                    else -> tr("LSPosed: not detected", "LSPosed：未检测到")
                }
            } catch (_: Exception) { tr("LSPosed: probe failed", "LSPosed：检测失败") }
        }

        fun detailText(row: Row): String {
            val out = StringBuilder()
            out.append("PID ${row.pid} · PPID ${row.ppid} · UID ${row.uid} · RSS ${row.rss / 1024} MiB\n")
            out.append("Name ${row.name} · Kind ${row.kindLabel}")
            if (row.pkg != null) out.append(" · Package ${row.pkg} (${row.label ?: "—"})")
            out.append("\nCPU ").append(formatPercent(row.cpu)).append('\n')
            try {
                val result = services.runRoot(
                    "cat /proc/${row.pid}/status 2>/dev/null | head -n 45; echo ---; cat /proc/${row.pid}/cmdline 2>/dev/null | tr '\\0' ' '; echo; echo ---; " +
                        "awk '{print \"state=\"\$3\" ppid=\"\$4\" nice=\"\$19\" threads=\"\$20\" starttime=\"\$22\" vmsize=\"\$23}' /proc/${row.pid}/stat 2>/dev/null; " +
                        "echo ---; readlink /proc/${row.pid}/exe 2>/dev/null; echo; echo ---; ls -l /proc/${row.pid}/fd 2>/dev/null | wc -l; echo ---; " +
                        "cat /proc/${row.pid}/oom_score_adj 2>/dev/null; echo ---; cat /proc/${row.pid}/cgroup 2>/dev/null; echo ---; " +
                        "cat /proc/${row.ppid}/cmdline 2>/dev/null | tr '\\0' ' '; echo",
                    6, 48 * 1024, false)
                if (result.ok()) out.append(result.output()) else out.append("detail unavailable: ${result.status()}")
            } catch (e: Exception) {
                out.append("detail failed")
            }
            return out.toString().take(4000)
        }

        fun showProcessDetails(row: Row) {
            try {
                worker.submit {
                    val text = detailText(row)
                    page.post { if (active.get()) ui.dialog(row.display, text).setPositiveButton(android.R.string.ok, null).show() }
                    null
                }
            } catch (_: RuntimeException) { }
        }

        fun sampleDetails(index: Int): Pair<String, List<String>> = when (index) {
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

        fun updateCharts(selected: Int) {
            if (selected == 1) {
                val cpu = cpuHistory.lastOrNull() ?: 0f
                val ram = ramHistory.lastOrNull() ?: 0f
                cpuGauge.setMaximum(100f); cpuGauge.setValue(cpu, tr("CPU", "CPU"), "%")
                ramGauge.setMaximum(100f); ramGauge.setValue(ram, tr("RAM", "内存"), "%")
                historyChart.setSeries(listOf(
                    YHostedChartSeries(tr("CPU %", "CPU %"), cpuHistory.toList()),
                    YHostedChartSeries(tr("RAM %", "内存 %"), ramHistory.toList())
                ))
            } else if (selected == 2) {
                val gpu = gpuHistory.lastOrNull() ?: 0f
                cpuGauge.setMaximum(100f); cpuGauge.setValue(gpu, tr("GPU", "GPU"), "%")
                ramGauge.setValue(0f, tr("RAM", "内存"), "%")
                historyChart.setSeries(listOf(YHostedChartSeries(tr("GPU %", "GPU %"), gpuHistory.toList())))
            } else if (selected == 3) {
                val total = (networkHistory.lastOrNull() ?: 0L).toFloat()
                cpuGauge.setMaximum(100f); cpuGauge.setValue(0f, tr("Network", "网络"), "B/s")
                ramGauge.setValue(0f, tr("Total", "总计"), "B/s")
                historyChart.setSeries(listOf(YHostedChartSeries(tr("Traffic B/s", "流量 B/s"), networkHistory.map { it.toFloat() })))
            } else {
                val cpu = rows.mapNotNull { it.cpu }.average().takeIf { !it.isNaN() }?.toFloat() ?: 0f
                val ram = (rows.sumOf { it.rss }.toFloat() / (1024f * 1024f))
                cpuGauge.setMaximum(100f); cpuGauge.setValue(cpu, tr("CPU avg", "CPU 均值"), "%")
                ramGauge.setMaximum(1024f); ramGauge.setValue(ram.coerceAtMost(1024f), tr("Process RSS", "进程内存"), "MiB")
                historyChart.setSeries(listOf(
                    YHostedChartSeries(tr("CPU %", "CPU %"), cpuHistory.toList()),
                    YHostedChartSeries(tr("RAM %", "内存 %"), ramHistory.toList())
                ))
            }
        }

        fun collect() {
            if (!active.get() || !refresh.isEnabled) return
            refresh.isEnabled = false
            val sort = modes[sorter.selectedItemPosition.coerceIn(0, modes.lastIndex)]
            val selected = mode.selectedItemPosition.coerceIn(0, 3)
            val autoSample = auto.isChecked
            pollInterval = intervalValues[intervalPicker.selectedItemPosition.coerceIn(0, intervalValues.lastIndex)]
            filter.visibility = if (selected == 0) View.VISIBLE else View.GONE
            showUser.visibility = if (selected == 0) View.VISIBLE else View.GONE
            showSystem.visibility = if (selected == 0) View.VISIBLE else View.GONE
            showLinux.visibility = if (selected == 0) View.VISIBLE else View.GONE
            sorter.visibility = if (selected == 0) View.VISIBLE else View.GONE
            sortDesc.visibility = if (selected == 0) View.VISIBLE else View.GONE
            confirmKill.visibility = if (selected == 0) View.VISIBLE else View.GONE
            try {
                worker.submit {
                    try {
                        val old = config.refresh()
                        config.patch(old.revision(), mapOf(
                            "sort" to sort, "page" to selected, "auto" to autoSample,
                            "interval" to pollInterval, "showUser" to showUser.isChecked,
                            "showSystem" to showSystem.isChecked, "showLinux" to showLinux.isChecked,
                            "confirmKill" to confirmKill.isChecked, "sortDesc" to sortDesc.isChecked
                        ))
                        if (selected != 0) {
                            val data = sampleDetails(selected)
                            page.post {
                                if (active.get()) {
                                    refresh.isEnabled = true
                                    if (mode.selectedItemPosition == selected) {
                                        status.text = data.first
                                        ui.setRows(list, data.second)
                                        updateCharts(selected)
                                    } else collect()
                                }
                            }
                            return@submit null
                        }
                        val mem = ActivityManager.MemoryInfo()
                        context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(mem)
                        val memory = "${tr("RAM", "内存")}: ${(mem.totalMem - mem.availMem).coerceAtLeast(0) / 1048576} / ${mem.totalMem / 1048576} MiB"
                        val authorized = rootReady()
                        val result = processes()
                        val framework = detectLsposed()
                        page.post {
                            if (active.get()) {
                                refresh.isEnabled = true
                                if (mode.selectedItemPosition != selected) { collect(); return@post }
                                rows = result
                                frameworkStatus.text = framework
                                status.text = memory + "\n" + if (authorized)
                                    "${result.size} ${tr("processes", "个进程")} · ${result.count { it.kind == 0 }} ${tr("user", "用户")} · ${result.count { it.kind == 1 }} ${tr("system", "系统")} · ${result.count { it.kind == 2 }} Linux"
                                else tr("Authorize Root in YPlugs first", "请先在 YPlugs 授权 Root")
                                render()
                                updateCharts(selected)
                                refresh.isEnabled = true
                            }
                        }
                        common.log(4, "ytaskmanager.sample_complete", null)
                    } catch (e: Exception) {
                        common.log(5, "ytaskmanager.sample_failed", e)
                        page.post { if (active.get()) { status.text = tr("Sampling failed", "采样失败"); refresh.isEnabled = true } }
                    }
                    null
                }
            } catch (_: RuntimeException) { refresh.isEnabled = true }
        }

        fun doKill(row: Row) {
            if (!active.get() || !rootReady()) return
            runCatching {
                worker.submit {
                    val result = services.runRoot("kill -9 ${row.pid}", 6, 4096, false)
                    common.log(4, "ytaskmanager.kill_" + result.status().name.lowercase(Locale.ROOT), null)
                    page.post {
                        if (active.get()) {
                            status.text = if (result.ok()) tr("Killed PID ${row.pid}", "已结束 PID ${row.pid}")
                            else tr("Kill failed: ${result.status()}", "结束失败: ${result.status()}")
                            collect()
                        }
                    }
                    null
                }
            }
        }

        fun confirmKillRow(row: Row) {
            if (!rootReady()) { status.text = tr("Authorize Root in YPlugs first", "请先在 YPlugs 授权 Root"); return }
            if (!confirmKill.isChecked) { doKill(row); return }
            ui.dialog(row.display, tr("Send SIGKILL to PID ${row.pid}?", "向 PID ${row.pid} 发送 SIGKILL？"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ -> doKill(row) }
                .show()
        }

        fun confirmForceStop(row: Row, pkg: String) {
            ui.dialog(row.display, tr("Force stop this app for the current Android user?", "确认强制停止当前 Android 用户的此应用？"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    if (active.get() && rootReady()) runCatching {
                        worker.submit {
                            val result = services.stopPackage(pkg, setOf(pkg), true)
                            common.log(4, "ytaskmanager.force_stop_" + result.status().name, null)
                            page.post { if (active.get()) { status.text = result.status().name; collect() } }
                            null
                        }
                    }
                }.show()
        }

        refresh.setOnClickListener { collect() }
        filter.doAfterTextChanged { render() }
        showUser.setOnCheckedChangeListener { _, _ -> render() }
        showSystem.setOnCheckedChangeListener { _, _ -> render() }
        showLinux.setOnCheckedChangeListener { _, _ -> render() }
        sortDesc.setOnCheckedChangeListener { _, _ -> render() }
        sorter.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, pos: Int, id: Long) { render() }
        }
        mode.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, pos: Int, id: Long) { collect() }
        }
        auto.setOnCheckedChangeListener { _, _ -> collect() }
        intervalPicker.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, pos: Int, id: Long) {
                pollInterval = intervalValues[pos.coerceIn(0, intervalValues.lastIndex)]
                patch(mapOf("interval" to pollInterval))
            }
        }
        list.setOnItemClickListener { _, _, position, _ ->
            if (mode.selectedItemPosition != 0) return@setOnItemClickListener
            val row = visible.getOrNull(position) ?: return@setOnItemClickListener
            val pkg = row.pkg
            val eligible = rootReady() && pkg != null && pkg != context.packageName && CommonRootCommand.validPackage(pkg) && row.kind == 0
            val actions = ArrayList<Pair<String, () -> Unit>>()
            actions.add(tr("Process details", "进程详情") to { showProcessDetails(row) })
            actions.add(tr("Copy details", "复制详情") to {
                try { worker.submit { val text = detailText(row); page.post { copyText(row.display, text) }; null } }
                catch (_: RuntimeException) { }
            })
            actions.add(tr("Kill -9 (PID)", "结束进程 (kill -9)") to { confirmKillRow(row) })
            if (row.ppid > 1) actions.add(tr("Show parent process", "查看父进程") to { filter.setText(row.ppid.toString()); render() })
            actions.add((if (row.name in pinnedNames()) tr("Unpin", "取消置顶") else tr("Pin to top", "置顶")) to { togglePin(row) })
            if (pkg != null) {
                if (row.kind == 0) actions.add(tr("Launch app", "启动应用") to { launchApp(pkg) })
                actions.add(tr("App info", "应用信息") to { openAppInfo(pkg) })
                actions.add(tr("Notification settings", "通知设置") to { openAppNotificationSettings(pkg) })
            }
            if (eligible && pkg != null) actions.add(tr("Force stop app", "强制停止应用") to { confirmForceStop(row, pkg) })
            ui.dialog(row.display, "PID ${row.pid} · PPID ${row.ppid} · UID ${row.uid} · RSS ${row.rss / 1024} MiB · ${row.kindLabel}")
                .setNegativeButton(android.R.string.cancel, null)
                .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
                .show()
        }
        val poll = object : Runnable {
            override fun run() {
                if (!active.get() || !page.isAttachedToWindow) return
                if (auto.isChecked) collect()
                page.postDelayed(this, pollInterval)
            }
        }
        page.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { page.removeCallbacks(poll); page.post(poll) }
            override fun onViewDetachedFromWindow(v: View) { page.removeCallbacks(poll) }
        })
        page.post { collect() }
        return page
    }
}
