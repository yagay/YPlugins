package com.yagay.yplugins.yminiguard

import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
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

/** Hosted YMiniGuard configuration plugin with media observation, diagnostics and host audits. system_server scope is strictly opt-in. */
class MiniGuardPlugin : com.yagay.common.compose.YHostedComposePlugin, SplittablePlugin {
    private data class UiState(
        val status: String = "",
        val mediaSummary: String = "",
        val sessionSummary: String = "",
        val sessions: List<String> = emptyList(),
        val diagText: String = "",
        val hostStatus: String = "",
        val log: List<String> = emptyList(),
        val pickApps: List<YHostedPickerOption> = emptyList()
    )

    private var services: YHostedServices? = null
    private var config: YConfigStore? = null
    private var worker: YTaskScope? = null
    private var common: YCommon? = null
    private var application: Context? = null
    private var mediaFeed: AutoCloseable? = null
    private var pendingExport: AutoCloseable? = null
    private var traceScope: CoroutineScope? = null
    private val traceSeen = LinkedHashSet<String>()
    private val observedMediaPackages = TreeSet<String>()
    private val recent = ArrayList<String>()
    private val mediaControllers = ArrayList<MediaController>()
    private val ui = MutableStateFlow(UiState())

    override fun start(application: Context, common: YCommon, access: YHostedPluginAccess): AutoCloseable =
        attach(application, HostedPluginHost("yminiguard", common, access, application))

    private lateinit var pluginHost: PluginHost

    override fun attach(application: Context, host: PluginHost): AutoCloseable {
        pluginHost = host
        pluginHost.log("INFO", "Plugin attached")

        this.application = application
        this.common = host.common
        services = host.services
        val schema = LinkedHashMap<String, Any>()
        schema["enabled"] = false
        schema["foreground"] = ""
        schema["background"] = ""
        schema["forceSupport"] = ""
        schema["mediaBridge"] = false
        schema["importanceTop"] = true
        schema["hasResumed"] = true
        schema["blockRemoveKill"] = true
        schema["oemFlexible"] = true
        schema["lockKeepAlive"] = true
        schema["lockKeepPackages"] = ""
        schema["diagnostics"] = false
        schema["diagnosticsStartedAt"] = 0L
        schema["autoReload"] = false
        schema["reloadSeq"] = 0L
        schema["lastError"] = ""
        config = services!!.config("yminiguard", schema)
        worker = YTaskScope("yminiguard", 1, 8)
        applyMediaBridge()
        refreshStatus(false)
        renderDiag(false)
        traceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        traceScope?.launch {
            while (isActive) {
                try { pollGuardTrace() } catch (_: Exception) { }
                delay(2500)
            }
        }
        return AutoCloseable { traceScope?.cancel(); stopMediaBridge(); cancelExport(); worker?.close() }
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

    @Synchronized
    private fun stopMediaBridge() {
        val old = mediaFeed
        mediaFeed = null
        if (old != null) try { old.close() } catch (_: Exception) { }
        synchronized(observedMediaPackages) { observedMediaPackages.clear() }
    }

    @Synchronized
    private fun applyMediaBridge() {
        stopMediaBridge()
        val svc = services ?: return
        val v = config?.snapshot()?.values() ?: return
        if (!v.flag("mediaBridge", false) || !svc.notificationListenerAuthorized()) return
        val bg = v.text("background", "")
        if (bg.isEmpty()) return
        val targets = TreeSet<String>()
        for (pkg in bg.split(",")) if (YPluginProtocol.validPackage(pkg)) targets.add(pkg)
        if (targets.isEmpty()) return
        try {
            mediaFeed = svc.subscribeNotifications(targets, false, false) { entry ->
                synchronized(observedMediaPackages) {
                    if (entry.event() == "posted") observedMediaPackages.add(entry.packageName())
                    else if (entry.event() == "removed") observedMediaPackages.remove(entry.packageName())
                }
            }
        } catch (_: RuntimeException) { mediaFeed = null }
    }

    private fun normalizePackages(raw: String): String {
        val list = TreeSet<String>()
        for (part in raw.split(Regex("[,;\\s]+"))) {
            if (part.isEmpty()) continue
            if (!YPluginProtocol.validPackage(part)) throw IllegalArgumentException("invalid package: $part")
            list.add(part)
        }
        val joined = list.joinToString(",")
        if (joined.length > 1024) throw IllegalArgumentException("package list exceeds 1024 chars")
        return joined
    }

    override fun targetHooks(): List<YHostedTargetSpec> {
        val v = config?.snapshot()?.values() ?: return emptyList()
        if (!v.flag("enabled", false)) return emptyList()
        val targetConfig = TreeMap<String, String>()
        targetConfig["enabled"] = "true"
        targetConfig["foreground"] = v.text("foreground", "")
        targetConfig["background"] = v.text("background", "")
        targetConfig["force.support"] = v.text("forceSupport", "")
        targetConfig["importance.top"] = v.flag("importanceTop", true).toString()
        targetConfig["has.resumed"] = v.flag("hasResumed", true).toString()
        targetConfig["block.remove.kill"] = v.flag("blockRemoveKill", true).toString()
        targetConfig["oem.flexible"] = v.flag("oemFlexible", true).toString()
        targetConfig["lock.keep"] = v.flag("lockKeepAlive", true).toString()
        targetConfig["lock.keep.packages"] = v.text("lockKeepPackages", "")
        targetConfig["auto.reload"] = v.flag("autoReload", false).toString()
        targetConfig["reload.seq"] = v.longValue("reloadSeq", 0L).toString()
        return listOf(YHostedTargetSpec("android", "system_server", MiniGuardTarget::class.java.name, targetConfig))
    }

    private fun observedList(): List<String> = synchronized(observedMediaPackages) { observedMediaPackages.toList() }

    private fun refreshStatus(zh: Boolean) {
        val svc = services ?: return
        val fallbackReady = MediaFallbackPolicy.shouldActivate(observedMediaPackages.size, false)
        val observed = observedList()
        val status = (if (zh) "通知监听：" else "Notification listener: ") +
            (if (svc.notificationListenerAuthorized()) (if (zh) "已授权" else "authorized") else (if (zh) "未授权" else "not authorized")) +
            (if (zh) " · 媒体桥接：" else " · Media bridge: ") + (if (mediaFeed != null) (if (zh) "运行中" else "active") else (if (zh) "未启用" else "off")) +
            (if (zh) " · 观察到活跃包：" else " · Observed active packages: ") + observed.size +
            (if (fallbackReady) (if (zh) "（回退候选）" else " (fallback candidate)") else "") +
            (if (observed.isEmpty()) "" else "\n" + observed.joinToString(", ")) +
            (if (zh) " · Root：" else " · Root: ") + rootLabel(svc.permissions().root(), zh)
        val media = (if (zh) "媒体桥接：" else "Media bridge: ") +
            (if (mediaFeed != null) (if (zh) "已订阅后台包通知" else "subscribed to background packages") else (if (zh) "未启用（需启用媒体桥接并授权通知监听）" else "inactive (enable media bridge and listener)")) +
            "\n" + (if (zh) "当前观察到活跃媒体通知的包：" else "Packages with active media notifications: ") +
            (if (observed.isEmpty()) (if (zh) "无" else "none") else observed.joinToString(", ")) +
            (if (observed.isEmpty()) "" else "\n" + (if (zh) "单包回退策略：" else "Single-package fallback: ") + (if (MediaFallbackPolicy.shouldActivate(observed.size, true)) (if (zh) "可触发" else "eligible") else (if (zh) "不触发" else "not eligible")))
        ui.update { it.copy(status = status, mediaSummary = media) }
    }

    private fun rootLabel(state: String, zh: Boolean): String = when (state) {
        "authorized" -> if (zh) "已授权" else "Authorized"
        "denied" -> if (zh) "未授权" else "Denied"
        "unknown" -> if (zh) "未检测" else "Not checked"
        else -> state
    }

    private fun saveLastError(message: String) {
        try {
            val current = config?.refresh() ?: return
            config?.patch(current.revision(), mapOf("lastError" to message.take(500)))
        } catch (_: Exception) { }
    }

    private fun renderDiag(zh: Boolean) {
        val svc = services ?: return
        val v = config?.snapshot()?.values() ?: return
        val on = v.flag("diagnostics", false)
        val started = v.longValue("diagnosticsStartedAt", 0L)
        val observed = observedList()
        val text = (if (zh) "诊断会话：" else "Diagnostics session: ") + (if (on) (if (zh) "采集中" else "collecting") else (if (zh) "未开启" else "off")) +
            (if (on && started > 0) (if (zh) " · 开始于 " else " · started ") + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(started)) else "") +
            "\n" + (if (zh) "Root：" else "Root: ") + rootLabel(svc.permissions().root(), zh) +
            (if (zh) " · 通知监听：" else " · Listener: ") + (if (svc.notificationListenerAuthorized()) (if (zh) "已授权" else "authorized") else (if (zh) "未授权" else "not authorized")) +
            (if (zh) " · 活跃媒体包：" else " · Active media: ") + observed.size +
            (if (v.text("lastError", "").isBlank()) "" else "\n" + (if (zh) "最近错误：" else "Last error: ") + v.text("lastError", ""))
        ui.update { it.copy(diagText = text) }
    }

    private fun loadAppsForPicker(context: Context, zh: Boolean) {
        val scope = worker ?: return
        try {
            scope.submit {
                val pm = context.packageManager
                val self = context.packageName
                val entries = ArrayList<YHostedPickerOption>()
                for (info in pm.getInstalledApplications(0)) {
                    if (info.packageName == self || info.packageName == "android" || info.packageName == "com.android.systemui") continue
                    entries.add(YHostedPickerOption(info.packageName, "${pm.getApplicationLabel(info)} (${info.packageName})", "", "", false))
                }
                entries.sortWith(compareBy({ it.label.lowercase(Locale.ROOT) }, { it.id }))
                ui.update { it.copy(pickApps = entries) }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun saveSettings(zh: Boolean, changes: Map<String, Any>, foreground: String, background: String, forceSupport: String) {
        val scope = worker ?: return
        val store = config ?: return
        val svc = services ?: return
        val fg: String
        val bg: String
        val fs: String
        try {
            fg = normalizePackages(foreground); bg = normalizePackages(background); fs = normalizePackages(forceSupport)
        } catch (_: IllegalArgumentException) {
            ui.update { it.copy(status = if (zh) "包名无效或超过长度上限 (1024)" else "Invalid package name or list exceeds 1024 chars") }
            return
        }
        val all = LinkedHashMap(changes)
        all["foreground"] = fg; all["background"] = bg; all["forceSupport"] = fs
        try {
            scope.submit {
                try {
                    val current = store.refresh()
                    if (store.patch(current.revision(), all) == YConfigStore.Result.STALE) throw IllegalStateException("settings busy")
                    applyMediaBridge()
                    if (svc.capabilityGranted("host_events")) svc.events().publish("yminiguard", YHostedTargetContext.REFRESH_TOPIC, "changed")
                    note(if (zh) "保存配置" else "Saved settings")
                    ui.update { it.copy(status = if (zh) "已保存；请在 YPlugs 检查作用域状态" else "Saved; check scope status in YPlugs") }
                    refreshStatus(zh)
                } catch (_: Exception) { ui.update { it.copy(status = if (zh) "保存失败" else "Save failed") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun refreshSessions(context: Context, zh: Boolean) {
        mediaControllers.clear()
        val labels = ArrayList<String>()
        try {
            val manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager ?: throw IllegalStateException("no manager")
            val active = manager.getActiveSessions(null)
            for (controller in active) {
                if (controller == null) continue
                mediaControllers.add(controller)
                var title = "—"
                var artist = "—"
                var state = "—"
                val metadata = controller.metadata
                if (metadata != null) {
                    title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE) ?: metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: "—"
                    artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST) ?: "—"
                }
                val queueSize = runCatching { controller.queue?.size ?: 0 }.getOrDefault(0)
                val duration = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
                val hasArt = runCatching { metadata?.containsKey(MediaMetadata.METADATA_KEY_ALBUM_ART) == true || metadata?.containsKey(MediaMetadata.METADATA_KEY_ART) == true }.getOrDefault(false)
                val album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: "—"
                val playback = controller.playbackState
                if (playback != null) state = when (playback.state) {
                    PlaybackState.STATE_PLAYING -> if (zh) "播放中" else "playing"
                    PlaybackState.STATE_PAUSED -> if (zh) "已暂停" else "paused"
                    PlaybackState.STATE_BUFFERING -> if (zh) "缓冲中" else "buffering"
                    PlaybackState.STATE_STOPPED -> if (zh) "已停止" else "stopped"
                    else -> "state ${playback.state}"
                }
                labels.add("${title.ifBlank { controller.packageName }} — ${artist.ifBlank { "—" }}\n${controller.packageName} · $state · album=$album · duration=${duration / 1000}s · queue=$queueSize · artwork=$hasArt")
            }
            val summary = if (labels.isEmpty()) (if (zh) "当前没有活跃媒体会话" else "No active media sessions")
            else (if (zh) "活跃媒体会话：" else "Active media sessions: ") + labels.size
            ui.update { it.copy(sessions = labels, sessionSummary = summary) }
        } catch (_: SecurityException) {
            ui.update { it.copy(sessionSummary = if (zh) "无法读取媒体会话：需要通知监听权限或媒体控制权限" else "Media sessions unavailable: notification listener or media control permission required") }
        } catch (error: Exception) {
            ui.update { it.copy(sessionSummary = (if (zh) "读取媒体会话失败：" else "Media session read failed: ") + error.javaClass.simpleName) }
        }
    }

    private fun controlMedia(index: Int, action: String, zh: Boolean) {
        val controller = mediaControllers.getOrNull(index) ?: return
        try {
            when (action) {
                "play" -> controller.transportControls.play()
                "pause" -> controller.transportControls.pause()
                "prev" -> controller.transportControls.skipToPrevious()
                "next" -> controller.transportControls.skipToNext()
                "stop" -> controller.transportControls.stop()
                "rewind" -> controller.transportControls.seekTo(((controller.playbackState?.position ?: 0L) - 10_000L).coerceAtLeast(0L))
                "forward" -> controller.transportControls.seekTo((controller.playbackState?.position ?: 0L) + 10_000L)
                "restore" -> {
                    val launch = application?.packageManager?.getLaunchIntentForPackage(controller.packageName)
                    if (launch != null) application?.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                "copy" -> {
                    val metadata = controller.metadata
                    val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "—"
                    val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: "—"
                    val info = "${controller.packageName}\n$title — $artist"
                    try { pluginHost.writeClipboard("YMiniGuard media", info) } catch (_: SecurityException) { }
                    ui.update { it.copy(status = if (zh) "已复制媒体会话信息" else "Media session info copied") }
                }
            }
            note((if (zh) "媒体控制：" else "Media control: ") + action + " · " + controller.packageName)
        } catch (error: Exception) {
            ui.update { it.copy(status = if (zh) "媒体控制失败" else "Media control failed") }
            saveLastError("media control: " + error.javaClass.simpleName)
        }
    }

    private fun writeDocument(tree: Uri, mime: String, name: String, data: ByteArray) {
        val app = application ?: throw IOException("no application")
        val svc = services ?: throw IOException("no services")
        val root = svc.openTree(app, tree).root()
        val resolver = app.contentResolver
        if (resolver.persistedUriPermissions.none { tree == it.uri && it.isWritePermission }) throw IOException("write grant unavailable")
        val document = android.provider.DocumentsContract.createDocument(resolver, root, mime, name) ?: throw IOException("document unavailable")
        resolver.openOutputStream(document, "w")?.use { it.write(data) } ?: throw IOException("stream unavailable")
    }

    private fun pollGuardTrace() {
        val svc = services ?: return
        if (svc.permissions().root() != "authorized") return
        val result = runCatching { svc.runRoot("logcat -d -t 200 -s YGuardTrace:I", 6, 64 * 1024, false) }.getOrNull() ?: return
        if (!result.ok()) return
        val added = ArrayList<String>()
        for (line in result.output().lineSequence()) {
            val start = line.indexOf('{')
            if (start < 0 || !line.contains("YGuardTrace")) continue
            val json = runCatching { JSONObject(line.substring(start)) }.getOrNull() ?: continue
            val key = json.optString("pkg") + "|" + json.optString("type") + "|" + json.optString("event") + "|" + json.optLong("ts")
            synchronized(traceSeen) {
                if (!traceSeen.add(key)) continue
                if (traceSeen.size > 1000) { val it = traceSeen.iterator(); it.next(); it.remove() }
            }
            val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(json.optLong("ts", System.currentTimeMillis())))
            added.add("$stamp  [target] ${json.optString("type")} · ${json.optString("event")} · ${json.optString("detail").take(200)}")
        }
        if (added.isNotEmpty()) {
            synchronized(recent) {
                for (line in added) recent.add(0, line)
                while (recent.size > 48) recent.removeAt(recent.size - 1)
            }
            ui.update { it.copy(log = synchronized(recent) { recent.toList() }) }
        }
    }

    private fun audioUidDiagnostics(zh: Boolean) {
        val scope = worker ?: return
        val svc = services ?: return
        try {
            scope.submit {
                val text = if (svc.permissions().root() != "authorized") {
                    if (zh) "Root 未授权，无法读取系统音频 UID 状态" else "Root not authorized for system audio UID state"
                } else {
                    val result = runCatching { svc.runRoot("dumpsys audio 2>/dev/null | head -n 400", 12, 96 * 1024, false) }.getOrNull()
                    if (result?.ok() != true) (if (zh) "读取音频状态失败：" else "Audio state failed: ") + result?.status()
                    else {
                        val raw = result.output()
                        val usages = Regex("uid[:= ]+(\\d+)[^\\n]*?(?:usage|USAGE)[: =]+([A-Z_0-9]+)", RegexOption.IGNORE_CASE)
                            .findAll(raw).joinToString(",") { it.groupValues[1] + ":" + it.groupValues[2] }
                        val out = StringBuilder()
                        out.append(if (zh) "系统音频 UID 观察\n" else "System audio UID observer\n")
                        out.append("uidUsages=").append(usages.take(800)).append("\n")
                        val targets = LinkedHashSet<String>()
                        for (rawList in listOf(config?.snapshot()?.values()?.text("background", "") ?: "", config?.snapshot()?.values()?.text("foreground", "") ?: "")) {
                            for (pkg in rawList.split(',', ';', ' ', '\t', '\n')) if (pkg.isNotBlank()) targets.add(pkg.trim())
                        }
                        for (pkg in targets.take(20)) {
                            val uid = try { application?.packageManager?.getApplicationInfo(pkg, 0)?.uid ?: -1 } catch (_: Exception) { -1 }
                            if (uid >= 10000) {
                                val decision = YMiniAudioUidPolicy.decision("partial", usages, 0, uid)
                                out.append(pkg).append(" uid=").append(uid).append(" active=").append(decision == YMiniAudioUidPolicy.ACTIVE).append("\n")
                            }
                        }
                        out.append("\n").append(raw.take(3000))
                        out.toString()
                    }
                }
                ui.update { it.copy(hostStatus = text.take(6000)) }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(hostStatus = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun reloadTarget(zh: Boolean) {
        val scope = worker ?: return
        val store = config ?: return
        val svc = services ?: return
        try {
            scope.submit {
                try {
                    val current = store.refresh()
                    val next = current.values().longValue("reloadSeq", 0L) + 1L
                    store.patch(current.revision(), mapOf("reloadSeq" to next))
                    if (svc.capabilityGranted("host_events")) svc.events().publish("yminiguard", YHostedTargetContext.REFRESH_TOPIC, "reload")
                    val response = if (svc.capabilityGranted("target_process")) {
                        pluginHost.call("guard.scope", JSONObject().put("action", "reload"))
                    } else JSONObject().put("status", "SKIPPED")
                    note((if (zh) "热重载序列 " else "Reload seq ") + next + " · " + response.optString("status"))
                    ui.update { it.copy(status = (if (zh) "已热重载目标配置" else "Target reload requested") + " · seq=" + next + " · " + response.optString("status")) }
                } catch (_: Exception) { ui.update { it.copy(status = if (zh) "热重载失败" else "Reload failed") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun hostAudit(packages: List<String>, zh: Boolean) {
        val scope = worker ?: return
        val svc = services ?: return
        try {
            scope.submit {
                val out = StringBuilder()
                for (pkg in packages) {
                    if (out.length > 3600) { out.append("\n…"); break }
                    val response = pluginHost.call("guard.state_audit", JSONObject().put("action", "audit").put("package", pkg))
                    out.append("== ").append(pkg).append('\n')
                        .append(if (response.optBoolean("ok")) response.optString("output", "") else response.optString("status") + " " + response.optString("reason"))
                        .append('\n')
                }
                ui.update { it.copy(hostStatus = out.toString().take(4000)) }
                note((if (zh) "审计 " else "Audited ") + packages.size + (if (zh) " 个包" else " package(s)"))
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(hostStatus = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun hostDiagnostics(zh: Boolean) {
        val scope = worker ?: return
        val svc = services ?: return
        ui.update { it.copy(hostStatus = if (zh) "正在采集宿主诊断…" else "Collecting host diagnostics…") }
        try {
            scope.submit {
                val out = StringBuilder()
                try {
                    val result = svc.runRoot(
                        "echo '=== media_session ==='; dumpsys media_session 2>/dev/null | head -n 200; " +
                            "echo '=== audio ==='; dumpsys audio 2>/dev/null | head -n 140; " +
                            "echo '=== processes ==='; ps -A -o PID,PPID,UID,RSS,NAME | grep -iE 'media|audio' | head -n 60",
                        20, 96 * 1024, false)
                    out.append(if (result.ok()) result.output() else "status=${result.status()}\n")
                } catch (error: RuntimeException) { out.append("collector failed: ").append(error.javaClass.simpleName).append("\n") }
                ui.update { it.copy(hostStatus = out.toString().take(6000)) }
                note(if (zh) "运行宿主媒体诊断" else "Ran host media diagnostics")
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(hostStatus = if (zh) "任务繁忙" else "Busy") } }
    }

    @Composable
    override fun YHostedContent(access: YHostedPluginAccess) {
        PluginContent(pluginHost)
    }

    override fun diagnosticSnapshot(): String = boundDiagnosticSnapshot(buildString {
        appendLine("YMiniGuard diagnostic snapshot")
        val state = ui.value
        appendLine("status=" + state.status)
        appendLine("mediaSummary=" + state.mediaSummary)
        appendLine("sessionSummary=" + state.sessionSummary)
        appendLine("hostStatus=" + state.hostStatus)
        appendLine("mediaBridgeActive=" + (mediaFeed != null))
        appendLine("observedMedia=" + synchronized(observedMediaPackages) { observedMediaPackages.joinToString(",") })
        try {
            appendLine("config=" + JSONObject(config?.snapshot()?.values()?.snapshot() ?: emptyMap<String, Any>()).toString(2))
        } catch (_: Exception) { appendLine("config=(unavailable)") }
        if (state.diagText.isNotBlank()) {
            appendLine("diagnosticText:")
            appendLine(state.diagText)
        }
        appendLine("recentOperations:")
        synchronized(recent) { for (line in recent) appendLine(line) }
    })

    private val backupRuntimeKeys = setOf("hasResumed", "diagnosticsStartedAt", "reloadSeq", "lastError")

    override fun backupData(): String =
        PluginBackup.create("yminiguard", config, excludeKeys = backupRuntimeKeys)

    override fun restoreData(backup: String): String = try {
        val payload = PluginBackup.payload(backup, "yminiguard")
        val changed = PluginBackup.restoreConfig(payload, config, excludeKeys = backupRuntimeKeys)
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
        var enabled by rememberSaveable { mutableStateOf(initial?.flag("enabled", false) ?: false) }
        var mediaBridge by rememberSaveable { mutableStateOf(initial?.flag("mediaBridge", false) ?: false) }
        var importanceTop by rememberSaveable { mutableStateOf(initial?.flag("importanceTop", true) ?: true) }
        var hasResumed by rememberSaveable { mutableStateOf(initial?.flag("hasResumed", true) ?: true) }
        var blockRemoveKill by rememberSaveable { mutableStateOf(initial?.flag("blockRemoveKill", true) ?: true) }
        var oemFlexible by rememberSaveable { mutableStateOf(initial?.flag("oemFlexible", true) ?: true) }
        var lockKeepAlive by rememberSaveable { mutableStateOf(initial?.flag("lockKeepAlive", true) ?: true) }
        var lockKeepPackages by rememberSaveable { mutableStateOf(initial?.text("lockKeepPackages", "") ?: "") }
        var autoReload by rememberSaveable { mutableStateOf(initial?.flag("autoReload", false) ?: false) }
        var diagnostics by rememberSaveable { mutableStateOf(initial?.flag("diagnostics", false) ?: false) }
        var foreground by rememberSaveable { mutableStateOf(initial?.text("foreground", "") ?: "") }
        var background by rememberSaveable { mutableStateOf(initial?.text("background", "") ?: "") }
        var forceSupport by rememberSaveable { mutableStateOf(initial?.text("forceSupport", "") ?: "") }
        var auditPkg by rememberSaveable { mutableStateOf("") }
        var editImport by remember { mutableStateOf(false) }
        var editPackages by remember { mutableStateOf<String?>(null) }
        var pickerTarget by remember { mutableStateOf<String?>(null) }
        var sessionActions by remember { mutableStateOf<Int?>(null) }
        var confirmRestoreDefaults by remember { mutableStateOf(false) }

        fun tr(en: String, cn: String) = if (zh) cn else en

        fun rootStateLabel(state: String): String = when (state) {
            "authorized" -> tr("Authorized", "已授权")
            "denied" -> tr("Denied", "未授权")
            "unknown" -> tr("Not checked", "未检测")
            else -> state
        }

        fun saveAll() {
            saveSettings(zh, mapOf(
                "enabled" to enabled, "mediaBridge" to mediaBridge, "importanceTop" to importanceTop,
                "hasResumed" to hasResumed, "blockRemoveKill" to blockRemoveKill, "oemFlexible" to oemFlexible,
                "lockKeepAlive" to lockKeepAlive, "autoReload" to autoReload,
                "lockKeepPackages" to lockKeepPackages
            ), foreground, background, forceSupport)
        }

        fun importConfig(raw: String) {
            try {
                val imported = JSONObject(raw.trim())
                enabled = imported.optBoolean("enabled", enabled)
                mediaBridge = imported.optBoolean("mediaBridge", mediaBridge)
                importanceTop = imported.optBoolean("importanceTop", importanceTop)
                hasResumed = imported.optBoolean("hasResumed", hasResumed)
                blockRemoveKill = imported.optBoolean("blockRemoveKill", blockRemoveKill)
                oemFlexible = imported.optBoolean("oemFlexible", oemFlexible)
                lockKeepAlive = imported.optBoolean("lockKeepAlive", lockKeepAlive)
                lockKeepPackages = normalizePackages(imported.optString("lockKeepPackages", lockKeepPackages))
                autoReload = imported.optBoolean("autoReload", autoReload)
                foreground = normalizePackages(imported.optString("foreground", foreground))
                background = normalizePackages(imported.optString("background", background))
                forceSupport = normalizePackages(imported.optString("forceSupport", forceSupport))
                ui.update { it.copy(status = tr("Imported fields loaded; press Save settings", "已填入导入配置，请点击保存配置")) }
            } catch (_: Exception) { ui.update { it.copy(status = tr("Invalid config JSON", "配置 JSON 无效")) } }
        }

        val navItems = listOf(
            YHostedNavItem("0", tr("Overview", "概览"), "home"),
            YHostedNavItem("1", tr("Settings", "设置"), "settings"),
            YHostedNavItem("2", tr("Apps", "受保护应用"), "apps"),
            YHostedNavItem("3", tr("Media", "媒体"), "play"),
            YHostedNavItem("4", tr("Diagnostics & host", "诊断与宿主"), "search"),
        )
        fun packageCount(raw: String): Int = raw.split(',', ';', ' ', '\t', '\n').count { it.isNotBlank() }
        val guardCount = listOf(enabled, mediaBridge, importanceTop, hasResumed, blockRemoveKill, oemFlexible, lockKeepAlive, autoReload).count { it }
        val rootState = services?.permissions()?.root() ?: "unknown"
        val rootStateText = rootStateLabel(rootState)
        val configJson = JSONObject()
            .put("enabled", enabled)
            .put("mediaBridge", mediaBridge)
            .put("importanceTop", importanceTop)
            .put("hasResumed", hasResumed)
            .put("blockRemoveKill", blockRemoveKill)
            .put("oemFlexible", oemFlexible)
            .put("lockKeepAlive", lockKeepAlive)
            .put("lockKeepPackages", lockKeepPackages)
            .put("autoReload", autoReload)
            .put("foreground", foreground)
            .put("background", background)
            .put("forceSupport", forceSupport)
            .toString(2)

        YHostedNavigationShell(navItems, tab.toString(), onSelect = { tab = it.id.toInt() }) {
            when (tab) {
                0 -> YPage {
                    YSection(tr("Quick guard switches", "快捷守护开关")) {
                        YHostedSwitchRow(tr("Enable system_server guard", "启用 system_server 守护"), enabled, { enabled = it })
                        YHostedSwitchRow(tr("Enable media bridge (requires listener)", "启用媒体桥接（需通知权限）"), mediaBridge, { mediaBridge = it })
                        YHostedSwitchRow(tr("Boost process importance (TOP)", "提升进程重要性 (TOP)"), importanceTop, { importanceTop = it })
                        YHostedSwitchRow(tr("Preserve resumed state", "保持 Resumed 状态"), hasResumed, { hasResumed = it })
                        YHostedSwitchRow(tr("Block swipe-remove kill", "阻止划卡杀进程"), blockRemoveKill, { blockRemoveKill = it })
                        YHostedSwitchRow(tr("OEM flexible-window blacklist bypass", "OEM 小窗黑名单绕过"), oemFlexible, { oemFlexible = it })
                        YHostedSwitchRow(tr("Keep foreground window alive on lock screen", "锁屏保持前台/小窗可见"), lockKeepAlive, { lockKeepAlive = it })
                        YHostedSwitchRow(tr("Auto hot-reload target on config change", "配置变更自动热重载目标"), autoReload, { autoReload = it })
                    }
                    val evidence = PluginStatusHost.evidence(context, "yminiguard")
                    val now = System.currentTimeMillis()
                    val guardObserved = PluginStatusHost.observed(evidence, listOf("guard_ready", "guard_installed"), now)
                    val lockObserved = PluginStatusHost.observed(evidence, listOf("lock_prearm", "keyguard_prearm"), now)
                    val listenerAuthorized = services?.notificationListenerAuthorized() == true
                    val mediaActive = mediaFeed != null
                    val lastError = config?.snapshot()?.values()?.text("lastError", "") ?: ""
                    val protectedCount = packageCount(foreground) + packageCount(background) + packageCount(forceSupport)
                    val overall = when {
                        !enabled -> PluginStatusState.OFF
                        guardObserved -> PluginStatusState.VERIFIED
                        else -> PluginStatusState.READY
                    }
                    val summary = when (overall) {
                        PluginStatusState.OFF -> tr("system_server guard is disabled", "system_server 守护未启用")
                        PluginStatusState.VERIFIED -> tr("system_server reported guard hooks ready", "system_server 已报告守护 Hook 就绪")
                        else -> tr("Guard options are saved; waiting for target evidence", "守护选项已保存，等待目标运行证据")
                    }
                    PluginStatusOverview(
                        model = PluginStatusModel(
                            title = tr("Runtime status", "运行状态"),
                            summary = summary,
                            state = overall,
                            stateDetail = tr(
                                "$guardCount of 8 options · $protectedCount protected package(s)",
                                "已启用 $guardCount/8 项 · 保护 $protectedCount 个包名"
                            ),
                            features = listOf(
                                PluginFeatureStatus(
                                    "guard",
                                    tr("system_server keep-alive guard", "system_server 保活守护"),
                                    when {
                                        !enabled -> PluginStatusState.OFF
                                        guardObserved -> PluginStatusState.VERIFIED
                                        else -> PluginStatusState.READY
                                    },
                                    when {
                                        !enabled -> tr("Enable the guard in settings", "请在设置中启用守护")
                                        guardObserved -> tr("Observed guard_ready / guard_installed", "已观察到 guard_ready / guard_installed")
                                        else -> tr("Waiting for a scoped system_server target", "等待作用域内 system_server 目标")
                                    }
                                ),
                                PluginFeatureStatus(
                                    "lock",
                                    tr("Lock-screen keep-alive", "锁屏保活"),
                                    when {
                                        !lockKeepAlive -> PluginStatusState.OFF
                                        lockObserved -> PluginStatusState.VERIFIED
                                        else -> PluginStatusState.READY
                                    },
                                    when {
                                        !lockKeepAlive -> tr("Disabled", "已关闭")
                                        lockObserved -> tr("Observed lock-screen prearm event", "已观察到锁屏预置事件")
                                        else -> tr("Waiting for lock-screen evidence", "等待锁屏运行证据")
                                    }
                                ),
                                PluginFeatureStatus(
                                    "media",
                                    tr("Media bridge", "媒体桥接"),
                                    when {
                                        !mediaBridge -> PluginStatusState.OFF
                                        !listenerAuthorized -> PluginStatusState.NEEDS_SETUP
                                        mediaActive -> PluginStatusState.READY
                                        else -> PluginStatusState.PARTIAL
                                    },
                                    when {
                                        !mediaBridge -> tr("Disabled", "已关闭")
                                        !listenerAuthorized -> tr("Requires notification listener authorization", "需通知监听授权")
                                        mediaActive -> tr("Listening for background package notifications", "正在订阅后台包通知")
                                        else -> tr("Enabled; listener is not active yet", "已启用，监听尚未激活")
                                    }
                                ),
                                PluginFeatureStatus(
                                    "diagnostics",
                                    tr("Diagnostics session", "诊断会话"),
                                    if (diagnostics) PluginStatusState.READY else PluginStatusState.OFF,
                                    if (diagnostics) tr("Diagnostic collection is enabled", "诊断采集已开启") else tr("Disabled", "已关闭")
                                )
                            ),
                            groups = listOf(
                                PluginStatusGroup(
                                    "policy",
                                    tr("Keep-alive policy", "保活策略"),
                                    tr("$guardCount of 8 options · $protectedCount package(s)", "$guardCount/8 项 · $protectedCount 个包名"),
                                    listOf(
                                        PluginStatusRow(
                                            tr("Guard", "守护状态"),
                                            if (enabled) tr("Enabled", "已启用") else tr("Disabled", "已关闭"),
                                            tr("system_server entry", "system_server 入口"),
                                            if (enabled) YHostedTone.SUCCESS else YHostedTone.NEUTRAL
                                        ),
                                        PluginStatusRow(
                                            tr("Enabled options", "已启用选项"),
                                            "$guardCount/8",
                                            tr("importance, resumed, remove-kill, flexible, lock, reload", "优先级、Resumed、防划卡、小窗、锁屏、重载"),
                                            YHostedTone.ACCENT
                                        ),
                                        PluginStatusRow(
                                            tr("Foreground packages", "前台保活包名"),
                                            packageCount(foreground).toString(),
                                            tr("Foreground keep-alive", "前台保活"),
                                            YHostedTone.INFO
                                        ),
                                        PluginStatusRow(
                                            tr("Background packages", "后台保活包名"),
                                            packageCount(background).toString(),
                                            tr("Background keep-alive", "后台保活"),
                                            YHostedTone.INFO
                                        ),
                                        PluginStatusRow(
                                            tr("Force-support packages", "强制支持包名"),
                                            packageCount(forceSupport).toString(),
                                            tr("OEM force support", "OEM 强制支持"),
                                            YHostedTone.INFO
                                        )
                                    )
                                ),
                                PluginStatusGroup(
                                    "runtime",
                                    tr("Plugin runtime", "插件运行状态"),
                                    state.status.lineSequence().firstOrNull().orEmpty(),
                                    listOf(
                                        PluginStatusRow(
                                            "Root",
                                            rootStateText,
                                            tr("Supplied by the YPlugs host", "由 YPlugs 宿主提供"),
                                            if (rootState == "authorized") YHostedTone.SUCCESS else YHostedTone.WARNING
                                        ),
                                        PluginStatusRow(
                                            tr("Notification listener", "通知监听"),
                                            if (listenerAuthorized) tr("Authorized", "已授权") else tr("Not authorized", "未授权"),
                                            if (mediaActive) tr("Media feed active", "媒体订阅运行中") else tr("Media feed inactive", "媒体订阅未激活"),
                                            if (listenerAuthorized) YHostedTone.SUCCESS else YHostedTone.WARNING
                                        ),
                                        PluginStatusRow(
                                            tr("Media observation", "媒体观察"),
                                            if (state.mediaSummary.isBlank()) tr("Not refreshed", "尚未刷新") else tr("Available", "已更新"),
                                            state.mediaSummary.lineSequence().take(2).joinToString(" · "),
                                            if (state.mediaSummary.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO
                                        ),
                                        PluginStatusRow(
                                            tr("Media sessions", "媒体会话"),
                                            state.sessions.size.toString(),
                                            state.sessionSummary,
                                            if (state.sessions.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.INFO
                                        ),
                                        PluginStatusRow(
                                            tr("Last error", "最近错误"),
                                            lastError.ifBlank { tr("None", "无") },
                                            tr("Stored in plugin config", "记录在插件配置中"),
                                            if (lastError.isBlank()) YHostedTone.NEUTRAL else YHostedTone.DANGER
                                        ),
                                        PluginStatusRow(
                                            tr("Host audit", "宿主审计"),
                                            if (state.hostStatus.isBlank()) "—" else tr("Available", "有输出"),
                                            state.hostStatus.lineSequence().take(2).joinToString(" · "),
                                            if (state.hostStatus.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO
                                        ),
                                        PluginStatusRow(
                                            tr("Recent status", "最近状态"),
                                            state.status.lineSequence().firstOrNull().orEmpty().ifBlank { "—" },
                                            state.status.lineSequence().drop(1).take(2).joinToString(" · "),
                                            if (state.status.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO
                                        )
                                    )
                                )
                            ),
                            metrics = listOf(
                                PluginStatusMetric(tr("Guard options", "守护选项"), "$guardCount/8", tr("Enabled keep-alive switches", "已启用保活开关"), YHostedTone.ACCENT),
                                PluginStatusMetric(tr("Protected packages", "受保护包名"), protectedCount.toString(), tr("Foreground / background / force", "前台 / 后台 / 强制支持"), YHostedTone.INFO),
                                PluginStatusMetric(tr("Lock-keep packages", "锁屏保活包名"), if (lockKeepPackages.isBlank()) tr("All foreground", "全部前台") else packageCount(lockKeepPackages).toString(), tr("Lock-screen keep-alive", "锁屏保活"), YHostedTone.INFO),
                                PluginStatusMetric(tr("Media sessions", "媒体会话"), state.sessions.size.toString(), tr("Active media sessions", "当前活跃媒体会话"), YHostedTone.SUCCESS),
                                PluginStatusMetric(tr("Diagnostic text", "诊断文本"), state.diagText.length.toString(), tr("Characters captured", "已采集字符"), YHostedTone.NEUTRAL),
                                PluginStatusMetric(tr("Last error", "最近错误"), lastError.ifBlank { tr("None", "无") }, tr("Stored in plugin config", "记录在插件配置中"), if (lastError.isBlank()) YHostedTone.NEUTRAL else YHostedTone.DANGER)
                            ),
                        ),
                        zh = zh,
                        pluginId = "yminiguard",
                        onRefresh = { refreshStatus(zh) }
                    )
                }
                1 -> YPage {
                    YSection(tr("Configuration actions", "配置操作")) {
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "actions", tr("Guard configuration", "守护配置"), tr("Save, reload, copy and import", "保存、重载、复制与导入"),
                                    listOf(
                                        YHostedListItem(tr("Reload target config (increment sequence)", "重载目标配置（递增序列）"), tr("Notify target process to reload", "通知目标进程热重载"), icon = "refresh"),
                                        YHostedListItem(tr("Copy config JSON", "复制配置 JSON"), tr("Copy current config", "复制当前配置到剪贴板"), icon = "copy"),
                                        YHostedListItem(tr("Import config JSON", "导入配置 JSON"), tr("Import from JSON", "从 JSON 粘贴导入"), icon = "upload"),
                                        YHostedListItem(tr("Restore default settings", "恢复默认设置"), tr("Reset guard switches and package lists", "重置守护开关与包名列表"), icon = "restore", badgeTone = YHostedTone.WARNING)
                                    )
                                )
                            ),
                            onItemClick = { _, index ->
                                when (index) {
                                    0 -> worker?.submit {
                                        try {
                                            val current = config!!.refresh()
                                            val next = current.values().longValue("reloadSeq", 0L) + 1L
                                            config!!.patch(current.revision(), mapOf("reloadSeq" to next))
                                            if (services?.capabilityGranted("host_events") == true) services?.events()?.publish("yminiguard", YHostedTargetContext.REFRESH_TOPIC, "reload")
                                            if (services?.capabilityGranted("target_process") == true) pluginHost.call("guard.scope", JSONObject().put("action", "reload"))
                                            note((if (zh) "重载目标配置序列 " else "Reload target sequence ") + next)
                                            ui.update { it.copy(status = (if (zh) "已递增重载序列：" else "Reload sequence incremented: ") + next) }
                                        } catch (_: Exception) { ui.update { it.copy(status = tr("Reload failed", "重载失败")) } }
                                        null
                                    }
                                    1 -> {
                                        try {
                                            val snapshot = config?.snapshot()?.values()?.snapshot() ?: emptyMap<String, Any>()
                                            try { pluginHost.writeClipboard("YMiniGuard", JSONObject(snapshot).toString(2)) } catch (_: SecurityException) { }
                                            ui.update { it.copy(status = tr("Config JSON copied", "已复制配置 JSON")) }
                                        } catch (_: Exception) { ui.update { it.copy(status = tr("Copy failed", "复制失败")) } }
                                    }
                                    2 -> editImport = true
                                    3 -> confirmRestoreDefaults = true
                                }
                            }
                        )
                    }
                    YSection(tr("Save guard settings", "保存守护设置")) {
                        YHostedActionRow(tr("Save settings", "保存配置"), summary = tr("Persist all guard options and package lists", "写入全部守护选项与包名列表"), icon = "save", tone = YHostedTone.SUCCESS, onClick = { saveAll() })
                    }
                    YSection(tr("System access", "系统访问")) {
                        YHostedActionRow(tr("Open notification listener settings", "打开通知监听设置"), icon = "settings", onClick = {
                            if (!pluginHost.openSystemSettings(context, "notification_listener")) {
                                ui.update { it.copy(status = tr("Cannot open settings", "无法打开设置")) }
                            }
                        })
                    }                }
                2 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(tr("Foreground / mini-window packages", "前台/小窗保活包名")) {
                        YHostedActionRow(tr("Edit foreground packages", "编辑前台包名"), icon = "edit", value = if (foreground.isBlank()) tr("none", "无") else packageCount(foreground).toString() + tr(" package(s)", " 个"), onClick = { editPackages = "foreground" })
                        YHostedActionRow(tr("Append installed app to foreground", "从已安装应用追加到前台"), icon = "add", onClick = {
                            loadAppsForPicker(context, zh); pickerTarget = "foreground"
                        })
                    }
                    YSection(tr("Background playback packages", "后台播放保活包名")) {
                        YHostedActionRow(tr("Edit background packages", "编辑后台包名"), icon = "edit", value = if (background.isBlank()) tr("none", "无") else packageCount(background).toString() + tr(" package(s)", " 个"), onClick = { editPackages = "background" })
                        YHostedActionRow(tr("Append installed app to background", "从已安装应用追加到后台播放"), icon = "add", value = if (background.isBlank()) tr("none", "无") else packageCount(background).toString() + tr(" package(s)", " 个"), onClick = {
                            loadAppsForPicker(context, zh); pickerTarget = "background"
                        })
                    }
                    YSection(tr("Force-support packages", "强制支持包名")) {
                        YHostedActionRow(tr("Edit force-support packages", "编辑强制支持包名"), icon = "edit", value = if (forceSupport.isBlank()) tr("none", "无") else packageCount(forceSupport).toString() + tr(" package(s)", " 个"), onClick = { editPackages = "forceSupport" })
                        YHostedActionRow(tr("Append installed app to force-support", "从已安装应用追加到强制支持"), icon = "add", value = if (forceSupport.isBlank()) tr("none", "无") else packageCount(forceSupport).toString() + tr(" package(s)", " 个"), onClick = {
                            loadAppsForPicker(context, zh); pickerTarget = "forceSupport"
                        })
                    }
                    YSection(tr("Per-app lock-screen keep-alive", "按应用锁屏保活")) {
                        YHostedActionRow(tr("Lock-keep packages (blank = all foreground)", "锁屏保活包名（留空=全部前台包）"), icon = "edit", value = if (lockKeepPackages.isBlank()) tr("all foreground", "全部前台包") else packageCount(lockKeepPackages).toString() + tr(" package(s)", " 个"), onClick = { editPackages = "lockKeep" })
                        YHostedActionRow(tr("Append installed app to lock-keep list", "从已安装应用追加到锁屏保活列表"), icon = "add", onClick = {
                            loadAppsForPicker(context, zh); pickerTarget = "lockKeep"
                        })
                    }                }
                3 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(tr("Media observation & notification bridge", "媒体观察与通知桥接")) {
                        YHostedEvidenceView(
                            listOf(
                                YHostedEvidenceItem(tr("Media observation", "媒体观察"), state.mediaSummary.ifBlank { tr("Not refreshed yet", "尚未刷新媒体观察") }, tr("Media bridge", "媒体桥接"), if (state.mediaSummary.isNotBlank()) YHostedTone.INFO else YHostedTone.NEUTRAL)
                            )
                        )
                        YHostedActionRow(tr("Refresh media observation", "刷新媒体观察"), icon = "refresh", onClick = { refreshStatus(zh) })
                    }
                    YSection(tr("Active media sessions", "活跃媒体会话")) {
                        if (state.sessionSummary.isNotBlank()) YSummary(state.sessionSummary)
                        YHostedActionRow(tr("Refresh media sessions", "刷新媒体会话"), icon = "refresh", onClick = { refreshSessions(context, zh) })
                        if (state.sessions.isEmpty()) YHostedEmptyState(title = tr("No active media sessions", "当前没有活跃媒体会话"), summary = tr("Play media and refresh", "播放媒体后点击刷新"))
                        else YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "sessions", tr("Media sessions", "媒体会话"), tr("Tap a session for playback controls", "点击会话执行播放控制"),
                                    state.sessions.map { label ->
                                        val parts = label.split("\n", limit = 2)
                                        YHostedListItem(parts.getOrElse(0) { label }, parts.getOrElse(1) { "" }, icon = "play")
                                    }
                                )
                            ),
                            onItemClick = { _, index -> sessionActions = index }
                        )
                    }                }
                4 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(tr("Diagnostics capture", "诊断采集")) {
                        YHostedSwitchRow(tr("Enable diagnostics session", "启用诊断会话"), diagnostics, { diagnostics = it })
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "diag", tr("Diagnostics actions", "诊断操作"), tr("Capture and clear", "采集与清理"),
                                    listOf(
                                        YHostedListItem(tr("Start / update diagnostics session", "开始 / 更新诊断会话"), icon = "play"),
                                        YHostedListItem(tr("Clear last error", "清除最近错误记录"), icon = "restore", badgeTone = YHostedTone.DANGER)
                                    )
                                )
                            ),
                            onItemClick = { _, index ->
                                when (index) {
                                    0 -> worker?.submit {
                                        try {
                                            val current = config!!.refresh()
                                            config!!.patch(current.revision(), mapOf("diagnostics" to diagnostics,
                                                "diagnosticsStartedAt" to if (diagnostics) System.currentTimeMillis() else 0L))
                                            note(if (zh) "诊断会话状态已更新" else "Diagnostics session updated")
                                            renderDiag(zh)
                                            ui.update { it.copy(status = tr("Diagnostics session saved", "诊断会话状态已保存")) }
                                        } catch (_: Exception) { ui.update { it.copy(status = tr("Could not save diagnostics session", "诊断会话保存失败")) } }
                                        null
                                    }
                                    1 -> worker?.submit { saveLastError(""); renderDiag(zh); ui.update { it.copy(status = tr("Last error cleared", "已清除错误记录")) }; null }
                                }
                            }
                        )
                    }
                    YSection(tr("Current configuration preview", "当前配置预览")) {
                        YHostedJsonTreeView(configJson)
                    }
                    YSection(tr("YPlugs host process audit", "YPlugs 宿主进程审计")) {
                        YSummary(tr("Query target package process state through host Root", "通过宿主 Root 查询目标包的进程状态"))
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "audit", tr("Host audit operations", "宿主审计操作"), tr("Query through YPlugs Root", "通过 YPlugs Root 查询"),
                                    listOf(
                                        YHostedListItem(tr("Package to audit", "要审计的包名"), auditPkg.ifBlank { tr("defaults to first background package", "默认首个后台包") }, icon = "edit"),
                                        YHostedListItem(tr("Run host media/process diagnostics", "运行宿主媒体/进程诊断"), icon = "play"),
                                        YHostedListItem(tr("System audio UID observer (Root)", "系统音频 UID 观察（Root）"), icon = "tune"),
                                        YHostedListItem(tr("Reload target config (host scope)", "热重载目标配置（宿主作用域）"), icon = "refresh"),
                                        YHostedListItem(tr("Audit package", "审计指定包名"), icon = "search"),
                                        YHostedListItem(tr("Audit first background package", "审计首个后台包名"), icon = "search"),
                                        YHostedListItem(tr("Audit all configured packages", "审计所有已配置包名"), icon = "search")
                                    )
                                )
                            ),
                            onItemClick = { _, index ->
                                when (index) {
                                    0 -> auditPkg = auditPkg
                                    1 -> hostDiagnostics(zh)
                                    2 -> audioUidDiagnostics(zh)
                                    3 -> reloadTarget(zh)
                                    4 -> {
                                        var pkg = auditPkg.trim()
                                        if (pkg.isEmpty()) pkg = background.trim().split(Regex("[,\\s]+")).firstOrNull().orEmpty()
                                        if (pkg.isEmpty()) ui.update { it.copy(hostStatus = tr("Enter a package first", "请先填写包名")) }
                                        else if (!YPluginProtocol.validPackage(pkg)) ui.update { it.copy(hostStatus = tr("Invalid package", "包名无效")) }
                                        else hostAudit(listOf(pkg), zh)
                                    }
                                    5 -> {
                                        val first = background.trim().split(Regex("[,\\s]+")).firstOrNull().orEmpty()
                                        if (first.isEmpty()) ui.update { it.copy(hostStatus = tr("Enter a background package first", "请先填写后台包名")) }
                                        else hostAudit(listOf(first), zh)
                                    }
                                    6 -> {
                                        val targets = LinkedHashSet<String>()
                                        for (raw in listOf(foreground, background, forceSupport)) {
                                            try { targets.addAll(normalizePackages(raw).split(",")) } catch (_: IllegalArgumentException) { }
                                        }
                                        targets.remove("")
                                        if (targets.isEmpty()) ui.update { it.copy(hostStatus = tr("No configured packages", "没有已配置的包名")) }
                                        else hostAudit(targets.take(8), zh)
                                    }
                                }
                            }
                        )
                    }
                }
                else -> Unit

            }
        }

        if (editImport) {
            YHostedPromptDialog(
                title = tr("Import config", "导入配置"),
                hint = tr("Paste config JSON", "粘贴配置 JSON"),
                multiline = true,
                onSave = { editImport = false; importConfig(it) },
                onDismiss = { editImport = false }
            )
        }
        if (confirmRestoreDefaults) {
            YHostedConfirmDialog(
                title = tr("Restore default settings?", "恢复默认设置？"),
                message = tr("This resets guard switches and clears the foreground, background, force-support and lock-keep package lists.", "将重置守护开关，并清空前台、后台、强制支持与锁屏保活包名列表。"),
                danger = true,
                onConfirm = {
                    confirmRestoreDefaults = false
                    enabled = false
                    mediaBridge = false
                    importanceTop = true
                    hasResumed = true
                    blockRemoveKill = true
                    oemFlexible = true
                    lockKeepAlive = true
                    lockKeepPackages = ""
                    autoReload = false
                    foreground = ""
                    background = ""
                    forceSupport = ""
                    saveAll()
                },
                onDismiss = { confirmRestoreDefaults = false }
            )
        }
        editPackages?.let { targetKey ->
            val current = when (targetKey) {
                "foreground" -> foreground
                "background" -> background
                "lockKeep" -> lockKeepPackages
                else -> forceSupport
            }
            val title = when (targetKey) {
                "foreground" -> tr("Foreground / mini-window packages", "前台/小窗保活包名")
                "background" -> tr("Background playback packages", "后台播放保活包名")
                "lockKeep" -> tr("Lock-screen keep-alive packages", "锁屏保活包名")
                else -> tr("Force-support packages", "强制支持包名")
            }
            YHostedPromptDialog(
                title = title,
                initial = current,
                hint = tr("Comma-separated package names; blank clears the list", "逗号分隔包名；留空清空列表"),
                multiline = true,
                onSave = { raw ->
                    val value = raw.trim()
                    when (targetKey) {
                        "foreground" -> foreground = value
                        "background" -> background = value
                        "lockKeep" -> lockKeepPackages = value
                        else -> forceSupport = value
                    }
                    editPackages = null
                },
                onDismiss = { editPackages = null }
            )
        }
        pickerTarget?.let { targetKey ->
            YHostedSearchableMultiPicker(
                options = state.pickApps,
                selected = emptySet(),
                onApply = { selected ->
                    val existing = when (targetKey) {
                        "foreground" -> foreground
                        "background" -> background
                        "lockKeep" -> lockKeepPackages
                        else -> forceSupport
                    }
                    val current = existing.split(Regex("[,;\\s]+")).filter { it.isNotBlank() }.toMutableSet()
                    current.addAll(selected)
                    val joined = current.joinToString(",")
                    when (targetKey) {
                        "foreground" -> foreground = joined
                        "background" -> background = joined
                        "lockKeep" -> lockKeepPackages = joined
                        else -> forceSupport = joined
                    }
                    pickerTarget = null
                },
                onDismiss = { pickerTarget = null }
            )
        }
        sessionActions?.let { index ->
            val controller = mediaControllers.getOrNull(index)
            val label = state.sessions.getOrNull(index).orEmpty()
            val actions = listOf(
                tr("Play", "播放") to "play", tr("Pause", "暂停") to "pause",
                tr("Previous", "上一曲") to "prev", tr("Next", "下一曲") to "next",
                tr("Stop", "停止") to "stop", tr("Rewind 10s", "后退 10 秒") to "rewind",
                tr("Forward 10s", "前进 10 秒") to "forward", tr("Restore app / media card", "恢复应用/媒体卡片") to "restore",
                tr("Copy session info", "复制会话信息") to "copy"
            ).map { (labelText, action) ->
                YHostedAction(labelText, null, YHostedTone.ACCENT, true, Runnable {
                    sessionActions = null
                    controlMedia(index, action, zh)
                })
            }
            YHostedActionSheet(label.lineSequence().firstOrNull().orEmpty().ifBlank { tr("Media control", "媒体控制") }, actions, onDismiss = { sessionActions = null })
        }
    }
}
