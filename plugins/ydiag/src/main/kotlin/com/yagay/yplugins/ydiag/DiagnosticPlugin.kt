package com.yagay.yplugins.ydiag

import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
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
import com.yagay.common.hosted.YHostedAccordionSection
import com.yagay.common.hosted.YHostedEvidenceItem
import com.yagay.common.hosted.YHostedListItem
import com.yagay.common.hosted.YHostedMetric
import com.yagay.common.hosted.YHostedNavItem
import com.yagay.common.hosted.YHostedLogEntry
import com.yagay.common.hosted.YHostedLogLevel
import com.yagay.common.hosted.YHostedPickerOption
import com.yagay.common.hosted.YHostedTone
import com.yagay.common.sdk.YCommon
import com.yagay.common.sdk.concurrent.YTaskScope
import com.yagay.common.sdk.config.YConfigStore
import com.yagay.common.sdk.diagnostic.YAppProcessDiagnostics
import com.yagay.common.sdk.plugin.YPluginProtocol
import com.yagay.common.sdk.plugin.hosted.YHostedPluginAccess
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext
import com.yagay.common.sdk.plugin.hosted.YHostedTargetSpec
import com.yagay.common.services.hosted.YHostedServices
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

/** Hosted diagnostic surface: Common snapshots, target events, bounded root logcat and AI-readable export. */
class DiagnosticPlugin : YHostedComposePlugin, SplittablePlugin {
    private data class UiState(
        val targets: String = "",
        val status: String = "",
        val analysisStatus: String = "",
        val issueStatus: String = "",
        val evidenceStatus: String = "",
        val reportStatus: String = "",
        val hostStatus: String = "",
        val hostJson: String = "",
        val report: String = "",
        val reportReady: Boolean = false,
        val issues: List<IssueDetector.Issue> = emptyList(),
        val logEntries: List<YHostedLogEntry> = emptyList(),
        val evidenceItems: List<YHostedEvidenceItem> = emptyList(),
        val sessions: List<Pair<String, String>> = emptyList(),
        val localSessions: List<Pair<String, String>> = emptyList(),
        val monitoring: Boolean = false,
        val monitorStatus: String = "",
        val hookHealth: String = "",
        val busy: Boolean = false
    )

    private val active = AtomicBoolean()
    private val collecting = AtomicBoolean()
    private var common: YCommon? = null
    private var tasks: YTaskScope? = null
    private var services: YHostedServices? = null
    private var settings: YConfigStore? = null
    private var application: Context? = null
    private var pendingExport: AutoCloseable? = null
    private val ui = MutableStateFlow(UiState())
    private var issues = ArrayList<IssueDetector.Issue>()
    private var timeline = ArrayList<String>()
    private var rawLog = ArrayList<String>()
    private var marks = ArrayList<Long>()
    private var evidence = LinkedHashMap<String, String>()
    private var processSnapshot = ""
    private var hostReport = ""
    private var sessionStart = 0L
    private val monitorRunning = AtomicBoolean(false)
    private var monitorScope: CoroutineScope? = null
    private val logRing = ArrayDeque<String>()
    private val seenLines = LinkedHashSet<String>()
    private val traceSeen = LinkedHashSet<String>()
    private val hookEvents = ArrayList<String>()
    private var monitorStartedAt = 0L
    private var monitorPerfetto = false
    private var monitorTracePath = ""
    private var monitorProcesses: Map<Int, String> = emptyMap()
    private var monitorProcessesAt = 0L
    private var monitorProcessSnapshot = ""
    private val rawSegments = ArrayList<ArrayList<String>>()
    private var rawSegmentBytes = 0
    private val localSessionsDir: File?
        get() = application?.let { File(it.filesDir, "hosted-ydiag-sessions").apply { mkdirs() } }

    private fun defaultSettings(): Map<String, Any> = hashMapOf(
        "previousProcesses" to false, "targets" to "",
        "lifecycle" to true, "intent" to false, "webview" to false,
        "network" to false, "file_io" to false, "method_trace" to false,
        "stack_trace" to false, "hook_health" to false,
        "logcat" to true, "crash" to true, "events" to false, "marks" to "",
        "process" to true, "exit_info" to true, "anr" to true,
        "tombstone" to true, "memory" to false, "selinux" to false,
        "kernel" to false, "lsposed_status" to true,
        "binder" to false, "perfetto" to false, "root_module" to false,
        "lsposed_log" to false, "native" to false, "deepActivationMode" to "auto",
        "perApp" to "", "exportMode" to "download", "maxSessionBytes" to 262144,
        "monitoredOnly" to false, "privacyRedact" to false
    )

    override fun start(application: Context, common: YCommon, access: YHostedPluginAccess): AutoCloseable =
        attach(application, HostedPluginHost("ydiag", common, access, application))

    private lateinit var pluginHost: PluginHost

    override fun attach(application: Context, host: PluginHost): AutoCloseable {
        pluginHost = host
        pluginHost.log("INFO", "Plugin attached")

        this.common = host.common
        this.application = application
        services = host.services
        settings = services!!.config("ydiag", defaultSettings())
        tasks = YTaskScope("ydiag-hosted", 1, 2)
        marks = ArrayList(parseMarks(settings!!.snapshot().values().text("marks", "")))
        ui.value = UiState(targets = settings!!.snapshot().values().text("targets", ""))
        active.set(true)
        monitorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        monitorScope?.launch {
            while (isActive && active.get()) {
                try { pollTargetTraces() } catch (_: Exception) { }
                try { if (monitorRunning.get()) monitorTick() } catch (_: Exception) { }
                delay(1500)
            }
        }
        refreshLocalSessions()
        pluginHost.common?.log(4, "ydiag.hosted.start", null)
        return AutoCloseable {
            active.set(false)
            stopMonitorInternal()
            monitorScope?.cancel()
            cancelExport()
            tasks?.close()
        }
    }

    private fun parseMarks(raw: String): List<Long> {
        val out = ArrayList<Long>()
        for (token in raw.split(",")) {
            if (token.isBlank()) continue
            try { val value = token.trim().toLong(); if (value > 0) out.add(value) } catch (_: NumberFormatException) { }
            if (out.size >= 64) break
        }
        return out
    }

    @Synchronized
    private fun cancelExport() {
        val request = pendingExport
        pendingExport = null
        if (request != null) try { request.close() } catch (_: Exception) { }
    }

    private fun writeDocument(tree: Uri, mime: String, name: String, data: ByteArray) {
        if (!active.get()) throw java.io.InterruptedIOException("Diagnostic plugin stopped")
        val app = application ?: throw java.io.IOException("no application")
        val svc = services ?: throw java.io.IOException("no services")
        val root = svc.openTree(app, tree).root()
        val resolver = app.contentResolver
        if (resolver.persistedUriPermissions.none { tree == it.uri && it.isWritePermission })
            throw java.io.IOException("Directory write grant unavailable")
        val document = android.provider.DocumentsContract.createDocument(resolver, root, mime, name)
            ?: throw java.io.IOException("Could not create diagnostic report")
        var complete = false
        try {
            resolver.openOutputStream(document, "w")?.use { output ->
                if (!active.get()) throw java.io.InterruptedIOException("Diagnostic plugin stopped")
                output.write(data)
            } ?: throw java.io.IOException("Could not open diagnostic report")
            complete = true
        } finally {
            if (!complete) try {
                android.provider.DocumentsContract.deleteDocument(resolver, document)
            } catch (_: Exception) { common?.log(5, "ydiag.export_cleanup_failed", null) }
        }
    }

    private fun writeReport(tree: Uri, report: String) {
        writeDocument(tree, "text/plain", "YDiag-${System.currentTimeMillis()}.txt", report.toByteArray(StandardCharsets.UTF_8))
    }

    private fun parseTargets(raw: String): List<String> {
        val out = LinkedHashSet<String>()
        for (token in raw.split(Regex("[,;\\s]+"))) {
            if (token.isEmpty()) continue
            val pkg = token.split(":", limit = 2)[0]
            if (!YPluginProtocol.validPackage(pkg) || !token.matches(Regex("[A-Za-z0-9_.$:]+")) || token.length > 255)
                throw IllegalArgumentException("invalid target package/process")
            out.add(token)
            if (out.size > 32) throw IllegalArgumentException("target count")
        }
        return out.toList()
    }

    private fun parsePerApp(raw: String): JSONObject {
        if (raw.isBlank()) return JSONObject()
        return try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
    }

    private fun perAppConfig(perApp: JSONObject, pkg: String): Map<String, String> {
        val out = HashMap<String, String>()
        val entry = perApp.optJSONObject(pkg) ?: return out
        val keys = entry.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key.length <= 64) out[key] = entry.opt(key).toString()
        }
        return out
    }

    private fun updatePerApp(zh: Boolean, pkg: String, changes: Map<String, Any?>) {
        val store = settings ?: return
        val scope = tasks ?: return
        try {
            scope.submit {
                try {
                    val old = store.refresh()
                    val perApp = parsePerApp(old.values().text("perApp", ""))
                    if (changes.containsKey("__reset")) {
                        perApp.remove(pkg)
                    } else {
                        val entry = perApp.optJSONObject(pkg) ?: JSONObject()
                        for ((key, value) in changes) {
                            if (value == null) entry.remove(key) else entry.put(key, value)
                        }
                        if (entry.length() == 0) perApp.remove(pkg) else perApp.put(pkg, entry)
                    }
                    val text = perApp.toString()
                    if (text.length > 8192 || perApp.length() > 32) throw IllegalArgumentException("per-app limit")
                    if (store.patch(old.revision(), mapOf("perApp" to text)) == YConfigStore.Result.STALE) throw IllegalStateException("busy")
                    if (services?.capabilityGranted("host_events") == true) services?.events()?.publish("ydiag", YHostedTargetContext.REFRESH_TOPIC, "changed")
                    ui.update { it.copy(status = tr(zh, "Per-app configuration saved", "按应用配置已保存")) }
                } catch (_: Exception) {
                    ui.update { it.copy(status = tr(zh, "Per-app configuration failed", "按应用配置保存失败")) }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = tr(zh, "Task busy", "任务繁忙")) } }
    }

    private fun applyDeepActivation(zh: Boolean) {
        val svc = services ?: return
        val scope = tasks ?: return
        val values = settings?.snapshot()?.values() ?: return
        val mode = values.text("deepActivationMode", "auto")
        val pkgs = try { parseTargets(values.text("targets", "")).map { it.substringBefore(':') }.distinct() } catch (_: Exception) { emptyList() }
        try {
            scope.submit {
                if (mode == "root_only") {
                    ui.update { it.copy(status = tr(zh, "Root-only mode: target hooks disabled; root logcat/evidence only", "仅 Root 模式：目标 Hook 已停用，仅使用 Root 日志/证据")) }
                    return@submit null
                }
                if (mode == "manual") {
                    val status = pluginHost.call("diag.scope", JSONObject().put("action", "status"))
                    ui.update { it.copy(status = tr(zh, "Manual mode: scope not changed automatically", "手动模式：不会自动修改作用域") + " · " + status.optString("status")) }
                    return@submit null
                }
                if (pkgs.isEmpty()) { ui.update { it.copy(status = tr(zh, "No target package", "未设置目标应用")) }; return@submit null }
                val request = pluginHost.call("diag.scope", JSONObject().put("action", "request").put("packages", org.json.JSONArray(pkgs)))
                val reload = pluginHost.call("diag.scope", JSONObject().put("action", "reload"))
                ui.update { it.copy(status = tr(zh, "Auto activation: scope requested", "自动激活：已请求作用域") + " · " + request.optString("status") + " · reload=" + reload.optString("status")) }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = tr(zh, "Task busy", "任务繁忙")) } }
    }

    private fun appendRing(line: String) {
        val limit = settings?.snapshot()?.values()?.integer("maxSessionBytes", 262144)?.coerceIn(32768, 4 * 1024 * 1024) ?: 262144
        synchronized(this) {
            logRing.addLast(line)
            var total = logRing.sumOf { it.length + 1 }
            while (logRing.size > 1 && total > limit) {
                val removed = logRing.removeFirst()
                total -= removed.length + 1
            }
        }
    }

    private fun appendRawSegment(line: String) {
        val limit = settings?.snapshot()?.values()?.integer("maxSessionBytes", 262144)?.coerceIn(32768, 4 * 1024 * 1024) ?: 262144
        synchronized(this) {
            if (rawSegments.isEmpty()) rawSegments.add(ArrayList())
            var current = rawSegments.last()
            val cost = line.length + 1
            if (rawSegmentBytes + cost > limit && current.isNotEmpty()) {
                if (rawSegments.size >= 8) rawSegments.removeAt(0)
                current = ArrayList()
                rawSegments.add(current)
                rawSegmentBytes = 0
            }
            current.add(line)
            rawSegmentBytes += cost
            if (rawLog.size < 4000) rawLog.add(line)
        }
    }

    private fun pollTargetTraces() {
        if (!active.get()) return
        val svc = services ?: return
        if (!svc.capabilityGranted("root") || svc.permissions().root() != "authorized") return
        val result = runCatching { svc.runRoot("logcat -d -t 300 -s YDiagTrace:I", 6, 96 * 1024, false) }.getOrNull() ?: return
        if (!result.ok()) return
        val added = ArrayList<String>()
        for (line in result.output().lineSequence()) {
            val start = line.indexOf('{')
            if (start < 0 || !line.contains("YDiagTrace")) continue
            val json = runCatching { JSONObject(line.substring(start)) }.getOrNull() ?: continue
            val key = json.optString("pkg") + "|" + json.optString("type") + "|" + json.optString("event") + "|" + json.optLong("ts") + "|" + json.optString("detail").hashCode()
            synchronized(this) {
                if (!traceSeen.add(key)) continue
                if (traceSeen.size > 2000) { val it = traceSeen.iterator(); it.next(); it.remove() }
            }
            val type = json.optString("type", "event")
            val pkg = json.optString("pkg")
            val event = json.optString("event")
            val detail = json.optString("detail")
            val hookLine = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(json.optLong("ts", System.currentTimeMillis()))) + " " + type + " · " + pkg + " · " + event + " · " + detail.take(600)
            synchronized(this) {
                hookEvents.add(hookLine)
                while (hookEvents.size > 200) hookEvents.removeAt(0)
                if (timeline.size < 4000) timeline.add(JSONObject().put("ts", json.optLong("ts")).put("type", type).put("event", event)
                    .put("package", pkg).put("process", json.optString("process")).put("pid", json.optInt("pid"))
                    .put("detail", json.opt("detail")).put("stack", json.opt("stack")).put("source", "target_trace").toString())
                if (rawLog.size < 4000) rawLog.add(line)
            }
            appendRing(line)
            added.add(hookLine)
        }
        if (added.isNotEmpty()) {
            val health = synchronized(this) { hookEvents.takeLast(20).joinToString("\n") }
            ui.update { it.copy(hookHealth = health) }
        }
    }

    private fun monitorTick() {
        if (!active.get() || !monitorRunning.get()) return
        val svc = services ?: return
        val values = settings?.snapshot()?.values()
        val targets = try { parseTargets(values?.text("targets", "") ?: "") } catch (_: Exception) { emptyList() }
        val monitoredOnly = values?.flag("monitoredOnly", false) == true
        val privacy = values?.flag("privacyRedact", false) == true
        val now = System.currentTimeMillis()
        if (monitorProcessesAt == 0L || now - monitorProcessesAt > 5000L) {
            monitorProcesses = LogcatCollector.processes(svc)
            monitorProcessesAt = now
            monitorProcessSnapshot = monitorProcesses.entries.joinToString("\n") { (pid, name) -> "$pid\t$name" }
        }
        val result = runCatching { svc.runRoot("logcat -d -v epoch -t 300", 10, 512 * 1024, false) }.getOrNull() ?: return
        if (!result.ok()) return
        var added = 0
        val found = ArrayList<IssueDetector.Issue>()
        val processes = monitorProcesses
        for (rawLine in result.output().lineSequence()) {
            if (rawLine.isBlank()) continue
            synchronized(this) {
                if (!seenLines.add(rawLine)) continue
                if (seenLines.size > 4000) { val it = seenLines.iterator(); it.next(); it.remove() }
            }
            val original = LogcatCollector.parse(rawLine)
            val issue = IssueDetector.detect(original.raw(), original.timestamp())
            val relevant = if (monitoredOnly) LogcatCollector.relevantProcess(original, targets, processes)
                else LogcatCollector.relevant(original, targets, processes)
            if (issue == null && !relevant) continue
            val line = if (privacy) LogcatCollector.redact(rawLine) else rawLine
            val parsed = LogcatCollector.parse(line)
            appendRing(line)
            appendRawSegment(line)
            added++
            if (issue != null) found.add(issue)
            synchronized(this) {
                if (timeline.size < 4000) timeline.add(JSONObject().put("ts", parsed.timestamp()).put("level", parsed.level())
                    .put("pid", parsed.pid() ?: JSONObject.NULL).put("tag", parsed.tag()).put("msg", parsed.message().take(2000))
                    .put("package", LogcatCollector.packageFor(processes, parsed.pid()) ?: JSONObject.NULL)
                    .put("monitor", true).put("source", "live_logcat").put("redacted", privacy).toString())
            }
        }
        if (added > 0 || found.isNotEmpty()) {
            val issueSnapshot: List<IssueDetector.Issue>
            val ringSnapshot: List<String>
            synchronized(this) {
                if (found.isNotEmpty()) {
                    issues.addAll(found)
                    issues.sortByDescending { it.timestamp() }
                    while (issues.size > 200) issues.removeAt(issues.size - 1)
                }
                issueSnapshot = issues.take(200)
                ringSnapshot = logRing.toList()
            }
            val entries = ringSnapshot.takeLast(600).map { line ->
                val parsed = LogcatCollector.parse(line)
                YHostedLogEntry(logTime(parsed.timestamp()), logLevel(parsed.level()), parsed.tag(), parsed.message().take(600))
            }
            val segCount = synchronized(this) { rawSegments.size }
            val procCount = monitorProcesses.size
            val status = tr(uiZh(), "Live monitor · ring ${ringSnapshot.size} lines · segments $segCount · processes $procCount · issues ${issueSnapshot.size}", "实时监控 · 环形 ${ringSnapshot.size} 行 · 分段 $segCount · 进程 $procCount · 问题 ${issueSnapshot.size}")
            ui.update { it.copy(logEntries = entries, issues = issueSnapshot, monitorStatus = status, analysisStatus = status) }
        }
    }

    private fun uiZh(): Boolean = application?.resources?.configuration?.locales?.get(0)?.language == "zh"

    private fun startHostedForeground(activeNow: Boolean) {
        val app = application ?: return
        try {
            val intent = Intent().setClassName(app.packageName, "com.yagay.yplugs.hosted.HostedForegroundService")
                .setAction(if (activeNow) "com.yagay.yplugs.action.FOREGROUND_START" else "com.yagay.yplugs.action.FOREGROUND_STOP")
                .putExtra("plugin_id", "ydiag")
                .putExtra("title", "YDiag")
                .putExtra("text", if (activeNow) "Live diagnostic monitor running" else "Monitor stopped")
            if (activeNow) {
                if (android.os.Build.VERSION.SDK_INT >= 26) app.startForegroundService(intent) else app.startService(intent)
            } else app.startService(intent)
        } catch (_: Exception) { }
    }

    private fun startMonitor(zh: Boolean, options: Map<String, Boolean>) {
        val svc = services ?: return
        if (!svc.capabilityGranted("root") || svc.permissions().root() != "authorized") {
            ui.update { it.copy(monitorStatus = tr(zh, "Authorize Root in YPlugs first", "请先在 YPlugs 授权 Root")) }
            return
        }
        if (!monitorRunning.compareAndSet(false, true)) {
            ui.update { it.copy(monitorStatus = tr(zh, "Monitor already running", "监控已在运行")) }
            return
        }
        synchronized(this) {
            logRing.clear(); seenLines.clear(); traceSeen.clear(); issues = ArrayList(); timeline = ArrayList(); rawLog = ArrayList()
            rawSegments.clear(); rawSegmentBytes = 0; monitorProcesses = emptyMap(); monitorProcessesAt = 0L; monitorProcessSnapshot = ""
            hookEvents.clear(); monitorStartedAt = System.currentTimeMillis()
        }
        monitorPerfetto = options["perfetto"] == true
        startHostedForeground(true)
        ui.update { it.copy(monitoring = true, monitorStatus = tr(zh, "Monitor started", "监控已启动")) }
        if (monitorPerfetto) {
            monitorScope?.launch {
                val response = pluginHost.call("diag.perfetto", JSONObject().put("action", "start").put("seconds", 300))
                monitorTracePath = response.optString("tracePath")
                ui.update { it.copy(monitorStatus = tr(zh, "Monitor + Perfetto started: ", "监控与 Perfetto 已启动：") + monitorTracePath + " · " + response.optString("status")) }
            }
        }
    }

    private fun stopMonitorInternal() {
        val was = monitorRunning.getAndSet(false)
        if (!was) return
        startHostedForeground(false)
        if (monitorPerfetto) {
            val svc = services
            val scope = monitorScope
            if (svc != null && scope != null && scope.isActive) {
                scope.launch {
                    runCatching { pluginHost.call("diag.perfetto", JSONObject().put("action", "stop")) }
                }
            }
            monitorPerfetto = false
        }
        saveLocalSession()
    }

    private fun stopMonitor(zh: Boolean) {
        if (!monitorRunning.get()) { ui.update { it.copy(monitorStatus = tr(zh, "Monitor is not running", "监控未运行")) }; return }
        stopMonitorInternal()
        ui.update { it.copy(monitoring = false, monitorStatus = tr(zh, "Monitor stopped; session saved locally", "监控已停止；会话已保存到本地")) }
    }

    private fun saveLocalSession() {
        val dir = localSessionsDir ?: return
        val started = monitorStartedAt.takeIf { it > 0 } ?: System.currentTimeMillis()
        try {
            val maxBytes = settings?.snapshot()?.values()?.integer("maxSessionBytes", 262144)?.coerceIn(32768, 4 * 1024 * 1024) ?: 262144
            val json = JSONObject()
            json.put("name", "session-$started")
            json.put("startedAt", started)
            json.put("endedAt", System.currentTimeMillis())
            val issuesArray = org.json.JSONArray()
            val timelineArray = org.json.JSONArray()
            val rawArray = org.json.JSONArray()
            val ringArray = org.json.JSONArray()
            synchronized(this) {
                var used = 0
                for (line in rawLog.takeLast(4000)) {
                    if (used + line.length > maxBytes) break
                    rawArray.put(line); used += line.length
                }
                var tUsed = 0
                for (line in timeline.takeLast(4000)) {
                    if (tUsed + line.length > maxBytes) break
                    timelineArray.put(line); tUsed += line.length
                }
                for (issue in issues.take(200)) {
                    issuesArray.put(JSONObject().put("severity", issue.severity()).put("category", issue.category())
                        .put("title", issue.title()).put("timestamp", issue.timestamp()))
                }
                for (line in logRing) ringArray.put(line)
            }
            val segmentsArray = org.json.JSONArray()
            synchronized(this) {
                for (segment in rawSegments) {
                    val array = org.json.JSONArray()
                    var used = 0
                    for (line in segment) {
                        if (used + line.length > maxBytes) break
                        array.put(line); used += line.length + 1
                    }
                    segmentsArray.put(array)
                }
            }
            json.put("issues", issuesArray)
            json.put("timeline", timelineArray)
            json.put("rawLog", rawArray)
            json.put("rawSegments", segmentsArray)
            json.put("segmentCount", segmentsArray.length())
            json.put("processSnapshot", monitorProcessSnapshot)
            json.put("ring", ringArray)
            json.put("privacyRedacted", settings?.snapshot()?.values()?.flag("privacyRedact", false) == true)
            json.put("monitoredOnly", settings?.snapshot()?.values()?.flag("monitoredOnly", false) == true)
            json.put("hookHealth", synchronized(this) { hookEvents.takeLast(100).joinToString("\n") })
            val file = File(dir, "session-$started.json")
            file.writeText(json.toString(), Charsets.UTF_8)
            val files = dir.listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()
            for (old in files.drop(30)) runCatching { old.delete() }
            refreshLocalSessions()
        } catch (_: Exception) { }
    }

    private fun refreshLocalSessions() {
        val dir = localSessionsDir ?: return
        val format = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        val list = ArrayList<Pair<String, String>>()
        for (file in (dir.listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()).take(30)) {
            val name = file.name.removeSuffix(".json")
            val summary = runCatching {
                val json = JSONObject(file.readText(Charsets.UTF_8))
                val issues = json.optJSONArray("issues")?.length() ?: 0
                val raw = json.optJSONArray("rawLog")?.length() ?: 0
                val started = json.optLong("startedAt", file.lastModified())
                val segments = json.optInt("segmentCount", 0)
                val procs = json.optString("processSnapshot", "").lines().count { it.isNotBlank() }
                "$name · ${format.format(Date(started))} · lines=$raw · seg=$segments · proc=$procs · issues=$issues · ${file.length() / 1024} KiB"
            }.getOrDefault(name)
            list.add(name to summary)
        }
        ui.update { it.copy(localSessions = list) }
    }

    private fun loadLocalSession(zh: Boolean, name: String) {
        val dir = localSessionsDir ?: return
        val file = File(dir, name.removeSuffix(".json") + ".json")
        if (!file.isFile) { ui.update { it.copy(reportStatus = tr(zh, "Local session not found", "本地会话不存在")) }; return }
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        if (text == null) { ui.update { it.copy(reportStatus = tr(zh, "Local session unreadable", "本地会话无法读取")) }; return }
        val pretty = runCatching { JSONObject(text).toString(2) }.getOrDefault(text)
        ui.update { it.copy(report = pretty.take(120000), reportReady = true, reportStatus = tr(zh, "Loaded local session: $name", "已载入本地会话：$name")) }
    }

    private fun deleteLocalSession(zh: Boolean, name: String) {
        val dir = localSessionsDir ?: return
        runCatching { File(dir, name.removeSuffix(".json") + ".json").delete() }
        refreshLocalSessions()
        ui.update { it.copy(reportStatus = tr(zh, "Deleted local session: $name", "已删除本地会话：$name")) }
    }

    private fun writeToDownloads(name: String, mime: String, data: ByteArray): String {
        val app = application ?: throw java.io.IOException("no application")
        val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, safe)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/YDiag")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val resolver = app.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { it.write(data) }
                    val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    resolver.update(uri, done, null, null)
                    return uri.toString()
                }
            }
        } catch (_: Exception) { }
        val dir = File(app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: app.filesDir, "YDiag").apply { mkdirs() }
        val file = File(dir, safe)
        file.writeBytes(data)
        return file.absolutePath
    }

    override fun targetHooks(): List<YHostedTargetSpec> {
        val values = settings?.snapshot()?.values() ?: return emptyList()
        val deep = values.text("deepActivationMode", "auto")
        if (deep == "root_only") return emptyList()
        val base = mapOf(
            "lifecycle" to values.flag("lifecycle", true).toString(),
            "intent" to values.flag("intent", false).toString(),
            "webview" to values.flag("webview", false).toString(),
            "network" to values.flag("network", false).toString(),
            "file_io" to values.flag("file_io", false).toString(),
            "method_trace" to values.flag("method_trace", false).toString(),
            "stack_trace" to values.flag("stack_trace", false).toString(),
            "hook_health" to values.flag("hook_health", false).toString(),
            "deep_activation" to deep
        )
        val perApp = parsePerApp(values.text("perApp", ""))
        val out = ArrayList<YHostedTargetSpec>()
        val self = application?.packageName
        for (process in parseTargets(values.text("targets", ""))) {
            val pkg = process.split(":", limit = 2)[0]
            if (pkg == self) continue
            val merged = HashMap(base)
            merged.putAll(perAppConfig(perApp, pkg))
            merged["deep_activation"] = deep
            if (merged["enabled"] == "false") continue
            out.add(YHostedTargetSpec(pkg, process, DiagnosticTarget::class.java.name, merged))
        }
        return out
    }

    private fun tr(zh: Boolean, en: String, cn: String) = if (zh) cn else en

    private fun saveSettings(changes: Map<String, Any>, onDone: (String) -> Unit) {
        val scope = tasks
        val store = settings
        if (scope == null || store == null) return
        try {
            scope.submit {
                try {
                    val current = store.refresh()
                    if (store.patch(current.revision(), changes) == YConfigStore.Result.STALE) throw IllegalStateException("settings busy")
                    if (services?.capabilityGranted("host_events") == true) services?.events()?.publish("ydiag", YHostedTargetContext.REFRESH_TOPIC, "changed")
                    onDone("saved")
                } catch (_: Exception) { onDone("failed") }
                null
            }
        } catch (_: RuntimeException) { onDone("busy") }
    }

    private fun collectLogs(zh: Boolean, options: Map<String, Boolean>) {
        if (!active.get() || !collecting.compareAndSet(false, true)) return
        pluginHost.log("INFO", "collectLogs start")
        val svc = services ?: return
        val scope = tasks ?: return
        ui.update { it.copy(analysisStatus = tr(zh, "Collecting…", "正在采集…"), busy = true) }
        try {
            scope.submit {
                try {
                    val targetList = parseTargets(settings?.snapshot()?.values()?.text("targets", "") ?: "")
                    val processes = LogcatCollector.processes(svc)
                    val lines = LogcatCollector.collect(svc, options["logcat"] == true, options["crash"] == true, options["events"] == true, 4000)
                    val collectedEvidence = DiagnosticEvidence.collect(
                        pluginHost, svc, targetList, true,
                        options["process"] == true, options["exit_info"] == true, options["anr"] == true,
                        options["tombstone"] == true, options["memory"] == true, options["selinux"] == true,
                        options["kernel"] == true, options["lsposed_status"] == true, options["binder"] == true,
                        options["perfetto"] == true, options["root_module"] == true, options["lsposed_log"] == true,
                        options["native"] == true
                    )
                    val found = ArrayList<IssueDetector.Issue>()
                    val tl = ArrayList<String>()
                    val raw = ArrayList<String>()
                    val logEntries = ArrayList<YHostedLogEntry>()
                    for (line in lines) {
                        val parsed = LogcatCollector.parse(line)
                        if (logEntries.size < 1000) logEntries.add(YHostedLogEntry(logTime(parsed.timestamp()), logLevel(parsed.level()), parsed.tag(),
                            if (parsed.message().length > 600) parsed.message().substring(0, 600) else parsed.message()))
                        val issue = IssueDetector.detect(parsed.raw(), parsed.timestamp())
                        val relevant = LogcatCollector.relevant(parsed, targetList, processes)
                        if (issue == null && !relevant) continue
                        if (raw.size < 4000) {
                            raw.add(parsed.raw())
                            val event = JSONObject()
                            event.put("ts", parsed.timestamp()); event.put("level", parsed.level())
                            event.put("pid", parsed.pid() ?: JSONObject.NULL); event.put("tag", parsed.tag())
                            event.put("msg", if (parsed.message().length > 2000) parsed.message().substring(0, 2000) else parsed.message())
                            event.put("package", LogcatCollector.packageFor(processes, parsed.pid()))
                            tl.add(event.toString())
                        }
                        if (issue != null) found.add(issue)
                    }
                    found.sortByDescending { it.timestamp() }
                    val limited = found.take(200)
                    val snapshot = StringBuilder()
                    var count = 0
                    for ((key, value) in processes) {
                        if (++count > 600) break
                        snapshot.append(key).append(' ').append(value).append('\n')
                    }
                    val summary = IssueSummary.summarize(raw)
                    val report = (common?.diagnostics()?.toString() ?: "") + "\nHost permissions: " + svc.permissions() +
                        "\nLog lines: " + lines.size + "\nIssues: " + limited.size + "\nCategories: " + summary +
                        "\nEvidence: " + collectedEvidence.keys + "\n"
                    synchronized(this) {
                        issues = ArrayList(limited); timeline = tl; rawLog = raw
                        processSnapshot = snapshot.toString(); hostReport = report
                        evidence = LinkedHashMap(collectedEvidence); sessionStart = System.currentTimeMillis()
                    }
                    val text = if (zh) "日志 ${lines.size} 行 · 问题 ${limited.size} 个 · 标记 ${marks.size} 个\n$summary"
                        else "Lines ${lines.size} · issues ${limited.size} · marks ${marks.size}\n$summary"
                    val top = limited.take(8).joinToString("\n") { "[${it.severity()}] ${it.title()}" }
                    val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
                    val evText = if (collectedEvidence.isEmpty()) tr(zh, "No extra root evidence collected", "未采集额外 Root 证据")
                    else tr(zh, "Evidence collected: ", "已采集证据：") + collectedEvidence.entries.joinToString(", ") { "${it.key} (${it.value.length}B)" }
                    val evidenceItems = collectedEvidence.entries.map { (name, detail) ->
                        val bounded = if (detail.length > 500) detail.substring(0, 500) + "…" else detail
                        YHostedEvidenceItem(name, bounded, tr(zh, "Root evidence", "Root 证据"), YHostedTone.NEUTRAL)
                    }
                    ui.update {
                        it.copy(
                            analysisStatus = text, issueStatus = top, evidenceStatus = evText,
                            logEntries = logEntries, evidenceItems = evidenceItems, busy = false
                        )
                    }
                } catch (_: Exception) {
                    ui.update { it.copy(analysisStatus = tr(zh, "Collection failed", "采集失败"), busy = false) }
                } finally { collecting.set(false) }
                null
            }
        } catch (_: RuntimeException) {
            collecting.set(false)
            ui.update { it.copy(analysisStatus = tr(zh, "Task busy", "任务繁忙"), busy = false) }
        }
    }

    private fun markTime(zh: Boolean) {
        val now = System.currentTimeMillis()
        synchronized(this) {
            if (marks.size >= 64) marks.removeAt(0)
            marks.add(now)
        }
        val joined = marks.joinToString(",")
        ui.update { it.copy(issueStatus = tr(zh, "Marked ${marks.size} problem time(s)", "已标记 ${marks.size} 个问题时间")) }
        val scope = tasks ?: return
        val store = settings ?: return
        try {
            scope.submit {
                try {
                    val current = store.refresh()
                    store.patch(current.revision(), mapOf("marks" to joined))
                } catch (_: Exception) { }
                null
            }
        } catch (_: RuntimeException) { }
    }

    private fun boundedLines(lines: List<String>, cap: Int): List<String> {
        val out = ArrayList<String>()
        var total = 0
        for (line in lines.asReversed()) {
            if (total + line.length > cap) break
            out.add(line); total += line.length
        }
        out.reverse()
        return out
    }

    private fun exportZip(zh: Boolean) {
        pluginHost.log("INFO", "export diagnostic ZIP")
        if (!active.get()) return
        val svc = services ?: return
        val issuesCopy: List<IssueDetector.Issue>
        val timelineCopy: List<String>
        val rawCopy: List<String>
        val targetsCopy: List<String>
        val snapshotCopy: String
        val reportCopy: String
        val marksCopy: List<Long>
        val evidenceCopy: Map<String, String>
        synchronized(this) {
            issuesCopy = ArrayList(issues); timelineCopy = ArrayList(timeline); rawCopy = ArrayList(rawLog)
            snapshotCopy = processSnapshot; reportCopy = hostReport; marksCopy = ArrayList(marks)
            evidenceCopy = LinkedHashMap(evidence)
            targetsCopy = try { parseTargets(settings?.snapshot()?.values()?.text("targets", "") ?: "") } catch (_: Exception) { emptyList() }
        }
        if (issuesCopy.isEmpty() && rawCopy.isEmpty()) {
            ui.update { it.copy(issueStatus = tr(zh, "Collect logs first", "请先采集日志")) }
            return
        }
        val rootOk = svc.capabilityGranted("root") && svc.permissions().root() == "authorized"
        val exportMode = settings?.snapshot()?.values()?.text("exportMode", "download") ?: "download"
        if (exportMode == "download") {
            ui.update { it.copy(issueStatus = tr(zh, "Exporting diagnostic package…", "正在导出诊断包…")) }
            try {
                tasks?.submit {
                    try {
                        val now = System.currentTimeMillis()
                        val cap = settings?.snapshot()?.values()?.integer("maxSessionBytes", 262144)?.coerceIn(32768, 4 * 1024 * 1024) ?: 262144
                        val rawTrim = boundedLines(rawCopy, cap)
                        val timelineTrim = boundedLines(timelineCopy, cap)
                        val optValues = settings?.snapshot()?.values()
                        val enabledOptions = listOf("logcat", "crash", "events", "process", "exit_info", "anr", "tombstone", "native",
                            "memory", "selinux", "kernel", "lsposed_status", "binder", "perfetto", "root_module", "lsposed_log",
                            "hook_health", "lifecycle", "intent", "webview", "network", "file_io", "method_trace", "stack_trace")
                            .filter { optValues?.flag(it, false) == true }
                        val zip = DiagnosticArchive.build(if (sessionStart > 0) sessionStart else now, now, targetsCopy, marksCopy,
                            rootOk, issuesCopy, timelineTrim, rawTrim, snapshotCopy, reportCopy, IssueSummary.summarize(rawTrim), evidenceCopy, enabledOptions)
                        val location = writeToDownloads("YDiag-$now.zip", "application/zip", zip)
                        ui.update { it.copy(issueStatus = tr(zh, "Diagnostic package saved: ", "诊断包已保存：") + location) }
                    } catch (_: Exception) { ui.update { it.copy(issueStatus = tr(zh, "Export failed", "导出失败")) } }
                    null
                }
            } catch (_: RuntimeException) { ui.update { it.copy(issueStatus = tr(zh, "Task busy", "任务繁忙")) } }
            return
        }
        cancelExport()
        try {
            synchronized(this) {
                pendingExport = svc.requestTree { selection ->
                    cancelExport()
                    if (!active.get()) return@requestTree
                    if (selection.tree() == null || !selection.writable()) {
                        if (selection.tree() != null) ui.update { it.copy(issueStatus = tr(zh, "Folder write access unavailable", "目录没有写权限")) }
                        return@requestTree
                    }
                    ui.update { it.copy(issueStatus = tr(zh, "Exporting diagnostic package…", "正在导出诊断包…")) }
                    try {
                        tasks?.submit {
                            try {
                                val now = System.currentTimeMillis()
                                val optValues = settings?.snapshot()?.values()
                                val enabledOptions = listOf("logcat", "crash", "events", "process", "exit_info", "anr", "tombstone", "native",
                                    "memory", "selinux", "kernel", "lsposed_status", "binder", "perfetto", "root_module", "lsposed_log",
                                    "hook_health", "lifecycle", "intent", "webview", "network", "file_io", "method_trace", "stack_trace")
                                    .filter { optValues?.flag(it, false) == true }
                                val zip = DiagnosticArchive.build(if (sessionStart > 0) sessionStart else now, now, targetsCopy, marksCopy,
                                    rootOk, issuesCopy, timelineCopy, rawCopy, snapshotCopy, reportCopy, IssueSummary.summarize(rawCopy), evidenceCopy, enabledOptions)
                                writeDocument(selection.tree()!!, "application/zip", "YDiag-$now.zip", zip)
                                ui.update { it.copy(issueStatus = tr(zh, "Diagnostic package saved", "诊断包已保存")) }
                            } catch (_: Exception) {
                                ui.update { it.copy(issueStatus = tr(zh, "Export failed", "导出失败")) }
                            }
                            null
                        }
                    } catch (_: RuntimeException) { ui.update { it.copy(issueStatus = tr(zh, "Task busy", "任务繁忙")) } }
                }
            }
        } catch (_: RuntimeException) {
            ui.update { it.copy(issueStatus = tr(zh, "Grant YDiag folder access in YPlugs", "请在 YPlugs 为 YDiag 授权文件夹访问")) }
        }
    }

    private fun exportReport(zh: Boolean, report: String) {
        pluginHost.log("INFO", "export text report chars=${report.length}")
        if (report.isEmpty() || !active.get()) return
        val svc = services ?: return
        val exportMode = settings?.snapshot()?.values()?.text("exportMode", "download") ?: "download"
        if (exportMode == "download") {
            ui.update { it.copy(reportStatus = tr(zh, "Exporting…", "正在导出…")) }
            try {
                tasks?.submit {
                    try {
                        val name = "YDiag-${System.currentTimeMillis()}.txt"
                        val location = writeToDownloads(name, "text/plain", report.toByteArray(StandardCharsets.UTF_8))
                        ui.update { it.copy(reportStatus = tr(zh, "Diagnostic report saved: ", "诊断报告已保存：") + location) }
                    } catch (_: Exception) { ui.update { it.copy(reportStatus = tr(zh, "Could not export report", "导出报告失败")) } }
                    null
                }
            } catch (_: RuntimeException) { ui.update { it.copy(reportStatus = tr(zh, "Task busy", "任务繁忙")) } }
            return
        }
        cancelExport()
        try {
            synchronized(this) {
                pendingExport = svc.requestTree { selection ->
                    cancelExport()
                    if (!active.get()) return@requestTree
                    if (selection.tree() == null || !selection.writable()) {
                        if (selection.tree() != null) ui.update { it.copy(reportStatus = tr(zh, "Folder write access unavailable", "目录没有写权限")) }
                        return@requestTree
                    }
                    ui.update { it.copy(reportStatus = tr(zh, "Exporting…", "正在导出…")) }
                    try {
                        tasks?.submit {
                            try {
                                writeReport(selection.tree()!!, report)
                                ui.update { it.copy(reportStatus = tr(zh, "Diagnostic report saved", "诊断报告已保存")) }
                            } catch (_: Exception) { ui.update { it.copy(reportStatus = tr(zh, "Could not export report", "导出报告失败")) } }
                            null
                        }
                    } catch (_: RuntimeException) { ui.update { it.copy(reportStatus = tr(zh, "Task busy", "任务繁忙")) } }
                }
            }
        } catch (_: RuntimeException) {
            ui.update { it.copy(reportStatus = tr(zh, "Grant YDiag folder access in YPlugs", "请在 YPlugs 为 YDiag 授权文件夹访问")) }
        }
    }

    private fun readReport(zh: Boolean, includePrevious: Boolean) {
        if (!active.get()) return
        pluginHost.log("INFO", "read diagnostics report includePrevious=$includePrevious")
        val svc = services ?: return
        val scope = tasks ?: return
        val store = settings ?: return
        val app = application ?: return
        val sdk = common ?: return
        try {
            scope.submit {
                try {
                    val report = StringBuilder(sdk.diagnostics().toString()).append('\n')
                    report.append("Host permission state: ").append(svc.permissions()).append('\n')
                    if (svc.capabilityGranted("host_events")) report.append("Host event count: ").append(svc.events().since(0).events().size).append('\n')
                    val tl = synchronized(this@DiagnosticPlugin) { timeline.takeLast(120) }
                    if (tl.isNotEmpty()) {
                        report.append("\nTimeline (${tl.size}):\n")
                        for (line in tl) { if (report.length > 40000) break; report.append(line.take(1200)).append('\n') }
                    }
                    val health = ui.value.hookHealth
                    if (health.isNotBlank()) report.append("\nHook health:\n").append(health.take(6000)).append('\n')
                    if (svc.capabilityGranted("root") && svc.permissions().root() == "authorized") {
                        val sysLog = runCatching { svc.runRoot("logcat -d -t 200 -v threadtime", 8, 64 * 1024, false) }.getOrNull()
                        if (sysLog?.ok() == true) report.append("\nSystem logcat:\n").append(sysLog.output().take(16000)).append('\n')
                    }
                    val snapshot = store.refresh()
                    if (store.patch(snapshot.revision(), mapOf("previousProcesses" to includePrevious)) == YConfigStore.Result.STALE)
                        throw IllegalStateException("settings busy")
                    val tails = ArrayList(sdk.collectLogTails().values)
                    if (includePrevious) {
                        val history = YAppProcessDiagnostics.collect(app.filesDir.toPath())
                        report.append("Process logs: ").append(history.processes()).append(", truncated: ").append(history.truncated()).append('\n')
                        tails.addAll(history.tails().values)
                    }
                    report.append("Issue categories: ").append(IssueSummary.summarize(tails)).append('\n')
                    for (log in tails) {
                        if (report.length >= 48000) break
                        report.append('\n').append(log, 0, minOf(log.length, 48000 - report.length))
                    }
                    val result = report.toString()
                    ui.update { it.copy(report = result, reportReady = true, reportStatus = "") }
                } catch (_: Exception) {
                    ui.update { it.copy(reportStatus = tr(zh, "Collection failed", "读取失败")) }
                }
                null
            }
        } catch (_: RuntimeException) {
            ui.update { it.copy(reportStatus = tr(zh, "Task unavailable", "任务不可用")) }
        }
    }

    private fun hostCall(zh: Boolean, code: String, args: JSONObject, onResult: (JSONObject) -> String) {
        val svc = services ?: return
        val scope = tasks ?: return
        try {
            scope.submit {
                val response = pluginHost.call(code, args)
                val text = onResult(response)
                ui.update { it.copy(hostStatus = text, hostJson = response.toString(2)) }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(hostStatus = tr(zh, "Task busy", "任务繁忙")) } }
    }

    private fun listSessions(zh: Boolean) {
        val svc = services ?: return
        val scope = tasks ?: return
        try {
            scope.submit {
                val response = pluginHost.call("diag.sessions", JSONObject().put("action", "list"))
                if (!response.optBoolean("ok")) {
                    ui.update { it.copy(hostStatus = tr(zh, "Could not list host sessions: ", "读取宿主会话失败：") + response.optString("status")) }
                    return@submit null
                }
                val sessions = response.optJSONArray("sessions")
                val count = sessions?.length() ?: 0
                if (count == 0) {
                    ui.update { it.copy(hostStatus = tr(zh, "No host sessions saved yet", "暂无宿主会话")) }
                    return@submit null
                }
                val format = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                val list = ArrayList<Pair<String, String>>()
                for (i in 0 until count) {
                    val item = sessions?.optJSONObject(i) ?: continue
                    val name = item.optString("name", "")
                    list.add(name to (name + " · " + format.format(Date(item.optLong("createdAt", 0))) + " · " + item.optInt("bytes", 0) + " B"))
                }
                ui.update { it.copy(sessions = list, hostJson = response.toString(2)) }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(hostStatus = tr(zh, "Task busy", "任务繁忙")) } }
    }

    private fun loadSession(zh: Boolean, name: String) {
        val svc = services ?: return
        val scope = tasks ?: return
        try {
            scope.submit {
                val got = pluginHost.call("diag.sessions", JSONObject().put("action", "get").put("name", name))
                if (!got.optBoolean("ok")) {
                    ui.update { it.copy(hostStatus = tr(zh, "Could not load session: ", "读取会话失败：") + got.optString("status")) }
                    return@submit null
                }
                val session = got.optJSONObject("session")
                val reportText = session?.optString("report", "") ?: ""
                val created = session?.optLong("createdAt", 0) ?: 0
                val format = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                val header = format.format(Date(created)) + " · " + reportText.length + " chars"
                ui.update { it.copy(hostStatus = name, hostJson = JSONObject().put("name", name).put("header", header).put("report", reportText).toString(2)) }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(hostStatus = tr(zh, "Task busy", "任务繁忙")) } }
    }

    @Composable
    override fun YHostedContent(access: YHostedPluginAccess) {
        PluginContent(pluginHost)
    }

    override fun diagnosticSnapshot(): String = boundDiagnosticSnapshot(buildString {
        appendLine("YDiag diagnostic snapshot")
        val state = ui.value
        appendLine("status=" + state.status)
        appendLine("analysisStatus=" + state.analysisStatus)
        appendLine("issueStatus=" + state.issueStatus)
        appendLine("evidenceStatus=" + state.evidenceStatus)
        appendLine("reportStatus=" + state.reportStatus)
        appendLine("monitoring=" + state.monitoring)
        appendLine("logEntries=" + state.logEntries.size)
        appendLine("issues=" + state.issues.size)
        appendLine("evidenceItems=" + state.evidenceItems.size)
        appendLine("reportReady=" + state.reportReady)
        if (state.report.isNotBlank()) {
            appendLine("report:")
            appendLine(state.report.take(64000))
        }
        if (state.issues.isNotEmpty()) {
            appendLine("issueList:")
            for (issue in state.issues.take(40)) appendLine("[" + issue.severity() + "] " + issue.title() + " · " + issue.category())
        }
    })

    private val backupSessionName = Regex("[A-Za-z0-9._-]{1,120}")
    private val backupSessionLimit = 16 * 1024 * 1024

    private fun exportBackupSessions(): JSONObject {
        val out = JSONObject()
        val app = application ?: return out
        val dir = File(app.filesDir, "hosted-ydiag-sessions")
        if (!dir.isDirectory) return out
        var total = 0
        for (file in dir.listFiles().orEmpty().sortedBy { it.name }) {
            if (!file.isFile) continue
            val name = file.name
            if (!backupSessionName.matches(name) || name == "." || name == ".." || name.contains("..")) continue
            val text = file.readText(Charsets.UTF_8)
            total += text.length
            if (total > backupSessionLimit) throw IllegalStateException("local sessions too large")
            out.put(name, text)
        }
        return out
    }

    private fun validateBackupSessions(json: JSONObject): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var total = 0
        val keys = json.keys()
        while (keys.hasNext()) {
            val name = keys.next()
            if (!backupSessionName.matches(name) || name == "." || name == ".." || name.contains(".."))
                throw IllegalArgumentException("invalid session name")
            val text = json.opt(name) as? String ?: throw IllegalArgumentException("invalid session content")
            total += text.length
            if (total > backupSessionLimit) throw IllegalArgumentException("local sessions too large")
            out[name] = text
        }
        return out
    }

    private fun replaceBackupSessions(sessions: Map<String, String>) {
        val app = application ?: throw IllegalStateException("application unavailable")
        val dir = File(app.filesDir, "hosted-ydiag-sessions")
        if (dir.exists() && !dir.isDirectory) throw IllegalStateException("session path unavailable")
        val tmp = File(app.filesDir, "hosted-ydiag-sessions.tmp-${System.nanoTime()}")
        if (!tmp.mkdirs()) throw IllegalStateException("cannot create session directory")
        try {
            for ((name, text) in sessions) File(tmp, name).writeText(text, Charsets.UTF_8)
            if (dir.isDirectory) {
                for (file in dir.listFiles().orEmpty()) {
                    if (!file.deleteRecursively()) throw IllegalStateException("cannot replace local sessions")
                }
            } else if (!dir.mkdirs()) {
                throw IllegalStateException("cannot create session directory")
            }
            for (file in tmp.listFiles().orEmpty()) {
                val dest = File(dir, file.name)
                if (!file.renameTo(dest)) {
                    file.copyTo(dest, overwrite = true)
                    if (!file.delete()) throw IllegalStateException("cannot finish session restore")
                }
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    override fun backupData(): String {
        val data = JSONObject().put("sessions", exportBackupSessions())
        return PluginBackup.create("ydiag", settings, data)
    }

    override fun restoreData(backup: String): String = try {
        val payload = PluginBackup.payload(backup, "ydiag")
        val sessionsJson = payload.optJSONObject("data")?.optJSONObject("sessions")
        val sessions = sessionsJson?.let { validateBackupSessions(it) }
        val changed = PluginBackup.restoreConfig(payload, settings)
        if (sessions != null) {
            replaceBackupSessions(sessions)
            refreshLocalSessions()
        }
        PluginBackup.success(configKeys = changed, items = sessions?.size ?: 0)
    } catch (error: Exception) {
        PluginBackup.failure(error.message ?: error.javaClass.simpleName)
    }

    @Composable
    override fun PluginContent(host: PluginHost) {
        val context = LocalContext.current
        val state by ui.collectAsState()
        val zh = context.resources.configuration.locales[0].language == "zh"
        val values = remember { settings?.snapshot()?.values() }
        var tab by rememberSaveable { mutableIntStateOf(9) }
        var targetPage by rememberSaveable { mutableIntStateOf(0) }
        var analysisPage by rememberSaveable { mutableIntStateOf(0) }
        var reportPage by rememberSaveable { mutableIntStateOf(0) }
        var targets by rememberSaveable { mutableStateOf(values?.text("targets", "") ?: "") }
        val options = remember { mutableStateMapOf<String, Boolean>() }
        if (options.isEmpty()) {
            listOf("logcat", "crash", "events", "lifecycle", "intent", "webview", "network", "file_io",
                "method_trace", "stack_trace", "hook_health", "process", "exit_info", "anr", "tombstone",
                "memory", "selinux", "kernel", "lsposed_status", "binder", "perfetto", "root_module",
                "lsposed_log", "native").forEach { options[it] = values?.flag(it, false) ?: false }
        }
        var deepMode by rememberSaveable { mutableStateOf(values?.text("deepActivationMode", "auto") ?: "auto") }
        var previous by rememberSaveable { mutableStateOf(values?.flag("previousProcesses", false) ?: false) }
        var editTargets by remember { mutableStateOf(false) }
        var pickApps by remember { mutableStateOf<List<YHostedPickerOption>?>(null) }
        var presetSheet by remember { mutableStateOf(false) }
        var issueDetail by remember { mutableStateOf<IssueDetector.Issue?>(null) }
        var saveMessage by remember { mutableStateOf("") }
        var sessionPrompt by remember { mutableStateOf(false) }
        var sessionList by remember { mutableStateOf(false) }
        var sessionView by remember { mutableStateOf<Pair<String, String>?>(null) }
        var exportMode by rememberSaveable { mutableStateOf(values?.text("exportMode", "download") ?: "download") }
        var maxSessionBytes by rememberSaveable { mutableStateOf((values?.integer("maxSessionBytes", 262144) ?: 262144).toString()) }
        var monitoredOnly by rememberSaveable { mutableStateOf(values?.flag("monitoredOnly", false) ?: false) }
        var privacyRedact by rememberSaveable { mutableStateOf(values?.flag("privacyRedact", false) ?: false) }
        var perApp by rememberSaveable { mutableStateOf(values?.text("perApp", "") ?: "") }
        var perAppPkg by rememberSaveable { mutableStateOf("") }
        var perAppPicker by remember { mutableStateOf<List<YHostedPickerOption>?>(null) }
        var localSessionAction by remember { mutableStateOf<Pair<String, String>?>(null) }
        var maxSizePrompt by remember { mutableStateOf(false) }
        var showAllEvidence by rememberSaveable { mutableStateOf(false) }
        var confirmRestoreDefaults by remember { mutableStateOf(false) }

        fun updatePerAppLocal(pkg: String, key: String, value: Any?) {
            val obj = runCatching { JSONObject(perApp) }.getOrDefault(JSONObject())
            val entry = obj.optJSONObject(pkg) ?: JSONObject()
            if (value == null) entry.remove(key) else entry.put(key, value)
            if (entry.length() == 0) obj.remove(pkg) else obj.put(pkg, entry)
            perApp = obj.toString()
            updatePerApp(zh, pkg, mapOf(key to value))
        }

        fun persistAll() {
            val changes = HashMap<String, Any>()
            changes["targets"] = targets
            options.forEach { (k, v) -> changes[k] = v }
            changes["deepActivationMode"] = deepMode
            changes["exportMode"] = exportMode
            changes["maxSessionBytes"] = (maxSessionBytes.toIntOrNull() ?: 262144).coerceIn(32768, 4 * 1024 * 1024)
            changes["previousProcesses"] = previous
            changes["perApp"] = perApp.take(8192)
            changes["monitoredOnly"] = monitoredOnly
            changes["privacyRedact"] = privacyRedact
            saveSettings(changes) { result ->
                ui.update {
                    it.copy(status = when (result) {
                        "saved" -> tr(zh, "Saved; check scope and runtime status in the manager", "设置已保存；作用域和运行状态请在管理器检查")
                        "busy" -> tr(zh, "Task unavailable", "任务不可用")
                        else -> tr(zh, "Save failed", "保存失败")
                    })
                }
                if (result == "saved" && deepMode == "auto") applyDeepActivation(zh)
            }
        }

        val navItems = listOf(
            YHostedNavItem("9", tr(zh, "Overview", "概览"), "home"),
            YHostedNavItem("0", tr(zh, "Targets", "目标"), "apps"),
            YHostedNavItem("1", tr(zh, "Analysis", "分析"), "search"),
            YHostedNavItem("2", tr(zh, "Reports", "报告"), "archive"),
            YHostedNavItem("3", tr(zh, "Diagnostics", "诊断"), "layers"),
            YHostedNavItem("4", tr(zh, "Settings", "设置"), "save"),
        )
        val rootState = services?.permissions()?.root() ?: "unknown"
        val rootStateText = when (rootState) {
            "authorized" -> tr(zh, "Authorized", "已授权")
            "denied" -> tr(zh, "Denied", "未授权")
            "unknown" -> tr(zh, "Not checked", "未检测")
            else -> rootState
        }
        val targetCount = targets.split(',', ';', ' ', '\t', '\n').count { it.isNotBlank() }
        val observerCount = options.values.count { it }

        YHostedNavigationShell(navItems, tab.toString(), onSelect = { tab = it.id.toInt() }) {
            when (tab) {
                9 -> YPage {
                    val evidence = PluginStatusHost.evidence(context, "ydiag")
                    val now = System.currentTimeMillis()
                    val hookObserved = PluginStatusHost.observed(evidence, listOf("diag_observers_ready", "hook_installed", "diag_hook_hit", "hook_hit", "diag_stack_sampled"), now)
                    val hookFailed = PluginStatusHost.observed(evidence, listOf("hook_failed"), now)
                    val rootAuthorized = rootState == "authorized"
                    val logEnabled = options["logcat"] == true || options["crash"] == true || options["events"] == true
                    val overall = when {
                        hookFailed -> PluginStatusState.ERROR
                        targetCount > 0 && hookObserved -> PluginStatusState.VERIFIED
                        targetCount == 0 -> PluginStatusState.NEEDS_SETUP
                        observerCount == 0 -> PluginStatusState.NEEDS_SETUP
                        else -> PluginStatusState.READY
                    }
                    val summary = when (overall) {
                        PluginStatusState.ERROR -> tr(zh, "Target hook reported a failure", "目标 Hook 报告失败")
                        PluginStatusState.VERIFIED -> tr(zh, "Observed target diagnostic hooks", "已观察到目标诊断 Hook 运行证据")
                        PluginStatusState.NEEDS_SETUP -> if (targetCount == 0) tr(zh, "No target process configured", "尚未配置目标进程") else tr(zh, "No observer option enabled", "尚未启用观察项")
                        else -> tr(zh, "Targets and observers are configured; waiting for evidence", "目标与观察项已配置，等待目标运行证据")
                    }
                    PluginStatusOverview(
                        model = PluginStatusModel(
                            title = tr(zh, "Runtime status", "运行状态"),
                            summary = summary,
                            state = overall,
                            stateDetail = tr(
                                zh,
                                "$targetCount target(s) · $observerCount observer option(s) · Root $rootStateText",
                                "$targetCount 个目标 · 已启用 $observerCount 项观察 · Root $rootStateText"
                            ),
                            features = listOf(
                                PluginFeatureStatus(
                                    "target_hook",
                                    tr(zh, "Target diagnostic hooks", "目标诊断 Hook"),
                                    when {
                                        hookFailed -> PluginStatusState.ERROR
                                        targetCount == 0 -> PluginStatusState.NEEDS_SETUP
                                        hookObserved -> PluginStatusState.VERIFIED
                                        else -> PluginStatusState.READY
                                    },
                                    when {
                                        hookFailed -> tr(zh, "Observed hook_failed in target logcat", "目标 logcat 中出现 hook_failed")
                                        targetCount == 0 -> tr(zh, "Add a target package or process", "请添加目标包名或进程")
                                        hookObserved -> tr(zh, "Observed diag_observers_ready / hook events", "已观察到 diag_observers_ready / Hook 事件")
                                        else -> tr(zh, "Waiting for target process events", "等待目标进程上报事件")
                                    }
                                ),
                                PluginFeatureStatus(
                                    "logcat",
                                    tr(zh, "Log collection", "日志采集"),
                                    if (logEnabled) PluginStatusState.READY else PluginStatusState.OFF,
                                    if (logEnabled) tr(zh, "logcat / crash / events options enabled", "已启用 logcat / 崩溃 / 事件选项") else tr(zh, "Enable logcat collection options", "请启用日志采集选项")
                                ),
                                PluginFeatureStatus(
                                    "monitor",
                                    tr(zh, "Live monitor", "实时监控"),
                                    if (state.monitoring) PluginStatusState.VERIFIED else PluginStatusState.OFF,
                                    if (state.monitoring) tr(zh, "Foreground monitor and logcat ring are running", "前台监控与日志环形缓冲运行中")
                                    else state.monitorStatus.ifBlank { tr(zh, "Monitor is not running", "实时监控未启动") }
                                ),
                                PluginFeatureStatus(
                                    "analysis",
                                    tr(zh, "Issue analysis & report", "问题分析与报告"),
                                    if (state.issues.isNotEmpty()) PluginStatusState.PARTIAL else if (state.reportReady) PluginStatusState.READY else PluginStatusState.LOCAL,
                                    if (state.issues.isNotEmpty()) tr(zh, "${state.issues.size} issue(s) detected", "检测到 ${state.issues.size} 个问题")
                                    else if (state.reportReady) tr(zh, "Report is ready", "报告已生成")
                                    else tr(zh, "Analysis runs on demand", "按需执行分析")
                                ),
                                PluginFeatureStatus(
                                    "root",
                                    tr(zh, "Root evidence collection", "Root 证据采集"),
                                    if (rootAuthorized) PluginStatusState.READY else PluginStatusState.NEEDS_SETUP,
                                    if (rootAuthorized) tr(zh, "Root logcat / Perfetto / system evidence available", "可采集 Root logcat / Perfetto / 系统证据") else tr(zh, "Requires Root authorization in YPlugs", "需在 YPlugs 授权 Root")
                                )
                            ),
                            groups = listOf(
                                PluginStatusGroup(
                                    "targets",
                                    tr(zh, "Targets & observers", "目标与观察"),
                                    tr(zh, "$targetCount target(s) · $observerCount of ${options.size} observers", "$targetCount 个目标 · ${options.size} 项观察中启用 $observerCount 项"),
                                    listOf(
                                        PluginStatusRow(
                                            tr(zh, "Target processes", "目标进程"),
                                            targetCount.toString(),
                                            targets.ifBlank { tr(zh, "none", "未设置") },
                                            if (targetCount == 0) YHostedTone.WARNING else YHostedTone.ACCENT
                                        ),
                                        PluginStatusRow(
                                            tr(zh, "Enabled observers", "已启用观察项"),
                                            "$observerCount/${options.size}",
                                            options.filter { it.value }.keys.take(6).joinToString(", ").ifBlank { tr(zh, "none", "无") },
                                            if (observerCount == 0) YHostedTone.WARNING else YHostedTone.INFO
                                        ),
                                        PluginStatusRow(
                                            tr(zh, "Deep activation", "深层激活模式"),
                                            deepMode,
                                            tr(zh, "auto / manual / root_only", "自动 / 手动 / 仅 Root"),
                                            YHostedTone.NEUTRAL
                                        ),
                                        PluginStatusRow(
                                            tr(zh, "Per-app profiles", "每应用独立配置"),
                                            runCatching { JSONObject(perApp).length() }.getOrDefault(0).toString(),
                                            tr(zh, "Per-package overrides", "按包名覆盖全局配置"),
                                            YHostedTone.NEUTRAL
                                        )
                                    )
                                ),
                                PluginStatusGroup(
                                    "runtime",
                                    tr(zh, "Plugin runtime", "插件运行状态"),
                                    state.status.ifBlank { tr(zh, "Idle", "空闲") },
                                    listOf(
                                        PluginStatusRow(
                                            tr(zh, "Live monitor", "实时监控"),
                                            if (state.monitoring) tr(zh, "Running", "运行中") else tr(zh, "Stopped", "已停止"),
                                            state.monitorStatus,
                                            if (state.monitoring) YHostedTone.SUCCESS else YHostedTone.NEUTRAL
                                        ),
                                        PluginStatusRow(
                                            tr(zh, "Hook health / trace", "Hook 健康 / 目标跟踪"),
                                            if (state.hookHealth.isBlank()) tr(zh, "No events", "暂无事件") else tr(zh, "${state.hookHealth.lines().count { it.isNotBlank() }} line(s)", "${state.hookHealth.lines().count { it.isNotBlank() }} 行"),
                                            state.hookHealth.lineSequence().firstOrNull().orEmpty().take(160),
                                            if (state.hookHealth.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO
                                        ),
                                        PluginStatusRow(
                                            tr(zh, "Detected issues", "已检测问题"),
                                            state.issues.size.toString(),
                                            state.issueStatus.ifBlank { tr(zh, "Run analysis to refresh", "运行分析后更新") },
                                            if (state.issues.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.WARNING
                                        ),
                                        PluginStatusRow(
                                            tr(zh, "Report", "报告"),
                                            if (state.reportReady) tr(zh, "Ready", "已生成") else tr(zh, "Not ready", "未生成"),
                                            state.reportStatus.ifBlank { state.analysisStatus },
                                            if (state.reportReady) YHostedTone.SUCCESS else YHostedTone.NEUTRAL
                                        ),
                                        PluginStatusRow(
                                            tr(zh, "Sessions", "会话"),
                                            "${state.sessions.size} · ${state.localSessions.size}",
                                            tr(zh, "Hosted · local", "宿主 · 本地"),
                                            if (state.sessions.isEmpty() && state.localSessions.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.INFO
                                        ),
                                        PluginStatusRow(
                                            "Root",
                                            rootStateText,
                                            state.hostStatus.ifBlank { tr(zh, "Supplied by the YPlugs host", "由 YPlugs 宿主提供") },
                                            if (rootAuthorized) YHostedTone.SUCCESS else YHostedTone.WARNING
                                        ),
                                        PluginStatusRow(
                                            tr(zh, "Recent status", "最近状态"),
                                            state.status.ifBlank { "—" },
                                            tr(zh, "Latest operation result", "最近一次操作结果"),
                                            if (state.status.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO
                                        )
                                    )
                                )
                            ),
                            metrics = listOf(
                                PluginStatusMetric(tr(zh, "Targets", "目标进程"), targetCount.toString(), targets.ifBlank { tr(zh, "none", "未设置") }, YHostedTone.ACCENT),
                                PluginStatusMetric(tr(zh, "Observers", "已启用观察项"), "$observerCount/${options.size}", tr(zh, "Target hook options", "目标 Hook 观察项"), YHostedTone.INFO),
                                PluginStatusMetric(tr(zh, "Issues", "问题"), state.issues.size.toString(), tr(zh, "Detected issues", "已检测问题"), if (state.issues.isEmpty()) YHostedTone.SUCCESS else YHostedTone.WARNING),
                                PluginStatusMetric(tr(zh, "Log lines", "日志行"), state.logEntries.size.toString(), "E ${state.logEntries.count { it.level == YHostedLogLevel.ERROR }} · W ${state.logEntries.count { it.level == YHostedLogLevel.WARN }}", YHostedTone.ACCENT),
                                PluginStatusMetric(tr(zh, "Evidence items", "证据项"), state.evidenceItems.size.toString(), tr(zh, "Root samples", "Root 采集"), YHostedTone.INFO),
                                PluginStatusMetric(tr(zh, "Report", "报告"), if (state.reportReady) "${state.report.length}" else tr(zh, "empty", "未生成"), tr(zh, "Characters", "字符"), if (state.reportReady) YHostedTone.SUCCESS else YHostedTone.NEUTRAL),
                                PluginStatusMetric(tr(zh, "Sessions", "会话"), "${state.sessions.size}/${state.localSessions.size}", tr(zh, "Hosted / local", "宿主 / 本地"), if (state.sessions.isEmpty() && state.localSessions.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                PluginStatusMetric(tr(zh, "Host output", "宿主输出"), if (state.hostJson.isBlank()) "—" else tr(zh, "Available", "有输出"), tr(zh, "Perfetto & host operations", "Perfetto 与宿主操作"), if (state.hostJson.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO)
                            ),
                        ),
                        zh = zh,
                        pluginId = "ydiag",
                        onRefresh = {
                            tasks?.submit {
                                runCatching { pollTargetTraces() }
                                null
                            }
                        }
                    )
                }
                0 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YHostedSegmented(
                        labels = listOf(tr(zh, "Targets", "目标"), tr(zh, "Observers", "观察项"), tr(zh, "Per-app", "每应用"), tr(zh, "Live monitor", "实时监控")),
                        selected = targetPage,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        onSelect = { targetPage = it }
                    )
                    if (targetPage == 0) {
                    YSection(tr(zh, "Diagnostic targets", "诊断目标")) {
                        YHostedActionRow(tr(zh, "Edit targets", "编辑目标"), icon = "edit", value = targets.ifBlank { tr(zh, "none", "未设置") }, onClick = { editTargets = true })
                        YHostedActionRow(tr(zh, "Pick installed app", "从已安装应用选择"), icon = "apps", onClick = {
                            val app = application ?: return@YHostedActionRow
                            tasks?.submit {
                                val list = ArrayList<YHostedPickerOption>()
                                try {
                                    for (info in pluginHost.apps(false).orEmpty()) {
                                        if (list.size >= 200) break
                                        val pkg = info.packageName() ?: continue
                                        if (pkg == app.packageName) continue
                                        list.add(YHostedPickerOption(pkg, info.label() + " · " + pkg, "", "", false))
                                    }
                                } catch (_: SecurityException) {
                                    val pm = app.packageManager
                                    for (info in pm.getInstalledApplications(0)) {
                                        if (list.size >= 200) break
                                        val pkg = info.packageName
                                        if (pkg == app.packageName) continue
                                        val label = info.loadLabel(pm)?.toString() ?: pkg
                                        list.add(YHostedPickerOption(pkg, label + " · " + pkg, "", "", false))
                                    }
                                }
                                ui.update { it.copy() }
                                pickApps = list
                                null
                            }
                        })
                        YHostedActionRow(tr(zh, "Clear targets", "清空目标"), icon = "close", tone = YHostedTone.DANGER, onClick = { targets = "" })
                        YHostedChoiceRow(
                            tr(zh, "Deep hook activation", "深层 Hook 激活模式"),
                            listOf(tr(zh, "Auto", "自动"), tr(zh, "Manual", "手动"), tr(zh, "Root only", "仅 Root")),
                            listOf("auto", "manual", "root_only").indexOf(deepMode).coerceAtLeast(0),
                            onSelect = { deepMode = listOf("auto", "manual", "root_only")[it] }
                        )
                        YSummary(tr(zh,
                            "Target processes emit short event codes only; URLs, paths, stack frames and user content never leave the target.", "目标进程只上报短事件码，不传输 URL、文件路径、堆栈或用户内容。"))
                    }
                    } else if (targetPage == 1) {
                    YSection(tr(zh, "Target observers", "目标观察项")) {
                        listOf(
                            "lifecycle" to tr(zh, "Activity lifecycle (recommended)", "Activity 生命周期（推荐）"),
                            "intent" to tr(zh, "Intent calls", "Intent 调用"),
                            "webview" to tr(zh, "WebView loads", "WebView 载入"),
                            "network" to tr(zh, "Network URL connections", "网络 URL 连接"),
                            "file_io" to tr(zh, "File I/O", "文件读写"),
                            "method_trace" to tr(zh, "Full method trace (all events above)", "全量方法追踪（含以上全部事件）"),
                            "stack_trace" to tr(zh, "Stack sampling (event code only)", "堆栈采样（仅事件码）"),
                            "hook_health" to tr(zh, "Hook health counters (recommended)", "Hook 健康计数（推荐）")
                        ).forEach { (key, label) ->
                            YHostedSwitchRow(label, options[key] == true, { options[key] = it })
                        }
                    }
                    } else if (targetPage == 2) {
                    YSection(tr(zh, "Per-app independent configuration", "每应用独立配置")) {
                        val perAppObj = remember(perApp) { runCatching { JSONObject(perApp) }.getOrDefault(JSONObject()) }
                        YHostedActionRow(tr(zh, "Select app for per-app profile", "选择应用配置独立项"), icon = "apps", value = perAppPkg.ifBlank { tr(zh, "none", "未设置") }, onClick = {
                            val app = application ?: return@YHostedActionRow
                            tasks?.submit {
                                val list = ArrayList<YHostedPickerOption>()
                                try {
                                    for (info in pluginHost.apps(false).orEmpty()) {
                                        if (list.size >= 250) break
                                        val pkg = info.packageName() ?: continue
                                        if (pkg == app.packageName) continue
                                        list.add(YHostedPickerOption(pkg, info.label() + " · " + pkg, "", "", false))
                                    }
                                } catch (_: SecurityException) {
                                    val pm = app.packageManager
                                    for (info in pm.getInstalledApplications(0)) {
                                        if (list.size >= 250) break
                                        if (info.packageName == app.packageName) continue
                                        val label = info.loadLabel(pm)?.toString() ?: info.packageName
                                        list.add(YHostedPickerOption(info.packageName, label + " · " + info.packageName, "", "", false))
                                    }
                                }
                                perAppPicker = list
                                null
                            }
                        })
                        if (perAppPkg.isNotBlank()) {
                            val entry = perAppObj.optJSONObject(perAppPkg) ?: JSONObject()
                            YHostedSwitchRow(tr(zh, "Enable hooks for this app", "启用此应用 Hook"), entry.optBoolean("enabled", true), { checked -> updatePerAppLocal(perAppPkg, "enabled", checked) })
                            listOf("lifecycle" to "Lifecycle", "intent" to "Intent", "webview" to "WebView", "network" to "Network",
                                "file_io" to "File I/O", "method_trace" to "Method trace", "stack_trace" to "Stack trace", "hook_health" to "Hook health").forEach { (key, label) ->
                                val effective = if (entry.has(key)) entry.optBoolean(key) else (options[key] == true)
                                YHostedSwitchRow(label, effective, { checked -> updatePerAppLocal(perAppPkg, key, checked) })
                            }
                            val perMode = entry.optString("deep_activation", deepMode)
                            YHostedChoiceRow(
                                tr(zh, "Per-app deep activation", "此应用深层激活"),
                                listOf(tr(zh, "Auto", "自动"), tr(zh, "Manual", "手动"), tr(zh, "Root only", "仅 Root")),
                                listOf("auto", "manual", "root_only").indexOf(perMode).coerceAtLeast(0),
                                onSelect = { index -> updatePerAppLocal(perAppPkg, "deep_activation", listOf("auto", "manual", "root_only")[index]) }
                            )
                            YHostedActionRow(tr(zh, "Reset per-app profile", "重置此应用独立配置"), icon = "restore", onClick = {
                                val obj = runCatching { JSONObject(perApp) }.getOrDefault(JSONObject())
                                obj.remove(perAppPkg)
                                perApp = obj.toString()
                                updatePerApp(zh, perAppPkg, mapOf("__reset" to null))
                            })
                        }
                        YSummary(tr(zh, "Per-app switches override global options for the selected package; changes apply after saving/reloading target hooks.", "每应用开关覆盖全局选项，保存并重载目标 Hook 后生效。"))
                    }
                    } else {
                    YSection(tr(zh, "Live monitor (foreground service + logcat ring)", "实时监控（前台服务 + 日志环形缓冲）")) {
                        YHostedMetricGrid(
                            metrics = listOf(
                                YHostedMetric(tr(zh, "Monitor", "监控状态"), if (state.monitoring) tr(zh, "Running", "运行中") else tr(zh, "Stopped", "已停止"), "", if (state.monitoring) YHostedTone.SUCCESS else YHostedTone.NEUTRAL),
                                YHostedMetric(tr(zh, "Hook events", "Hook 事件"), state.hookHealth.lines().count { it.isNotBlank() }.toString(), tr(zh, "recent trace", "最近跟踪"), YHostedTone.INFO)
                            )
                        )
                        YHostedSwitchRow(tr(zh, "Only monitored target processes (strict PID map)", "仅监控目标进程（严格 PID 映射）"), monitoredOnly, {
                            monitoredOnly = it
                            saveSettings(mapOf("monitoredOnly" to it)) { result ->
                                ui.update { s -> s.copy(monitorStatus = if (result == "saved") tr(zh, "Monitor filter saved", "监控过滤已保存") else tr(zh, "Save failed", "保存失败")) }
                            }
                        })
                        YHostedSwitchRow(tr(zh, "Privacy redaction (URLs, emails, tokens, paths)", "隐私脱敏（URL、邮箱、令牌、路径）"), privacyRedact, {
                            privacyRedact = it
                            saveSettings(mapOf("privacyRedact" to it)) { result ->
                                ui.update { s -> s.copy(monitorStatus = if (result == "saved") tr(zh, "Privacy mode saved", "隐私模式已保存") else tr(zh, "Save failed", "保存失败")) }
                            }
                        })
                        YHostedActionRow(tr(zh, "Start live monitor (foreground + ring session)", "启动实时监控（前台服务 + 环形会话）"), icon = "play", enabled = !state.monitoring, onClick = { startMonitor(zh, options.toMap()) })
                        YHostedActionRow(tr(zh, "Stop live monitor & save local session", "停止实时监控并保存本地会话"), icon = "pause", enabled = state.monitoring, onClick = { stopMonitor(zh) })
                        if (state.monitorStatus.isNotBlank()) YSummary(state.monitorStatus)
                        if (state.hookHealth.isNotBlank()) {
                            YSummary(tr(zh, "Hook health / target trace", "Hook 健康 / 目标跟踪"))
                            YHostedLogView(state.hookHealth)
                        }
                    }
                    }
                    YSection(tr(zh, "Save & activation", "保存与激活")) {
                        YHostedActionRow(tr(zh, "Save targets and options", "保存目标与选项"), icon = "save", tone = YHostedTone.SUCCESS, onClick = { persistAll() })
                        YHostedActionRow(tr(zh, "Apply deep activation now (scope / reload)", "立即应用深层激活（作用域/重载）"), icon = "play", onClick = { applyDeepActivation(zh) })
                        YHostedActionRow(tr(zh, "Check LSPosed scope status", "检查 LSPosed 作用域状态"), icon = "status", onClick = {
                            tasks?.submit {
                                val response = pluginHost.call("diag.scope", JSONObject().put("action", "status"))
                                ui.update { it.copy(status = tr(zh, "Scope status: ", "作用域状态：") + response.toString().take(800)) }
                                null
                            }
                        })
                        if (state.status.isNotBlank()) YSummary(state.status)
                    }
                }
                1 -> YPage {
                    if (state.analysisStatus.isNotBlank()) YHostedBanner(text = state.analysisStatus, tone = YHostedTone.INFO)
                    YHostedSegmented(
                        labels = listOf(tr(zh, "Collect", "采集"), tr(zh, "Results", "分析结果")),
                        selected = analysisPage,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        onSelect = { analysisPage = it }
                    )
                    if (analysisPage == 0) {
                    YSection(tr(zh, "Root logcat & issue analysis", "Root 日志与问题分析")) {
                        YSummary(tr(zh,
                            "Requires Root in YPlugs. Collects main/system/crash/events logcat through Common, filters targets and detects crashes, ANR, SELinux and hook failures; exports an AI-readable ZIP package.",
                            "需要 YPlugs 已授权 Root。通过 Common 采集 main/system/crash/events 日志，按目标过滤并识别崩溃、ANR、SELinux、Hook 失败等问题，可导出 AI 可读 ZIP 诊断包。"))
                        YHostedSwitchRow(tr(zh, "Collect main/system logs (recommended)", "采集 main/system 日志（推荐）"), options["logcat"] == true, { options["logcat"] = it })
                        YHostedSwitchRow(tr(zh, "Collect crash logs (recommended)", "采集 crash 日志（推荐）"), options["crash"] == true, { options["crash"] = it })
                        YHostedSwitchRow(tr(zh, "Collect events logs", "采集 events 日志"), options["events"] == true, { options["events"] = it })
                    }
                    YSection(tr(zh, "Optional root evidence", "可选 Root 证据")) {
                        YSummary(tr(zh,
                            "Max 48KB per item, 192KB total, stored under evidence/ in the ZIP.", "每项上限 48KB，总计 192KB，写入诊断包 evidence/ 目录。"))
                        val evidenceOptions = listOf(
                            "process" to tr(zh, "Process snapshot ps -A (recommended)", "进程快照 ps -A（推荐）"),
                            "exit_info" to tr(zh, "Exit info (recommended)", "退出原因 exit-info（推荐）"),
                            "anr" to tr(zh, "ANR traces /data/anr (recommended)", "ANR traces /data/anr（推荐）"),
                            "tombstone" to tr(zh, "Tombstones native crashes (recommended)", "Tombstones 原生崩溃（推荐）"),
                            "memory" to tr(zh, "Memory meminfo (per target)", "内存 meminfo（按目标）"),
                            "selinux" to tr(zh, "SELinux AVC denials", "SELinux AVC 拒绝"),
                            "kernel" to tr(zh, "Kernel dmesg tail", "内核 dmesg 末尾"),
                            "lsposed_status" to tr(zh, "LSPosed status (recommended)", "LSPosed 状态（推荐）"),
                            "binder" to tr(zh, "Binder call stats", "Binder 调用统计"),
                            "perfetto" to tr(zh, "Perfetto host capture (8s)", "Perfetto 宿主采集（8 秒）"),
                            "root_module" to tr(zh, "Root module logs", "Root 模块日志"),
                            "lsposed_log" to tr(zh, "LSPosed logs", "LSPosed 日志"),
                            "native" to tr(zh, "Native tombstone summary", "原生崩溃 tombstone 摘要")
                        )
                        val recommendedEvidence = setOf("process", "exit_info", "anr", "tombstone", "lsposed_status")
                        val visibleEvidence = if (showAllEvidence) evidenceOptions else evidenceOptions.filter { it.first in recommendedEvidence }
                        visibleEvidence.forEach { (key, label) -> YHostedSwitchRow(label, options[key] == true, { options[key] = it }) }
                        YHostedActionRow(
                            tr(zh, if (showAllEvidence) "Show recommended evidence only" else "Show all root evidence (${evidenceOptions.size})", if (showAllEvidence) "仅显示推荐证据" else "显示全部 Root 证据（${evidenceOptions.size} 项）"),
                            icon = if (showAllEvidence) "chevron-up" else "chevron-down",
                            onClick = { showAllEvidence = !showAllEvidence }
                        )
                        YHostedActionRow(tr(zh, "Apply preset", "应用预设"), icon = "tune", onClick = { presetSheet = true })
                    }
                    YSection(tr(zh, "Collect & export", "采集与导出")) {
                        YHostedActionRow(tr(zh, "Collect & analyze logs", "采集并分析日志"), icon = "refresh", enabled = !state.busy, onClick = {
                            val svc = services
                            if (svc == null || !svc.capabilityGranted("root") || svc.permissions().root() != "authorized") {
                                ui.update { it.copy(analysisStatus = tr(zh, "Authorize Root in YPlugs first", "请先在 YPlugs 授权 Root")) }
                            } else {
                                collectLogs(zh, options.toMap())
                            }
                        })
                        YHostedActionRow(tr(zh, "Mark problem time", "标记问题时间"), icon = "star", onClick = { markTime(zh) })
                        YHostedActionRow(tr(zh, "Export diagnostic package (ZIP)", "导出诊断包 (ZIP)"), icon = "download", enabled = state.reportReady || state.issues.isNotEmpty(), onClick = { exportZip(zh) })
                        if (state.issueStatus.isNotBlank()) YSummary(state.issueStatus)
                        if (state.evidenceStatus.isNotBlank()) YSummary(state.evidenceStatus)
                    }
                    } else {
                    YSection(tr(zh, "Analysis overview", "分析概览")) {
                        val errors = state.logEntries.count { it.level == YHostedLogLevel.ERROR }
                        val warnings = state.logEntries.count { it.level == YHostedLogLevel.WARN }
                        val infos = state.logEntries.count { it.level == YHostedLogLevel.INFO }
                        val debugs = state.logEntries.count { it.level == YHostedLogLevel.DEBUG }
                        val verboses = state.logEntries.count { it.level == YHostedLogLevel.VERBOSE }
                        if (state.logEntries.isNotEmpty()) {
                            YHostedBarChart(
                                values = listOf(verboses, debugs, infos, warnings, errors).map { it.toFloat() },
                                labels = listOf("V $verboses", "D $debugs", "I $infos", "W $warnings", "E $errors")
                            )
                        }
                    }
                    YSection(tr(zh, "Issues (tap for details)", "问题列表（点击查看详情）")) {
                        if (state.issues.isEmpty()) YHostedEmptyState(title = tr(zh, "No issues detected yet", "尚未检测到问题"), summary = tr(zh, "Crashes, ANR and hook failures appear after collection", "采集日志后在此显示崩溃、ANR 与 Hook 异常"))
                        else YHostedRichList(state.issues.take(80).map { issue ->
                            val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(issue.timestamp()))
                            com.yagay.common.hosted.YHostedListItem("[${issue.severity()}] ${issue.title()}", "${issue.category()} · $time", issue.severity())
                        }, onItemClick = { index -> issueDetail = state.issues.getOrNull(index) })
                    }
                    if (state.logEntries.isNotEmpty()) {
                        YSection(tr(zh, "Logcat", "Logcat")) { YHostedLogcatView(state.logEntries) }
                    }
                    if (state.evidenceItems.isNotEmpty()) {
                        YSection(tr(zh, "Root evidence", "Root 证据")) { YHostedEvidenceView(state.evidenceItems) }
                    }
                    }
                }
                2 -> YPage {
                    if (state.reportStatus.isNotBlank()) YHostedBanner(text = state.reportStatus, tone = YHostedTone.INFO)
                    YSection(tr(zh, "Local monitor sessions", "本地监控会话")) {
                        if (state.localSessions.isEmpty()) YHostedEmptyState(title = tr(zh, "No local sessions", "暂无本地会话"), summary = tr(zh, "Start and stop live monitor to save one", "启动并停止实时监控后可保存会话"))
                        else YHostedRichList(state.localSessions.map { (name, summary) ->
                            YHostedListItem(name, summary, icon = "archive")
                        }, onItemClick = { index -> state.localSessions.getOrNull(index)?.let { localSessionAction = it } })
                    }
                    YSection(tr(zh, "Diagnostic reports", "诊断报告")) {
                        YSummary(tr(zh, "Export destination, session size and previous-process log option are configured in Settings.", "导出位置、会话大小与历史进程日志选项已在“设置”页配置。"))
                        YHostedActionRow(tr(zh, "Refresh", "刷新"), icon = "refresh", onClick = { readReport(zh, previous) })
                        YHostedActionRow(tr(zh, "Export current text report", "导出当前文本报告"), icon = "download", enabled = state.reportReady, onClick = { exportReport(zh, state.report) })
                    }
                    if (state.report.isNotBlank()) {
                        YSection(tr(zh, "Report", "报告")) { YHostedLogView(state.report) }
                    } else {
                        YHostedEmptyState(title = tr(zh, "No report yet", "暂无报告"), summary = tr(zh, "Collect logs or refresh the report first", "先采集日志或刷新报告"))
                    }
                }
                4 -> YPage {
                    if (state.reportStatus.isNotBlank()) YHostedBanner(text = state.reportStatus, tone = YHostedTone.INFO)
                    YSection(tr(zh, "Export & storage", "导出与存储")) {
                        YSummary(tr(zh,
                            "YDiag collects and exports only on this device. Full logs may contain app paths, URLs and system state. Enable privacy redaction in the live monitor to mask URLs, emails, tokens and paths before saving sessions; check the recipient before sharing a diagnostic package.",
                            "YDiag 只在本机采集与导出。完整日志可能包含应用路径、URL 与系统状态。可在实时监控中开启隐私脱敏，在保存会话前遮蔽 URL、邮箱、令牌与路径；分享诊断包前请确认接收方。"))
                        YHostedChoiceRow(
                            tr(zh, "Export mode", "导出模式"),
                            listOf(tr(zh, "Download/YDiag (MediaStore)", "Download/YDiag（媒体库）"), tr(zh, "Custom folder (SAF)", "自定义目录（SAF）")),
                            if (exportMode == "custom") 1 else 0,
                            onSelect = { index -> exportMode = if (index == 1) "custom" else "download" }
                        )
                        YHostedActionRow(tr(zh, "Max session size (bytes)", "最大会话大小（字节）"), icon = "edit", value = maxSessionBytes, onClick = { maxSizePrompt = true })
                        YHostedSwitchRow(tr(zh, "Include previous process logs", "包括历史进程日志"), previous, { previous = it })
                        YHostedActionRow(tr(zh, "Save export settings", "保存导出设置"), icon = "save", tone = YHostedTone.SUCCESS, onClick = {
                            val cap = (maxSessionBytes.toIntOrNull() ?: 262144).coerceIn(32768, 4 * 1024 * 1024).toString()
                            maxSessionBytes = cap
                            saveSettings(mapOf("exportMode" to exportMode, "maxSessionBytes" to cap.toInt(), "previousProcesses" to previous)) { result ->
                                ui.update { it.copy(reportStatus = if (result == "saved") tr(zh, "Export settings saved", "导出设置已保存") else tr(zh, "Save failed", "保存失败")) }
                            }
                        })
                    }
                    YSection(tr(zh, "Backup & reports", "备份与报告")) {
                        YHostedActionRow(tr(zh, "Export current text report", "导出当前文本报告"), icon = "download", enabled = state.reportReady, onClick = { exportReport(zh, state.report) })
                        YHostedActionRow(tr(zh, "Export diagnostic package (ZIP)", "导出诊断包 (ZIP)"), icon = "download", enabled = state.reportReady || state.issues.isNotEmpty(), onClick = { exportZip(zh) })
                    }
                    YSection(tr(zh, "Danger zone", "危险操作")) {
                        YSummary(tr(zh, "Restoring defaults clears target packages, observer options, per-app overrides and export preferences.", "恢复默认设置会清空目标进程、观察项、每应用独立配置与导出偏好。"))
                        YHostedActionRow(tr(zh, "Restore default settings", "恢复默认设置"), icon = "restore", tone = YHostedTone.WARNING, onClick = { confirmRestoreDefaults = true })
                    }
                }
                3 -> YPage {
                    if (state.hostStatus.isNotBlank()) YHostedBanner(text = state.hostStatus, tone = YHostedTone.INFO)
                    YSection(tr(zh, "YPlugs host capabilities", "YPlugs 宿主能力")) {
                        YSummary(tr(zh, "Perfetto capture and persistent sessions run in the YPlugs host", "Perfetto 采集与持久化会话由 YPlugs 宿主代为执行"))
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "host", tr(zh, "Host operations", "宿主操作"), tr(zh, "Perfetto and persistent sessions", "Perfetto 与持久化会话"),
                                    listOf(
                                        YHostedListItem(tr(zh, "Host Perfetto capture (10s)", "宿主 Perfetto 采集（10 秒）"), tr(zh, "Run performance capture in host", "在宿主进程执行性能采样"), icon = "play"),
                                        YHostedListItem(tr(zh, "Save current report to host session", "保存当前报告到宿主会话"), tr(zh, "Persist the current report", "持久化当前报告文本"), icon = "save"),
                                        YHostedListItem(tr(zh, "List host sessions", "查看宿主会话列表"), tr(zh, "Browse and load saved sessions", "浏览并读取已保存会话"), icon = "list"),
                                        YHostedListItem(tr(zh, "Start continuous Perfetto session (300s)", "启动持续 Perfetto 会话（300 秒）"), tr(zh, "Background perfetto process", "后台 perfetto 进程"), icon = "play"),
                                        YHostedListItem(tr(zh, "Stop continuous Perfetto session", "停止持续 Perfetto 会话"), tr(zh, "Stop background trace", "停止后台跟踪"), icon = "pause"),
                                        YHostedListItem(tr(zh, "Continuous Perfetto status", "持续 Perfetto 状态"), tr(zh, "Check PID and trace size", "检查 PID 与跟踪大小"), icon = "status")
                                    )
                                )
                            ),
                            onItemClick = { _, index ->
                                when (index) {
                                    0 -> hostCall(zh, "diag.perfetto", JSONObject().put("action", "capture").put("seconds", 10)) { response ->
                                        if (response.optBoolean("ok")) tr(zh, "Host capture complete: ", "宿主采集完成：") + response.optString("status") +
                                            " · " + response.optLong("traceBytes") + " B · " + response.optString("tracePath")
                                        else tr(zh, "Host capture failed: ", "宿主采集失败：") + response.optString("status") + " " + response.optString("reason")
                                    }
                                    1 -> sessionPrompt = true
                                    2 -> { listSessions(zh); sessionList = true }
                                    3 -> hostCall(zh, "diag.perfetto", JSONObject().put("action", "start").put("seconds", 300)) { response ->
                                        if (response.optBoolean("ok")) tr(zh, "Continuous Perfetto started: ", "持续 Perfetto 已启动：") + response.optString("tracePath") + " · pid=" + response.optLong("pid")
                                        else tr(zh, "Continuous Perfetto failed: ", "持续 Perfetto 启动失败：") + response.optString("status") + " " + response.optString("reason")
                                    }
                                    4 -> hostCall(zh, "diag.perfetto", JSONObject().put("action", "stop")) { response ->
                                        if (response.optBoolean("ok")) tr(zh, "Continuous Perfetto stopped: ", "持续 Perfetto 已停止：") + response.optString("tracePath") + " · " + response.optLong("traceBytes") + " B"
                                        else tr(zh, "Stop failed: ", "停止失败：") + response.optString("status")
                                    }
                                    5 -> hostCall(zh, "diag.perfetto", JSONObject().put("action", "status")) { response ->
                                        tr(zh, "Perfetto running=", "Perfetto 运行=") + response.optBoolean("running") + " · pid=" + response.optLong("pid") + " · " + response.optLong("traceBytes") + " B · " + response.optString("tracePath")
                                    }
                                }
                            }
                        )
                    }
                    if (state.hostJson.isNotBlank()) {
                        YSection(tr(zh, "Host response", "宿主响应")) { YHostedJsonTreeView(state.hostJson) }
                    }

                }
                else -> Unit

            }
        }

        if (confirmRestoreDefaults) {
            YHostedConfirmDialog(
                title = tr(zh, "Restore default settings?", "恢复默认设置？"),
                message = tr(zh, "This clears target packages, observer options, per-app overrides and export preferences.", "将清空目标进程、观察项、每应用独立配置与导出偏好。"),
                danger = true,
                onConfirm = {
                    confirmRestoreDefaults = false
                    targets = ""
                    val defaults = mapOf(
                        "lifecycle" to true, "intent" to false, "webview" to false,
                        "network" to false, "file_io" to false, "method_trace" to false,
                        "stack_trace" to false, "hook_health" to false,
                        "logcat" to true, "crash" to true, "events" to false,
                        "process" to true, "exit_info" to true, "anr" to true,
                        "tombstone" to true, "memory" to false, "selinux" to false,
                        "kernel" to false, "lsposed_status" to true,
                        "binder" to false, "perfetto" to false, "root_module" to false,
                        "lsposed_log" to false, "native" to false
                    )
                    defaults.forEach { (k, v) -> options[k] = v }
                    deepMode = "auto"
                    previous = false
                    exportMode = "download"
                    maxSessionBytes = "262144"
                    monitoredOnly = false
                    privacyRedact = false
                    perApp = ""
                    persistAll()
                },
                onDismiss = { confirmRestoreDefaults = false }
            )
        }
        if (editTargets) {
            YHostedPromptDialog(
                title = tr(zh, "Diagnostic targets", "诊断目标"),
                initial = targets,
                hint = tr(zh, "package or package:process, comma separated", "包名或 包名:进程，逗号分隔"),
                onSave = { value ->
                    targets = value
                    editTargets = false
                },
                onDismiss = { editTargets = false }
            )
        }
        if (maxSizePrompt) {
            YHostedPromptDialog(
                title = tr(zh, "Max session size (bytes)", "最大会话大小（字节）"),
                initial = maxSessionBytes,
                hint = "32768 – 4194304",
                onSave = { raw ->
                    maxSizePrompt = false
                    val value = raw.trim().toIntOrNull()
                    if (value == null || value !in 32768..4194304) ui.update { it.copy(reportStatus = tr(zh, "Invalid session size", "会话大小无效")) }
                    else maxSessionBytes = value.toString()
                },
                onDismiss = { maxSizePrompt = false }
            )
        }
        perAppPicker?.let { apps ->
            YHostedSearchableMultiPicker(
                options = apps,
                selected = if (perAppPkg.isBlank()) emptySet() else setOf(perAppPkg),
                onApply = { selected -> perAppPkg = selected.firstOrNull().orEmpty(); perAppPicker = null },
                onDismiss = { perAppPicker = null }
            )
        }
        localSessionAction?.let { (name, summary) ->
            YHostedActionSheet(
                title = name,
                items = listOf(
                    com.yagay.common.hosted.YHostedAction(tr(zh, "Load local session", "载入本地会话"), "archive", YHostedTone.ACCENT, true, Runnable {
                        localSessionAction = null; loadLocalSession(zh, name)
                    }),
                    com.yagay.common.hosted.YHostedAction(tr(zh, "Delete local session", "删除本地会话"), "close", YHostedTone.DANGER, true, Runnable {
                        localSessionAction = null; deleteLocalSession(zh, name)
                    })
                ),
                onDismiss = { localSessionAction = null }
            )
        }
        pickApps?.let { apps ->
            YHostedSearchableMultiPicker(
                options = apps,
                selected = targets.split(Regex("[,;\\s]+")).filter { it.isNotBlank() }.toSet(),
                onApply = { selected ->
                    targets = selected.joinToString(",")
                    pickApps = null
                },
                onDismiss = { pickApps = null }
            )
        }
        if (presetSheet) {
            val presets = listOf(
                tr(zh, "Quick (recommended)", "快速排查（推荐）") to "logcat,crash,exit_info,anr,process,lsposed_status,hook_health,tombstone",
                tr(zh, "Crash investigation", "崩溃排查") to "logcat,crash,exit_info,anr,process,tombstone,native,lsposed_status",
                tr(zh, "Hook investigation", "Hook 排查") to "logcat,process,lsposed_status,hook_health,lifecycle,intent,lsposed_log",
                tr(zh, "WebView investigation", "WebView 排查") to "logcat,crash,exit_info,process,lsposed_status,hook_health,lifecycle,intent,webview,network",
                tr(zh, "Freeze investigation", "卡顿冻结") to "logcat,anr,exit_info,process,memory,perfetto,binder",
                tr(zh, "Root investigation", "Root 排查") to "logcat,crash,exit_info,process,kernel,selinux,root_module,lsposed_log,lsposed_status",
                tr(zh, "Everything", "完整采集") to "logcat,crash,events,lifecycle,intent,webview,network,file_io,method_trace,stack_trace,hook_health,process,exit_info,anr,tombstone,native,memory,selinux,kernel,binder,perfetto,root_module,lsposed_log,lsposed_status",
                tr(zh, "Disable all", "全部关闭") to ""
            )
            YHostedActionSheet(
                title = tr(zh, "Diagnostic preset", "诊断预设"),
                items = presets.map { (label, list) ->
                    com.yagay.common.hosted.YHostedAction(label, null, YHostedTone.ACCENT, true, Runnable {
                        val enabled = list.split(",").filter { it.isNotEmpty() }.toSet()
                        options.keys.forEach { key -> options[key] = key in enabled }
                    })
                },
                onDismiss = { presetSheet = false }
            )
        }
        issueDetail?.let { issue ->
            val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(issue.timestamp()))
            val message = if (zh) "级别：${issue.severity()}\n类别：${issue.category()}\n时间：$time"
                else "Severity: ${issue.severity()}\nCategory: ${issue.category()}\nTime: $time"
            YHostedResultPanel(title = issue.title(), message = message, details = issue.detail(), onDismiss = { issueDetail = null })
        }
        if (sessionPrompt) {
            YHostedPromptDialog(
                title = tr(zh, "Session name", "会话名称"),
                initial = "session-" + System.currentTimeMillis(),
                hint = tr(zh, "alnum ._-", "字母数字 ._-"),
                onSave = { raw ->
                    sessionPrompt = false
                    if (state.report.isEmpty()) {
                        ui.update { it.copy(hostStatus = tr(zh, "Collect a report first", "请先采集报告")) }
                    } else {
                        var name = raw.replace(Regex("[^A-Za-z0-9_.-]"), "-")
                        if (name.isEmpty()) name = "session-" + System.currentTimeMillis()
                        name = name.take(48)
                        val report = state.report.take(8000)
                        hostCall(zh, "diag.sessions", JSONObject().put("action", "save").put("name", name).put("report", report)) { response ->
                            if (response.optBoolean("ok")) tr(zh, "Saved to host session: ", "已保存到宿主会话：") + response.optString("name")
                            else tr(zh, "Save failed: ", "保存失败：") + response.optString("status")
                        }
                    }
                },
                onDismiss = { sessionPrompt = false }
            )
        }
        if (sessionList) {
            YHostedActionSheet(
                title = tr(zh, "Host sessions", "宿主会话"),
                items = state.sessions.map { (name, label) ->
                    com.yagay.common.hosted.YHostedAction(label, null, YHostedTone.ACCENT, true, Runnable {
                        sessionList = false
                        loadSession(zh, name)
                    })
                } + listOf(com.yagay.common.hosted.YHostedAction(tr(zh, "Refresh", "刷新"), "refresh", YHostedTone.ACCENT, true, Runnable { listSessions(zh) })),
                onDismiss = { sessionList = false }
            )
        }
    }

    private fun logLevel(level: String?): YHostedLogLevel = when (level) {
        "E", "F" -> YHostedLogLevel.ERROR
        "W" -> YHostedLogLevel.WARN
        "D" -> YHostedLogLevel.DEBUG
        "V" -> YHostedLogLevel.VERBOSE
        else -> YHostedLogLevel.INFO
    }

    private fun logTime(millis: Long): String = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(millis))
}
