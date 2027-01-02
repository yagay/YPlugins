package com.yagay.yplugins.ypower

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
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
import com.yagay.common.hosted.YHostedEvidenceItem
import com.yagay.common.hosted.YHostedMediaItem
import com.yagay.common.hosted.YHostedMetric
import com.yagay.common.hosted.YHostedNavItem
import com.yagay.common.hosted.YHostedListItem
import com.yagay.common.hosted.YHostedTone
import com.yagay.common.sdk.YCommon
import com.yagay.common.sdk.concurrent.YTaskScope
import com.yagay.common.sdk.config.YConfigStore
import com.yagay.common.sdk.plugin.hosted.YHostedPluginAccess
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext
import com.yagay.common.sdk.plugin.hosted.YHostedTargetProfiles
import com.yagay.common.sdk.plugin.hosted.YHostedTargetSpec
import com.yagay.common.services.hosted.YHostedServices
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/** Hosted YPower configuration plugin backed by Common YHostedTargetProfiles. */
class PowerPlugin : com.yagay.common.compose.YHostedComposePlugin, SplittablePlugin {
    private data class DiagItem(val title: String, val summary: String)

    private data class UiState(
        val status: String = "",
        val rootStatus: String = "",
        val diagSummary: String = "",
        val findings: List<DiagItem> = emptyList(),
        val hostStatus: String = "",
        val log: List<String> = emptyList(),
        val profileNames: List<String> = emptyList(),
        val appLabels: List<String> = emptyList(),
        val appPackages: List<String> = emptyList(),
        val appPickerOpen: Boolean = false,
        val traceResult: String? = null,
        val staticResult: String? = null,
        val recommendations: String? = null,
        val categoryPickerOpen: Boolean = false,
        val categoryKeys: List<String> = emptyList(),
        val categoryLabels: List<String> = emptyList(),
        val rulePickerOpen: Boolean = false,
        val rulePickerTitle: String = "",
        val ruleLabels: List<String> = emptyList()
    )

    private var profiles: YHostedTargetProfiles? = null
    private var services: YHostedServices? = null
    private var worker: YTaskScope? = null
    private var common: YCommon? = null
    private var application: Context? = null
    private var diagnosticsConfig: YConfigStore? = null
    private val findings = ArrayList<PowerDiagnostics.Finding>()
    private val recent = ArrayList<String>()
    private var pendingExport: AutoCloseable? = null
    private val ui = MutableStateFlow(UiState())

    private val packageRegex = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    override fun start(application: Context, common: YCommon, access: YHostedPluginAccess): AutoCloseable =
        attach(application, HostedPluginHost("ypower", common, access, application))

    private lateinit var pluginHost: PluginHost

    override fun attach(application: Context, host: PluginHost): AutoCloseable {
        pluginHost = host
        pluginHost.log("INFO", "Plugin attached")

        this.common = host.common
        this.application = application
        services = host.services
        val schema = LinkedHashMap<String, Any>(YHostedTargetProfiles.schema())
        schema["active"] = false
        schema["startedAt"] = 0L
        schema["lastReport"] = ""
        diagnosticsConfig = services!!.config("ypower", schema)
        profiles = YHostedTargetProfiles(diagnosticsConfig!!, PowerTarget::class.java.name, application.packageName)
        worker = YTaskScope("ypower", 1, 16)
        return AutoCloseable {
            synchronized(this) {
                val old = pendingExport
                pendingExport = null
                if (old != null) try { old.close() } catch (_: Exception) { }
            }
            worker?.close()
        }
    }

    private fun ensureRoot(svc: YHostedServices): Boolean {
        if (svc.permissions().root() == "unknown") runCatching { svc.probeRootExplicitly() }
        return svc.permissions().root() == "authorized"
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

    override fun targetHooks(): List<YHostedTargetSpec> = profiles?.targets() ?: emptyList()

    private fun refreshProfileNames() {
        try {
            val names = profiles?.profiles()?.keys?.toList() ?: emptyList()
            ui.update { it.copy(profileNames = names) }
        } catch (_: Exception) {
            ui.update { it.copy(profileNames = emptyList()) }
        }
    }

    private fun renderDiag(zh: Boolean) {
        val counts = PowerDiagnostics.categoryCounts()
        val text = StringBuilder()
        text.append(if (zh) "规则目录：" else "Rule catalog: ").append(PowerDiagnostics.catalog().size)
            .append(if (zh) " 条 · 分类 " else " rules · ").append(counts.size).append(if (zh) " 个" else " categories")
        for ((key, value) in counts) text.append(" · ").append(key).append(' ').append(value)
        val snapshot = synchronized(findings) { findings.toList() }
        if (snapshot.isNotEmpty()) {
            val summary = PowerDiagnostics.summarize(snapshot)
            text.append("\n").append(if (zh) "最近检测：" else "Last scan: ")
            for ((key, value) in summary) text.append(key).append(' ').append(value).append("  ")
        } else {
            text.append("\n").append(if (zh) "尚未运行环境检测" else "No environment scan yet")
        }
        val items = snapshot.map { f ->
            val rule = PowerDiagnostics.rule(f.ruleId())
            val title = if (rule == null) f.ruleId() else (if (zh) rule.titleZh() else rule.titleEn())
            DiagItem(title, f.status() + " · " + f.category() + " · " + f.ruleId() +
                (if (f.evidence().isNullOrEmpty()) "" else "\n" + f.evidence()))
        }
        ui.update { it.copy(diagSummary = text.toString(), findings = items) }
    }

    private fun saveProfile(process: String, raw: String, zh: Boolean) {
        val scope = worker ?: return
        val store = profiles ?: return
        try {
            scope.submit {
                try {
                    store.save(process, raw)
                    if (services?.capabilityGranted("host_events") == true) services?.events()?.publish("ypower", YHostedTargetContext.REFRESH_TOPIC, "changed")
                    refreshProfileNames()
                    ui.update { it.copy(status = if (zh) "已保存；请检查作用域或重启目标进程" else "Saved; check scope or restart target process") }
                } catch (_: Exception) {
                    ui.update { it.copy(status = if (zh) "保存失败：目标或配置无效" else "Save failed: invalid target or profile") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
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
                        if (info.packageName == self || info.packageName == "android" || info.packageName == "com.android.systemui") continue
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

    private fun analyzeTrace(pkg: String, zh: Boolean): String {
        val command = "echo '=== YPowerTrace events ==='; " +
            "logcat -d -t 3000 2>/dev/null | grep -aE 'ypower|YPower|file_probe|pkg_probe|prop_probe|cmd_probe|debug_probe|perm_probe|native_load|exception_probe|exception_handler|keystore_probe|attestation_probe|stack_probe|exit_probe|power_ready' | tail -n 500; " +
            "echo; echo '=== exit info ==='; dumpsys activity exit-info ${shellQuote(pkg)} 2>/dev/null | head -n 160; " +
            "echo; echo '=== process ==='; ps -A -o PID,PPID,UID,RSS,NAME 2>/dev/null | grep ${shellQuote(pkg)} | head -n 20"
        try {
            val result = services!!.runRoot(command, 25, 128 * 1024, false)
            if (!result.ok()) return (if (zh) "采集失败：" else "Collect failed: ") + result.status()
            val raw = result.output()
            val counts = LinkedHashMap<String, Int>()
            for (token in listOf("file_probe", "pkg_probe", "prop_probe", "cmd_probe", "debug_probe", "perm_probe", "native_load", "exception_probe", "exception_handler", "keystore_probe", "attestation_probe", "stack_probe", "exit_probe", "power_ready")) {
                var count = 0
                var index = 0
                while (true) {
                    index = raw.indexOf(token, index)
                    if (index < 0) break
                    count++
                    index += token.length
                }
                if (count > 0) counts[token] = count
            }
            val out = StringBuilder()
            out.append(if (zh) "目标：" else "Target: ").append(pkg).append('\n')
            out.append(if (zh) "事件聚合：" else "Event totals: ")
            if (counts.isEmpty()) out.append(if (zh) "未发现事件码" else "no event codes")
            else for ((key, value) in counts) out.append(key).append('=').append(value).append("  ")
            out.append("\n\n").append(raw)
            val text = out.toString()
            return if (text.length > 12000) text.substring(0, 12000) + "\n[truncated]" else text
        } catch (error: RuntimeException) {
            return (if (zh) "采集异常：" else "Collect error: ") + error.javaClass.simpleName
        }
    }

    private fun scanStaticApis(pkg: String, zh: Boolean): String {
        val command = "apk=\$(pm path ${shellQuote(pkg)} 2>/dev/null | head -n 1 | cut -d: -f2); " +
            "echo \"apk=\$apk\"; [ -n \"\$apk\" ] || exit 0; " +
            "echo '=== dex API references ==='; " +
            "unzip -p \"\$apk\" 'classes*.dex' 2>/dev/null | grep -aoE 'Landroid/os/Debug;|getprop|/system/bin/su|/system/xbin/su|magisk|kernelsu|frida|xposed|lsposed|ptrace|Runtime;->exec|System;->loadLibrary|checkPermission|getStackTrace|/proc/self|/data/adb|getInstalledPackages|getPackageInfo' | sort | uniq -c | sort -rn | head -n 80; " +
            "echo '=== native libraries ==='; unzip -l \"\$apk\" 2>/dev/null | grep -E '\\.so\$' | head -n 40; " +
            "echo '=== manifest flags ==='; dumpsys package ${shellQuote(pkg)} 2>/dev/null | grep -E 'flags=|versionName|targetSdk|DEBUGGABLE' | head -n 20"
        try {
            val result = services!!.runRoot(command, 30, 96 * 1024, false)
            if (!result.ok()) return (if (zh) "扫描失败：" else "Scan failed: ") + result.status()
            val raw = result.output()
            return (if (zh) "静态扫描（仅本地 Root 读取，不修改 APK）\n" else "Static scan (read-only via Root; APK untouched)\n") + raw
        } catch (error: RuntimeException) {
            return (if (zh) "扫描异常：" else "Scan error: ") + error.javaClass.simpleName
        }
    }

    private fun recommendations(list: List<PowerDiagnostics.Finding>, zh: Boolean): String {
        val out = StringBuilder()
        var hits = 0
        for (finding in list) {
            if (finding.status() != "HIT") continue
            hits++
            val advice = when (finding.category()) {
                "root", "mount" -> if (zh) "隐藏 Root 路径与挂载痕迹（DenyList / Hide My Applist），避免目标应用读取 /data/adb 与 overlay 挂载。" else "Hide root paths and mounts (DenyList / Hide My Applist) so the app cannot read /data/adb or overlay mounts."
                "hook" -> if (zh) "检查 LSPosed 作用域，仅对必要应用启用模块，并隐藏 Hook 框架映射。" else "Review LSPosed scope, enable modules only for required apps and hide hook framework maps."
                "debugger" -> if (zh) "关闭 USB 调试和开发者选项中的调试器，重启目标进程后复测。" else "Disable USB debugging and debugger attachment, restart the target process and rescan."
                "package" -> if (zh) "隐藏 Root/模块管理器应用（工作资料、多用户或 HMA 隔离）。" else "Hide root/module manager apps via work profile, secondary user or HMA isolation."
                "property" -> if (zh) "设备属性暴露了 Bootloader/调试状态，考虑完整性修复模块并避免 test-keys。" else "Device properties expose bootloader/debug state; consider integrity fixes and avoid test-keys."
                "selinux" -> if (zh) "保持 SELinux Enforcing，避免 permissive 模式。" else "Keep SELinux enforcing and avoid permissive mode."
                "command" -> if (zh) "目标应用检测 su/getprop/mount/getenforce，结合 YPowerTrace 事件定位调用路径。" else "Target probes su/getprop/mount/getenforce; use YPowerTrace events to locate call paths."
                "static" -> if (zh) "DEX 中存在检测相关字符串，考虑代码混淆/移除检测引用。" else "DEX contains detection strings; consider obfuscation or removing detection references."
                "native", "binder" -> if (zh) "原生层存在探测行为，使用宿主原生追踪（atrace）进一步确认。" else "Native-layer probing observed; confirm with host native tracing (atrace)."
                else -> if (zh) "检查对应规则证据并复测。" else "Review the rule evidence and rescan."
            }
            out.append("• ").append(finding.ruleId()).append(" (").append(finding.category()).append("): ").append(advice)
            val evidence = finding.evidence()
            if (!evidence.isNullOrBlank()) out.append("  [").append(evidence.substring(0, minOf(120, evidence.length))).append("]")
            out.append('\n')
        }
        if (hits == 0) return if (zh) "未发现命中项，无需修复。可继续使用诊断会话与追踪日志观察。" else "No hits found; no fix needed. Continue with diagnostics session and trace logs."
        return out.toString()
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun runCommand(log: StringBuilder, label: String, command: String) {
        try {
            val result = services!!.runRoot(command, 10, 16 * 1024, false)
            log.append(if (result.ok()) "OK " else "FAIL ").append(label)
            if (!result.ok()) log.append(" (").append(result.status()).append(')')
            log.append('\n')
        } catch (_: RuntimeException) {
            log.append("ERR ").append(label).append('\n')
        }
    }

    private fun applyRootEnhancement(context: Context, pkg: String, doze: Boolean, ops: Boolean, standby: Boolean, data: Boolean, grant: Boolean): String {
        val log = StringBuilder()
        val uid: Int
        try {
            uid = context.packageManager.getApplicationInfo(pkg, 0).uid
        } catch (_: Exception) {
            return "Package not found: $pkg"
        }
        val qp = shellQuote(pkg)
        runCommand(log, "Doze", (if (doze) "cmd deviceidle whitelist +" else "cmd deviceidle whitelist -") + qp)
        if (ops) {
            runCommand(log, "RUN_IN_BACKGROUND", "cmd appops set $qp RUN_IN_BACKGROUND allow || true")
            runCommand(log, "RUN_ANY_IN_BACKGROUND", "cmd appops set $qp RUN_ANY_IN_BACKGROUND allow || true")
            runCommand(log, "START_FOREGROUND", "cmd appops set $qp START_FOREGROUND allow || true")
        } else {
            runCommand(log, "RUN_IN_BACKGROUND reset", "cmd appops set $qp RUN_IN_BACKGROUND default || true")
            runCommand(log, "RUN_ANY_IN_BACKGROUND reset", "cmd appops set $qp RUN_ANY_IN_BACKGROUND default || true")
        }
        if (standby) runCommand(log, "Standby active", "am set-inactive $qp false; am set-standby-bucket $qp active || true")
        if (data) runCommand(log, "Background data", "cmd netpolicy add restrict-background-whitelist $uid || true")
        if (grant) {
            try {
                val info = context.packageManager.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS)
                val requested = info.requestedPermissions
                if (requested != null) {
                    for (permission in requested) {
                        try {
                            val pi = context.packageManager.getPermissionInfo(permission, 0)
                            val base = pi.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE
                            if (base != PermissionInfo.PROTECTION_DANGEROUS) continue
                            if (permission.contains("'") || permission.contains(" ")) continue
                            val result = services!!.runRoot("pm grant --user current $qp ${shellQuote(permission)}", 8, 4096, false)
                            log.append(if (result.ok()) "Granted " else "Could not grant ").append(permission).append('\n')
                        } catch (_: Exception) { }
                    }
                }
            } catch (_: Exception) {
                log.append("Permission scan failed\n")
            }
        }
        val result = log.toString().trim()
        return if (result.isEmpty()) "No changes" else result
    }

    private fun resetRootEnhancement(context: Context, pkg: String): String {
        val log = StringBuilder()
        val qp = shellQuote(pkg)
        runCommand(log, "Doze -", "cmd deviceidle whitelist -$qp")
        runCommand(log, "RUN_IN_BACKGROUND reset", "cmd appops set $qp RUN_IN_BACKGROUND default || true")
        runCommand(log, "RUN_ANY_IN_BACKGROUND reset", "cmd appops set $qp RUN_ANY_IN_BACKGROUND default || true")
        runCommand(log, "START_FOREGROUND reset", "cmd appops set $qp START_FOREGROUND default || true")
        try {
            val uid = context.packageManager.getApplicationInfo(pkg, 0).uid
            runCommand(log, "Background data reset", "cmd netpolicy remove restrict-background-whitelist $uid || true")
        } catch (_: Exception) { }
        val result = log.toString().trim()
        return if (result.isEmpty()) "No changes" else result
    }

    private fun runScan(context: Context, zh: Boolean) {
        ui.update { it.copy(diagSummary = if (zh) "正在检测…" else "Scanning…") }
        val scope = worker ?: return
        val svc = services ?: return
        val store = diagnosticsConfig ?: return
        try {
            scope.submit {
                try {
                    val rootAuthorized = ensureRoot(svc) && svc.capabilityGranted("root")
                    val result = PowerDiagnostics.run(context, svc, rootAuthorized)
                    synchronized(findings) {
                        findings.clear()
                        findings.addAll(result)
                    }
                    try {
                        val report = PowerDiagnostics.toJson(result, PowerDiagnostics.summarize(result))
                        val current = store.refresh()
                        val raw = report.toString()
                        store.patch(current.revision(), mapOf("lastReport" to if (raw.length > 24000) raw.substring(0, 24000) else raw))
                    } catch (_: Exception) { }
                    note(if (zh) "运行环境检测" else "Environment scan")
                    renderDiag(zh)
                    ui.update { it.copy(status = if (zh) "环境检测完成" else "Environment scan complete") }
                } catch (_: Exception) {
                    renderDiag(zh)
                    ui.update { it.copy(diagSummary = if (zh) "检测失败" else "Scan failed", status = if (zh) "检测失败" else "Scan failed") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun analyzeTraceAction(target: String, zh: Boolean) {
        val pkg = target.trim().split(":", limit = 2)[0]
        if (!packageRegex.matches(pkg)) {
            ui.update { it.copy(status = if (zh) "请先填写目标包名" else "Enter a target package first") }
            return
        }
        ui.update { it.copy(diagSummary = if (zh) "正在分析追踪日志…" else "Analyzing trace logs…") }
        val scope = worker ?: return
        try {
            scope.submit {
                val text = analyzeTrace(pkg, zh)
                ui.update { it.copy(diagSummary = if (text.length > 800) text.substring(0, 800) + "…" else text, traceResult = text) }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun scanStaticAction(target: String, zh: Boolean) {
        val pkg = target.trim().split(":", limit = 2)[0]
        if (!packageRegex.matches(pkg)) {
            ui.update { it.copy(status = if (zh) "请先填写目标包名" else "Enter a target package first") }
            return
        }
        val svc = services ?: return
        if (!ensureRoot(svc)) {
            ui.update { it.copy(status = if (zh) "请先在 YPlugs 授权 Root" else "Authorize Root in YPlugs first") }
            return
        }
        ui.update { it.copy(diagSummary = if (zh) "正在静态扫描 APK DEX…" else "Scanning APK DEX…") }
        val scope = worker ?: return
        try {
            scope.submit {
                val text = scanStaticApis(pkg, zh)
                ui.update { it.copy(diagSummary = if (text.length > 800) text.substring(0, 800) + "…" else text, staticResult = text) }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun saveSession(active: Boolean, zh: Boolean) {
        val scope = worker ?: return
        val store = diagnosticsConfig ?: return
        try {
            scope.submit {
                try {
                    val current = store.refresh()
                    val started = if (active) {
                        val existing = current.values().longValue("startedAt", 0L)
                        if (existing > 0) existing else System.currentTimeMillis()
                    } else 0L
                    store.patch(current.revision(), mapOf("active" to active, "startedAt" to started))
                    note(if (active) (if (zh) "开始诊断会话" else "Diagnostics session started") else (if (zh) "停止诊断会话" else "Diagnostics session stopped"))
                    ui.update { it.copy(status = if (zh) "诊断会话状态已保存" else "Diagnostics session saved") }
                } catch (_: Exception) { ui.update { it.copy(status = if (zh) "诊断会话保存失败" else "Could not save diagnostics session") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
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

    private fun cancelExport() {
        synchronized(this) {
            val old = pendingExport
            pendingExport = null
            if (old != null) try { old.close() } catch (_: Exception) { }
        }
    }

    private fun openRuleCategories(zh: Boolean) {
        val counts = PowerDiagnostics.categoryCounts()
        val keys = counts.keys.toList()
        val labels = keys.map { c -> "$c (${counts[c]})" }
        ui.update { it.copy(categoryPickerOpen = true, categoryKeys = keys, categoryLabels = labels) }
    }

    private fun selectRuleCategory(index: Int, zh: Boolean) {
        val keys = ui.value.categoryKeys
        val category = keys.getOrNull(index) ?: return
        val rules = PowerDiagnostics.rulesFor(category)
        val labels = rules.map { r -> r.id() + "\n" + (if (zh) r.titleZh() + " — " + r.descZh() else r.titleEn() + " — " + r.descEn()) }
        ui.update { it.copy(categoryPickerOpen = false, rulePickerOpen = true, rulePickerTitle = category, ruleLabels = labels) }
    }

    private fun hostNativeTrace(zh: Boolean) {
        ui.update { it.copy(hostStatus = if (zh) "正在请求宿主追踪…" else "Requesting host trace...") }
        val scope = worker ?: return
        try {
            scope.submit {
                val response = pluginHost.call("power.native_trace", JSONObject().put("action", "capture").put("seconds", 8))
                val text = if (response.optBoolean("ok"))
                    (if (zh) "宿主追踪完成：" else "Host trace complete: ") + response.optString("status") + "\n" + response.optString("output", "")
                else (if (zh) "宿主追踪失败：" else "Host trace failed: ") + response.optString("status") + " " + response.optString("reason")
                ui.update { it.copy(hostStatus = text.substring(0, minOf(text.length, 4000))) }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(hostStatus = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun hostScope(action: String, zh: Boolean, pkg: String = "") {
        val scope = worker ?: return
        val svc = services ?: return
        try {
            scope.submit {
                val args = JSONObject().put("action", action)
                if (action == "request") {
                    val list = JSONArray()
                    if (packageRegex.matches(pkg)) list.put(pkg)
                    for (name in profiles?.profiles()?.keys.orEmpty()) {
                        val base = name.split(":", limit = 2)[0]
                        if (packageRegex.matches(base)) list.put(base)
                    }
                    if (list.length() == 0) {
                        ui.update { it.copy(hostStatus = if (zh) "请先填写或保存目标包名" else "Enter or save a target package first") }
                        return@submit null
                    }
                    args.put("packages", list)
                } else if (action == "remove" && packageRegex.matches(pkg)) {
                    args.put("packages", JSONArray().put(pkg))
                } else if (action == "reload" && packageRegex.matches(pkg)) {
                    args.put("process", pkg)
                }
                val response = pluginHost.call("power.scope", args)
                val text = buildString {
                    append(if (response.optBoolean("ok")) (if (zh) "作用域操作：" else "Scope action: ") + action + " · " else (if (zh) "作用域操作失败：" else "Scope action failed: "))
                    append(response.optString("status"))
                    if (response.optString("reason").isNotBlank()) append(" ").append(response.optString("reason"))
                    append("\nconnected=").append(response.optBoolean("connected"))
                    if (response.has("scope")) append("\nscope=").append(response.optJSONArray("scope"))
                    if (response.has("desired")) append("\ndesired=").append(response.optJSONArray("desired"))
                    if (response.has("running")) append("\nrunning=").append(response.optJSONArray("running"))
                    if (response.has("requested")) append("\nrequested=").append(response.optJSONArray("requested"))
                    if (response.has("processes")) append("\nreloaded=").append(response.optJSONArray("processes"))
                }
                ui.update { it.copy(hostStatus = text.take(6000)) }
                note((if (zh) "宿主作用域 " else "Host scope ") + action + " · " + response.optString("status"))
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(hostStatus = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun hostTrace(code: String, target: String, zh: Boolean) {
        val pkg = target.trim().split(":", limit = 2)[0]
        if (!packageRegex.matches(pkg)) {
            ui.update { it.copy(hostStatus = if (zh) "请先填写目标包名" else "Enter a target package first") }
            return
        }
        val scope = worker ?: return
        ui.update { it.copy(hostStatus = (if (zh) "正在运行 " else "Running ") + code + " …") }
        try {
            scope.submit {
                val args = JSONObject().put("action", "capture").put("package", pkg)
                val response = pluginHost.call(code, args)
                val text = if (response.optBoolean("ok"))
                    (if (zh) "宿主采样完成：" else "Host capture complete: ") + response.optString("status") + "\n" + response.optString("output", "")
                else (if (zh) "宿主采样失败：" else "Host capture failed: ") + response.optString("status") + " " + response.optString("reason")
                ui.update { it.copy(hostStatus = text.take(6000)) }
                note((if (zh) "宿主采样 " else "Host capture ") + code + " · " + response.optString("status"))
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(hostStatus = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun hostSecurityAudit(target: String, zh: Boolean) {
        val scope = worker ?: return
        try {
            scope.submit {
                val args = JSONObject().put("action", "audit")
                if (target.isNotEmpty()) args.put("package", target)
                val response = pluginHost.call("power.security_audit", args)
                val text = if (response.optBoolean("ok")) response.optString("output", "")
                else (if (zh) "审计失败：" else "Audit failed: ") + response.optString("status") + " " + response.optString("reason")
                ui.update { it.copy(hostStatus = text.substring(0, minOf(text.length, 4000))) }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(hostStatus = if (zh) "任务繁忙" else "Busy") } }
    }

    @Composable
    override fun YHostedContent(access: YHostedPluginAccess) {
        PluginContent(pluginHost)
    }

    override fun diagnosticSnapshot(): String = boundDiagnosticSnapshot(buildString {
        appendLine("YPower diagnostic snapshot")
        val state = ui.value
        appendLine("status=" + state.status)
        appendLine("diagSummary=" + state.diagSummary)
        appendLine("hostStatus=" + state.hostStatus)
        try {
            val snapshot = synchronized(findings) { findings.toList() }
            appendLine("findings=" + PowerDiagnostics.toJson(snapshot, PowerDiagnostics.summarize(snapshot)).toString(2))
        } catch (_: Exception) { appendLine("findings=(unavailable)") }
        try {
            appendLine("config=" + JSONObject(diagnosticsConfig?.snapshot()?.values()?.snapshot() ?: emptyMap<String, Any>()).toString(2))
        } catch (_: Exception) { appendLine("config=(unavailable)") }
        appendLine("profileTargets=" + (profiles?.profiles()?.keys?.toList() ?: emptyList<String>()))
        appendLine("recentOperations:")
        synchronized(recent) { for (line in recent) appendLine(line) }
    })

    private val backupRuntimeKeys = setOf("active", "startedAt", "lastReport")

    override fun backupData(): String =
        PluginBackup.create("ypower", diagnosticsConfig, excludeKeys = backupRuntimeKeys)

    override fun restoreData(backup: String): String = try {
        val payload = PluginBackup.payload(backup, "ypower")
        val changed = PluginBackup.restoreConfig(payload, diagnosticsConfig, excludeKeys = backupRuntimeKeys)
        PluginBackup.success(configKeys = changed)
    } catch (error: Exception) {
        PluginBackup.failure(error.message ?: error.javaClass.simpleName)
    }

    @Composable
    override fun PluginContent(host: PluginHost) {
        val context = LocalContext.current
        val zh = context.resources.configuration.locales[0].language == "zh"
        val state by ui.collectAsState()
        val initial = remember { diagnosticsConfig?.snapshot()?.values() }
        var tab by rememberSaveable { mutableIntStateOf(9) }
        var targetPage by rememberSaveable { mutableIntStateOf(0) }
        var target by rememberSaveable { mutableStateOf("") }
        var editTargetOpen by remember { mutableStateOf(false) }
        var deleteConfirm by remember { mutableStateOf(false) }
        var confirmRestoreObservation by remember { mutableStateOf(false) }
        var confirmResetRoot by remember { mutableStateOf(false) }
        var confirmClearScan by remember { mutableStateOf(false) }
        var pendingPreset by remember { mutableStateOf<Int?>(null) }
        var showAdvancedObservation by rememberSaveable { mutableStateOf(false) }
        var fileTrace by rememberSaveable { mutableStateOf(true) }
        var packageScan by rememberSaveable { mutableStateOf(true) }
        var propTrace by rememberSaveable { mutableStateOf(true) }
        var cmdTrace by rememberSaveable { mutableStateOf(false) }
        var debuggerTrace by rememberSaveable { mutableStateOf(false) }
        var systemIdentity by rememberSaveable { mutableStateOf(false) }
        var permissionGrant by rememberSaveable { mutableStateOf(false) }
        var tracePermissions by rememberSaveable { mutableStateOf(false) }
        var traceExceptions by rememberSaveable { mutableStateOf(false) }
        var traceSecurityApis by rememberSaveable { mutableStateOf(false) }
        var traceStacks by rememberSaveable { mutableStateOf(false) }
        var traceNative by rememberSaveable { mutableStateOf(false) }
        var traceSyscalls by rememberSaveable { mutableStateOf(false) }
        var doze by rememberSaveable { mutableStateOf(true) }
        var backgroundOps by rememberSaveable { mutableStateOf(true) }
        var standbyActive by rememberSaveable { mutableStateOf(true) }
        var backgroundData by rememberSaveable { mutableStateOf(false) }
        var autoGrant by rememberSaveable { mutableStateOf(false) }
        var diagSessionActive by rememberSaveable { mutableStateOf(initial?.flag("active", false) ?: false) }

        fun tr(en: String, cn: String) = if (zh) cn else en
        fun rootStateLabel(state: String): String = when (state) {
            "authorized" -> tr("Authorized", "已授权")
            "denied" -> tr("Denied", "未授权")
            "unknown" -> tr("Not checked", "未检测")
            else -> state
        }

        fun loadProfile(name: String) {
            try {
                val json = JSONObject(profiles?.profiles()?.getOrDefault(name, "{}") ?: "{}")
                fileTrace = json.optBoolean("fileTrace", true)
                packageScan = json.optBoolean("packageScan", true)
                propTrace = json.optBoolean("propTrace", true)
                cmdTrace = json.optBoolean("cmdTrace", false)
                debuggerTrace = json.optBoolean("debuggerTrace", false)
                systemIdentity = json.optBoolean("systemIdentity", false)
                permissionGrant = json.optBoolean("permissionGrant", false)
                tracePermissions = json.optBoolean("tracePermissions", false)
                traceExceptions = json.optBoolean("traceExceptions", false)
                traceSecurityApis = json.optBoolean("traceSecurityApis", false)
                traceStacks = json.optBoolean("traceStacks", false)
                traceNative = json.optBoolean("traceNative", false)
                traceSyscalls = json.optBoolean("traceSyscalls", false)
                ui.update { it.copy(status = tr("Profile loaded", "已读取配置")) }
            } catch (_: Exception) {
                ui.update { it.copy(status = tr("Read failed", "读取失败")) }
            }
        }

        fun buildProfileJson(): JSONObject {
            val j = JSONObject()
            j.put("fileTrace", fileTrace)
            j.put("packageScan", packageScan)
            j.put("propTrace", propTrace)
            j.put("cmdTrace", cmdTrace)
            j.put("debuggerTrace", debuggerTrace)
            j.put("systemIdentity", systemIdentity)
            j.put("permissionGrant", permissionGrant)
            j.put("tracePermissions", tracePermissions)
            j.put("traceExceptions", traceExceptions)
            j.put("traceSecurityApis", traceSecurityApis)
            j.put("traceStacks", traceStacks)
            j.put("traceNative", traceNative)
            j.put("traceSyscalls", traceSyscalls)
            return j
        }

        fun applyRecommended(pkg: String) {
            target = pkg
            fileTrace = true; packageScan = true; propTrace = true; cmdTrace = true; debuggerTrace = true
            systemIdentity = false; permissionGrant = false
            tracePermissions = false; traceExceptions = false; traceSecurityApis = false
            traceStacks = false; traceNative = false; traceSyscalls = false
            try {
                val j = JSONObject()
                j.put("fileTrace", true); j.put("packageScan", true); j.put("propTrace", true)
                j.put("cmdTrace", true); j.put("debuggerTrace", true)
                j.put("systemIdentity", false); j.put("permissionGrant", false)
                j.put("tracePermissions", false); j.put("traceExceptions", false); j.put("traceSecurityApis", false)
                j.put("traceStacks", false); j.put("traceNative", false); j.put("traceSyscalls", false)
                saveProfile(pkg, j.toString(), zh)
                hostScope("request", zh, pkg)
            } catch (_: Exception) { ui.update { it.copy(status = tr("Encode failed", "编码失败")) } }
        }

        LaunchedEffect(zh) {
            refreshProfileNames()
            renderDiag(zh)
        }

        val recommendedApps = remember(zh) {
            val known = listOf(
                Triple("com.ss.android.ugc.aweme", "抖音", "Douyin"),
                Triple("com.ss.android.ugc.aweme.lite", "抖音极速版", "Douyin Lite"),
                Triple("com.phoenix.read", "红果免费短剧", "Hongguo"),
                Triple("com.phoenix.read.oversea.gp", "红果短剧海外版", "Hongguo Overseas"),
                Triple("com.zhiliaoapp.musically", "TikTok", "TikTok"),
                Triple("com.kwai.video", "快手", "Kuaishou"),
                Triple("com.tencent.mm", "微信", "WeChat")
            )
            val installed = try {
                val pm = context.packageManager
                pm.getInstalledApplications(0).map { it.packageName }.toSet()
            } catch (_: Exception) { emptySet() }
            val filtered = known.filter { it.first in installed }
            if (filtered.isEmpty()) known else filtered
        }

        val navItems = listOf(
            YHostedNavItem("9", tr("Overview", "概览"), "home"),
            YHostedNavItem("0", tr("Settings", "设置"), "settings"),
            YHostedNavItem("1", tr("Observation", "观察规则"), "tune"),
            YHostedNavItem("2", tr("Root", "Root"), "settings"),
            YHostedNavItem("3", tr("Diagnostics", "诊断"), "search"),
            YHostedNavItem("4", tr("Host", "宿主"), "layers"),
        )
        val enabledFlags = listOf(fileTrace, packageScan, propTrace, cmdTrace, debuggerTrace, systemIdentity, permissionGrant, tracePermissions, traceExceptions, traceSecurityApis, traceStacks, traceNative, traceSyscalls).count { it }
        val rootState = services?.permissions()?.root() ?: "unknown"
        val rootStateText = rootStateLabel(rootState)

        YHostedNavigationShell(navItems, tab.toString(), onSelect = { tab = it.id.toInt() }) {
            when (tab) {
                9 -> YPage {
                    val evidence = PluginStatusHost.evidence(context, "ypower")
                    val now = System.currentTimeMillis()
                    val powerObserved = evidence.entries.any { entry ->
                        (entry.code.startsWith("power_") || entry.code == "power_ready") && now - entry.observedAt <= 5 * 60_000L
                    }
                    val rootAuthorized = rootState == "authorized"
                    val hasTarget = target.isNotBlank()
                    val overall = when {
                        !hasTarget && state.profileNames.isEmpty() -> PluginStatusState.NEEDS_SETUP
                        powerObserved -> PluginStatusState.VERIFIED
                        hasTarget || state.profileNames.isNotEmpty() -> PluginStatusState.READY
                        else -> PluginStatusState.NEEDS_SETUP
                    }
                    val summary = when (overall) {
                        PluginStatusState.NEEDS_SETUP -> tr("Select a target and configure an observation profile", "请选择目标并配置观察规则")
                        PluginStatusState.VERIFIED -> tr("Observed target YPowerTrace events", "已观察到目标 YPowerTrace 事件")
                        else -> if (hasTarget) tr("$enabledFlags of 13 observation hooks configured for $target", "已为 $target 配置 $enabledFlags/13 项观察规则") else tr("${state.profileNames.size} saved profile(s) available", "已有 ${state.profileNames.size} 个已保存配置")
                    }
                    PluginStatusOverview(
                        model = PluginStatusModel(
                            title = tr("Runtime status", "运行状态"),
                            summary = summary,
                            state = overall,
                            stateDetail = tr(
                                "Target ${target.ifBlank { "not set" }} · $enabledFlags/13 hooks · Root $rootStateText",
                                "目标 ${target.ifBlank { "未设置" }} · 已启用 $enabledFlags/13 项观察 · Root $rootStateText"
                            ),
                            features = listOf(
                                PluginFeatureStatus(
                                    "target_hook",
                                    tr("Target observation hooks", "目标观察 Hook"),
                                    when {
                                        !hasTarget -> PluginStatusState.NEEDS_SETUP
                                        powerObserved -> PluginStatusState.VERIFIED
                                        else -> PluginStatusState.READY
                                    },
                                    when {
                                        !hasTarget -> tr("Choose a package or process target", "请选择包名或进程目标")
                                        powerObserved -> tr("Observed YPowerTrace events in host logcat", "宿主 logcat 中已观察到 YPowerTrace 事件")
                                        else -> tr("Waiting for scoped target events", "等待作用域内目标事件")
                                    }
                                ),
                                PluginFeatureStatus(
                                    "root",
                                    tr("Root enhancement", "Root 增强"),
                                    if (rootAuthorized) PluginStatusState.READY else PluginStatusState.NEEDS_SETUP,
                                    if (rootAuthorized) tr("Doze, AppOps, standby and permission tools available", "Doze、AppOps、待机与权限工具可用") else tr("Requires Root authorization in YPlugs", "需在 YPlugs 授权 Root")
                                ),
                                PluginFeatureStatus(
                                    "diagnostics",
                                    tr("Environment diagnostics", "环境检测"),
                                    if (state.findings.isEmpty()) PluginStatusState.READY else PluginStatusState.PARTIAL,
                                    if (state.findings.isEmpty()) tr("No findings yet; run a scan on demand", "尚无检测结果，可按需扫描") else tr("${state.findings.size} finding(s) recorded", "已记录 ${state.findings.size} 项检测结果")
                                ),
                                PluginFeatureStatus(
                                    "session",
                                    tr("Diagnostics session", "诊断会话"),
                                    if (diagSessionActive) PluginStatusState.READY else PluginStatusState.OFF,
                                    if (diagSessionActive) tr("Diagnostics session is active", "诊断会话进行中") else tr("Diagnostics session is off", "诊断会话未开启")
                                )
                            ),
                            groups = listOf(
                                PluginStatusGroup(
                                    "profile",
                                    tr("Target & observation", "目标与观察"),
                                    tr("${state.profileNames.size} saved profile(s) · $enabledFlags/13 hooks", "已保存 ${state.profileNames.size} 个配置 · 已启用 $enabledFlags/13 项观察"),
                                    listOf(
                                        PluginStatusRow(tr("Target", "目标"), target.ifBlank { tr("Not set", "未设置") }, tr("Package or package:process", "包名或包名:进程"), if (hasTarget) YHostedTone.ACCENT else YHostedTone.WARNING),
                                        PluginStatusRow(tr("Saved profiles", "已保存配置"), state.profileNames.size.toString(), state.profileNames.take(6).joinToString(", ").ifBlank { tr("none", "无") }, if (state.profileNames.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.SUCCESS),
                                        PluginStatusRow(tr("Enabled observation hooks", "已启用观察项"), "$enabledFlags/13", tr("file, package, property, command, debugger, permission, exception, security, stack, native, syscall", "文件、包、属性、命令、调试、权限、异常、安全、堆栈、原生、系统调用"), YHostedTone.ACCENT),
                                        PluginStatusRow(tr("Simulated identity", "模拟系统身份"), if (systemIdentity) tr("Enabled", "已开启") else tr("Disabled", "已关闭"), tr("isSystemApp simulation", "isSystemApp 模拟"), if (systemIdentity) YHostedTone.WARNING else YHostedTone.NEUTRAL),
                                        PluginStatusRow(tr("Simulated permission grant", "模拟权限授予"), if (permissionGrant) tr("Enabled", "已开启") else tr("Disabled", "已关闭"), tr("App-side permission checks", "应用侧权限检查"), if (permissionGrant) YHostedTone.WARNING else YHostedTone.NEUTRAL)
                                    )
                                ),
                                PluginStatusGroup(
                                    "runtime",
                                    tr("Root & diagnostics", "Root 与诊断"),
                                    tr("Root $rootStateText · ${state.findings.size} finding(s)", "Root $rootStateText · ${state.findings.size} 项检测结果"),
                                    listOf(
                                        PluginStatusRow("Root", rootStateText, tr("Supplied by the YPlugs host", "由 YPlugs 宿主提供"), if (rootAuthorized) YHostedTone.SUCCESS else YHostedTone.WARNING),
                                        PluginStatusRow(tr("Diagnostics session", "诊断会话"), if (diagSessionActive) tr("Active", "进行中") else tr("Off", "未开启"), state.rootStatus.ifBlank { tr("Saved session state", "已保存会话状态") }, if (diagSessionActive) YHostedTone.INFO else YHostedTone.NEUTRAL),
                                        PluginStatusRow(tr("Findings", "检测结果"), state.findings.size.toString(), state.diagSummary.lineSequence().take(2).joinToString(" · "), if (state.findings.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.WARNING),
                                        PluginStatusRow(tr("Host status", "宿主状态"), if (state.hostStatus.isBlank()) "—" else tr("Available", "有输出"), state.hostStatus.lineSequence().take(2).joinToString(" · "), if (state.hostStatus.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                        PluginStatusRow(tr("Recent status", "最近状态"), state.status.ifBlank { "—" }, tr("Latest operation result", "最近一次操作结果"), if (state.status.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO)
                                    )
                                )
                            ),
                            metrics = listOf(
                                PluginStatusMetric(tr("Target", "目标"), target.ifBlank { tr("not set", "未设置") }, tr("Package or package:process", "包名或包名:进程"), if (hasTarget) YHostedTone.ACCENT else YHostedTone.WARNING),
                                PluginStatusMetric(tr("Observation hooks", "观察 Hook"), "$enabledFlags/13", tr("Configured observation rules", "已配置观察规则"), YHostedTone.ACCENT),
                                PluginStatusMetric(tr("Root enhancements", "Root 增强"), "${listOf(doze, backgroundOps, standbyActive, backgroundData, autoGrant).count { it }}/5", tr("Doze, AppOps, standby, data, permissions", "Doze、AppOps、待机、数据、权限"), YHostedTone.INFO),
                                PluginStatusMetric(tr("Findings", "检测结果"), state.findings.size.toString(), state.diagSummary.lineSequence().take(1).joinToString("").ifBlank { tr("No scan yet", "尚未检测") }, if (state.findings.isEmpty()) YHostedTone.SUCCESS else YHostedTone.WARNING),
                                PluginStatusMetric(tr("Diagnostics session", "诊断会话"), if (diagSessionActive) tr("Active", "进行中") else tr("Off", "未开启"), state.rootStatus.ifBlank { tr("Saved session state", "已保存会话状态") }, if (diagSessionActive) YHostedTone.INFO else YHostedTone.NEUTRAL),
                                PluginStatusMetric(tr("Saved profiles", "已保存配置"), state.profileNames.size.toString(), state.profileNames.take(4).joinToString(", ").ifBlank { tr("none", "无") }, if (state.profileNames.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.SUCCESS),
                                PluginStatusMetric("Root", rootStateText, tr("YPlugs grant", "YPlugs 权限"), if (rootAuthorized) YHostedTone.SUCCESS else YHostedTone.WARNING),
                                PluginStatusMetric(tr("Host output", "宿主输出"), if (state.hostStatus.isBlank()) "—" else tr("Available", "有输出"), tr("Native trace and audit output", "原生追踪与审计输出"), if (state.hostStatus.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO)
                            ),
                        ),
                        zh = zh,
                        pluginId = "ypower",
                        onRefresh = {
                            refreshProfileNames()
                            renderDiag(zh)
                        }
                    )
                }
                0 -> Column(Modifier.fillMaxSize()) {
                    if (state.status.isNotBlank()) {
                        YHostedBanner(text = state.status, tone = YHostedTone.INFO, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                    }
                    YHostedSegmented(
                        labels = listOf(tr("Target & status", "目标与状态"), tr("Recommended apps", "推荐应用")),
                        selected = targetPage,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        onSelect = { targetPage = it }
                    )
                    if (targetPage == 0) {
                        YPage(Modifier.weight(1f)) {
                    YHostedActionRow(tr("Target package or package:process", "目标包名或包名:进程"), icon = "edit", value = target.ifBlank { tr("not set", "未填写") }, onClick = { editTargetOpen = true })
                    YHostedActionRow(tr("Pick installed app", "选择已安装应用"), icon = "search", onClick = { loadInstalledApps(context, zh) })
                    if (state.profileNames.isNotEmpty()) {
                        YHostedChoiceRow(tr("Select saved profile", "选择已有配置"), state.profileNames, -1, { index ->
                            val name = state.profileNames.getOrNull(index) ?: return@YHostedChoiceRow
                            target = name
                            loadProfile(name)
                        })
                    }
                    YSection(tr("Profile & data", "配置与数据")) {
                        YHostedActionRow(tr("Save profile", "保存配置"), icon = "save", tone = YHostedTone.SUCCESS, onClick = {
                            try { saveProfile(target.trim(), buildProfileJson().toString(), zh) }
                            catch (_: Exception) { ui.update { it.copy(status = tr("Encode failed", "编码失败")) } }
                        })
                        YHostedActionRow(tr("Restore default observation settings", "恢复默认观察设置"), icon = "restore", tone = YHostedTone.WARNING, onClick = { confirmRestoreObservation = true })
                    }
                    YSection(tr("Scope maintenance", "作用域维护")) {
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "scope", tr("LSPosed scope & hot reload", "LSPosed 作用域与热重载"), tr("Status, request, remove and hot reload", "查询、请求、移除与热重载"),
                                    listOf(
                                        YHostedListItem(tr("Check LSPosed scope status", "查询 LSPosed 作用域状态"), icon = "search"),
                                        YHostedListItem(tr("Request scope for target and saved profiles", "为目标与已保存配置请求作用域"), icon = "add"),
                                        YHostedListItem(tr("Hot reload target process", "热重载目标进程"), target.ifBlank { tr("no target", "未选择目标") }, icon = "refresh"),
                                        YHostedListItem(tr("Remove target from scope", "从作用域移除目标"), target.ifBlank { tr("no target", "未选择目标") }, icon = "close")
                                    )
                                )
                            ),
                            onItemClick = { _, index ->
                                when (index) {
                                    0 -> hostScope("status", zh)
                                    1 -> hostScope("request", zh, target.trim().split(":", limit = 2)[0])
                                    2 -> hostScope("reload", zh, target.trim().split(":", limit = 2)[0])
                                    3 -> hostScope("remove", zh, target.trim().split(":", limit = 2)[0])
                                }
                            }
                        )
                    }
                    YSection(tr("Danger zone", "危险操作")) {
                        YSummary(tr("Deleting the profile removes the saved observation configuration for this target.", "删除配置会移除当前目标已保存的观察配置。"))
                        YHostedActionRow(tr("Delete this profile", "删除此配置"), icon = "close", tone = YHostedTone.DANGER, onClick = { deleteConfirm = true })
                    }
                        }
                    } else {
                        Column(Modifier.weight(1f).fillMaxSize()) {
                    YSummary(tr("Recommended apps (one-tap observation profile)", "推荐应用（一键应用观察配置）"))
                    YHostedRichGrid(
                        items = recommendedApps.map { (pkg, cn, en) ->
                            YHostedMediaItem(
                                id = pkg,
                                title = if (zh) cn else en,
                                subtitle = pkg,
                                badge = if (target == pkg) tr("selected", "已选择") else tr("apply", "应用"),
                                badgeTone = if (target == pkg) YHostedTone.SUCCESS else YHostedTone.ACCENT,
                                icon = "play",
                                packageName = pkg
                            )
                        },
                        columns = 2,
                        modifier = Modifier.weight(1f),
                        onItemClick = { _, item -> applyRecommended(item.id) }
                    )                        }
                    }
                }
                1 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(tr("Observation profile", "观察配置")) {
                        YSummary(tr(
                            "Per-package profiles excluding protected system processes. Java observation hooks cover file, package, property, command, debugger, permission, exception, KeyStore/attestation, stack and process-exit probes; native tracing is provided by the YPlugs host atrace session.",
                            "每个目标包名独立配置。排除系统核心进程。Java 观察 Hook 覆盖文件、包扫描、系统属性、命令、调试、权限、异常、KeyStore/证明、堆栈与进程退出探测；原生追踪由 YPlugs 宿主 atrace 会话提供。"
                        ))
                    }
                    val advancedEnabled = listOf(tracePermissions, traceExceptions, traceSecurityApis, traceStacks, traceNative, traceSyscalls, systemIdentity, permissionGrant).count { it }
                    YSection(tr("Core observation hooks", "核心观察 Hook")) {
                        YHostedSwitchRow(tr("File & path observation", "文件与路径检测观察"), fileTrace, { fileTrace = it })
                        YHostedSwitchRow(tr("Package scan observation", "包扫描观察"), packageScan, { packageScan = it })
                        YHostedSwitchRow(tr("System property observation", "系统属性观察"), propTrace, { propTrace = it })
                        YHostedSwitchRow(tr("Command execution observation", "命令执行观察"), cmdTrace, { cmdTrace = it })
                        YHostedSwitchRow(tr("Debugger probe observation", "调试器检测观察"), debuggerTrace, { debuggerTrace = it })
                        YHostedActionRow(
                            tr(if (showAdvancedObservation) "Hide advanced hooks & simulation" else "Show advanced hooks & simulation (${advancedEnabled}/8 enabled)", if (showAdvancedObservation) "收起高级观察项与模拟行为" else "展开高级观察项与模拟行为（已启用 ${advancedEnabled}/8）"),
                            icon = if (showAdvancedObservation) "chevron-up" else "chevron-down",
                            onClick = { showAdvancedObservation = !showAdvancedObservation }
                        )
                    }
                    if (showAdvancedObservation) {
                        YSection(tr("Advanced observation hooks", "高级观察 Hook")) {
                            YHostedSwitchRow(tr("Permission check observation", "权限检查观察"), tracePermissions, { tracePermissions = it })
                            YHostedSwitchRow(tr("Exception & uncaught handler observation", "异常与未捕获处理器观察"), traceExceptions, { traceExceptions = it })
                            YHostedSwitchRow(tr("Security API observation (permission/KeyStore/attestation/load)", "安全 API 观察（权限/KeyStore/证明/加载）"), traceSecurityApis, { traceSecurityApis = it })
                            YHostedSwitchRow(tr("Stack query observation", "堆栈查询观察"), traceStacks, { traceStacks = it })
                            YHostedSwitchRow(tr("Native library load observation", "原生库加载观察"), traceNative, { traceNative = it })
                            YHostedSwitchRow(tr("Syscall observation (host native trace required)", "系统调用观察（需宿主原生追踪）"), traceSyscalls, { traceSyscalls = it })
                        }
                        YSection(tr("Simulation behavior", "模拟行为")) {
                            YHostedSwitchRow(tr("Simulate System App identity (isSystemApp)", "模拟系统应用身份（isSystemApp）"), systemIdentity, { systemIdentity = it })
                            YHostedSwitchRow(tr("Simulate app-side permission checks as granted", "模拟应用侧权限检查为已授予"), permissionGrant, { permissionGrant = it })
                        }
                    }
                    YSection(tr("Recommended observation presets", "推荐观察规则预设")) {
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "presets", tr("Observation presets", "观察预设"), tr("Fill common rule sets in one tap", "一键填充常用规则"),
                                    listOf(
                                        YHostedListItem(tr("Short video / media (full trace)", "短视频/媒体应用 (全路径/包/命令观察)"), icon = "play"),
                                        YHostedListItem(tr("Social & payment (lightweight trace)", "社交与支付应用 (轻量包/属性观察)"), icon = "play"),
                                        YHostedListItem(tr("Games & anti-analysis (cmd & debugger)", "游戏/高抗性应用 (命令/调试观察)"), icon = "play")
                                    )
                                )
                            ),
                            onItemClick = { _, index -> pendingPreset = index }
                        )
                    }
                    YSummary(tr("Presets and switches only fill the form; save or delete the profile from Settings.", "预设与开关只填充表单，请在“设置”页保存或删除配置。"))
                }
                2 -> YPage {
                    if (state.rootStatus.isNotBlank()) YHostedBanner(text = state.rootStatus, tone = YHostedTone.INFO)
                    YSection(tr("Root enhancement (requires Root in YPlugs)", "Root 增强（需要 YPlugs 授权 Root）")) {
                        YSummary(tr(
                            "Applies Doze whitelist, background AppOps, active standby bucket, background-data whitelist and declared dangerous permission grants for the target package above.",
                            "按目标包应用 Doze 白名单、后台 AppOps、待机活跃、后台数据白名单与已声明危险权限授予；仅作用于上面填写的目标包名。"
                        ))
                        YHostedSwitchRow(tr("Doze whitelist", "Doze 白名单"), doze, { doze = it })
                        YHostedSwitchRow(tr("Background AppOps (RUN_IN_BACKGROUND etc.)", "后台运行 AppOps（RUN_IN_BACKGROUND 等）"), backgroundOps, { backgroundOps = it })
                        YHostedSwitchRow(tr("Standby bucket active", "待机桶设为 active"), standbyActive, { standbyActive = it })
                        YHostedSwitchRow(tr("Background data whitelist", "后台数据白名单"), backgroundData, { backgroundData = it })
                        YHostedSwitchRow(tr("Grant declared dangerous permissions", "自动授予已声明的危险权限"), autoGrant, { autoGrant = it })

                    }
                    YSection(tr("Apply & reset root enhancement", "应用与撤销 Root 增强")) {
                        YSummary(tr("Apply or reset the selected Root enhancements for the target package above.", "为上方目标包应用或撤销所选的 Root 增强项。"))
                        YHostedActionRow(tr("Apply root enhancement", "应用 Root 增强"), icon = "play", tone = YHostedTone.SUCCESS, onClick = {
                            val svc = services
                            if (svc == null || !ensureRoot(svc) || !svc.capabilityGranted("root")) {
                                ui.update { it.copy(rootStatus = tr("Authorize Root in YPlugs first", "请先在 YPlugs 授权 Root")) }
                            } else {
                                val pkg = target.trim().split(":", limit = 2)[0]
                                if (!packageRegex.matches(pkg)) {
                                    ui.update { it.copy(rootStatus = tr("Invalid package", "包名无效")) }
                                } else {
                                    val fDoze = doze; val fOps = backgroundOps; val fStandby = standbyActive; val fData = backgroundData; val fGrant = autoGrant
                                    ui.update { it.copy(rootStatus = tr("Applying…", "正在应用…")) }
                                    try {
                                        worker?.submit {
                                            val result = applyRootEnhancement(context, pkg, fDoze, fOps, fStandby, fData, fGrant)
                                            ui.update { it.copy(rootStatus = result) }
                                            null
                                        }
                                    } catch (_: RuntimeException) { ui.update { it.copy(rootStatus = tr("Busy", "任务繁忙")) } }
                                }
                            }
                        })
                        YHostedActionRow(tr("Reset root enhancement", "撤销 Root 增强"), icon = "restore", onClick = { confirmResetRoot = true })
                    }
                }
                3 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(tr("Diagnostics center (rule catalog)", "诊断中心（规则目录）")) {
                        YHostedSwitchRow(tr("Diagnostics session active", "诊断会话进行中"), diagSessionActive, { diagSessionActive = it })
                    }
                    YSection(tr("Scan & analyze", "扫描与分析")) {
                        YHostedActionRow(tr("Run environment scan", "运行环境检测"), icon = "play", onClick = { runScan(context, zh) })
                        YHostedActionRow(tr("Analyze YPowerTrace logs & exit info", "分析 YPowerTrace 日志与退出信息"), icon = "search", onClick = { analyzeTraceAction(target, zh) })
                        YHostedActionRow(tr("Static scan target APK APIs", "静态扫描目标 APK API"), icon = "search", onClick = { scanStaticAction(target, zh) })
                        YHostedActionRow(tr("Generate fix recommendations", "生成修复建议"), icon = "play", onClick = {
                            val snapshot = synchronized(findings) { findings.toList() }
                            if (snapshot.isEmpty()) ui.update { it.copy(status = tr("Run an environment scan first", "请先运行环境检测")) }
                            else ui.update { it.copy(recommendations = recommendations(snapshot, zh)) }
                        })
                        YHostedActionRow(tr("View rule catalog", "查看规则目录"), icon = "search", onClick = { openRuleCategories(zh) })
                    }
                    YSection(tr("Session", "诊断会话")) {
                        YHostedActionRow(tr("Save diagnostics session state", "保存诊断会话状态"), icon = "save", onClick = { saveSession(diagSessionActive, zh) })
                    }
                    YSection(tr("Danger zone", "危险操作")) {
                        YHostedActionRow(tr("Clear scan results", "清空检测结果"), icon = "close", tone = YHostedTone.DANGER, onClick = { confirmClearScan = true })
                }
                    }
                4 -> YPage {
                    if (state.hostStatus.isNotBlank()) YHostedBanner(text = state.hostStatus, tone = YHostedTone.INFO)
                    YSection(tr("YPlugs host capabilities", "YPlugs 宿主能力")) {
                        YSummary(tr("Native trace and security audit run in the YPlugs host", "原生追踪与安全审计由 YPlugs 宿主代为执行"))
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "host", tr("Host operations", "宿主操作"), tr("Native trace and security audit", "原生追踪与安全审计"),
                                    listOf(
                                        YHostedListItem(tr("Host native trace (atrace 8s)", "宿主原生追踪（atrace 8 秒）"), tr("Run atrace sampling in host", "在宿主进程执行 atrace 采样"), icon = "play"),
                                        YHostedListItem(tr("Host simpleperf profile (8s)", "宿主 simpleperf 采样（8 秒）"), target.ifBlank { tr("no target", "未选择目标") }, icon = "play"),
                                        YHostedListItem(tr("Host strace syscall trace (5s)", "宿主 strace 系统调用追踪（5 秒）"), target.ifBlank { tr("no target", "未选择目标") }, icon = "play"),
                                        YHostedListItem(tr("Host security audit (SELinux/UID/package)", "宿主安全审计（SELinux/UID/包）"), target.ifBlank { tr("no target", "未选择目标") }, icon = "search")
                                    )
                                )
                            ),
                            onItemClick = { _, index ->
                                when (index) {
                                    0 -> hostNativeTrace(zh)
                                    1 -> hostTrace("power.simpleperf", target, zh)
                                    2 -> hostTrace("power.strace", target, zh)
                                    3 -> hostSecurityAudit(target.trim(), zh)
                                }
                            }
                        )
                    }
                }
                else -> Unit

            }
        }

        if (editTargetOpen) {
            YHostedPromptDialog(
                title = tr("Target package or package:process", "目标包名或包名:进程"),
                initial = target,
                hint = "com.example.app",
                onSave = { target = it; editTargetOpen = false },
                onDismiss = { editTargetOpen = false }
            )
        }
        if (deleteConfirm) {
            YHostedConfirmDialog(
                title = tr("Delete profile", "删除配置"),
                message = target,
                danger = true,
                onConfirm = {
                    deleteConfirm = false
                    val process = target.trim()
                    fileTrace = true; packageScan = true; propTrace = true
                    cmdTrace = false; debuggerTrace = false; systemIdentity = false; permissionGrant = false
                    tracePermissions = false; traceExceptions = false; traceSecurityApis = false
                    traceStacks = false; traceNative = false; traceSyscalls = false
                    saveProfile(process, "{}", zh)
                },
                onDismiss = { deleteConfirm = false }
            )
        }
        if (confirmRestoreObservation) {
            YHostedConfirmDialog(
                title = tr("Restore default observation settings?", "恢复默认观察设置？"),
                message = tr("This resets observation hooks and simulation switches; the saved profile is updated only after you save it.", "将重置观察 Hook 与模拟开关；需在配置页保存后才写入已保存配置。"),
                danger = true,
                onConfirm = {
                    confirmRestoreObservation = false
                    fileTrace = true; packageScan = true; propTrace = true
                    cmdTrace = false; debuggerTrace = false; tracePermissions = false; traceExceptions = false
                    traceSecurityApis = false; traceStacks = false; traceNative = false; traceSyscalls = false
                    systemIdentity = false; permissionGrant = false
                    ui.update { it.copy(status = tr("Default observation settings restored; save profile to apply", "已恢复默认观察设置，请保存配置后生效")) }
                },
                onDismiss = { confirmRestoreObservation = false }
            )
        }
        pendingPreset?.let { index ->
            val (label, apply) = when (index) {
                0 -> tr("Short video / media (full trace)", "短视频/媒体应用 (全路径/包/命令观察)") to {
                    fileTrace = true; packageScan = true; propTrace = true; cmdTrace = true; debuggerTrace = true
                    ui.update { it.copy(status = tr("Short video / media preset applied", "已填充短视频/媒体应用观察预设")) }
                }
                1 -> tr("Social & payment (lightweight trace)", "社交与支付应用 (轻量包/属性观察)") to {
                    fileTrace = true; packageScan = true; propTrace = true; cmdTrace = false; debuggerTrace = false
                    ui.update { it.copy(status = tr("Social & payment preset applied", "已填充社交与支付应用观察预设")) }
                }
                else -> tr("Games & anti-analysis (cmd & debugger)", "游戏/高抗性应用 (命令/调试观察)") to {
                    fileTrace = true; packageScan = false; propTrace = true; cmdTrace = true; debuggerTrace = true
                    ui.update { it.copy(status = tr("Games & anti-analysis preset applied", "已填充游戏与高抗性应用观察预设")) }
                }
            }
            YHostedConfirmDialog(
                title = tr("Apply observation preset?", "应用观察预设？"),
                message = tr("$label only fills the observation switches; review and save the profile in Settings.", "$label 只会填充观察开关，请回到配置页检查并保存配置。"),
                onConfirm = { pendingPreset = null; apply() },
                onDismiss = { pendingPreset = null }
            )
        }
        if (confirmResetRoot) {
            YHostedConfirmDialog(
                title = tr("Reset root enhancement?", "撤销 Root 增强？"),
                message = target.ifBlank { tr("Select a target package first.", "请先选择目标包名。") },
                danger = true,
                onConfirm = {
                    confirmResetRoot = false
                    val svc = services
                    if (svc == null || !ensureRoot(svc) || !svc.capabilityGranted("root")) {
                        ui.update { it.copy(rootStatus = tr("Authorize Root in YPlugs first", "请先在 YPlugs 授权 Root")) }
                    } else {
                        val pkg = target.trim().split(":", limit = 2)[0]
                        if (!packageRegex.matches(pkg)) {
                            ui.update { it.copy(rootStatus = tr("Invalid package", "包名无效")) }
                        } else {
                            ui.update { it.copy(rootStatus = tr("Resetting…", "正在撤销…")) }
                            try {
                                worker?.submit {
                                    val result = resetRootEnhancement(context, pkg)
                                    ui.update { it.copy(rootStatus = result) }
                                    null
                                }
                            } catch (_: RuntimeException) { ui.update { it.copy(rootStatus = tr("Busy", "任务繁忙")) } }
                        }
                    }
                },
                onDismiss = { confirmResetRoot = false }
            )
        }
        if (confirmClearScan) {
            YHostedConfirmDialog(
                title = tr("Clear scan results?", "清空检测结果？"),
                message = tr("This removes the current findings and recommendations from the diagnostics page.", "将清空诊断页当前的检测结果与修复建议。"),
                danger = true,
                onConfirm = {
                    confirmClearScan = false
                    synchronized(findings) { findings.clear() }
                    renderDiag(zh)
                },
                onDismiss = { confirmClearScan = false }
            )
        }
        if (state.appPickerOpen && state.appLabels.isNotEmpty()) {
            YHostedChoiceDialog(
                title = tr("Select target app", "选择目标应用"),
                labels = state.appLabels,
                selected = -1,
                onSelect = { index ->
                    val pkg = state.appPackages.getOrNull(index)
                    ui.update { it.copy(appPickerOpen = false) }
                    if (pkg != null) {
                        target = pkg
                        loadProfile(pkg)
                    }
                },
                onDismiss = { ui.update { it.copy(appPickerOpen = false) } }
            )
        }
        state.traceResult?.let { text ->
            YHostedCodeEditor(
                title = tr("YPowerTrace log analysis", "YPowerTrace 日志分析"),
                initial = text,
                onSave = { },
                onDismiss = { ui.update { it.copy(traceResult = null) } },
                readOnly = true
            )
        }
        state.staticResult?.let { text ->
            YHostedCodeEditor(
                title = tr("APK static API scan", "APK 静态 API 扫描"),
                initial = text,
                onSave = { },
                onDismiss = { ui.update { it.copy(staticResult = null) } },
                readOnly = true
            )
        }
        state.recommendations?.let { text ->
            YHostedResultPanel(
                title = tr("Fix recommendations", "修复建议"),
                message = text,
                onDismiss = { ui.update { it.copy(recommendations = null) } },
                actions = listOf(
                    YHostedAction(tr("Copy", "复制"), null, YHostedTone.ACCENT, true, Runnable {
                        try { pluginHost.writeClipboard("YPower recommendations", text) } catch (_: SecurityException) { }
                        ui.update { it.copy(status = tr("Recommendations copied", "已复制修复建议")) }
                    })
                )
            )
        }
        if (state.categoryPickerOpen) {
            YHostedChoiceDialog(
                title = tr("Rule categories", "规则分类"),
                labels = state.categoryLabels,
                selected = -1,
                onSelect = { index -> selectRuleCategory(index, zh) },
                onDismiss = { ui.update { it.copy(categoryPickerOpen = false) } }
            )
        }
        if (state.rulePickerOpen) {
            YHostedChoiceDialog(
                title = state.rulePickerTitle,
                labels = state.ruleLabels,
                selected = -1,
                onSelect = { },
                onDismiss = { ui.update { it.copy(rulePickerOpen = false) } }
            )
        }
    }
}
