package com.yagay.yplugins.ytaskmanager

import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.SystemClock
import android.view.View
import android.widget.*
import androidx.core.widget.doAfterTextChanged
import com.yagay.common.sdk.YCommon
import com.yagay.common.sdk.concurrent.YTaskScope
import com.yagay.common.sdk.config.YConfigStore
import com.yagay.common.sdk.plugin.hosted.YHostedPlugin
import com.yagay.common.services.hosted.YHostedServices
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
    override fun start(application: Context, common: YCommon): AutoCloseable {
        this.common = common
        services = common.services().require(YHostedServices::class.java)
        config = services.config("ytaskmanager", mapOf("sort" to "memory"))
        worker = YTaskScope("ytaskmanager", 1, 2)
        active.set(true)
        return AutoCloseable { active.set(false); worker.close() }
    }
    private fun rootReady() = services.permissions().root() == "authorized"
    private fun processes(): List<Row> {
        if (!rootReady()) return emptyList()
        val list = CommonRootCommand.run("ps -A -o PID,PPID,UID,RSS,NAME", 6, 512 * 1024, false)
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
        val result = CommonRootCommand.run(script, 8, 256 * 1024, false)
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
        val page = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val status = TextView(context)
        val refresh = Button(context).apply { text = tr("Refresh processes", "刷新进程") }
        val filter = EditText(context).apply { hint = tr("Filter process name or PID", "筛选进程名称或 PID"); setSingleLine() }
        val modes = listOf("memory", "cpu", "name", "pid")
        val sorter = Spinner(context)
        val labels = listOf(tr("Memory", "内存"), "CPU", tr("Name", "名称"), "PID")
        sorter.adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, labels)
        sorter.setSelection(modes.indexOf(config.snapshot().values().snapshot()["sort"] as? String ?: "memory").coerceAtLeast(0))
        val list = ListView(context)
        page.addView(status); page.addView(refresh); page.addView(filter); page.addView(sorter)
        page.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        var rows = emptyList<Row>()
        var visible = emptyList<Row>()
        fun render() {
            if (!active.get()) return
            val query = filter.text.toString().trim()
            val filtered = rows.filter { it.name.contains(query, true) || it.pid.toString().contains(query) }
            visible = when (sorter.selectedItemPosition) {
                1 -> filtered.sortedByDescending { it.cpu ?: -1f }
                2 -> filtered.sortedBy { it.name.lowercase(Locale.ROOT) }
                3 -> filtered.sortedBy { it.pid }
                else -> filtered.sortedByDescending { it.rss }
            }
            list.adapter = ArrayAdapter(context, android.R.layout.simple_list_item_1, visible.map {
                "${it.name}\nPID ${it.pid} · ${it.rss / 1024} MiB · CPU " +
                    (it.cpu?.let { value -> String.format(Locale.ROOT, "%.1f%%", value) } ?: "—")
            })
        }
        fun collect() {
            if (!active.get() || !refresh.isEnabled) return
            refresh.isEnabled = false
            val sort = modes[sorter.selectedItemPosition.coerceIn(0, modes.lastIndex)]
            try {
                worker.submit {
                    try {
                        val old = config.refresh()
                        config.patch(old.revision(), mapOf("sort" to sort))
                        val mem = ActivityManager.MemoryInfo()
                        context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(mem)
                        val memory = "${tr("RAM", "内存")}: ${(mem.totalMem - mem.availMem).coerceAtLeast(0) / 1048576} / ${mem.totalMem / 1048576} MiB"
                        val authorized = rootReady()
                        val result = processes()
                        page.post {
                            if (active.get()) {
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
        sorter.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, pos: Int, id: Long) { render() }
        }
        list.setOnItemClickListener { _, _, position, _ ->
            val row = visible.getOrNull(position) ?: return@setOnItemClickListener
            val pkg = row.name.substringBefore(':')
            val eligible = rootReady() && pkg != context.packageName && CommonRootCommand.validPackage(pkg) &&
                runCatching { context.packageManager.getApplicationInfo(pkg, 0).flags and ApplicationInfo.FLAG_SYSTEM == 0 }.getOrDefault(false)
            val dialog = AlertDialog.Builder(context).setTitle(row.name)
                .setMessage("PID ${row.pid}\nPPID ${row.ppid}\nUID ${row.uid}\nRSS ${row.rss} KiB")
                .setNegativeButton(android.R.string.cancel, null)
            if (eligible) dialog.setPositiveButton(tr("Force stop app", "强制停止应用")) { _, _ ->
                AlertDialog.Builder(context).setMessage(tr("Force stop this app for the current Android user?", "确认强制停止当前 Android 用户的此应用？"))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        if (active.get() && rootReady()) runCatching {
                            worker.submit {
                                val result = CommonRootCommand.stopPackage(pkg, setOf(pkg), true)
                                common.log(4, "ytaskmanager.force_stop_" + result.status().name, null)
                                page.post { if (active.get()) { status.text = result.status().name; collect() } }
                                null
                            }
                        }
                    }.show()
            }
            dialog.show()
        }
        page.post { collect() }
        return page
    }
}
