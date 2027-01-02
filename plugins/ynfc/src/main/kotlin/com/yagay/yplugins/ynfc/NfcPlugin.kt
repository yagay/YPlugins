package com.yagay.yplugins.ynfc

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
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
import com.yagay.common.hosted.YHostedListItem
import com.yagay.common.hosted.YHostedLogEntry
import com.yagay.common.hosted.YHostedLogLevel
import com.yagay.common.hosted.YHostedMetric
import com.yagay.common.hosted.YHostedNavItem
import com.yagay.common.hosted.YHostedFormField
import com.yagay.common.hosted.YHostedTone
import com.yagay.common.sdk.YCommon
import com.yagay.common.sdk.concurrent.YTaskScope
import com.yagay.common.sdk.config.YConfigStore
import com.yagay.common.sdk.plugin.hosted.YHostedPluginAccess
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext
import com.yagay.common.sdk.plugin.hosted.YHostedTargetSpec
import com.yagay.common.services.hosted.YHostedServices
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TreeMap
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

/** Hosted YNFC configuration plugin with a saved access-card repository. NFC service scope is strictly opt-in. */
class NfcPlugin : com.yagay.common.compose.YHostedComposePlugin, SplittablePlugin {
    private data class UiState(
        val status: String = "",
        val hardware: String = "",
        val cards: List<NfcCard> = emptyList(),
        val selectedCard: String = "",
        val profile: String = "",
        val log: List<String> = emptyList(),
        val hostStatus: String = "",
        val diagnostics: String = "",
        val trace: List<String> = emptyList(),
        val readResult: String = ""
    )

    private var services: YHostedServices? = null
    private var config: YConfigStore? = null
    private var worker: YTaskScope? = null
    private var application: Context? = null
    private var common: YCommon? = null
    private val recent = ArrayList<String>()
    private var traceScope: CoroutineScope? = null
    private val traceSeen = LinkedHashSet<String>()
    private val ui = MutableStateFlow(UiState())

    override fun start(application: Context, common: YCommon, access: YHostedPluginAccess): AutoCloseable =
        attach(application, HostedPluginHost("ynfc", common, access, application))

    private lateinit var pluginHost: PluginHost

    override fun attach(application: Context, host: PluginHost): AutoCloseable {
        pluginHost = host
        pluginHost.log("INFO", "Plugin attached")

        this.application = application
        this.common = host.common
        services = host.services
        val schema = LinkedHashMap<String, Any>()
        schema["enabled"] = false
        schema["hceOnly"] = false
        schema["uidHex"] = ""
        schema["sak"] = NfcCard.DEFAULT_SAK
        schema["atqa"] = NfcCard.DEFAULT_ATQA
        schema["cards"] = ""
        schema["selectedCard"] = ""
        schema["readMode"] = false
        schema["emulateEnabled"] = false
        schema["emulateUid"] = ""
        schema["reloadSeq"] = 0L
        config = services!!.config("ynfc", schema)
        worker = YTaskScope("ynfc", 1, 8)
        val values = config!!.snapshot().values()
        ui.value = UiState(
            cards = NfcCardStore.parse(values.text("cards", "")),
            selectedCard = values.text("selectedCard", ""),
            hardware = nfcHardwareState(application, false)
        )
        traceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        traceScope?.launch {
            while (isActive) {
                try { pollNfcTrace() } catch (_: Exception) { }
                delay(2500)
            }
        }
        return AutoCloseable { traceScope?.cancel(); worker?.close() }
    }

    private fun zh(context: Context) = context.resources.configuration.locales[0].language == "zh"

    private fun note(message: String) {
        pluginHost.log("INFO", message)
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        synchronized(recent) {
            recent.add(0, "$stamp  $message")
            while (recent.size > 24) recent.removeAt(recent.size - 1)
        }
        ui.update { it.copy(log = synchronized(recent) { recent.toList() }) }
    }

    private fun nfcHardwareState(context: Context, zh: Boolean): String {
        return try {
            val hasNfc = context.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC)
            val adapter = if (hasNfc) android.nfc.NfcAdapter.getDefaultAdapter(context) else null
            if (!hasNfc || adapter == null) if (zh) "不支持" else "unavailable"
            else if (adapter.isEnabled) if (zh) "已开启" else "enabled" else if (zh) "已关闭" else "disabled"
        } catch (_: Throwable) { if (zh) "未知" else "unknown" }
    }

    override fun targetHooks(): List<YHostedTargetSpec> {
        val v = config?.snapshot()?.values() ?: return emptyList()
        if (!v.flag("enabled", false)) return emptyList()
        val targetConfig = TreeMap<String, String>()
        targetConfig["enabled"] = "true"
        targetConfig["mode"] = NfcControlPolicy.mode(v.flag("hceOnly", false)).name
        targetConfig["uid.hex"] = v.text("uidHex", "")
        targetConfig["uid.sak"] = v.text("sak", NfcCard.DEFAULT_SAK)
        targetConfig["uid.atqa"] = v.text("atqa", NfcCard.DEFAULT_ATQA)
        targetConfig["read.mode"] = v.flag("readMode", false).toString()
        targetConfig["emulate.uid"] = if (v.flag("emulateEnabled", false)) v.text("emulateUid", "") else ""
        targetConfig["reload.seq"] = v.longValue("reloadSeq", 0L).toString()
        return listOf(YHostedTargetSpec("com.android.nfc", "com.android.nfc", NfcTarget::class.java.name, targetConfig))
    }

    private fun pollNfcTrace() {
        val svc = services ?: return
        if (svc.permissions().root() != "authorized") return
        val result = runCatching { svc.runRoot("logcat -d -t 200 -s YNfcTrace:I", 6, 64 * 1024, false) }.getOrNull() ?: return
        if (!result.ok()) return
        val added = ArrayList<String>()
        var latestRead = ""
        for (line in result.output().lineSequence()) {
            val start = line.indexOf('{')
            if (start < 0 || !line.contains("YNfcTrace")) continue
            val json = runCatching { JSONObject(line.substring(start)) }.getOrNull() ?: continue
            val key = json.optString("event") + "|" + json.optString("detail") + "|" + json.optLong("ts")
            synchronized(traceSeen) {
                if (!traceSeen.add(key)) continue
                if (traceSeen.size > 1000) { val it = traceSeen.iterator(); it.next(); it.remove() }
            }
            val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(json.optLong("ts", System.currentTimeMillis())))
            val event = json.optString("event")
            val detail = json.optString("detail")
            val status = json.optString("status")
            added.add("$stamp [${json.optString("type")}] $event · $detail · $status")
            if (event == "tag_discovered") latestRead = detail
        }
        if (added.isNotEmpty()) {
            synchronized(recent) {
                for (line in added) recent.add(0, line)
                while (recent.size > 32) recent.removeAt(recent.size - 1)
            }
            ui.update { current ->
                val merged = ArrayList<String>()
                for (line in added) merged.add(line)
                merged.addAll(current.trace)
                current.copy(
                    trace = merged.take(60),
                    readResult = if (latestRead.isNotBlank()) latestRead.substringBefore('|') else current.readResult,
                    log = (synchronized(recent) { recent.toList() })
                )
            }
        }
    }

    private fun scopeCall(action: String, zh: Boolean) {
        val scope = worker ?: return
        val svc = services ?: return
        try {
            scope.submit {
                val args = JSONObject().put("action", action)
                if (action == "request") args.put("packages", JSONArray().put("com.android.nfc"))
                if (action == "remove") args.put("packages", JSONArray().put("com.android.nfc"))
                if (action == "reload") args.put("process", "com.android.nfc")
                val response = pluginHost.call("nfc.scope", args)
                val text = buildString {
                    append(if (response.optBoolean("ok")) (if (zh) "作用域操作：" else "Scope action: ") + action + " · " else (if (zh) "作用域失败：" else "Scope failed: "))
                    append(response.optString("status"))
                    if (response.optString("reason").isNotBlank()) append(" ").append(response.optString("reason"))
                    append("\nconnected=").append(response.optBoolean("connected"))
                    if (response.has("scope")) append("\nscope=").append(response.optJSONArray("scope"))
                    if (response.has("desired")) append("\ndesired=").append(response.optJSONArray("desired"))
                    if (response.has("running")) append("\nrunning=").append(response.optJSONArray("running"))
                }
                ui.update { it.copy(hostStatus = text.take(5000)) }
                note((if (zh) "宿主作用域 " else "Host scope ") + action + " · " + response.optString("status"))
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(hostStatus = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun patchConfig(changes: Map<String, Any>, zh: Boolean, after: () -> Unit = {}) {
        val scope = worker ?: return
        val store = config ?: return
        val svc = services ?: return
        try {
            scope.submit {
                try {
                    val current = store.refresh()
                    if (store.patch(current.revision(), changes) == YConfigStore.Result.STALE) throw IllegalStateException("settings busy")
                    if (svc.capabilityGranted("host_events")) svc.events().publish("ynfc", YHostedTargetContext.REFRESH_TOPIC, "changed")
                    val values = store.snapshot().values()
                    ui.update { it.copy(cards = NfcCardStore.parse(values.text("cards", "")), selectedCard = values.text("selectedCard", "")) }
                    after()
                } catch (_: Exception) { ui.update { it.copy(status = if (zh) "保存失败" else "Save failed") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun applyCard(chosen: NfcCard, switchNow: Boolean, zh: Boolean) {
        if (!switchNow) {
            ui.update { it.copy(status = if (zh) "已填入卡片字段，请点击保存配置" else "Card fields loaded; press Save settings", profile = "") }
            return
        }
        val changes = LinkedHashMap<String, Any>()
        changes["uidHex"] = chosen.uid()
        changes["sak"] = chosen.sak()
        changes["atqa"] = chosen.atqa()
        changes["selectedCard"] = chosen.uid()
        patchConfig(changes, zh) {
            note((if (zh) "切换门禁卡：" else "Switched card: ") + "${chosen.name()} · ${chosen.uid()}")
            ui.update {
                it.copy(status = if (zh) "已切换到 ${chosen.name()}（${chosen.uid()}）；请勿在支付时切换门禁卡"
                    else "Switched to ${chosen.name()} (${chosen.uid()}); do not switch cards during payment", profile = "")
            }
        }
    }

    private fun saveCard(existing: NfcCard?, name: String, uid: String, sak: String, atqa: String, zh: Boolean) {
        val parsed: NfcCard
        try { parsed = NfcCard(name, uid, sak, atqa) } catch (bad: IllegalArgumentException) {
            ui.update { it.copy(status = (if (zh) "卡片字段无效：" else "Invalid card field: ") + bad.message) }
            return
        }
        val current = ui.value.cards
        var base = ArrayList(current)
        if (existing != null && !existing.uid().equals(parsed.uid(), true)) base = ArrayList(NfcCardStore.remove(base, existing.uid()))
        val updated = NfcCardStore.upsert(base, parsed)
        val selected = if (existing != null && !existing.uid().equals(parsed.uid(), true) && existing.uid().equals(ui.value.selectedCard, true)) parsed.uid() else ui.value.selectedCard
        patchConfig(mapOf("cards" to NfcCardStore.serialize(updated), "selectedCard" to selected), zh) {
            note((if (zh) "保存门禁卡：" else "Saved card: ") + parsed.name())
            ui.update { it.copy(status = if (zh) "已保存门禁卡" else "Access card saved") }
        }
    }

    private fun deleteCard(chosen: NfcCard, zh: Boolean) {
        val updated = NfcCardStore.remove(ArrayList(ui.value.cards), chosen.uid())
        val selected = if (chosen.uid().equals(ui.value.selectedCard, true)) "" else ui.value.selectedCard
        patchConfig(mapOf("cards" to NfcCardStore.serialize(updated), "selectedCard" to selected), zh) {
            note((if (zh) "删除门禁卡：" else "Deleted card: ") + chosen.name())
            ui.update { it.copy(status = if (zh) "已删除门禁卡" else "Access card deleted") }
        }
    }

    private fun importCards(rawInput: String, zh: Boolean) {
        try {
            val raw = rawInput.trim()
            if (raw.length > 32768) throw IllegalArgumentException("JSON too large")
            val incoming = ArrayList<NfcCard>()
            if (raw.startsWith("[")) {
                val array = JSONArray(raw)
                for (i in 0 until array.length()) {
                    if (incoming.size >= NfcCardStore.MAX_CARDS) break
                    val obj = array.optJSONObject(i)
                    if (obj != null) incoming.add(NfcProfile.decode(obj.toString()))
                }
            } else {
                val obj = JSONObject(raw)
                if (obj.has("cards")) {
                    val array = obj.optJSONArray("cards")
                    if (array != null) for (i in 0 until array.length()) {
                        if (incoming.size >= NfcCardStore.MAX_CARDS) break
                        val entry = array.optJSONObject(i)
                        if (entry != null) incoming.add(NfcProfile.decode(entry.toString()))
                    }
                } else incoming.add(NfcProfile.decode(raw))
            }
            if (incoming.isEmpty()) throw IllegalArgumentException("No cards")
            var merged = ArrayList(ui.value.cards)
            for (card in incoming) merged = ArrayList(NfcCardStore.upsert(merged, card))
            patchConfig(mapOf("cards" to NfcCardStore.serialize(merged)), zh) {
                note((if (zh) "导入门禁卡 " else "Imported cards ") + incoming.size)
                ui.update { it.copy(status = (if (zh) "已导入 " else "Imported ") + incoming.size + (if (zh) " 张门禁卡" else " card(s)")) }
            }
        } catch (_: Exception) { ui.update { it.copy(status = if (zh) "卡片 JSON 无效" else "Invalid cards JSON") } }
    }

    private fun writeText(tree: Uri, mime: String, name: String, text: String) {
        val app = application ?: throw IOException("no application")
        val svc = services ?: throw IOException("no services")
        val root = svc.openTree(app, tree).root()
        val resolver = app.contentResolver
        if (resolver.persistedUriPermissions.none { tree == it.uri && it.isWritePermission }) throw IOException("write grant unavailable")
        val document = android.provider.DocumentsContract.createDocument(resolver, root, mime, name) ?: throw IOException("document unavailable")
        resolver.openOutputStream(document, "w")?.use { it.write(text.toByteArray(StandardCharsets.UTF_8)) } ?: throw IOException("stream unavailable")
    }

    private fun saveJsonFile(json: String, zh: Boolean) {
        val svc = services ?: return
        if (!svc.capabilityGranted("documents")) {
            ui.update { it.copy(status = if (zh) "请在 YPlugs 为 YNFC 授权文件夹访问" else "Grant YNFC folder access in YPlugs") }
            return
        }
        try {
            svc.requestTree { selection ->
                if (selection.tree() == null || !selection.writable()) {
                    ui.update { it.copy(status = if (zh) "目录没有写权限" else "Folder write access unavailable") }
                    return@requestTree
                }
                worker?.submit {
                    try {
                        writeText(selection.tree()!!, "application/json", "YNFC-cards-${System.currentTimeMillis()}.json", json)
                        note(if (zh) "导出门禁卡 JSON" else "Exported cards JSON")
                        ui.update { it.copy(status = if (zh) "门禁卡 JSON 已保存" else "Cards JSON saved") }
                    } catch (_: Exception) { ui.update { it.copy(status = if (zh) "保存失败" else "Save failed") } }
                    null
                }
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "目录选择器不可用" else "Picker unavailable") } }
    }

    private fun hostCall(action: String, enabled: Boolean, zh: Boolean) {
        val scope = worker ?: return
        val svc = services ?: return
        try {
            scope.submit {
                val args = JSONObject().put("action", action)
                if (action == "set") args.put("enabled", enabled).put("confirmed", true)
                val response = pluginHost.call("nfc.controller", args)
                val text = if (response.optBoolean("ok")) response.optString("output", "(${response.optString("status")})")
                else (if (zh) "宿主请求失败：" else "Host request failed: ") + response.optString("status") + " " + response.optString("reason")
                ui.update { it.copy(hostStatus = text.take(4000)) }
                note((if (zh) "宿主控制器：" else "Host controller: ") + action + if (action == "set") " $enabled" else "")
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(hostStatus = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun runDiagnostics(context: Context, zh: Boolean) {
        val scope = worker ?: return
        val svc = services ?: return
        ui.update { it.copy(diagnostics = if (zh) "正在收集诊断…" else "Collecting diagnostics…") }
        try {
            scope.submit {
                val out = StringBuilder()
                out.append("hardware=").append(nfcHardwareState(context, zh)).append("\n")
                out.append("root=").append(svc.permissions().root()).append("\n")
                try {
                    val result = svc.runRoot(
                        "echo '=== nfc props ==='; getprop | grep -i nfc | head -n 60; " +
                            "echo '=== nfc process ==='; pidof com.android.nfc; ps -A | grep -i nfc | head -n 10; " +
                            "echo '=== nfc service ==='; dumpsys nfc 2>/dev/null | head -n 220; " +
                            "echo '=== HAL libs ==='; ls -l /vendor/lib64/*nfc* /system/lib64/*nfc* /vendor/lib/*nfc* /system/lib/*nfc* 2>/dev/null | head -n 40; " +
                            "echo '=== nfc config ==='; ls -l /vendor/etc/*nfc* /system/etc/*nfc* /data/vendor/nfc 2>/dev/null | head -n 40; " +
                            "echo '=== nfc logcat ==='; logcat -d -t 300 2>/dev/null | grep -iE 'nfc|NxpNci|Sn220|st21|pn5' | tail -n 140",
                        25, 128 * 1024, false)
                    out.append(if (result.ok()) result.output() else "collector status=${result.status()}\n")
                } catch (error: RuntimeException) { out.append("collector failed: ").append(error.javaClass.simpleName).append("\n") }
                ui.update { it.copy(diagnostics = out.toString().take(32000)) }
                note(if (zh) "运行 NFC 诊断" else "Ran NFC diagnostics")
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(diagnostics = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun runHalProbe(zh: Boolean) {
        val scope = worker ?: return
        val svc = services ?: return
        if (!svc.capabilityGranted("root") || svc.permissions().root() != "authorized") {
            ui.update { it.copy(hostStatus = if (zh) "请先在 YPlugs 授权 Root" else "Authorize Root in YPlugs first") }
            return
        }
        ui.update { it.copy(hostStatus = if (zh) "正在执行只读 HAL 探测…" else "Running read-only HAL probe…") }
        try {
            scope.submit {
                val out = StringBuilder()
                out.append("=== YNFC HAL READ-ONLY PROBE ===\n")
                out.append("time=").append(System.currentTimeMillis()).append("\n")
                val command = "echo '=== HAL processes ==='; ps -A -o PID,NAME 2>/dev/null | grep -iE 'nfc|nxp|sn220|st21|pn5' | head -n 40; " +
                    "echo '=== mapped NFC libs ==='; for p in $(pidof android.hardware.nfc-service android.hardware.nfc2-service.nxp com.android.nfc 2>/dev/null); do echo PID=\$p; grep -iE 'nfc|nxp|sn220|st21|pn5' /proc/\$p/maps 2>/dev/null | awk '{print $6}' | sort -u | head -n 40; done; " +
                    "echo '=== config fds ==='; for p in $(pidof android.hardware.nfc-service android.hardware.nfc2-service.nxp 2>/dev/null); do echo PID=\$p; ls -l /proc/\$p/fd 2>/dev/null | grep -iE 'nfc|sn220|nxp|conf' | head -n 40; done; " +
                    "echo '=== config candidates ==='; ls -l /vendor/etc/*nfc* /vendor/etc/*sn220* /system/etc/*nfc* /data/vendor/nfc 2>/dev/null | head -n 60; " +
                    "echo '=== sha256 ==='; sha256sum /vendor/lib64/*nfc* /vendor/lib64/*sn220* /vendor/etc/*nfc* /vendor/etc/*sn220* 2>/dev/null | head -n 40; " +
                    "echo '=== nci hal logcat tail ==='; logcat -d -t 500 2>/dev/null | grep -iE 'NxpNci|Sn220|st21|pn5' | tail -n 80"
                val result = runCatching { svc.runRoot(command, 25, 128 * 1024, false) }.getOrNull()
                if (result != null && result.ok()) out.append(result.output()) else out.append("collector status=").append(result?.status() ?: "failed").append("\n")
                out.append("NOTE: read-only evidence; no HAL hook installed, no NFC restart performed.\n")
                val text = out.toString().take(32000)
                ui.update { it.copy(hostStatus = text.take(4000), diagnostics = text) }
                note(if (zh) "只读 HAL 探测完成" else "Read-only HAL probe complete")
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(hostStatus = if (zh) "任务繁忙" else "Busy") } }
    }

    @Composable
    override fun YHostedContent(access: YHostedPluginAccess) {
        PluginContent(pluginHost)
    }

    override fun diagnosticSnapshot(): String = boundDiagnosticSnapshot(buildString {
        appendLine("YNFC diagnostic snapshot")
        val state = ui.value
        appendLine("status=" + state.status)
        appendLine("hardware=" + state.hardware)
        appendLine("selectedCard=" + state.selectedCard)
        appendLine("hostStatus=" + state.hostStatus)
        appendLine("readResult=" + state.readResult)
        appendLine("savedCards=" + state.cards.size)
        try {
            appendLine("config=" + JSONObject(config?.snapshot()?.values()?.snapshot() ?: emptyMap<String, Any>()).toString(2))
        } catch (_: Exception) { appendLine("config=(unavailable)") }
        if (state.diagnostics.isNotBlank()) {
            appendLine("diagnostics:")
            appendLine(state.diagnostics)
        }
        if (state.trace.isNotEmpty()) {
            appendLine("targetTrace:")
            for (line in state.trace.takeLast(80)) appendLine(line)
        }
        appendLine("recentOperations:")
        synchronized(recent) { for (line in recent) appendLine(line) }
    })

    private val backupRuntimeKeys = setOf("reloadSeq")

    override fun backupData(): String =
        PluginBackup.create("ynfc", config, excludeKeys = backupRuntimeKeys)

    override fun restoreData(backup: String): String = try {
        val payload = PluginBackup.payload(backup, "ynfc")
        val changed = PluginBackup.restoreConfig(payload, config, excludeKeys = backupRuntimeKeys)
        PluginBackup.success(configKeys = changed)
    } catch (error: Exception) {
        PluginBackup.failure(error.message ?: error.javaClass.simpleName)
    }

    @Composable
    override fun PluginContent(host: PluginHost) {
        val context = LocalContext.current
        val zh = zh(context)
        val state by ui.collectAsState()
        val initial = remember { config?.snapshot()?.values() }
        fun tr(en: String, cn: String) = if (zh) cn else en
        var tab by rememberSaveable { mutableIntStateOf(0) }
        var enabled by rememberSaveable { mutableStateOf(initial?.flag("enabled", false) ?: false) }
        var hceOnly by rememberSaveable { mutableStateOf(initial?.flag("hceOnly", false) ?: false) }
        var uid by rememberSaveable { mutableStateOf(initial?.text("uidHex", "") ?: "") }
        var sak by rememberSaveable { mutableStateOf(initial?.text("sak", NfcCard.DEFAULT_SAK) ?: NfcCard.DEFAULT_SAK) }
        var atqa by rememberSaveable { mutableStateOf(initial?.text("atqa", NfcCard.DEFAULT_ATQA) ?: NfcCard.DEFAULT_ATQA) }
        var readMode by rememberSaveable { mutableStateOf(initial?.flag("readMode", false) ?: false) }
        var emulateEnabled by rememberSaveable { mutableStateOf(initial?.flag("emulateEnabled", false) ?: false) }
        var emulateUid by rememberSaveable { mutableStateOf(initial?.text("emulateUid", "") ?: "") }
        var editEmulate by remember { mutableStateOf(false) }
        var editConfig by remember { mutableStateOf(false) }
        var editCard by remember { mutableStateOf<NfcCard?>(null) }
        var addCard by remember { mutableStateOf(false) }
        var importJson by remember { mutableStateOf(false) }
        var exportJson by remember { mutableStateOf<String?>(null) }
        var cardActions by remember { mutableStateOf<NfcCard?>(null) }
        var deleteTarget by remember { mutableStateOf<NfcCard?>(null) }
        var confirmClearUid by remember { mutableStateOf(false) }
        var confirmRestoreDefaults by remember { mutableStateOf(false) }

        fun persistConfig() {
            val normalized: String
            val sakHex: String
            val atqaHex: String
            try {
                normalized = NfcCard.normalizeUid(uid)
                sakHex = NfcCard.normalizedHex(if (sak.isBlank()) NfcCard.DEFAULT_SAK else sak, 1)
                atqaHex = NfcCard.normalizedHex(if (atqa.isBlank()) NfcCard.DEFAULT_ATQA else atqa, 2)
            } catch (bad: IllegalArgumentException) {
                ui.update { it.copy(status = (if (zh) "字段无效：" else "Invalid field: ") + bad.message) }
                return
            }
            uid = normalized; sak = sakHex; atqa = atqaHex
            patchConfig(mapOf("enabled" to enabled, "hceOnly" to hceOnly, "uidHex" to normalized, "sak" to sakHex, "atqa" to atqaHex,
                "readMode" to readMode, "emulateEnabled" to emulateEnabled, "emulateUid" to emulateUid), zh) {
                note((if (zh) "保存配置：UID " else "Saved settings: UID ") + normalized.ifEmpty { "—" })
                ui.update { it.copy(status = if (zh) "已保存；请在 YPlugs 检查作用域状态" else "Saved; check scope status in YPlugs") }
            }
        }

        val navItems = listOf(
            YHostedNavItem("0", if (zh) "概览" else "Overview", "home"),
            YHostedNavItem("1", if (zh) "门禁卡" else "Cards", "apps"),
            YHostedNavItem("2", if (zh) "配置" else "Config", "settings"),
            YHostedNavItem("3", if (zh) "控制器与宿主" else "Controller & host", "layers"),
            YHostedNavItem("4", if (zh) "诊断与日志" else "Diagnostics & logs", "search"),
            YHostedNavItem("5", if (zh) "设置" else "Settings", "save"),
        )
        val hardwareState = state.hardware.ifBlank { nfcHardwareState(context, zh) }
        val rootState = services?.permissions()?.root() ?: "unknown"
        val rootStateText = when (rootState) {
            "authorized" -> if (zh) "已授权" else "Authorized"
            "denied" -> if (zh) "未授权" else "Denied"
            "unknown" -> if (zh) "未检测" else "Not checked"
            else -> rootState
        }
        val profileJson = state.profile.ifBlank {
            runCatching { NfcProfile.encode(NfcCard(if (zh) "当前测试卡" else "Current test card", uid, sak, atqa)) }.getOrDefault("{}")
        }

        YHostedNavigationShell(navItems, tab.toString(), onSelect = { tab = it.id.toInt() }) {
            when (tab) {
                0 -> YPage {
                    val evidence = PluginStatusHost.evidence(context, "ynfc")
                    val now = System.currentTimeMillis()
                    val hardwareAvailable = hardwareState.contains("可用") || hardwareState.contains("enabled", true) || hardwareState.contains("present", true)
                    val nfcReady = PluginStatusHost.observed(evidence, listOf("nfc_ready"), now)
                    val tagObserved = PluginStatusHost.observed(evidence, listOf("tag_discovered"), now)
                    val emulationUnverified = PluginStatusHost.observed(evidence, listOf("uid_pending", "uid_apply_unverified"), now)
                    val emulationFailed = PluginStatusHost.observed(evidence, listOf("uid_writer_unavailable", "uid_invalid"), now)
                    val overall = when {
                        !hardwareAvailable -> PluginStatusState.UNSUPPORTED
                        !enabled -> PluginStatusState.OFF
                        emulationFailed -> PluginStatusState.ERROR
                        emulateEnabled && emulationUnverified -> PluginStatusState.PARTIAL
                        emulateEnabled -> PluginStatusState.PARTIAL
                        tagObserved || nfcReady -> PluginStatusState.VERIFIED
                        else -> PluginStatusState.READY
                    }
                    val summary = when (overall) {
                        PluginStatusState.UNSUPPORTED -> tr("NFC hardware is unavailable", "设备不支持或未检测到 NFC 硬件")
                        PluginStatusState.OFF -> tr("NFC target entry is disabled", "NFC 目标入口未启用")
                        PluginStatusState.ERROR -> tr("UID emulation reported an error", "UID 模拟报告失败")
                        PluginStatusState.PARTIAL -> tr("UID emulation is configured; verify with an external reader", "UID 模拟已配置，需用外部读卡器核实")
                        PluginStatusState.VERIFIED -> tr("Observed NFC target runtime evidence", "已观察到 NFC 目标运行证据")
                        else -> tr("NFC policy is saved; waiting for target evidence", "NFC 策略已保存，等待目标运行证据")
                    }
                    PluginStatusOverview(
                        model = PluginStatusModel(
                            title = tr("Runtime status", "运行状态"),
                            summary = summary,
                            state = overall,
                            stateDetail = tr(
                                "$hardwareState · ${state.cards.size} saved card(s) · ${if (hceOnly) "HCE-only" else "NFC-A"}",
                                "$hardwareState · 已保存 ${state.cards.size} 张卡 · ${if (hceOnly) "HCE-only" else "NFC-A"}"
                            ),
                            features = listOf(
                                PluginFeatureStatus(
                                    "entry",
                                    tr("NFC target entry", "NFC 目标入口"),
                                    when {
                                        !hardwareAvailable -> PluginStatusState.UNSUPPORTED
                                        !enabled -> PluginStatusState.OFF
                                        nfcReady -> PluginStatusState.VERIFIED
                                        else -> PluginStatusState.READY
                                    },
                                    when {
                                        !hardwareAvailable -> tr("NFC hardware unavailable", "NFC 硬件不可用")
                                        !enabled -> tr("Enable the target entry in config", "请在配置中启用目标入口")
                                        nfcReady -> tr("Observed nfc_ready from target", "已观察到目标 nfc_ready")
                                        else -> tr("Waiting for scoped com.android.nfc target", "等待作用域内 com.android.nfc 目标")
                                    }
                                ),
                                PluginFeatureStatus(
                                    "read",
                                    tr("Tag read mode", "读卡模式"),
                                    when {
                                        !readMode -> PluginStatusState.OFF
                                        tagObserved -> PluginStatusState.VERIFIED
                                        else -> PluginStatusState.READY
                                    },
                                    when {
                                        !readMode -> tr("Disabled", "已关闭")
                                        tagObserved -> tr("Observed tag_discovered", "已观察到 tag_discovered")
                                        else -> tr("Waiting for a tag discovery event", "等待读卡事件")
                                    }
                                ),
                                PluginFeatureStatus(
                                    "emulate",
                                    tr("UID emulation", "UID 模拟"),
                                    when {
                                        !emulateEnabled -> PluginStatusState.OFF
                                        emulationFailed -> PluginStatusState.ERROR
                                        emulationUnverified -> PluginStatusState.PARTIAL
                                        else -> PluginStatusState.PARTIAL
                                    },
                                    when {
                                        !emulateEnabled -> tr("Disabled", "已关闭")
                                        emulationFailed -> tr("Target reported writer unavailable or invalid UID", "目标报告写入器不可用或 UID 无效")
                                        emulationUnverified -> tr("Target reported unverified UID apply", "目标报告 UID 写入未验证")
                                        else -> tr("No acknowledgement; verify with an external reader", "无成功回执，需用外部读卡器核实")
                                    }
                                ),
                                PluginFeatureStatus(
                                    "cards",
                                    tr("Saved access cards", "已保存门禁卡"),
                                    if (state.cards.isEmpty()) PluginStatusState.OFF else PluginStatusState.LOCAL,
                                    if (state.cards.isEmpty()) tr("No saved card", "暂无已保存门禁卡") else tr("${state.cards.size} saved · ${state.selectedCard.ifBlank { "—" }}", "已保存 ${state.cards.size} 张 · ${state.selectedCard.ifBlank { "—" }}")
                                )
                            ),
                            groups = listOf(
                                PluginStatusGroup(
                                    "hardware",
                                    tr("Hardware & policy", "硬件与策略"),
                                    "$hardwareState · Root $rootStateText",
                                    listOf(
                                        PluginStatusRow(
                                            tr("NFC hardware", "硬件 NFC"),
                                            hardwareState,
                                            tr("Adapter state", "适配器状态"),
                                            if (hardwareAvailable) YHostedTone.SUCCESS else YHostedTone.WARNING
                                        ),
                                        PluginStatusRow(
                                            tr("Target entry", "系统入口"),
                                            if (enabled) tr("Enabled", "已启用") else tr("Disabled", "已关闭"),
                                            if (hceOnly) "HCE-only" else "NFC-A",
                                            if (enabled) YHostedTone.SUCCESS else YHostedTone.NEUTRAL
                                        ),
                                        PluginStatusRow(
                                            tr("Read mode", "读卡模式"),
                                            if (readMode) tr("On", "已开启") else tr("Off", "关闭"),
                                            tr("Target hooks Tag construction", "目标 Hook 监听 Tag"),
                                            if (readMode) YHostedTone.INFO else YHostedTone.NEUTRAL
                                        ),
                                        PluginStatusRow(
                                            tr("UID emulation", "UID 模拟"),
                                            if (emulateEnabled) (emulateUid.ifBlank { "—" }) + " · UNVERIFIED" else tr("Off", "关闭"),
                                            tr("Requires external reader verification", "需外部读卡器核实"),
                                            if (emulateEnabled) YHostedTone.WARNING else YHostedTone.NEUTRAL
                                        ),
                                        PluginStatusRow(
                                            tr("Current UID", "当前 UID"),
                                            uid.ifBlank { "—" },
                                            "SAK ${sak.ifBlank { "—" }} · ATQA ${atqa.ifBlank { "—" }}",
                                            if (uid.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO
                                        ),
                                        PluginStatusRow(
                                            "Root",
                                            rootStateText,
                                            tr("Supplied by the YPlugs host", "由 YPlugs 宿主提供"),
                                            if (rootState == "authorized") YHostedTone.SUCCESS else YHostedTone.WARNING
                                        )
                                    )
                                ),
                                PluginStatusGroup(
                                    "runtime",
                                    tr("Plugin runtime", "插件运行状态"),
                                    tr("${state.cards.size} saved card(s) · ${state.log.size} recent log entries", "已保存 ${state.cards.size} 张卡 · 最近 ${state.log.size} 条日志"),
                                    listOf(
                                        PluginStatusRow(
                                            tr("Saved cards", "已保存门禁卡"),
                                            state.cards.size.toString(),
                                            if (state.selectedCard.isBlank()) tr("No active selection", "未选择当前卡") else tr("Selected ${state.selectedCard}", "当前选择 ${state.selectedCard}"),
                                            if (state.cards.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.ACCENT
                                        ),
                                        PluginStatusRow(
                                            tr("Last read card", "最近读到的卡"),
                                            state.readResult.ifBlank { "—" },
                                            tr("Target hook trace", "目标 Hook 日志"),
                                            if (state.readResult.isBlank()) YHostedTone.NEUTRAL else YHostedTone.SUCCESS
                                        ),
                                        PluginStatusRow(
                                            tr("Controller output", "控制器输出"),
                                            if (state.hostStatus.isBlank()) "—" else tr("Available", "有输出"),
                                            state.hostStatus.lineSequence().take(2).joinToString(" · "),
                                            if (state.hostStatus.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO
                                        ),
                                        PluginStatusRow(
                                            tr("Diagnostics", "诊断"),
                                            if (state.diagnostics.isBlank()) "—" else tr("Available", "有输出"),
                                            state.diagnostics.lineSequence().take(2).joinToString(" · "),
                                            if (state.diagnostics.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO
                                        ),
                                        PluginStatusRow(
                                            tr("Recent status", "最近状态"),
                                            state.status.ifBlank { "—" },
                                            tr("${state.log.size} recent log entries", "最近 ${state.log.size} 条日志"),
                                            if (state.status.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO
                                        )
                                    )
                                )
                            ),
                            note = tr(
                                "Shows recent runtime evidence and configuration state; it does not verify that NFC emulation is currently active or accepted by a reader.",
                                "展示最近运行证据与配置状态，不代表 UID 模拟正在生效或已被读卡器接受。"
                            ),
                            metrics = listOf(
                                PluginStatusMetric(tr("NFC hardware", "硬件 NFC"), hardwareState, tr("Adapter state", "适配器状态"), if (hardwareAvailable) YHostedTone.SUCCESS else YHostedTone.WARNING),
                                PluginStatusMetric(tr("Saved cards", "已保存门禁卡"), state.cards.size.toString(), tr("Selected ${state.selectedCard.ifBlank { "—" }}", "当前选择 ${state.selectedCard.ifBlank { "—" }}"), if (state.cards.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.ACCENT),
                                PluginStatusMetric(tr("Current UID", "当前 UID"), uid.ifBlank { "—" }, "SAK ${sak.ifBlank { "—" }} · ATQA ${atqa.ifBlank { "—" }}", if (uid.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                PluginStatusMetric(tr("Target entry", "系统入口"), if (enabled) tr("Enabled", "已启用") else tr("Disabled", "已关闭"), if (hceOnly) "HCE-only" else "NFC-A", if (enabled) YHostedTone.SUCCESS else YHostedTone.NEUTRAL),
                                PluginStatusMetric(tr("Read mode", "读卡模式"), if (readMode) tr("On", "已开启") else tr("Off", "关闭"), tr("Target hooks Tag construction", "目标 Hook 监听 Tag"), if (readMode) YHostedTone.INFO else YHostedTone.NEUTRAL),
                                PluginStatusMetric(tr("UID emulation", "UID 模拟"), if (emulateEnabled) (emulateUid.ifBlank { uid.ifBlank { "—" } }) else tr("Off", "关闭"), tr("Requires external reader verification", "需外部读卡器核实"), if (emulateEnabled) YHostedTone.WARNING else YHostedTone.NEUTRAL),
                                PluginStatusMetric(tr("Operations", "操作记录"), state.log.size.toString(), tr("Recent NFC operations", "最近 NFC 操作"), if (state.log.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                PluginStatusMetric(tr("Diagnostics", "诊断"), if (state.diagnostics.isBlank()) "—" else tr("Available", "有输出"), tr("NFC diagnostics / HAL probe", "NFC 诊断 / HAL 探测"), if (state.diagnostics.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO)
                            ),
                        ),
                        zh = zh,
                        pluginId = "ynfc",
                        onRefresh = {
                            val current = nfcHardwareState(context, zh)
                            ui.update { it.copy(hardware = current, status = (if (zh) "硬件 NFC: " else "NFC hardware: ") + current) }
                        }
                    )
                }
                1 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(if (zh) "已保存门禁卡（一键切换）" else "Saved access cards (one-tap switch)") {
                        YSummary((if (zh) "已保存 " else "Saved ") + state.cards.size + (if (zh) " 张门禁卡" else " card(s)") +
                            if (state.selectedCard.isEmpty()) "" else (if (zh) " · 当前选择 " else " · Selected ") + state.selectedCard)
                        if (state.cards.isEmpty()) YHostedEmptyState(title = if (zh) "暂无门禁卡" else "No saved cards", summary = if (zh) "新增或导入门禁卡后在此管理" else "Add or import cards to manage them here")
                        else YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "cards", if (zh) "门禁卡列表" else "Access cards", if (zh) "点击卡片执行切换、编辑或删除" else "Tap a card to switch, edit or delete",
                                    state.cards.map { c ->
                                        val active = state.selectedCard.isNotEmpty() && state.selectedCard.equals(c.uid(), true)
                                        com.yagay.common.hosted.YHostedListItem(
                                            title = (if (active) "● " else "○ ") + c.name(),
                                            summary = "${c.uid()} · ${NfcCard.uidType(c.uid())} · SAK ${c.sak()} · ATQA ${c.atqa()}",
                                            value = if (active) (if (zh) "当前" else "active") else "",
                                            badgeTone = if (active) YHostedTone.SUCCESS else YHostedTone.NEUTRAL,
                                            icon = "apps"
                                        )
                                    }
                                )
                            ),
                            onItemClick = { _, index -> cardActions = state.cards.getOrNull(index) }
                        )
                    }
                    YSection(if (zh) "卡片操作" else "Card actions") {
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "card-actions", if (zh) "管理门禁卡" else "Manage cards", if (zh) "新增、保存、导入或导出" else "Add, save, import or export",
                                    listOf(
                                        YHostedListItem(if (zh) "新增门禁卡" else "Add access card", icon = "add"),
                                        YHostedListItem(if (zh) "将当前 UID 保存为门禁卡" else "Save current UID as card", uid.ifBlank { "—" }, icon = "save"),
                                        YHostedListItem(if (zh) "导入卡片 JSON" else "Import cards JSON", icon = "upload"),
                                        YHostedListItem(if (zh) "导出卡片 JSON" else "Export cards JSON", icon = "download")
                                    )
                                )
                            ),
                            onItemClick = { _, index ->
                                when (index) {
                                    0 -> addCard = true
                                    1 -> {
                                        try {
                                            editCard = NfcCard(if (zh) "门禁卡" else "Access card", uid, sak, atqa)
                                        } catch (bad: IllegalArgumentException) {
                                            ui.update { it.copy(status = (if (zh) "请先填写有效的 UID/SAK/ATQA：" else "Enter valid UID/SAK/ATQA first: ") + bad.message) }
                                        }
                                    }
                                    2 -> importJson = true
                                    3 -> {
                                        val array = JSONArray()
                                        for (card in state.cards) try { array.put(JSONObject(NfcProfile.encode(card))) } catch (_: Exception) { }
                                        exportJson = array.toString()
                                    }
                                }
                            }
                        )
                    }
                    if (state.readResult.isNotBlank()) {
                        YSection(if (zh) "最近读到的卡" else "Last read card") {
                            YHostedActionRow(if (zh) "把最近读到的 UID 保存为门禁卡" else "Save last read UID as card", icon = "save", value = state.readResult, onClick = {
                                try {
                                    val readUid = NfcCard.normalizeUid(state.readResult)
                                    editCard = NfcCard(if (zh) "读到的门禁卡" else "Read card", readUid, NfcCard.DEFAULT_SAK, NfcCard.DEFAULT_ATQA)
                                } catch (_: Exception) { ui.update { it.copy(status = if (zh) "读到的 UID 无效" else "Read UID invalid") } }
                            })
                        }
                    }
                }
                2 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(if (zh) "NFC-A 配置" else "NFC-A configuration") {
                        YHostedSwitchRow(if (zh) "启用 com.android.nfc 目标入口" else "Enable com.android.nfc target entry", enabled, { enabled = it })
                        YHostedSwitchRow(if (zh) "仅 HCE 模式（抑制读卡轮询）" else "HCE-only mode (suppress polling)", hceOnly, { hceOnly = it })
                        YHostedSwitchRow(if (zh) "读卡模式（目标 Hook 记录 Tag）" else "Read-card mode (target hook observes Tag)", readMode, { readMode = it; if (it) emulateEnabled = false })
                        YHostedSwitchRow(if (zh) "UID 模拟（反射 NCI 0x33，无回执）" else "UID emulation (reflective NCI 0x33, unverified)", emulateEnabled, { emulateEnabled = it; if (it) readMode = false })
                        YSummary(if (zh) "UID 预设、模拟 UID、NFC-A 参数与保存/清除操作已移至“设置”页。" else "UID presets, emulation UID, NFC-A parameters and save/clear actions have moved to Settings.")
                    }                }
                3 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(if (zh) "NFC 控制器与宿主" else "NFC controller & host") {
                        YSummary(state.hostStatus.ifBlank { if (zh) "通过宿主 Root 查询或切换控制器状态" else "Query or toggle controller state through host Root" })
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "host", if (zh) "宿主 NFC 控制器" else "Host NFC controller", if (zh) "通过宿主 Root 操作" else "Operate through host Root",
                                    listOf(
                                        YHostedListItem(if (zh) "查询宿主 NFC 状态" else "Query host NFC status", icon = "refresh"),
                                        YHostedListItem(if (zh) "宿主启用 NFC" else "Enable NFC in host", icon = "play"),
                                        YHostedListItem(if (zh) "宿主关闭 NFC" else "Disable NFC in host", icon = "close")
                                    )
                                ),
                                YHostedAccordionSection(
                                    "scope", if (zh) "LSPosed 作用域与热重载" else "LSPosed scope & hot reload", if (zh) "查询、请求、移除与热重载 com.android.nfc" else "Status, request, remove and hot reload com.android.nfc",
                                    listOf(
                                        YHostedListItem(if (zh) "查询 LSPosed 作用域状态" else "Check LSPosed scope status", icon = "search"),
                                        YHostedListItem(if (zh) "请求 com.android.nfc 作用域" else "Request com.android.nfc scope", icon = "add"),
                                        YHostedListItem(if (zh) "热重载 com.android.nfc" else "Hot reload com.android.nfc", icon = "refresh"),
                                        YHostedListItem(if (zh) "移除 com.android.nfc 作用域" else "Remove com.android.nfc scope", icon = "close")
                                    )
                                ),
                            ),
                            onItemClick = { section, index ->
                                when (section) {
                                    0 -> when (index) {
                                        0 -> hostCall("status", false, zh)
                                        1 -> hostCall("set", true, zh)
                                        2 -> hostCall("set", false, zh)
                                    }
                                    1 -> when (index) {
                                        0 -> scopeCall("status", zh)
                                        1 -> scopeCall("request", zh)
                                        2 -> scopeCall("reload", zh)
                                        3 -> scopeCall("remove", zh)
                                    }
                                    else -> Unit
                                }
                            }
                        )
                    }
                }
                4 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(if (zh) "NFC 诊断" else "NFC diagnostics") {
                        YSummary(if (zh) "运行 NFC 诊断或只读 HAL 探测后，输出会写入插件日志" else "Run NFC diagnostics or read-only HAL probe; output is recorded in the plugin log")
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "diag", if (zh) "诊断操作" else "Diagnostics actions", if (zh) "运行诊断与 HAL 探测" else "Run diagnostics and HAL probe",
                                    listOf(
                                        YHostedListItem(if (zh) "运行 NFC 诊断" else "Run NFC diagnostics", icon = "play"),
                                        YHostedListItem(if (zh) "只读 HAL 探测（进程/库/配置/哈希）" else "Read-only HAL probe (process/libs/config/hash)", icon = "search")
                                    )
                                )
                            ),
                            onItemClick = { _, index ->
                                when (index) {
                                    0 -> runDiagnostics(context, zh)
                                    1 -> runHalProbe(zh)
                                }
                            }
                        )
                    }
                    YSection(if (zh) "目标进程 NFC 跟踪" else "Target NFC trace") {
                        YHostedActionRow(if (zh) "刷新目标 NFC 日志" else "Refresh target NFC trace", icon = "refresh", onClick = { pollNfcTrace() })
                    }
                    YSection(if (zh) "最近操作记录" else "Recent operations") {
                        YHostedActionRow(if (zh) "刷新操作记录" else "Refresh operations", icon = "refresh", onClick = {
                            ui.update { it.copy(log = synchronized(recent) { recent.toList() }) }
                        })
                        YHostedActionRow(if (zh) "清空操作记录" else "Clear operations", icon = "close", tone = YHostedTone.DANGER, onClick = {
                            synchronized(recent) { recent.clear() }
                            ui.update { it.copy(log = emptyList()) }
                        })
                    }
                }
                5 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(if (zh) "默认 NFC-A 参数" else "Default NFC-A card parameters") {
                        YSummary(if (zh) "静态默认卡参数与模拟 UID 在此配置；启用开关与工作模式保留在“配置”页。" else "Static default card parameters and emulation UID are configured here; enable switches and modes remain on Config.")
                        YHostedActionRow(if (zh) "模拟 UID（留空=使用当前 UID）" else "Emulation UID (blank = current UID)", icon = "edit", value = emulateUid.ifBlank { if (zh) "当前 UID" else "current UID" }, onClick = { editEmulate = true })
                        YSummary(if (zh)
                            "仅 HCE 模式会把发现参数的技术掩码归零，同时保留宿主路由、读卡器模式与低功耗发现标志；适用于让手机以门禁卡身份被读卡器读取，同时避免与读卡轮询冲突。"
                        else "HCE-only zeroes the discovery tech mask while preserving host routing, reader mode and low-power discovery flags. Use it to present the phone as an access card without reader polling conflicts.")
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "presets", if (zh) "UID 快捷预设" else "UID presets", if (zh) "选择标准测试卡 UID" else "Choose a standard test UID",
                                    listOf(
                                        YHostedListItem(if (zh) "测试 UID" else "Test UID", "01020304", icon = "edit"),
                                        YHostedListItem(if (zh) "7 字节 Ultralight (04A1B2C3D4E5F6)" else "7-byte UID (04A1B2C3D4E5F6)", icon = "edit"),
                                        YHostedListItem(if (zh) "10 字节扩展 UID (04A1B2C3D4E5F6070809)" else "10-byte extended UID (04A1B2C3D4E5F6070809)", icon = "edit")
                                    )
                                )
                            ),
                            onItemClick = { _, index ->
                                when (index) {
                                    0 -> {
                                        uid = "01020304"; sak = NfcCard.DEFAULT_SAK; atqa = NfcCard.DEFAULT_ATQA
                                        ui.update { it.copy(status = if (zh) "已选择 4 字节标准卡 UID" else "4-byte UID selected") }
                                    }
                                    1 -> {
                                        uid = "04A1B2C3D4E5F6"; sak = NfcCard.DEFAULT_SAK; atqa = NfcCard.DEFAULT_ATQA
                                        ui.update { it.copy(status = if (zh) "已选择 7 字节 Ultralight 卡 UID" else "7-byte UID selected") }
                                    }
                                    2 -> {
                                        uid = "04A1B2C3D4E5F6070809"; sak = NfcCard.DEFAULT_SAK; atqa = NfcCard.DEFAULT_ATQA
                                        ui.update { it.copy(status = if (zh) "已选择 10 字节扩展卡 UID" else "10-byte UID selected") }
                                    }
                                }
                            }
                        )
                        YHostedActionRow(if (zh) "编辑 UID / SAK / ATQA" else "Edit UID / SAK / ATQA", icon = "tune", value = "$uid · $sak · $atqa", onClick = { editConfig = true })
                        YHostedKeyValueRow(com.yagay.common.hosted.YHostedKeyValue("SAK", sak.ifBlank { "—" }))
                        YHostedKeyValueRow(com.yagay.common.hosted.YHostedKeyValue("ATQA", atqa.ifBlank { "—" }))
                        YSummary(if (zh) "NFC-A 配置预览" else "NFC-A profile preview")
                        YHostedJsonTreeView(profileJson)
                        YHostedActionRow(if (zh) "保存配置" else "Save settings", icon = "save", tone = YHostedTone.SUCCESS, onClick = {
                            if (emulateEnabled && emulateUid.isBlank()) emulateUid = uid
                            persistConfig()
                        })
                    }
                    YSection(if (zh) "危险操作" else "Danger zone") {
                        YHostedBanner(
                            text = if (zh) "清除测试 UID 或恢复默认设置会立即写入配置；模拟 UID 与当前卡参数将被清空。" else "Clearing the test UID or restoring defaults writes config immediately; emulation UID and card parameters are cleared.",
                            tone = YHostedTone.WARNING
                        )
                        YHostedActionRow(if (zh) "清除测试 UID" else "Clear test UID", icon = "close", tone = YHostedTone.DANGER, onClick = { confirmClearUid = true })
                        YHostedActionRow(if (zh) "恢复默认设置" else "Restore default settings", icon = "restore", tone = YHostedTone.WARNING, onClick = { confirmRestoreDefaults = true })
                    }
                    YSection(if (zh) "数据与备份" else "Data & backup") {
                        YSummary(if (zh) "门禁卡 JSON 导入与导出位于“门禁卡”页；插件配置备份与恢复可在概览页操作。" else "Card JSON import and export are on Cards; plugin configuration backup and restore are available from the overview.")
                    }
                }
                else -> Unit

            }
        }

        if (confirmClearUid) {
            YHostedConfirmDialog(
                title = if (zh) "清除测试 UID？" else "Clear test UID?",
                message = if (zh) "当前测试 UID 与选中卡记录会被清空，其他设置保持不变。" else "The current test UID and selected-card marker are cleared; other settings stay unchanged.",
                danger = true,
                onConfirm = {
                    confirmClearUid = false
                    uid = ""
                    patchConfig(mapOf("uidHex" to "", "selectedCard" to ""), zh) {
                        note(if (zh) "已清除测试 UID" else "Cleared test UID")
                        ui.update { it.copy(status = if (zh) "已清除测试 UID" else "Test UID cleared") }
                    }
                },
                onDismiss = { confirmClearUid = false }
            )
        }
        if (confirmRestoreDefaults) {
            YHostedConfirmDialog(
                title = if (zh) "恢复默认设置？" else "Restore default settings?",
                message = if (zh) "将关闭目标入口、读卡与 UID 模拟，并重置 NFC-A 默认参数与模拟 UID。" else "This disables the target entry, read mode and UID emulation, and resets NFC-A defaults and emulation UID.",
                danger = true,
                onConfirm = {
                    confirmRestoreDefaults = false
                    enabled = false
                    hceOnly = false
                    readMode = false
                    emulateEnabled = false
                    emulateUid = ""
                    uid = ""
                    sak = NfcCard.DEFAULT_SAK
                    atqa = NfcCard.DEFAULT_ATQA
                    patchConfig(mapOf(
                        "enabled" to false, "hceOnly" to false, "uidHex" to "", "sak" to NfcCard.DEFAULT_SAK,
                        "atqa" to NfcCard.DEFAULT_ATQA, "readMode" to false, "emulateEnabled" to false, "emulateUid" to ""
                    ), zh) {
                        ui.update { it.copy(status = if (zh) "已恢复默认设置" else "Default settings restored") }
                    }
                },
                onDismiss = { confirmRestoreDefaults = false }
            )
        }
        if (editEmulate) {
            YHostedPromptDialog(
                title = if (zh) "模拟 UID（十六进制）" else "Emulation UID (hex)",
                initial = emulateUid,
                hint = "01020304",
                onSave = { value ->
                    try {
                        emulateUid = NfcCard.normalizeUid(value)
                        ui.update { it.copy(status = if (zh) "已填入模拟 UID，请保存配置" else "Emulation UID loaded; press Save settings") }
                    } catch (_: Exception) { ui.update { it.copy(status = if (zh) "UID 无效" else "Invalid UID") } }
                    editEmulate = false
                },
                onDismiss = { editEmulate = false }
            )
        }
        if (editConfig) {
            YHostedFormDialog(
                title = if (zh) "编辑当前 NFC-A 参数" else "Edit current NFC-A profile",
                fields = listOf(
                    YHostedFormField("uid", if (zh) "UID（4/7/10 字节十六进制）" else "UID (4/7/10 bytes hex)", uid, hint = "01020304"),
                    YHostedFormField("sak", if (zh) "SAK（1 字节十六进制）" else "SAK (1 byte hex)", sak),
                    YHostedFormField("atqa", if (zh) "ATQA（2 字节十六进制）" else "ATQA (2 bytes hex)", atqa)
                ),
                onSave = { values ->
                    editConfig = false
                    try {
                        uid = NfcCard.normalizeUid(values["uid"].orEmpty())
                        sak = NfcCard.normalizedHex(values["sak"].orEmpty().ifBlank { NfcCard.DEFAULT_SAK }, 1)
                        atqa = NfcCard.normalizedHex(values["atqa"].orEmpty().ifBlank { NfcCard.DEFAULT_ATQA }, 2)
                        ui.update { it.copy(status = if (zh) "已填入当前配置，请点击保存配置" else "Profile loaded; press Save settings") }
                    } catch (_: Exception) {
                        ui.update { it.copy(status = if (zh) "NFC-A 参数无效" else "Invalid NFC-A profile") }
                    }
                },
                onDismiss = { editConfig = false }
            )
        }
        if (addCard || editCard != null) {
            val existing = editCard
            YHostedFormDialog(
                title = if (existing == null) (if (zh) "新增门禁卡" else "Add access card") else (if (zh) "编辑门禁卡" else "Edit access card"),
                fields = listOf(
                    YHostedFormField("name", if (zh) "卡片名称（最多 48 字符）" else "Card name (max 48 chars)", existing?.name() ?: (if (zh) "门禁卡" else "Access card")),
                    YHostedFormField("uid", if (zh) "UID（4/7/10 字节十六进制）" else "UID (4/7/10 bytes hex)", existing?.uid() ?: uid, hint = "01020304"),
                    YHostedFormField("sak", if (zh) "SAK（1 字节十六进制）" else "SAK (1 byte hex)", existing?.sak() ?: sak),
                    YHostedFormField("atqa", if (zh) "ATQA（2 字节十六进制）" else "ATQA (2 bytes hex)", existing?.atqa() ?: atqa)
                ),
                onSave = { values ->
                    addCard = false; editCard = null
                    saveCard(existing, values["name"].orEmpty(), values["uid"].orEmpty(), values["sak"].orEmpty(), values["atqa"].orEmpty(), zh)
                },
                onDismiss = { addCard = false; editCard = null }
            )
        }
        if (importJson) {
            YHostedPromptDialog(
                title = if (zh) "导入门禁卡 JSON" else "Import access cards JSON",
                hint = if (zh) "粘贴 NFC-A 配置或卡片数组 JSON" else "Paste NFC-A profile or cards array JSON",
                multiline = true,
                onSave = { raw -> importJson = false; importCards(raw, zh) },
                onDismiss = { importJson = false }
            )
        }
        exportJson?.let { json ->
            YHostedResultPanel(
                title = if (zh) "门禁卡 JSON" else "Access cards JSON",
                message = "",
                details = json,
                onDismiss = { exportJson = null },
                actions = listOf(
                    YHostedAction(if (zh) "复制" else "Copy", null, YHostedTone.ACCENT, true, Runnable {
                        try { pluginHost.writeClipboard("YNFC cards", json) } catch (_: SecurityException) { }
                        ui.update { it.copy(status = if (zh) "已复制门禁卡 JSON" else "Cards JSON copied") }
                    }),
                    YHostedAction(if (zh) "保存到文件夹" else "Save to folder", null, YHostedTone.ACCENT, true, Runnable {
                        saveJsonFile(json, zh)
                    })
                )
            )
        }
        cardActions?.let { chosen ->
            val actions = ArrayList<YHostedAction>()
            actions.add(YHostedAction(if (zh) "一键切换并应用" else "Switch and apply", "play", onClick = Runnable {
                cardActions = null
                uid = chosen.uid(); sak = chosen.sak(); atqa = chosen.atqa()
                applyCard(chosen, true, zh)
            }))
            actions.add(YHostedAction(if (zh) "仅填入字段" else "Load fields only", "edit", onClick = Runnable {
                cardActions = null
                uid = chosen.uid(); sak = chosen.sak(); atqa = chosen.atqa()
                applyCard(chosen, false, zh)
            }))
            actions.add(YHostedAction(if (zh) "编辑卡片" else "Edit card", "edit", onClick = Runnable {
                cardActions = null; editCard = chosen
            }))
            actions.add(YHostedAction(if (zh) "复制 UID" else "Copy UID", "copy", onClick = Runnable {
                cardActions = null
                try { pluginHost.writeClipboard("YNFC UID", chosen.uid()) } catch (_: SecurityException) { }
                ui.update { it.copy(status = if (zh) "已复制 UID" else "UID copied") }
            }))
            actions.add(YHostedAction(if (zh) "预览 NFC-A 配置" else "Preview NFC-A profile", "info", onClick = Runnable {
                cardActions = null
                try { ui.update { it.copy(profile = NfcProfile.encode(chosen), status = NfcProfile.encode(chosen)) } } catch (_: Exception) { }
            }))
            actions.add(YHostedAction(if (zh) "删除卡片" else "Delete card", "close", YHostedTone.DANGER, onClick = Runnable {
                cardActions = null; deleteTarget = chosen
            }))
            YHostedActionSheet(chosen.name(), actions, onDismiss = { cardActions = null })
        }
        deleteTarget?.let { chosen ->
            YHostedConfirmDialog(
                title = if (zh) "删除门禁卡？" else "Delete access card?",
                message = "${chosen.name()} · ${chosen.uid()}",
                danger = true,
                onConfirm = { deleteTarget = null; deleteCard(chosen, zh) },
                onDismiss = { deleteTarget = null }
            )
        }
    }
}
