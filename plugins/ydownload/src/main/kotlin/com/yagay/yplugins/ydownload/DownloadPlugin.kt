package com.yagay.yplugins.ydownload

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.Uri
import android.os.StatFs
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import com.yagay.common.hosted.YHostedDownloadItem
import com.yagay.common.hosted.YHostedFilterChip
import com.yagay.common.hosted.YHostedKeyValue
import com.yagay.common.hosted.YHostedMetric
import com.yagay.common.hosted.YHostedNavItem
import com.yagay.common.hosted.YHostedFormField
import com.yagay.common.hosted.YHostedListItem
import com.yagay.common.hosted.YHostedTone
import com.yagay.common.sdk.YCommon
import com.yagay.common.sdk.plugin.hosted.YHostedPluginAccess
import com.yagay.common.sdk.plugin.hosted.YHostedTargetSpec
import com.yagay.common.services.hosted.YHostedServices
import com.yagay.yplugins.ydownload.api.*
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

class DownloadPlugin : com.yagay.common.compose.YHostedComposePlugin, SplittablePlugin {
    private lateinit var repository: YDownloadRepository
    private lateinit var settings: YDownloadSettingsRepository
    private lateinit var engine: YDownloadEngine
    private lateinit var services: YHostedServices
    private lateinit var scope: CoroutineScope
    private lateinit var metadata: YDownloadMetadataFetcher
    private lateinit var appContext: Context
    private var notifications: DownloadNotifications? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var foregroundStarted = false
    private val notifiedCompleted = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var active = false
    @Volatile private var restoreInProgress = false
    @Volatile private var treeRequest: AutoCloseable? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val ui = MutableStateFlow(UiState())

    private data class UiState(val status: String = "", val scopeStatus: String = "")

    @Synchronized
    private fun cancelTreeRequest() {
        try { treeRequest?.close() } catch (_: Exception) { }
        treeRequest = null
    }

    override fun start(application: Context, common: YCommon, access: YHostedPluginAccess): AutoCloseable =
        attach(application, HostedPluginHost("ydownload", common, access, application))

    private lateinit var pluginHost: PluginHost

    override fun attach(application: Context, host: PluginHost): AutoCloseable {
        pluginHost = host
        pluginHost.log("INFO", "Plugin attached")

        val runtime = host.common ?: throw IllegalStateException("ydownload requires YCommon from PluginHost")
        services = host.services ?: throw IllegalStateException("ydownload requires YHostedServices from PluginHost")
        settings = YDownloadSettingsRepository(services.config("ydownload", YDownloadSettingsRepository.schema()))
        repository = YDownloadRepository(application)
        val client = services.streamingHttp()
        metadata = YDownloadMetadataFetcher(client)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        engine = YDownloadEngine(application, repository, settings, client, TransferLog(runtime, pluginHost),
            { services.capabilityGranted("documents") }, { settings.patch() }) {
            if (services.capabilityGranted("network_state")) runCatching { services.device().network() }.getOrNull() else null
        }
        try {
            pluginHost.registerBackgroundWorker(application) { engine.awaitQueue() }
        } catch (error: Exception) {
            runBlocking { scope.coroutineContext[Job]?.cancelAndJoin(); engine.close() }
            repository.close()
            throw error
        }
        appContext = application.applicationContext
        notifications = DownloadNotifications(appContext)
        active = true
        registerNetworkCallback()
        scope.launch {
            repository.refresh()
            repository.restartable().forEach { engine.start(it.id) }
            while (isActive) {
                if (restoreInProgress) { delay(200); continue }
                val now = System.currentTimeMillis()
                consumeCapturedUrls()
                consumeScheduledJobs()
                handlePendingActions()
                repository.items.value.filter { it.state == YDownloadState.Scheduled && (it.scheduledAtMillis ?: Long.MAX_VALUE) <= now }
                    .forEach { engine.start(it.id) }
                engine.pumpQueue()
                syncForegroundAndNotifications()
                delay(1000)
            }
        }
        return AutoCloseable {
            active = false
            cancelTreeRequest()
            try { ConnectivityManager::class.java.let { _ -> appContext.getSystemService(ConnectivityManager::class.java)?.let { cm -> networkCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } } } } } catch (_: Exception) { }
            stopHostedForeground()
            try {
                runBlocking {
                    withTimeoutOrNull(5_000) { scope.coroutineContext[Job]?.cancelAndJoin() }
                    engine.close()
                    engine.stopDelegatedDownloads()
                }
            } finally {
                repository.close()
            }
        }
    }

    private suspend fun consumeCapturedUrls() {
        val prefs = appContext.getSharedPreferences("yplugs_hosted_capture", Context.MODE_PRIVATE)
        val raw = prefs.getString("pending", "[]") ?: "[]"
        if (raw == "[]" || raw.isBlank()) return
        val urls = ArrayList<String>()
        try {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val url = item.optString("url").trim()
                if (url.startsWith("http://") || url.startsWith("https://")) urls.add(url)
            }
        } catch (_: Exception) { }
        prefs.edit().putString("pending", "[]").apply()
        if (urls.isEmpty()) return
        val cfg = settings.settings.value
        for (address in urls.distinct().take(20)) {
            val parsed = address.toHttpUrlOrNull() ?: continue
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) continue
            runCatching {
                val title = safeName(parsed.pathSegments.lastOrNull()?.ifBlank { null } ?: "download")
                val id = repository.add(YDownloadRequest(backend = cfg.defaultBackend, url = address, fileName = title,
                    destinationTreeUri = cfg.defaultTreeUri, threadCount = cfg.defaultThreadCount), false)
                engine.start(id)
            }
        }
        mainHandler.post { if (active) setStatus(if (appContext.resources.configuration.locales[0].language == "zh") "已捕获并加入 ${urls.size} 个链接" else "Captured ${urls.size} link(s)") }
    }

    private fun consumeScheduledJobs() {
        val prefs = appContext.getSharedPreferences("yplugs_hosted_jobs", Context.MODE_PRIVATE)
        val raw = prefs.getString("pending", "[]") ?: "[]"
        if (raw == "[]" || raw.isBlank()) return
        val tasks = ArrayList<String>()
        val remaining = JSONArray()
        try {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                if (item.optString("plugin") == "ydownload") tasks.add(item.optString("taskId"))
                else remaining.put(item)
            }
        } catch (_: Exception) { }
        prefs.edit().putString("pending", remaining.toString()).apply()
        for (taskId in tasks) {
            if (taskId.isNotBlank()) engine.start(taskId)
        }
    }

    private fun handlePendingActions() {
        val actions = DownloadNotifications.consumeActions(appContext, "ydownload")
        for ((action, taskId) in actions) {
            if (taskId.isBlank()) continue
            scope.launch {
                when (action) {
                    "pause" -> engine.pause(taskId)
                    "resume", "start" -> engine.start(taskId)
                    "cancel" -> engine.cancel(taskId)
                    "remove" -> repository.find(taskId)?.let { engine.remove(it, false) }
                }
            }
        }
    }

    private fun registerNetworkCallback() {
        if (!services.capabilityGranted("network_state")) return
        try {
            val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!active) return
                    scope.launch {
                        val cfg = settings.settings.value
                        if (cfg.autoResumeNetwork) {
                            repository.items.value.filter { it.state == YDownloadState.Paused || it.state == YDownloadState.Pending }
                                .forEach { engine.start(it.id) }
                        }
                        engine.pumpQueue()
                    }
                }
            }
            val request = NetworkRequest.Builder()
                .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, callback)
            networkCallback = callback
        } catch (_: Exception) { }
    }

    private fun startHostedForeground() {
        if (foregroundStarted) return
        try {
            val intent = Intent().setClassName(appContext.packageName, "com.yagay.yplugs.hosted.HostedForegroundService")
                .setAction("com.yagay.yplugs.action.FOREGROUND_START")
                .putExtra("plugin_id", "ydownload")
                .putExtra("title", if (appContext.resources.configuration.locales[0].language == "zh") "YDownload 正在下载" else "YDownload active")
                .putExtra("text", if (appContext.resources.configuration.locales[0].language == "zh") "下载任务在后台运行" else "Downloads running in background")
            if (android.os.Build.VERSION.SDK_INT >= 26) appContext.startForegroundService(intent) else appContext.startService(intent)
            foregroundStarted = true
        } catch (_: Exception) { }
    }

    private fun stopHostedForeground() {
        if (!foregroundStarted) return
        try {
            val intent = Intent().setClassName(appContext.packageName, "com.yagay.yplugs.hosted.HostedForegroundService")
                .setAction("com.yagay.yplugs.action.FOREGROUND_STOP")
                .putExtra("plugin_id", "ydownload")
            appContext.startService(intent)
        } catch (_: Exception) { }
        foregroundStarted = false
    }

    private fun syncForegroundAndNotifications() {
        val items = repository.items.value
        val activeItems = items.filter { it.state == YDownloadState.Downloading || it.state == YDownloadState.Connecting || it.state == YDownloadState.Pending || it.state == YDownloadState.Scheduled }
        if (activeItems.isNotEmpty()) startHostedForeground() else stopHostedForeground()
        val enabled = settings.settings.value.notificationsEnabled && services.permissions().postNotifications
        if (!enabled) {
            notifications?.let { n -> items.filter { it.state == YDownloadState.Downloading || it.state == YDownloadState.Connecting || it.state == YDownloadState.Paused || it.state == YDownloadState.Pending || it.state == YDownloadState.Scheduled }.forEach { n.cancel(it.id) } }
            return
        }
        val n = notifications ?: return
        for (item in items) {
            when (item.state) {
                YDownloadState.Downloading, YDownloadState.Connecting, YDownloadState.Paused, YDownloadState.Pending, YDownloadState.Scheduled -> {
                    n.notifyProgress(item)
                    notifiedCompleted.remove(item.id)
                }
                YDownloadState.Completed -> {
                    if (notifiedCompleted.add(item.id)) n.notifyCompleted(item)
                }
                else -> n.cancel(item.id)
            }
        }
    }

    private fun scheduleHostedJob(taskId: String, atMillis: Long) {
        val delay = (atMillis - System.currentTimeMillis()).coerceAtLeast(0L)
        if (delay <= 0L) return
        try {
            val scheduler = appContext.getSystemService(JobScheduler::class.java) ?: return
            val component = ComponentName(appContext.packageName, "com.yagay.yplugs.hosted.HostedJobService")
            val jobId = 22000 + ((taskId.hashCode() and 0x7fffffff) % 20000)
            val info = JobInfo.Builder(jobId, component)
                .setMinimumLatency(delay)
                .setOverrideDeadline(delay + 60_000L)
                .setExtras(android.os.PersistableBundle().apply {
                    putString("plugin_id", "ydownload")
                    putString("action", "download.start")
                    putString("task_id", taskId)
                })
                .build()
            scheduler.schedule(info)
        } catch (_: Exception) { }
    }

    private fun parseScheduleAt(raw: String): Long? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        return try {
            val format = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            format.isLenient = false
            val date = format.parse(text) ?: return null
            date.time.takeIf { it > System.currentTimeMillis() - 60_000L }
        } catch (_: Exception) { null }
    }

    private fun importUrlsFromText(context: Context, raw: String) {
        val urls = Regex("https?://[^\\s<>\"']+", RegexOption.IGNORE_CASE).findAll(raw).map { it.value.trim().trimEnd('.', ',', ')', ']', ';') }.distinct().take(50).toList()
        if (urls.isEmpty()) {
            setStatus(if (context.resources.configuration.locales[0].language == "zh") "文本中未找到 URL" else "No URL found in text")
            return
        }
        val cfg = settings.settings.value
        runAction(true) {
            var added = 0
            for (address in urls) {
                val parsed = address.toHttpUrlOrNull() ?: continue
                if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) continue
                runCatching {
                    val title = safeName(parsed.pathSegments.lastOrNull()?.ifBlank { null } ?: "download")
                    val id = repository.add(YDownloadRequest(backend = cfg.defaultBackend, url = address, fileName = title,
                        destinationTreeUri = cfg.defaultTreeUri, threadCount = cfg.defaultThreadCount), false)
                    engine.start(id)
                    added++
                }
            }
            mainHandler.post { setStatus("Imported $added URL(s)") }
        }
    }

    private fun readTextFile(context: Context, reference: String): String {
        val value = reference.trim()
        require(value.isNotEmpty() && value.length <= 4096)
        val input = if (value.startsWith("content://") || value.startsWith("file://")) {
            context.contentResolver.openInputStream(Uri.parse(value))
        } else {
            java.io.FileInputStream(java.io.File(value))
        }
        return input?.use { stream ->
            val bytes = ByteArray(256 * 1024)
            var total = 0
            while (total < bytes.size) {
                val n = stream.read(bytes, total, bytes.size - total)
                if (n <= 0) break
                total += n
            }
            String(bytes, 0, total, Charsets.UTF_8)
        } ?: error("unreadable file")
    }

    private fun refreshScope(zh: Boolean) {
        if (!::services.isInitialized) return
        scope.launch {
            val response = pluginHost.call("download.scope", JSONObject().put("action", "status"))
            val text = if (!response.optBoolean("ok")) {
                (if (zh) "LSPosed 状态读取失败：" else "LSPosed status failed: ") + response.optString("status")
            } else {
                val scope = response.optJSONArray("scope") ?: JSONArray()
                val desired = response.optJSONArray("desired") ?: JSONArray()
                val running = response.optJSONArray("running") ?: JSONArray()
                val scopes = (0 until scope.length()).map { scope.optString(it) }
                val wants = (0 until desired.length()).map { desired.optString(it) }
                val runningList = (0 until running.length()).mapNotNull { i ->
                    running.optJSONObject(i)?.let { "${it.optString("process")} pid=${it.optInt("pid")} ${it.optString("state")}" }
                }
                (if (response.optBoolean("connected", false)) (if (zh) "LSPosed 已连接" else "LSPosed connected") else (if (zh) "LSPosed 未连接" else "LSPosed disconnected")) +
                    "\nscope: " + scopes.joinToString(", ").ifBlank { "—" } +
                    "\ndesired: " + wants.joinToString(", ").ifBlank { "—" } +
                    "\nrunning: " + runningList.joinToString(" | ").ifBlank { "—" }
            }
            ui.update { it.copy(scopeStatus = text) }
        }
    }

    private fun scopeRequest(packages: List<String>, zh: Boolean, label: String) {
        if (!::services.isInitialized) return
        val clean = packages.map { it.trim() }.filter { it.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) }.distinct().take(64)
        if (clean.isEmpty()) { setStatus(if (zh) "没有可加入作用域的目标应用" else "No target package to add"); return }
        scope.launch {
            val args = JSONObject().put("action", "request").put("packages", JSONArray(clean))
            val response = pluginHost.call("download.scope", args)
            val text = if (response.optBoolean("ok")) (if (zh) "已请求将 ${clean.size} 个应用加入作用域，请在系统弹窗确认" else "Requested scope for ${clean.size} app(s); confirm the system dialog")
            else (if (zh) "作用域请求失败：" else "Scope request failed: ") + response.optString("status") + " " + response.optString("reason")
            ui.update { it.copy(status = "$label · $text") }
            refreshScope(zh)
        }
    }

    private fun recommendedScopePackages(context: Context): List<String> {
        val configured = settings.settings.value.targets.split(',', ';', ' ', '\t', '\n').map { it.trim().substringBefore(':') }.filter { it.isNotEmpty() }
        val pm = context.packageManager
        val out = LinkedHashSet<String>()
        out.addAll(configured)
        try {
            for (info in pm.getInstalledApplications(0)) {
                if (info.packageName == context.packageName || info.packageName == "android" || info.packageName == "com.android.systemui") continue
                if ((info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0) continue
                val perms = runCatching { pm.getPackageInfo(info.packageName, android.content.pm.PackageManager.GET_PERMISSIONS).requestedPermissions }.getOrNull() ?: continue
                if (perms.contains(android.Manifest.permission.INTERNET)) out.add(info.packageName)
                if (out.size >= 32) break
            }
        } catch (_: Exception) { }
        return out.take(64).toList()
    }

    override fun targetHooks(): List<YHostedTargetSpec> {
        if (!::settings.isInitialized) return emptyList()
        val value = settings.settings.value
        val patch = settings.patch()
        if (!settings.systemPatchEnabled()) return emptyList()
        val targets = value.targets.split(',', ';', ' ', '\t', '\n').map { it.trim() }.filter { it.isNotEmpty() }
        val packages = (targets.map { it.substringBefore(':') } + patch.throttleRules.keys).distinct().take(32)
        if (packages.isEmpty()) return emptyList()
        val base = mapOf(
            "enabled" to "true",
            "allowMetered" to patch.allowMetered.toString(),
            "allowRoaming" to patch.allowRoaming.toString(),
            "forceCompletionNotification" to patch.forceCompletionNotification.toString(),
            "requireCharging" to patch.requireCharging.toString(),
            "requireDeviceIdle" to patch.requireDeviceIdle.toString())
        return packages.map { pkg ->
            val config = base.toMutableMap()
            patch.throttleRules[pkg]?.let { config["throttleMaxPerMinute"] = it.toString() }
            YHostedTargetSpec(pkg.substringBefore(':'), pkg, DownloadTarget::class.java.name, config)
        }
    }

    private fun safeName(name: String): String {
        val result = name.trim().replace(Regex("[/\\\\\\p{Cntrl}]"), "_").take(180)
        require(result.isNotEmpty() && result != "." && result != "..")
        return result
    }

    private fun human(bytes: Long): String {
        val units = arrayOf("B", "KiB", "MiB", "GiB", "TiB")
        var value = bytes.coerceAtLeast(0L).toDouble()
        var index = 0
        while (value >= 1024.0 && index < units.size - 1) { value /= 1024.0; index++ }
        return if (index == 0) "${value.toLong()} ${units[index]}" else String.format(Locale.US, "%.1f %s", value, units[index])
    }

    private fun setStatus(text: String) {
        ui.update { it.copy(status = text) }
    }

    private fun runAction(zh: Boolean, onError: (() -> Unit)? = null, onDone: (() -> Unit)? = null, block: suspend () -> Unit) {
        if (!active) return
        scope.launch {
            try {
                block()
                if (onDone != null) mainHandler.post { if (active) onDone() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                mainHandler.post {
                    if (active) {
                        if (onError != null) onError() else setStatus(if (zh) "操作失败" else "Operation failed")
                    }
                }
            }
        }
    }

    private fun buildHeaders(
        url: String,
        backend: YDownloadBackend,
        defaultAgent: String?,
        referer: String,
        agent: String,
        cookies: String,
        username: String,
        password: String,
        headersText: String
    ): DownloadRequestHeaders {
        return validateDownloadRequestHeaders(url, backend, DownloadRequestHeaders(
            referer.trim().ifBlank { null },
            agent.trim().ifBlank { defaultAgent },
            cookies.trim().ifBlank { null },
            username.ifBlank { null },
            password.ifEmpty { null },
            parseRequestHeaders(headersText)
        ))
    }

    private fun openUri(context: Context, uri: Uri, mime: String, zh: Boolean) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime.ifBlank { "*/*" }).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Exception) {
            setStatus(if (zh) "文件不可打开" else "File unavailable")
        }
    }

    @Composable
    override fun YHostedContent(access: YHostedPluginAccess) {
        PluginContent(pluginHost)
    }

    override fun diagnosticSnapshot(): String = boundDiagnosticSnapshot(buildString {
        appendLine("YDownload diagnostic snapshot")
        val state = ui.value
        appendLine("status=" + state.status)
        appendLine("scopeStatus=" + state.scopeStatus)
        try {
            val cfg = settings.settings.value
            appendLine("backend=" + cfg.defaultBackend)
            appendLine("concurrent=" + cfg.maxConcurrentDownloads + " threads=" + cfg.defaultThreadCount)
            appendLine("speedLimit=" + cfg.globalSpeedLimitBytesPerSecond + " wifiOnly=" + cfg.wifiOnly + " autoResume=" + cfg.autoResumeNetwork + " autoRetry=" + cfg.autoRetry)
            appendLine("maxRetries=" + cfg.maxRetries + " sha256=" + cfg.calculateSha256 + " notifications=" + cfg.notificationsEnabled)
            appendLine("hasTree=" + (cfg.defaultTreeUri != null) + " targets=" + cfg.targets + " throttlePackages=" + cfg.throttlePackages)
        } catch (_: Exception) { appendLine("settings=(unavailable)") }
        try {
            val items = repository.items.value
            appendLine("tasks=" + items.size)
            appendLine("taskStates=" + items.groupingBy { it.state.toString() }.eachCount())
        } catch (_: Exception) { appendLine("tasks=(unavailable)") }
    })

    override fun backupData(): String {
        val tasks = runBlocking { repository.backupJson() }
        return PluginBackup.create("ydownload", settings.configStore, JSONObject().put("tasks", tasks))
    }

    override fun restoreData(backup: String): String = try {
        restoreInProgress = true
        try {
            val payload = PluginBackup.payload(backup, "ydownload")
            val tasks = payload.optJSONObject("data")?.optJSONArray("tasks")
            if (tasks != null) repository.validateBackup(tasks)
            val changed = PluginBackup.restoreConfig(payload, settings.configStore)
            val restored = if (tasks != null) runBlocking { repository.restoreJson(tasks) } else 0
            settings.reload()
            PluginBackup.success(configKeys = changed, items = restored)
        } finally {
            restoreInProgress = false
        }
    } catch (error: Exception) {
        PluginBackup.failure(error.message ?: error.javaClass.simpleName)
    }

    @Composable
    override fun PluginContent(host: PluginHost) {
        val context = LocalContext.current
        val zh = context.resources.configuration.locales[0].language == "zh"
        fun word(c: String, e: String) = if (zh) c else e
        val state by ui.collectAsState()
        val allItems by repository.items.collectAsState()
        val currentSettings by settings.settings.collectAsState()

        var mode by rememberSaveable { mutableIntStateOf(9) }
        var searchQuery by rememberSaveable { mutableStateOf("") }
        var filterIndex by rememberSaveable { mutableIntStateOf(0) }
        var sortIndex by rememberSaveable { mutableIntStateOf(0) }

        var menuItemId by remember { mutableStateOf<String?>(null) }
        var actionsOpen by remember { mutableStateOf(false) }
        var deleteConfirmId by remember { mutableStateOf<String?>(null) }
        var deleteOnlyConfirmId by remember { mutableStateOf<String?>(null) }
        var clearCompletedConfirm by remember { mutableStateOf(false) }
        var clearCancelledConfirm by remember { mutableStateOf(false) }
        var importOpen by remember { mutableStateOf(false) }
        var importInitial by remember { mutableStateOf("") }
        var exportJson by remember { mutableStateOf<String?>(null) }
        var detailItemId by remember { mutableStateOf<String?>(null) }
        var editItemId by remember { mutableStateOf<String?>(null) }

        var url by rememberSaveable { mutableStateOf("") }
        var name by rememberSaveable { mutableStateOf("") }
        var backendIndex by rememberSaveable { mutableIntStateOf(if (currentSettings.defaultBackend == YDownloadBackend.System) 0 else 1) }
        var threads by rememberSaveable { mutableStateOf(currentSettings.defaultThreadCount.toString()) }
        var limit by rememberSaveable { mutableStateOf("0") }
        var minutes by rememberSaveable { mutableStateOf("0") }
        var referer by rememberSaveable { mutableStateOf("") }
        var agent by rememberSaveable { mutableStateOf("") }
        var cookies by rememberSaveable { mutableStateOf("") }
        var username by rememberSaveable { mutableStateOf("") }
        var password by rememberSaveable { mutableStateOf("") }
        var headersText by rememberSaveable { mutableStateOf("") }
        var editUrlOpen by remember { mutableStateOf(false) }
        var editNameOpen by remember { mutableStateOf(false) }
        var editThreadsOpen by remember { mutableStateOf(false) }
        var editLimitOpen by remember { mutableStateOf(false) }
        var editMinutesOpen by remember { mutableStateOf(false) }
        var editAdvancedOpen by remember { mutableStateOf(false) }

        val initialSettings = remember { currentSettings }
        val initialPatch = remember { settings.patch() }
        var defaultBackendIndex by rememberSaveable { mutableIntStateOf(if (initialSettings.defaultBackend == YDownloadBackend.System) 0 else 1) }
        var defaultThreads by rememberSaveable { mutableStateOf(initialSettings.defaultThreadCount.toString()) }
        var defaultUa by rememberSaveable { mutableStateOf(initialSettings.defaultUserAgent) }
        var wifiOnly by rememberSaveable { mutableStateOf(initialSettings.wifiOnly) }
        var autoResume by rememberSaveable { mutableStateOf(initialSettings.autoResumeNetwork) }
        var autoRetry by rememberSaveable { mutableStateOf(initialSettings.autoRetry) }
        var calculateSha by rememberSaveable { mutableStateOf(initialSettings.calculateSha256) }
        var notifications by rememberSaveable { mutableStateOf(initialSettings.notificationsEnabled) }
        var parallel by rememberSaveable { mutableStateOf(initialSettings.maxConcurrentDownloads.toString()) }
        var globalSpeed by rememberSaveable { mutableStateOf((initialSettings.globalSpeedLimitBytesPerSecond / 1024).toString()) }
        var counters by rememberSaveable { mutableStateOf(initialSettings.maxRetries.toString()) }
        var targetApps by rememberSaveable { mutableStateOf(initialSettings.targets) }
        var throttleApps by rememberSaveable { mutableStateOf(initialSettings.throttlePackages) }
        var allowMetered by rememberSaveable { mutableStateOf(initialPatch.allowMetered) }
        var allowRoaming by rememberSaveable { mutableStateOf(initialPatch.allowRoaming) }
        var notifyCompleted by rememberSaveable { mutableStateOf(initialPatch.forceCompletionNotification) }
        var systemPatch by rememberSaveable { mutableStateOf(settings.systemPatchEnabled()) }
        var requireCharging by rememberSaveable { mutableStateOf(initialPatch.requireCharging) }
        var requireIdle by rememberSaveable { mutableStateOf(initialPatch.requireDeviceIdle) }
        var editDefaultThreadsOpen by remember { mutableStateOf(false) }
        var editDefaultUaOpen by remember { mutableStateOf(false) }
        var uaPresetOpen by remember { mutableStateOf(false) }
        var editParallelOpen by remember { mutableStateOf(false) }
        var editGlobalSpeedOpen by remember { mutableStateOf(false) }
        var editCountersOpen by remember { mutableStateOf(false) }
        var editTargetsOpen by remember { mutableStateOf(false) }
        var editThrottleOpen by remember { mutableStateOf(false) }
        var scheduleAt by rememberSaveable { mutableStateOf("") }
        var scheduleAtOpen by remember { mutableStateOf(false) }
        var textImportOpen by remember { mutableStateOf(false) }
        var restoreDefaultsConfirm by remember { mutableStateOf(false) }
        var showAdvancedDownload by rememberSaveable { mutableStateOf(false) }

        fun tr(en: String, cn: String) = if (zh) cn else en

        val tabs = YDownloadTab.entries.toList()
        val filterLabels = listOf(word("全部", "All"), word("下载中", "Downloading"), word("等待", "Pending"), word("队列", "Queue"), word("已完成", "Finished"), word("失败", "Error"), word("定时", "Scheduled"))
        val sortLabels = listOf(word("排序：最新添加", "Sort: newest added"), word("排序：最早添加", "Sort: oldest added"), word("排序：文件名 A-Z", "Sort: name A-Z"), word("排序：文件名 Z-A", "Sort: name Z-A"))
        val shown = allItems.forTab(tabs[filterIndex.coerceIn(tabs.indices)], searchQuery).let { filtered ->
            when (sortIndex) {
                1 -> filtered.sortedBy { it.addedAtMillis }
                2 -> filtered.sortedBy { it.fileName.lowercase() }
                3 -> filtered.sortedByDescending { it.fileName.lowercase() }
                else -> filtered.sortedByDescending { it.addedAtMillis }
            }
        }
        val downloading = allItems.count { it.state == YDownloadState.Downloading || it.state == YDownloadState.Connecting }
        val pending = allItems.count { it.state == YDownloadState.Pending || it.state == YDownloadState.Scheduled }
        val completed = allItems.count { it.state == YDownloadState.Completed }
        val failed = allItems.count { it.state == YDownloadState.Failed }
        val speed = allItems.sumOf { it.speedBytesPerSecond }
        val downloaded = allItems.sumOf { it.downloadedBytes }
        val base = context.getExternalFilesDir(null)?.absolutePath ?: context.filesDir.absolutePath
        val stat = runCatching { StatFs(base) }.getOrNull()
        val free = stat?.availableBytes ?: 0L
        val total = stat?.totalBytes ?: 0L
        val statsText = word("共 ", "Total ") + allItems.size + word(" 个任务 · 下载中 ", " · active ") + downloading +
            word(" · 等待 ", " · pending ") + pending + word(" · 已完成 ", " · done ") + completed +
            word(" · 失败 ", " · failed ") + failed + "\n" + word("已下载 ", "Downloaded ") + human(downloaded) +
            word(" · 当前速度 ", " · speed ") + human(speed) + "/s\n" +
            word("下载目录：", "Download folder: ") + (currentSettings.defaultTreeUri?.ifBlank { null } ?: "(default)") + "\n" +
            word("可用空间：", "Free space: ") + human(free) + " / " + human(total)

        fun detailText(item: YDownloadItem): String {
            val size = if (item.totalBytes > 0) human(item.totalBytes) else "—"
            val progress = item.progress?.let { (it * 100).toInt().toString() + "%" } ?: "—"
            val eta = if (item.etaSeconds > 0) item.etaSeconds.toString() + "s" else "—"
            return word("文件名：", "File: ") + item.fileName + "\n" +
                word("状态：", "State: ") + item.state + "\n" +
                word("后端：", "Backend: ") + item.backend + "\n" +
                word("进度：", "Progress: ") + progress + " (" + human(item.downloadedBytes) + " / " + size + ")\n" +
                word("速度：", "Speed: ") + human(item.speedBytesPerSecond) + "/s · ETA " + eta + "\n" +
                word("线程：", "Threads: ") + item.threadCount + " · " + word("重试：", "Retries: ") + item.retryCount + "\n" +
                word("限速：", "Speed limit: ") + (if (item.speedLimitBytesPerSecond > 0) human(item.speedLimitBytesPerSecond) + "/s" else word("不限", "unlimited")) + "\n" +
                word("定时开始：", "Scheduled: ") + (item.scheduledAtMillis?.let { java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(java.util.Date(it)) } ?: "—") + "\n" +
                word("自定义请求头：", "Custom headers: ") + (if (item.customHeaders.isEmpty()) "—" else item.customHeaders.entries.joinToString("; ") { it.key }) + "\n" +
                word("URL：", "URL: ") + item.url + "\n" +
                word("保存位置：", "Output: ") + (item.outputUri ?: "—") + "\n" +
                "SHA-256: " + (item.sha256 ?: "—") + "\n" +
                (item.errorMessage?.let { word("错误：", "Error: ") + it + "\n" } ?: "")
        }

        DisposableEffect(Unit) {
            onDispose { cancelTreeRequest() }
        }

        fun pickDownloadFolder() {
            if (!host.granted("documents")) {
                setStatus(tr("Grant the documents capability on the Permissions tab first", "请先在“权限”页授予文件夹访问能力"))
                mode = 4
                return
            }
            cancelTreeRequest()
            try {
                synchronized(this@DownloadPlugin) {
                    treeRequest = services.requestTree { selection ->
                        cancelTreeRequest()
                        if (!active) return@requestTree
                        val chosen = selection.tree()
                        if (selection.writable() && chosen != null) runAction(zh) { settings.save(mapOf("tree" to chosen.toString())) }
                        else setStatus(tr("Write grant unavailable", "未获得写入权限"))
                    }
                }
            } catch (_: Exception) { setStatus(tr("Grant the documents capability and retry", "请确认已授予文件夹访问能力后重试")) }
        }

        val navItems = listOf(
            YHostedNavItem("9", tr("Overview", "概览"), "home"),
            YHostedNavItem("0", tr("Tasks", "任务"), "download"),
            YHostedNavItem("1", tr("New task", "新建任务"), "add"),
            YHostedNavItem("2", tr("Settings", "设置"), "settings"),
            YHostedNavItem("3", tr("System Hook", "系统 Hook"), "layers"),
        )
        val filterIds = filterLabels.indices.map { it.toString() }
        val filterCounts = tabs.map { tab -> allItems.forTab(tab, "").size }
        val centerItems = shown.map { item ->
            val percent = item.progress?.let { (it * 100).toInt().coerceIn(0, 100) }
                ?: if (item.state == YDownloadState.Completed) 100 else -1
            val tone = when (item.state) {
                YDownloadState.Completed -> YHostedTone.SUCCESS
                YDownloadState.Downloading, YDownloadState.Connecting -> YHostedTone.INFO
                YDownloadState.Paused, YDownloadState.Scheduled, YDownloadState.Pending -> YHostedTone.WARNING
                YDownloadState.Failed, YDownloadState.Cancelled -> YHostedTone.DANGER
            }
            val total = if (item.totalBytes > 0) human(item.totalBytes) else "—"
            val eta = if (item.etaSeconds > 0) " · ETA " + item.etaSeconds + "s" else ""
            YHostedDownloadItem(
                id = item.id,
                title = item.fileName,
                subtitle = "${item.backend} · ${human(item.downloadedBytes)} / $total · ${human(item.speedBytesPerSecond)}/s$eta",
                progress = percent,
                state = item.state.name,
                tone = tone,
                paused = item.state == YDownloadState.Paused,
                finished = item.state == YDownloadState.Completed,
                failed = item.state == YDownloadState.Failed || item.state == YDownloadState.Cancelled
            )
        }

        fun findItem(id: String): YDownloadItem? = allItems.firstOrNull { it.id == id }

                    val queueActions = listOf(
                        YHostedListItem(tr("Pause all", "全部暂停"), tr("Pause active, pending and scheduled tasks", "暂停所有下载中、等待与定时任务"), icon = "pause") to {
                            val targets = allItems.filter { it.state == YDownloadState.Downloading || it.state == YDownloadState.Connecting || it.state == YDownloadState.Pending || it.state == YDownloadState.Scheduled }
                            if (targets.isEmpty()) setStatus(tr("No active tasks", "没有可暂停的任务"))
                            else runAction(zh) { targets.forEach { engine.pause(it.id) } }
                        },
                        YHostedListItem(tr("Resume all", "全部继续"), tr("Resume paused, failed and cancelled tasks", "继续暂停、失败与已取消的任务"), icon = "play") to {
                            val targets = allItems.filter { it.state == YDownloadState.Paused || it.state == YDownloadState.Failed || it.state == YDownloadState.Cancelled }
                            if (targets.isEmpty()) setStatus(tr("No resumable tasks", "没有可继续的任务"))
                            else runAction(zh) { targets.forEach { engine.start(it.id) } }
                        },
                        YHostedListItem(tr("Retry failed", "重试失败任务"), tr("Restart every failed task", "重新开始所有失败任务"), icon = "refresh") to {
                            val targets = allItems.filter { it.state == YDownloadState.Failed }
                            if (targets.isEmpty()) setStatus(tr("No failed tasks", "没有失败任务"))
                            else runAction(zh) { targets.forEach { engine.start(it.id) } }
                        },
                        YHostedListItem(tr("Clear completed", "清理已完成"), tr("Remove completed tasks and their files", "删除已完成任务及其文件"), icon = "close", badgeTone = YHostedTone.DANGER) to {
                            val targets = allItems.filter { it.state == YDownloadState.Completed }
                            if (targets.isEmpty()) setStatus(tr("No completed tasks", "没有已完成任务")) else clearCompletedConfirm = true
                        },
                        YHostedListItem(tr("Clear completed and cancelled", "清理已完成和已取消"), tr("Free storage in bulk", "批量释放存储空间"), icon = "close", badgeTone = YHostedTone.DANGER) to {
                            val targets = allItems.filter { it.state == YDownloadState.Completed || it.state == YDownloadState.Cancelled }
                            if (targets.isEmpty()) setStatus(tr("Nothing to clear", "没有可清理任务")) else clearCancelledConfirm = true
                        }
                    )
                    val dataActions = listOf(
                        YHostedListItem(tr("Import URLs from clipboard / text", "从剪贴板 / 文本导入 URL"), tr("One URL per line, max 20", "每行一个地址，最多 20 个"), icon = "upload") to {
                            importInitial = if (services.capabilityGranted("clipboard")) runCatching { pluginHost.readClipboard() }.getOrDefault("") else ""
                            importOpen = true
                        },
                        YHostedListItem(tr("Import URLs from text file", "从文本文件导入 URL"), tr("Read content://, file:// or path (max 256 KiB)", "读取 content://、file:// 或路径（最大 256 KiB）"), icon = "file") to {
                            textImportOpen = true
                        },
                        YHostedListItem(tr("Export task list", "导出任务列表"), tr("Generate JSON for backup or sharing", "生成 JSON 便于备份或分享"), icon = "download") to {
                            if (allItems.isEmpty()) setStatus(tr("No tasks", "暂无任务"))
                            else {
                                val array = JSONArray()
                                allItems.take(200).forEach { it ->
                                    array.put(JSONObject()
                                        .put("fileName", it.fileName).put("state", it.state.name)
                                        .put("backend", it.backend.name).put("downloadedBytes", it.downloadedBytes)
                                        .put("totalBytes", it.totalBytes).put("url", it.url)
                                        .put("outputUri", it.outputUri ?: JSONObject.NULL)
                                        .put("sha256", it.sha256 ?: JSONObject.NULL)
                                        .put("error", it.errorMessage ?: JSONObject.NULL)
                                        .put("addedAt", it.addedAtMillis))
                                }
                                exportJson = array.toString(2)
                            }
                        },
                        YHostedListItem(tr("Task details & actions", "任务详情与更多操作"), tr("Pick a task for details, share, copy URL or edit request", "选择任务查看详情、分享、复制链接或编辑请求"), icon = "info") to {
                            val item = allItems.firstOrNull()
                            if (item == null) setStatus(tr("No tasks", "暂无任务")) else menuItemId = item.id
                        }
                    )

        val saveAllSettings: () -> Unit = {
                            val p = parallel.toIntOrNull()
                            val r = counters.toIntOrNull()
                            val s = globalSpeed.toLongOrNull()
                            val dt = defaultThreads.toIntOrNull()
                            val ua = defaultUa.trim()
                            if (p == null || p !in 1..8 || r == null || r !in 0..10 || s == null || s !in 0..1_000_000 || dt == null || dt !in 1..16 || ua.length > 512 || ua.any { it.code < 0x20 || it.code == 0x7f }) {
                                setStatus(tr("Invalid settings", "设置无效"))
                            } else {
                                val targets = targetApps.trim()
                                val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
                                if (targets.length > 1024 || targets.split(',', ';', ' ', '\t', '\n').any { token -> token.isNotBlank() && !packagePattern.matches(token.trim().substringBefore(':')) }) {
                                    setStatus(tr("Invalid target package", "目标包名无效"))
                                } else {
                                    val throttleRaw = throttleApps.trim()
                                    val throttleRules = runCatching { parseDownloadThrottleRules(throttleRaw) }.getOrElse {
                                        setStatus(tr("Invalid per-app throttle rule (pkg or pkg:1-600)", "按应用节流规则无效（pkg 或 pkg:1–600）"))
                                        null
                                    }
                                    if (throttleRules != null) {
                                        if ((targets.split(',', ';', ' ', '\t', '\n').map { it.trim().substringBefore(':') }.filter { it.isNotEmpty() }.distinct().size + throttleRules.size) > 32) {
                                            setStatus(tr("Too many target packages (max 32)", "目标应用总数不能超过 32"))
                                        } else {
                                            val changes = mapOf(
                                                "wifi" to wifiOnly, "resume" to autoResume, "retry" to autoRetry, "sha256" to calculateSha, "notifications" to notifications,
                                                "concurrent" to p, "retries" to r, "speed" to s * 1024,
                                                "backend" to (if (defaultBackendIndex == 0) "System" else "Private"), "threads" to dt, "ua" to ua,
                                                "metered" to allowMetered, "roaming" to allowRoaming, "charging" to requireCharging,
                                                "idle" to requireIdle, "notifyCompleted" to notifyCompleted, "systemPatch" to systemPatch,
                                                "targets" to targets, "throttlePackages" to throttleRaw
                                            )
                                            runAction(zh, onDone = { setStatus(tr("Saved", "已保存")) }) {
                                                settings.save(changes)
                                                if (services.capabilityGranted("host_events")) services.events().publish("ydownload", com.yagay.common.sdk.plugin.hosted.YHostedTargetContext.REFRESH_TOPIC, "changed")
                                            }
                                        }
                                    }
                                }
                            }
                        
        }

        YHostedNavigationShell(navItems, mode.toString(), onSelect = { mode = it.id.toInt() }) {
            when (mode) {
                9 -> YPage {
                    val targetCount = targetApps.split(',', ';', ' ', '\t', '\n').count { it.isNotBlank() }
                    val documentsGranted = services.capabilityGranted("documents")
                    val postNotifications = services.permissions().postNotifications
                    val notificationsReady = notifications && postNotifications
                    val overall = when {
                        systemPatch && targetCount == 0 -> PluginStatusState.NEEDS_SETUP
                        downloading > 0 -> PluginStatusState.VERIFIED
                        failed > 0 -> PluginStatusState.PARTIAL
                        else -> PluginStatusState.READY
                    }
                    val summary = when (overall) {
                        PluginStatusState.NEEDS_SETUP -> tr("System DownloadManager policy needs target packages", "系统 DownloadManager 策略尚未配置目标应用")
                        PluginStatusState.VERIFIED -> tr("$downloading task(s) downloading at ${human(speed)}/s", "正在下载 $downloading 个任务 · ${human(speed)}/s")
                        PluginStatusState.PARTIAL -> tr("$failed failed task(s) need attention", "有 $failed 个失败任务需要处理")
                        else -> tr("Download engine and policy are ready", "下载引擎与策略已就绪")
                    }
                    PluginStatusOverview(
                        model = PluginStatusModel(
                            title = tr("Runtime status", "运行状态"),
                            summary = summary,
                            state = overall,
                            stateDetail = tr(
                                "${allItems.size} task(s) · $completed completed · $pending pending · ${human(free)} free",
                                "共 ${allItems.size} 个任务 · 已完成 $completed · 等待 $pending · 可用空间 ${human(free)}"
                            ),
                            features = listOf(
                                PluginFeatureStatus(
                                    "queue",
                                    tr("Download queue", "下载队列"),
                                    if (allItems.isEmpty()) PluginStatusState.OFF else PluginStatusState.LOCAL,
                                    if (allItems.isEmpty()) tr("No download task yet", "暂无下载任务")
                                    else tr("$downloading active · $pending pending · $failed failed", "下载中 $downloading · 等待 $pending · 失败 $failed")
                                ),
                                PluginFeatureStatus(
                                    "system_hook",
                                    tr("System DownloadManager policy", "系统 DownloadManager 策略"),
                                    when {
                                        !systemPatch -> PluginStatusState.OFF
                                        targetCount == 0 -> PluginStatusState.NEEDS_SETUP
                                        else -> PluginStatusState.READY
                                    },
                                    when {
                                        !systemPatch -> tr("Policy is disabled", "策略未启用")
                                        targetCount == 0 -> tr("Add target packages for the policy", "请添加策略目标应用")
                                        else -> tr("$targetCount target package(s) configured; waiting for target evidence", "已配置 $targetCount 个目标应用，等待目标运行证据")
                                    }
                                ),
                                PluginFeatureStatus(
                                    "folder",
                                    tr("Download folder", "下载目录"),
                                    if (documentsGranted) PluginStatusState.READY else PluginStatusState.PARTIAL,
                                    if (documentsGranted) (currentSettings.defaultTreeUri?.ifBlank { null } ?: tr("App default folder", "应用默认目录"))
                                    else tr("Using app default folder; folder picker needs documents capability", "使用应用默认目录；选择文件夹需 documents 能力")
                                ),
                                PluginFeatureStatus(
                                    "notifications",
                                    tr("Task notifications", "任务通知"),
                                    when {
                                        !notifications -> PluginStatusState.OFF
                                        notificationsReady -> PluginStatusState.READY
                                        else -> PluginStatusState.NEEDS_SETUP
                                    },
                                    when {
                                        !notifications -> tr("Notifications are disabled", "通知未启用")
                                        notificationsReady -> tr("Post-notification permission is available", "已具备通知发布权限")
                                        else -> tr("Requires notification permission in YPlugs", "需在 YPlugs 授予通知权限")
                                    }
                                )
                            ),
                            groups = listOf(
                                PluginStatusGroup(
                                    "queue",
                                    tr("Task queue", "任务队列"),
                                    tr("${allItems.size} task(s) · ${human(speed)}/s", "${allItems.size} 个任务 · ${human(speed)}/s"),
                                    listOf(
                                        PluginStatusRow(tr("Total tasks", "总任务"), allItems.size.toString(), tr("Stored in the local repository", "保存在本地任务仓库"), if (allItems.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.ACCENT),
                                        PluginStatusRow(tr("Downloading", "下载中"), downloading.toString(), tr("Connecting or downloading", "连接中或下载中"), if (downloading > 0) YHostedTone.INFO else YHostedTone.NEUTRAL),
                                        PluginStatusRow(tr("Pending / scheduled", "等待 / 定时"), pending.toString(), tr("Waiting for a slot or schedule", "等待并发槽或定时"), if (pending > 0) YHostedTone.WARNING else YHostedTone.NEUTRAL),
                                        PluginStatusRow(tr("Completed", "已完成"), completed.toString(), tr("Finished downloads", "已完成下载"), if (completed > 0) YHostedTone.SUCCESS else YHostedTone.NEUTRAL),
                                        PluginStatusRow(tr("Failed / cancelled", "失败 / 已取消"), (failed + allItems.count { it.state == YDownloadState.Cancelled }).toString(), tr("Need retry or cleanup", "需要重试或清理"), if (failed > 0) YHostedTone.DANGER else YHostedTone.NEUTRAL),
                                        PluginStatusRow(tr("Current speed", "当前速度"), human(speed) + "/s", tr("Downloaded ${human(downloaded)}", "已下载 ${human(downloaded)}"), YHostedTone.ACCENT),
                                        PluginStatusRow(tr("Free space", "可用空间"), human(free), tr("Total ${human(total)}", "总计 ${human(total)}"), YHostedTone.NEUTRAL)
                                    )
                                ),
                                PluginStatusGroup(
                                    "policy",
                                    tr("Download policy", "下载策略"),
                                    tr("${currentSettings.defaultBackend} · ${currentSettings.maxConcurrentDownloads} concurrent", "${currentSettings.defaultBackend} · 并发 ${currentSettings.maxConcurrentDownloads}"),
                                    listOf(
                                        PluginStatusRow(tr("Default backend", "默认后端"), currentSettings.defaultBackend.name, tr("System or private segmented backend", "系统下载或私有多线程后端"), YHostedTone.ACCENT),
                                        PluginStatusRow(tr("Concurrent tasks", "并行任务"), currentSettings.maxConcurrentDownloads.toString(), tr("Queue concurrency", "队列并发数"), YHostedTone.INFO),
                                        PluginStatusRow(tr("Download folder", "下载目录"), currentSettings.defaultTreeUri?.ifBlank { null } ?: tr("App default", "应用默认目录"), if (documentsGranted) tr("Documents capability granted", "已授予 documents 能力") else tr("Documents capability not granted", "未授予 documents 能力"), if (documentsGranted) YHostedTone.SUCCESS else YHostedTone.WARNING),
                                        PluginStatusRow(tr("Task notifications", "任务通知"), if (!notifications) tr("Disabled", "已关闭") else if (postNotifications) tr("Ready", "可用") else tr("Permission needed", "需要通知权限"), "", if (notificationsReady) YHostedTone.SUCCESS else if (notifications) YHostedTone.WARNING else YHostedTone.NEUTRAL),
                                        PluginStatusRow(tr("System DownloadManager policy", "系统 DownloadManager 策略"), if (systemPatch) tr("Enabled", "已启用") else tr("Disabled", "已关闭"), tr("$targetCount target package(s)", "$targetCount 个目标应用"), if (systemPatch) YHostedTone.INFO else YHostedTone.NEUTRAL),
                                        PluginStatusRow(tr("Network state", "网络状态"), if (services.capabilityGranted("network_state")) tr("Available", "可用") else tr("Unavailable", "不可用"), tr("Metered / roaming checks", "流量与漫游判断"), if (services.capabilityGranted("network_state")) YHostedTone.SUCCESS else YHostedTone.NEUTRAL)
                                    )
                                ),
                                PluginStatusGroup(
                                    "runtime",
                                    tr("Plugin runtime", "插件运行状态"),
                                    state.status.ifBlank { if (active) tr("Running", "运行中") else tr("Stopped", "已停止") },
                                    listOf(
                                        PluginStatusRow(tr("Engine", "下载引擎"), if (active) tr("Running", "运行中") else tr("Stopped", "已停止"), tr("Queue pump and foreground sync", "队列泵与前台同步"), if (active) YHostedTone.SUCCESS else YHostedTone.NEUTRAL),
                                        PluginStatusRow(tr("Recent status", "最近状态"), state.status.ifBlank { "—" }, tr("Latest operation result", "最近一次操作结果"), if (state.status.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                        PluginStatusRow(tr("Scope status", "作用域状态"), if (state.scopeStatus.isBlank()) tr("Not checked", "尚未检查") else tr("Available", "有输出"), state.scopeStatus.lineSequence().take(3).joinToString(" · "), if (state.scopeStatus.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO)
                                    )
                                )
                            ),
                            metrics = listOf(
                                PluginStatusMetric(tr("Active", "下载中"), downloading.toString(), tr("Pending $pending", "等待 $pending"), if (downloading > 0) YHostedTone.INFO else YHostedTone.NEUTRAL),
                                PluginStatusMetric(tr("Pending / scheduled", "等待 / 定时"), pending.toString(), tr("Waiting for a slot or schedule", "等待并发槽或定时"), if (pending > 0) YHostedTone.WARNING else YHostedTone.NEUTRAL),
                                PluginStatusMetric(tr("Completed", "已完成"), completed.toString(), tr("Total ${allItems.size}", "总任务 ${allItems.size}"), if (completed > 0) YHostedTone.SUCCESS else YHostedTone.NEUTRAL),
                                PluginStatusMetric(tr("Failed / cancelled", "失败 / 已取消"), (failed + allItems.count { it.state == YDownloadState.Cancelled }).toString(), tr("Need retry or cleanup", "需要重试或清理"), if (failed > 0) YHostedTone.DANGER else YHostedTone.NEUTRAL),
                                PluginStatusMetric(tr("Speed", "当前速度"), human(speed) + "/s", tr("Downloaded ${human(downloaded)}", "已下载 ${human(downloaded)}"), YHostedTone.ACCENT),
                                PluginStatusMetric(tr("Free space", "可用空间"), human(free), tr("Total ${human(total)}", "总计 ${human(total)}"), YHostedTone.INFO),
                                PluginStatusMetric(tr("System Hook", "系统 Hook"), if (systemPatch) "$targetCount" else tr("Off", "关闭"), tr("Target packages", "目标应用"), if (systemPatch) YHostedTone.ACCENT else YHostedTone.NEUTRAL),
                                PluginStatusMetric(tr("Throttle rules", "节流规则"), runCatching { parseDownloadThrottleRules(throttleApps).size }.getOrDefault(0).toString(), tr("Per-app per-minute limits", "按应用每分钟配额"), YHostedTone.INFO)
                            ),
                        ),
                        zh = zh,
                        pluginId = "ydownload",
                        onRefresh = {
                            refreshScope(zh)
                            scope.launch { runCatching { repository.refresh() } }
                        }
                    )
                }
                0 -> Column(Modifier.fillMaxSize()) {
                    if (state.status.isNotBlank()) {
                        YHostedBanner(text = state.status, tone = YHostedTone.INFO, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                    }
                    YHostedActionRow(
                        title = tr("Queue & import actions", "队列与导入操作"),
                        summary = tr("Pause/resume/retry, import URLs, export tasks and task details", "暂停/继续/重试、导入链接、导出任务与任务详情"),
                        icon = "tune",
                        onClick = { actionsOpen = true }
                    )
                    YHostedSearchBar(
                        query = searchQuery,
                        onQueryChange = { searchQuery = it },
                        chips = filterLabels.mapIndexed { index, label ->
                            YHostedFilterChip(index.toString(), label, index == filterIndex, filterCounts.getOrElse(index) { -1 })
                        },
                        onFilter = { id -> filterIndex = id.toIntOrNull() ?: 0 },
                        sortOptions = sortLabels,
                        onSort = { label -> sortIndex = sortLabels.indexOf(label).coerceAtLeast(0) },
                        selectedSort = sortLabels.getOrNull(sortIndex)
                    )
                    YHostedDownloadCenter(
                        items = centerItems,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        onPause = { entry -> findItem(entry.id)?.let { item -> runAction(zh) { engine.pause(item.id) } } },
                        onResume = { entry -> findItem(entry.id)?.let { item -> runAction(zh) { engine.start(item.id) } } },
                        onCancel = { entry -> findItem(entry.id)?.let { item -> runAction(zh) { engine.cancel(item.id) } } },
                        onRetry = { entry -> findItem(entry.id)?.let { item -> runAction(zh) { engine.start(item.id) } } },
                        onRemove = { entry -> findItem(entry.id)?.let { item -> deleteOnlyConfirmId = item.id } },
                        onOpen = { entry -> menuItemId = entry.id },
                        onClearFinished = { clearCompletedConfirm = true }
                    )
                }
                1 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YHostedBanner(
                        text = tr("Choose a backend, then tune available options and timing. Metadata is read before the task is added.", "选择后端并按需设置线程、限速与定时，提交后会先读取远端元数据。"),
                        tone = YHostedTone.INFO
                    )
                    YSection(tr("Task information", "任务信息")) {
                        YHostedActionRow(tr("Download URL", "下载地址"), icon = "link", value = url.ifBlank { "https://…" }, onClick = { editUrlOpen = true })
                        YHostedActionRow(tr("Filename (automatic if blank)", "文件名（可自动获取）"), icon = "file", value = name.ifBlank { tr("automatic", "自动") }, onClick = { editNameOpen = true })
                        YHostedChoiceRow(tr("Backend", "下载后端"), listOf(word("系统下载", "System DownloadManager"), word("私有多线程下载", "Private segmented download")), backendIndex, { backendIndex = it })
                    }
                    YSection(tr("Download options", "下载选项")) {
                        if (backendIndex == 1) {
                        YHostedSliderRow(
                            title = tr("Threads", "线程数"),
                            value = (threads.toIntOrNull() ?: 4).coerceIn(1, 16),
                            range = 1..16,
                            onValueChange = { threads = it.toString() },
                            summary = tr("Segmented threads for the private backend", "私有后端的分段线程数量")
                        )
                        YHostedSliderRow(
                            title = tr("Task speed limit", "任务限速"),
                            value = (limit.toIntOrNull() ?: 0).coerceIn(0, 102400),
                            range = 0..102400,
                            step = 1024,
                            unit = " KiB/s",
                            onValueChange = { limit = it.toString() },
                            summary = tr("0 means unlimited", "0 表示不限速")
                        )
                        } else {
                            YSummary(tr("Threads and task speed limit apply to the private segmented backend only.", "线程数与任务限速仅对私有多线程后端生效。"))
                        }
                        if (scheduleAt.isBlank()) {
                        YHostedSliderRow(
                            title = tr("Start delay", "延迟开始"),
                            value = (minutes.toIntOrNull() ?: 0).coerceIn(0, 120),
                            range = 0..120,
                            step = 5,
                            unit = tr(" min", " 分钟"),
                            onValueChange = { minutes = it.toString() },
                            summary = tr("0 starts immediately", "0 表示立即开始")
                        )
                        } else {
                            YSummary(tr("A scheduled date/time is set; it overrides the start delay.", "已设置定时日期时间，将优先于延迟开始。"))
                        }
                        YHostedActionRow(
                            tr("Schedule date/time (optional)", "定时日期时间（可选）"),
                            icon = "clock",
                            value = scheduleAt.ifBlank { tr("not set (use delay)", "未设置（使用延迟）") },
                            onClick = { scheduleAtOpen = true }
                        )
                        if (scheduleAt.isNotBlank()) {
                            YHostedActionRow(tr("Clear scheduled date/time", "清除定时日期时间"), icon = "close", onClick = { scheduleAt = "" })
                        }
                        YHostedActionRow(
                            tr("Advanced request settings", "高级请求设置"),
                            icon = "settings",
                            value = if (listOf(referer, agent, cookies, username, password, headersText).any { it.isNotBlank() }) tr("configured", "已配置") else tr("none", "未配置"),
                            onClick = { editAdvancedOpen = true }
                        )
                        YSummary(tr("Advanced requests use private HTTPS downloads without redirects.", "高级请求使用 HTTPS 私有下载，且不会跟随重定向。"))
                    }
                    YHostedActionRow(tr("Add download", "加入下载任务"), icon = "download", tone = YHostedTone.SUCCESS, onClick = {
                        val address = url.trim()
                        val parsed = address.toHttpUrlOrNull()
                        val filename = name
                        val threadCount = threads.toIntOrNull()
                        val speed = limit.toLongOrNull()
                        val delayMinutes = minutes.toLongOrNull()
                        if (parsed == null || parsed.username.isNotEmpty() || parsed.password.isNotEmpty() || threadCount == null || threadCount !in 1..16 || speed == null || speed !in 0..1_000_000 || delayMinutes == null || delayMinutes !in 0..10080) {
                            setStatus(tr("Check URL and parameters", "请检查下载地址及参数"))
                        } else {
                            val selected = if (backendIndex == 0) YDownloadBackend.System else YDownloadBackend.Private
                            val config = settings.settings.value
                            val request = runCatching { buildHeaders(address, selected, config.defaultUserAgent.ifBlank { null }, referer, agent, cookies, username, password, headersText) }.getOrElse {
                                setStatus(tr("Check request fields, HTTPS and private backend settings", "检查请求字段及 HTTPS 和私有下载设置"))
                                null
                            }
                            if (request != null) {
                                val titleCandidate = filename.ifBlank { null }
                                val resolvedTitle = try {
                                    safeName(titleCandidate ?: "download")
                                } catch (_: Exception) {
                                    setStatus(tr("Invalid filename", "文件名无效"))
                                    null
                                }
                                if (resolvedTitle != null) {
                                    setStatus(tr("Reading download metadata…", "读取下载信息…"))
                                    runAction(zh, onDone = {
                                        referer = ""; agent = ""; cookies = ""; username = ""; password = ""; headersText = ""
                                        mode = 0
                                        setStatus(tr("Download added", "已加入下载任务"))
                                    }) {
                                        val info = metadata.fetch(address, request.referer, request.userAgent, request.cookies, request.username, request.password, request.custom).getOrNull()
                                        val title = safeName(filename.ifBlank { info?.fileName ?: parsed.pathSegments.lastOrNull().orEmpty().ifBlank { "download" } })
                                        val scheduledAt = if (scheduleAt.isNotBlank()) parseScheduleAt(scheduleAt) else if (delayMinutes > 0) System.currentTimeMillis() + delayMinutes * 60000 else null
                                        if (scheduleAt.isNotBlank() && scheduledAt == null) {
                                            setStatus(tr("Invalid schedule time (yyyy-MM-dd HH:mm, future)", "定时时间无效（yyyy-MM-dd HH:mm，需晚于当前）"))
                                            return@runAction
                                        }
                                        val id = repository.add(YDownloadRequest(backend = selected, url = address, fileName = title, mimeType = info?.mimeType.orEmpty(),
                                            totalBytes = info?.totalBytes ?: -1L, supportsRanges = info?.supportsRanges ?: false, userAgent = request.userAgent, referer = request.referer, cookies = request.cookies,
                                            username = request.username, password = request.password, customHeaders = request.custom,
                                            destinationTreeUri = config.defaultTreeUri, threadCount = threadCount, speedLimitBytesPerSecond = speed * 1024,
                                            scheduledAtMillis = scheduledAt), false)
                                        if (scheduledAt == null) engine.start(id) else scheduleHostedJob(id, scheduledAt)
                                    }
                                }
                            }
                        }
                    })
                }
                2 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(tr("Download policy", "下载策略")) {
                        YHostedChoiceRow(tr("Default backend", "默认后端"), listOf(word("默认后端：系统下载", "Default backend: system"), word("默认后端：私有多线程", "Default backend: private")), defaultBackendIndex, { defaultBackendIndex = it })
                        YHostedSliderRow(
                            title = tr("Default threads", "默认线程数"),
                            value = (defaultThreads.toIntOrNull() ?: 4).coerceIn(1, 16),
                            range = 1..16,
                            onValueChange = { defaultThreads = it.toString() },
                            summary = tr("Default segmented threads for private backend", "私有后端的默认分段线程")
                        )
                        YHostedSliderRow(
                            title = tr("Concurrent tasks", "并行任务"),
                            value = (parallel.toIntOrNull() ?: 3).coerceIn(1, 8),
                            range = 1..8,
                            onValueChange = { parallel = it.toString() },
                            summary = tr("Simultaneous download tasks", "同时运行的下载任务数量")
                        )
                        YHostedSliderRow(
                            title = tr("Global speed limit", "全局限速"),
                            value = (globalSpeed.toLongOrNull()?.toInt() ?: 0).coerceIn(0, 102400),
                            range = 0..102400,
                            step = 1024,
                            unit = " KiB/s",
                            onValueChange = { globalSpeed = it.toString() },
                            summary = tr("0 means unlimited", "0 表示不限速")
                        )
                        YHostedSliderRow(
                            title = tr("Retry limit", "最大重试"),
                            value = (counters.toIntOrNull() ?: 0).coerceIn(0, 10),
                            range = 0..10,
                            onValueChange = { counters = it.toString() },
                            summary = tr("Automatic retries for failed tasks", "失败任务自动重试次数")
                        )
                    }
                    YHostedActionRow(
                        title = if (showAdvancedDownload) tr("Hide User-Agent & network options", "收起 User-Agent 与网络选项") else tr("Show User-Agent & network options", "展开 User-Agent 与网络选项"),
                        summary = tr("User-Agent presets, Wi-Fi only, resume, retry, SHA-256 and notifications", "User-Agent 预设、仅 Wi-Fi、续传、重试、SHA-256 与通知"),
                        icon = if (showAdvancedDownload) "chevron-up" else "chevron-down",
                        onClick = { showAdvancedDownload = !showAdvancedDownload }
                    )
                    if (showAdvancedDownload) {
                        YSection(tr("User-Agent", "User-Agent")) {
                            YHostedActionRow(tr("Default User-Agent (blank uses built-in)", "默认 User-Agent（留空用内置）"), icon = "edit", value = defaultUa.ifBlank { tr("built-in", "内置") }, onClick = { editDefaultUaOpen = true })
                            YHostedActionRow(tr("User-Agent presets", "User-Agent 预设"), icon = "tune", value = tr("Desktop Chrome / Mobile Safari / Android WebView", "桌面 Chrome / 移动 Safari / Android WebView"), onClick = { uaPresetOpen = true })
                        }
                        YSection(tr("Network & behavior", "网络与行为")) {
                            YHostedSwitchRow(tr("Wi-Fi only", "仅 Wi-Fi"), wifiOnly, { wifiOnly = it })
                            YHostedSwitchRow(tr("Resume after network returns", "网络恢复后继续"), autoResume, { autoResume = it })
                            YHostedSwitchRow(tr("Automatic retry", "自动重试"), autoRetry, { autoRetry = it })
                            YHostedSwitchRow(tr("Calculate SHA-256", "计算 SHA-256"), calculateSha, { calculateSha = it })
                            YHostedSwitchRow(tr("Task notifications", "任务通知"), notifications, { notifications = it })
                        }
                    }
                    YSection(tr("Download folder", "下载目录")) {
                        YHostedKeyValueRow(YHostedKeyValue(tr("Current folder", "当前目录"), currentSettings.defaultTreeUri?.ifBlank { null } ?: tr("app default", "应用默认目录")))
                        YHostedKeyValueRow(YHostedKeyValue(tr("Free space", "可用空间"), human(free) + " / " + human(total)))
                        YHostedActionRow(tr("Select download folder", "选择下载目录"), icon = "folder", onClick = { pickDownloadFolder() })
                        YHostedActionRow(tr("Use default download directory", "使用默认下载目录"), icon = "restore", onClick = { runAction(zh) { settings.save(mapOf("tree" to "")) } })
                    }
                    YSection(tr("Save download settings", "保存下载设置")) {
                        YSummary(tr("Saves download policy, folder selection and system hook policy together.", "统一保存下载策略、下载目录选择与系统 Hook 策略。"))
                        YHostedActionRow(tr("Save download settings", "保存下载设置"), icon = "save", tone = YHostedTone.SUCCESS, onClick = saveAllSettings)
                    }
                    YSection(tr("Danger zone", "危险操作")) {
                        YSummary(tr("Restoring defaults resets download policy, folder selection, advanced request options and system hook policy.", "恢复默认设置会重置下载策略、下载目录、高级请求选项与系统 Hook 策略。"))
                        YHostedActionRow(tr("Restore default settings", "恢复默认设置"), icon = "restore", tone = YHostedTone.WARNING, onClick = { restoreDefaultsConfirm = true })
                    }
                }
                3 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(tr("System DownloadManager request policy (target apps)", "系统 DownloadManager 请求策略（目标应用）")) {
                        YHostedSwitchRow(tr("Enable system DownloadManager policy", "启用系统下载请求策略"), systemPatch, { systemPatch = it })
                        YSummary(tr(
                            "Applied to DownloadManager.enqueue inside target app processes after saving: only tightens request policy and fails open; exceeding a per-app per-minute quota tightens network policy to defer the download without swallowing the call.",
                            "保存后对目标应用进程中的 DownloadManager.enqueue 生效：仅收紧请求策略，失败保持系统原行为；超过按应用每分钟配额时收紧网络策略延迟下载，不吞掉调用。"
                        ))
                        YHostedActionRow(tr("Target packages for DownloadManager policy (comma-separated)", "目标应用包名（逗号分隔，启用系统下载请求策略）"), icon = "apps", value = if (targetApps.isBlank()) tr("none", "无") else targetApps.split(',', ';', ' ', '\t', '\n').count { it.isNotBlank() }.toString() + tr(" package(s)", " 个"), onClick = { editTargetsOpen = true })
                        YHostedActionRow(tr("Per-app throttle pkg:requestsPerMinute (comma-separated, default 30)", "按应用节流 pkg:每分钟请求数（逗号分隔，默认 30）"), icon = "tune", value = if (throttleApps.isBlank()) tr("none", "无") else runCatching { parseDownloadThrottleRules(throttleApps).size }.getOrDefault(0).toString() + tr(" rule(s)", " 条"), onClick = { editThrottleOpen = true })
                        YHostedSwitchRow(tr("Allow metered networks", "允许流量网络"), allowMetered, { allowMetered = it })
                        YHostedSwitchRow(tr("Allow roaming networks", "允许漫游网络"), allowRoaming, { allowRoaming = it })
                        YHostedSwitchRow(tr("Notify on completion", "完成时通知"), notifyCompleted, { notifyCompleted = it })
                        YHostedSwitchRow(tr("Require charging", "仅充电时下载"), requireCharging, { requireCharging = it })
                        YHostedSwitchRow(tr("Require device idle", "仅空闲时下载"), requireIdle, { requireIdle = it })
                    }
                    YSection(tr("Save system hook policy", "保存系统 Hook 策略")) {
                        YSummary(tr("The DownloadManager policy switches, target packages and throttle rules above are applied after saving.", "上方的系统下载请求策略开关、目标应用与节流规则在保存后生效。"))
                        YHostedActionRow(tr("Save download & system hook settings", "保存下载与系统 Hook 设置"), icon = "save", tone = YHostedTone.SUCCESS, onClick = saveAllSettings)
                    }
                    YSection(tr("LSPosed hook scope (DownloadManager policy)", "LSPosed Hook 作用域（DownloadManager 策略）")) {
                        YSummary(tr("Recommended scope: configured target apps plus user apps holding INTERNET permission. Adding scope requires confirmation in the system dialog and a target process restart.",
                            "推荐作用域：已配置目标应用 + 拥有 INTERNET 权限的用户应用。加入作用域需在系统弹窗确认并重启目标进程。"))
                        if (state.scopeStatus.isNotBlank()) YHostedLogView(state.scopeStatus)
                        YHostedActionRow(tr("Check LSPosed connection & scope", "检查 LSPosed 连接与作用域"), icon = "status", onClick = { refreshScope(zh) })
                        YHostedActionRow(tr("Add configured targets to scope", "将已配置目标加入作用域"), icon = "add", onClick = {
                            val pkgs = settings.settings.value.targets.split(',', ';', ' ', '\t', '\n').map { it.trim().substringBefore(':') }.filter { it.isNotEmpty() }
                            scopeRequest(pkgs, zh, tr("Add targets", "加入目标"))
                        })
                        YHostedActionRow(tr("Auto-detect & add recommended scope (user apps with INTERNET)", "自动检测并加入推荐作用域（含 INTERNET 的用户应用）"), icon = "search", onClick = {
                            scopeRequest(recommendedScopePackages(context), zh, tr("Auto scope", "自动作用域"))
                        })
                        YHostedActionRow(tr("Hot reload target hooks", "热重载目标 Hook"), icon = "refresh", onClick = {
                            scope.launch {
                                val response = pluginHost.call("download.scope", JSONObject().put("action", "reload"))
                                ui.update { it.copy(status = if (response.optBoolean("ok")) tr("Hot reload requested", "已请求热重载") else tr("Reload failed: ", "重载失败：") + response.optString("status")) }
                            }
                        })
                        YHostedActionRow(tr("Remove configured targets from scope", "从作用域移除已配置目标"), icon = "close", tone = YHostedTone.WARNING, onClick = {
                            val pkgs = settings.settings.value.targets.split(',', ';', ' ', '\t', '\n').map { it.trim().substringBefore(':') }.filter { it.isNotEmpty() }
                            scope.launch {
                                val args = JSONObject().put("action", "remove").put("packages", JSONArray(pkgs.distinct()))
                                val response = pluginHost.call("download.scope", args)
                                ui.update { it.copy(status = if (response.optBoolean("ok")) tr("Scope removal requested", "已请求移除作用域") else tr("Remove failed: ", "移除失败：") + response.optString("status")) }
                                refreshScope(zh)
                            }
                        })
                    }

                }
                else -> Unit

            }
        }

        if (actionsOpen) {
            val sheetActions = (queueActions + dataActions).map { (item, action) ->
                YHostedAction(item.title, item.icon, item.badgeTone, item.enabled, Runnable {
                    actionsOpen = false
                    action()
                })
            }
            YHostedActionSheet(tr("Queue & import actions", "队列与导入操作"), sheetActions, onDismiss = { actionsOpen = false })
        }
        menuItemId?.let { id ->
            val item = allItems.firstOrNull { it.id == id }
            if (item == null) menuItemId = null
            else {
                val labels = listOf(
                    word("启动 / 继续", "Start / resume"), word("暂停", "Pause"), word("取消任务", "Cancel"), word("查看详情", "Details"),
                    word("打开文件", "Open file"), word("删除任务及文件", "Delete task and file"), word("仅删除任务（保留文件）", "Delete task only (keep file)"),
                    word("分享文件", "Share file"), word("复制下载链接", "Copy download URL"), word("打开保存文件夹", "Open output folder"), word("重新下载", "Download again")
                )
                val canEdit = item.canEditRequest()
                val allLabels = if (canEdit) labels + word("编辑请求", "Edit request") else labels
                val actions = allLabels.mapIndexed { which, label ->
                    YHostedAction(label, null, if (which == 5 || which == 6) YHostedTone.DANGER else YHostedTone.ACCENT, true, Runnable {
                        menuItemId = null
                        when (which) {
                            0 -> if (item.state != YDownloadState.Completed && item.state != YDownloadState.Cancelled) engine.start(item.id)
                            1 -> runAction(zh) { engine.pause(item.id) }
                            2 -> runAction(zh) { engine.cancel(item.id) }
                            3 -> detailItemId = item.id
                            4 -> {
                                val output = item.outputUri
                                if (output == null) setStatus(tr("File unavailable", "文件不可打开"))
                                else openUri(context, Uri.parse(output), item.mimeType, zh)
                            }
                            5 -> deleteConfirmId = item.id
                            6 -> deleteOnlyConfirmId = item.id
                            7 -> try {
                                val uri = Uri.parse(requireNotNull(item.outputUri))
                                context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(item.mimeType.ifBlank { "*/*" }).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), word("分享文件", "Share file")))
                            } catch (_: Exception) { setStatus(tr("File unavailable", "文件不可分享")) }
                            8 -> {
                                val copied = runCatching { pluginHost.writeClipboard("YDownload URL", item.url) }.getOrDefault(false)
                                setStatus(if (copied) tr("Download URL copied", "已复制下载链接") else tr("Clipboard not granted or copy failed", "未授权剪贴板或复制失败"))
                            }
                            9 -> try {
                                val uri = Uri.parse(item.destinationTreeUri ?: requireNotNull(item.outputUri))
                                context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "vnd.android.document/directory").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                            } catch (_: Exception) { setStatus(tr("Output folder unavailable", "无法打开保存文件夹")) }
                            10 -> runAction(zh) {
                                val newId = repository.add(YDownloadRequest(backend = item.backend, url = item.url, fileName = item.fileName, mimeType = item.mimeType,
                                    totalBytes = -1L, supportsRanges = item.supportsRanges, userAgent = item.userAgent, referer = item.referer, cookies = item.cookies,
                                    username = item.username, password = item.password, customHeaders = item.customHeaders, destinationTreeUri = item.destinationTreeUri,
                                    threadCount = item.threadCount, speedLimitBytesPerSecond = item.speedLimitBytesPerSecond), false)
                                engine.start(newId)
                            }
                            11 -> editItemId = item.id
                        }
                    })
                }
                YHostedActionSheet(item.fileName, actions, onDismiss = { menuItemId = null })
            }
        }

        deleteConfirmId?.let { id ->
            val item = allItems.firstOrNull { it.id == id }
            if (item == null) deleteConfirmId = null
            else YHostedConfirmDialog(
                title = word("删除文件？", "Delete file?"),
                message = item.fileName,
                danger = true,
                onConfirm = {
                    deleteConfirmId = null
                    runAction(zh) { engine.remove(item, true) }
                },
                onDismiss = { deleteConfirmId = null }
            )
        }
        deleteOnlyConfirmId?.let { id ->
            val item = allItems.firstOrNull { it.id == id }
            if (item == null) deleteOnlyConfirmId = null
            else YHostedConfirmDialog(
                title = word("仅删除任务？", "Delete task only?"),
                message = item.fileName,
                danger = true,
                onConfirm = {
                    deleteOnlyConfirmId = null
                    runAction(zh) { engine.remove(item, false) }
                },
                onDismiss = { deleteOnlyConfirmId = null }
            )
        }
        if (clearCompletedConfirm) {
            val targets = allItems.filter { it.state == YDownloadState.Completed }
            YHostedConfirmDialog(
                title = word("清理已完成任务？", "Clear completed tasks?"),
                message = word("将删除 ", "Removes ") + targets.size + word(" 个已完成任务及其文件。", " completed tasks and their files."),
                danger = true,
                onConfirm = {
                    clearCompletedConfirm = false
                    runAction(zh) { targets.forEach { engine.remove(it, true) } }
                },
                onDismiss = { clearCompletedConfirm = false }
            )
        }
        if (clearCancelledConfirm) {
            val targets = allItems.filter { it.state == YDownloadState.Completed || it.state == YDownloadState.Cancelled }
            YHostedConfirmDialog(
                title = word("清理已完成和已取消任务？", "Clear completed and cancelled tasks?"),
                message = word("将删除 ", "Removes ") + targets.size + word(" 个任务及其文件。", " tasks and their files."),
                danger = true,
                onConfirm = {
                    clearCancelledConfirm = false
                    runAction(zh) { targets.forEach { engine.remove(it, true) } }
                },
                onDismiss = { clearCancelledConfirm = false }
            )
        }
        if (scheduleAtOpen) {
            YHostedPromptDialog(
                title = word("定时日期时间", "Schedule date/time"),
                initial = scheduleAt,
                hint = word("yyyy-MM-dd HH:mm（本地时间，留空清除）", "yyyy-MM-dd HH:mm (local, blank clears)"),
                onSave = { raw ->
                    scheduleAtOpen = false
                    val text = raw.trim()
                    if (text.isEmpty()) { scheduleAt = "" }
                    else if (parseScheduleAt(text) == null) setStatus(word("时间格式无效或已过去", "Invalid or past date/time"))
                    else scheduleAt = text
                },
                onDismiss = { scheduleAtOpen = false }
            )
        }
        if (textImportOpen) {
            YHostedPromptDialog(
                title = word("从文本文件导入 URL", "Import URLs from text file"),
                initial = "",
                hint = word("content:// 或 file:// 或绝对路径", "content://, file:// or absolute path"),
                onSave = { raw ->
                    textImportOpen = false
                    try {
                        val content = readTextFile(context, raw)
                        importUrlsFromText(context, content)
                    } catch (_: Exception) { setStatus(word("文件无法读取或过大", "File unreadable or too large")) }
                },
                onDismiss = { textImportOpen = false }
            )
        }
        if (importOpen) {
            YHostedPromptDialog(
                title = word("批量导入下载链接", "Import download URLs"),
                initial = importInitial,
                multiline = true,
                hint = word("每行一个 URL（最多 20 个）", "One URL per line (max 20)"),
                saveLabel = word("导入", "Import"),
                onSave = { raw ->
                    importOpen = false
                    val urls = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(20)
                    if (urls.isEmpty()) setStatus(word("没有有效 URL", "No URLs"))
                    else {
                        val cfg = settings.settings.value
                        val backendChoice = cfg.defaultBackend
                        runAction(zh) {
                            var added = 0
                            for (address in urls) {
                                val parsed = address.toHttpUrlOrNull() ?: continue
                                if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) continue
                                val title = safeName(parsed.pathSegments.lastOrNull()?.ifBlank { null } ?: "download")
                                val id = repository.add(YDownloadRequest(backend = backendChoice, url = address, fileName = title,
                                    destinationTreeUri = cfg.defaultTreeUri, threadCount = cfg.defaultThreadCount), false)
                                engine.start(id)
                                added++
                            }
                            val count = added
                            mainHandler.post { setStatus(word("已导入 ", "Imported ") + count + word(" 个任务", " tasks")) }
                        }
                    }
                },
                onDismiss = { importOpen = false }
            )
        }
        exportJson?.let { full ->
            val preview = if (full.length > 1500) full.take(1500) + "\n…" else full
            YHostedResultPanel(
                title = word("任务列表 JSON", "Task list JSON"),
                message = preview,
                onDismiss = { exportJson = null },
                actions = listOf(YHostedAction(word("复制", "Copy"), null, YHostedTone.ACCENT, true, Runnable {
                    runCatching { pluginHost.writeClipboard("YDownload tasks", full) }
                    setStatus(word("已复制任务列表", "Task list copied"))
                }))
            )
        }
        detailItemId?.let { id ->
            val item = allItems.firstOrNull { it.id == id }
            if (item == null) detailItemId = null
            else {
                val detail = detailText(item)
                YHostedResultPanel(
                    title = item.fileName,
                    message = detail,
                    onDismiss = { detailItemId = null },
                    actions = listOf(YHostedAction(word("复制详情", "Copy details"), null, YHostedTone.ACCENT, true, Runnable {
                        runCatching { pluginHost.writeClipboard("YDownload task", detail) }
                        setStatus(word("已复制任务详情", "Task details copied"))
                    }))
                )
            }
        }
        editItemId?.let { id ->
            val item = allItems.firstOrNull { it.id == id }
            if (item == null) editItemId = null
            else {
                YHostedFormDialog(
                    title = word("编辑请求", "Edit request"),
                    fields = listOf(
                        YHostedFormField("referer", "Referer", item.referer.orEmpty()),
                        YHostedFormField("agent", word("User-Agent（留空用默认）", "User-Agent (blank uses default)"), item.userAgent.orEmpty()),
                        YHostedFormField("cookies", "Cookie", item.cookies.orEmpty()),
                        YHostedFormField("username", word("HTTP Basic 用户名", "HTTP Basic username"), item.username.orEmpty()),
                        YHostedFormField("password", word("HTTP Basic 密码", "HTTP Basic password"), item.password.orEmpty(), secret = true),
                        YHostedFormField("headers", word("每行一个请求头：名称: 值", "One header per line: Name: Value"), item.customHeaders.entries.joinToString("\n") { (name, value) -> "$name: $value" }, multiline = true)
                    ),
                    validator = { values ->
                        val result = runCatching {
                            buildHeaders(item.url, item.backend, null,
                                values["referer"].orEmpty(), values["agent"].orEmpty(), values["cookies"].orEmpty(),
                                values["username"].orEmpty(), values["password"].orEmpty(), values["headers"].orEmpty())
                        }
                        result.exceptionOrNull()?.let { word("检查请求字段及 HTTPS 和私有下载设置", "Check request fields, HTTPS and private backend settings") }
                    },
                    onSave = { values ->
                        val request = buildHeaders(item.url, item.backend, null,
                            values["referer"].orEmpty(), values["agent"].orEmpty(), values["cookies"].orEmpty(),
                            values["username"].orEmpty(), values["password"].orEmpty(), values["headers"].orEmpty())
                        editItemId = null
                        runAction(zh, onError = { setStatus(word("任务已开始或无法编辑", "Task has started or cannot be edited")) }) {
                            engine.editRequest(item.id, request)
                        }
                    },
                    onDismiss = { editItemId = null }
                )
            }
        }
        if (editUrlOpen) {
            YHostedPromptDialog(title = "URL", initial = url, hint = "https://…", onSave = { url = it; editUrlOpen = false }, onDismiss = { editUrlOpen = false })
        }
        if (editNameOpen) {
            YHostedPromptDialog(title = word("文件名（可自动获取）", "Filename (automatic if blank)"), initial = name, onSave = { name = it; editNameOpen = false }, onDismiss = { editNameOpen = false })
        }
        if (editThreadsOpen) {
            YHostedPromptDialog(title = word("线程数 1–16", "Threads 1-16"), initial = threads, numeric = true,
                validator = { raw -> if (raw.toIntOrNull()?.let { it in 1..16 } != true) word("线程数 1–16", "Threads 1-16") else null },
                onSave = { threads = it; editThreadsOpen = false }, onDismiss = { editThreadsOpen = false })
        }
        if (editLimitOpen) {
            YHostedPromptDialog(title = word("任务限速 KiB/s，0 不限", "Task speed limit KiB/s, 0 unlimited"), initial = limit, numeric = true,
                validator = { raw -> if (raw.toLongOrNull()?.let { it in 0..1_000_000 } != true) word("任务限速 KiB/s，0 不限", "Task speed limit KiB/s, 0 unlimited") else null },
                onSave = { limit = it; editLimitOpen = false }, onDismiss = { editLimitOpen = false })
        }
        if (editMinutesOpen) {
            YHostedPromptDialog(title = word("多少分钟后开始，0 立即", "Start after minutes, 0 now"), initial = minutes, numeric = true,
                validator = { raw -> if (raw.toLongOrNull()?.let { it in 0..10080 } != true) word("多少分钟后开始，0 立即", "Start after minutes, 0 now") else null },
                onSave = { minutes = it; editMinutesOpen = false }, onDismiss = { editMinutesOpen = false })
        }
        if (editAdvancedOpen) {
            YHostedFormDialog(
                title = word("高级请求设置", "Advanced request settings"),
                fields = listOf(
                    YHostedFormField("referer", "Referer", referer),
                    YHostedFormField("agent", word("User-Agent（留空用默认）", "User-Agent (blank uses default)"), agent),
                    YHostedFormField("cookies", "Cookie", cookies, secret = true),
                    YHostedFormField("username", word("HTTP Basic 用户名", "HTTP Basic username"), username),
                    YHostedFormField("password", word("HTTP Basic 密码", "HTTP Basic password"), password, secret = true),
                    YHostedFormField("headers", word("每行一个请求头：名称: 值", "One header per line: Name: Value"), headersText, multiline = true)
                ),
                onSave = { values ->
                    referer = values["referer"].orEmpty(); agent = values["agent"].orEmpty(); cookies = values["cookies"].orEmpty()
                    username = values["username"].orEmpty(); password = values["password"].orEmpty(); headersText = values["headers"].orEmpty()
                    editAdvancedOpen = false
                },
                onDismiss = { editAdvancedOpen = false }
            )
        }
        if (editDefaultThreadsOpen) {
            YHostedPromptDialog(title = word("默认线程数 1–16", "Default threads 1-16"), initial = defaultThreads, numeric = true,
                validator = { raw -> if (raw.toIntOrNull()?.let { it in 1..16 } != true) word("默认线程数 1–16", "Default threads 1-16") else null },
                onSave = { defaultThreads = it; editDefaultThreadsOpen = false }, onDismiss = { editDefaultThreadsOpen = false })
        }
        if (editDefaultUaOpen) {
            YHostedPromptDialog(title = word("默认 User-Agent（留空用内置）", "Default User-Agent (blank uses built-in)"), initial = defaultUa,
                onSave = { defaultUa = it; editDefaultUaOpen = false }, onDismiss = { editDefaultUaOpen = false })
        }
        if (uaPresetOpen) {
            val presets = listOf(
                word("桌面 Chrome", "Desktop Chrome") to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
                word("移动 Safari (iOS)", "Mobile Safari (iOS)") to "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1",
                word("Android WebView", "Android WebView") to "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/131.0.0.0 Mobile Safari/537.36",
                word("清空（使用内置）", "Clear (use built-in)") to ""
            )
            YHostedChoiceDialog(
                title = word("选择默认 User-Agent 预设", "Choose default User-Agent preset"),
                labels = presets.map { it.first },
                selected = -1,
                onSelect = { index ->
                    presets.getOrNull(index)?.let { defaultUa = it.second }
                    uaPresetOpen = false
                    ui.update { it.copy(status = word("已选择 User-Agent 预设，请点击保存配置", "User-Agent preset selected; press Save settings")) }
                },
                onDismiss = { uaPresetOpen = false }
            )
        }
        if (editParallelOpen) {
            YHostedPromptDialog(title = word("并行任务 1–8", "Concurrent tasks 1-8"), initial = parallel, numeric = true,
                validator = { raw -> if (raw.toIntOrNull()?.let { it in 1..8 } != true) word("并行任务 1–8", "Concurrent tasks 1-8") else null },
                onSave = { parallel = it; editParallelOpen = false }, onDismiss = { editParallelOpen = false })
        }
        if (editGlobalSpeedOpen) {
            YHostedPromptDialog(title = word("全局限速 KiB/s", "Global speed KiB/s"), initial = globalSpeed, numeric = true,
                validator = { raw -> if (raw.toLongOrNull()?.let { it in 0..1_000_000 } != true) word("全局限速 KiB/s", "Global speed KiB/s") else null },
                onSave = { globalSpeed = it; editGlobalSpeedOpen = false }, onDismiss = { editGlobalSpeedOpen = false })
        }
        if (editCountersOpen) {
            YHostedPromptDialog(title = word("最大重试 0–10", "Retry limit 0-10"), initial = counters, numeric = true,
                validator = { raw -> if (raw.toIntOrNull()?.let { it in 0..10 } != true) word("最大重试 0–10", "Retry limit 0-10") else null },
                onSave = { counters = it; editCountersOpen = false }, onDismiss = { editCountersOpen = false })
        }
        if (editTargetsOpen) {
            YHostedPromptDialog(title = word("目标应用包名（逗号分隔，启用系统下载请求策略）", "Target packages for DownloadManager policy (comma-separated)"), initial = targetApps,
                onSave = { targetApps = it; editTargetsOpen = false }, onDismiss = { editTargetsOpen = false })
        }
        if (editThrottleOpen) {
            YHostedPromptDialog(title = word("按应用节流 pkg:每分钟请求数（逗号分隔，默认 30）", "Per-app throttle pkg:requestsPerMinute (comma-separated, default 30)"), initial = throttleApps,
                onSave = { throttleApps = it; editThrottleOpen = false }, onDismiss = { editThrottleOpen = false })
        }
        if (restoreDefaultsConfirm) {
            YHostedConfirmDialog(
                title = word("恢复默认设置？", "Restore default settings?"),
                message = word("将重置下载策略、User-Agent、网络行为、下载目录、系统 Hook 目标与节流规则。", "This resets download policy, User-Agent, network behavior, download folder, system hook targets and throttle rules."),
                danger = true,
                onConfirm = {
                    restoreDefaultsConfirm = false
                    defaultBackendIndex = 0
                    defaultThreads = "4"
                    parallel = "3"
                    globalSpeed = "0"
                    counters = "2"
                    defaultUa = ""
                    wifiOnly = false
                    autoResume = true
                    autoRetry = true
                    calculateSha = false
                    notifications = true
                    targetApps = ""
                    throttleApps = ""
                    allowMetered = true
                    allowRoaming = true
                    notifyCompleted = false
                    systemPatch = false
                    requireCharging = false
                    requireIdle = false
                    saveAllSettings()
                },
                onDismiss = { restoreDefaultsConfirm = false }
            )
        }
    }
}
