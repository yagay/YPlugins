package com.yagay.yplugins.shared

import android.content.Context
import com.yagay.common.hosted.YHostedTone
import org.json.JSONObject
import java.io.File

enum class PluginStatusState(val tone: YHostedTone) {
    LOCAL(YHostedTone.INFO),
    OFF(YHostedTone.NEUTRAL),
    NEEDS_SETUP(YHostedTone.WARNING),
    READY(YHostedTone.INFO),
    VERIFIED(YHostedTone.SUCCESS),
    PARTIAL(YHostedTone.WARNING),
    ERROR(YHostedTone.DANGER),
    UNSUPPORTED(YHostedTone.NEUTRAL),
    UNKNOWN(YHostedTone.NEUTRAL),
    RESTART_REQUIRED(YHostedTone.WARNING);

    fun label(zh: Boolean): String = when (this) {
        LOCAL -> if (zh) "插件自身" else "Local"
        OFF -> if (zh) "未启用" else "Off"
        NEEDS_SETUP -> if (zh) "待配置" else "Needs setup"
        READY -> if (zh) "已就绪 · 待验证" else "Ready · unverified"
        VERIFIED -> if (zh) "已观察生效" else "Observed"
        PARTIAL -> if (zh) "部分可用" else "Partial"
        ERROR -> if (zh) "需处理" else "Needs attention"
        UNSUPPORTED -> if (zh) "不支持" else "Unsupported"
        UNKNOWN -> if (zh) "未检测" else "Unknown"
        RESTART_REQUIRED -> if (zh) "需重启" else "Restart required"
    }
}

data class PluginFeatureStatus(
    val key: String,
    val title: String,
    val state: PluginStatusState,
    val reason: String = ""
)

data class PluginStatusRow(
    val label: String,
    val value: String,
    val summary: String = "",
    val tone: YHostedTone = YHostedTone.NEUTRAL
)

data class PluginStatusGroup(
    val id: String,
    val title: String,
    val summary: String = "",
    val rows: List<PluginStatusRow> = emptyList()
)

data class PluginStatusMetric(
    val label: String,
    val value: String,
    val summary: String = "",
    val tone: YHostedTone = YHostedTone.NEUTRAL
)

data class PluginStatusModel(
    val title: String,
    val summary: String,
    val state: PluginStatusState,
    val stateDetail: String = "",
    val features: List<PluginFeatureStatus> = emptyList(),
    val groups: List<PluginStatusGroup> = emptyList(),
    val metrics: List<PluginStatusMetric> = emptyList(),
    val note: String = "",
    val updatedAt: Long = System.currentTimeMillis()
)

data class PluginHostSnapshot(
    val available: Boolean = false,
    val pluginStatus: String = "",
    val pluginName: String = "",
    val pluginVersion: String = "",
    val frameworkConnected: Boolean = false,
    val synced: Boolean = false,
    val scopeDesired: Int = 0,
    val scopeGranted: Int = 0,
    val runningTargets: Int = 0,
    val capabilitiesGranted: Int = 0,
    val capabilitiesTotal: Int = 0,
    val desiredPackages: List<String> = emptyList(),
    val grantedPackages: List<String> = emptyList(),
    val runningProcesses: List<String> = emptyList(),
    val hostScopePackages: List<String> = emptyList(),
    val hostRunningProcesses: List<String> = emptyList(),
    val updatedAt: Long = 0L
)

data class PluginHostEvidence(
    val code: String,
    val packageName: String,
    val observedAt: Long,
    val source: String
)

data class PluginHostEvidenceState(
    val available: Boolean = false,
    val rootAuthorized: Boolean = false,
    val entries: List<PluginHostEvidence> = emptyList(),
    val updatedAt: Long = 0L
)

object PluginStatusHost {
    private const val DIR = "plugin-status"
    private const val HOST_FILE = "host-status.json"
    private const val EVIDENCE_FILE = "host-evidence.json"
    private const val FRESH_MS = 5 * 60_000L
    private const val MAX_EVIDENCE = 12
    private val requiredScopes = mapOf(
        "yentrycleaner" to listOf("system"),
        "yfiles" to listOf("com.android.documentsui", "com.google.android.documentsui"),
        "yfloat" to listOf("system", "com.google.android.googlequicksearchbox"),
        "yminiguard" to listOf("system"),
        "ynfc" to listOf("com.android.nfc"),
        "ynotify" to listOf("system", "com.android.systemui")
    )
    private val noTargetScopePlugins = setOf("ytaskmanager")

    fun requiredPackages(pluginId: String): List<String> = requiredScopes[pluginId].orEmpty()

    fun installedPackages(context: Context?, packages: List<String>): Set<String>? {
        if (context == null) return null
        val candidates = packages.filter { it != "system" }
        if (candidates.isEmpty()) return emptySet()
        val found = candidates.filter { pkg ->
            runCatching { context.packageManager.getPackageInfo(pkg, 0) }.isSuccess
        }.toSet()
        return if (found.isEmpty()) null else found
    }

    private fun file(context: Context?, name: String): File? {
        val app = context ?: return null
        return File(File(app.filesDir, DIR), name)
    }

    private fun stringList(array: org.json.JSONArray?): List<String> {
        if (array == null) return emptyList()
        val result = ArrayList<String>(array.length())
        for (index in 0 until array.length()) {
            val value = array.optString(index).trim()
            if (value.isNotEmpty()) result.add(value)
        }
        return result
    }

    fun snapshot(context: Context?, pluginId: String): PluginHostSnapshot {
        val target = file(context, HOST_FILE) ?: return PluginHostSnapshot()
        if (!target.isFile) return PluginHostSnapshot()
        return try {
            val root = JSONObject(target.readText(Charsets.UTF_8))
            val item = root.optJSONObject("plugins")?.optJSONObject(pluginId)
                ?: return PluginHostSnapshot()
            PluginHostSnapshot(
                available = true,
                pluginStatus = item.optString("status"),
                pluginName = item.optString("name"),
                pluginVersion = item.optString("version"),
                frameworkConnected = item.optBoolean("frameworkConnected", false),
                synced = item.optBoolean("synced", false),
                scopeDesired = item.optInt("scopeDesired", 0),
                scopeGranted = item.optInt("scopeGranted", 0),
                runningTargets = item.optInt("runningTargets", 0),
                capabilitiesGranted = item.optInt("capabilitiesGranted", 0),
                capabilitiesTotal = item.optInt("capabilitiesTotal", 0),
                desiredPackages = stringList(item.optJSONArray("desiredPackages")),
                grantedPackages = stringList(item.optJSONArray("grantedPackages")),
                runningProcesses = stringList(item.optJSONArray("runningProcesses")),
                hostScopePackages = stringList(root.optJSONArray("scopePackages")),
                hostRunningProcesses = stringList(root.optJSONArray("runningProcesses")),
                updatedAt = item.optLong("updatedAt", root.optLong("updatedAt", target.lastModified()))
            )
        } catch (_: Exception) {
            PluginHostSnapshot()
        }
    }

    fun evidence(context: Context?, pluginId: String): PluginHostEvidenceState {
        val target = file(context, EVIDENCE_FILE) ?: return PluginHostEvidenceState()
        if (!target.isFile) return PluginHostEvidenceState()
        return try {
            val root = JSONObject(target.readText(Charsets.UTF_8))
            val array = root.optJSONObject("entries")?.optJSONArray(pluginId)
            val seen = HashMap<String, PluginHostEvidence>()
            if (array != null) {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val code = item.optString("code").takeIf { it.isNotBlank() } ?: continue
                    val pkg = item.optString("packageName")
                    val entry = PluginHostEvidence(
                        code = code,
                        packageName = pkg,
                        observedAt = item.optLong("observedAt", 0L),
                        source = item.optString("source", "logcat")
                    )
                    val key = "$code|$pkg"
                    val previous = seen[key]
                    if (previous == null || entry.observedAt > previous.observedAt) seen[key] = entry
                }
            }
            PluginHostEvidenceState(
                available = true,
                rootAuthorized = root.optBoolean("rootAuthorized", false),
                entries = seen.values.sortedByDescending { it.observedAt }.take(MAX_EVIDENCE),
                updatedAt = root.optLong("updatedAt", target.lastModified())
            )
        } catch (_: Exception) {
            PluginHostEvidenceState()
        }
    }

    private fun scopeConnected(pkg: String, scope: Set<String>): Boolean =
        pkg in scope || (pkg == "system" && ("android" in scope || "system_server" in scope))

    private fun targetRunning(pkg: String, running: Set<String>): Boolean =
        running.any { process ->
            process == pkg || process.startsWith("$pkg:") ||
                (pkg == "system" && (process == "system_server" || process == "android"))
        }

    fun hostGroup(
        snapshot: PluginHostSnapshot,
        zh: Boolean,
        pluginId: String = "",
        installedPackages: Set<String>? = null
    ): PluginStatusGroup {
        val required = requiredScopes[pluginId].orEmpty()
        if (!snapshot.available) {
            val rows = ArrayList<PluginStatusRow>()
            rows.add(
                PluginStatusRow(
                    label = if (zh) "运行模式" else "Run mode",
                    value = if (zh) "独立 App" else "Standalone",
                    summary = if (zh) "由独立壳提供权限与日志" else "Standalone shell supplies permissions and logs",
                    tone = YHostedTone.INFO
                )
            )
            rows.add(
                PluginStatusRow(
                    label = if (zh) "宿主状态" else "Host state",
                    value = if (zh) "未连接" else "Unavailable",
                    summary = if (zh) "未检测到 YPlugs 状态快照" else "No YPlugs status snapshot found",
                    tone = YHostedTone.NEUTRAL
                )
            )
            if (required.isNotEmpty()) {
                rows.add(
                    PluginStatusRow(
                        label = if (zh) "需要的作用域" else "Required scopes",
                        value = required.joinToString(", "),
                        summary = if (zh) "独立运行 · 无法确认 LSPosed 接入状态" else "Standalone · LSPosed connection unavailable",
                        tone = YHostedTone.INFO
                    )
                )
            }
            return PluginStatusGroup(
                id = "host",
                title = if (zh) "宿主与生命周期" else "Host & lifecycle",
                summary = if (zh) "独立运行 · 无宿主状态" else "Standalone · no host state",
                rows = rows
            )
        }
        val (lifecycleLabel, lifecycleTone) = when (snapshot.pluginStatus) {
            "active" -> (if (zh) "已激活" else "Active") to YHostedTone.SUCCESS
            "disabled" -> (if (zh) "未激活" else "Inactive") to YHostedTone.NEUTRAL
            "restart_required" -> (if (zh) "需重启" else "Restart required") to YHostedTone.WARNING
            "legacy_update_required" -> (if (zh) "需更新" else "Update required") to YHostedTone.WARNING
            "startup_interrupted", "start_failed" -> (if (zh) "启动失败" else "Start failed") to YHostedTone.DANGER
            else -> (if (zh) "未检测" else "Unknown") to YHostedTone.NEUTRAL
        }
        val frameworkLabel = if (snapshot.frameworkConnected) (if (zh) "已连接" else "Connected") else (if (zh) "未连接" else "Disconnected")
        val syncLabel = if (snapshot.synced) (if (zh) "已发布" else "Published") else (if (zh) "未确认" else "Unconfirmed")
        val desiredPackages = snapshot.desiredPackages.distinct()
        val hostScope = snapshot.hostScopePackages.toSet().ifEmpty { snapshot.grantedPackages.toSet() }
        val runningSet = snapshot.runningProcesses.toSet()
        val installedRequired = required.filter { pkg ->
            pkg == "system" || installedPackages == null || pkg in installedPackages
        }
        val neededPackages = (installedRequired + desiredPackages).distinct()
        val connectedCount = neededPackages.count { scopeConnected(it, hostScope) }
        val activeCount = neededPackages.count { targetRunning(it, runningSet) }
        val scopeDesired = neededPackages.size
        val scopeLabel = "$connectedCount/$scopeDesired"
        val scopeTone = when {
            scopeDesired == 0 -> YHostedTone.NEUTRAL
            connectedCount < scopeDesired -> YHostedTone.WARNING
            activeCount >= scopeDesired -> YHostedTone.SUCCESS
            else -> YHostedTone.INFO
        }
        val capabilityTone = when {
            snapshot.capabilitiesTotal == 0 -> YHostedTone.NEUTRAL
            snapshot.capabilitiesGranted >= snapshot.capabilitiesTotal -> YHostedTone.SUCCESS
            else -> YHostedTone.WARNING
        }
        val versionText = listOf(snapshot.pluginVersion, snapshot.pluginName).filter { it.isNotBlank() }.joinToString(" · ")
        val scopeRows = ArrayList<PluginStatusRow>()
        if (neededPackages.isEmpty()) {
            val noTarget = pluginId in noTargetScopePlugins
            scopeRows.add(
                PluginStatusRow(
                    label = if (zh) "需要的作用域" else "Required scopes",
                    value = if (noTarget) (if (zh) "无需" else "Not required") else (if (zh) "未配置" else "Not configured"),
                    summary = if (noTarget) {
                        if (zh) "此插件不依赖目标进程作用域" else "This plugin does not require target process scopes"
                    } else {
                        if (zh) "在插件内选择目标应用后，由 YPlugs 宿主发布作用域" else "Select target apps in the plugin; YPlugs publishes the scopes"
                    },
                    tone = YHostedTone.NEUTRAL
                )
            )
        } else {
            scopeRows.add(
                PluginStatusRow(
                    label = if (zh) "需要的作用域" else "Required scopes",
                    value = if (zh) "已接入 $connectedCount/$scopeDesired" else "Connected $connectedCount/$scopeDesired",
                    summary = if (zh) "已激活 $activeCount 个 · 含插件需要与已配置目标" else "$activeCount active · required and configured targets",
                    tone = scopeTone
                )
            )
            neededPackages.forEach { pkg ->
                val connected = scopeConnected(pkg, hostScope)
                val running = targetRunning(pkg, runningSet)
                val installed = pkg == "system" || installedPackages == null || pkg in installedPackages
                val origin = if (pkg in installedRequired) (if (zh) "插件需要" else "Required") else (if (zh) "已配置目标" else "Configured target")
                val (statusLabel, statusTone, statusDetail) = when {
                    !installed -> Triple(
                        if (zh) "未安装" else "Not installed",
                        YHostedTone.NEUTRAL,
                        if (zh) "设备未安装此目标包" else "Target package not installed"
                    )
                    running -> Triple(
                        if (zh) "已激活" else "Active",
                        YHostedTone.SUCCESS,
                        if (zh) "LSPosed 已接入 · 目标进程运行中" else "LSPosed connected · target process running"
                    )
                    connected -> Triple(
                        if (zh) "已接入 · 未激活" else "Connected · inactive",
                        YHostedTone.INFO,
                        if (zh) "LSPosed 已接入 · 目标进程未运行" else "LSPosed connected · target process not running"
                    )
                    else -> Triple(
                        if (zh) "未接入" else "Not connected",
                        YHostedTone.WARNING,
                        if (zh) "尚未在 LSPosed 授权此作用域" else "Scope not granted in LSPosed"
                    )
                }
                scopeRows.add(
                    PluginStatusRow(
                        label = pkg,
                        value = statusLabel,
                        summary = "$origin · $statusDetail",
                        tone = statusTone
                    )
                )
            }
        }
        val scopeSummary = if (neededPackages.isNotEmpty()) {
            if (zh) "作用域 已接入 $scopeLabel · 已激活 $activeCount" else "Scope $scopeLabel connected · active $activeCount"
        } else {
            if (zh) "无需目标作用域" else "No target scope"
        }
        return PluginStatusGroup(
            id = "host",
            title = if (zh) "宿主与生命周期" else "Host & lifecycle",
            summary = listOf(
                lifecycleLabel,
                "$frameworkLabel / $syncLabel",
                scopeSummary
            ).joinToString(" · "),
            rows = listOf(
                PluginStatusRow(
                    label = if (zh) "插件激活" else "Plugin activation",
                    value = lifecycleLabel,
                    summary = versionText,
                    tone = lifecycleTone
                ),
                PluginStatusRow(
                    label = if (zh) "框架连接" else "Framework",
                    value = frameworkLabel,
                    summary = if (zh) "LSPosed 服务连接与规则发布" else "LSPosed service and rule publishing",
                    tone = if (snapshot.frameworkConnected) YHostedTone.SUCCESS else YHostedTone.WARNING
                ),
                PluginStatusRow(
                    label = if (zh) "规则同步" else "Rule sync",
                    value = syncLabel,
                    summary = if (zh) "Hook 规则与目标载荷" else "Hook rules and target payloads",
                    tone = if (snapshot.synced) YHostedTone.SUCCESS else YHostedTone.WARNING
                )
            ) + scopeRows + listOf(
                PluginStatusRow(
                    label = if (zh) "能力授权" else "Capabilities",
                    value = "${snapshot.capabilitiesGranted}/${snapshot.capabilitiesTotal}",
                    summary = if (zh) "由 YPlugs 插件卡片管理" else "Managed by YPlugs plugin card",
                    tone = capabilityTone
                )
            )
        )
    }

    fun evidenceGroup(state: PluginHostEvidenceState, zh: Boolean, now: Long = System.currentTimeMillis()): PluginStatusGroup? {
        if (!state.available) return null
        if (state.entries.isEmpty()) {
            val rootMissing = !state.rootAuthorized
            return PluginStatusGroup(
                id = "evidence",
                title = if (zh) "最近运行证据" else "Recent runtime evidence",
                summary = if (rootMissing) {
                    if (zh) "Root 未授权，暂未采集目标 logcat" else "Root not authorized; target logcat not collected"
                } else {
                    if (zh) "尚未收到目标事件" else "No target events yet"
                },
                rows = listOf(
                    PluginStatusRow(
                        label = if (zh) "目标运行证据" else "Target runtime evidence",
                        value = if (rootMissing) (if (zh) "未采集" else "Not collected") else (if (zh) "未检测" else "Unknown"),
                        summary = if (rootMissing) {
                            if (zh) "在 YPlugs 授权 Root 后，宿主会从 logcat 采集目标事件" else "After Root is granted in YPlugs, the host collects target events from logcat"
                        } else {
                            if (zh) "启动作用域内目标应用后，YPlugs 会从 logcat 采集目标事件" else "Launch a scoped target app; YPlugs collects target events from logcat"
                        },
                        tone = if (rootMissing) YHostedTone.WARNING else YHostedTone.NEUTRAL
                    )
                )
            )
        }
        val rows = state.entries.map { entry ->
            val (freshLabel, freshTone) = freshness(entry.observedAt, zh, now)
            val detail = listOf(entry.code, entry.packageName).filter { it.isNotBlank() }.joinToString(" · ")
            PluginStatusRow(
                label = labelForCode(entry.code, zh),
                value = freshLabel,
                summary = detail,
                tone = if (freshTone == YHostedTone.SUCCESS) evidenceTone(entry.code) else YHostedTone.NEUTRAL
            )
        }
        return PluginStatusGroup(
            id = "evidence",
            title = if (zh) "最近运行证据" else "Recent runtime evidence",
            summary = if (zh) "已观察 ${state.entries.size} 项目标事件" else "${state.entries.size} observed target event(s)",
            rows = rows
        )
    }

    fun freshness(observedAt: Long, zh: Boolean, now: Long = System.currentTimeMillis()): Pair<String, YHostedTone> {
        if (observedAt <= 0L) return (if (zh) "未检测" else "Unknown") to YHostedTone.NEUTRAL
        val age = (now - observedAt).coerceAtLeast(0L)
        val ago = when {
            age < 60_000L -> if (zh) "刚刚" else "just now"
            age < 3_600_000L -> if (zh) "${age / 60_000L} 分钟前" else "${age / 60_000L}m ago"
            age < 86_400_000L -> if (zh) "${age / 3_600_000L} 小时前" else "${age / 3_600_000L}h ago"
            else -> if (zh) "${age / 86_400_000L} 天前" else "${age / 86_400_000L}d ago"
        }
        return if (age <= FRESH_MS) {
            (if (zh) "已观察 · $ago" else "Observed · $ago") to YHostedTone.SUCCESS
        } else {
            (if (zh) "上次收到 · $ago" else "Last seen · $ago") to YHostedTone.NEUTRAL
        }
    }

    fun observed(
        state: PluginHostEvidenceState,
        codes: Collection<String>,
        now: Long = System.currentTimeMillis(),
        freshMs: Long = 5 * 60_000L
    ): Boolean = state.entries.any { entry ->
        entry.code in codes && now - entry.observedAt <= freshMs
    }

    fun evidenceTone(code: String): YHostedTone {
        val value = code.lowercase()
        return when {
            value.contains("fail") || value.contains("error") || value.contains("invalid") -> YHostedTone.DANGER
            value.contains("unavailable") || value.contains("unsupported") || value.contains("pending") ||
                value.contains("unverified") -> YHostedTone.WARNING
            value.contains("ready") || value.contains("hooked") || value.contains("installed") ||
                value.contains("observed") || value.contains("discovered") || value.contains("applied") -> YHostedTone.SUCCESS
            else -> YHostedTone.INFO
        }
    }

    fun labelForCode(code: String, zh: Boolean): String = when (code) {
        "diag_observers_ready" -> if (zh) "诊断观察器就绪" else "Diagnostic observers ready"
        "diag_hook_hit" -> if (zh) "诊断 Hook 命中" else "Diagnostic hook hit"
        "diag_stack_sampled" -> if (zh) "已采样调用栈" else "Stack sampled"
        "hook_installed" -> if (zh) "Hook 已安装" else "Hook installed"
        "hook_hit" -> if (zh) "Hook 命中" else "Hook hit"
        "hook_failed" -> if (zh) "Hook 失败" else "Hook failed"
        "entry_cleaner_hooked" -> if (zh) "入口清理 Hook 就绪" else "Entry cleaner hooked"
        "entry_cleaner_unavailable" -> if (zh) "入口清理 Hook 不可用" else "Entry cleaner unavailable"
        "hooks_ready" -> if (zh) "Hook 已就绪" else "Hooks ready"
        "guard_ready" -> if (zh) "守护 Hook 就绪" else "Guard ready"
        "guard_installed" -> if (zh) "守护规则已安装" else "Guard installed"
        "nfc_ready" -> if (zh) "NFC Hook 就绪" else "NFC ready"
        "tag_discovered" -> if (zh) "已发现 NFC 标签" else "NFC tag discovered"
        "uid_pending" -> if (zh) "UID 模拟待验证" else "UID emulation pending"
        "uid_apply_unverified" -> if (zh) "UID 写入未验证" else "UID apply unverified"
        "uid_writer_unavailable" -> if (zh) "UID 写入器不可用" else "UID writer unavailable"
        "uid_invalid" -> if (zh) "UID 无效" else "Invalid UID"
        "keyguard_prearm" -> if (zh) "锁屏预置触发" else "Keyguard prearm"
        "lock_prearm" -> if (zh) "锁屏保活预置" else "Lock prearm"
        "activity_resumed" -> if (zh) "目标界面已恢复" else "Activity resumed"
        "edge_pause_blocked" -> if (zh) "已阻止边缘暂停" else "Edge pause blocked"
        "stop_guard" -> if (zh) "已阻止停止守护" else "Stop guard observed"
        "flexible_stop_blocked" -> if (zh) "已阻止前台停止" else "Foreground stop blocked"
        "background_stop_blocked" -> if (zh) "已阻止后台停止" else "Background stop blocked"
        "media_launch_observed" -> if (zh) "已观察媒体启动" else "Media launch observed"
        "power_ready" -> if (zh) "环境伪装 Hook 就绪" else "Power hooks ready"
        "power_hook_ready" -> if (zh) "环境伪装 Hook 就绪" else "Power hooks ready"
        "notify_target_ready" -> if (zh) "通知目标 Hook 就绪" else "Notification target hooks ready"
        "notify_target_none" -> if (zh) "通知目标未安装 Hook" else "No notification target hooks"
        "notify_target_disabled" -> if (zh) "通知目标 Hook 已停用" else "Notification target hooks disabled"
        "notify.toast" -> if (zh) "观察到 Toast" else "Toast observed"
        "notify.dialog" -> if (zh) "观察到对话框" else "Dialog observed"
        "notify.popup" -> if (zh) "观察到弹窗" else "Popup observed"
        "notify.snackbar" -> if (zh) "观察到 Snackbar" else "Snackbar observed"
        "notify.bubble" -> if (zh) "观察到气泡通知" else "Bubble observed"
        "notify.full_screen" -> if (zh) "观察到全屏通知" else "Full-screen intent observed"
        "notify.clipboard_suppressed" -> if (zh) "已抑制剪贴板浮层" else "Clipboard overlay suppressed"
        "notify.clipboard_overlay" -> if (zh) "观察到剪贴板浮层" else "Clipboard overlay observed"
        else -> if (code.startsWith("power_")) {
            code.removePrefix("power_").replace('_', ' ').replaceFirstChar { if (zh) it else it.uppercaseChar() }
        } else {
            code.replace('_', ' ').replaceFirstChar { if (zh) it else it.uppercaseChar() }
        }
    }
}
