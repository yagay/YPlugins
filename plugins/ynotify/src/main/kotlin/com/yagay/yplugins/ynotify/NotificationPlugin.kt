package com.yagay.yplugins.ynotify

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import com.yagay.common.hosted.YHostedAction
import com.yagay.common.hosted.YHostedAccordionSection
import com.yagay.common.hosted.YHostedFilterChip
import com.yagay.common.hosted.YHostedLogEntry
import com.yagay.common.hosted.YHostedLogLevel
import com.yagay.common.hosted.YHostedMetric
import com.yagay.common.hosted.YHostedNavItem
import com.yagay.common.hosted.YHostedListItem
import com.yagay.common.hosted.YHostedPickerOption
import com.yagay.common.hosted.YHostedTone
import com.yagay.common.sdk.YCommon
import com.yagay.common.sdk.concurrent.YTaskScope
import com.yagay.common.sdk.config.YConfigStore
import com.yagay.common.sdk.plugin.YPluginProtocol
import com.yagay.common.sdk.plugin.hosted.YHostedPluginAccess
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext
import com.yagay.common.sdk.plugin.hosted.YHostedTargetSpec
import com.yagay.common.services.hosted.YHostedServices
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.TreeMap
import java.util.TreeSet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/** Hosted notification history; no independent Android service, APK or LSPosed entry. */
class NotificationPlugin : com.yagay.common.compose.YHostedComposePlugin, SplittablePlugin {
    private data class UiState(
        val status: String = "",
        val rules: String = "",
        val rows: List<NotificationHistory.Row> = emptyList(),
        val appRows: List<Array<String>> = emptyList(),
        val appSummary: String = "",
        val diagnostic: String = "",
        val kindSummary: String = "",
        val hookStatus: String = "",
        val total: Long = 0,
        val dropped: Int = 0
    )

    private val active = AtomicBoolean()
    private val dropped = AtomicInteger()
    private var common: YCommon? = null
    private var services: YHostedServices? = null
    private var config: YConfigStore? = null
    private var worker: YTaskScope? = null
    private var history: NotificationHistory? = null
    private var capture: AutoCloseable? = null
    private var uiFeed: AutoCloseable? = null
    private var pendingExport: AutoCloseable? = null
    private var application: Context? = null
    private val captureEpoch = AtomicLong()
    private val lastEntryAt = AtomicLong(0)
    private val captureGaps = AtomicInteger(0)
    private val lastError = AtomicReference("")
    private val traceSeen = ConcurrentHashMap<String, Long>()
    private var traceScope: CoroutineScope? = null
    private val ui = MutableStateFlow(UiState())

    override fun start(application: Context, common: YCommon, access: YHostedPluginAccess): AutoCloseable =
        attach(application, HostedPluginHost("ynotify", common, access, application))

    private lateinit var pluginHost: PluginHost

    override fun attach(application: Context, host: PluginHost): AutoCloseable {
        pluginHost = host
        pluginHost.log("INFO", "Plugin attached")

        this.application = application
        this.common = host.common
        services = host.services
        config = services!!.config("ynotify", mapOf(
            "capture" to false, "allApps" to false, "packages" to "", "content" to false, "retention" to 90,
            "ignoredPackages" to "", "redactedPackages" to "", "uiHooks" to false, "hideClipboardOverlay" to false,
            "popupCapture" to false
        ))
        history = NotificationHistory(application)
        worker = YTaskScope("ynotify", 1, 256)
        active.set(true)
        traceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        traceScope?.launch {
            while (isActive && active.get()) {
                try { pollHookTrace() } catch (_: Exception) { }
                delay(2500)
            }
        }
        try {
            applyCapture()
        } catch (error: Exception) {
            active.set(false); worker?.close(); history?.close(); throw error
        } catch (error: LinkageError) {
            active.set(false); worker?.close(); history?.close(); throw error
        }
        renderRules()
        try {
            worker?.submit {
                try { history?.repairDetails() } catch (_: Exception) { }
                null
            }
        } catch (_: RuntimeException) { }
        return AutoCloseable { active.set(false); stopCapture(); traceScope?.cancel(); worker?.close(); history?.close() }
    }

    private fun packages(raw: String): Set<String> {
        val list = TreeSet<String>()
        for (part in raw.split(Regex("[,;\\s]+"))) {
            if (part.isEmpty()) continue
            if (!YPluginProtocol.validPackage(part)) throw IllegalArgumentException("package name")
            list.add(part)
        }
        if (list.size > 512) throw IllegalArgumentException("package count")
        return list
    }

    @Synchronized
    private fun stopCapture() {
        captureEpoch.incrementAndGet()
        val old = capture
        val oldUi = uiFeed
        capture = null
        uiFeed = null
        if (old != null) try { old.close() } catch (_: Exception) { }
        if (oldUi != null) try { oldUi.close() } catch (_: Exception) { }
    }

    @Synchronized
    private fun applyCapture() {
        stopCapture()
        val svc = services ?: return
        val store = config ?: return
        val values = store.snapshot().values()
        if (!active.get() || !values.flag("capture", false)) return
        val rules = NotificationAppRules(packages(values.text("ignoredPackages", "")), packages(values.text("redactedPackages", "")))
        val epoch = captureEpoch.get()
        val scope = worker ?: return
        capture = svc.subscribeNotifications(
            packages(values.text("packages", "")),
            values.flag("allApps", false),
            values.flag("content", false)
        ) { entry ->
            if (!active.get() || captureEpoch.get() != epoch) return@subscribeNotifications
            val previous = lastEntryAt.getAndSet(entry.observedAt())
            if (previous > 0L && entry.observedAt() - previous > 120_000L) captureGaps.incrementAndGet()
            val allowed = rules.apply(entry) ?: return@subscribeNotifications
            try {
                scope.submit {
                    if (active.get() && captureEpoch.get() == epoch) {
                        try { history?.add(allowed, store.snapshot().values().integer("retention", 90)) }
                        catch (e: Exception) { dropped.incrementAndGet(); lastError.set(e.javaClass.simpleName); common?.log(5, "ynotify.history_write_failed", null); pluginHost.log("ERROR", "history_write_failed ${e.javaClass.simpleName}") }
                    }
                    null
                }
            } catch (_: RuntimeException) { dropped.incrementAndGet(); lastError.set("worker_busy") }
        }
        if (values.flag("uiHooks", false) && svc.capabilityGranted("host_events") && svc.capabilityGranted("accessibility")) {
            try {
                uiFeed = svc.events().subscribe("accessibility") { event ->
                    if (!active.get() || captureEpoch.get() != epoch) return@subscribe
                    val pkg = event.source()
                    val kind = event.code()
                    if (!YPluginProtocol.validPackage(pkg)) return@subscribe
                    if (rules.ignored().contains(pkg)) return@subscribe
                    try {
                        scope.submit {
                            if (active.get() && captureEpoch.get() == epoch) {
                                try {
                                    val texts = ArrayList<String>()
                                    val classes = ArrayList<String>()
                                    var connected = false
                                    try {
                                        connected = svc.accessibility().connected()
                                        if (connected) {
                                            val roots = svc.accessibility().windowRoots()
                                            for (root in roots.take(8)) {
                                                if (classes.size < 30) classes.add(root.className())
                                                if (texts.size < 30) {
                                                    val text = root.text().trim()
                                                    if (text.isNotEmpty()) texts.add(text.take(200))
                                                    val desc = root.description().trim()
                                                    if (desc.isNotEmpty()) texts.add(desc.take(200))
                                                }
                                            }
                                        }
                                    } catch (_: Exception) { }
                                    val detail = NotificationDetail.uiDetail(application, pkg, kind, event.observedAt(), texts, classes, connected)
                                    history?.addUi(pkg, kind, event.observedAt(), store.snapshot().values().integer("retention", 90), detail.toString())
                                }
                                catch (e: Exception) { dropped.incrementAndGet(); lastError.set(e.javaClass.simpleName); common?.log(5, "ynotify.ui_write_failed", null); pluginHost.log("ERROR", "ui_write_failed ${e.javaClass.simpleName}") }
                            }
                            null
                        }
                    } catch (_: RuntimeException) { dropped.incrementAndGet() }
                }
            } catch (_: RuntimeException) { uiFeed = null }
        }
    }

    private fun renderRules() {
        val v = config?.snapshot()?.values() ?: return
        val ignored = v.text("ignoredPackages", "")
        val redacted = v.text("redactedPackages", "")
        ui.update { it.copy(rules = "Paused: ${ignored.ifEmpty { "none" }}\nMetadata only: ${redacted.ifEmpty { "none" }}") }
    }

    private fun updateAppRule(pkg: String, mode: String, zh: Boolean) {
        if (!YPluginProtocol.validPackage(pkg)) {
            ui.update { it.copy(status = if (zh) "请输入有效的应用包名" else "Enter a valid application package") }
            return
        }
        val scope = worker ?: return
        val store = config ?: return
        try {
            scope.submit {
                try {
                    if (!active.get()) return@submit null
                    val old = store.refresh()
                    val ignored = packages(old.values().text("ignoredPackages", "")).toMutableSet()
                    val redacted = packages(old.values().text("redactedPackages", "")).toMutableSet()
                    when (mode) {
                        "ignore" -> { ignored.add(pkg); redacted.remove(pkg) }
                        "redact" -> { redacted.add(pkg); ignored.remove(pkg) }
                        else -> { ignored.remove(pkg); redacted.remove(pkg) }
                    }
                    val ignoredText = ignored.joinToString(",")
                    val redactedText = redacted.joinToString(",")
                    if (ignored.size > 512 || redacted.size > 512 || ignoredText.length > 8192 || redactedText.length > 8192)
                        throw IllegalArgumentException("app rule limit")
                    if (store.patch(old.revision(), mapOf("ignoredPackages" to ignoredText, "redactedPackages" to redactedText)) == YConfigStore.Result.STALE)
                        throw IllegalStateException("settings changed")
                    applyCapture()
                    renderRules()
                    ui.update {
                        it.copy(status = when (mode) {
                            "ignore" -> if (zh) "已暂停此应用采集" else "Capture paused for this app"
                            "redact" -> if (zh) "此应用仅保留元数据" else "Metadata only for this app"
                            else -> if (zh) "已恢复此应用采集" else "Capture resumed for this app"
                        })
                    }
                } catch (_: Exception) {
                    ui.update { it.copy(status = if (zh) "无法保存应用规则" else "Could not save app rule") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun saveCaptureSettings(zh: Boolean, on: Boolean, all: Boolean, content: Boolean, packages: String, retention: Int,
                                    uiHooks: Boolean, hideClipboard: Boolean, popupCapture: Boolean) {
        val scope = worker ?: return
        val store = config ?: return
        val names: String
        try {
            val selected = packages(packages)
            if (on && !all && selected.isEmpty()) throw IllegalArgumentException()
            names = selected.joinToString(",")
            if (names.length > 8192) throw IllegalArgumentException()
        } catch (_: IllegalArgumentException) {
            ui.update { it.copy(status = if (zh) "请选择有效应用包名或明确启用所有应用" else "Select valid packages or explicitly enable all apps") }
            return
        }
        captureEpoch.incrementAndGet()
        try {
            scope.submit {
                try {
                    val old = store.refresh()
                    if (store.patch(old.revision(), mapOf(
                            "capture" to on, "allApps" to all, "content" to content, "packages" to names,
                            "retention" to retention, "uiHooks" to uiHooks, "hideClipboardOverlay" to hideClipboard,
                            "popupCapture" to popupCapture
                        )) == YConfigStore.Result.STALE) throw IllegalStateException("settings busy")
                    applyCapture()
                    history?.prune(retention)
                    if (services?.capabilityGranted("host_events") == true)
                        services?.events()?.publish("ynotify", YHostedTargetContext.REFRESH_TOPIC, "changed")
                    ui.update { it.copy(status = if (zh) "采集设置已保存" else "Capture settings saved") }
                } catch (_: Exception) {
                    ui.update { it.copy(status = if (zh) "无法保存设置" else "Could not save settings") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    override fun targetHooks(): List<YHostedTargetSpec> {
        val v = config?.snapshot()?.values() ?: return emptyList()
        val ui = v.flag("uiHooks", false)
        val popup = v.flag("popupCapture", false)
        val hideClipboard = v.flag("hideClipboardOverlay", false)
        if (!v.flag("capture", false) || (!ui && !popup && !hideClipboard)) return emptyList()
        val out = ArrayList<YHostedTargetSpec>()
        if (ui || popup) {
            val systemServer = TreeMap<String, String>()
            systemServer["enabled"] = "true"; systemServer["scope"] = "system_server"
            out.add(YHostedTargetSpec("android", "system_server", NotifyTarget::class.java.name, systemServer))
        }
        if (ui || popup || hideClipboard) {
            val systemUi = TreeMap<String, String>()
            systemUi["enabled"] = "true"; systemUi["scope"] = "systemui"
            systemUi["hideClipboardOverlay"] = hideClipboard.toString()
            systemUi["popupCapture"] = popup.toString()
            out.add(YHostedTargetSpec("com.android.systemui", "com.android.systemui", NotifyTarget::class.java.name, systemUi))
        }
        if (ui) try {
            var added = 0
            for (pkg in packages(v.text("packages", ""))) {
                if (added >= 16) break
                val target = TreeMap<String, String>()
                target["enabled"] = "true"; target["scope"] = "app"
                out.add(YHostedTargetSpec(pkg, pkg, NotifyTarget::class.java.name, target))
                added++
            }
        } catch (_: IllegalArgumentException) { }
        return out
    }

    private fun preview(text: String) = if (text.length > 180) text.substring(0, 180) + "…" else text

    private fun pollHookTrace() {
        if (!active.get()) return
        val svc = services ?: return
        val hist = history ?: return
        val store = config ?: return
        if (svc.permissions().root() != "authorized") return
        val result = runCatching { svc.runRoot("logcat -d -t 200 -s YNotifyTrace:I", 6, 64 * 1024, false) }.getOrNull() ?: return
        if (!result.ok()) return
        val now = System.currentTimeMillis()
        var latest = ""
        for (line in result.output().lineSequence()) {
            val start = line.indexOf('{')
            if (start < 0 || !line.contains("YNotifyTrace")) continue
            val json = runCatching { JSONObject(line.substring(start)) }.getOrNull() ?: continue
            val pkg = json.optString("pkg").takeIf { it.isNotBlank() } ?: "com.android.systemui"
            val code = json.optString("code").takeIf { it.isNotBlank() } ?: continue
            val ts = json.optLong("ts", now).takeIf { it > 0 } ?: now
            val key = "$pkg|$code|$ts"
            if (traceSeen.putIfAbsent(key, ts) != null) continue
            if (traceSeen.size > 256) {
                val cutoff = now - 300_000L
                traceSeen.entries.removeIf { it.value < cutoff }
            }
            latest = "$code · $pkg · ${DateFormat.getDateTimeInstance().format(Date(ts))}"
            val detail = JSONObject().put("packageName", pkg).put("event", code).put("observedAt", ts)
                .put("hookTrace", true).put("classificationSource", "target-hook-v2")
            runCatching { hist.addUi(pkg, code, ts, store.snapshot().values().integer("retention", 90), detail.toString()) }
        }
        if (latest.isNotEmpty()) ui.update { it.copy(hookStatus = "Last hook event: $latest") }
    }

    private fun rebindListener(zh: Boolean) {
        val app = application ?: return
        val ok = runCatching {
            android.service.notification.NotificationListenerService.requestRebind(
                ComponentName(app.packageName, "com.yagay.common.services.hosted.YHostedNotificationService"))
        }.isSuccess
        ui.update { it.copy(status = if (ok) (if (zh) "已请求系统重新绑定通知监听服务" else "Listener rebind requested") else (if (zh) "重新绑定请求失败" else "Listener rebind failed")) }
    }

    private fun validateHooks(zh: Boolean) {
        val scope = worker ?: return
        val svc = services ?: return
        try {
            scope.submit {
                val hooks = runCatching { targetHooks() }.getOrNull().orEmpty()
                val response = pluginHost.call("notify.scope", JSONObject().put("action", "status"))
                val text = buildString {
                    append(if (zh) "已配置 Hook 目标：" else "Configured hook targets: ").append(hooks.size).append('\n')
                    hooks.take(20).forEach { append("· ").append(it.targetPackage()).append(" → ").append(it.process()).append('\n') }
                    if (response.optBoolean("ok")) {
                        append(if (zh) "LSPosed 已连接：" else "LSPosed connected: ").append(response.optBoolean("connected", false)).append('\n')
                        append("scope: ").append(response.optJSONArray("scope")?.toString().orEmpty()).append('\n')
                        append("desired: ").append(response.optJSONArray("desired")?.toString().orEmpty()).append('\n')
                        append("running: ").append(response.optJSONArray("running")?.toString().orEmpty()).append('\n')
                    } else append(if (zh) "作用域状态不可用：" else "Scope status unavailable: ").append(response.optString("status")).append(' ').append(response.optString("reason"))
                }
                ui.update { it.copy(hookStatus = text, status = if (zh) "Hook 活动校验完成" else "Hook validation complete") }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun rootDiagnostics(zh: Boolean, kind: String) {
        val scope = worker ?: return
        val svc = services ?: return
        try {
            scope.submit {
                val text = if (svc.permissions().root() != "authorized") {
                    (if (zh) "Root 未授权，无法执行：" else "Root not authorized for: ") + kind
                } else {
                    val command = when (kind) {
                        "logcat" -> "logcat -d -t 500 -v threadtime | tail -n 500"
                        "scope" -> "echo root=$(id -u); ls -ld /data/adb/lspd /data/adb/modules 2>/dev/null; getprop ro.build.version.sdk; getprop ro.product.model"
                        else -> "id; getprop ro.build.version.sdk"
                    }
                    val result = runCatching { svc.runRoot(command, 12, 160 * 1024, false) }.getOrNull()
                    if (result != null && result.ok()) result.output().take(32000) else "root command failed: ${result?.status()}"
                }
                ui.update { it.copy(diagnostic = text) }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun loadHistory(zh: Boolean, page: Int, query: String, pkg: String, kind: String, sinceMs: Long, eventFilter: String,
                            statusFilter: String = "all", presentationFilter: String = "all") {
        if (!active.get()) return
        val scope = worker ?: return
        val hist = history ?: return
        val svc = services ?: return
        try {
            scope.submit {
                try {
                    val result = hist.latest(query, pkg, page, sinceMs, eventFilter, kind, statusFilter, presentationFilter)
                    val summary = hist.appSummary(12)
                    val total = hist.count()
                    val range = hist.range()
                    val kinds = hist.kindCounts()
                    val format = DateFormat.getDateTimeInstance()
                    val summaryText = if (summary.isEmpty()) (if (zh) "应用统计：暂无" else "Apps: none")
                    else (if (zh) "应用统计：" else "Apps: ") + summary.joinToString(" | ") { "${it[0]} ×${it[1]}" }
                    val kindsText = kinds.entries.joinToString(" · ") { "${it.key} ${it.value}" }
                    val v = config?.snapshot()?.values()
                    val diag = StringBuilder()
                    diag.append(if (zh) "监听权限：" else "Listener: ").append(if (svc.notificationListenerAuthorized()) (if (zh) "已授权" else "authorized") else (if (zh) "未授权" else "not authorized"))
                    diag.append(" · ").append(if (zh) "历史采集：" else "Capture: ").append(if (v?.flag("capture", false) == true) (if (zh) "开启" else "on") else (if (zh) "关闭" else "off"))
                    diag.append(" · ").append(if (zh) "正文保存：" else "Content: ").append(if (v?.flag("content", false) == true) (if (zh) "开启" else "on") else (if (zh) "关闭" else "off"))
                    diag.append(" · ").append(if (zh) "保留天数：" else "Retention: ").append(if (v?.integer("retention", 90) == 0) (if (zh) "永久" else "forever") else "${v?.integer("retention", 90) ?: 90}d")
                    diag.append(" · ").append(if (zh) "界面事件观测：" else "UI observer: ").append(if (uiFeed != null) (if (zh) "已订阅" else "subscribed") else (if (zh) "未启用" else "off"))
                    diag.append(" · ").append(if (zh) "无障碍能力：" else "Accessibility: ").append(if (svc.permissions().accessibility()) (if (zh) "已授权" else "granted") else (if (zh) "未授权" else "denied"))
                    diag.append("\n").append(if (zh) "总记录：" else "Total rows: ").append(total)
                    if (range[1] > 0) diag.append(" · ").append(if (zh) "最早 " else "oldest ").append(format.format(Date(range[0])))
                        .append(" · ").append(if (zh) "最新 " else "latest ").append(format.format(Date(range[1])))
                    if (kindsText.isNotEmpty()) diag.append("\n").append(if (zh) "类型分布：" else "Kinds: ").append(kindsText)
                    diag.append("\n").append(if (zh) "数据库：" else "Database: ").append(hist.sizeBytes() / 1024).append(" KiB")
                        .append(" · ").append(if (zh) "采集丢弃：" else "Capture drops: ").append(dropped.get())
                    val lastAt = lastEntryAt.get()
                    diag.append("\n").append(if (zh) "监听状态：" else "Listener state: ").append(if (svc.notificationListenerAuthorized()) "authorized" else "not_authorized")
                        .append(" · ").append(if (zh) "最后回调：" else "last callback: ").append(if (lastAt > 0) format.format(Date(lastAt)) else "—")
                        .append(" · ").append(if (zh) "捕获间隙：" else "capture gaps: ").append(captureGaps.get())
                        .append(" · ").append(if (zh) "最后错误：" else "last error: ").append(lastError.get().ifBlank { "—" })
                    val activeCount = runCatching {
                        application?.getSystemService(NotificationManager::class.java)?.activeNotifications?.size ?: -1
                    }.getOrDefault(-1)
                    diag.append("\n").append(if (zh) "活动通知读取：" else "Active notifications: ").append(if (activeCount >= 0) activeCount.toString() else "unavailable")
                        .append(" · ").append(if (zh) "Root：" else "Root: ").append(svc.permissions().root())
                    if (ui.value.hookStatus.isNotBlank()) diag.append("\n").append(ui.value.hookStatus)
                    val status = (if (svc.notificationListenerAuthorized()) (if (zh) "通知权限已授权" else "Listener authorized") else (if (zh) "通知权限未授权" else "Listener not authorized")) +
                        " · " + (if (zh) "页 " else "Page ") + (page + 1) + " · " + result.size + " · " + (if (zh) "采集丢弃" else "Capture drops") + ": " + dropped.get()
                    ui.update {
                        it.copy(
                            rows = result, appRows = summary, appSummary = summaryText,
                            diagnostic = diag.toString(), kindSummary = kindsText, total = total,
                            dropped = dropped.get(), status = status
                        )
                    }
                } catch (_: Exception) { ui.update { it.copy(status = if (zh) "读取历史失败" else "History unavailable") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun writeNamedJson(tree: Uri, name: String, json: String) {
        val app = application ?: throw IOException("no application")
        val svc = services ?: throw IOException("no services")
        val root = svc.openTree(app, tree).root()
        val resolver = app.contentResolver
        if (resolver.persistedUriPermissions.none { tree == it.uri && it.isWritePermission })
            throw IOException("write grant unavailable")
        val document = android.provider.DocumentsContract.createDocument(resolver, root, "application/json", name)
            ?: throw IOException("document unavailable")
        resolver.openOutputStream(document, "w")?.use { out ->
            out.write(json.toByteArray(StandardCharsets.UTF_8))
        } ?: throw IOException("stream unavailable")
    }

    private fun exportDiagnostics(zh: Boolean) {
        if (!active.get()) return
        pluginHost.log("INFO", "export diagnostics")
        val svc = services ?: return
        if (!svc.capabilityGranted("documents")) {
            ui.update { it.copy(status = if (zh) "请在 YPlugs 为 YNotify 授权文件夹访问" else "Grant YNotify folder access in YPlugs") }
            return
        }
        val scope = worker ?: return
        val hist = history ?: return
        try {
            scope.submit {
                try {
                    val range = hist.range()
                    val report = JSONObject()
                    report.put("generatedAt", System.currentTimeMillis())
                    report.put("listenerAuthorized", svc.notificationListenerAuthorized())
                    report.put("dropped", dropped.get())
                    report.put("totalRows", hist.count())
                    report.put("oldest", range[0]); report.put("latest", range[1])
                    report.put("kinds", JSONObject(TreeMap(hist.kindCounts())))
                    report.put("config", JSONObject(config?.snapshot()?.values()?.snapshot() ?: emptyMap<String, Any>()))
                    val json = report.toString(2)
                    pendingExport = svc.requestTree { selection ->
                        if (selection.tree() == null || !selection.writable()) {
                            ui.update { it.copy(status = if (zh) "目录没有写权限" else "Folder write access unavailable") }
                            return@requestTree
                        }
                        try {
                            scope.submit {
                                try {
                                    writeNamedJson(selection.tree()!!, "YNotify-diagnostics-${System.currentTimeMillis()}.json", json)
                                    ui.update { it.copy(status = if (zh) "诊断报告已导出" else "Diagnostics exported") }
                                } catch (_: Exception) { ui.update { it.copy(status = if (zh) "导出失败" else "Export failed") } }
                                null
                            }
                        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
                    }
                } catch (_: Exception) { ui.update { it.copy(status = if (zh) "导出失败" else "Export failed") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun exportHistory(zh: Boolean) {
        if (!active.get()) return
        pluginHost.log("INFO", "export history")
        val svc = services ?: return
        if (!svc.capabilityGranted("documents")) {
            ui.update { it.copy(status = if (zh) "请在 YPlugs 为 YNotify 授权文件夹访问" else "Grant YNotify folder access in YPlugs") }
            return
        }
        val scope = worker ?: return
        val hist = history ?: return
        ui.update { it.copy(status = if (zh) "准备导出…" else "Preparing export…") }
        try {
            scope.submit {
                try {
                    val exported = hist.exportRows(5000)
                    val array = JSONArray()
                    for (row in exported) {
                        val item = JSONObject()
                        item.put("package", row.pkg()); item.put("time", row.time()); item.put("event", row.event())
                        item.put("category", row.category()); item.put("kind", row.kind()); item.put("redacted", row.redacted())
                        item.put("channel", row.channel()); item.put("ongoing", row.ongoing()); item.put("postedAt", row.postedAt())
                        item.put("bubble", row.bubble()); item.put("fullscreen", row.fullscreen()); item.put("silent", row.silent())
                        item.put("foregroundService", row.foregroundService()); item.put("groupSummary", row.groupSummary())
                        item.put("clearable", row.clearable()); item.put("progress", row.progress())
                        item.put("progressMax", row.progressMax()); item.put("progressIndeterminate", row.progressIndeterminate())
                        item.put("flags", row.flags()); item.put("visibility", row.visibility()); item.put("number", row.number())
                        if (!row.redacted()) {
                            item.put("title", row.title()); item.put("text", row.text())
                            item.put("subText", row.subText()); item.put("summaryText", row.summaryText()); item.put("actions", row.actions())
                        }
                        array.put(item)
                    }
                    val json = array.toString(2)
                    pendingExport = svc.requestTree { selection ->
                        if (selection.tree() == null || !selection.writable()) {
                            ui.update { it.copy(status = if (zh) "目录没有写权限" else "Folder write access unavailable") }
                            return@requestTree
                        }
                        try {
                            scope.submit {
                                try {
                                    writeNamedJson(selection.tree()!!, "YNotify-${System.currentTimeMillis()}.json", json)
                                    ui.update { it.copy(status = if (zh) "历史已导出" else "History exported") }
                                } catch (_: Exception) { ui.update { it.copy(status = if (zh) "导出失败" else "Export failed") } }
                                null
                            }
                        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
                    }
                } catch (_: Exception) { ui.update { it.copy(status = if (zh) "导出失败" else "Export failed") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    @Composable
    override fun YHostedContent(access: YHostedPluginAccess) {
        PluginContent(pluginHost)
    }

    override fun diagnosticSnapshot(): String = boundDiagnosticSnapshot(buildString {
        appendLine("YNotify diagnostic snapshot")
        val state = ui.value
        appendLine("status=" + state.status)
        appendLine("hookStatus=" + state.hookStatus)
        appendLine("totalRows=" + state.total)
        appendLine("dropped=" + state.dropped)
        appendLine("captureGaps=" + captureGaps.get())
        appendLine("lastError=" + lastError.get())
        appendLine("kindSummary=" + state.kindSummary)
        if (state.diagnostic.isNotBlank()) {
            appendLine("diagnostic:")
            appendLine(state.diagnostic)
        }
        try {
            appendLine("config=" + JSONObject(config?.snapshot()?.values()?.snapshot() ?: emptyMap<String, Any>()).toString(2))
        } catch (_: Exception) { appendLine("config=(unavailable)") }
    })

    override fun backupData(): String {
        val hist = history ?: throw IllegalStateException("notification history unavailable")
        val data = JSONObject().put("history", hist.exportBackup())
        return PluginBackup.create("ynotify", config, data)
    }

    override fun restoreData(backup: String): String = try {
        val payload = PluginBackup.payload(backup, "ynotify")
        val rows = payload.optJSONObject("data")?.optJSONArray("history")
        val hist = history
        if (rows != null) {
            if (hist == null) throw IllegalStateException("notification history unavailable")
            hist.validateBackup(rows)
        }
        val changed = PluginBackup.restoreConfig(payload, config)
        val restored = if (rows != null) hist!!.restoreBackup(rows) else 0
        PluginBackup.success(configKeys = changed, items = restored)
    } catch (error: Exception) {
        PluginBackup.failure(error.message ?: error.javaClass.simpleName)
    }

    @Composable
    override fun PluginContent(host: PluginHost) {
        val context = LocalContext.current
        val state by ui.collectAsState()
        val zh = context.resources.configuration.locales[0].language == "zh"
        val initial = remember { config?.snapshot()?.values() }
        fun tr(en: String, cn: String) = if (zh) cn else en
        var tab by rememberSaveable { mutableIntStateOf(9) }
        var capturePage by rememberSaveable { mutableIntStateOf(0) }
        var page by rememberSaveable { mutableIntStateOf(0) }
        var query by rememberSaveable { mutableStateOf("") }
        var appFilter by rememberSaveable { mutableStateOf("") }
        var kindIdx by rememberSaveable { mutableIntStateOf(0) }
        var timeIdx by rememberSaveable { mutableIntStateOf(0) }
        var eventIdx by rememberSaveable { mutableIntStateOf(0) }
        var statusIdx by rememberSaveable { mutableIntStateOf(0) }
        var presentationIdx by rememberSaveable { mutableIntStateOf(0) }
        var reclassifyRow by remember { mutableStateOf<NotificationHistory.Row?>(null) }
        var clearPkg by remember { mutableStateOf<String?>(null) }
        var captureOn by rememberSaveable { mutableStateOf(initial?.flag("capture", false) ?: false) }
        var allApps by rememberSaveable { mutableStateOf(initial?.flag("allApps", false) ?: false) }
        var contentOn by rememberSaveable { mutableStateOf(initial?.flag("content", false) ?: false) }
        var uiHooks by rememberSaveable { mutableStateOf(initial?.flag("uiHooks", false) ?: false) }
        var hideClipboard by rememberSaveable { mutableStateOf(initial?.flag("hideClipboardOverlay", false) ?: false) }
        var popupCapture by rememberSaveable { mutableStateOf(initial?.flag("popupCapture", false) ?: false) }
        var packages by rememberSaveable { mutableStateOf(initial?.text("packages", "") ?: "") }
        val days = listOf(7, 30, 90, 0)
        var retentionIdx by rememberSaveable { mutableIntStateOf(days.indexOf(initial?.integer("retention", 90) ?: 90).coerceAtLeast(0)) }
        var rulePkg by rememberSaveable { mutableStateOf("") }
        var editPackages by remember { mutableStateOf(false) }
        var importRules by remember { mutableStateOf(false) }
        var confirmImport by remember { mutableStateOf<NotificationAppRules?>(null) }
        var confirmClear by remember { mutableStateOf(false) }
        var confirmRestoreDefaults by remember { mutableStateOf(false) }
        var confirmRepair by remember { mutableStateOf(false) }
        var rowActions by remember { mutableStateOf<NotificationHistory.Row?>(null) }
        var detailRow by remember { mutableStateOf<NotificationHistory.Row?>(null) }
        var appPicker by remember { mutableStateOf<List<YHostedPickerOption>?>(null) }
        var chooseApp by remember { mutableStateOf<List<Pair<String, String>>?>(null) }
        var editRule by remember { mutableStateOf(false) }
        var ruleStatus by remember { mutableStateOf("") }

        val kindValues = listOf("all", "standard", "message", "call", "alarm", "media", "progress", "system", "ongoing", "removed",
            "full_screen", "bubble", "foreground_service", "silent", "redacted", "toast", "dialog", "popup", "snackbar", "heads_up", "banner", "system_ui", "other_ui",
            "missed_call", "voicemail", "email", "social", "event", "reminder", "navigation", "location", "workout", "stopwatch", "service", "status", "error", "promo", "recommendation", "other")
        val timeValues = listOf(0L, 24L * 3600000L, 7L * 86400000L, 30L * 86400000L)
        val eventValues = listOf("", "posted", "removed", "ui", "toast", "dialog", "popup", "snackbar", "heads_up", "banner", "system_ui")
        val kindLabels = if (zh) listOf("类型：全部", "标准", "消息", "通话", "闹钟", "媒体", "进度", "系统", "常驻", "已移除",
            "全屏", "气泡", "前台服务", "静音", "已隐藏", "Toast", "对话框", "弹窗", "Snackbar", "悬浮通知", "横幅", "系统界面", "其他界面",
            "未接来电", "语音信箱", "邮件", "社交", "日程", "提醒", "导航", "定位", "运动", "秒表", "服务", "状态", "错误", "促销", "推荐", "其他")
        else listOf("Kind: all", "Standard", "Message", "Call", "Alarm", "Media", "Progress", "System", "Ongoing", "Removed",
            "Full screen", "Bubble", "Foreground", "Silent", "Redacted", "Toast", "Dialog", "Popup", "Snackbar", "Heads-up", "Banner", "System UI", "Other UI",
            "Missed call", "Voicemail", "Email", "Social", "Event", "Reminder", "Navigation", "Location", "Workout", "Stopwatch", "Service", "Status", "Error", "Promo", "Recommendation", "Other")
        val statusValues = listOf("all", "active", "updated", "removed", "ui")
        val statusLabels = if (zh) listOf("状态：全部", "活动", "已更新", "已移除", "界面事件") else listOf("Status: all", "Active", "Updated", "Removed", "UI event")
        val presentationValues = listOf("all", "alert", "silent", "progress", "fullscreen", "bubble", "foreground_service", "ui")
        val presentationLabels = if (zh) listOf("展示：全部", "提醒", "静音", "进度", "全屏", "气泡", "前台服务", "界面事件") else listOf("Presentation: all", "Alert", "Silent", "Progress", "Fullscreen", "Bubble", "Foreground", "UI event")
        val timeLabels = if (zh) listOf("时间：全部", "最近 24 小时", "最近 7 天", "最近 30 天")
        else listOf("Time: all", "Last 24 hours", "Last 7 days", "Last 30 days")
        val eventLabels = if (zh) listOf("事件：全部", "通知发布", "通知移除", "界面事件", "Toast", "对话框", "弹窗", "Snackbar", "悬浮通知", "横幅", "系统界面")
        else listOf("Event: all", "Posted", "Removed", "UI surfaces", "Toast", "Dialog", "Popup", "Snackbar", "Heads-up", "Banner", "System UI")

        fun refresh(p: Int = page) {
            page = p
            val window = timeValues[timeIdx.coerceIn(0, timeValues.lastIndex)]
            loadHistory(zh, p, query.trim(), appFilter.trim(), kindValues[kindIdx.coerceIn(0, kindValues.lastIndex)],
                if (window <= 0L) 0L else System.currentTimeMillis() - window, eventValues[eventIdx.coerceIn(0, eventValues.lastIndex)],
                statusValues[statusIdx.coerceIn(0, statusValues.lastIndex)], presentationValues[presentationIdx.coerceIn(0, presentationValues.lastIndex)])
        }

        LaunchedEffect(tab) { if (tab == 0 || tab == 9) refresh() }

        val navItems = listOf(
            YHostedNavItem("9", if (zh) "概览" else "Overview", "home"),
            YHostedNavItem("0", if (zh) "通知历史" else "History", "archive"),
            YHostedNavItem("1", if (zh) "采集规则" else "Capture", "settings"),
            YHostedNavItem("2", if (zh) "诊断与维护" else "Diagnostics", "search"),
            YHostedNavItem("3", if (zh) "设置" else "Settings", "save"),
        )
        val ruleLines = state.rules.lines().filter { it.isNotBlank() }
        val kindChips = kindValues.indices.map { index ->
            YHostedFilterChip(index.toString(), kindLabels.getOrElse(index) { kindValues[index] }, index == kindIdx, -1)
        }
        val groupedRows = state.rows.groupBy { it.pkg() }

        YHostedNavigationShell(navItems, tab.toString(), onSelect = { selected ->
            tab = selected.id.toInt()
            if (tab == 0 || tab == 9) refresh()
        }) {
            when (tab) {
                9 -> YPage {
                    val listenerGranted = host.granted("notification_listener")
                    val listenerAuthorized = services?.notificationListenerAuthorized() == true
                    val saved = config?.snapshot()?.values()
                    val captureSaved = saved?.flag("capture", false) ?: false
                    val allAppsSaved = saved?.flag("allApps", false) ?: false
                    val contentSaved = saved?.flag("content", false) ?: false
                    val retentionSaved = saved?.integer("retention", 90) ?: 90
                    val packagesSaved = saved?.text("packages", "") ?: ""
                    val evidence = PluginStatusHost.evidence(context, "ynotify")
                    val now = System.currentTimeMillis()
                    val targetReady = PluginStatusHost.observed(evidence, listOf("notify_target_ready"), now)
                    val targetUnavailable = PluginStatusHost.observed(evidence, listOf("notify_target_none", "notify_target_disabled"), now)
                    val uiHooksActive = uiHooks || popupCapture
                    val overall = when {
                        !listenerGranted || !listenerAuthorized -> PluginStatusState.NEEDS_SETUP
                        !captureSaved -> PluginStatusState.OFF
                        targetReady -> PluginStatusState.VERIFIED
                        else -> PluginStatusState.READY
                    }
                    val summary = when (overall) {
                        PluginStatusState.NEEDS_SETUP -> tr("Notification listener authorization is required", "需要通知监听能力与系统授权")
                        PluginStatusState.OFF -> tr("Notification history capture is disabled", "通知历史采集未启用")
                        PluginStatusState.VERIFIED -> tr("Observed target notification hook activity", "已观察到目标通知 Hook 运行证据")
                        else -> tr("Capture is enabled; waiting for notification events", "采集已启用，等待通知事件")
                    }
                    PluginStatusOverview(
                        model = PluginStatusModel(
                            title = tr("Runtime status", "运行状态"),
                            summary = summary,
                            state = overall,
                            stateDetail = tr(
                                "${state.total} history record(s) · ${ruleLines.size} app rule(s) · ${state.dropped} dropped",
                                "历史 ${state.total} 条 · 应用规则 ${ruleLines.size} 条 · 丢弃 ${state.dropped}"
                            ),
                            features = listOf(
                                PluginFeatureStatus(
                                    "listener",
                                    tr("Notification listener", "通知监听"),
                                    when {
                                        !listenerGranted -> PluginStatusState.NEEDS_SETUP
                                        !listenerAuthorized -> PluginStatusState.NEEDS_SETUP
                                        else -> PluginStatusState.READY
                                    },
                                    when {
                                        !listenerGranted -> tr("Notification listener capability is not granted", "尚未授予通知监听能力")
                                        !listenerAuthorized -> tr("System notification listener access is not authorized", "系统通知监听权限未授权")
                                        else -> tr("Listener capability and system access are ready", "监听能力与系统授权均已就绪")
                                    }
                                ),
                                PluginFeatureStatus(
                                    "capture",
                                    tr("History capture", "历史采集"),
                                    when {
                                        !captureSaved -> PluginStatusState.OFF
                                        !listenerAuthorized -> PluginStatusState.NEEDS_SETUP
                                        else -> PluginStatusState.READY
                                    },
                                    when {
                                        !captureSaved -> tr("Enable history capture in capture settings", "请在采集设置中开启历史采集")
                                        !listenerAuthorized -> tr("Waiting for notification listener authorization", "等待通知监听授权")
                                        else -> if (allAppsSaved) tr("Capturing all apps · retention ${if (retentionSaved == 0) "forever" else "${retentionSaved}d"}", "采集全部应用 · 保留 ${if (retentionSaved == 0) "永久" else "${retentionSaved}天"}")
                                        else tr("Capturing selected packages · retention ${if (retentionSaved == 0) "forever" else "${retentionSaved}d"}", "采集指定包名 · 保留 ${if (retentionSaved == 0) "永久" else "${retentionSaved}天"}")
                                    }
                                ),
                                PluginFeatureStatus(
                                    "target_hook",
                                    tr("Target UI & popup hooks", "目标界面与弹窗 Hook"),
                                    when {
                                        !uiHooksActive -> PluginStatusState.OFF
                                        targetReady -> PluginStatusState.VERIFIED
                                        targetUnavailable -> PluginStatusState.PARTIAL
                                        else -> PluginStatusState.READY
                                    },
                                    when {
                                        !uiHooksActive -> tr("UI and popup hook capture are disabled", "界面事件与弹窗 Hook 采集未启用")
                                        targetReady -> tr("Observed notify_target_ready from target", "已观察到目标 notify_target_ready")
                                        targetUnavailable -> tr("Target reported hooks unavailable or disabled", "目标报告 Hook 不可用或未启用")
                                        else -> tr("Waiting for target hook evidence", "等待目标 Hook 运行证据")
                                    }
                                ),
                                PluginFeatureStatus(
                                    "rules",
                                    tr("App rules", "应用规则"),
                                    if (ruleLines.isEmpty()) PluginStatusState.OFF else PluginStatusState.LOCAL,
                                    if (ruleLines.isEmpty()) tr("No app rule configured", "尚未配置应用规则") else tr("${ruleLines.size} rule(s) configured", "已配置 ${ruleLines.size} 条规则")
                                )
                            ),
                            groups = listOf(
                                PluginStatusGroup(
                                    "capture",
                                    tr("Capture policy", "采集策略"),
                                    tr("Retention ${if (retentionSaved == 0) "forever" else "${retentionSaved}d"} · ${ruleLines.size} rule(s)", "保留 ${if (retentionSaved == 0) "永久" else "${retentionSaved}天"} · ${ruleLines.size} 条规则"),
                                    listOf(
                                        PluginStatusRow(tr("History capture", "历史采集"), if (captureSaved) tr("Enabled", "已开启") else tr("Disabled", "已关闭"), tr("Saved capture policy", "已保存的采集策略"), if (captureSaved) YHostedTone.SUCCESS else YHostedTone.NEUTRAL),
                                        PluginStatusRow(tr("Capture scope", "采集范围"), if (allAppsSaved) tr("All apps", "全部应用") else tr("Selected packages", "指定包名"), if (allAppsSaved) tr("No package filter", "不限制包名") else packagesSaved.ifBlank { tr("No package selected", "未选择包名") }, YHostedTone.ACCENT),
                                        PluginStatusRow(tr("Save content", "保存正文"), if (contentSaved) tr("Enabled (local encryption)", "已开启（本地加密）") else tr("Disabled", "已关闭"), tr("Content is never sent to network or logs", "正文不会发送到网络或写入日志"), if (contentSaved) YHostedTone.WARNING else YHostedTone.NEUTRAL),
                                        PluginStatusRow(tr("Retention", "保留时间"), if (retentionSaved == 0) tr("Forever", "永久") else "${retentionSaved}d", tr("History retention window", "历史保留窗口"), YHostedTone.INFO),
                                        PluginStatusRow(tr("App rules", "应用规则"), ruleLines.size.toString(), tr("Per-app capture rules", "按应用采集规则"), if (ruleLines.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                        PluginStatusRow(tr("UI surface hooks", "界面事件 Hook"), if (uiHooksActive) tr("Enabled", "已开启") else tr("Disabled", "已关闭"), tr("Toast / dialog / popup / snackbar / heads-up", "Toast / 弹窗 / Snackbar / 悬浮通知"), if (uiHooksActive) YHostedTone.INFO else YHostedTone.NEUTRAL),
                                        PluginStatusRow(tr("Clipboard overlay", "剪贴板浮层"), if (hideClipboard) tr("Suppressed", "已抑制") else tr("Not suppressed", "未抑制"), tr("SystemUI clipboard overlay policy", "SystemUI 剪贴板浮层策略"), if (hideClipboard) YHostedTone.WARNING else YHostedTone.NEUTRAL)
                                    )
                                ),
                                PluginStatusGroup(
                                    "history",
                                    tr("History statistics", "历史统计"),
                                    tr("${state.total} record(s) · ${state.appRows.size} app(s)", "${state.total} 条记录 · ${state.appRows.size} 个应用"),
                                    listOf(
                                        PluginStatusRow(tr("Total records", "历史总数"), state.total.toString(), tr("Retained in local history", "本地保留记录"), YHostedTone.ACCENT),
                                        PluginStatusRow(tr("Records on page", "本页记录"), state.rows.size.toString(), tr("Page ${page + 1}", "第 ${page + 1} 页"), YHostedTone.INFO),
                                        PluginStatusRow(tr("Apps with records", "有记录应用"), state.appRows.size.toString(), state.appSummary.take(160), YHostedTone.INFO),
                                        PluginStatusRow(tr("Dropped", "丢弃计数"), state.dropped.toString(), tr("History write drops", "历史写入丢弃"), if (state.dropped > 0) YHostedTone.WARNING else YHostedTone.NEUTRAL)
                                    )
                                ),
                                PluginStatusGroup(
                                    "runtime",
                                    tr("Plugin runtime", "插件运行状态"),
                                    state.status.ifBlank { tr("Idle", "空闲") },
                                    listOf(
                                        PluginStatusRow(tr("Listener", "通知监听"), when { !listenerGranted -> tr("Capability not granted", "能力未授权"); !listenerAuthorized -> tr("System access not authorized", "系统权限未授权"); else -> tr("Ready", "已就绪") }, tr("Capability and system access", "能力与系统授权"), if (listenerGranted && listenerAuthorized) YHostedTone.SUCCESS else YHostedTone.WARNING),
                                        PluginStatusRow(tr("Accessibility", "无障碍"), if (services?.permissions()?.accessibility() == true) tr("Granted", "已授权") else tr("Not granted", "未授权"), tr("Required for UI surface events", "界面事件观测所需"), if (services?.permissions()?.accessibility() == true) YHostedTone.SUCCESS else YHostedTone.NEUTRAL),
                                        PluginStatusRow(tr("Recent status", "最近状态"), state.status.ifBlank { "—" }, tr("Latest operation result", "最近一次操作结果"), if (state.status.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                        PluginStatusRow(tr("Hook status", "Hook 状态"), if (state.hookStatus.isBlank()) tr("Not validated", "尚未校验") else tr("Available", "有输出"), state.hookStatus.lineSequence().take(3).joinToString(" · "), if (state.hookStatus.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                        PluginStatusRow(tr("Last error", "最近错误"), lastError.get().ifBlank { tr("None", "无") }, tr("History capture error", "历史采集错误"), if (lastError.get().isBlank()) YHostedTone.NEUTRAL else YHostedTone.DANGER)
                                    )
                                )
                            ),
                            metrics = listOf(
                                PluginStatusMetric(tr("History records", "历史记录"), state.total.toString(), tr("${state.appRows.size} app(s)", "${state.appRows.size} 个应用"), YHostedTone.ACCENT),
                                PluginStatusMetric(tr("On this page", "本页记录"), state.rows.size.toString(), tr("Page ${page + 1}", "第 ${page + 1} 页"), YHostedTone.INFO),
                                PluginStatusMetric(tr("App rules", "应用规则"), ruleLines.size.toString(), tr("Per-app capture policy", "按应用采集策略"), YHostedTone.INFO),
                                PluginStatusMetric(tr("Dropped", "丢弃计数"), state.dropped.toString(), tr("History write drops", "历史写入丢弃"), if (state.dropped > 0) YHostedTone.WARNING else YHostedTone.NEUTRAL),
                                PluginStatusMetric(tr("Retention", "保留时间"), if (days[retentionIdx] == 0) tr("Forever", "永久") else "${days[retentionIdx]}d", tr("History retention window", "历史保留窗口"), YHostedTone.INFO),
                                PluginStatusMetric(tr("Diagnostics output", "诊断输出"), if (state.diagnostic.isBlank()) "—" else state.diagnostic.length.toString(), tr("Characters", "字符"), if (state.diagnostic.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO)
                            ),
                        ),
                        zh = zh,
                        pluginId = "ynotify",
                        onRefresh = { refresh() }
                    )
                }
                0 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    if (!host.granted("notification_listener")) {
                        YHostedBanner(
                            text = if (zh) "尚未授予通知监听能力；请在权限页或 YPlugs 插件详情开启。" else "Notification listener capability is not granted; enable it on the Permissions tab or in YPlugs plugin details.",
                            tone = YHostedTone.WARNING,
                            actionLabel = if (zh) "查看权限" else "Permissions",
                            onAction = { tab = 3 }
                        )
                    } else if (services?.notificationListenerAuthorized() != true) {
                        YHostedBanner(
                            text = if (zh) "系统通知监听权限未授权，无法采集通知。" else "System notification listener access is not granted; capture cannot run.",
                            tone = YHostedTone.WARNING,
                            actionLabel = if (zh) "打开设置" else "Settings",
                            onAction = { pluginHost.openSystemSettings(context, "notification_listener") }
                        )
                    }
                    YHostedSearchBar(
                        query = query,
                        onQueryChange = { query = it },
                        chips = kindChips,
                        onFilter = { id -> kindIdx = id.toIntOrNull()?.coerceIn(0, kindValues.lastIndex) ?: 0 },
                        sortOptions = timeLabels,
                        onSort = { label -> timeIdx = timeLabels.indexOf(label).coerceAtLeast(0) },
                        selectedSort = timeLabels.getOrNull(timeIdx)
                    )
                    YSection(if (zh) "历史概览" else "History overview") {
                        YSummary(state.appSummary.ifBlank { if (zh) "应用统计：暂无" else "Apps: none" })
                    }
                    YSection(if (zh) "筛选与分页" else "Filters & paging") {
                        YSearchField(appFilter, { appFilter = it }, if (zh) "按包名精确筛选（可空）" else "Filter exact package (optional)")
                        YHostedChoiceRow(if (zh) "事件" else "Event", eventLabels, eventIdx, onSelect = { eventIdx = it })
                        YHostedChoiceRow(if (zh) "状态" else "Status", statusLabels, statusIdx, onSelect = { statusIdx = it })
                        YHostedChoiceRow(if (zh) "展示" else "Presentation", presentationLabels, presentationIdx, onSelect = { presentationIdx = it })
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "paging", if (zh) "历史操作" else "History actions", if (zh) "按应用查看、搜索或翻页" else "Browse by app, search or page",
                                    listOf(
                                        YHostedListItem(if (zh) "按应用查看历史" else "Browse history by app", icon = "apps"),
                                        YHostedListItem(if (zh) "刷新 / 搜索" else "Refresh / search", icon = "refresh"),
                                        YHostedListItem(if (zh) "上一页" else "Previous page", icon = "chevron-left", enabled = page > 0),
                                        YHostedListItem(if (zh) "下一页" else "Next page", icon = "chevron-right")
                                    )
                                )
                            ),
                            onItemClick = { _, index ->
                                when (index) {
                                    0 -> {
                                        if (state.appRows.isEmpty()) ruleStatus = if (zh) "暂无应用统计" else "No app statistics yet"
                                        else {
                                            val format = DateFormat.getDateTimeInstance()
                                            chooseApp = state.appRows.map { it[0] to ("${it[0]} · ×${it[1]} · ${format.format(Date(it[2].toLong()))}") }
                                        }
                                    }
                                    1 -> refresh(0)
                                    2 -> if (page > 0) refresh((page - 1).coerceAtLeast(0))
                                    3 -> refresh(page + 1)
                                }
                            }
                        )
                    }
                    YSection(if (zh) "通知历史" else "Notification history") {
                        if (state.rows.isEmpty()) YHostedEmptyState(title = if (zh) "暂无通知记录" else "No notification history", summary = if (zh) "开启采集并等待新通知" else "Enable capture and wait for notifications")
                        else {
                            val groupKeys = groupedRows.keys.toList()
                            YHostedSectionedList(
                                sections = groupKeys.map { pkg ->
                                    val rows = groupedRows[pkg].orEmpty()
                                    YHostedAccordionSection(
                                        "pkg-$pkg", pkg, rows.size.toString() + (if (zh) " 条记录" else " records"),
                                        rows.map { row ->
                                            val format = DateFormat.getDateTimeInstance()
                                            YHostedListItem(
                                                title = "${row.kind()} · ${row.event()}",
                                                summary = format.format(Date(row.time())) + " · " + if (row.redacted()) (if (zh) "已隐藏正文" else "Content redacted") else preview("${row.title()} ${row.subText()} ${row.text()}"),
                                                value = row.event(),
                                                icon = "info"
                                            )
                                        }
                                    )
                                },
                                onItemClick = { sectionIndex, itemIndex ->
                                    val pkg = groupKeys.getOrNull(sectionIndex) ?: return@YHostedSectionedList
                                    rowActions = groupedRows[pkg]?.getOrNull(itemIndex)
                                }
                            )
                        }
                        YSummary(if (zh) "每页读取 300 条，搜索当前页；翻页可查看更早记录。" else "300 records per page; search this page, or browse older records.")
                    }
                }
                1 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    if (!host.granted("notification_listener")) {
                        YHostedBanner(
                            text = if (zh) "尚未授予通知监听能力；请在权限页或 YPlugs 插件详情开启。" else "Notification listener capability is not granted; enable it on the Permissions tab or in YPlugs plugin details.",
                            tone = YHostedTone.WARNING,
                            actionLabel = if (zh) "查看权限" else "Permissions",
                            onAction = { tab = 3 }
                        )
                    } else if (services?.notificationListenerAuthorized() != true) {
                        YHostedBanner(
                            text = if (zh) "系统通知监听权限未授权，无法采集通知。" else "System notification listener access is not granted; capture cannot run.",
                            tone = YHostedTone.WARNING,
                            actionLabel = if (zh) "打开设置" else "Settings",
                            onAction = { pluginHost.openSystemSettings(context, "notification_listener") }
                        )
                    }
                    YHostedSegmented(
                        labels = listOf(if (zh) "采集设置" else "Capture settings", if (zh) "应用规则" else "App rules"),
                        selected = capturePage,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        onSelect = { capturePage = it }
                    )
                    if (capturePage == 0) {
                        YSection(if (zh) "采集概览" else "Capture overview") {
                        YSummary(if (zh) "通知权限在 YPlugs 状态页统一授权。默认不采集，正文不会写入诊断日志或发送到网络。"
                            else "Authorize notification access in YPlugs Status. Capture is off by default; content is never sent to network or diagnostic logs.")
                        }
                        YSection(if (zh) "采集范围" else "Capture scope") {
                        YHostedSwitchRow(if (zh) "保存通知历史" else "Save notification history", captureOn, { captureOn = it })
                        YHostedSwitchRow(if (zh) "捕获所有应用" else "Capture all apps", allApps, { allApps = it })
                        YHostedSwitchRow(if (zh) "保存通知正文（本地加密）" else "Save notification content (local encryption)", contentOn, { contentOn = it })
                        YHostedActionRow(if (zh) "指定包名" else "Selected packages", icon = "edit", value = if (packages.isBlank()) (if (zh) "未设置" else "none") else packages, onClick = { editPackages = true })
                        YSummary(if (zh) "保留时间、旧版规则导入与清空历史已移至“设置”页。" else "Retention, legacy rule import and clearing history have moved to Settings.")
                        }
                        YSection(if (zh) "界面与浮层" else "UI surfaces & overlays") {
                        YHostedSwitchRow(if (zh) "记录界面事件（Toast/弹窗/Snackbar/悬浮通知，需无障碍能力）" else "Record UI surfaces (Toast/dialog/Snackbar/heads-up; needs Accessibility)", uiHooks, { uiHooks = it })
                        YHostedSwitchRow(if (zh) "独立捕获系统弹窗 / 悬浮通知 / 剪贴板浮层 Hook" else "Independent popup / heads-up / clipboard overlay hook capture", popupCapture, { popupCapture = it })
                        YHostedSwitchRow(if (zh) "抑制 SystemUI 剪贴板浮层" else "Suppress SystemUI clipboard overlay", hideClipboard, { hideClipboard = it })
                        }
                        YSection(if (zh) "保存采集设置" else "Save capture settings") {
                            YSummary(if (zh) "采集设置修改后需点击下方按钮保存；应用采集规则中的策略修改会立即生效。" else "Capture settings require the save button below; app rule changes apply immediately.")
                        YHostedActionRow(if (zh) "保存采集设置" else "Save capture settings", icon = "save", tone = YHostedTone.SUCCESS, onClick = {
                            saveCaptureSettings(zh, captureOn, allApps, contentOn, packages, days[retentionIdx], uiHooks, hideClipboard, popupCapture)
                        })
                        }
                    } else {
                    YSection(if (zh) "应用采集规则" else "App capture rules") {
                        YSummary(if (zh) "按包名暂停采集或仅保留元数据（不保存正文）。修改立即生效。" else "Pause capture or keep metadata only per package. Changes apply immediately.")
                        if (ruleLines.isNotEmpty()) {
                            YHostedSectionedList(
                                sections = listOf(
                                    YHostedAccordionSection(
                                        "rules", if (zh) "当前规则" else "Current rules", ruleLines.size.toString() + (if (zh) " 条" else " rule(s)"),
                                        ruleLines.take(40).map { line -> YHostedListItem(line, icon = "info") }
                                    )
                                )
                            )
                        }
                        if (ruleStatus.isNotBlank()) YHostedBanner(text = ruleStatus, tone = YHostedTone.WARNING)
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "app-rules", if (zh) "规则操作" else "Rule actions", if (zh) "选择应用并修改采集策略" else "Choose an app and change its policy",
                                    listOf(
                                        YHostedListItem(if (zh) "选择应用包名" else "Choose package", rulePkg.ifBlank { if (zh) "未设置" else "none" }, icon = "apps"),
                                        YHostedListItem(if (zh) "暂停采集此应用" else "Pause capture for this app", icon = "close", enabled = rulePkg.isNotBlank()),
                                        YHostedListItem(if (zh) "仅保留元数据" else "Keep metadata only", icon = "info", enabled = rulePkg.isNotBlank()),
                                        YHostedListItem(if (zh) "恢复采集此应用" else "Resume capture for this app", icon = "restore", enabled = rulePkg.isNotBlank())
                                    )
                                )
                            ),
                            onItemClick = { _, index ->
                                when (index) {
                                    0 -> {
                                        val app = application ?: return@YHostedSectionedList
                                        worker?.submit {
                                            val list = ArrayList<YHostedPickerOption>()
                                            try {
                                                for (info in pluginHost.apps(false).orEmpty()) {
                                                    list.add(YHostedPickerOption(info.packageName(), "${info.label()} (${info.packageName()})", "", "", false))
                                                }
                                            } catch (_: SecurityException) {
                                                val pm = app.packageManager
                                                for (info in pm.getInstalledApplications(0)) {
                                                    val label = info.loadLabel(pm)?.toString() ?: info.packageName
                                                    list.add(YHostedPickerOption(info.packageName, "$label (${info.packageName})", "", "", false))
                                                }
                                            }
                                            list.sortWith(compareBy({ it.label.lowercase(Locale.ROOT) }, { it.id }))
                                            appPicker = list
                                            null
                                        }
                                    }
                                    1 -> updateAppRule(rulePkg, "ignore", zh)
                                    2 -> updateAppRule(rulePkg, "redact", zh)
                                    3 -> updateAppRule(rulePkg, "allow", zh)
                                }
                            }
                        )
                    }
                    }
                }
                2 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(if (zh) "导出与修复" else "Export & repair") {
                        YHostedActionRow(if (zh) "导出诊断报告 JSON" else "Export diagnostics JSON", icon = "download", onClick = { exportDiagnostics(zh) })
                        YHostedActionRow(if (zh) "导出历史 JSON" else "Export history JSON", icon = "download", onClick = { exportHistory(zh) })
                        YHostedActionRow(if (zh) "修复历史（合并重复、重新分类、压缩数据库）" else "Repair history (merge duplicates, reclassify, compact database)", icon = "restore", onClick = { confirmRepair = true })
                    }
                    YSection(if (zh) "连接与 Hook" else "Connection & hook") {
                        YHostedActionRow(if (zh) "重新连接通知监听服务" else "Reconnect notification listener", icon = "refresh", onClick = { rebindListener(zh) })
                        YHostedActionRow(if (zh) "Hook 活动校验（scope / running）" else "Hook activity validation (scope / running)", icon = "status", onClick = { validateHooks(zh) })
                        YHostedActionRow(if (zh) "系统 Logcat（Root）" else "System logcat (Root)", icon = "search", onClick = { rootDiagnostics(zh, "logcat") })
                        YHostedActionRow(if (zh) "LSPosed / Root 状态" else "LSPosed / Root status", icon = "info", onClick = { rootDiagnostics(zh, "scope") })
                    }
                }
                3 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(if (zh) "数据与存储" else "Data & storage") {
                        YHostedChoiceRow(
                            if (zh) "保留时间" else "Retention",
                            if (zh) listOf("保留 7 天", "保留 30 天", "保留 90 天", "永久保留") else listOf("Keep 7 days", "Keep 30 days", "Keep 90 days", "Keep indefinitely"),
                            retentionIdx, onSelect = { retentionIdx = it }
                        )
                        YHostedActionRow(if (zh) "保存设置" else "Save settings", icon = "save", tone = YHostedTone.SUCCESS, onClick = {
                            saveCaptureSettings(zh, captureOn, allApps, contentOn, packages, days[retentionIdx], uiHooks, hideClipboard, popupCapture)
                        })
                    }
                    YSection(if (zh) "规则与备份" else "Rules & backup") {
                        YSummary(if (zh) "导入旧版应用规则或导出诊断/历史数据。" else "Import legacy app rules or export diagnostic/history data.")
                        YHostedActionRow(if (zh) "导入旧版应用规则" else "Import legacy app rules", icon = "upload", onClick = { importRules = true })
                        YHostedActionRow(if (zh) "导出诊断报告 JSON" else "Export diagnostics JSON", icon = "download", onClick = { exportDiagnostics(zh) })
                        YHostedActionRow(if (zh) "导出历史 JSON" else "Export history JSON", icon = "download", onClick = { exportHistory(zh) })
                    }
                    YSection(if (zh) "危险操作" else "Danger zone") {
                        YSummary(if (zh) "恢复默认设置会关闭采集并重置保留策略；清空历史会删除本地保存的全部通知记录，且无法恢复。" else "Restoring defaults disables capture and resets retention; clearing history deletes all locally stored records and cannot be undone.")
                        YHostedActionRow(if (zh) "恢复默认设置" else "Restore default settings", icon = "restore", tone = YHostedTone.WARNING, onClick = { confirmRestoreDefaults = true })
                        YHostedActionRow(if (zh) "清空历史" else "Clear history", icon = "close", tone = YHostedTone.DANGER, onClick = { confirmClear = true })
                    }
                }
                else -> Unit

            }
        }

        if (editPackages) {
            YHostedPromptDialog(
                title = if (zh) "指定包名" else "Selected packages",
                initial = packages,
                multiline = true,
                hint = if (zh) "逗号分隔的包名" else "comma separated package names",
                onSave = { packages = it; editPackages = false },
                onDismiss = { editPackages = false }
            )
        }
        appPicker?.let { options ->
            YHostedSearchableMultiPicker(
                options = options,
                selected = setOf(rulePkg),
                onApply = { selected -> rulePkg = selected.firstOrNull().orEmpty(); appPicker = null },
                onDismiss = { appPicker = null }
            )
        }
        chooseApp?.let { apps ->
            YHostedActionSheet(
                title = if (zh) "选择应用查看历史" else "Choose app history",
                items = apps.map { (pkg, label) ->
                    YHostedAction(label, null, YHostedTone.ACCENT, true, Runnable { appFilter = pkg; chooseApp = null; refresh(0) })
                },
                onDismiss = { chooseApp = null }
            )
        }
        if (importRules) {
            YHostedPromptDialog(
                title = if (zh) "导入旧版采集规则" else "Import legacy capture rules",
                hint = if (zh) "粘贴旧版 capture_policy.xml 的内容。" else "Paste the old capture_policy.xml contents.",
                multiline = true,
                onSave = { xml ->
                    importRules = false
                    try {
                        confirmImport = LegacyNotificationRules.parse(xml)
                    } catch (_: Exception) {
                        ruleStatus = if (zh) "旧版采集规则格式无效" else "Invalid legacy capture rules"
                    }
                },
                onDismiss = { importRules = false }
            )
        }
        confirmImport?.let { incoming ->
            val summary = (if (zh) "暂停采集：" else "Paused: ") + incoming.ignored().size +
                "\n" + (if (zh) "仅保留元数据：" else "Metadata only: ") + incoming.metadataOnly().size +
                "\n" + (if (zh) "导入规则将合并到当前规则。" else "Imported rules will be merged with current rules.")
            YHostedConfirmDialog(
                title = if (zh) "确认导入" else "Confirm import",
                message = summary,
                onConfirm = {
                    confirmImport = null
                    val scope = worker ?: return@YHostedConfirmDialog
                    val store = config ?: return@YHostedConfirmDialog
                    scope.submit {
                        try {
                            val old = store.refresh()
                            val ignored = packages(old.values().text("ignoredPackages", "")).toMutableSet()
                            val redacted = packages(old.values().text("redactedPackages", "")).toMutableSet()
                            ignored.addAll(incoming.ignored()); redacted.addAll(incoming.metadataOnly())
                            val ignoredText = ignored.joinToString(",")
                            val redactedText = redacted.joinToString(",")
                            if (ignored.size > 512 || redacted.size > 512 || ignoredText.length > 8192 || redactedText.length > 8192)
                                throw IllegalArgumentException("app rule limit")
                            if (store.patch(old.revision(), mapOf("ignoredPackages" to ignoredText, "redactedPackages" to redactedText)) == YConfigStore.Result.STALE)
                                throw IllegalStateException("settings changed")
                            applyCapture()
                            renderRules()
                        } catch (_: Exception) { ui.update { it.copy(status = if (zh) "无法导入应用规则" else "Could not import app rules") } }
                        null
                    }
                },
                onDismiss = { confirmImport = null }
            )
        }
        if (confirmClear) {
            YHostedConfirmDialog(
                title = if (zh) "清空通知历史" else "Clear notification history",
                message = if (zh) "此操作不可撤销。" else "This cannot be undone.",
                danger = true,
                onConfirm = {
                    confirmClear = false
                    worker?.submit { history?.clear(); null }
                    refresh(0)
                },
                onDismiss = { confirmClear = false }
            )
        }
        if (confirmRestoreDefaults) {
            YHostedConfirmDialog(
                title = if (zh) "恢复默认设置？" else "Restore default settings?",
                message = if (zh) "将关闭历史采集、保存正文、界面事件与浮层捕获，并重置保留时间为 90 天。" else "This disables history capture, content storage, UI surface hooks and overlay capture, and resets retention to 90 days.",
                danger = true,
                onConfirm = {
                    confirmRestoreDefaults = false
                    captureOn = false
                    allApps = false
                    contentOn = false
                    uiHooks = false
                    hideClipboard = false
                    popupCapture = false
                    packages = ""
                    retentionIdx = days.indexOf(90).coerceAtLeast(0)
                    saveCaptureSettings(zh, false, false, false, "", 90, false, false, false)
                },
                onDismiss = { confirmRestoreDefaults = false }
            )
        }
        if (confirmRepair) {
            YHostedConfirmDialog(
                title = if (zh) "修复通知历史？" else "Repair notification history?",
                message = if (zh) "将合并重复记录、重新分类并压缩本地数据库；不会删除未重复的历史。" else "This merges duplicates, reclassifies rows and compacts the local database without deleting non-duplicate history.",
                onConfirm = {
                    confirmRepair = false
                    worker?.submit {
                        val result = history?.repair().orEmpty()
                        ui.update { it.copy(diagnostic = result, status = if (zh) "数据库修复完成" else "Database repair complete") }
                        null
                    }
                },
                onDismiss = { confirmRepair = false }
            )
        }
        reclassifyRow?.let { row ->
            val subtypes = listOf("standard", "message", "missed_call", "voicemail", "email", "social", "event", "reminder",
                "navigation", "location", "workout", "stopwatch", "service", "status", "error", "promo", "recommendation",
                "other", "call", "alarm", "media", "progress", "system")
            YHostedActionSheet(
                title = if (zh) "修正分类：${row.title()}" else "Correct subtype: ${row.title()}",
                items = subtypes.map { subtype ->
                    YHostedAction(subtype + if (subtype == row.subtype()) " ✓" else "", null, YHostedTone.ACCENT, true, Runnable {
                        reclassifyRow = null
                        worker?.submit {
                            history?.setManualSubtype(row.id(), subtype)
                            null
                        }
                        refresh()
                    })
                },
                onDismiss = { reclassifyRow = null }
            )
        }
        clearPkg?.let { pkg ->
            YHostedConfirmDialog(
                title = if (zh) "清空此应用历史" else "Clear app history",
                message = pkg + "\n" + if (zh) "将删除该应用的全部通知历史，此操作不可撤销。" else "All history rows for this package will be removed; this cannot be undone.",
                danger = true,
                onConfirm = {
                    clearPkg = null
                    worker?.submit { history?.clearPackage(pkg); null }
                    refresh(0)
                },
                onDismiss = { clearPkg = null }
            )
        }
        rowActions?.let { row ->
            val actions = ArrayList<YHostedAction>()
            actions.add(YHostedAction(if (zh) "查看详情" else "View details", "info", onClick = Runnable {
                rowActions = null; detailRow = row
            }))
            actions.add(YHostedAction(if (zh) "复制全文" else "Copy all", "copy", onClick = Runnable {
                rowActions = null
                try {
                    pluginHost.writeClipboard("YNotify", "${row.title()}\n${row.text()}")
                    ui.update { it.copy(status = if (zh) "已复制通知内容" else "Notification copied") }
                } catch (_: SecurityException) { }
            }))
            actions.add(YHostedAction(if (zh) "仅看此应用" else "Only this app", "search", onClick = Runnable {
                rowActions = null; appFilter = row.pkg(); refresh(0)
            }))
            actions.add(YHostedAction(if (zh) "暂停此应用采集" else "Pause this app", "close", onClick = Runnable {
                rowActions = null; updateAppRule(row.pkg(), "ignore", zh)
            }))
            actions.add(YHostedAction(if (zh) "仅保留此应用元数据" else "Metadata only for this app", "info", onClick = Runnable {
                rowActions = null; updateAppRule(row.pkg(), "redact", zh)
            }))
            actions.add(YHostedAction(if (zh) "手动修正分类" else "Correct subtype manually", "tune", onClick = Runnable {
                rowActions = null; reclassifyRow = row
            }))
            actions.add(YHostedAction(if (zh) "清空此应用历史" else "Clear this app's history", "close", YHostedTone.WARNING, onClick = Runnable {
                rowActions = null; clearPkg = row.pkg()
            }))
            actions.add(YHostedAction(if (zh) "删除此记录" else "Delete record", "close", YHostedTone.DANGER, onClick = Runnable {
                rowActions = null
                worker?.submit { history?.deleteRow(row.id()); null }
                refresh()
            }))
            YHostedActionSheet(row.pkg(), actions, onDismiss = { rowActions = null })
        }
        detailRow?.let { row ->
            val format = DateFormat.getDateTimeInstance()
            val detail = StringBuilder()
            detail.append(if (zh) "时间：" else "Time: ").append(format.format(Date(row.time()))).append('\n')
            detail.append(if (zh) "应用：" else "Package: ").append(row.pkg()).append('\n')
            detail.append(if (zh) "事件：" else "Event: ").append(row.event()).append(" / ").append(row.category()).append(" / ").append(row.kind()).append(" / ").append(row.subtype()).append('\n')
            detail.append(if (zh) "展示 / 状态：" else "Presentation / status: ").append(row.presentation()).append(" / ").append(row.status()).append('\n')
            detail.append(if (zh) "分类来源：" else "Classification: ").append(row.classificationSource()).append(if (row.classificationLocked()) " (locked)" else "").append('\n')
            detail.append(if (zh) "发布：" else "Posted: ").append(format.format(Date(row.postedAt()))).append(" · ").append(if (zh) "常驻：" else "Ongoing: ").append(if (row.ongoing()) "yes" else "no").append('\n')
            if (row.channel().isNotEmpty()) detail.append(if (zh) "渠道：" else "Channel: ").append(row.channel()).append('\n')
            if (row.keyDigest().isNotEmpty()) detail.append("Key: ").append(row.keyDigest().take(16)).append("…\n")
            val flagsText = buildList {
                if (row.bubble()) add("bubble")
                if (row.fullscreen()) add("fullscreen")
                if (row.foregroundService()) add("foreground_service")
                if (row.silent()) add("silent")
                if (row.groupSummary()) add("group_summary")
                if (row.clearable()) add("clearable") else add("non_clearable")
                if (row.progressIndeterminate()) add("progress_indeterminate")
                else if (row.progressMax() > 0) add("progress ${row.progress()}/${row.progressMax()}")
            }
            if (flagsText.isNotEmpty()) detail.append(if (zh) "标记：" else "Flags: ").append(flagsText.joinToString(", ")).append('\n')
            if (row.actions().isNotEmpty()) detail.append(if (zh) "操作：" else "Actions: ").append(row.actions()).append('\n')
            if (row.redacted()) detail.append(if (zh) "正文：已隐藏（仅元数据）" else "Content: redacted (metadata only)").append('\n')
            else {
                detail.append('\n').append(row.title())
                if (row.subText().isNotEmpty()) detail.append(" · ").append(row.subText())
                if (row.summaryText().isNotEmpty()) detail.append('\n').append(row.summaryText())
                if (row.text().isNotEmpty()) detail.append('\n').append(row.text())
            }
            if (row.revisions().isNotBlank() && row.revisions() != "[]") {
                detail.append('\n').append(if (zh) "历史修订：" else "Revisions: ").append(row.revisions().take(2000)).append('\n')
            }
            if (row.detail().isNotBlank() && row.detail() != "{}") {
                detail.append('\n').append(if (zh) "完整元数据：" else "Full metadata:").append('\n')
                detail.append(runCatching { JSONObject(row.detail()).toString(2) }.getOrDefault(row.detail()).take(6000))
            }
            YHostedResultPanel(title = row.pkg(), message = "", details = detail.toString(), onDismiss = { detailRow = null })
        }
    }
}
