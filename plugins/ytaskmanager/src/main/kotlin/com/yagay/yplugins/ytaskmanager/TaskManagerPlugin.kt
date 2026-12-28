package com.yagay.yplugins.ytaskmanager

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.SystemClock
import android.view.View
import android.widget.*
import androidx.core.widget.doAfterTextChanged
import com.yagay.common.YHostedViews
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

/** Hosted process list and interval CPU accounting; all privileged execution uses Common. */
class TaskManagerPlugin : YHostedPlugin {
    private data class Row(val pid: Int, val ppid: Int, val uid: String, val rss: Long, val name: String, val cpu: Float? = null)
    private lateinit var common: YCommon
    private lateinit var services: YHostedServices
    private lateinit var config: YConfigStore
    private lateinit var worker: YTaskScope
    private val active = AtomicBoolean()
    private val cpu = ProcessCpuEstimator()
    private lateinit var telemetry: YDeviceTelemetry
    override fun start(application: Context, common: YCommon, access: YHostedPluginAccess): AutoCloseable {
        this.common = common
        services = YHostedServices.forPlugin(common, access)
        config = services.config("ytaskmanager", mapOf("sort" to "memory", "page" to 0, "auto" to true))
        telemetry = YDeviceTelemetry(application,services)
        worker = YTaskScope("ytaskmanager", 1, 2)
        active.set(true)
        return AutoCloseable { active.set(false); worker.close() }
    }
    private fun rootReady() = services.permissions().root() == "authorized"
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
        return rows.map { it.copy(cpu = measured[it.pid]) }
    }
    override fun createPage(context: Context): View {
        val zh = context.resources.configuration.locales[0].language == "zh"
        fun tr(en: String, cn: String) = if (zh) cn else en
        val ui=YHostedViews(context)
        val page=ui.page()
        val status=ui.summary("")
        val refresh=ui.button(tr("Refresh", "刷新"), Runnable {})
        val mode=ui.choices(listOf(tr("Processes","进程"),tr("System","系统"),"GPU",tr("Network","网络")))
        mode.setSelection(config.snapshot().values().integer("page",0).coerceIn(0,3))
        val auto=ui.switchControl(tr("Automatic sampling","自动采样"),config.snapshot().values().flag("auto",true))
        val filter=ui.search(tr("Filter process name or PID", "筛选进程名称或 PID"))
        val filterUserOnly = ui.switchControl(tr("User apps only", "仅用户应用"), false)
        val modes=listOf("memory","cpu","name","pid")
        val labels=listOf(tr("Memory","内存"),"CPU",tr("Name","名称"),"PID")
        val sorter=ui.choices(labels)
        sorter.setSelection(modes.indexOf(config.snapshot().values().snapshot()["sort"] as? String ?: "memory").coerceAtLeast(0))
        val list=ui.list()
        val controls=ui.card(page)
        controls.addView(mode); controls.addView(status); controls.addView(refresh); controls.addView(auto); controls.addView(filter); controls.addView(filterUserOnly); controls.addView(sorter)
        ui.body(page,list)
        var rows = emptyList<Row>()
        var visible = emptyList<Row>()
        fun render() {
            if (!active.get() || mode.selectedItemPosition!=0) return
            val query = filter.text.toString().trim()
            val userOnly = filterUserOnly.isChecked
            val filtered = rows.filter { row ->
                val matchQuery = row.name.contains(query, true) || row.pid.toString().contains(query)
                if (!matchQuery) return@filter false
                if (!userOnly) return@filter true
                val pkg = row.name.substringBefore(':')
                runCatching { context.packageManager.getApplicationInfo(pkg, 0).flags and ApplicationInfo.FLAG_SYSTEM == 0 }.getOrDefault(false)
            }
            visible = when (sorter.selectedItemPosition) {
                1 -> filtered.sortedByDescending { it.cpu ?: -1f }
                2 -> filtered.sortedBy { it.name.lowercase(Locale.ROOT) }
                3 -> filtered.sortedBy { it.pid }
                else -> filtered.sortedByDescending { it.rss }
            }
            ui.setRows(list, visible.map {
                "${it.name}\nPID ${it.pid} · ${it.rss / 1024} MiB · CPU " +
                    (it.cpu?.let { value -> String.format(Locale.ROOT, "%.1f%%", value) } ?: "—")
            })
        }
        fun formatPercent(v: Float?) = v?.let { String.format(Locale.ROOT,"%.1f%%",it) } ?: "—"
        fun frequency(v: Long?)=v?.let { "${it/1000000} MHz" } ?: "—"
        fun sampleDetails(index:Int): Pair<String,List<String>> = when(index){
            1 -> telemetry.system().let { v ->
                tr("System metrics","系统指标") to listOf(
                    "CPU ${formatPercent(v.cpuPercent)} · ${v.cpuCoreCount} ${tr("cores","核心")}",
                    "${tr("RAM","内存")} ${v.ramUsedBytes/1048576} / ${v.ramTotalBytes/1048576} MiB",
                    "${tr("Available","可用")} ${v.ramAvailableBytes/1048576} MiB",
                    "${tr("Cache / buffers","缓存 / 缓冲")} ${v.cachedBytes/1048576} / ${v.buffersBytes/1048576} MiB",
                    "Swap ${v.swapUsedBytes/1048576} / ${v.swapTotalBytes/1048576} MiB",
                    "SoC ${v.soc.ifEmpty{"—"}} · ${v.architecture} ${v.abi}",
                    "${tr("CPU temperature","CPU 温度")} ${v.cpuTemperatureC?.let{"$it °C"}?:"—"}",
                    "${tr("Governor","调度策略")} ${v.governor.ifEmpty{"—"}}",
                    "${tr("Uptime","运行时间")} ${v.uptimeMillis/1000} s"
                )+v.cpuCores.map { c -> "CPU ${c.core} · ${frequency(c.currentKHz?.times(1000))} · ${frequency(c.minKHz?.times(1000))} – ${frequency(c.maxKHz?.times(1000))}" }
            }
            2 -> telemetry.gpu().let { v ->
                "GPU" to listOf(
                    "${v.vendor?:"—"} · ${v.renderer?:"—"}",
                    "OpenGL ${v.openGlVersion?:"—"}", "GLSL ${v.glslVersion?:"—"}",
                    "Vulkan ${if(v.vulkanSupported) v.vulkanApiVersion?:"supported" else "—"}",
                    "${tr("Load","负载")} ${formatPercent(v.usagePercent)}",
                    "${tr("Current frequency","当前频率")} ${frequency(v.currentHz)}",
                    "${tr("Frequency range","频率范围")} ${frequency(v.minHz)} – ${frequency(v.maxHz)}")
            }
            else -> telemetry.network(emptySet()).let { v ->
                v.backend to (listOf("↓ ${v.totalRxBytesPerSecond/1024} KiB/s   ↑ ${v.totalTxBytesPerSecond/1024} KiB/s",
                if(v.uidCountersAvailable) tr("Cross-UID counters available","应用 UID 计数可用") else tr("Cross-UID counters unavailable; device total or own UID only","应用 UID 计数不可用；仅设备总量或本应用"),
                if(v.entries.isEmpty()) tr("Waiting for interval sample / no active traffic","等待间隔采样 / 暂无活跃流量") else tr("Active traffic","活跃流量"))+
                v.entries.map { e -> "${e.label} · UID ${e.uid}\n↓ ${e.rxBytesPerSecond/1024} KiB/s   ↑ ${e.txBytesPerSecond/1024} KiB/s" })
            }
        }
        fun collect() {
            if (!active.get() || !refresh.isEnabled) return
            refresh.isEnabled = false
            val sort = modes[sorter.selectedItemPosition.coerceIn(0, modes.lastIndex)]
            val selected=mode.selectedItemPosition.coerceIn(0,3)
            val autoSample=auto.isChecked
            filter.visibility=if(selected==0) View.VISIBLE else View.GONE
            filterUserOnly.visibility=if(selected==0) View.VISIBLE else View.GONE
            sorter.visibility=if(selected==0) View.VISIBLE else View.GONE
            try {
                worker.submit {
                    try {
                        val old = config.refresh()
                        config.patch(old.revision(), mapOf("sort" to sort, "page" to selected,"auto" to autoSample))
                        if(selected!=0){
                            val data=sampleDetails(selected)
                            page.post {
                                if(active.get()){
                                    refresh.isEnabled=true
                                    if(mode.selectedItemPosition==selected){
                                        status.text=data.first
                                        ui.setRows(list,data.second)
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
                        page.post {
                            if (active.get()) {
                                refresh.isEnabled=true
                                if(mode.selectedItemPosition!=selected){collect();return@post}
                                rows = result
                                status.text = memory + "\n" + if (authorized) "${result.size} ${tr("processes", "个进程")}" else tr("Authorize Root in YPlugs first", "请先在 YPlugs 授权 Root")
                                render()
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
        refresh.setOnClickListener { collect() }
        filter.doAfterTextChanged { render() }
        filterUserOnly.setOnCheckedChangeListener { _, _ -> render() }
        sorter.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, pos: Int, id: Long) { render() }
        }
        mode.onItemSelectedListener=object: android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?,view: View?,pos:Int,id:Long){collect()}
        }
        auto.setOnCheckedChangeListener { _,_ -> collect() }
        list.setOnItemClickListener { _, _, position, _ ->
            if(mode.selectedItemPosition!=0)return@setOnItemClickListener
            val row = visible.getOrNull(position) ?: return@setOnItemClickListener
            val pkg = row.name.substringBefore(':')
            val eligible = rootReady() && pkg != context.packageName && CommonRootCommand.validPackage(pkg) &&
                runCatching { context.packageManager.getApplicationInfo(pkg, 0).flags and ApplicationInfo.FLAG_SYSTEM == 0 }.getOrDefault(false)
            val dialog = ui.dialog(row.name,"PID ${row.pid}\nPPID ${row.ppid}\nUID ${row.uid}\nRSS ${row.rss} KiB")
                .setNegativeButton(android.R.string.cancel, null)
            if (eligible) dialog.setPositiveButton(tr("Force stop app", "强制停止应用")) { _, _ ->
                ui.dialog(row.name,tr("Force stop this app for the current Android user?", "确认强制停止当前 Android 用户的此应用？"))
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
            dialog.show()
        }
        val poll=object: Runnable{
            override fun run(){
                if(!active.get()||!page.isAttachedToWindow)return
                if(auto.isChecked)collect()
                page.postDelayed(this,5000)
            }
        }
        page.addOnAttachStateChangeListener(object: View.OnAttachStateChangeListener{
            override fun onViewAttachedToWindow(v:View){page.removeCallbacks(poll);page.post(poll)}
            override fun onViewDetachedFromWindow(v:View){page.removeCallbacks(poll)}
        })
        page.post { collect() }
        return page
    }
}
