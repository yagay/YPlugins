package com.yagay.yplugins.yparam

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.util.DisplayMetrics
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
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
import com.yagay.common.hosted.YHostedFilterChip
import com.yagay.common.hosted.YHostedLogEntry
import com.yagay.common.hosted.YHostedLogLevel
import com.yagay.common.hosted.YHostedMediaItem
import com.yagay.common.hosted.YHostedMetric
import com.yagay.common.hosted.YHostedNavItem
import com.yagay.common.hosted.YHostedListItem
import com.yagay.common.hosted.YHostedPickerOption
import com.yagay.common.hosted.YHostedTone
import com.yagay.common.sdk.YCommon
import com.yagay.common.sdk.concurrent.YTaskScope
import com.yagay.common.sdk.plugin.hosted.*
import com.yagay.common.services.hosted.YHostedServices
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

class ParameterPlugin : com.yagay.common.compose.YHostedComposePlugin, SplittablePlugin {
    private data class UiState(
        val status: String = "",
        val appStatus: String = "",
        val diagnostics: String = "",
        val profiles: List<String> = emptyList(),
        val apps: List<Pair<String, String>> = emptyList(),
        val pickApps: List<YHostedPickerOption> = emptyList(),
        val scopeStatus: String = "",
        val baselines: Map<String, String> = emptyMap()
    )

    private data class Field(val key: String, val label: String, val english: String, val kind: String,
                             val min: Double, val max: Double, val presets: List<String>?) {
        fun choice() = presets != null || kind.contains("|")
        fun enumChoice() = kind.contains("|")
    }

    private var profiles: YHostedTargetProfiles? = null
    private var store: com.yagay.common.sdk.config.YConfigStore? = null
    private var services: YHostedServices? = null
    private var worker: YTaskScope? = null
    private var application: Context? = null
    private val ui = MutableStateFlow(UiState())

    private fun preset(key: String, label: String, english: String, kind: String, min: Double, max: Double, vararg presets: String) =
        Field(key, label, english, kind, min, max, presets.toList())

    private fun enumField(key: String, label: String, english: String, kind: String) =
        Field(key, label, english, kind, 0.0, 0.0, null)

    private val fields: List<Field> = listOf(
        preset("densityDpi", "显示密度 DPI", "Density DPI", "int", 72.0, 2000.0,
            "120", "160", "213", "240", "280", "320", "360", "380", "400", "420", "440", "480", "560", "640"),
        preset("widthPixels", "屏幕宽度 px", "Width px", "int", 100.0, 16000.0, "720", "900", "1080", "1200", "1440"),
        preset("heightPixels", "屏幕高度 px", "Height px", "int", 100.0, 16000.0, "1280", "1600", "1920", "2160", "2340", "2400", "2520", "2670", "2772", "3120", "3200"),
        preset("smallestWidthDp", "最小宽度 dp", "Smallest width dp", "int", 100.0, 16000.0, "320", "360", "384", "392", "411", "480", "600", "720", "840"),
        preset("screenWidthDp", "逻辑宽度 dp", "Width dp", "int", 100.0, 16000.0, "320", "360", "384", "392", "411", "480", "600", "720", "840"),
        preset("screenHeightDp", "逻辑高度 dp", "Height dp", "int", 100.0, 16000.0, "640", "720", "800", "840", "891", "960", "1080", "1280"),
        preset("fontScale", "字体缩放", "Font scale", "number", 0.5, 5.0, "0.80", "0.90", "0.95", "1.00", "1.05", "1.10", "1.15", "1.20", "1.30"),
        Field("xdpi", "水平 DPI", "Horizontal DPI", "number", 20.0, 2000.0, null),
        Field("ydpi", "垂直 DPI", "Vertical DPI", "number", 20.0, 2000.0, null),
        preset("refreshRate", "刷新率 Hz", "Refresh rate Hz", "number", 1.0, 500.0, "60", "90", "120", "144", "165"),
        preset("localeTag", "语言（zh-CN / en-GB）", "Locale (zh-CN / en-GB)", "locale", 0.0, 0.0, "zh-CN", "zh-TW", "en-GB", "en-US", "ja-JP", "ko-KR", "de-DE", "fr-FR"),
        preset("timeZoneId", "时区（Europe/London）", "Time zone (Europe/London)", "zone", 0.0, 0.0, "UTC", "Asia/Shanghai", "Asia/Hong_Kong", "Asia/Tokyo", "Asia/Seoul", "Asia/Kuala_Lumpur", "Asia/Singapore", "Europe/London", "Europe/Paris", "Europe/Berlin", "America/New_York", "America/Chicago", "America/Denver", "America/Los_Angeles"),
        enumField("nightMode", "主题 light / dark", "Theme light / dark", "light|dark"),
        enumField("orientation", "方向 portrait / landscape / sensor / locked", "Orientation portrait / landscape / sensor / locked", "portrait|landscape|sensor|locked"),
        Field("userAgent", "WebView User-Agent", "WebView User-Agent", "text", 0.0, 512.0, null),
        enumField("allowScreenshots", "允许截图 true / false", "Allow screenshots true / false", "true|false"),
        enumField("keepScreenOn", "常亮 true / false", "Keep screen on true / false", "true|false"),
        enumField("locationMode", "测试定位 fixed / random", "Test location fixed / random", "fixed|random"),
        Field("latitude", "纬度", "Latitude", "number", -90.0, 90.0, null),
        Field("longitude", "经度", "Longitude", "number", -180.0, 180.0, null),
        Field("altitude", "海拔 m", "Altitude m", "number", -12000.0, 100000.0, null),
        preset("accuracy", "精度 m", "Accuracy m", "number", 0.0, 100000.0, "3", "5", "10", "20", "50", "100"),
        preset("speed", "速度 m/s", "Speed m/s", "number", 0.0, 10000.0, "0", "1.4", "5", "10", "20", "30"),
        preset("bearing", "方向角", "Bearing", "number", 0.0, 359.999, "0", "45", "90", "135", "180", "225", "270", "315"),
        preset("randomRadiusMeters", "随机半径 m", "Random radius m", "number", 0.0, 100000.0, "0", "10", "50", "100", "500", "1000", "5000"),
        preset("locationUpdateIntervalMs", "随机间隔 ms", "Random interval ms", "int", 1000.0, 86400000.0, "1000", "3000", "5000", "10000", "30000", "60000")
    )

    override fun start(app: Context, common: YCommon, access: YHostedPluginAccess): AutoCloseable =
        attach(app, HostedPluginHost("yparam", common, access, app))

    private lateinit var pluginHost: PluginHost

    override fun attach(app: Context, host: PluginHost): AutoCloseable {
        pluginHost = host
        pluginHost.log("INFO", "Plugin attached")

        application = app
        services = host.services
        val schema = LinkedHashMap(YHostedTargetProfiles.schema())
        schema["showSystem"] = false
        schema["configuredOnly"] = false
        schema["baselines"] = "{}"
        store = services!!.config("yparam", schema)
        profiles = YHostedTargetProfiles(store, EnvironmentTarget::class.java.name, app.packageName)
        worker = YTaskScope("yparam", 1, 16)
        ui.value = UiState(profiles = profiles!!.profiles().keys.toList(), baselines = readBaselines())
        return AutoCloseable { worker?.close() }
    }

    override fun targetHooks(): List<YHostedTargetSpec> = profiles?.targets() ?: emptyList()

    private fun parse(f: Field, s: String): Any {
        if (f.kind == "int" || f.kind == "number") {
            val d = s.toDouble()
            if (!d.isFinite() || d < f.min || d > f.max) throw IllegalArgumentException(f.key)
            if (f.kind == "int") return s.toInt()
            return d
        }
        if (f.kind == "locale") { if (Locale.Builder().setLanguageTag(s).build().language.isBlank()) throw IllegalArgumentException(f.key); return s }
        if (f.kind == "zone") { java.time.ZoneId.of(s); return s }
        if (f.kind == "text") { if (s.length > f.max.toInt() || s.any { Character.isISOControl(it) }) throw IllegalArgumentException(f.key); return s }
        if (!f.kind.split("|").contains(s)) throw IllegalArgumentException(f.key)
        return if (f.kind == "true|false") s.toBoolean() else s
    }

    private fun baselineValue(f: Field, dm: DisplayMetrics, cf: Configuration): String = when (f.key) {
        "densityDpi" -> dm.densityDpi.toString()
        "widthPixels" -> dm.widthPixels.toString()
        "heightPixels" -> dm.heightPixels.toString()
        "smallestWidthDp" -> cf.smallestScreenWidthDp.toString()
        "screenWidthDp" -> cf.screenWidthDp.toString()
        "screenHeightDp" -> cf.screenHeightDp.toString()
        "fontScale" -> String.format(Locale.US, "%.2f", cf.fontScale)
        "xdpi" -> String.format(Locale.US, "%.1f", dm.xdpi)
        "ydpi" -> String.format(Locale.US, "%.1f", dm.ydpi)
        "refreshRate" -> "—"
        "localeTag" -> Locale.getDefault().toLanguageTag()
        "timeZoneId" -> TimeZone.getDefault().id
        "nightMode" -> if ((cf.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES) "dark" else "light"
        "orientation" -> if (cf.orientation == Configuration.ORIENTATION_LANDSCAPE) "landscape" else "portrait"
        "allowScreenshots", "keepScreenOn" -> "应用默认"
        "userAgent" -> "WebView 默认"
        "locationMode", "latitude", "longitude", "altitude", "accuracy", "speed", "bearing", "randomRadiusMeters", "locationUpdateIntervalMs" -> "真实定位"
        else -> "—"
    }

    private fun orientationName(value: Int): String = when (value) {
        ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED -> "unspecified"
        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE -> "landscape"
        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT -> "portrait"
        ActivityInfo.SCREEN_ORIENTATION_USER -> "user"
        ActivityInfo.SCREEN_ORIENTATION_BEHIND -> "behind"
        ActivityInfo.SCREEN_ORIENTATION_SENSOR -> "sensor"
        ActivityInfo.SCREEN_ORIENTATION_NOSENSOR -> "nosensor"
        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE -> "sensorLandscape"
        ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT -> "sensorPortrait"
        ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE -> "reverseLandscape"
        ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT -> "reversePortrait"
        ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR -> "fullSensor"
        ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE -> "userLandscape"
        ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT -> "userPortrait"
        ActivityInfo.SCREEN_ORIENTATION_FULL_USER -> "fullUser"
        ActivityInfo.SCREEN_ORIENTATION_LOCKED -> "locked"
        else -> "0x${Integer.toHexString(value)}"
    }

    private fun launchModeName(value: Int): String = when (value) {
        ActivityInfo.LAUNCH_MULTIPLE -> "standard"
        ActivityInfo.LAUNCH_SINGLE_TOP -> "singleTop"
        ActivityInfo.LAUNCH_SINGLE_TASK -> "singleTask"
        ActivityInfo.LAUNCH_SINGLE_INSTANCE -> "singleInstance"
        else -> value.toString()
    }

    private fun enumLabel(value: String, zh: Boolean): String = when (value) {
        "light" -> if (zh) "浅色" else "Light"
        "dark" -> if (zh) "深色" else "Dark"
        "portrait" -> if (zh) "竖屏" else "Portrait"
        "landscape" -> if (zh) "横屏" else "Landscape"
        "sensor" -> if (zh) "跟随传感器" else "Sensor"
        "locked" -> if (zh) "锁定当前" else "Lock current"
        "true" -> if (zh) "是 / 允许" else "Yes / allow"
        "false" -> if (zh) "否 / 禁止" else "No / block"
        "fixed" -> if (zh) "固定位置" else "Fixed"
        "random" -> if (zh) "随机半径" else "Random radius"
        else -> value
    }

    private fun readBaselines(): Map<String, String> {
        val raw = try { store?.snapshot()?.values()?.text("baselines", "{}") } catch (_: Exception) { "{}" } ?: "{}"
        val out = LinkedHashMap<String, String>()
        try {
            val obj = JSONObject(raw)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                out[key] = obj.optString(key)
            }
        } catch (_: Exception) { }
        return out
    }

    private fun snapshotBaseline(process: String) {
        val cfg = store ?: return
        val app = application ?: return
        try {
            val current = readBaselines()
            if (current.containsKey(process)) return
            val dm = app.resources.displayMetrics
            val cf = app.resources.configuration
            val pkg = process.substringBefore(':')
            val pm = app.packageManager
            val baseline = JSONObject()
                .put("capturedAt", System.currentTimeMillis())
                .put("widthPixels", dm.widthPixels)
                .put("heightPixels", dm.heightPixels)
                .put("densityDpi", dm.densityDpi)
                .put("xdpi", dm.xdpi)
                .put("ydpi", dm.ydpi)
                .put("smallestWidthDp", cf.smallestScreenWidthDp)
                .put("screenWidthDp", cf.screenWidthDp)
                .put("screenHeightDp", cf.screenHeightDp)
                .put("fontScale", cf.fontScale.toDouble())
                .put("locale", Locale.getDefault().toLanguageTag())
                .put("timeZone", TimeZone.getDefault().id)
                .put("nightMode", if ((cf.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES) "dark" else "light")
            runCatching {
                val info = pm.getApplicationInfo(pkg, 0)
                baseline.put("label", pm.getApplicationLabel(info).toString())
                baseline.put("versionName", pm.getPackageInfo(pkg, 0).versionName ?: "")
                baseline.put("targetSdk", info.targetSdkVersion)
                baseline.put("uid", info.uid)
            }
            val next = JSONObject()
            for ((k, v) in current) if (k != process) next.put(k, v)
            next.put(process, baseline.toString())
            val snap = cfg.refresh()
            val res = cfg.patch(snap.revision(), mapOf("baselines" to next.toString()))
            if (res == com.yagay.common.sdk.config.YConfigStore.Result.COMMITTED) {
                ui.update { it.copy(baselines = readBaselines()) }
            }
        } catch (_: Exception) { }
    }

    private fun refreshScope(zh: Boolean) {
        pluginHost.log("INFO", "refresh scope status")
        val scope = worker ?: return
        val svc = services ?: return
        try {
            scope.submit {
                val response = pluginHost.call("param.scope", JSONObject().put("action", "status"))
                val text = if (!response.optBoolean("ok")) {
                    if (zh) "LSPosed 状态读取失败：" + response.optString("status") else "LSPosed status failed: " + response.optString("status")
                } else {
                    val connected = response.optBoolean("connected", false)
                    val scopeArray = response.optJSONArray("scope") ?: org.json.JSONArray()
                    val desired = response.optJSONArray("desired") ?: org.json.JSONArray()
                    val running = response.optJSONArray("running") ?: org.json.JSONArray()
                    val scopes = (0 until scopeArray.length()).map { scopeArray.optString(it) }
                    val desiredList = (0 until desired.length()).map { desired.optString(it) }
                    val runningList = (0 until running.length()).mapNotNull { i ->
                        val t = running.optJSONObject(i) ?: return@mapNotNull null
                        "${t.optString("process")} pid=${t.optInt("pid")} ${t.optString("state")}"
                    }
                    val lines = ArrayList<String>()
                    lines.add(if (connected) (if (zh) "LSPosed 已连接" else "LSPosed connected") else (if (zh) "LSPosed 未连接（检查 YPlugs 模块是否启用并重启）" else "LSPosed disconnected (enable YPlugs module and reboot)"))
                    lines.add("scope: " + scopes.joinToString(", ").ifBlank { "—" })
                    lines.add("desired: " + desiredList.joinToString(", ").ifBlank { "—" })
                    lines.add("running: " + runningList.joinToString(" | ").ifBlank { "—" })
                    lines.joinToString("\n")
                }
                ui.update { it.copy(scopeStatus = text) }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(scopeStatus = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun scopeAction(action: String, packages: List<String>, zh: Boolean, label: String) {
        pluginHost.log("INFO", "scope action=$action packages=${packages.size}")
        val scope = worker ?: return
        val svc = services ?: return
        try {
            scope.submit {
                val args = JSONObject().put("action", action)
                if (packages.isNotEmpty()) args.put("packages", org.json.JSONArray(packages))
                val response = pluginHost.call("param.scope", args)
                val text = if (response.optBoolean("ok")) {
                    when (action) {
                        "request" -> if (zh) "已请求加入 LSPosed 作用域，请在系统授权弹窗确认并重启目标进程" else "Scope request sent; confirm the system dialog and restart target"
                        "remove" -> if (zh) "已请求移除 LSPosed 作用域" else "Scope removal requested"
                        "reload" -> if (zh) "已请求热重载：${response.optJSONArray("processes")?.toString().orEmpty()}" else "Hot reload requested: ${response.optJSONArray("processes")?.toString().orEmpty()}"
                        else -> response.optString("status")
                    }
                } else (if (zh) "作用域操作失败：" else "Scope operation failed: ") + response.optString("status") + " " + response.optString("reason")
                ui.update { it.copy(status = "$label · $text") }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun trialFontScale(percent: Int, targetName: String, zh: Boolean) {
        val scope = worker ?: return
        val prof = profiles ?: return
        val svc = services ?: return
        val process = targetName.trim()
        if (process.isEmpty()) {
            ui.update { it.copy(diagnostics = if (zh) "请先设置目标包名或包名:进程" else "Set a target package or package:process first") }
            return
        }
        try {
            scope.submit {
                val text = try {
                    snapshotBaseline(process)
                    val current = prof.profiles()[process] ?: "{}"
                    val json = JSONObject(current)
                    if (percent == 0) json.remove("fontScale") else json.put("fontScale", percent / 100.0)
                    val raw = json.toString()
                    prof.save(process, raw)
                    if (svc.capabilityGranted("host_events")) svc.events().publish("yparam", YHostedTargetContext.REFRESH_TOPIC, "changed")
                    if (percent == 0) {
                        if (zh) "已从 $process 的配置中移除 fontScale 覆盖；请重启目标进程" else "Removed fontScale override from $process; restart target process"
                    } else {
                        if (zh) "已将 fontScale=${String.format(Locale.US, "%.2f", percent / 100.0)} 写入 $process 的配置；请重启目标进程使其生效"
                        else "Saved fontScale=${String.format(Locale.US, "%.2f", percent / 100.0)} into profile for $process; restart target process to apply"
                    }
                } catch (e: Exception) {
                    (if (zh) "字体缩放写入失败：" else "Font scale update failed: ") + (e.message ?: e.javaClass.simpleName)
                }
                ui.update { it.copy(diagnostics = text, status = text, profiles = prof.profiles().keys.toList(), baselines = readBaselines()) }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun saveProfile(process: String, raw: String, zh: Boolean) {
        val scope = worker ?: return
        val prof = profiles ?: return
        val svc = services ?: return
        try {
            scope.submit {
                try {
                    snapshotBaseline(process)
                    prof.save(process, raw)
                    if (svc.capabilityGranted("host_events")) svc.events().publish("yparam", YHostedTargetContext.REFRESH_TOPIC, "changed")
                    ui.update { it.copy(status = if (zh) "已保存；已记录首次基线；请检查作用域或重启目标进程" else "Saved with first-use baseline; check scope or restart target process", profiles = prof.profiles().keys.toList(), baselines = readBaselines()) }
                } catch (_: Exception) {
                    ui.update { it.copy(status = if (zh) "保存失败：目标或配置无效 / 超过上限" else "Save failed: invalid target/profile or limit exceeded") }
                }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun loadApps(context: Context, zh: Boolean, query: String, showSystem: Boolean, configuredOnly: Boolean) {
        val scope = worker ?: return
        val svc = services ?: return
        val prof = profiles ?: return
        try {
            scope.submit {
                try {
                    val self = context.packageName
                    val configured = prof.profiles()
                    val q = query.lowercase(Locale.ROOT)
                    val deviceApps = ArrayList<com.yagay.common.services.hosted.YHostedDeviceService.AppInfo>()
                    try { deviceApps.addAll(pluginHost.apps(true)) } catch (_: Exception) { }
                    if (deviceApps.isEmpty()) {
                        val pm = context.packageManager
                        for (info in pm.getInstalledApplications(0)) {
                            val system = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                            deviceApps.add(com.yagay.common.services.hosted.YHostedDeviceService.AppInfo(
                                info.packageName, pm.getApplicationLabel(info).toString(), "", 0, system, info.enabled, false))
                        }
                    }
                    val rows = ArrayList<Pair<String, String>>()
                    for (info in deviceApps) {
                        val pkg = info.packageName()
                        if (pkg == self || pkg == "android" || pkg == "com.android.systemui") continue
                        if (info.system() && !showSystem) continue
                        val profile = configured[pkg] ?: "{}"
                        var overrides = 0
                        try { overrides = AppConfig.fromJson(profile).overrideCount() } catch (_: Exception) { }
                        val hasProfile = profile.isNotEmpty() && profile != "{}"
                        if (configuredOnly && !hasProfile) continue
                        val label = info.label()
                        if (q.isNotEmpty() && !label.lowercase(Locale.ROOT).contains(q) && !pkg.lowercase(Locale.ROOT).contains(q)) continue
                        val text = "$label ($pkg) · " + if (hasProfile) (if (zh) "已配置 $overrides" else "configured $overrides") else (if (zh) "未配置" else "no profile")
                        rows.add(text to pkg)
                    }
                    rows.sortBy { it.first.lowercase(Locale.ROOT) }
                    ui.update { it.copy(apps = rows, appStatus = if (zh) "共 ${rows.size} 个应用 · 点击载入配置" else "${rows.size} apps · tap to load profile") }
                } catch (_: Exception) { ui.update { it.copy(appStatus = if (zh) "读取应用列表失败" else "Failed to load apps") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(appStatus = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun pickApps(context: Context, zh: Boolean) {
        val scope = worker ?: return
        val svc = services ?: return
        try {
            scope.submit {
                val self = context.packageName
                val entries = ArrayList<YHostedPickerOption>()
                try {
                    for (info in pluginHost.apps(false)) {
                        val pkg = info.packageName()
                        if (pkg == self || pkg == "android" || pkg == "com.android.systemui") continue
                        entries.add(YHostedPickerOption(pkg, "${info.label()} ($pkg)", "", "", false))
                    }
                } catch (_: SecurityException) {
                    val pm = context.packageManager
                    for (info in pm.getInstalledApplications(0)) {
                        if (info.packageName == self || info.packageName == "android" || info.packageName == "com.android.systemui") continue
                        entries.add(YHostedPickerOption(info.packageName, "${pm.getApplicationLabel(info)} (${info.packageName})", "", "", false))
                    }
                }
                entries.sortWith(compareBy({ it.label.lowercase(Locale.ROOT) }, { it.id }))
                ui.update { it.copy(pickApps = entries) }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    @Composable
    override fun YHostedContent(access: YHostedPluginAccess) {
        PluginContent(pluginHost)
    }

    override fun diagnosticSnapshot(): String = boundDiagnosticSnapshot(buildString {
        appendLine("YParam diagnostic snapshot")
        val state = ui.value
        appendLine("status=" + state.status)
        appendLine("appStatus=" + state.appStatus)
        appendLine("scopeStatus=" + state.scopeStatus)
        appendLine("profiles=" + state.profiles)
        if (state.diagnostics.isNotBlank()) {
            appendLine("diagnostics:")
            appendLine(state.diagnostics.take(32000))
        }
        try {
            appendLine("config=" + JSONObject(store?.snapshot()?.values()?.snapshot() ?: emptyMap<String, Any>()).toString(2))
        } catch (_: Exception) { appendLine("config=(unavailable)") }
    })

    override fun backupData(): String = PluginBackup.create("yparam", store)

    override fun restoreData(backup: String): String = try {
        val payload = PluginBackup.payload(backup, "yparam")
        val changed = PluginBackup.restoreConfig(payload, store)
        PluginBackup.success(configKeys = changed)
    } catch (error: Exception) {
        PluginBackup.failure(error.message ?: error.javaClass.simpleName)
    }

    @Composable
    override fun PluginContent(host: PluginHost) {
        val context = LocalContext.current
        val zh = context.resources.configuration.locales[0].language == "zh"
        val state by ui.collectAsState()
        val initial = remember { store?.snapshot()?.values() }
        var tab by rememberSaveable { mutableIntStateOf(9) }
        var target by rememberSaveable { mutableStateOf("") }
        var showSystem by rememberSaveable { mutableStateOf(initial?.flag("showSystem", false) ?: false) }
        var configuredOnly by rememberSaveable { mutableStateOf(initial?.flag("configuredOnly", false) ?: false) }
        var appQuery by rememberSaveable { mutableStateOf("") }
        var paramCategory by rememberSaveable { mutableIntStateOf(0) }
        var paramQuery by rememberSaveable { mutableStateOf("") }
        var onlyModifiedParams by rememberSaveable { mutableStateOf(false) }
        val values = remember { mutableStateMapOf<String, String>() }
        var editTarget by remember { mutableStateOf(false) }
        var editField by remember { mutableStateOf<Field?>(null) }
        var editImport by remember { mutableStateOf(false) }
        var chooseProfile by remember { mutableStateOf(false) }
        var pickerOpen by remember { mutableStateOf(false) }
        var confirmReset by remember { mutableStateOf(false) }
        var confirmDelete by remember { mutableStateOf(false) }
        var trialPrompt by remember { mutableStateOf(false) }
        var appStatus by remember { mutableStateOf("") }

        fun tr(en: String, cn: String) = if (zh) cn else en

        fun setValue(f: Field, raw: String) {
            if (raw.isBlank()) values.remove(f.key) else values[f.key] = raw
        }

        fun valueOf(f: Field): String = values[f.key].orEmpty()

        fun clearPresetFields() {
            listOf("densityDpi", "fontScale", "smallestWidthDp", "localeTag", "timeZoneId", "latitude", "longitude")
                .forEach { values.remove(it) }
        }

        fun applyPreset(message: String, preset: Map<String, String>) {
            clearPresetFields()
            for (f in fields) preset[f.key]?.let { setValue(f, it) }
            ui.update { it.copy(status = message) }
        }

        fun buildJson(): String? {
            return try {
                val j = JSONObject()
                for (f in fields) {
                    val s = valueOf(f)
                    if (s.isNotEmpty()) j.put(f.key, parse(f, s))
                }
                if (j.has("locationMode") && (!j.has("latitude") || !j.has("longitude"))) throw IllegalArgumentException("coordinates")
                j.toString()
            } catch (_: Exception) { null }
        }

        fun loadProfile() {
            try {
                val j = JSONObject(profiles?.profiles()?.get(target.trim()) ?: "{}")
                for (f in fields) setValue(f, if (j.has(f.key)) j.optString(f.key) else "")
                ui.update { it.copy(status = tr("Profile loaded", "已读取配置")) }
            } catch (_: Exception) { ui.update { it.copy(status = tr("Read failed", "读取失败")) } }
        }

        fun saveCurrent(raw: String) {
            saveProfile(target.trim(), raw, zh)
        }

        fun applyLegacyJson(raw: String) {
            try {
                if (raw.length > 32768) throw IllegalArgumentException("profile too large")
                val legacy = JSONObject(raw)
                val imported = LinkedHashMap<Field, String>()
                for (f in fields) {
                    if (f.key == "allowScreenshots" || !legacy.has(f.key) || legacy.isNull(f.key)) continue
                    val entry = legacy.get(f.key)
                    if (entry !is String && entry !is Number && entry !is Boolean) throw IllegalArgumentException("invalid field: ${f.key}")
                    val value = entry.toString()
                    parse(f, value)
                    imported[f] = value
                }
                if (imported.isEmpty()) throw IllegalArgumentException("no recognized fields")
                imported.forEach { (f, v) -> setValue(f, v) }
                ui.update { it.copy(status = tr("Review imported fields and save for the selected target", "已填入旧版配置，请选择目标应用并检查后保存")) }
            } catch (_: Exception) { ui.update { it.copy(status = tr("Invalid legacy profile", "旧版配置格式无效")) } }
        }

        val navItems = listOf(
            YHostedNavItem("9", tr("Overview", "概览"), "home"),
            YHostedNavItem("0", tr("Settings", "设置"), "settings"),
            YHostedNavItem("1", tr("Presets", "预设"), "star"),
            YHostedNavItem("2", tr("Parameters", "参数"), "tune"),
            YHostedNavItem("3", tr("Apps", "应用"), "apps"),
            YHostedNavItem("4", tr("Diagnostics", "诊断"), "search"),
        )
        val dm = context.resources.displayMetrics
        val cf = context.resources.configuration
        val overriddenCount = fields.count { valueOf(it).isNotEmpty() }
        val previewJson = buildJson() ?: "{}"
        val rootState = services?.permissions()?.root() ?: "unknown"
        val rootStateText = when (rootState) {
            "authorized" -> tr("Authorized", "已授权")
            "denied" -> tr("Denied", "未授权")
            "unknown" -> tr("Not checked", "未检测")
            else -> rootState
        }
        val baselineItems = listOf(
            YHostedEvidenceItem(tr("Resolution", "屏幕分辨率"), "${dm.widthPixels}×${dm.heightPixels} px · ${dm.densityDpi} dpi", tr("Device baseline", "当前设备基准"), YHostedTone.INFO),
            YHostedEvidenceItem(tr("Logical size", "逻辑尺寸"), "SW ${cf.smallestScreenWidthDp}dp · ${cf.screenWidthDp}×${cf.screenHeightDp}dp", tr("Device baseline", "当前设备基准"), YHostedTone.ACCENT),
            YHostedEvidenceItem(tr("Font scale", "字体缩放"), String.format(Locale.US, "%.2f", cf.fontScale), tr("Device baseline", "当前设备基准"), YHostedTone.NEUTRAL),
            YHostedEvidenceItem(tr("Locale & time zone", "区域与时区"), Locale.getDefault().toLanguageTag() + " · " + TimeZone.getDefault().id, tr("Device baseline", "当前设备基准"), YHostedTone.SUCCESS)
        )

        LaunchedEffect(tab) {
            if (tab == 3 || tab == 9) loadApps(context, zh, appQuery, showSystem, configuredOnly)
            if (tab == 4 || tab == 9) refreshScope(zh)
        }
        YHostedNavigationShell(navItems, tab.toString(), onSelect = { selected ->
            tab = selected.id.toInt()
        }) {
            when (tab) {
                9 -> YPage {
                    val scopeConnected = state.scopeStatus.contains("connected", true) && !state.scopeStatus.contains("not connected", true) && !state.scopeStatus.contains("未连接")
                    val rootAuthorized = rootState == "authorized"
                    val hasTarget = target.isNotBlank()
                    val overall = when {
                        !hasTarget && state.profiles.isEmpty() -> PluginStatusState.NEEDS_SETUP
                        state.scopeStatus.isNotBlank() && !scopeConnected -> PluginStatusState.PARTIAL
                        hasTarget && overriddenCount > 0 -> PluginStatusState.READY
                        state.profiles.isNotEmpty() -> PluginStatusState.READY
                        else -> PluginStatusState.NEEDS_SETUP
                    }
                    val summary = when (overall) {
                        PluginStatusState.NEEDS_SETUP -> tr("Select a target app and configure a profile", "请选择目标应用并配置参数")
                        PluginStatusState.PARTIAL -> tr("LSPosed scope is not connected", "LSPosed 作用域未连接")
                        else -> if (hasTarget) tr("$overriddenCount override(s) configured for $target", "已为 $target 配置 $overriddenCount 项覆盖") else tr("${state.profiles.size} saved profile(s) available", "已有 ${state.profiles.size} 个已保存配置")
                    }
                    PluginStatusOverview(
                        model = PluginStatusModel(
                            title = tr("Runtime status", "运行状态"),
                            summary = summary,
                            state = overall,
                            stateDetail = tr(
                                "Target ${target.ifBlank { "not set" }} · ${state.profiles.size} saved profile(s) · Root $rootStateText",
                                "目标 ${target.ifBlank { "未设置" }} · 已保存 ${state.profiles.size} 个配置 · Root $rootStateText"
                            ),
                            features = listOf(
                                PluginFeatureStatus(
                                    "profile",
                                    tr("Target profile", "目标配置"),
                                    when {
                                        !hasTarget -> PluginStatusState.NEEDS_SETUP
                                        overriddenCount > 0 -> PluginStatusState.READY
                                        else -> PluginStatusState.OFF
                                    },
                                    when {
                                        !hasTarget -> tr("Choose a package or process target", "请选择包名或进程目标")
                                        overriddenCount > 0 -> tr("$overriddenCount of ${fields.size} field(s) overridden", "已覆盖 $overriddenCount/${fields.size} 项字段")
                                        else -> tr("Target selected; no override field set", "目标已选择，尚未覆盖字段")
                                    }
                                ),
                                PluginFeatureStatus(
                                    "saved",
                                    tr("Saved profiles", "已保存配置"),
                                    if (state.profiles.isEmpty()) PluginStatusState.OFF else PluginStatusState.LOCAL,
                                    if (state.profiles.isEmpty()) tr("No saved profile yet", "暂无已保存配置") else tr("${state.profiles.size} profile(s) stored locally", "本地已保存 ${state.profiles.size} 个配置")
                                ),
                                PluginFeatureStatus(
                                    "scope",
                                    tr("LSPosed scope", "LSPosed 作用域"),
                                    when {
                                        state.scopeStatus.isBlank() -> PluginStatusState.UNKNOWN
                                        scopeConnected -> PluginStatusState.READY
                                        else -> PluginStatusState.PARTIAL
                                    },
                                    when {
                                        state.scopeStatus.isBlank() -> tr("Scope status has not been checked", "尚未检查作用域状态")
                                        scopeConnected -> state.scopeStatus.lineSequence().take(2).joinToString(" · ")
                                        else -> state.scopeStatus.lineSequence().take(2).joinToString(" · ")
                                    }
                                ),
                                PluginFeatureStatus(
                                    "root",
                                    tr("Legacy profile migration", "旧配置迁移"),
                                    if (rootAuthorized) PluginStatusState.READY else PluginStatusState.NEEDS_SETUP,
                                    if (rootAuthorized) tr("Host Root is available for legacy probes", "宿主 Root 可用于旧配置探测") else tr("Requires Root authorization in YPlugs", "需在 YPlugs 授权 Root")
                                )
                            ),
                            groups = listOf(
                                PluginStatusGroup(
                                    "profile",
                                    tr("Target & profile", "目标与配置"),
                                    tr("${state.profiles.size} saved profile(s)", "已保存 ${state.profiles.size} 个配置"),
                                    listOf(
                                        PluginStatusRow(tr("Target", "目标"), target.ifBlank { tr("Not set", "未设置") }, tr("Package or package:process", "包名或包名:进程"), if (hasTarget) YHostedTone.ACCENT else YHostedTone.WARNING),
                                        PluginStatusRow(tr("Overrides", "已覆盖字段"), "$overriddenCount/${fields.size}", tr("Blank preserves the system value", "留空保留系统原值"), if (overriddenCount > 0) YHostedTone.INFO else YHostedTone.NEUTRAL),
                                        PluginStatusRow(tr("Saved profiles", "已保存配置"), state.profiles.size.toString(), state.profiles.take(6).joinToString(", ").ifBlank { tr("none", "无") }, if (state.profiles.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.SUCCESS),
                                        PluginStatusRow(tr("Preview fields", "预览字段"), JSONObject(previewJson).length().toString(), tr("Non-empty JSON fields", "非空 JSON 字段"), YHostedTone.NEUTRAL),
                                        PluginStatusRow(tr("First-use baseline", "首次基线"), if (state.baselines[target.trim()].isNullOrBlank()) tr("Not captured", "未记录") else tr("Saved", "已记录"), tr("Captured before the first profile change", "首次修改配置前记录"), if (state.baselines[target.trim()].isNullOrBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO)
                                    )
                                ),
                                PluginStatusGroup(
                                    "runtime",
                                    tr("Scope & runtime", "作用域与运行状态"),
                                    state.scopeStatus.lineSequence().firstOrNull().orEmpty().ifBlank { tr("Scope not checked", "作用域尚未检查") },
                                    listOf(
                                        PluginStatusRow("LSPosed", if (state.scopeStatus.isBlank()) tr("Not checked", "未检测") else if (scopeConnected) tr("Connected", "已连接") else tr("Disconnected", "未连接"), state.scopeStatus.lineSequence().drop(1).take(2).joinToString(" · "), if (scopeConnected) YHostedTone.SUCCESS else if (state.scopeStatus.isBlank()) YHostedTone.NEUTRAL else YHostedTone.WARNING),
                                        PluginStatusRow("Root", rootStateText, tr("Supplied by the YPlugs host", "由 YPlugs 宿主提供"), if (rootAuthorized) YHostedTone.SUCCESS else YHostedTone.WARNING),
                                        PluginStatusRow(tr("Apps loaded", "已加载应用"), state.apps.size.toString(), state.appStatus.ifBlank { tr("Open the Apps page to load", "打开应用页后加载") }, if (state.apps.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                        PluginStatusRow(tr("Diagnostics", "诊断输出"), state.diagnostics.length.toString(), tr("Characters in diagnostic output", "诊断输出字符数"), if (state.diagnostics.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                        PluginStatusRow(tr("Recent status", "最近状态"), state.status.ifBlank { "—" }, tr("Latest operation result", "最近一次操作结果"), if (state.status.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO)
                                    )
                                )
                            ),
                            metrics = listOf(
                                PluginStatusMetric(tr("Target", "目标"), target.ifBlank { tr("not set", "未设置") }, tr("Package or package:process", "包名或包名:进程"), if (hasTarget) YHostedTone.ACCENT else YHostedTone.WARNING),
                                PluginStatusMetric(tr("Overrides", "已覆盖字段"), "$overriddenCount/${fields.size}", tr("Blank preserves system value", "留空保留系统原值"), if (overriddenCount > 0) YHostedTone.INFO else YHostedTone.NEUTRAL),
                                PluginStatusMetric(tr("Saved profiles", "已保存配置"), state.profiles.size.toString(), state.profiles.take(4).joinToString(", ").ifBlank { tr("none", "无") }, if (state.profiles.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.SUCCESS),
                                PluginStatusMetric(tr("Apps loaded", "已加载应用"), state.apps.size.toString(), state.appStatus.ifBlank { tr("Loaded on overview", "概览页自动加载") }, if (state.apps.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                PluginStatusMetric("LSPosed", if (state.scopeStatus.isBlank()) tr("Not checked", "未检测") else if (scopeConnected) tr("Connected", "已连接") else tr("Disconnected", "未连接"), tr("Scope status", "作用域状态"), if (scopeConnected) YHostedTone.SUCCESS else YHostedTone.WARNING),
                                PluginStatusMetric(tr("Baseline", "首次基线"), if (state.baselines[target.trim()].isNullOrBlank()) tr("Not captured", "未记录") else tr("Saved", "已记录"), tr("Captured before first change", "首次修改前记录"), if (state.baselines[target.trim()].isNullOrBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                PluginStatusMetric(tr("Preview fields", "预览字段"), JSONObject(previewJson).length().toString(), tr("Non-empty JSON fields", "非空 JSON 字段"), YHostedTone.NEUTRAL),
                                PluginStatusMetric(tr("Diagnostics output", "诊断输出"), state.diagnostics.length.toString(), tr("Characters", "字符"), if (state.diagnostics.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO)
                            ),
                        ),
                        zh = zh,
                        pluginId = "yparam",
                        onRefresh = {
                            refreshScope(zh)
                            ui.update {
                                it.copy(
                                    profiles = profiles?.profiles()?.keys?.toList() ?: emptyList(),
                                    baselines = readBaselines()
                                )
                            }
                        }
                    )
                }
                0 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(tr("Application environment profiles", "应用参数配置")) {
                        YSummary(tr("Each package or exact process has a separate profile. Blank preserves the original value. New scope requires authorization and process restart. Location testing changes existing location getters, not permissions.",
                            "每个包名或具体进程独立配置。留空保留系统原值。新作用域需在 YPlugs 授权并重启目标进程。定位仅修改已有位置对象的返回值，不授予定位权限。"))
                    }
                    YSection(tr("Target & profile actions", "目标与配置操作")) {
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "target", tr("Target selection", "目标选择"), tr("Choose package, app or saved profile", "选择包名、应用或已有配置"),
                                    listOf(
                                        YHostedListItem(tr("Target package or process", "目标包名或包名:进程"), target.ifBlank { tr("not set", "未设置") }, icon = "edit"),
                                        YHostedListItem(tr("Select saved profile", "选择已有配置"), tr("Load a saved profile", "从已保存配置中载入"), icon = "list"),
                                        YHostedListItem(tr("Pick installed app", "选择已安装应用"), tr("Pick a target app", "从应用选择器挑选目标"), icon = "apps"),
                                        YHostedListItem(tr("Load target profile", "读取目标配置"), tr("Load saved profile for target", "读取当前目标已保存配置"), icon = "refresh"),
                                        YHostedListItem(tr("Import legacy profile JSON", "导入旧版配置 JSON"), tr("Compatible with legacy single-app profile", "兼容 YSuite 单应用配置"), icon = "upload")
                                    )
                                ),
                                YHostedAccordionSection(
                                    "save", tr("Save & maintenance", "保存与维护"), tr("Save, copy, reset or delete", "保存、复制、重置或删除配置"),
                                    listOf(
                                        YHostedListItem(tr("Save profile", "保存配置"), tr("Write current target profile", "写入当前目标配置"), icon = "save"),
                                        YHostedListItem(tr("Copy current profile JSON", "复制当前配置 JSON"), tr("Copy to clipboard", "复制到剪贴板"), icon = "copy"),
                                        YHostedListItem(tr("Reset all overrides", "重置全部参数（恢复默认）"), tr("Clear all override fields", "清空全部覆盖字段"), icon = "restore", badgeTone = YHostedTone.WARNING),
                                        YHostedListItem(tr("Delete this profile", "删除此配置"), tr("Delete profile for target", "删除当前目标配置"), icon = "close", badgeTone = YHostedTone.DANGER)
                                    )
                                )
                            ),
                            onItemClick = { section, index ->
                                if (section == 0) {
                                    when (index) {
                                        0 -> editTarget = true
                                        1 -> chooseProfile = true
                                        2 -> { pickApps(context, zh); pickerOpen = true }
                                        3 -> loadProfile()
                                        4 -> editImport = true
                                    }
                                } else {
                                    when (index) {
                                        0 -> {
                                            val raw = buildJson()
                                            if (raw == null) ui.update { it.copy(status = tr("Invalid value or format", "参数不合法，请检查范围及格式")) }
                                            else saveCurrent(raw)
                                        }
                                        1 -> {
                                            val raw = buildJson()
                                            if (raw == null) ui.update { it.copy(status = tr("Invalid value or format", "参数不合法，请检查范围及格式")) }
                                            else {
                                                try { pluginHost.writeClipboard("YParam", raw) } catch (_: SecurityException) { }
                                                ui.update { it.copy(status = tr("Profile JSON copied", "已复制当前配置 JSON")) }
                                            }
                                        }
                                        2 -> confirmReset = true
                                        3 -> confirmDelete = true
                                    }
                                }
                            }
                        )
                    }
                    YSection(tr("LSPosed scope & quick overrides", "LSPosed 作用域与快速覆盖")) {
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "scope", tr("Scope maintenance", "作用域维护"), tr("Check, add, reload or remove the target scope", "检查、添加、重载或移除目标作用域"),
                                    listOf(
                                        YHostedListItem(tr("LSPosed connection & scope status", "LSPosed 连接与作用域状态"), state.scopeStatus.lineSequence().firstOrNull() ?: tr("Check YPlugs module connection and scope", "检查 YPlugs 模块连接与作用域"), icon = "status"),
                                        YHostedListItem(tr("Add target to LSPosed scope", "将目标加入 LSPosed 作用域"), target.ifBlank { tr("Select target first", "请先选择目标") }, icon = "add", enabled = target.isNotBlank()),
                                        YHostedListItem(tr("Reload target hooks (hot reload)", "热重载目标 Hook"), target.ifBlank { "—" }, icon = "refresh", enabled = target.isNotBlank()),
                                        YHostedListItem(tr("Remove target from LSPosed scope", "从 LSPosed 作用域移除目标"), target.ifBlank { "—" }, icon = "close", badgeTone = YHostedTone.WARNING, enabled = target.isNotBlank()),
                                        YHostedListItem(tr("Quick font scale override", "快速字体缩放覆盖"), tr("Write fontScale into the current target profile", "将 fontScale 写入当前目标配置"), icon = "tune")
                                    )
                                )
                            ),
                            onItemClick = { _, index ->
                                when (index) {
                                    0 -> refreshScope(zh)
                                    1 -> {
                                        val pkg = target.trim().split(":", limit = 2)[0]
                                        if (pkg.isBlank()) ui.update { it.copy(status = tr("Select target first", "请先选择目标")) }
                                        else scopeAction("request", listOf(pkg), zh, tr("Add scope", "加入作用域"))
                                    }
                                    2 -> {
                                        val pkg = target.trim().split(":", limit = 2)[0]
                                        if (pkg.isBlank()) ui.update { it.copy(status = tr("Select target first", "请先选择目标")) }
                                        else scopeAction("reload", emptyList(), zh, tr("Hot reload", "热重载"))
                                    }
                                    3 -> {
                                        val pkg = target.trim().split(":", limit = 2)[0]
                                        if (pkg.isBlank()) ui.update { it.copy(status = tr("Select target first", "请先选择目标")) }
                                        else scopeAction("remove", listOf(pkg), zh, tr("Remove scope", "移除作用域"))
                                    }
                                    4 -> trialPrompt = true
                                }
                            }
                        )
                        if (state.scopeStatus.isNotBlank()) {
                            YHostedLogcatView(entries = state.scopeStatus.lines().filter { it.isNotBlank() }.map { line -> YHostedLogEntry("", YHostedLogLevel.INFO, "LSPosed", line) })
                        }
                    }
                }
                1 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(tr("Quick presets (review and save)", "快捷预设（填充后请点击保存）")) {
                        YHostedBanner(
                            text = tr("Presets fill parameters without saving automatically. Review them on the Parameters page, then save below or on the Profile page.", "预设只会填充参数，不会自动保存；可在参数页检查后使用下方按钮保存，或回到配置页保存。"),
                            tone = YHostedTone.INFO
                        )
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "display", tr("Display & font presets", "显示与字体预设"), tr("Compact, tablet width and large font", "紧凑、平板宽度与大字体"),
                                    listOf(
                                        YHostedListItem(tr("Compact (360dpi / 0.9x)", "紧凑显示 (360dpi / 0.9x)"), "densityDpi=360 · fontScale=0.9", icon = "tune"),
                                        YHostedListItem(tr("Tablet width (SW 600dp)", "平板宽度 (SW 600dp)"), "smallestWidthDp=600 · densityDpi=320", icon = "tune"),
                                        YHostedListItem(tr("Large font (1.25x)", "大字体 (1.25x)"), "fontScale=1.25", icon = "tune")
                                    )
                                ),
                                YHostedAccordionSection(
                                    "region", tr("Region & location presets", "区域与定位预设"), tr("Time zone, locale and fixed coordinates", "时区、语言与固定坐标"),
                                    listOf(
                                        YHostedListItem(tr("UK region (en-GB / Europe/London)", "英国区域 (en-GB / Europe/London)"), "en-GB · Europe/London", icon = "tune"),
                                        YHostedListItem(tr("Beijing (39.9N, 116.4E / Asia/Shanghai)", "北京定位与时区"), "39.9042, 116.4074 · Asia/Shanghai", icon = "tune"),
                                        YHostedListItem(tr("London (51.5N, -0.1E / Europe/London)", "伦敦定位与时区"), "51.5074, -0.1278 · Europe/London", icon = "tune"),
                                        YHostedListItem(tr("Tokyo (35.7N, 139.7E / Asia/Tokyo)", "东京定位与时区"), "35.6762, 139.6503 · Asia/Tokyo", icon = "tune")
                                    )
                                )
                            ),
                            onItemClick = { section, index ->
                                if (section == 0) {
                                    when (index) {
                                        0 -> applyPreset(tr("Compact display preset applied", "已填充紧凑显示预设"), mapOf("densityDpi" to "360", "fontScale" to "0.9"))
                                        1 -> applyPreset(tr("Tablet layout preset applied (SW 600dp)", "已填充平板布局预设 (SW 600dp)"), mapOf("smallestWidthDp" to "600", "densityDpi" to "320"))
                                        2 -> applyPreset(tr("Large font preset applied", "已填充大字体预设"), mapOf("fontScale" to "1.25"))
                                    }
                                } else {
                                    when (index) {
                                        0 -> applyPreset(tr("UK region preset applied", "已填充英国区域预设"), mapOf("localeTag" to "en-GB", "timeZoneId" to "Europe/London"))
                                        1 -> applyPreset(tr("Beijing location & time zone applied", "已填充北京定位与时区"), mapOf("locationMode" to "fixed", "latitude" to "39.9042", "longitude" to "116.4074", "timeZoneId" to "Asia/Shanghai", "localeTag" to "zh-CN"))
                                        2 -> applyPreset(tr("London location & time zone applied", "已填充伦敦定位与时区"), mapOf("locationMode" to "fixed", "latitude" to "51.5074", "longitude" to "-0.1278", "timeZoneId" to "Europe/London", "localeTag" to "en-GB"))
                                        3 -> applyPreset(tr("Tokyo location & time zone applied", "已填充东京定位与时区"), mapOf("locationMode" to "fixed", "latitude" to "35.6762", "longitude" to "139.6503", "timeZoneId" to "Asia/Tokyo", "localeTag" to "ja-JP"))
                                    }
                                }
                            }
                        )
                    }
                    YSection(tr("Save preset result", "保存预设结果")) {
                        YHostedActionRow(
                            tr("Save current parameters", "保存当前参数"),
                            summary = if (target.isBlank()) tr("Select a target on the Profile page first", "请先在配置页选择目标") else target,
                            value = tr("$overriddenCount overrides", "$overriddenCount 项覆盖"),
                            icon = "save",
                            enabled = target.isNotBlank(),
                            onClick = {
                                val raw = buildJson()
                                if (raw == null) ui.update { it.copy(status = tr("Invalid value or format", "参数不合法，请检查范围及格式")) }
                                else saveCurrent(raw)
                            }
                        )
                    }
                }
                2 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    val categoryLabels = if (zh) listOf("全部", "显示", "区域与语言", "行为", "定位") else listOf("All", "Display", "Region & language", "Behavior", "Location")
                    val categoryKeys = listOf(
                        emptySet(),
                        setOf("densityDpi", "widthPixels", "heightPixels", "smallestWidthDp", "screenWidthDp", "screenHeightDp", "fontScale", "xdpi", "ydpi", "refreshRate"),
                        setOf("localeTag", "timeZoneId", "nightMode", "orientation"),
                        setOf("userAgent", "allowScreenshots", "keepScreenOn"),
                        setOf("locationMode", "latitude", "longitude", "altitude", "accuracy", "speed", "bearing", "randomRadiusMeters", "locationUpdateIntervalMs")
                    )
                    val paramFilter = paramQuery.trim()
                    val shownFields = fields.filter { f ->
                        val inCategory = paramCategory == 0 || f.key in categoryKeys.getOrElse(paramCategory) { emptySet() }
                        val matchesQuery = paramFilter.isEmpty() || f.key.contains(paramFilter, true) || f.label.contains(paramFilter, true) || f.english.contains(paramFilter, true)
                        val matchesModified = !onlyModifiedParams || valueOf(f).isNotBlank()
                        inCategory && matchesQuery && matchesModified
                    }
                    YSection(tr("Parameter overrides (blank = system/app default)", "参数覆盖（留空 = 跟随系统/应用默认）")) {
                        YHostedProgressRow(
                            title = tr("Overridden fields", "覆盖字段"),
                            value = overriddenCount,
                            max = fields.size.coerceAtLeast(1)
                        )
                        YSearchField(paramQuery, { paramQuery = it }, if (zh) "搜索参数名称或 key" else "Search parameter name or key")
                        YHostedChoiceRow(if (zh) "参数分类" else "Category", categoryLabels, paramCategory, { paramCategory = it })
                        YHostedSwitchRow(if (zh) "仅显示已修改" else "Modified only", onlyModifiedParams, { onlyModifiedParams = it })
                        YSummary(if (zh) "显示 ${shownFields.size} / ${fields.size} 项" else "Showing ${shownFields.size} of ${fields.size}")
                        if (shownFields.isEmpty()) YHostedEmptyState(title = tr("No matching parameters", "没有匹配的参数"), summary = tr("Adjust the search or filters", "调整搜索词或筛选条件"))
                        for (f in shownFields) {
                            val label = if (zh) f.label else f.english
                            val current = valueOf(f)
                            val baseline = baselineValue(f, dm, cf)
                            if (f.choice()) {
                                val optionValues = ArrayList<String>()
                                val optionLabels = ArrayList<String>()
                                optionLabels.add(tr("Default (no override)", "默认（不覆盖）"))
                                if (f.enumChoice()) {
                                    for (option in f.kind.split("|")) { optionValues.add(option); optionLabels.add(enumLabel(option, zh)) }
                                } else {
                                    optionValues.addAll(f.presets.orEmpty())
                                    optionLabels.addAll(f.presets.orEmpty())
                                    optionValues.add("__custom__")
                                    optionLabels.add(tr("Custom…", "自定义…"))
                                }
                                val selectedIdx = if (current.isEmpty()) 0 else optionValues.indexOf(current).let { if (it >= 0) it + 1 else if (!f.enumChoice()) optionValues.size else 0 }
                                val choiceSummary = tr("Current: $baseline", "系统当前值：$baseline")
                                YHostedChoiceRow(label, optionLabels, selectedIdx, summary = if (current.isBlank()) choiceSummary else tr("Overridden · ", "已覆盖 · ") + choiceSummary, onSelect = { index ->
                                    if (index == 0) setValue(f, "")
                                    else {
                                        val chosen = optionValues.getOrNull(index - 1)
                                        if (chosen == "__custom__") editField = f else setValue(f, chosen.orEmpty())
                                    }
                                })
                            } else {
                                YHostedActionRow(
                                    label,
                                    summary = tr("Current: $baseline", "系统当前值：$baseline"),
                                    value = current.ifBlank { tr("default", "默认") },
                                    tone = if (current.isNotBlank()) YHostedTone.ACCENT else YHostedTone.NEUTRAL,
                                    onClick = { editField = f }
                                )
                            }
                        }
                    }
                }
                3 -> Column(Modifier.fillMaxSize()) {
                    if (state.status.isNotBlank()) {
                        YHostedBanner(text = state.status, tone = YHostedTone.INFO, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                    }
                    YHostedSearchBar(
                        query = appQuery,
                        onQueryChange = { appQuery = it },
                        chips = listOf(
                            YHostedFilterChip("system", tr("Show system apps", "显示系统应用"), showSystem, -1),
                            YHostedFilterChip("configured", tr("Configured only", "仅已配置"), configuredOnly, -1)
                        ),
                        onFilter = { id ->
                            if (id == "system") showSystem = !showSystem
                            if (id == "configured") configuredOnly = !configuredOnly
                            loadApps(context, zh, appQuery, showSystem, configuredOnly)
                        }
                    )
                    YHostedActionRow(tr("Refresh app list", "刷新应用列表"), icon = "refresh", value = state.apps.size.toString(), onClick = { loadApps(context, zh, appQuery, showSystem, configuredOnly) })
                    if (appStatus.isNotBlank()) YHostedBanner(text = appStatus, tone = YHostedTone.INFO, modifier = Modifier.padding(horizontal = 16.dp))
                    if (state.appStatus.isNotBlank()) YSummary(state.appStatus)
                    if (state.apps.isEmpty()) {
                        YHostedEmptyState(
                            title = tr("No matching apps", "没有匹配的应用"),
                            summary = tr("Adjust the query or filters and refresh", "调整搜索词或筛选条件后刷新"),
                            modifier = Modifier.padding(16.dp)
                        )
                    } else {
                        YHostedRichGrid(
                            items = state.apps.take(200).map { (text, pkg) ->
                                val configured = state.profiles.any { it == pkg || it.startsWith("$pkg:") }
                                YHostedMediaItem(
                                    id = pkg,
                                    title = text.substringBefore(" · "),
                                    subtitle = pkg,
                                    badge = if (pkg == target) tr("selected", "已选择") else if (configured) tr("configured", "已配置") else tr("none", "未配置"),
                                    badgeTone = if (pkg == target) YHostedTone.ACCENT else if (configured) YHostedTone.SUCCESS else YHostedTone.NEUTRAL,
                                    icon = "apps",
                                    packageName = pkg
                                )
                            },
                            columns = 2,
                            modifier = Modifier.weight(1f),
                            onItemClick = { _, item ->
                                target = item.id
                                loadProfile()
                                appStatus = tr("Selected ${item.id}; edit on Profile page", "已选择 ${item.id}，切换到配置页编辑")
                            }
                        )
                    }
                }
                4 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(tr("Target app diagnostics", "目标应用信息诊断")) {
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "diag", tr("App info & legacy migration", "应用信息与旧配置迁移"), tr("Inspect app, probe and migrate legacy config", "读取应用信息、探测与迁移旧配置"),
                                    listOf(
                                        YHostedListItem(tr("Load app info", "读取应用信息"), tr("Show UID, SDK, version, launch activity, orientation and profile summary", "显示 UID、SDK、版本、启动 Activity、方向与配置摘要"), icon = "info"),
                                        YHostedListItem(tr("Copy selected package", "复制已选包名"), target.ifBlank { "—" }, icon = "copy"),
                                        YHostedListItem(tr("Probe legacy YSuite config (host Root)", "探测 YSuite 旧配置（宿主 Root）"), tr("Read legacy config through host", "通过宿主读取旧配置"), icon = "search"),
                                        YHostedListItem(tr("Migrate target profile from legacy YSuite config", "从 YSuite 旧配置迁移目标应用配置"), tr("Read and save compatible fields", "读取并保存兼容字段"), icon = "download")
                                    )
                                )
                            ),
                            onItemClick = { _, index ->
                                when (index) {
                                    0 -> {
                                        val raw = target.trim()
                                        val pkg = raw.split(":", limit = 2)[0]
                                        try {
                                            val pm = context.packageManager
                                            val info = pm.getApplicationInfo(pkg, 0)
                                            val pkgInfo = pm.getPackageInfo(pkg, 0)
                                            var flags = if ((info.flags and ApplicationInfo.FLAG_SYSTEM) != 0) "system" else "user"
                                            if ((info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0) flags += "+updated"
                                            if ((info.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) flags += "+debuggable"
                                            val profile = profiles?.profiles()?.get(raw) ?: "{}"
                                            val launch = pm.getLaunchIntentForPackage(pkg)
                                            val component = launch?.component
                                            var launchActivity = component?.className ?: "—"
                                            var manifestOrientation = "—"
                                            var taskAffinity = "—"
                                            if (component != null) {
                                                try {
                                                    val ai = pm.getActivityInfo(component, 0)
                                                    manifestOrientation = orientationName(ai.screenOrientation)
                                                    taskAffinity = ai.taskAffinity ?: "—"
                                                    launchActivity = "${ai.name} (exported=${ai.exported}, launchMode=${launchModeName(ai.launchMode)})"
                                                } catch (_: Exception) { }
                                            }
                                            val baseline = state.baselines[raw]
                                            val text = "package=$pkg\nuid=${info.uid} · $flags\ntargetSdk=${info.targetSdkVersion} · minSdk=${if (info.minSdkVersion >= 0) info.minSdkVersion else "?"}" +
                                                "\nversion=${pkgInfo.versionName ?: "?"} (${pkgInfo.longVersionCode})\nprocess=${info.processName ?: pkg}" +
                                                "\nlaunchActivity=$launchActivity\nmanifestOrientation=$manifestOrientation · taskAffinity=$taskAffinity" +
                                                "\nlabel=${pm.getApplicationLabel(info)} · enabled=${info.enabled}\ndataDir=${info.dataDir}" +
                                                (if (!baseline.isNullOrBlank()) "\nfirstUseBaseline=$baseline" else "\nfirstUseBaseline=(not saved yet)") +
                                                "\nprofile=${if (profile.length > 600) profile.take(600) + "…" else profile}"
                                            ui.update { it.copy(diagnostics = text) }
                                        } catch (_: Exception) { ui.update { it.copy(diagnostics = tr("App not found", "未找到该应用")) } }
                                    }
                                    1 -> {
                                        try { pluginHost.writeClipboard("YParam", target.trim()) } catch (_: SecurityException) { }
                                        appStatus = tr("Package copied", "已复制包名")
                                    }
                                    2 -> worker?.submit {
                                        val response = pluginHost.call("param.migrate", JSONObject().put("action", "probe").put("package", "com.yagay.ysuite"))
                                        val text = if (response.optBoolean("ok")) response.optString("output", "(empty)")
                                        else tr("Probe failed: ", "探测失败：") + response.optString("status") + " " + response.optString("reason")
                                        ui.update { it.copy(diagnostics = text.take(4000)) }
                                        null
                                    }
                                    3 -> {
                                        val raw = target.trim()
                                        val pkg = raw.split(":", limit = 2)[0]
                                        if (!pkg.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+"))) {
                                            ui.update { it.copy(status = tr("Invalid target package", "目标包名无效")) }
                                        } else if (services?.permissions()?.root() != "authorized") {
                                            ui.update { it.copy(status = tr("Authorize Root in YPlugs first", "请先在 YPlugs 授权 Root")) }
                                        } else {
                                            worker?.submit {
                                                val response = pluginHost.call("param.migrate", JSONObject().put("action", "read").put("package", "com.yagay.ysuite").put("target", pkg))
                                                if (!response.optBoolean("ok")) {
                                                    ui.update { it.copy(diagnostics = tr("Migration read failed: ", "迁移读取失败：") + response.optString("status") + " " + response.optString("reason")) }
                                                    return@submit null
                                                }
                                                val escaped = response.optString("output", "").trim()
                                                if (escaped.isEmpty()) {
                                                    ui.update { it.copy(diagnostics = tr("No legacy YSuite profile for this app", "未找到该应用的 YSuite 旧配置")) }
                                                    return@submit null
                                                }
                                                val json = escaped.replace("&quot;", "\"").replace("&apos;", "'")
                                                    .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
                                                try {
                                                    val legacy = JSONObject(json)
                                                    val imported = LinkedHashMap<Field, String>()
                                                    for (field in fields) {
                                                        if (!legacy.has(field.key) || legacy.isNull(field.key)) continue
                                                        val entry = legacy.get(field.key)
                                                        if (entry !is String && entry !is Number && entry !is Boolean) throw IllegalArgumentException("invalid field: ${field.key}")
                                                        val value = entry.toString()
                                                        parse(field, value)
                                                        imported[field] = value
                                                    }
                                                    if (imported.isEmpty()) throw IllegalArgumentException("no recognized fields")
                                                    imported.forEach { (field, value) -> setValue(field, value) }
                                                    saveProfile(raw, json, zh)
                                                    ui.update { it.copy(diagnostics = if (zh) "已迁移 ${imported.size} 个字段并保存" else "Migrated ${imported.size} fields and saved") }
                                                } catch (_: Exception) {
                                                    ui.update { it.copy(status = tr("Invalid legacy profile", "旧配置格式无效")) }
                                                }
                                                null
                                            }
                                        }
                                    }
                                }
                            }
                        )
                    }
                    YSection(tr("Current device baseline", "当前设备基准值")) {
                        val saved = state.baselines[target.trim()]
                        val baselineDisplay = if (saved.isNullOrBlank()) baselineItems else baselineItems + YHostedEvidenceItem(
                            tr("Saved baseline", "已保存基线"),
                            saved.take(1200),
                            tr("First-use baseline saved for target", "目标首次修改前基线"),
                            YHostedTone.SUCCESS
                        )
                        YHostedEvidenceView(baselineDisplay)
                    }
                    YSection(tr("Current profile JSON preview", "当前配置 JSON 预览")) {
                        YHostedJsonTreeView(previewJson)
                    }
                }
                else -> Unit

            }
        }

        if (editTarget) {
            YHostedPromptDialog(
                title = tr("Target package or process", "目标包名或包名:进程"),
                initial = target,
                hint = tr("Package or package:process", "目标包名或包名:进程"),
                onSave = { target = it; editTarget = false },
                onDismiss = { editTarget = false }
            )
        }
        if (editField != null) {
            val f = editField!!
            YHostedPromptDialog(
                title = if (zh) f.label else f.english,
                initial = valueOf(f),
                hint = tr("Blank = default", "留空=默认"),
                onSave = { setValue(f, it); editField = null },
                onDismiss = { editField = null }
            )
        }
        if (editImport) {
            YHostedPromptDialog(
                title = tr("Import legacy profile", "导入旧版配置"),
                hint = tr("Paste a legacy single-app profile", "粘贴旧版单应用配置"),
                multiline = true,
                onSave = { editImport = false; applyLegacyJson(it) },
                onDismiss = { editImport = false }
            )
        }
        if (trialPrompt) {
            YHostedPromptDialog(
                title = tr("Quick font scale (%)", "快速字体缩放 (%)"),
                hint = tr("85–160, 0 removes override; writes current target profile", "85–160，0 移除覆盖；写入当前目标配置"),
                onSave = { value ->
                    trialPrompt = false
                    val pct = value.trim().toIntOrNull()
                    if (pct == null || (pct != 0 && (pct < 85 || pct > 160))) {
                        ui.update { it.copy(diagnostics = tr("Invalid percent (85–160 or 0)", "百分比无效（85–160 或 0）")) }
                    } else trialFontScale(pct, target.trim(), zh)
                },
                onDismiss = { trialPrompt = false }
            )
        }
        if (chooseProfile) {
            YHostedActionSheet(
                title = tr("Select saved profile", "选择已有配置"),
                items = state.profiles.map { name ->
                    YHostedAction(name, null, YHostedTone.ACCENT, true, Runnable { chooseProfile = false; target = name; loadProfile() })
                },
                onDismiss = { chooseProfile = false }
            )
        }
        if (pickerOpen) {
            YHostedSearchableMultiPicker(
                options = state.pickApps,
                selected = emptySet(),
                onApply = { selected ->
                    val pkg = selected.firstOrNull().orEmpty()
                    if (pkg.isNotEmpty()) { target = pkg; loadProfile() }
                    pickerOpen = false
                },
                onDismiss = { pickerOpen = false }
            )
        }
        if (confirmReset) {
            YHostedConfirmDialog(
                title = tr("Reset all overrides", "重置全部参数"),
                message = tr("All override fields will be cleared and saved as an empty profile. Continue?",
                    "将清空当前表单中的所有覆盖项并保存为空配置，确定继续？"),
                danger = true,
                onConfirm = {
                    confirmReset = false
                    for (f in fields) setValue(f, "")
                    saveCurrent("{}")
                },
                onDismiss = { confirmReset = false }
            )
        }
        if (confirmDelete) {
            YHostedConfirmDialog(
                title = tr("Delete profile", "删除配置"),
                message = target,
                danger = true,
                onConfirm = {
                    confirmDelete = false
                    for (f in fields) setValue(f, "")
                    saveCurrent("{}")
                },
                onDismiss = { confirmDelete = false }
            )
        }
    }
}
