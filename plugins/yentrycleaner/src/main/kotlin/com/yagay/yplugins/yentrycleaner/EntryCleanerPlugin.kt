package com.yagay.yplugins.yentrycleaner

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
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
import com.yagay.common.hosted.YHostedEvidenceItem
import com.yagay.common.hosted.YHostedLogEntry
import com.yagay.common.hosted.YHostedLogLevel
import com.yagay.common.hosted.YHostedMetric
import com.yagay.common.hosted.YHostedNavItem
import com.yagay.common.hosted.YHostedFilterChip
import com.yagay.common.hosted.YHostedListItem
import com.yagay.common.hosted.YHostedMediaItem
import com.yagay.common.hosted.YHostedTone
import com.yagay.common.sdk.YCommon
import com.yagay.common.sdk.concurrent.YTaskScope
import com.yagay.common.sdk.config.YConfigStore
import com.yagay.common.sdk.plugin.YPluginProtocol
import com.yagay.common.sdk.plugin.hosted.YHostedPluginAccess
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext
import com.yagay.common.sdk.plugin.hosted.YHostedTargetSpec
import com.yagay.common.services.hosted.YHostedServices
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TreeMap
import java.util.TreeSet
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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

/** Hosted YEntryCleaner plugin with rule categories, priority editing, locks, extended entries and backups. */
class EntryCleanerPlugin : com.yagay.common.compose.YHostedComposePlugin, SplittablePlugin {
    private data class UiState(
        val status: String = "",
        val summary: String = "",
        val hostStatus: String = "",
        val log: List<String> = emptyList(),
        val lockedKeys: List<String> = emptyList(),
        val disabledKeys: List<String> = emptyList(),
        val extendedEntries: List<EntryComponentCatalog.Entry> = emptyList(),
        val extendedScanned: Boolean = false,
        val appLabels: List<String> = emptyList(),
        val appPackages: List<String> = emptyList(),
        val appPickerOpen: Boolean = false,
        val categoryPickerOpen: Boolean = false,
        val categoryKeys: List<String> = emptyList(),
        val categoryLabels: List<String> = emptyList(),
        val candidatePickerOpen: Boolean = false,
        val candidateTitle: String = "",
        val candidateLabels: List<String> = emptyList(),
        val candidatePackages: List<String> = emptyList(),
        val candidatePkg: String? = null,
        val browserPickerOpen: Boolean = false,
        val browserLabels: List<String> = emptyList(),
        val browserPackages: List<String> = emptyList()
    )

    private var services: YHostedServices? = null
    private var config: YConfigStore? = null
    private var worker: YTaskScope? = null
    private var application: Context? = null
    private var pendingExport: AutoCloseable? = null
    private var reconcileScope: CoroutineScope? = null
    private val recent = ArrayList<String>()
    private val ui = MutableStateFlow(UiState())
    private var lastExtendedQuery: String = ""
    private var lastExtendedUserId: Int = 0

    private val maxListLen = 1024
    private val packageRegex = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    override fun start(application: Context, common: YCommon, access: YHostedPluginAccess): AutoCloseable =
        attach(application, HostedPluginHost("yentrycleaner", common, access, application))

    private lateinit var pluginHost: PluginHost

    override fun attach(application: Context, host: PluginHost): AutoCloseable {
        pluginHost = host
        pluginHost.log("INFO", "Plugin attached")

        this.application = application
        services = host.services
        val schema = LinkedHashMap<String, Any>()
        schema["enabled"] = false
        schema["stateGuard"] = false
        schema["discoveryFilter"] = false
        schema["hiddenPackages"] = ""
        schema["userId"] = 0
        schema["displayMode"] = "hide"
        schema["share"] = ""
        schema["multiShare"] = ""
        schema["openTitles"] = ""
        schema["open"] = ""
        schema["browser"] = ""
        schema["text"] = ""
        schema["contextRules"] = ""
        schema["disabledComponents"] = ""
        schema["lockedComponents"] = ""
        config = services!!.config("yentrycleaner", schema)
        worker = YTaskScope("yentrycleaner", 1, 8)
        reconcileScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        reconcileScope?.launch {
            while (isActive) {
                try { consumeSystemEvents() } catch (_: Exception) { }
                delay(4000)
            }
        }
        return AutoCloseable {
            reconcileScope?.cancel()
            cancelExport()
            worker?.close()
        }
    }

    private fun consumeSystemEvents() {
        val app = application ?: return
        val prefs = app.getSharedPreferences("yplugs_hosted_system", Context.MODE_PRIVATE)
        val raw = prefs.getString("pending", "[]") ?: "[]"
        if (raw == "[]" || raw.isBlank()) return
        val events = ArrayList<String>()
        try {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                events.add(item.optString("event") + "|" + item.optString("pkg"))
            }
        } catch (_: Exception) { }
        prefs.edit().putString("pending", "[]").apply()
        val shouldReconcile = events.any { it.startsWith("boot|") || it.startsWith("user_present|") || it.startsWith("package_replaced|") || it.startsWith("package_added|") }
        if (!shouldReconcile) return
        val zh = application?.resources?.configuration?.locales?.get(0)?.language == "zh"
        note((if (zh) "系统事件触发延迟校准：" else "Delayed reconcile from system event: ") + events.joinToString(", ").take(200))
        if (services?.permissions()?.root() == "authorized") {
            val keys = parseComponentKeysSafe(config?.snapshot()?.values()?.text("disabledComponents", "") ?: "")
            if (keys.isNotEmpty()) reapplyDisabled(zh)
        }
        refreshStatus(zh)
    }

    private fun note(message: String) {
        pluginHost.log("INFO", message)
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        synchronized(recent) {
            recent.add(0, "$stamp  $message")
            while (recent.size > 24) recent.removeAt(recent.size - 1)
        }
        ui.update { it.copy(log = synchronized(recent) { recent.toList() }) }
    }

    @Synchronized
    private fun cancelExport() {
        val old = pendingExport
        pendingExport = null
        if (old != null) try { old.close() } catch (_: Exception) { }
    }

    private fun normalizePackages(raw: String): String {
        val list = TreeSet<String>()
        for (part in raw.split(Regex("[,;\\s]+"))) {
            if (part.isEmpty()) continue
            if (!YPluginProtocol.validPackage(part)) throw IllegalArgumentException("invalid package: $part")
            list.add(part)
        }
        val joined = list.joinToString(",")
        if (joined.length > maxListLen) throw IllegalArgumentException("package list exceeds $maxListLen chars")
        return joined
    }

    private fun normalizeOrdered(raw: String): String {
        val list = LinkedHashSet<String>()
        for (part in raw.split(Regex("[,;\\s]+"))) {
            if (part.isEmpty()) continue
            if (!YPluginProtocol.validPackage(part)) throw IllegalArgumentException("invalid package: $part")
            list.add(part)
        }
        val joined = list.joinToString(",")
        if (joined.length > maxListLen) throw IllegalArgumentException("package list exceeds $maxListLen chars")
        return joined
    }

    private fun normalizeSafe(raw: String): List<String> {
        val out = ArrayList<String>()
        for (part in raw.split(Regex("[,;\\s]+"))) {
            if (part.isNotEmpty() && YPluginProtocol.validPackage(part)) out.add(part)
        }
        return out
    }

    private fun parseComponentKeys(raw: String): List<String> {
        val out = LinkedHashSet<String>()
        for (token in raw.split(Regex("[;\\s]+"))) {
            if (token.isEmpty()) continue
            if (!Regex("[0-9]+\\|[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+\\|[A-Za-z_\$][A-Za-z0-9_.\$]*").matches(token)) {
                throw IllegalArgumentException("invalid component key")
            }
            out.add(token)
        }
        return out.toList()
    }

    private fun parseComponentKeysSafe(raw: String): List<String> {
        return try { parseComponentKeys(raw) } catch (_: Exception) { emptyList() }
    }

    private fun componentKey(userId: Int, pkg: String, cls: String): String = "$userId|$pkg|$cls"

    private fun rootLabel(state: String, zh: Boolean): String = when (state) {
        "authorized" -> if (zh) "已授权" else "Authorized"
        "denied" -> if (zh) "未授权" else "Denied"
        "unknown" -> if (zh) "未检测" else "Not checked"
        else -> state
    }

    private fun refreshStatus(zh: Boolean) {
        val v = config?.snapshot()?.values() ?: return
        val locked = parseComponentKeysSafe(v.text("lockedComponents", ""))
        val disabled = parseComponentKeysSafe(v.text("disabledComponents", ""))
        val hidden = normalizeSafe(v.text("hiddenPackages", ""))
        val summary = (if (zh) "Root：" else "Root: ") + rootLabel(services?.permissions()?.root() ?: "denied", zh) +
            (if (zh) " · 已隐藏包：" else " · Hidden packages: ") + hidden.size +
            (if (zh) " · 已锁定组件：" else " · Locked components: ") + locked.size +
            (if (zh) " · 已禁用组件：" else " · Disabled components: ") + disabled.size
        ui.update { it.copy(summary = summary, lockedKeys = locked, disabledKeys = disabled) }
    }

    override fun targetHooks(): List<YHostedTargetSpec> {
        val v = config?.snapshot()?.values() ?: return emptyList()
        if (!v.flag("enabled", false)) return emptyList()
        val targetConfig = TreeMap<String, String>()
        targetConfig["enabled"] = "true"
        targetConfig["state.guard"] = v.flag("stateGuard", false).toString()
        targetConfig["discovery.filter"] = v.flag("discoveryFilter", false).toString()
        targetConfig["hidden.packages"] = v.text("hiddenPackages", "")
        targetConfig["user.id"] = v.integer("userId", 0).toString()
        targetConfig["mode"] = v.text("displayMode", "hide")
        targetConfig["list.share"] = v.text("share", "")
        targetConfig["list.multiShare"] = v.text("multiShare", "")
        targetConfig["list.open"] = v.text("open", "")
        targetConfig["open.titles"] = v.text("openTitles", "")
        targetConfig["list.browser"] = v.text("browser", "")
        targetConfig["list.text"] = v.text("text", "")
        targetConfig["context.rules"] = v.text("contextRules", "")
        if (v.flag("stateGuard", false)) {
            val keys = parseComponentKeys(v.text("disabledComponents", ""))
            val limit = minOf(48, keys.size)
            targetConfig["guard.count"] = limit.toString()
            for (i in 0 until limit) targetConfig["guard.$i"] = keys[i]
        }
        val lockedKeys = parseComponentKeys(v.text("lockedComponents", ""))
        val lockedLimit = minOf(32, lockedKeys.size)
        targetConfig["locked.count"] = lockedLimit.toString()
        for (i in 0 until lockedLimit) targetConfig["locked.$i"] = lockedKeys[i]
        return listOf(YHostedTargetSpec("android", "system_server", EntryCleanerTarget::class.java.name, targetConfig))
    }

    private fun writeDocument(tree: Uri, mime: String, name: String, data: ByteArray) {
        val app = application ?: throw IOException("no application")
        val svc = services ?: throw IOException("no services")
        val root = svc.openTree(app, tree).root()
        val resolver = app.contentResolver
        if (resolver.persistedUriPermissions.none { tree == it.uri && it.isWritePermission }) throw IOException("write grant unavailable")
        val document = DocumentsContract.createDocument(resolver, root, mime, name) ?: throw IOException("document unavailable")
        val out = resolver.openOutputStream(document, "w") ?: throw IOException("stream unavailable")
        out.use { it.write(data) }
    }

    private fun saveSettings(changes: Map<String, Any>, zh: Boolean) {
        val scope = worker ?: return
        val store = config ?: return
        try {
            scope.submit {
                try {
                    val current = store.refresh()
                    if (store.patch(current.revision(), changes) == YConfigStore.Result.STALE) throw IllegalStateException("settings busy")
                    if (services?.capabilityGranted("host_events") == true) services?.events()?.publish("yentrycleaner", YHostedTargetContext.REFRESH_TOPIC, "changed")
                    note(if (zh) "保存配置" else "Saved settings")
                    refreshStatus(zh)
                    ui.update { it.copy(status = if (zh) "已保存；请在 YPlugs 检查作用域状态" else "Saved; check scope status in YPlugs") }
                } catch (_: Exception) { ui.update { it.copy(status = if (zh) "保存失败" else "Save failed") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun copyRulesJson(zh: Boolean) {
        try {
            val snapshot = config?.snapshot()?.values()?.snapshot() ?: emptyMap<String, Any>()
            try { pluginHost.writeClipboard("YEntryCleaner", JSONObject(snapshot).toString(2)) } catch (_: SecurityException) { }
            ui.update { it.copy(status = if (zh) "已复制规则 JSON" else "Rules JSON copied") }
        } catch (_: Exception) { ui.update { it.copy(status = if (zh) "复制失败" else "Copy failed") } }
    }

    private fun exportBackup(zh: Boolean) {
        val svc = services ?: return
        if (!svc.capabilityGranted("documents")) {
            ui.update { it.copy(status = if (zh) "请在 YPlugs 为 YEntryCleaner 授权文件夹访问" else "Grant YEntryCleaner folder access in YPlugs") }
            return
        }
        cancelExport()
        try {
            synchronized(this) {
                pendingExport = svc.requestTree { selection ->
                    cancelExport()
                    val tree = selection.tree()
                    if (tree == null || !selection.writable()) {
                        ui.update { it.copy(status = if (zh) "目录没有写权限" else "Folder write access unavailable") }
                        return@requestTree
                    }
                    val scope = worker
                    if (scope == null) {
                        ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") }
                        return@requestTree
                    }
                    try {
                        scope.submit {
                            try {
                                val backup = JSONObject(config?.snapshot()?.values()?.snapshot() ?: emptyMap<String, Any>())
                                backup.put("exportedAt", System.currentTimeMillis())
                                backup.put("version", 11)
                                backup.put("blacklist", config?.snapshot()?.values()?.text("displayMode", "hide") != "only")
                                backup.put("rules", JSONArray())
                                writeDocument(tree, "application/json", "YEntryCleaner-backup-${System.currentTimeMillis()}.json", backup.toString(2).toByteArray(StandardCharsets.UTF_8))
                                note(if (zh) "导出规则备份" else "Exported rules backup")
                                ui.update { it.copy(status = if (zh) "规则备份已导出" else "Rules backup exported") }
                            } catch (_: Exception) { ui.update { it.copy(status = if (zh) "导出失败" else "Export failed") } }
                            null
                        }
                    } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
                }
            }
        } catch (_: RuntimeException) {
            ui.update { it.copy(status = if (zh) "请在 YPlugs 为 YEntryCleaner 授权文件夹访问" else "Grant YEntryCleaner folder access in YPlugs") }
        }
    }

    private fun loadInstalledApps(context: Context, zh: Boolean) {
        ui.update { it.copy(status = if (zh) "读取应用列表…" else "Loading installed apps…") }
        val scope = worker ?: return
        try {
            scope.submit {
                val entries = ArrayList<Pair<String, String>>()
                try {
                    val pm = context.packageManager
                    val self = context.packageName
                    for (info in pm.getInstalledApplications(0)) {
                        if (info.packageName == self || info.packageName == "android") continue
                        entries.add(pm.getApplicationLabel(info).toString() to info.packageName)
                    }
                    entries.sortWith(compareBy({ it.first.lowercase(Locale.ROOT) }, { it.second }))
                } catch (_: Exception) { }
                if (entries.isEmpty()) {
                    ui.update { it.copy(status = if (zh) "无可选应用" else "No apps available") }
                } else {
                    ui.update {
                        it.copy(
                            status = "",
                            appLabels = entries.map { pair -> "${pair.first} (${pair.second})" },
                            appPackages = entries.map { it.second },
                            appPickerOpen = true
                        )
                    }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun openCategoryPicker(zh: Boolean) {
        val categories = EntryComponentCatalog.categories()
        ui.update {
            it.copy(
                categoryPickerOpen = true,
                categoryKeys = categories.map { c -> c.key() },
                categoryLabels = categories.map { c -> if (zh) c.titleZh() else c.titleEn() }
            )
        }
    }

    private fun scanCandidates(context: Context, categoryIndex: Int, zh: Boolean) {
        val keys = ui.value.categoryKeys
        val categories = EntryComponentCatalog.categories()
        val key = keys.getOrNull(categoryIndex) ?: return
        val category = categories.firstOrNull { it.key() == key } ?: return
        ui.update { it.copy(categoryPickerOpen = false, status = if (zh) "正在扫描候选…" else "Scanning candidates…") }
        val scope = worker ?: return
        try {
            scope.submit {
                val candidates = try { EntryComponentCatalog.resolveCategory(context, category, 64) } catch (_: Exception) { emptyList() }
                if (candidates.isEmpty()) {
                    ui.update { it.copy(status = if (zh) "未发现候选应用" else "No candidates found") }
                } else {
                    ui.update {
                        it.copy(
                            status = "",
                            candidatePickerOpen = true,
                            candidateTitle = (if (zh) category.titleZh() else category.titleEn()) + (if (zh) " 候选" else " candidates"),
                            candidateLabels = candidates.map { c -> "${c[0]} (${c[1]})" },
                            candidatePackages = candidates.map { c -> c[1] }
                        )
                    }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun scanBrowserCandidates(context: Context, zh: Boolean) {
        val scope = worker ?: return
        try {
            scope.submit {
                val labels = ArrayList<String>()
                val packages = ArrayList<String>()
                try {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com/"))
                    val resolved = context.packageManager.queryIntentActivities(intent, 0)
                    for (info in resolved) {
                        val activity = info.activityInfo ?: continue
                        val pkg = activity.packageName
                        if (packages.contains(pkg)) continue
                        packages.add(pkg)
                        val label = try { info.loadLabel(context.packageManager).toString() } catch (_: Throwable) { pkg }
                        labels.add("$label ($pkg)")
                        if (packages.size >= 64) break
                    }
                } catch (_: Throwable) { }
                if (labels.isEmpty()) {
                    ui.update { it.copy(status = if (zh) "未发现浏览器候选" else "No browser candidates found") }
                } else {
                    ui.update { it.copy(browserPickerOpen = true, browserLabels = labels, browserPackages = packages) }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun scanExtended(context: Context, query: String, userId: Int, zh: Boolean, announce: Boolean = true) {
        lastExtendedQuery = query
        lastExtendedUserId = userId
        val scope = worker ?: return
        try {
            scope.submit {
                val found = try { EntryComponentCatalog.scan(context, query, 200) } catch (_: Throwable) { emptyList() }
                ui.update { state ->
                    state.copy(
                        extendedEntries = found,
                        extendedScanned = true,
                        status = if (announce) (if (zh) "发现扩展入口：" else "Extended entries found: ") + found.size else state.status
                    )
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun toggleLock(pkg: String, cls: String, userId: Int, lock: Boolean, zh: Boolean) {
        if (!ComponentStatePolicy.valid(pkg, cls, userId)) {
            ui.update { it.copy(status = if (zh) "组件标识无效" else "Invalid component identity") }
            return
        }
        val key = componentKey(userId, pkg, cls)
        val scope = worker ?: return
        val store = config ?: return
        try {
            scope.submit {
                try {
                    val current = store.refresh()
                    val keys = LinkedHashSet(parseComponentKeys(current.values().text("lockedComponents", "")))
                    if (lock) keys.add(key) else keys.remove(key)
                    if (store.patch(current.revision(), mapOf("lockedComponents" to keys.joinToString(";"))) == YConfigStore.Result.STALE) {
                        throw IllegalStateException("settings busy")
                    }
                    note((if (lock) (if (zh) "锁定组件 " else "Locked ") else (if (zh) "解除锁定 " else "Unlocked ")) + pkg + "/" + cls)
                    refreshStatus(zh)
                    ui.update { it.copy(status = if (lock) (if (zh) "已锁定组件" else "Component locked") else (if (zh) "已解除锁定" else "Component unlocked")) }
                } catch (_: Exception) {
                    ui.update { it.copy(status = if (zh) "锁定状态保存失败" else "Could not save lock state") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun applyComponentState(context: Context, pkg: String, cls: String, userId: Int, enable: Boolean, zh: Boolean) {
        if (!ComponentStatePolicy.valid(pkg, cls, userId)) {
            ui.update { it.copy(status = if (zh) "组件标识无效" else "Invalid component identity") }
            return
        }
        val svc = services ?: return
        if (svc.permissions().root() != "authorized") {
            ui.update { it.copy(status = if (zh) "请先在 YPlugs 授权 Root" else "Authorize Root in YPlugs first") }
            return
        }
        val cmd = ComponentStatePolicy.command(pkg, cls, userId, enable)
        ui.update { it.copy(status = if (zh) "执行中…" else "Running…") }
        val scope = worker ?: return
        val store = config ?: return
        try {
            scope.submit {
                val res = svc.runRoot(cmd, 8, 16384, false)
                if (res.ok()) {
                    val key = componentKey(userId, pkg, cls)
                    try {
                        val current = store.refresh()
                        val keys = parseComponentKeys(current.values().text("disabledComponents", "")).toMutableList()
                        if (enable) keys.remove(key) else if (!keys.contains(key)) keys.add(key)
                        if (store.patch(current.revision(), mapOf("disabledComponents" to keys.joinToString(";"))) != YConfigStore.Result.STALE) {
                            if (svc.capabilityGranted("host_events")) svc.events().publish("yentrycleaner", YHostedTargetContext.REFRESH_TOPIC, "component_state")
                        }
                    } catch (_: Exception) { }
                    note((if (enable) (if (zh) "启用组件 " else "Enabled ") else (if (zh) "禁用组件 " else "Disabled ")) + pkg + "/" + cls)
                }
                refreshStatus(zh)
                if (res.ok() && ui.value.extendedScanned) {
                    val found = try { EntryComponentCatalog.scan(context, lastExtendedQuery, 200) } catch (_: Throwable) { emptyList() }
                    ui.update { it.copy(extendedEntries = found) }
                }
                ui.update { it.copy(status = (if (res.ok()) (if (zh) "已完成: " else "Done: ") else (if (zh) "失败: " else "Failed: ")) + res.status()) }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun reapplyDisabled(zh: Boolean) {
        val svc = services ?: return
        if (svc.permissions().root() != "authorized") {
            ui.update { it.copy(status = if (zh) "请先在 YPlugs 授权 Root" else "Authorize Root in YPlugs first") }
            return
        }
        val keys = parseComponentKeysSafe(config?.snapshot()?.values()?.text("disabledComponents", "") ?: "")
        if (keys.isEmpty()) {
            ui.update { it.copy(status = if (zh) "禁用列表为空" else "Disabled list is empty") }
            return
        }
        ui.update { it.copy(status = if (zh) "正在重新应用…" else "Reapplying…") }
        val scope = worker ?: return
        try {
            scope.submit {
                var ok = 0
                var failed = 0
                for (key in keys) {
                    val parts = key.split("|", limit = 3)
                    if (parts.size != 3) { failed++; continue }
                    val uid = parts[0].toIntOrNull() ?: run { failed++; continue }
                    if (!ComponentStatePolicy.valid(parts[1], parts[2], uid)) { failed++; continue }
                    val res = svc.runRoot(ComponentStatePolicy.command(parts[1], parts[2], uid, false), 8, 8192, false)
                    if (res.ok()) ok++ else failed++
                }
                note((if (zh) "重新应用禁用列表 " else "Reapplied disabled list ") + ok + "/" + keys.size)
                refreshStatus(zh)
                ui.update { it.copy(status = (if (zh) "已重新应用 " else "Reapplied ") + ok + (if (zh) "，失败 " else ", failed ") + failed) }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun auditPackage(pkg: String, zh: Boolean) {
        if (pkg.isEmpty()) {
            ui.update { it.copy(hostStatus = if (zh) "请先填写包名" else "Enter a package first") }
            return
        }
        if (!YPluginProtocol.validPackage(pkg)) {
            ui.update { it.copy(hostStatus = if (zh) "包名无效" else "Invalid package") }
            return
        }
        val scope = worker ?: return
        try {
            scope.submit {
                val response = pluginHost.call("entry.state_audit", JSONObject().put("action", "audit").put("package", pkg))
                val text = if (response.optBoolean("ok")) response.optString("output", "")
                else (if (zh) "审计失败：" else "Audit failed: ") + response.optString("status") + " " + response.optString("reason")
                ui.update { it.copy(hostStatus = text.substring(0, minOf(text.length, 4000))) }
                note((if (zh) "审计 " else "Audited ") + pkg)
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(hostStatus = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun auditMany(packages: List<String>, zh: Boolean) {
        if (packages.isEmpty()) {
            ui.update { it.copy(hostStatus = if (zh) "隐藏包名列表为空" else "Hidden package list is empty") }
            return
        }
        val limited = packages.take(8)
        val scope = worker ?: return
        try {
            scope.submit {
                val out = StringBuilder()
                for (pkg in limited) {
                    if (out.length > 3600) { out.append("\n…"); break }
                    val response = pluginHost.call("entry.state_audit", JSONObject().put("action", "audit").put("package", pkg))
                    out.append("== ").append(pkg).append('\n')
                        .append(if (response.optBoolean("ok")) response.optString("output", "") else response.optString("status") + " " + response.optString("reason"))
                        .append('\n')
                }
                val summary = out.toString().take(4000)
                ui.update { it.copy(hostStatus = summary) }
                note((if (zh) "批量审计 " else "Batch audited ") + limited.size + (if (zh) " 个包" else " package(s)"))
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(hostStatus = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun previewRules(context: Context, zh: Boolean) {
        val scope = worker ?: return
        try {
            scope.submit {
                try {
                    val category = EntryComponentCatalog.categories().firstOrNull { it.key() == "browser" } ?: return@submit null
                    val candidates = EntryComponentCatalog.resolveCategory(context, category, 32)
                    val packages = candidates.map { it[1] }
                    val v = config?.snapshot()?.values()
                    val mode = v?.text("displayMode", "hide") ?: "hide"
                    val chosen = normalizeSafe(v?.text("browser", "") ?: "")
                    val hidden = normalizeSafe(v?.text("hiddenPackages", "") ?: "")
                    val selected = mapOf("browser" to chosen)
                    val rule = EntryFilterPolicy.Rule(mode, hidden.toSet(), selected)
                    val keep = EntryFilterPolicy.apply(packages, "browser", rule)
                    val after = keep.mapNotNull { packages.getOrNull(it) }
                    val text = (if (zh) "效果预览（浏览器候选）\n模式：" else "Effect preview (browser candidates)\nMode: ") + mode +
                        "\n" + (if (zh) "过滤前：" else "Before: ") + packages.joinToString(", ").ifBlank { "—" } +
                        "\n" + (if (zh) "过滤后：" else "After: ") + after.joinToString(", ").ifBlank { "—" }
                    ui.update { it.copy(status = text.take(2000)) }
                } catch (_: Exception) { ui.update { it.copy(status = if (zh) "预览失败" else "Preview failed") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun updateLockedKeys(zh: Boolean, transform: (LinkedHashSet<String>) -> Unit, message: String) {
        val scope = worker ?: return
        val store = config ?: return
        try {
            scope.submit {
                try {
                    val current = store.refresh()
                    val keys = LinkedHashSet(parseComponentKeys(current.values().text("lockedComponents", "")))
                    transform(keys)
                    if (store.patch(current.revision(), mapOf("lockedComponents" to keys.joinToString(";"))) == YConfigStore.Result.STALE) throw IllegalStateException("busy")
                    note(message + " · " + keys.size)
                    refreshStatus(zh)
                    ui.update { it.copy(status = message + " · " + keys.size) }
                } catch (_: Exception) { ui.update { it.copy(status = if (zh) "锁定状态保存失败" else "Could not save lock state") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun batchLockComponents(zh: Boolean, lock: Boolean) {
        val disabled = parseComponentKeysSafe(config?.snapshot()?.values()?.text("disabledComponents", "") ?: "")
        updateLockedKeys(zh, { keys -> if (lock) keys.addAll(disabled) else keys.removeAll(disabled.toSet()) }, if (zh) "批量锁定已禁用组件" else "Batch locked disabled components")
    }

    private fun batchLockScanned(zh: Boolean) {
        val entries = ui.value.extendedEntries
        updateLockedKeys(zh, { keys -> for (e in entries) keys.add(componentKey(lastExtendedUserId, e.pkg(), e.cls())) }, if (zh) "批量锁定已扫描组件" else "Batch locked scanned entries")
    }

    private fun unlockAllComponents(zh: Boolean) {
        updateLockedKeys(zh, { keys -> keys.clear() }, if (zh) "解除全部锁定组件" else "Unlocked all components")
    }

    @Composable
    override fun YHostedContent(access: YHostedPluginAccess) {
        PluginContent(pluginHost)
    }

    override fun diagnosticSnapshot(): String = boundDiagnosticSnapshot(buildString {
        appendLine("YEntryCleaner diagnostic snapshot")
        val state = ui.value
        appendLine("status=" + state.status)
        appendLine("summary=" + state.summary)
        appendLine("hostStatus=" + state.hostStatus)
        appendLine("lockedKeys=" + state.lockedKeys.size)
        appendLine("disabledKeys=" + state.disabledKeys.size)
        try {
            appendLine("config=" + JSONObject(config?.snapshot()?.values()?.snapshot() ?: emptyMap<String, Any>()).toString(2))
        } catch (_: Exception) { appendLine("config=(unavailable)") }
        appendLine("recentOperations:")
        synchronized(recent) { for (line in recent) appendLine(line) }
    })

    override fun backupData(): String = PluginBackup.create("yentrycleaner", config)

    override fun restoreData(backup: String): String = try {
        val payload = PluginBackup.payload(backup, "yentrycleaner")
        val changed = PluginBackup.restoreConfig(payload, config)
        PluginBackup.success(configKeys = changed)
    } catch (error: Exception) {
        PluginBackup.failure(error.message ?: error.javaClass.simpleName)
    }

    @Composable
    override fun PluginContent(host: PluginHost) {
        val context = LocalContext.current
        val zh = context.resources.configuration.locales[0].language == "zh"
        val state by ui.collectAsState()
        val initial = remember { config?.snapshot()?.values() }

        var tab by rememberSaveable { mutableIntStateOf(0) }
        var rulePage by rememberSaveable { mutableIntStateOf(0) }
        var compPage by rememberSaveable { mutableIntStateOf(0) }
        var enabled by rememberSaveable { mutableStateOf(initial?.flag("enabled", false) ?: false) }
        var stateGuard by rememberSaveable { mutableStateOf(initial?.flag("stateGuard", false) ?: false) }
        var discoveryFilter by rememberSaveable { mutableStateOf(initial?.flag("discoveryFilter", false) ?: false) }
        var packages by rememberSaveable { mutableStateOf(initial?.text("hiddenPackages", "") ?: "") }
        var userIdText by rememberSaveable { mutableStateOf((initial?.integer("userId", 0) ?: 0).toString()) }
        val modeValues = listOf("hide", "only", "all")
        var modeIndex by rememberSaveable { mutableIntStateOf(maxOf(0, modeValues.indexOf(initial?.text("displayMode", "hide") ?: "hide"))) }
        var shareList by rememberSaveable { mutableStateOf(initial?.text("share", "") ?: "") }
        var multiShareList by rememberSaveable { mutableStateOf(initial?.text("multiShare", "") ?: "") }
        var openTitles by rememberSaveable { mutableStateOf(initial?.text("openTitles", "") ?: "") }
        var openList by rememberSaveable { mutableStateOf(initial?.text("open", "") ?: "") }
        var browserList by rememberSaveable { mutableStateOf(initial?.text("browser", "") ?: "") }
        var textList by rememberSaveable { mutableStateOf(initial?.text("text", "") ?: "") }
        var contextRules by rememberSaveable { mutableStateOf(initial?.text("contextRules", "") ?: "") }
        var priorityCategory by rememberSaveable { mutableIntStateOf(0) }
        var extendedFilter by rememberSaveable { mutableStateOf("") }
        var compPkg by rememberSaveable { mutableStateOf("") }
        var compCls by rememberSaveable { mutableStateOf("") }
        var auditPkg by rememberSaveable { mutableStateOf("") }

        var editPackagesOpen by remember { mutableStateOf(false) }
        var editUserIdOpen by remember { mutableStateOf(false) }
        var editShareOpen by remember { mutableStateOf(false) }
        var editMultiShareOpen by remember { mutableStateOf(false) }
        var editOpenTitlesOpen by remember { mutableStateOf(false) }
        var extendedKindFilter by rememberSaveable { mutableStateOf("all") }
        var extendedStateFilter by rememberSaveable { mutableStateOf("all") }
        var extendedOwnerFilter by rememberSaveable { mutableStateOf("all") }
        var editOpenOpen by remember { mutableStateOf(false) }
        var editBrowserOpen by remember { mutableStateOf(false) }
        var editTextOpen by remember { mutableStateOf(false) }
        var editContextOpen by remember { mutableStateOf(false) }
        var editFilterOpen by remember { mutableStateOf(false) }
        var editCompPkgOpen by remember { mutableStateOf(false) }
        var editCompClsOpen by remember { mutableStateOf(false) }
        var editAuditOpen by remember { mutableStateOf(false) }
        var addPriorityOpen by remember { mutableStateOf(false) }
        var prioritySelectOpen by remember { mutableStateOf(false) }
        var priorityActionIndex by remember { mutableStateOf<Int?>(null) }
        var importOpen by remember { mutableStateOf(false) }
        var compActionOpen by remember { mutableStateOf(false) }
        var extendedActionIndex by remember { mutableStateOf<Int?>(null) }
        var confirmClearPriority by remember { mutableStateOf(false) }
        var confirmRestoreDefaults by remember { mutableStateOf(false) }

        fun tr(en: String, cn: String) = if (zh) cn else en

        fun appendOrdered(raw: String, pkg: String): String {
            val ordered = LinkedHashSet(normalizeSafe(raw))
            ordered.remove(pkg)
            ordered.add(pkg)
            return ordered.joinToString(",")
        }

        fun appendSet(raw: String, pkg: String): String {
            val set = TreeSet(normalizeSafe(raw))
            set.add(pkg)
            return set.joinToString(",")
        }

        fun currentList(): String = when (priorityCategory) {
            0 -> shareList
            1 -> multiShareList
            2 -> openList
            3 -> browserList
            else -> textList
        }

        fun setCurrentList(value: String) {
            when (priorityCategory) {
                0 -> shareList = value
                1 -> multiShareList = value
                2 -> openList = value
                3 -> browserList = value
                else -> textList = value
            }
        }

        fun addToCategory(category: Int, pkg: String) {
            when (category) {
                0 -> shareList = appendOrdered(shareList, pkg)
                1 -> multiShareList = appendOrdered(multiShareList, pkg)
                2 -> openList = appendOrdered(openList, pkg)
                3 -> browserList = appendOrdered(browserList, pkg)
                else -> textList = appendOrdered(textList, pkg)
            }
        }

        LaunchedEffect(zh) { refreshStatus(zh) }

        val modeLabels = if (zh) listOf("隐藏选中", "只显示选中", "全部显示") else listOf("Hide selected", "Only selected", "Show all")
        val priorityLabels = if (zh) listOf("单文件分享", "多文件分享", "打开方式 / 编辑", "浏览器", "文本处理") else listOf("Share", "Multi-share", "Open with / edit", "Browser", "Text processing")
        val priorityItems = normalizeSafe(currentList())
        val userId = userIdText.trim().toIntOrNull() ?: 0

        val navItems = listOf(
            YHostedNavItem("0", tr("Overview", "概览"), "home"),
            YHostedNavItem("1", tr("Filter rules", "过滤规则"), "tune"),
            YHostedNavItem("2", tr("Components", "组件入口"), "apps"),
            YHostedNavItem("3", tr("Settings", "设置"), "save"),
            YHostedNavItem("4", tr("Host & logs", "宿主与日志"), "layers"),
        )
        val hiddenCount = normalizeSafe(packages).size
        val priorityCount = normalizeSafe(shareList).size + normalizeSafe(multiShareList).size + normalizeSafe(openList).size + normalizeSafe(browserList).size + normalizeSafe(textList).size
        val rootState = services?.permissions()?.root() ?: "unknown"
        val rootStateText = rootLabel(rootState, zh)
        val configJson = JSONObject()
            .put("enabled", enabled)
            .put("stateGuard", stateGuard)
            .put("discoveryFilter", discoveryFilter)
            .put("hiddenPackages", packages)
            .put("userId", userId)
            .put("displayMode", modeValues.getOrElse(modeIndex) { "hide" })
            .put("share", shareList)
            .put("multiShare", multiShareList)
            .put("openTitles", openTitles)
            .put("open", openList)
            .put("browser", browserList)
            .put("text", textList)
            .put("contextRules", contextRules)
            .toString(2)

        YHostedNavigationShell(navItems, tab.toString(), onSelect = { tab = it.id.toInt() }) {
            when (tab) {
                0 -> YPage {
                    val evidence = PluginStatusHost.evidence(context, "yentrycleaner")
                    val now = System.currentTimeMillis()
                    val hooked = PluginStatusHost.observed(evidence, listOf("entry_cleaner_hooked", "hooks_ready"), now)
                    val unavailable = PluginStatusHost.observed(evidence, listOf("entry_cleaner_unavailable"), now)
                    val rootAuthorized = rootState == "authorized"
                    val filterState = when {
                        !enabled -> PluginStatusState.OFF
                        unavailable -> PluginStatusState.ERROR
                        hooked -> PluginStatusState.VERIFIED
                        else -> PluginStatusState.READY
                    }
                    val overall = when {
                        !enabled -> PluginStatusState.OFF
                        unavailable -> PluginStatusState.ERROR
                        hooked -> PluginStatusState.VERIFIED
                        else -> PluginStatusState.READY
                    }
                    val summary = when (overall) {
                        PluginStatusState.OFF -> tr("System entry is disabled", "系统入口未启用")
                        PluginStatusState.ERROR -> tr("Target reported the entry hook unavailable", "目标进程报告入口 Hook 不可用")
                        PluginStatusState.VERIFIED -> tr("system_server reported the entry hook ready", "system_server 已报告入口 Hook 就绪")
                        else -> tr("Rules are configured; waiting for target evidence", "规则已配置，等待目标运行证据")
                    }
                    PluginStatusOverview(
                        model = PluginStatusModel(
                            title = tr("Runtime status", "运行状态"),
                            summary = summary,
                            state = overall,
                            stateDetail = tr(
                                "$hiddenCount hidden packages · $priorityCount priority items · ${state.extendedEntries.size} extended entries",
                                "隐藏 $hiddenCount 个包 · 优先级 $priorityCount 项 · 扩展入口 ${state.extendedEntries.size} 项"
                            ),
                            features = listOf(
                                PluginFeatureStatus(
                                    "filter",
                                    tr("Share / open-with / text filter", "分享 / 打开方式 / 文本过滤"),
                                    filterState,
                                    when (filterState) {
                                        PluginStatusState.OFF -> tr("Enable the system entry first", "请先启用系统入口")
                                        PluginStatusState.ERROR -> tr("Target reported entry_cleaner_unavailable", "目标报告 entry_cleaner_unavailable")
                                        PluginStatusState.VERIFIED -> tr("Observed target hook readiness", "已观察到目标 Hook 就绪")
                                        else -> tr("Rules saved; waiting for a scoped target process", "规则已保存，等待作用域内目标进程")
                                    }
                                ),
                                PluginFeatureStatus(
                                    "guard",
                                    tr("Component state guard", "组件状态保护"),
                                    if (stateGuard) PluginStatusState.READY else PluginStatusState.OFF,
                                    if (stateGuard) tr("Applied by the system_server entry", "由 system_server 入口应用") else tr("Disabled", "已关闭")
                                ),
                                PluginFeatureStatus(
                                    "discovery",
                                    tr("Discovery list filter", "候选列表过滤"),
                                    if (discoveryFilter) PluginStatusState.READY else PluginStatusState.OFF,
                                    if (discoveryFilter) tr("Applied to query results", "应用于查询结果") else tr("Disabled", "已关闭")
                                ),
                                PluginFeatureStatus(
                                    "root",
                                    tr("Root component actions", "Root 组件操作"),
                                    if (rootAuthorized) PluginStatusState.READY else PluginStatusState.NEEDS_SETUP,
                                    if (rootAuthorized) tr("Root is available for component operations", "Root 可用，可执行组件操作") else tr("Requires Root authorization in YPlugs", "需在 YPlugs 授权 Root")
                                )
                            ),
                            groups = listOf(
                                PluginStatusGroup(
                                    "policy",
                                    tr("Cleanup policy", "清理策略"),
                                    tr("Target user $userId · ${modeLabels.getOrElse(modeIndex) { modeLabels[0] }}", "目标用户 $userId · ${modeLabels.getOrElse(modeIndex) { modeLabels[0] }}"),
                                    listOf(
                                        PluginStatusRow(
                                            tr("System entry", "系统入口"),
                                            if (enabled) tr("Enabled", "已启用") else tr("Disabled", "已关闭"),
                                            tr("system_server entry filter", "system_server 入口过滤"),
                                            if (enabled) YHostedTone.SUCCESS else YHostedTone.NEUTRAL
                                        ),
                                        PluginStatusRow(
                                            tr("Filter mode", "过滤模式"),
                                            modeLabels.getOrElse(modeIndex) { modeLabels[0] },
                                            tr("Share / open-with / browser / text", "分享 / 打开方式 / 浏览器 / 文本"),
                                            YHostedTone.ACCENT
                                        ),
                                        PluginStatusRow(
                                            tr("Hidden packages", "隐藏包名"),
                                            hiddenCount.toString(),
                                            tr("Target user $userId", "目标用户 $userId"),
                                            YHostedTone.INFO
                                        ),
                                        PluginStatusRow(
                                            tr("Priority items", "优先级条目"),
                                            priorityCount.toString(),
                                            tr("Ordered share / open / browser / text rules", "分享 / 打开 / 浏览器 / 文本优先规则"),
                                            YHostedTone.INFO
                                        )
                                    )
                                ),
                                PluginStatusGroup(
                                    "runtime",
                                    tr("Plugin runtime", "插件运行状态"),
                                    state.summary,
                                    listOf(
                                        PluginStatusRow(
                                            "Root",
                                            rootStateText,
                                            tr("Supplied by the YPlugs host", "由 YPlugs 宿主提供"),
                                            if (rootAuthorized) YHostedTone.SUCCESS else YHostedTone.WARNING
                                        ),
                                        PluginStatusRow(
                                            tr("Locked components", "已锁定组件"),
                                            state.lockedKeys.size.toString(),
                                            tr("Protected from cleanup", "清理时保持锁定"),
                                            YHostedTone.NEUTRAL
                                        ),
                                        PluginStatusRow(
                                            tr("Disabled components", "已禁用组件"),
                                            state.disabledKeys.size.toString(),
                                            tr("Guard target list", "状态保护目标"),
                                            YHostedTone.NEUTRAL
                                        ),
                                        PluginStatusRow(
                                            tr("Extended entries", "扩展入口"),
                                            state.extendedEntries.size.toString(),
                                            if (state.extendedScanned) tr("Scanned", "已扫描") else tr("Not scanned", "尚未扫描"),
                                            if (state.extendedScanned) YHostedTone.INFO else YHostedTone.NEUTRAL
                                        ),
                                        PluginStatusRow(
                                            tr("Recent status", "最近状态"),
                                            state.status.ifBlank { "—" },
                                            if (state.hostStatus.isBlank()) "" else state.hostStatus,
                                            if (state.status.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO
                                        )
                                    )
                                )
                            ),
                            metrics = listOf(
                                PluginStatusMetric(tr("Hidden packages", "隐藏包名"), hiddenCount.toString(), tr("Target user $userId", "目标用户 $userId"), YHostedTone.ACCENT),
                                PluginStatusMetric(tr("Priority items", "优先级条目"), priorityCount.toString(), tr("Share / open / browser / text", "分享 / 打开 / 浏览器 / 文本"), YHostedTone.INFO),
                                PluginStatusMetric(tr("Share / open rules", "分享 / 打开规则"), "${normalizeSafe(shareList).size} / ${normalizeSafe(openList).size}", tr("Single share / open-with", "单文件分享 / 打开方式"), YHostedTone.NEUTRAL),
                                PluginStatusMetric(tr("Extended entries", "扩展入口"), state.extendedEntries.size.toString(), if (state.extendedScanned) tr("Scanned", "已扫描") else tr("Not scanned", "尚未扫描"), YHostedTone.INFO),
                                PluginStatusMetric(tr("Locked components", "已锁定组件"), state.lockedKeys.size.toString(), tr("Protected from cleanup", "清理时保持锁定"), YHostedTone.NEUTRAL),
                                PluginStatusMetric(tr("Disabled components", "已禁用组件"), state.disabledKeys.size.toString(), tr("Guard target list", "状态保护目标"), YHostedTone.WARNING),
                                PluginStatusMetric(tr("Operations", "操作记录"), state.log.size.toString(), tr("Recent plugin operations", "最近插件操作"), if (state.log.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.INFO)
                            ),
                        ),
                        zh = zh,
                        pluginId = "yentrycleaner",
                        onRefresh = { refreshStatus(zh) }
                    )
                }
                1 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(tr("System entry flags", "系统入口开关")) {
                        YSummary(tr("Changes take effect after saving the configuration in Settings.", "修改后请在“设置”页点击“保存配置”生效。"))
                        YHostedSwitchRow(tr("Enable system_server entry", "启用 system_server 入口"), enabled, { enabled = it })
                        YHostedSwitchRow(tr("Component state guard", "组件状态保护"), stateGuard, { stateGuard = it })
                        YHostedSwitchRow(tr("Discovery filter", "候选列表过滤"), discoveryFilter, { discoveryFilter = it })
                    }
                    YHostedSegmented(
                        labels = listOf(tr("Filter rules", "过滤规则"), tr("Priority", "优先排序"), tr("Scan & preview", "扫描与预览")),
                        selected = rulePage,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        onSelect = { rulePage = it }
                    )
                    if (rulePage == 0) {
                    YSection(tr("Filtered packages & target user", "隐藏/清理目标包名与用户")) {
                        YHostedActionRow(tr("Filtered packages (comma-separated)", "隐藏/清理目标包名（逗号分隔）"), icon = "edit", value = if (packages.isBlank()) tr("Blank = none", "留空=无") else normalizeSafe(packages).size.toString() + tr(" package(s)", " 个"), onClick = { editPackagesOpen = true })
                        YHostedActionRow(tr("Target user ID (default 0)", "目标用户 ID（默认 0）"), icon = "edit", value = userIdText, onClick = { editUserIdOpen = true })
                    }
                    YSection(tr("Share / open-with filter rules", "分享/打开方式过滤规则")) {
                        YSummary(tr(
                            "Filters queryIntentActivities candidates in system_server: Hide selected removes listed apps; Only selected keeps listed apps; Show all disables filtering. List order is the priority order.",
                            "在 system_server 中过滤 queryIntentActivities 候选：隐藏选中=从候选移除列表内应用；只显示选中=仅保留列表内应用；全部显示=暂停过滤。列表顺序即优先排序（靠前优先）。"
                        ))
                        YHostedChoiceRow(tr("Display mode", "过滤模式"), modeLabels, modeIndex, { modeIndex = it })
                        YHostedActionRow(tr("Share (single file)", "单文件分享"), icon = "edit", value = if (shareList.isBlank()) tr("none", "无") else normalizeSafe(shareList).size.toString() + tr(" package(s)", " 个"), onClick = { editShareOpen = true })
                        YHostedActionRow(tr("Multi-share (multiple files)", "多文件分享"), icon = "edit", value = if (multiShareList.isBlank()) tr("none", "无") else normalizeSafe(multiShareList).size.toString() + tr(" package(s)", " 个"), onClick = { editMultiShareOpen = true })
                        YHostedActionRow(tr("Open with / edit", "打开方式 / 编辑"), icon = "edit", value = if (openList.isBlank()) tr("none", "无") else normalizeSafe(openList).size.toString() + tr(" package(s)", " 个"), onClick = { editOpenOpen = true })
                        YHostedActionRow(tr("Open-with custom titles (pkg|title per line)", "打开方式自定义标题（每行 pkg|标题）"), icon = "edit", value = if (openTitles.isBlank()) tr("none", "无") else openTitles.lines().size.toString() + tr(" line(s)", " 行"), onClick = { editOpenTitlesOpen = true })
                        YHostedActionRow(tr("Browser (http/https links)", "浏览器（http/https 链接）"), icon = "edit", value = if (browserList.isBlank()) tr("none", "无") else normalizeSafe(browserList).size.toString() + tr(" package(s)", " 个"), onClick = { editBrowserOpen = true })
                        YHostedActionRow(tr("Text processing (PROCESS_TEXT)", "文本处理（PROCESS_TEXT）"), icon = "edit", value = if (textList.isBlank()) tr("none", "无") else normalizeSafe(textList).size.toString() + tr(" package(s)", " 个"), onClick = { editTextOpen = true })
                        YHostedActionRow(tr("Context rules (browser host / MIME / extension)", "上下文规则（浏览器域名 / MIME / 扩展名）"), icon = "edit", value = if (contextRules.isBlank()) tr("none", "无") else contextRules.lines().size.toString() + tr(" line(s)", " 行"), onClick = { editContextOpen = true })
                        YSummary(tr(
                            "One per line: kind|match|mode|packages. Kinds: browser/open/share/text; browser matches host (and subdomains), open/share/text match MIME or .extension; mode hide/only/all. Overrides the kind rule when matched.",
                            "每行一条：类别|匹配|模式|包名列表。类别：browser/open/share/text；browser 匹配域名（含子域名），open/share/text 匹配 MIME 或 .扩展名；模式 hide/only/all。匹配时覆盖该类别默认规则。"
                        ))
                    }
                    } else if (rulePage == 1) {
                    YSection(tr("Priority order editor (first wins)", "优先排序编辑（靠前优先）")) {
                        YHostedChoiceRow(tr("Category", "类别"), priorityLabels, priorityCategory, { priorityCategory = it })
                        if (priorityItems.isNotEmpty()) {
                            YSummary(tr("Long-press a card to drag reorder; swipe left/right to remove.", "长按卡片拖动排序；左右滑动移除。"))
                            YHostedRichGrid(
                                items = priorityItems.mapIndexed { index, pkg ->
                                    YHostedMediaItem(id = pkg, title = "${index + 1}. $pkg", subtitle = priorityLabels.getOrElse(priorityCategory) { "" }, icon = "apps")
                                },
                                columns = 1,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp, max = 420.dp),
                                onMove = { from, to ->
                                    val list = priorityItems.toMutableList()
                                    if (from in list.indices && to in list.indices) {
                                        val item = list.removeAt(from)
                                        list.add(to, item)
                                        setCurrentList(list.joinToString(","))
                                    }
                                },
                                onSwipe = { index, _ ->
                                    val list = priorityItems.toMutableList()
                                    if (index in list.indices) { list.removeAt(index); setCurrentList(list.joinToString(",")) }
                                },
                                onItemClick = { index, _ -> priorityActionIndex = index }
                            )
                        } else {
                            YHostedEmptyState(title = tr("(empty list)", "（列表为空）"), summary = tr("Add a package to start priority ordering", "添加包名后开始优先排序"))
                        }
                        YHostedActionRow(tr("Append package to current category", "添加包名到当前类别末尾"), icon = "add", onClick = { addPriorityOpen = true })
                        YHostedActionRow(tr("Reorder / remove selected", "调整顺序 / 移除所选"), icon = "edit", onClick = {
                            if (priorityItems.isEmpty()) ui.update { it.copy(status = tr("List is empty", "列表为空")) }
                            else prioritySelectOpen = true
                        })
                        YHostedActionRow(tr("Clear current category", "清空当前类别"), icon = "close", tone = YHostedTone.DANGER, onClick = { confirmClearPriority = true })
                    }                    } else {
                        YSection(tr("Scan & preview", "扫描与预览")) {
                            YSummary(tr("Scan installed candidates and preview how the current rules affect browser deep links.", "扫描已安装候选应用，并预览当前规则对浏览器深链的效果。"))
                            YHostedActionRow(tr("Scan candidates by category", "按类别扫描候选应用"), icon = "search", onClick = { openCategoryPicker(zh) })
                            YHostedActionRow(tr("Scan browser deep-link candidates", "扫描浏览器深链候选"), icon = "search", onClick = { scanBrowserCandidates(context, zh) })
                            YHostedActionRow(tr("Preview rule effect on browser candidates", "预览规则对浏览器候选的效果"), icon = "play", onClick = { previewRules(context, zh) })
                        }
                    }

                }
                2 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YHostedSegmented(
                        labels = listOf(tr("Extended entries", "扩展入口"), tr("Single component (Root)", "单组件 (Root)")),
                        selected = compPage,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        onSelect = { compPage = it }
                    )
                    if (compPage == 0) {
                    YSection(tr("Extended entries: tiles / shortcuts / widgets", "扩展入口：磁贴 / 快捷方式 / 小组件")) {
                        YSummary(tr(
                            "Read-only discovery of registered Quick Settings tiles, shortcuts and widgets; toggling needs Root and locked components are never modified.",
                            "只读发现系统登记的快捷设置磁贴、快捷方式与小组件；启停需要 Root，且已锁定的组件不会被修改。"
                        ))
                        YHostedActionRow(tr("Filter label / package / class", "筛选名称 / 包名 / 类名"), icon = "edit", value = extendedFilter.ifBlank { tr("none", "无") }, onClick = { editFilterOpen = true })
                        YHostedActionRow(tr("Scan extended entries", "扫描扩展入口"), icon = "search", onClick = { scanExtended(context, extendedFilter, userId, zh) })
                        YHostedChoiceRow(tr("Kind filter", "类型筛选"), listOf(tr("All", "全部"), "Tile", "Shortcut", "Widget"), listOf("all", "tile", "shortcut", "widget").indexOf(extendedKindFilter).coerceAtLeast(0), onSelect = { extendedKindFilter = listOf("all", "tile", "shortcut", "widget")[it] })
                        YHostedChoiceRow(tr("State filter", "状态筛选"), listOf(tr("All", "全部"), tr("Enabled", "已启用"), tr("Disabled", "已禁用")), listOf("all", "enabled", "disabled").indexOf(extendedStateFilter).coerceAtLeast(0), onSelect = { extendedStateFilter = listOf("all", "enabled", "disabled")[it] })
                        YHostedChoiceRow(tr("Owner filter", "应用类型筛选"), listOf(tr("All", "全部"), tr("User", "用户应用"), tr("System", "系统应用")), listOf("all", "user", "system").indexOf(extendedOwnerFilter).coerceAtLeast(0), onSelect = { extendedOwnerFilter = listOf("all", "user", "system")[it] })
                        YHostedActionRow(tr("Batch lock disabled components", "批量锁定已禁用组件"), icon = "lock", onClick = { batchLockComponents(zh, true) })
                        YHostedActionRow(tr("Batch lock all scanned entries", "批量锁定全部已扫描组件"), icon = "lock", onClick = { batchLockScanned(zh) })
                        YHostedActionRow(tr("Unlock all locked components", "解除全部锁定组件"), icon = "restore", onClick = { unlockAllComponents(zh) })
                        if (!state.extendedScanned) YHostedEmptyState(title = tr("Not scanned yet", "尚未扫描"), summary = tr("Press \"Scan extended entries\" to begin", "点击“扫描扩展入口”开始"))
                        else if (state.extendedEntries.isEmpty()) YHostedEmptyState(title = tr("No extended entries", "未发现扩展入口"), summary = tr("Clear filters and scan again", "尝试清除筛选条件后重新扫描"))
                        else {
                            val locked = state.lockedKeys.toSet()
                            val pm = context.packageManager
                            val visibleEntries = state.extendedEntries.filter { entry ->
                                if (extendedKindFilter != "all" && entry.kind() != extendedKindFilter) return@filter false
                                if (extendedStateFilter == "enabled" && !entry.enabled()) return@filter false
                                if (extendedStateFilter == "disabled" && entry.enabled()) return@filter false
                                if (extendedOwnerFilter != "all") {
                                    val system = try { (pm.getApplicationInfo(entry.pkg(), 0).flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0 } catch (_: Exception) { false }
                                    if (extendedOwnerFilter == "system" && !system) return@filter false
                                    if (extendedOwnerFilter == "user" && system) return@filter false
                                }
                                true
                            }
                            val grouped = visibleEntries.withIndex().groupBy { it.value.kind() }
                            val kindKeys = grouped.keys.toList()
                            YHostedSectionedList(
                                sections = kindKeys.map { kind ->
                                    val entries = grouped[kind].orEmpty()
                                    YHostedAccordionSection(
                                        "kind-$kind",
                                        EntryComponentCatalog.kindLabel(kind, zh) + " · " + entries.size,
                                        tr("Tap an entry for actions", "点击条目执行启停操作"),
                                        entries.map { indexed ->
                                            val entry = indexed.value
                                            val key = componentKey(userId, entry.pkg(), entry.cls())
                                            val lockMark = if (locked.contains(key)) (if (zh) " [已锁定]" else " [locked]") else ""
                                            YHostedListItem(
                                                title = lockMark + " · " + entry.label(),
                                                summary = entry.pkg() + "\n" + entry.cls(),
                                                value = if (entry.enabled()) tr("enabled", "已启用") else tr("disabled", "已禁用"),
                                                badgeTone = if (entry.enabled()) YHostedTone.SUCCESS else YHostedTone.WARNING,
                                                icon = "apps"
                                            )
                                        }
                                    )
                                },
                                onItemClick = { sectionIndex, itemIndex ->
                                    val kind = kindKeys.getOrNull(sectionIndex)
                                    val groupedEntries = grouped[kind]
                                    extendedActionIndex = groupedEntries?.getOrNull(itemIndex)?.index
                                }
                            )
                        }
                    }
                    } else {
                    YSection(tr("Single-component state (Root)", "单组件启停（Root）")) {
                        YHostedActionRow(tr("Package (com.example.app)", "包名 (com.example.app)"), icon = "edit", value = compPkg.ifBlank { tr("none", "无") }, onClick = { editCompPkgOpen = true })
                        YHostedActionRow(tr("Full component class", "完整类名 (com.example.app.ShareActivity)"), icon = "edit", value = compCls.ifBlank { tr("none", "无") }, onClick = { editCompClsOpen = true })
                        YHostedActionRow(tr("Pick installed app", "选择已安装应用"), icon = "search", onClick = { loadInstalledApps(context, zh) })
                        YHostedActionRow(tr("Toggle component state (Root)", "切换组件状态 (Root)"), icon = "play", onClick = { compActionOpen = true })
                        YHostedActionRow(tr("Reapply disabled list (Root)", "重新应用禁用列表 (Root)"), icon = "restore", onClick = { reapplyDisabled(zh) })
                    }                    }

                }
                3 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(tr("Data & backup", "数据与备份")) {
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "backup", tr("Configuration actions", "配置操作"), tr("Save, copy, import and export", "保存、复制、导入与导出"),
                                    listOf(
                                        YHostedListItem(tr("Save settings", "保存配置"), tr("Validate and persist settings", "验证并写入配置"), icon = "save"),
                                        YHostedListItem(tr("Copy rules JSON", "复制规则配置 JSON"), tr("Copy to clipboard", "复制到剪贴板"), icon = "copy"),
                                        YHostedListItem(tr("Import rules JSON", "导入规则 JSON"), tr("Import from clipboard", "从剪贴板导入"), icon = "upload"),
                                        YHostedListItem(tr("Export rules backup JSON", "导出规则备份 JSON"), tr("Save to file", "保存到文件"), icon = "download"),
                                        YHostedListItem(tr("Restore default settings", "恢复默认设置"), tr("Reset flags, filters and package lists", "重置开关、过滤规则与包名列表"), icon = "restore", badgeTone = YHostedTone.WARNING)
                                    )
                                )
                            ),
                            onItemClick = { _, index ->
                                when (index) {
                                    0 -> {
                                        val pkgs: String
                                        val uid: Int
                                        val share: String
                                        val open: String
                                        val browser: String
                                        val text: String
                                        try {
                                            pkgs = normalizePackages(packages)
                                            uid = userIdText.trim().toIntOrNull() ?: throw IllegalArgumentException("userId")
                                            if (uid < 0 || uid > 21474) throw IllegalArgumentException("userId")
                                            share = normalizeOrdered(shareList)
                                            open = normalizeOrdered(openList)
                                            browser = normalizeOrdered(browserList)
                                            text = normalizeOrdered(textList)
                                        } catch (_: Exception) {
                                            ui.update { it.copy(status = tr("Invalid package list or user ID", "包名或用户 ID 无效")) }
                                            return@YHostedSectionedList
                                        }
                                        packages = pkgs
                                        shareList = share; openList = open; browserList = browser; textList = text
                                        val changes = LinkedHashMap<String, Any>()
                                        changes["enabled"] = enabled
                                        changes["stateGuard"] = stateGuard
                                        changes["discoveryFilter"] = discoveryFilter
                                        changes["hiddenPackages"] = pkgs
                                        changes["userId"] = uid
                                        changes["displayMode"] = modeValues[modeIndex]
                                        changes["share"] = share
                                        changes["multiShare"] = normalizeOrdered(multiShareList)
                                        changes["openTitles"] = openTitles.trim()
                                        changes["open"] = open
                                        changes["browser"] = browser
                                        changes["text"] = text
                                        changes["contextRules"] = contextRules.trim()
                                        saveSettings(changes, zh)
                                    }
                                    1 -> copyRulesJson(zh)
                                    2 -> importOpen = true
                                    3 -> exportBackup(zh)
                                    4 -> confirmRestoreDefaults = true
                                }
                            }
                        )
                    }
                    YSection(tr("Current configuration preview", "当前配置预览")) {
                        YHostedJsonTreeView(configJson)
                    }
                }
                4 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(tr("YPlugs host component audit", "YPlugs 宿主组件审计")) {
                        YSummary(tr("Inspect component state and resolver info through host Root", "通过宿主 Root 读取组件启用状态与解析器信息"))
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "audit", tr("Host audit operations", "宿主审计操作"), tr("Run through YPlugs Root", "通过 YPlugs Root 执行"),
                                    listOf(
                                        YHostedListItem(tr("Package to audit (defaults to first hidden package)", "审计包名（默认首个隐藏包）"), auditPkg.ifBlank { tr("defaults to first hidden package", "默认首个隐藏包") }, icon = "edit"),
                                        YHostedListItem(tr("Audit package", "审计指定包名"), tr("Read component state and resolver info", "读取组件启用状态与解析器信息"), icon = "search"),
                                        YHostedListItem(tr("Audit first package above", "审计上方首个包名"), tr("Use the first hidden package", "使用隐藏包列表中的首个包名"), icon = "search"),
                                        YHostedListItem(tr("Audit all hidden packages", "审计所有隐藏包名"), tr("Batch audit hidden packages", "批量读取隐藏包组件状态"), icon = "search")
                                    )
                                )
                            ),
                            onItemClick = { _, index ->
                                when (index) {
                                    0 -> editAuditOpen = true
                                    1 -> {
                                        var pkg = auditPkg.trim()
                                        if (pkg.isEmpty()) pkg = packages.trim().split(Regex("[,\\s]+")).firstOrNull().orEmpty()
                                        auditPackage(pkg, zh)
                                    }
                                    2 -> {
                                        val first = packages.trim().split(Regex("[,\\s]+")).firstOrNull().orEmpty()
                                        if (first.isEmpty()) ui.update { it.copy(hostStatus = tr("Enter a package first", "请先填写包名")) }
                                        else auditPackage(first, zh)
                                    }
                                    3 -> auditMany(normalizeSafe(packages), zh)
                                }
                            }
                        )
                    }

                }
                else -> Unit

            }
        }

        if (editPackagesOpen) {
            YHostedPromptDialog(title = tr("Filtered packages", "隐藏/清理目标包名"), initial = packages, hint = tr("comma-separated", "逗号分隔"), onSave = { packages = it; editPackagesOpen = false }, onDismiss = { editPackagesOpen = false })
        }
        if (editUserIdOpen) {
            YHostedPromptDialog(title = tr("Target user ID", "目标用户 ID"), initial = userIdText, numeric = true, onSave = { userIdText = it; editUserIdOpen = false }, onDismiss = { editUserIdOpen = false })
        }
        if (editShareOpen) {
            YHostedPromptDialog(title = tr("Share candidate packages", "分享候选包名"), initial = shareList, hint = tr("comma-separated", "逗号分隔"), onSave = { shareList = it; editShareOpen = false }, onDismiss = { editShareOpen = false })
        }
        if (editMultiShareOpen) {
            YHostedPromptDialog(title = tr("Multi-share candidate packages", "多文件分享候选包名"), initial = multiShareList, hint = tr("comma-separated", "逗号分隔"), onSave = { multiShareList = it; editMultiShareOpen = false }, onDismiss = { editMultiShareOpen = false })
        }
        if (editOpenTitlesOpen) {
            YHostedPromptDialog(title = tr("Open-with custom titles", "打开方式自定义标题"), initial = openTitles, multiline = true, hint = "com.example.app|Custom title", onSave = { openTitles = it; editOpenTitlesOpen = false }, onDismiss = { editOpenTitlesOpen = false })
        }
        if (editOpenOpen) {
            YHostedPromptDialog(title = tr("Open-with candidate packages", "打开方式候选包名"), initial = openList, hint = tr("comma-separated", "逗号分隔"), onSave = { openList = it; editOpenOpen = false }, onDismiss = { editOpenOpen = false })
        }
        if (editBrowserOpen) {
            YHostedPromptDialog(title = tr("Browser candidate packages", "浏览器候选包名"), initial = browserList, hint = tr("comma-separated", "逗号分隔"), onSave = { browserList = it; editBrowserOpen = false }, onDismiss = { editBrowserOpen = false })
        }
        if (editTextOpen) {
            YHostedPromptDialog(title = tr("Text processing candidate packages", "文本处理候选包名"), initial = textList, hint = tr("comma-separated", "逗号分隔"), onSave = { textList = it; editTextOpen = false }, onDismiss = { editTextOpen = false })
        }
        if (editContextOpen) {
            YHostedPromptDialog(title = tr("Context rules", "上下文规则"), initial = contextRules, multiline = true, hint = "browser|example.com|hide|com.example.browser", onSave = { contextRules = it; editContextOpen = false }, onDismiss = { editContextOpen = false })
        }
        if (editFilterOpen) {
            YHostedPromptDialog(title = tr("Filter label / package / class", "筛选名称 / 包名 / 类名"), initial = extendedFilter, onSave = { extendedFilter = it; editFilterOpen = false }, onDismiss = { editFilterOpen = false })
        }
        if (editCompPkgOpen) {
            YHostedPromptDialog(title = tr("Package", "包名"), initial = compPkg, hint = "com.example.app", onSave = { compPkg = it; editCompPkgOpen = false }, onDismiss = { editCompPkgOpen = false })
        }
        if (editCompClsOpen) {
            YHostedPromptDialog(title = tr("Full component class", "完整类名"), initial = compCls, hint = "com.example.app.ShareActivity", onSave = { compCls = it; editCompClsOpen = false }, onDismiss = { editCompClsOpen = false })
        }
        if (editAuditOpen) {
            YHostedPromptDialog(title = tr("Package to audit", "审计包名"), initial = auditPkg, hint = "com.example.app", onSave = { auditPkg = it; editAuditOpen = false }, onDismiss = { editAuditOpen = false })
        }
        if (addPriorityOpen) {
            YHostedPromptDialog(
                title = tr("Append package to current category", "添加包名到当前类别末尾"),
                hint = "com.example.app",
                validator = { raw -> if (!packageRegex.matches(raw)) tr("Invalid package", "包名无效") else null },
                onSave = { pkg -> setCurrentList(appendOrdered(currentList(), pkg)); addPriorityOpen = false },
                onDismiss = { addPriorityOpen = false }
            )
        }
        if (prioritySelectOpen) {
            YHostedChoiceDialog(
                title = tr("Select package", "选择要调整的包名"),
                labels = priorityItems,
                selected = -1,
                onSelect = { index -> prioritySelectOpen = false; priorityActionIndex = index },
                onDismiss = { prioritySelectOpen = false }
            )
        }
        priorityActionIndex?.let { index ->
            val pkg = priorityItems.getOrNull(index)
            if (pkg == null) priorityActionIndex = null
            else {
                YHostedActionSheet(
                    title = pkg,
                    items = listOf(
                        YHostedAction(tr("Move up", "上移"), null, YHostedTone.ACCENT, index > 0, Runnable {
                            val list = priorityItems.toMutableList()
                            if (index > 0) { val tmp = list[index]; list[index] = list[index - 1]; list[index - 1] = tmp }
                            setCurrentList(list.joinToString(","))
                            priorityActionIndex = null
                        }),
                        YHostedAction(tr("Move down", "下移"), null, YHostedTone.ACCENT, index < priorityItems.size - 1, Runnable {
                            val list = priorityItems.toMutableList()
                            if (index < list.size - 1) { val tmp = list[index]; list[index] = list[index + 1]; list[index + 1] = tmp }
                            setCurrentList(list.joinToString(","))
                            priorityActionIndex = null
                        }),
                        YHostedAction(tr("Remove", "移除"), null, YHostedTone.DANGER, true, Runnable {
                            val list = priorityItems.toMutableList()
                            if (index in list.indices) list.removeAt(index)
                            setCurrentList(list.joinToString(","))
                            priorityActionIndex = null
                        })
                    ),
                    onDismiss = { priorityActionIndex = null }
                )
            }
        }
        if (importOpen) {
            YHostedPromptDialog(
                title = tr("Import rules (v1–v11 compatible)", "导入规则（兼容 v1–v11）"),
                multiline = true,
                hint = tr("Paste rules JSON / YSuite backup", "粘贴规则 JSON 或 YSuite 备份"),
                onSave = { raw ->
                    try {
                        val imported = JSONObject(raw.trim())
                        if (imported.has("version") && imported.has("rules")) {
                            val version = imported.optInt("version", 0)
                            if (version !in 1..11) throw IllegalArgumentException("version")
                            val rules = imported.optJSONArray("rules") ?: JSONArray()
                            val share = LinkedHashSet(normalizeSafe(shareList))
                            val multi = LinkedHashSet(normalizeSafe(multiShareList))
                            val open = LinkedHashSet(normalizeSafe(openList))
                            val browser = LinkedHashSet(normalizeSafe(browserList))
                            val text = LinkedHashSet(normalizeSafe(textList))
                            for (i in 0 until rules.length()) {
                                val rule = rules.optJSONObject(i) ?: continue
                                val kind = rule.optString("kind").uppercase(Locale.ROOT)
                                val pkg = rule.optString("packageName").trim()
                                if (!YPluginProtocol.validPackage(pkg)) continue
                                when (kind) {
                                    "SHARE" -> share.add(pkg)
                                    "SHARE_MULTIPLE" -> multi.add(pkg)
                                    "OPEN" -> open.add(pkg)
                                    "BROWSER", "DEEP_LINK" -> browser.add(pkg)
                                    "PROCESS_TEXT" -> text.add(pkg)
                                }
                            }
                            shareList = share.joinToString(",")
                            multiShareList = multi.joinToString(",")
                            openList = open.joinToString(",")
                            browserList = browser.joinToString(",")
                            textList = text.joinToString(",")
                            val hidden = imported.optJSONArray("hiddenFromApps")
                            if (hidden != null) {
                                val pkgs = LinkedHashSet(normalizeSafe(packages))
                                for (i in 0 until hidden.length()) {
                                    val pkg = hidden.optString(i).trim()
                                    if (YPluginProtocol.validPackage(pkg)) pkgs.add(pkg)
                                }
                                packages = pkgs.joinToString(",")
                            }
                            val mode = imported.optString("displayMode", "").uppercase(Locale.ROOT)
                            modeIndex = when (mode) {
                                "SHOW_ALL" -> modeValues.indexOf("all")
                                "SHOW_SELECTED" -> modeValues.indexOf("only")
                                "HIDE_SELECTED" -> modeValues.indexOf("hide")
                                else -> if (version < 3) (if (imported.optBoolean("blacklist", true)) modeValues.indexOf("hide") else modeValues.indexOf("only")) else modeValues.indexOf("hide")
                            }.coerceAtLeast(0)
                            ui.update { it.copy(status = tr("Imported YSuite backup v$version (${rules.length()} component rules); press Save settings", "已导入 YSuite v$version 备份（${rules.length()} 条组件规则），请点击保存配置")) }
                        } else {
                            packages = normalizePackages(imported.optString("hiddenPackages", packages))
                            shareList = normalizeOrdered(imported.optString("share", shareList))
                            multiShareList = normalizeOrdered(imported.optString("multiShare", multiShareList))
                            openTitles = imported.optString("openTitles", openTitles)
                            openList = normalizeOrdered(imported.optString("open", openList))
                            browserList = normalizeOrdered(imported.optString("browser", browserList))
                            textList = normalizeOrdered(imported.optString("text", textList))
                            contextRules = imported.optString("contextRules", contextRules)
                            val m = modeValues.indexOf(imported.optString("displayMode", "hide"))
                            if (m >= 0) modeIndex = m
                            enabled = imported.optBoolean("enabled", enabled)
                            stateGuard = imported.optBoolean("stateGuard", stateGuard)
                            discoveryFilter = imported.optBoolean("discoveryFilter", discoveryFilter)
                            if (imported.has("userId")) userIdText = imported.optInt("userId", 0).toString()
                            ui.update { it.copy(status = tr("Imported rules loaded; press Save settings", "已填入导入规则，请点击保存配置")) }
                        }
                    } catch (_: Exception) { ui.update { it.copy(status = tr("Invalid rules JSON", "规则 JSON 无效")) } }
                    importOpen = false
                },
                onDismiss = { importOpen = false }
            )
        }
        if (state.appPickerOpen && state.appLabels.isNotEmpty()) {
            YHostedChoiceDialog(
                title = tr("Select app", "选择应用"),
                labels = state.appLabels,
                selected = -1,
                onSelect = { index ->
                    val pkg = state.appPackages.getOrNull(index)
                    ui.update { it.copy(appPickerOpen = false) }
                    if (pkg != null) compPkg = pkg
                },
                onDismiss = { ui.update { it.copy(appPickerOpen = false) } }
            )
        }
        if (state.categoryPickerOpen) {
            YHostedChoiceDialog(
                title = tr("Select intent category", "选择意图类别"),
                labels = state.categoryLabels,
                selected = -1,
                onSelect = { index -> scanCandidates(context, index, zh) },
                onDismiss = { ui.update { it.copy(categoryPickerOpen = false) } }
            )
        }
        if (state.candidatePickerOpen) {
            YHostedChoiceDialog(
                title = state.candidateTitle,
                labels = state.candidateLabels,
                selected = -1,
                onSelect = { index ->
                    val pkg = state.candidatePackages.getOrNull(index)
                    ui.update { it.copy(candidatePickerOpen = false, candidatePkg = pkg) }
                },
                onDismiss = { ui.update { it.copy(candidatePickerOpen = false) } }
            )
        }
        state.candidatePkg?.let { pkg ->
            YHostedActionSheet(
                title = pkg,
                items = listOf(
                    YHostedAction(tr("Add to open-with priority", "加入打开方式优先列表"), null, YHostedTone.ACCENT, true, Runnable {
                        openList = appendOrdered(openList, pkg); ui.update { it.copy(candidatePkg = null) }
                    }),
                    YHostedAction(tr("Add to browser priority", "加入浏览器优先列表"), null, YHostedTone.ACCENT, true, Runnable {
                        browserList = appendOrdered(browserList, pkg); ui.update { it.copy(candidatePkg = null) }
                    }),
                    YHostedAction(tr("Add to share priority", "加入分享优先列表"), null, YHostedTone.ACCENT, true, Runnable {
                        shareList = appendOrdered(shareList, pkg); ui.update { it.copy(candidatePkg = null) }
                    }),
                    YHostedAction(tr("Add to hidden packages", "加入隐藏/清理包名"), null, YHostedTone.ACCENT, true, Runnable {
                        packages = appendSet(packages, pkg); ui.update { it.copy(candidatePkg = null) }
                    }),
                    YHostedAction(tr("Copy package", "复制包名"), null, YHostedTone.ACCENT, true, Runnable {
                        try { pluginHost.writeClipboard("YEntryCleaner", pkg) } catch (_: SecurityException) { }
                        ui.update { it.copy(candidatePkg = null, status = tr("Package copied", "已复制包名")) }
                    })
                ),
                onDismiss = { ui.update { it.copy(candidatePkg = null) } }
            )
        }
        if (state.browserPickerOpen) {
            YHostedChoiceDialog(
                title = tr("Add browser to priority list", "选择浏览器加入优先列表"),
                labels = state.browserLabels,
                selected = -1,
                onSelect = { index ->
                    val pkg = state.browserPackages.getOrNull(index)
                    ui.update { it.copy(browserPickerOpen = false) }
                    if (pkg != null) browserList = appendOrdered(browserList, pkg)
                },
                onDismiss = { ui.update { it.copy(browserPickerOpen = false) } }
            )
        }
        if (confirmClearPriority) {
            YHostedConfirmDialog(
                title = tr("Clear current category", "清空当前类别"),
                message = tr("This clears the package list for ${priorityLabels.getOrElse(priorityCategory) { "" }}. Other categories are unchanged.", "将清空“${priorityLabels.getOrElse(priorityCategory) { "" }}”类别的包名列表，其他类别不受影响。"),
                danger = true,
                onConfirm = { confirmClearPriority = false; setCurrentList("") },
                onDismiss = { confirmClearPriority = false }
            )
        }
        if (confirmRestoreDefaults) {
            YHostedConfirmDialog(
                title = tr("Restore default settings?", "恢复默认设置？"),
                message = tr("This resets entry flags, filter rules, priority lists and package lists.", "将重置系统入口开关、过滤规则、优先排序列表与包名列表。"),
                danger = true,
                onConfirm = {
                    confirmRestoreDefaults = false
                    enabled = false
                    stateGuard = false
                    discoveryFilter = false
                    packages = ""
                    userIdText = "0"
                    modeIndex = 0
                    shareList = ""; multiShareList = ""; openTitles = ""; openList = ""; browserList = ""; textList = ""; contextRules = ""
                    val defaults = LinkedHashMap<String, Any>()
                    defaults["enabled"] = false
                    defaults["stateGuard"] = false
                    defaults["discoveryFilter"] = false
                    defaults["hiddenPackages"] = ""
                    defaults["userId"] = 0
                    defaults["displayMode"] = "hide"
                    defaults["share"] = ""
                    defaults["multiShare"] = ""
                    defaults["openTitles"] = ""
                    defaults["open"] = ""
                    defaults["browser"] = ""
                    defaults["text"] = ""
                    defaults["contextRules"] = ""
                    saveSettings(defaults, zh)
                },
                onDismiss = { confirmRestoreDefaults = false }
            )
        }
        if (compActionOpen) {
            YHostedActionSheet(
                title = compPkg + "/" + compCls,
                items = listOf(
                    YHostedAction(tr("Enable component", "启用此组件"), null, YHostedTone.ACCENT, true, Runnable {
                        compActionOpen = false
                        if (!ComponentStatePolicy.valid(compPkg.trim(), compCls.trim(), userId)) {
                            ui.update { it.copy(status = tr("Invalid component identity", "组件标识无效")) }
                        } else {
                            val key = componentKey(userId, compPkg.trim(), compCls.trim())
                            if (state.lockedKeys.contains(key)) ui.update { it.copy(status = tr("Component is locked; unlock it first", "组件已锁定，请先解除锁定")) }
                            else applyComponentState(context, compPkg.trim(), compCls.trim(), userId, true, zh)
                        }
                    }),
                    YHostedAction(tr("Disable component", "禁用此组件"), null, YHostedTone.ACCENT, true, Runnable {
                        compActionOpen = false
                        if (!ComponentStatePolicy.valid(compPkg.trim(), compCls.trim(), userId)) {
                            ui.update { it.copy(status = tr("Invalid component identity", "组件标识无效")) }
                        } else {
                            val key = componentKey(userId, compPkg.trim(), compCls.trim())
                            if (state.lockedKeys.contains(key)) ui.update { it.copy(status = tr("Component is locked; unlock it first", "组件已锁定，请先解除锁定")) }
                            else applyComponentState(context, compPkg.trim(), compCls.trim(), userId, false, zh)
                        }
                    }),
                    YHostedAction(tr("Lock / unlock", "锁定 / 解除锁定"), null, YHostedTone.ACCENT, true, Runnable {
                        compActionOpen = false
                        val pkg = compPkg.trim()
                        val cls = compCls.trim()
                        if (!ComponentStatePolicy.valid(pkg, cls, userId)) {
                            ui.update { it.copy(status = tr("Invalid component identity", "组件标识无效")) }
                        } else {
                            val key = componentKey(userId, pkg, cls)
                            toggleLock(pkg, cls, userId, !state.lockedKeys.contains(key), zh)
                        }
                    })
                ),
                onDismiss = { compActionOpen = false }
            )
        }
        extendedActionIndex?.let { index ->
            val entry = state.extendedEntries.getOrNull(index)
            if (entry == null) extendedActionIndex = null
            else {
                val key = componentKey(userId, entry.pkg(), entry.cls())
                val isLocked = state.lockedKeys.contains(key)
                YHostedActionSheet(
                    title = entry.label() + " · " + entry.pkg() + "/" + entry.cls(),
                    items = listOf(
                        YHostedAction(tr("Enable component (Root)", "启用此组件 (Root)"), null, YHostedTone.ACCENT, !isLocked, Runnable {
                            extendedActionIndex = null
                            if (isLocked) ui.update { it.copy(status = tr("Component is locked; unlock it first", "组件已锁定，请先解除锁定")) }
                            else applyComponentState(context, entry.pkg(), entry.cls(), userId, true, zh)
                        }),
                        YHostedAction(tr("Disable component (Root)", "禁用此组件 (Root)"), null, YHostedTone.ACCENT, !isLocked, Runnable {
                            extendedActionIndex = null
                            if (isLocked) ui.update { it.copy(status = tr("Component is locked; unlock it first", "组件已锁定，请先解除锁定")) }
                            else applyComponentState(context, entry.pkg(), entry.cls(), userId, false, zh)
                        }),
                        YHostedAction(if (isLocked) tr("Unlock", "解除锁定") else tr("Lock component", "锁定此组件"), null, YHostedTone.ACCENT, true, Runnable {
                            extendedActionIndex = null
                            toggleLock(entry.pkg(), entry.cls(), userId, !isLocked, zh)
                        }),
                        YHostedAction(tr("Copy component id", "复制组件标识"), null, YHostedTone.ACCENT, true, Runnable {
                            extendedActionIndex = null
                            try { pluginHost.writeClipboard("YEntryCleaner", entry.pkg() + "/" + entry.cls()) } catch (_: SecurityException) { }
                            ui.update { it.copy(status = tr("Component copied", "已复制组件标识")) }
                        })
                    ),
                    onDismiss = { extendedActionIndex = null }
                )
            }
        }
    }
}
