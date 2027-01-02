package com.yagay.yplugins.yfloat

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Base64
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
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
import com.yagay.common.hosted.YHostedEvidenceItem
import com.yagay.common.hosted.YHostedLogEntry
import com.yagay.common.hosted.YHostedLogLevel
import com.yagay.common.hosted.YHostedMetric
import com.yagay.common.hosted.YHostedNavItem
import com.yagay.common.hosted.YHostedPermissionGroup
import com.yagay.common.hosted.YHostedPermissionItem
import com.yagay.common.hosted.YHostedFormField
import com.yagay.common.hosted.YHostedListItem
import com.yagay.common.hosted.YHostedTone
import com.yagay.common.sdk.YCommon
import com.yagay.common.sdk.concurrent.YTaskScope
import com.yagay.common.sdk.config.YConfigStore
import com.yagay.common.sdk.plugin.hosted.YHostedPluginAccess
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext
import com.yagay.common.sdk.plugin.hosted.YHostedTargetSpec
import com.yagay.common.services.YOverlayController
import com.yagay.common.services.hosted.YHostedServices
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TreeMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/** Hosted YFloat plugin: overlay preview, OCR result workspace, model catalog and capture policy. */
class FloatPlugin : com.yagay.common.compose.YHostedComposePlugin, SplittablePlugin {
    private data class ModelSpec(
        val key: String, val title: String, val det: String, val rec: String,
        val detMin: Long, val recMin: Long, val detMax: Long, val recMax: Long
    )

    private data class HistoryEntry(val ts: Long, val source: String, val text: String, val label: String)

    private data class UiState(
        val status: String = "",
        val permissionSummary: String = "",
        val overlayStatus: String = "",
        val leaseStatus: String = "",
        val captureStatus: String = "",
        val hostStatus: String = "",
        val latestText: String = "",
        val resultSummary: String = "",
        val history: List<HistoryEntry> = emptyList(),
        val log: List<String> = emptyList(),
        val customActions: List<JSONObject> = emptyList(),
        val imageLabels: List<String> = emptyList(),
        val imageUris: List<Uri> = emptyList(),
        val imagePickerOpen: Boolean = false,
        val ocrResultText: String? = null,
        val ocrTokenCount: Int = 0,
        val wordPickerOpen: Boolean = false,
        val wordLabels: List<String> = emptyList(),
        val historyActionIndex: Int? = null,
        val customActionIndex: Int? = null,
        val clearHistoryConfirm: Boolean = false,
        val editOcrOpen: Boolean = false,
        val addActionOpen: Boolean = false
    )

    private var services: YHostedServices? = null
    private var config: YConfigStore? = null
    private var worker: YTaskScope? = null
    private var application: Context? = null
    private var previewOverlay: YOverlayController? = null
    private var pendingOcrTree: AutoCloseable? = null
    private var pendingExport: AutoCloseable? = null
    @Volatile
    private var lastOcrText: String = ""
    private val recent = ArrayList<String>()
    private val ui = MutableStateFlow(UiState())

    private var currentOcrTokens: List<String> = emptyList()
    private var currentOcrSpans: List<OcrSelectionText.Span> = emptyList()
    private var currentOcrLines: List<Int> = emptyList()

    private val models = listOf(
        ModelSpec("tiny", "PP-OCRv6 Tiny", "PP-OCRv6_tiny_det_onnx", "PP-OCRv6_tiny_rec_onnx", 1500000, 4000000, 8000000, 16000000),
        ModelSpec("small", "PP-OCRv6 Small", "PP-OCRv6_small_det_onnx", "PP-OCRv6_small_rec_onnx", 9000000, 20000000, 24000000, 50000000),
        ModelSpec("medium", "PP-OCRv6 Medium", "PP-OCRv6_medium_det_onnx", "PP-OCRv6_medium_rec_onnx", 60000000, 74000000, 100000000, 125000000),
        ModelSpec("mobile", "PP-OCRv5 Mobile", "PP-OCRv5_mobile_det_onnx", "PP-OCRv5_mobile_rec_onnx", 4000000, 14000000, 14000000, 35000000)
    )

    private val gestureActionValues = listOf("none", "back", "home", "recents", "notifications", "quick_settings", "power", "screenshot", "ocr", "lock_screen", "google_circle", "atlas_panel", "nextep_toggle")
    private val customActionTypes = listOf("launch", "view_web", "web_search", "dial", "sms", "email", "map", "translate", "send_text", "view_text")

    private fun model(key: String): ModelSpec = models.firstOrNull { it.key == key } ?: models[0]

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
    private fun cancelOcrTree() {
        val old = pendingOcrTree
        pendingOcrTree = null
        if (old != null) try { old.close() } catch (_: Exception) { }
    }

    @Synchronized
    private fun cancelExport() {
        val old = pendingExport
        pendingExport = null
        if (old != null) try { old.close() } catch (_: Exception) { }
    }

    override fun start(application: Context, common: YCommon, access: YHostedPluginAccess): AutoCloseable =
        attach(application, HostedPluginHost("yfloat", common, access, application))

    private lateinit var pluginHost: PluginHost

    override fun attach(application: Context, host: PluginHost): AutoCloseable {
        pluginHost = host
        pluginHost.log("INFO", "Plugin attached")

        this.application = application
        services = host.services
        val schema = LinkedHashMap<String, Any>()
        schema["highLayer"] = false
        schema["secureCapture"] = false
        schema["edgeWake"] = false
        schema["ocrBackend"] = "none"
        schema["secureCaptureUntil"] = 0L
        schema["ocrModel"] = "tiny"
        schema["menuMainItems"] = 6
        schema["previewSizeDp"] = 48
        schema["previewAlpha"] = 100
        schema["previewYBasis"] = 4000
        schema["previewEdge"] = 1
        schema["ocrHistory"] = ""
        schema["gestureTap"] = "none"
        schema["gestureDoubleTap"] = "none"
        schema["gestureLongPress"] = "none"
        schema["gestureSwipeLeft"] = "none"
        schema["gestureSwipeRight"] = "none"
        schema["gestureSwipeUp"] = "none"
        schema["gestureSwipeDown"] = "none"
        schema["gestureSwipeDistance"] = "80"
        schema["gestureVibrate"] = false
        schema["gestureFollowTrack"] = true
        schema["gestureSnapEdge"] = true
        schema["gestureDoubleEdge"] = false
        schema["gestureLockScreen"] = false
        schema["gestureIme"] = true
        schema["gestureFastMove"] = false
        schema["customMenuActions"] = "[]"
        schema["ocrShowText"] = true
        schema["ocrShowImage"] = true
        schema["ocrCollapse"] = false
        schema["circleBorderColor"] = "#FF2196F3"
        schema["circleBorderWidth"] = "2"
        schema["circleEngine"] = "native"
        schema["circleGooglePackage"] = "com.google.android.googlequicksearchbox"
        schema["selectionMinWidthDp"] = "24"
        schema["selectionMinHeightDp"] = "24"
        schema["selectionConfidence"] = "0.5"
        schema["selectionPaddingDp"] = "8"
        schema["selectionCornerDp"] = "8"
        schema["selectionStrokeDp"] = "2"
        schema["selectionGlowDp"] = "0"
        schema["selectionScrimAlpha"] = "35"
        schema["selectionTrailDp"] = "6"
        schema["imageMinWidthDp"] = "32"
        schema["imageMinHeightDp"] = "32"
        schema["imageConfidence"] = "0.6"
        schema["imagePaddingDp"] = "6"
        schema["edgeWakeThresholdDp"] = "24"
        schema["textHandleDp"] = "7"
        schema["cropPaddingDp"] = "4"
        config = services!!.config("yfloat", schema)
        lastOcrText = latestHistoryText()
        worker = YTaskScope("yfloat", 1, 8)
        return AutoCloseable {
            hidePreview()
            cancelOcrTree()
            cancelExport()
            worker?.close()
        }
    }

    private fun latestHistoryText(): String {
        try {
            val history = JSONArray(config?.snapshot()?.values()?.text("ocrHistory", "") ?: "")
            if (history.length() > 0) return history.getJSONObject(0).optString("text", "")
        } catch (_: Exception) { }
        return ""
    }

    private fun historyEntries(): List<JSONObject> {
        val entries = ArrayList<JSONObject>()
        try {
            val history = JSONArray(config?.snapshot()?.values()?.text("ocrHistory", "") ?: "")
            for (i in 0 until history.length()) {
                if (entries.size >= 12) break
                val item = history.optJSONObject(i)
                if (item != null) entries.add(item)
            }
        } catch (_: Exception) { }
        return entries
    }

    private fun refreshResults(zh: Boolean) {
        val latest = lastOcrText
        val format = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
        val entries = historyEntries().map { item ->
            val text = item.optString("text", "")
            HistoryEntry(
                item.optLong("ts", 0L), item.optString("source", ""), text,
                format.format(Date(item.optLong("ts", 0L))) + " · " + text.length + (if (zh) " 字符\n" else " chars\n") + previewText(text)
            )
        }
        ui.update {
            it.copy(
                latestText = latest,
                resultSummary = if (latest.isEmpty()) (if (zh) "尚无 OCR 结果" else "No OCR result yet")
                else (if (zh) "最近结果：" else "Latest: ") + previewText(latest),
                history = entries
            )
        }
    }

    private fun loadCustomActions() {
        val actions = ArrayList<JSONObject>()
        try {
            val array = JSONArray(config?.snapshot()?.values()?.text("customMenuActions", "[]") ?: "[]")
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                actions.add(item)
            }
        } catch (_: Exception) { }
        ui.update { it.copy(customActions = actions) }
    }

    private fun refreshPermissions(zh: Boolean) {
        val perms = services?.permissions() ?: return
        val summary = (if (zh) "悬浮窗：" else "Overlay: ") + (if (perms.overlay()) (if (zh) "已授权" else "granted") else (if (zh) "未授权" else "denied")) +
            " · " + (if (zh) "无障碍：" else "Accessibility: ") + (if (perms.accessibility()) (if (zh) "已授权" else "granted") else (if (zh) "未授权" else "denied"))
        ui.update { it.copy(permissionSummary = summary) }
    }

    private fun saveOcrResult(text: String, source: String, zh: Boolean) {
        lastOcrText = text
        note((if (zh) "OCR 识别 " else "OCR recognized ") + text.length + (if (zh) " 字符" else " chars"))
        refreshResults(zh)
        val scope = worker ?: return
        val store = config ?: return
        try {
            scope.submit {
                try {
                    val entries = historyEntries()
                    val updated = JSONArray()
                    val item = JSONObject()
                    item.put("ts", System.currentTimeMillis())
                    item.put("source", source)
                    item.put("text", if (text.length > 4000) text.substring(0, 4000) else text)
                    updated.put(item)
                    for (existing in entries) if (updated.length() < 10) updated.put(existing)
                    val current = store.refresh()
                    store.patch(current.revision(), mapOf("ocrHistory" to updated.toString()))
                    refreshResults(zh)
                } catch (_: Exception) { }
                null
            }
        } catch (_: RuntimeException) { }
    }

    @Synchronized
    private fun hidePreview() {
        val old = previewOverlay
        previewOverlay = null
        if (old != null) {
            try { old.close() } catch (_: RuntimeException) { }
        }
    }

    override fun targetHooks(): List<YHostedTargetSpec> {
        val v = config?.snapshot()?.values() ?: return emptyList()
        val out = ArrayList<YHostedTargetSpec>()
        if (v.flag("secureCapture", false)) {
            val targetConfig = TreeMap<String, String>()
            targetConfig["enabled"] = "true"
            targetConfig["secure.capture"] = "true"
            targetConfig["until"] = v.longValue("secureCaptureUntil", 0L).toString()
            out.add(YHostedTargetSpec("android", "system_server", FloatTarget::class.java.name, targetConfig))
        }
        if (v.text("circleEngine", "native") == "google") {
            val pkg = v.text("circleGooglePackage", "com.google.android.googlequicksearchbox")
            if (com.yagay.common.sdk.plugin.YPluginProtocol.validPackage(pkg) && pkg != "android") {
                val cfg = TreeMap<String, String>()
                cfg["enabled"] = "true"
                cfg["circle.engine"] = "google"
                out.add(YHostedTargetSpec(pkg, pkg, FloatTarget::class.java.name, cfg))
            }
        }
        return out
    }

    private fun prepareOcrBytes(raw: ByteArray): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        var sample = 1
        val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
        while (maxDim / sample > 1800) sample *= 2
        val bitmap = BitmapFactory.decodeByteArray(raw, 0, raw.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw IOException("invalid image")
        try {
            var quality = 85
            while (true) {
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                val bytes = out.toByteArray()
                if (bytes.size <= 1_200_000 || quality <= 35) return bytes
                quality -= 15
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun recognizeImage(context: Context, uri: Uri, zh: Boolean) {
        ui.update { it.copy(status = if (zh) "正在请求宿主 OCR…" else "Requesting host OCR…") }
        val scope = worker ?: return
        try {
            scope.submit {
                val text: String
                val response: JSONObject
                try {
                    val bytes: ByteArray
                    val input = context.contentResolver.openInputStream(uri) ?: throw IOException("unreadable image")
                    input.use { stream ->
                        val out = ByteArrayOutputStream()
                        val buffer = ByteArray(16 * 1024)
                        var read: Int
                        while (true) {
                            read = stream.read(buffer)
                            if (read <= 0) break
                            if (out.size() + read > 16 * 1024 * 1024) throw IOException("image too large")
                            out.write(buffer, 0, read)
                        }
                        bytes = out.toByteArray()
                    }
                    val encoded = Base64.encodeToString(prepareOcrBytes(bytes), Base64.NO_WRAP)
                    response = pluginHost.call("float.ocr", JSONObject().put("action", "recognize").put("imageBase64", encoded))
                    if (!response.optBoolean("ok")) {
                        ui.update { it.copy(status = (if (zh) "识别失败：" else "Recognition failed: ") + response.optString("status") + " " + response.optString("reason")) }
                        return@submit null
                    }
                    text = response.optString("text", "")
                } catch (error: Exception) {
                    ui.update { it.copy(status = (if (zh) "识别失败：" else "Recognition failed: ") + error.javaClass.simpleName) }
                    return@submit null
                }
                saveOcrResult(text, uri.toString(), zh)
                val tokens = OcrSelectionText.tokens(text)
                val spans = OcrSelectionText.align(text, tokens, 0)
                currentOcrTokens = tokens
                currentOcrSpans = spans
                currentOcrLines = List(tokens.size) { 0 }
                ui.update { it.copy(status = if (zh) "OCR 完成" else "OCR complete", ocrResultText = text, ocrTokenCount = tokens.size) }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun copyToClipboard(text: String) {
        try { pluginHost.writeClipboard("YFloat OCR", text) } catch (_: SecurityException) { }
    }

    private fun exportText(context: Context, text: String, zh: Boolean) {
        val svc = services ?: return
        if (!svc.capabilityGranted("documents")) {
            ui.update { it.copy(status = if (zh) "请在 YPlugs 为 YFloat 授权文件夹访问" else "Grant YFloat folder access in YPlugs") }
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
                                val app = application ?: throw IOException("no application")
                                val root = svc.openTree(app, tree).root()
                                val resolver = app.contentResolver
                                if (resolver.persistedUriPermissions.none { tree == it.uri && it.isWritePermission }) throw IOException("write grant unavailable")
                                val document = DocumentsContract.createDocument(resolver, root, "text/plain", "YFloat-OCR-${System.currentTimeMillis()}.txt") ?: throw IOException("document unavailable")
                                val out = resolver.openOutputStream(document, "w") ?: throw IOException("stream unavailable")
                                out.use { it.write(text.toByteArray(StandardCharsets.UTF_8)) }
                                note(if (zh) "已导出 OCR 文本" else "Exported OCR text")
                                ui.update { it.copy(status = if (zh) "OCR 文本已导出" else "OCR text exported") }
                            } catch (_: Exception) {
                                ui.update { it.copy(status = if (zh) "导出失败" else "Export failed") }
                            }
                            null
                        }
                    } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
                }
            }
        } catch (_: RuntimeException) {
            ui.update { it.copy(status = if (zh) "请在 YPlugs 为 YFloat 授权文件夹访问" else "Grant YFloat folder access in YPlugs") }
        }
    }

    private fun executeCustomAction(context: Context, action: JSONObject, zh: Boolean) {
        val type = action.optString("type", "view_text")
        val value = action.optString("value", "")
        if (type == "view_text") {
            try { pluginHost.writeClipboard("YFloat", value) } catch (_: SecurityException) { }
            ui.update { it.copy(status = if (zh) "文本已复制到剪贴板" else "Text copied to clipboard") }
            return
        }
        try {
            val intent: Intent = when (type) {
                "launch" -> context.packageManager.getLaunchIntentForPackage(value) ?: run {
                    ui.update { it.copy(status = if (zh) "无法启动应用" else "Cannot launch app") }
                    return
                }
                "view_web" -> Intent(Intent.ACTION_VIEW, Uri.parse(if (value.startsWith("http")) value else "https://$value"))
                "web_search" -> Intent(Intent.ACTION_WEB_SEARCH).putExtra(android.app.SearchManager.QUERY, value)
                "dial" -> Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(value)}"))
                "sms" -> Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(value)}"))
                "email" -> Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:${Uri.encode(value)}"))
                "map" -> Intent(Intent.ACTION_VIEW, Uri.parse(if (value.startsWith("geo:")) value else "geo:0,0?q=${Uri.encode(value)}"))
                "send_text" -> Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, value)
                "translate" -> Intent(Intent.ACTION_VIEW, Uri.parse("https://translate.google.com/?text=${Uri.encode(value)}"))
                else -> {
                    ui.update { it.copy(status = if (zh) "未知动作类型" else "Unknown action type") }
                    return
                }
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            ui.update { it.copy(status = (if (zh) "已执行：" else "Ran: ") + action.optString("label", type)) }
        } catch (_: Exception) {
            ui.update { it.copy(status = if (zh) "动作执行失败" else "Action failed") }
        }
    }

    private fun customActions(): JSONArray {
        return try { JSONArray(config?.snapshot()?.values()?.text("customMenuActions", "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
    }

    private fun saveCustomActions(actions: JSONArray, zh: Boolean) {
        val raw = actions.toString()
        if (raw.length > 16384) {
            ui.update { it.copy(status = if (zh) "自定义动作过多" else "Too many custom actions") }
            return
        }
        val parsed = ArrayList<JSONObject>()
        for (i in 0 until actions.length()) actions.optJSONObject(i)?.let { parsed.add(it) }
        ui.update { it.copy(customActions = parsed) }
        val scope = worker ?: return
        val store = config ?: return
        try {
            scope.submit {
                try {
                    val current = store.refresh()
                    store.patch(current.revision(), mapOf("customMenuActions" to raw))
                    note(if (zh) "保存自定义菜单动作" else "Saved custom menu actions")
                    ui.update { it.copy(status = if (zh) "自定义动作已保存" else "Custom actions saved") }
                } catch (_: Exception) { ui.update { it.copy(status = if (zh) "保存失败" else "Save failed") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun deleteCustomAction(target: JSONObject, zh: Boolean) {
        try {
            val old = customActions()
            val updated = JSONArray()
            for (i in 0 until old.length()) {
                val item = old.optJSONObject(i) ?: continue
                if (!(item.optString("type") == target.optString("type") &&
                        item.optString("label") == target.optString("label") &&
                        item.optString("value") == target.optString("value"))) updated.put(item)
            }
            saveCustomActions(updated, zh)
        } catch (_: Exception) { }
    }

    private fun scopeCall(action: String, zh: Boolean) {
        val scope = worker ?: return
        val svc = services ?: return
        try {
            scope.submit {
                val args = JSONObject().put("action", action)
                val v = config?.snapshot()?.values()
                val packages = JSONArray()
                if (v?.flag("secureCapture", false) == true) packages.put("android")
                if (v?.text("circleEngine", "native") == "google") {
                    val pkg = v.text("circleGooglePackage", "com.google.android.googlequicksearchbox")
                    if (com.yagay.common.sdk.plugin.YPluginProtocol.validPackage(pkg)) packages.put(pkg)
                }
                if (action == "request" || action == "remove") {
                    if (packages.length() == 0) {
                        ui.update { it.copy(hostStatus = if (zh) "请先启用安全截图或 Google 圈选引擎以确定目标包" else "Enable secure capture or Google Circle engine first") }
                        return@submit null
                    }
                    args.put("packages", packages)
                }
                if (action == "reload" && packages.length() > 0) args.put("process", packages.optString(0))
                val response = pluginHost.call("float.scope", args)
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

    private fun captureAndRecognizeSync(svc: YHostedServices, zh: Boolean) {
        if (!svc.permissions().accessibility()) {
            ui.update { it.copy(captureStatus = if (zh) "无障碍未授权，无法截图" else "Accessibility not granted; cannot capture") }
            return
        }
        try {
            val png = svc.accessibility().screenshotPng()
            if (png == null || png.isEmpty()) {
                ui.update { it.copy(captureStatus = if (zh) "截图返回为空（无障碍未连接或系统限制）" else "Screenshot returned empty (service disconnected or restricted)") }
                return
            }
            val encoded = Base64.encodeToString(prepareOcrBytes(png), Base64.NO_WRAP)
            val response = pluginHost.call("float.ocr", JSONObject().put("action", "recognize").put("imageBase64", encoded))
            if (!response.optBoolean("ok")) {
                ui.update { it.copy(captureStatus = (if (zh) "截图成功（" else "Captured (") + png.size + (if (zh) " 字节），OCR 失败：" else " bytes), OCR failed: ") + response.optString("status") + " " + response.optString("reason")) }
                return
            }
            val text = response.optString("text", "")
            val tokens = OcrSelectionText.tokens(text)
            currentOcrTokens = tokens
            currentOcrSpans = emptyList()
            currentOcrLines = emptyList()
            saveOcrResult(text, if (zh) "无障碍截图" else "accessibility capture", zh)
            ui.update { it.copy(captureStatus = (if (zh) "截图并 OCR 完成：" else "Captured & OCR complete: ") + text.length + (if (zh) " 字符" else " chars"), ocrResultText = text, ocrTokenCount = tokens.size) }
            note((if (zh) "无障碍截图 OCR " else "Accessibility capture OCR ") + png.size + " B")
        } catch (error: Exception) {
            ui.update { it.copy(captureStatus = (if (zh) "截图/OCR 失败：" else "Capture/OCR failed: ") + error.javaClass.simpleName) }
        }
    }

    private fun captureAndRecognize(zh: Boolean) {
        val scope = worker ?: return
        val svc = services ?: return
        ui.update { it.copy(status = if (zh) "正在通过无障碍截图并 OCR…" else "Capturing screen and running OCR…") }
        try {
            scope.submit { captureAndRecognizeSync(svc, zh); null }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun performGestureAction(action: String, zh: Boolean) {
        if (action.isBlank() || action == "none") return
        val scope = worker ?: return
        val svc = services ?: return
        val ctx = application ?: return
        try {
            scope.submit {
                try {
                    when (action) {
                        "ocr", "screenshot" -> captureAndRecognizeSync(svc, zh)
                        "google_circle" -> launchGoogleCircle(svc, ctx, zh)
                        "atlas_panel" -> externalAtlasPanel(ctx, zh)
                        "nextep_toggle" -> externalNeXtepToggle(svc, ctx, zh)
                        "power", "lock_screen" -> ui.update { it.copy(status = if (zh) "当前托管接口不支持该动作：$action" else "Action not supported by hosted API: $action") }
                        else -> {
                            if (!svc.permissions().accessibility() || !svc.accessibility().connected()) {
                                ui.update { it.copy(status = if (zh) "无障碍服务未连接" else "Accessibility service not connected") }
                            } else {
                                val dm = ctx.resources.displayMetrics
                                val w = dm.widthPixels.toFloat(); val h = dm.heightPixels.toFloat()
                                val ok = when (action) {
                                    "back" -> svc.accessibility().swipe(2f, h / 2f, w * 0.5f, h / 2f, 180)
                                    "home" -> svc.accessibility().swipe(w / 2f, h - 2f, w / 2f, h * 0.4f, 250)
                                    "recents" -> svc.accessibility().swipe(w / 2f, h - 2f, w / 2f, h * 0.25f, 400)
                                    "notifications" -> svc.accessibility().swipe(w / 2f, 1f, w / 2f, h * 0.7f, 250)
                                    "quick_settings" -> svc.accessibility().swipe(w / 2f, 1f, w / 2f, h * 0.85f, 320)
                                    else -> false
                                }
                                ui.update { it.copy(status = (if (ok) (if (zh) "已执行手势动作：" else "Gesture action executed: ") else (if (zh) "手势动作未执行：" else "Gesture action failed: ")) + action) }
                                note((if (zh) "悬浮按钮手势 " else "Overlay gesture ") + action + " · " + ok)
                            }
                        }
                    }
                } catch (error: Exception) { ui.update { it.copy(status = (if (zh) "手势动作失败：" else "Gesture action failed: ") + error.javaClass.simpleName) } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun externalAtlasPanel(ctx: Context, zh: Boolean) {
        val pkg = "uk.wort.atlas"
        val installed = runCatching { ctx.packageManager.getPackageInfo(pkg, 0) }.isSuccess
        if (!installed) {
            ui.update { it.copy(status = if (zh) "未安装 Atlas，无法打开面板" else "Atlas is not installed") }
            return
        }
        try {
            val intent = Intent("uk.wort.atlas.overlay.OPEN_PANEL").setClassName(pkg, "uk.wort.atlas.overlay.AtlasExternalActionReceiver")
            ctx.sendBroadcast(intent)
            ui.update { it.copy(status = if (zh) "已请求 Atlas 打开面板" else "Atlas open panel requested") }
            note("Atlas open panel")
        } catch (e: Exception) {
            ui.update { it.copy(status = (if (zh) "Atlas 调用失败：" else "Atlas failed: ") + e.javaClass.simpleName) }
        }
    }

    private fun externalNeXtepToggle(svc: YHostedServices, ctx: Context, zh: Boolean) {
        val pkg = "io.github.lujinxin.nextep"
        val installed = runCatching { ctx.packageManager.getPackageInfo(pkg, 0) }.isSuccess
        if (!installed) {
            ui.update { it.copy(status = if (zh) "未安装 NeXtep，无法切换工作区" else "NeXtep is not installed") }
            return
        }
        val rootAvailable = svc.capabilityGranted("root") && svc.permissions().root() == "authorized"
        if (!rootAvailable) {
            ui.update { it.copy(status = if (zh) "切换 NeXtep 需要 Root 授权" else "NeXtep toggle requires Root authorization") }
            return
        }
        val state = runCatching { svc.runRoot("settings get global nextep_workspace_active_v1", 3, 1024, false) }.getOrNull()
        val current = state?.output()?.trim().orEmpty()
        if (state == null || !state.ok() || (current != "0" && current != "1" && current != "null")) {
            ui.update { it.copy(status = (if (zh) "读取 NeXtep 状态失败：" else "NeXtep state read failed: ") + current.take(80)) }
            return
        }
        val request = if (current == "1") "false" else "true"
        val command = "am broadcast -n " + pkg + "/.trigger.WorkspaceControlBrokerReceiver -a " + pkg + ".action.HOST_SET_REQUEST --ez " + pkg + ".extra.REQUESTED_ACTIVE " + request
        val result = runCatching { svc.runRoot(command, 5, 2048, false) }.getOrNull()
        if (result != null && result.ok()) {
            ui.update { it.copy(status = (if (zh) "已请求 NeXtep 工作区 active=" else "NeXtep requested active=") + request) }
            note("NeXtep requestedActive=$request")
        } else {
            ui.update { it.copy(status = (if (zh) "NeXtep 切换失败：" else "NeXtep toggle failed: ") + result?.output()?.take(120).orEmpty()) }
        }
    }

    private fun launchGoogleCircle(svc: YHostedServices, ctx: Context, zh: Boolean) {
        val component = "com.parallelc.micts/com.parallelc.micts.ui.activity.MainActivity"
        val rootAvailable = svc.capabilityGranted("root") && svc.permissions().root() == "authorized"
        if (rootAvailable) {
            val result = runCatching { svc.runRoot("am start -n $component", 6, 4096, false) }.getOrNull()
            val out = result?.output().orEmpty()
            if (result != null && result.ok() && !out.contains("Error:") && !out.contains("Exception") && !out.contains("does not exist")) {
                ui.update { it.copy(status = if (zh) "已通过 Root 启动 Google 圈选（MiCTS）" else "Google Circle (MiCTS) launched via root") }
                note(if (zh) "Google Circle via root" else "Google Circle via root")
                return
            }
        }
        val launch = ctx.packageManager.getLaunchIntentForPackage("com.parallelc.micts")
            ?: Intent().setClassName("com.parallelc.micts", "com.parallelc.micts.ui.activity.MainActivity").addCategory(Intent.CATEGORY_LAUNCHER)
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                ctx.startActivity(launch)
                ui.update { it.copy(status = if (zh) "已启动 Google 圈选（MiCTS）" else "Google Circle (MiCTS) launched") }
                note(if (zh) "Google Circle via MiCTS" else "Google Circle via MiCTS")
            } catch (first: Exception) {
                val pkg = config?.snapshot()?.values()?.text("circleGooglePackage", "com.google.android.googlequicksearchbox") ?: "com.google.android.googlequicksearchbox"
                val fallback = ctx.packageManager.getLaunchIntentForPackage(pkg)
                if (fallback != null) {
                    fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    try {
                        ctx.startActivity(fallback)
                        ui.update { it.copy(status = (if (zh) "MiCTS 不可用，已打开 Google 应用：" else "MiCTS unavailable; opened Google app: ") + pkg) }
                    } catch (second: Exception) {
                        ui.update { it.copy(status = (if (zh) "Google 圈选启动失败：" else "Google Circle launch failed: ") + second.javaClass.simpleName) }
                    }
                } else {
                    ui.update { it.copy(status = (if (zh) "未安装 MiCTS 或 Google 应用：" else "MiCTS / Google app not installed: ") + first.javaClass.simpleName) }
                }
            }
        }
    }

    private fun attachPreviewGestures(badge: View, controller: YOverlayController, context: Context, zh: Boolean) {
        val drag = controller.dragListener()
        val v = config?.snapshot()?.values()
        val tap = v?.text("gestureTap", "none") ?: "none"
        val doubleTap = v?.text("gestureDoubleTap", "none") ?: "none"
        val longPress = v?.text("gestureLongPress", "none") ?: "none"
        val left = v?.text("gestureSwipeLeft", "none") ?: "none"
        val right = v?.text("gestureSwipeRight", "none") ?: "none"
        val up = v?.text("gestureSwipeUp", "none") ?: "none"
        val down = v?.text("gestureSwipeDown", "none") ?: "none"
        val distance = (v?.text("gestureSwipeDistance", "80") ?: "80").toIntOrNull() ?: 80
        val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean { performGestureAction(tap, zh); return true }
            override fun onDoubleTap(e: MotionEvent): Boolean { performGestureAction(doubleTap, zh); return true }
            override fun onLongPress(e: MotionEvent) { performGestureAction(longPress, zh) }
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (e1 == null) return false
                val dx = e2.x - e1.x; val dy = e2.y - e1.y
                val threshold = distance * context.resources.displayMetrics.density
                if (kotlin.math.abs(dx) < threshold && kotlin.math.abs(dy) < threshold) return false
                val action = if (kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                    if (dx < 0) left else right
                } else {
                    if (dy < 0) up else down
                }
                performGestureAction(action, zh)
                return true
            }
        })
        badge.setOnTouchListener { view, event -> detector.onTouchEvent(event); drag.onTouch(view, event) }
    }

    private fun togglePreview(context: Context, sizeDp: Int, alphaPercent: Int, edge: Int, yBasis: Int, zh: Boolean) {
        synchronized(this) {
            if (previewOverlay != null) {
                hidePreview()
                ui.update { it.copy(overlayStatus = if (zh) "已关闭悬浮窗测试预览" else "Overlay preview hidden") }
                return
            }
            val dm = context.resources.displayMetrics
            val safeSizeDp = sizeDp.coerceIn(36, 80)
            val size = (dm.density * safeSizeDp).toInt()
            val x = FloatingPositionMath.edgeX(edge, dm.widthPixels, size)
            val y = FloatingPositionMath.yFromBasisPoints(yBasis, maxOf(0, dm.heightPixels - size))
            val controller = services!!.overlay(size, size)
            val v = config?.snapshot()?.values()
            val badge = PreviewBadgeView(context, alphaPercent,
                v?.text("circleBorderColor", "#FF2196F3") ?: "#FF2196F3",
                (v?.text("selectionStrokeDp", "2") ?: "2").toIntOrNull() ?: 2,
                (v?.text("selectionCornerDp", "8") ?: "8").toIntOrNull() ?: 8,
                (v?.text("selectionGlowDp", "0") ?: "0").toIntOrNull() ?: 0,
                (v?.text("selectionScrimAlpha", "35") ?: "35").toIntOrNull() ?: 35,
                (v?.text("selectionTrailDp", "6") ?: "6").toIntOrNull() ?: 6)
            attachPreviewGestures(badge, controller, context, zh)
            val state = controller.show(badge, x, y)
            if (state == YOverlayController.State.SHOWN) {
                previewOverlay = controller
                ui.update { it.copy(overlayStatus = if (zh) "悬浮窗预览已显示（再次点击或离开页面关闭）" else "Overlay preview shown (tap again or leave page to hide)") }
                note(if (zh) "显示悬浮窗预览" else "Overlay preview shown")
            } else {
                controller.close()
                ui.update { it.copy(overlayStatus = (if (zh) "无法显示悬浮窗: " else "Overlay unavailable: ") + state.name) }
            }
        }
    }

    private fun saveSettings(zh: Boolean, changes: Map<String, Any>) {
        val scope = worker ?: return
        val store = config ?: return
        try {
            scope.submit {
                try {
                    val current = store.refresh()
                    if (store.patch(current.revision(), changes) == YConfigStore.Result.STALE) throw IllegalStateException("settings busy")
                    if (services?.capabilityGranted("host_events") == true) services?.events()?.publish("yfloat", YHostedTargetContext.REFRESH_TOPIC, "changed")
                    note(if (zh) "保存配置" else "Saved settings")
                    ui.update { it.copy(status = if (zh) "已保存；请在 YPlugs 检查权限与作用域状态" else "Saved; check permissions & scope in YPlugs") }
                } catch (_: Exception) { ui.update { it.copy(status = if (zh) "保存失败" else "Save failed") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun armSecureLease(zh: Boolean) {
        val scope = worker ?: return
        val store = config ?: return
        val until = System.currentTimeMillis() + 30000L
        try {
            scope.submit {
                try {
                    val current = store.refresh()
                    if (store.patch(current.revision(), mapOf("secureCaptureUntil" to until)) == YConfigStore.Result.STALE) throw IllegalStateException("settings busy")
                    if (services?.capabilityGranted("host_events") == true) services?.events()?.publish("yfloat", YHostedTargetContext.REFRESH_TOPIC, "changed")
                    note(if (zh) "开启 30 秒安全截图许可" else "Armed 30s secure capture lease")
                    ui.update { it.copy(leaseStatus = if (zh) "已开启 30 秒安全截图许可；请立即执行截图操作" else "Secure capture lease armed for 30 seconds; capture now") }
                } catch (_: Exception) { ui.update { it.copy(leaseStatus = if (zh) "开启失败" else "Could not arm lease") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun saveDisplaySettings(zh: Boolean, showText: Boolean, showImage: Boolean, collapse: Boolean, color: String, widthText: String) {
        val width = widthText.trim().toIntOrNull() ?: -1
        if (!Regex("#[0-9A-Fa-f]{8}").matches(color) || width < 1 || width > 8) {
            ui.update { it.copy(status = if (zh) "颜色需为 #AARRGGBB，宽度 1–8" else "Color must be #AARRGGBB and width 1-8") }
            return
        }
        val changes = LinkedHashMap<String, Any>()
        changes["ocrShowText"] = showText
        changes["ocrShowImage"] = showImage
        changes["ocrCollapse"] = collapse
        changes["circleBorderColor"] = color.uppercase(Locale.ROOT)
        changes["circleBorderWidth"] = width.toString()
        val scope = worker ?: return
        val store = config ?: return
        try {
            scope.submit {
                try {
                    val current = store.refresh()
                    if (store.patch(current.revision(), changes) == YConfigStore.Result.STALE) throw IllegalStateException("settings busy")
                    if (services?.capabilityGranted("host_events") == true) services?.events()?.publish("yfloat", YHostedTargetContext.REFRESH_TOPIC, "changed")
                    note(if (zh) "保存 OCR 显示设置" else "Saved OCR display settings")
                    ui.update { it.copy(status = if (zh) "OCR 显示设置已保存" else "OCR display settings saved") }
                } catch (_: Exception) { ui.update { it.copy(status = if (zh) "保存失败" else "Save failed") } }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun clearHistory(zh: Boolean) {
        val scope = worker ?: return
        val store = config ?: return
        try {
            scope.submit {
                try {
                    val current = store.refresh()
                    store.patch(current.revision(), mapOf("ocrHistory" to ""))
                    lastOcrText = ""
                    refreshResults(zh)
                    ui.update { it.copy(status = if (zh) "OCR 历史已清空" else "OCR history cleared") }
                } catch (_: Exception) { }
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(status = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun checkHostOcrEngine(zh: Boolean) {
        val scope = worker ?: return
        try {
            scope.submit {
                val response = pluginHost.call("float.ocr", JSONObject().put("action", "status"))
                val available = response.optBoolean("available", false)
                val text = if (response.optBoolean("ok")) {
                    if (available) (if (zh) "宿主 OCR 引擎已就绪" else "Host OCR engine available")
                    else (if (zh) "宿主 OCR 引擎未安装（可在 YPlugs 集成原生/MLKit 引擎后启用）" else "Host OCR engine not installed; integrate a native/MLKit engine in YPlugs to enable")
                } else (if (zh) "查询失败：" else "Query failed: ") + response.optString("status")
                ui.update { it.copy(hostStatus = text) }
                note(if (zh) "检查宿主 OCR 引擎" else "Checked host OCR engine")
                null
            }
        } catch (_: RuntimeException) { ui.update { it.copy(hostStatus = if (zh) "任务繁忙" else "Busy") } }
    }

    private fun chooseImageFromFolder(context: Context, zh: Boolean) {
        cancelOcrTree()
        try {
            synchronized(this) {
                pendingOcrTree = services?.requestTree { selection ->
                    cancelOcrTree()
                    val treeUri = selection.tree()
                    if (treeUri == null || !selection.readable()) {
                        ui.update { it.copy(hostStatus = if (zh) "未获得文件夹读取权限" else "Folder read access unavailable") }
                        return@requestTree
                    }
                    ui.update { it.copy(hostStatus = if (zh) "正在读取图片列表…" else "Reading images…") }
                    val scope = worker
                    if (scope == null) {
                        ui.update { it.copy(hostStatus = if (zh) "任务繁忙" else "Busy") }
                        return@requestTree
                    }
                    try {
                        scope.submit {
                            try {
                                val tree = services?.openTree(context, treeUri) ?: throw IOException("no tree")
                                val items = tree.list(tree.root()).filter { it.mime()?.startsWith("image/") == true }.take(64)
                                val names = items.map { it.name() }
                                val uris = items.map { it.uri() }
                                if (names.isEmpty()) {
                                    ui.update { it.copy(hostStatus = if (zh) "文件夹内没有图片" else "No images in folder") }
                                } else {
                                    ui.update { it.copy(hostStatus = "", imageLabels = names, imageUris = uris, imagePickerOpen = true) }
                                }
                            } catch (_: Exception) {
                                ui.update { it.copy(hostStatus = if (zh) "读取图片列表失败" else "Reading images failed") }
                            }
                            null
                        }
                    } catch (_: RuntimeException) { ui.update { it.copy(hostStatus = if (zh) "任务繁忙" else "Busy") } }
                }
            }
        } catch (_: RuntimeException) {
            ui.update { it.copy(hostStatus = if (zh) "请选择 YPlugs 已授权文件夹" else "Grant a folder in YPlugs first") }
        }
    }

    private fun openSettings(context: Context, capability: String, zh: Boolean) {
        if (pluginHost.openSystemSettings(context, capability)) return
        ui.update { it.copy(status = if (zh) "无法打开系统设置" else "Cannot open system settings") }
    }

    private fun previewText(text: String): String = if (text.length > 160) text.substring(0, 160) + "…" else text

    private class PreviewBadgeView(context: Context, alphaPercent: Int, colorHex: String, private val strokeDp: Int,
                                   private val cornerDp: Int, private val glowDp: Int, private val scrimAlpha: Int, private val trailDp: Int) : View(context) {
        private val density = resources.displayMetrics.density
        private val accent = runCatching { Color.parseColor(colorHex) }.getOrDefault(Color.parseColor("#FF2196F3"))

        init {
            alpha = alphaPercent.coerceIn(0, 100) / 100f
            contentDescription = "YFloat preview"
            if (glowDp > 0) setLayerType(LAYER_TYPE_SOFTWARE, null)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val stroke = strokeDp.coerceIn(1, 8) * density
            val corner = cornerDp.coerceIn(0, 32) * density
            val glow = glowDp.coerceIn(0, 16) * density
            val pad = stroke * 2f + glow
            val frame = RectF(pad, pad, width - pad, height - pad)
            val scrim = scrimAlpha.coerceIn(0, 100)
            if (scrim > 0) {
                paint.style = Paint.Style.FILL
                paint.color = Color.argb(scrim * 255 / 100, Color.red(accent), Color.green(accent), Color.blue(accent))
                canvas.drawRoundRect(frame, corner, corner, paint)
            }
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = stroke
            paint.color = accent
            if (glow > 0) paint.setShadowLayer(glow, 0f, 0f, accent)
            canvas.drawRoundRect(frame, corner, corner, paint)
            paint.clearShadowLayer()
            val trail = trailDp.coerceIn(0, 24) * density
            if (trail > 0) {
                paint.style = Paint.Style.FILL
                paint.color = Color.argb(140, Color.red(accent), Color.green(accent), Color.blue(accent))
                val step = trail / 3f
                for (i in 1..3) {
                    val r = maxOf(1f, step * (4 - i) / 4f)
                    canvas.drawCircle(width - pad - step * i, height - pad - step * i, r, paint)
                }
            }
            paint.style = Paint.Style.FILL
            paint.color = accent
            val radius = maxOf(2f, minOf(width, height) / 2f - pad)
            canvas.drawCircle(width / 2f, height / 2f, radius, paint)
            paint.color = Color.WHITE
            paint.textAlign = Paint.Align.CENTER
            paint.textSize = radius * 0.8f
            paint.typeface = Typeface.DEFAULT_BOLD
            val baseline = height / 2f - (paint.descent() + paint.ascent()) / 2f
            canvas.drawText("YF", width / 2f, baseline, paint)
        }
    }

    @Composable
    override fun YHostedContent(access: YHostedPluginAccess) {
        PluginContent(pluginHost)
    }

    override fun diagnosticSnapshot(): String = boundDiagnosticSnapshot(buildString {
        appendLine("YFloat diagnostic snapshot")
        val state = ui.value
        appendLine("status=" + state.status)
        appendLine("hostStatus=" + state.hostStatus)
        appendLine("overlayStatus=" + state.overlayStatus)
        appendLine("captureStatus=" + state.captureStatus)
        appendLine("ocrChars=" + lastOcrText.length)
        try {
            appendLine("config=" + JSONObject(config?.snapshot()?.values()?.snapshot() ?: emptyMap<String, Any>()).toString(2))
        } catch (_: Exception) { appendLine("config=(unavailable)") }
        appendLine("recentOperations:")
        synchronized(recent) { for (line in recent) appendLine(line) }
    })

    private val backupRuntimeKeys = setOf("secureCaptureUntil")

    override fun backupData(): String =
        PluginBackup.create("yfloat", config, excludeKeys = backupRuntimeKeys)

    override fun restoreData(backup: String): String = try {
        val payload = PluginBackup.payload(backup, "yfloat")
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
        val values = initial

        var tab by rememberSaveable { mutableIntStateOf(0) }
        var ocrPage by rememberSaveable { mutableIntStateOf(0) }
        var highLayer by rememberSaveable { mutableStateOf(values?.flag("highLayer", false) ?: false) }
        var edgeWake by rememberSaveable { mutableStateOf(values?.flag("edgeWake", false) ?: false) }
        var secureCapture by rememberSaveable { mutableStateOf(values?.flag("secureCapture", false) ?: false) }
        val backends = listOf("none", "mlkit", "ppocr")
        var backendIndex by rememberSaveable { mutableIntStateOf(maxOf(0, backends.indexOf(values?.text("ocrBackend", "none") ?: "none"))) }
        val modelKeys = models.map { it.key }
        var modelIndex by rememberSaveable { mutableIntStateOf(maxOf(0, modelKeys.indexOf(values?.text("ocrModel", "tiny") ?: "tiny"))) }
        var modelPickerOpen by remember { mutableStateOf(false) }
        val menuItemsValues = listOf(2, 4, 6, 8, 12, 16, 32)
        var menuItemsIndex by rememberSaveable { mutableIntStateOf(maxOf(0, menuItemsValues.indexOf(values?.integer("menuMainItems", 6) ?: 6))) }
        val sizeValues = listOf(36, 48, 64, 80)
        var sizeIndex by rememberSaveable { mutableIntStateOf(maxOf(0, sizeValues.indexOf(values?.integer("previewSizeDp", 48) ?: 48))) }
        val alphaValues = listOf(100, 80, 60, 40)
        var alphaIndex by rememberSaveable { mutableIntStateOf(maxOf(0, alphaValues.indexOf(values?.integer("previewAlpha", 100) ?: 100))) }
        val edgeValues = listOf(0, 1)
        var edgeIndex by rememberSaveable { mutableIntStateOf(maxOf(0, edgeValues.indexOf(values?.integer("previewEdge", 1) ?: 1))) }
        val yValues = listOf(1000, 2500, 4000, 5000, 7500, 9000)
        var yIndex by rememberSaveable { mutableIntStateOf(maxOf(0, yValues.indexOf(values?.integer("previewYBasis", 4000) ?: 4000))) }
        var swipeDistance by rememberSaveable { mutableStateOf(values?.text("gestureSwipeDistance", "80") ?: "80") }
        var gestureTap by rememberSaveable { mutableIntStateOf(maxOf(0, gestureActionValues.indexOf(values?.text("gestureTap", "none") ?: "none"))) }
        var gestureDoubleTap by rememberSaveable { mutableIntStateOf(maxOf(0, gestureActionValues.indexOf(values?.text("gestureDoubleTap", "none") ?: "none"))) }
        var gestureLongPress by rememberSaveable { mutableIntStateOf(maxOf(0, gestureActionValues.indexOf(values?.text("gestureLongPress", "none") ?: "none"))) }
        var gestureSwipeLeft by rememberSaveable { mutableIntStateOf(maxOf(0, gestureActionValues.indexOf(values?.text("gestureSwipeLeft", "none") ?: "none"))) }
        var gestureSwipeRight by rememberSaveable { mutableIntStateOf(maxOf(0, gestureActionValues.indexOf(values?.text("gestureSwipeRight", "none") ?: "none"))) }
        var gestureSwipeUp by rememberSaveable { mutableIntStateOf(maxOf(0, gestureActionValues.indexOf(values?.text("gestureSwipeUp", "none") ?: "none"))) }
        var gestureSwipeDown by rememberSaveable { mutableIntStateOf(maxOf(0, gestureActionValues.indexOf(values?.text("gestureSwipeDown", "none") ?: "none"))) }
        var gestureVibrate by rememberSaveable { mutableStateOf(values?.flag("gestureVibrate", false) ?: false) }
        var gestureFollowTrack by rememberSaveable { mutableStateOf(values?.flag("gestureFollowTrack", true) ?: true) }
        var gestureSnapEdge by rememberSaveable { mutableStateOf(values?.flag("gestureSnapEdge", true) ?: true) }
        var gestureDoubleEdge by rememberSaveable { mutableStateOf(values?.flag("gestureDoubleEdge", false) ?: false) }
        var gestureLockScreen by rememberSaveable { mutableStateOf(values?.flag("gestureLockScreen", false) ?: false) }
        var gestureIme by rememberSaveable { mutableStateOf(values?.flag("gestureIme", true) ?: true) }
        var gestureFastMove by rememberSaveable { mutableStateOf(values?.flag("gestureFastMove", false) ?: false) }
        var ocrShowText by rememberSaveable { mutableStateOf(values?.flag("ocrShowText", true) ?: true) }
        var ocrShowImage by rememberSaveable { mutableStateOf(values?.flag("ocrShowImage", true) ?: true) }
        var ocrCollapse by rememberSaveable { mutableStateOf(values?.flag("ocrCollapse", false) ?: false) }
        var circleColor by rememberSaveable { mutableStateOf(values?.text("circleBorderColor", "#FF2196F3") ?: "#FF2196F3") }
        var circleWidth by rememberSaveable { mutableStateOf(values?.text("circleBorderWidth", "2") ?: "2") }
        var circleEngineIndex by rememberSaveable { mutableIntStateOf(if (values?.text("circleEngine", "native") == "google") 1 else 0) }
        var circleGooglePackage by rememberSaveable { mutableStateOf(values?.text("circleGooglePackage", "com.google.android.googlequicksearchbox") ?: "com.google.android.googlequicksearchbox") }
        var selectionMinWidth by rememberSaveable { mutableStateOf(values?.text("selectionMinWidthDp", "24") ?: "24") }
        var selectionMinHeight by rememberSaveable { mutableStateOf(values?.text("selectionMinHeightDp", "24") ?: "24") }
        var selectionConfidence by rememberSaveable { mutableStateOf(values?.text("selectionConfidence", "0.5") ?: "0.5") }
        var selectionPadding by rememberSaveable { mutableStateOf(values?.text("selectionPaddingDp", "8") ?: "8") }
        var selCorner by rememberSaveable { mutableStateOf(values?.text("selectionCornerDp", "8") ?: "8") }
        var selStroke by rememberSaveable { mutableStateOf(values?.text("selectionStrokeDp", "2") ?: "2") }
        var selGlow by rememberSaveable { mutableStateOf(values?.text("selectionGlowDp", "0") ?: "0") }
        var selScrim by rememberSaveable { mutableStateOf(values?.text("selectionScrimAlpha", "35") ?: "35") }
        var selTrail by rememberSaveable { mutableStateOf(values?.text("selectionTrailDp", "6") ?: "6") }
        var imageMinWidth by rememberSaveable { mutableStateOf(values?.text("imageMinWidthDp", "32") ?: "32") }
        var imageMinHeight by rememberSaveable { mutableStateOf(values?.text("imageMinHeightDp", "32") ?: "32") }
        var imageConfidence by rememberSaveable { mutableStateOf(values?.text("imageConfidence", "0.6") ?: "0.6") }
        var imagePadding by rememberSaveable { mutableStateOf(values?.text("imagePaddingDp", "6") ?: "6") }
        var edgeWakeThreshold by rememberSaveable { mutableStateOf(values?.text("edgeWakeThresholdDp", "24") ?: "24") }
        var textHandleDp by rememberSaveable { mutableStateOf(values?.text("textHandleDp", "7") ?: "7") }
        var cropPaddingDp by rememberSaveable { mutableStateOf(values?.text("cropPaddingDp", "4") ?: "4") }
        var editCirclePackageOpen by remember { mutableStateOf(false) }
        var editSelectionOpen by remember { mutableStateOf(false) }
        var editAppearanceOpen by remember { mutableStateOf(false) }
        var editImageSelectionOpen by remember { mutableStateOf(false) }
        var editAdvancedSelectionOpen by remember { mutableStateOf(false) }
        var editSwipeOpen by remember { mutableStateOf(false) }
        var editColorOpen by remember { mutableStateOf(false) }
        var colorPickerOpen by remember { mutableStateOf(false) }
        var editWidthOpen by remember { mutableStateOf(false) }
        var restoreDefaultsConfirm by remember { mutableStateOf(false) }
        var settingsPage by rememberSaveable { mutableIntStateOf(0) }

        fun tr(en: String, cn: String) = if (zh) cn else en

        LaunchedEffect(zh) {
            refreshResults(zh)
            loadCustomActions()
            refreshPermissions(zh)
        }
        DisposableEffect(Unit) {
            onDispose {
                hidePreview()
                cancelOcrTree()
                cancelExport()
            }
        }

        val gestureLabels = if (zh)
            listOf("无动作", "返回", "主页", "最近任务", "通知栏", "快捷设置", "电源菜单", "截图", "OCR", "锁屏", "Google 圈选（MiCTS）", "Atlas 面板", "切换 NeXtep 工作区")
        else listOf("None", "Back", "Home", "Recents", "Notifications", "Quick settings", "Power menu", "Screenshot", "OCR", "Lock screen", "Google Circle (MiCTS)", "Atlas panel", "Toggle NeXtep workspace")
        val backendLabels = if (zh) listOf("未启用", "ML Kit", "PaddleOCR") else listOf("None", "ML Kit", "PaddleOCR")
        val modelLabels = models.map { s ->
            s.title + " · " + (if (zh) "检测 " else "det ") + (s.detMin / 1000000) + "–" + (s.detMax / 1000000) + " MB"
        }
        val selectedModel = model(modelKeys.getOrElse(modelIndex) { "tiny" })
        val modelInfo = selectedModel.title + "\n" +
            (if (zh) "检测模型：" else "Detection: ") + selectedModel.det + " (" + selectedModel.detMin / 1000000 + "–" + selectedModel.detMax / 1000000 + " MB)\n" +
            (if (zh) "识别模型：" else "Recognition: ") + selectedModel.rec + " (" + selectedModel.recMin / 1000000 + "–" + selectedModel.recMax / 1000000 + " MB)\n" +
            (if (zh) "来源：huggingface.co/PaddlePaddle" else "Source: huggingface.co/PaddlePaddle")
        val navItems = listOf(
            YHostedNavItem("0", tr("Overview", "概览"), "home"),
            YHostedNavItem("1", tr("Overlay", "悬浮窗"), "window"),
            YHostedNavItem("2", tr("Selection & OCR", "选区与 OCR"), "search"),
            YHostedNavItem("3", tr("Actions", "动作"), "tune"),
            YHostedNavItem("4", tr("Logs & host", "日志与宿主"), "archive"),
            YHostedNavItem("5", tr("Settings", "设置"), "save"),
        )
        val perms = services?.permissions()
        val modelJson = JSONObject()
            .put("key", selectedModel.key)
            .put("title", selectedModel.title)
            .put("detection", selectedModel.det)
            .put("recognition", selectedModel.rec)
            .put("detMinMb", selectedModel.detMin / 1000000)
            .put("detMaxMb", selectedModel.detMax / 1000000)
            .put("recMinMb", selectedModel.recMin / 1000000)
            .put("recMaxMb", selectedModel.recMax / 1000000)
            .put("source", "huggingface.co/PaddlePaddle")
            .toString(2)

        val saveAllConfig: () -> Unit = {
                            val distance = swipeDistance.trim().toIntOrNull() ?: 80
                            val borderColor = circleColor.trim()
                            val borderWidth = circleWidth.trim().toIntOrNull() ?: -1
                            if (!Regex("#[0-9A-Fa-f]{8}").matches(borderColor) || borderWidth < 1 || borderWidth > 8) {
                                ui.update { it.copy(status = tr("Color must be #AARRGGBB and width 1-8", "颜色需为 #AARRGGBB，宽度 1–8")) }
                            } else if (distance < 20 || distance > 300) {
                                ui.update { it.copy(status = tr("Swipe distance must be 20-300 dp", "滑动距离需在 20–300 dp")) }
                            } else {
                                val changes = LinkedHashMap<String, Any>()
                                changes["highLayer"] = highLayer
                                changes["edgeWake"] = edgeWake
                                changes["secureCapture"] = secureCapture
                                changes["ocrBackend"] = backends[backendIndex]
                                changes["ocrModel"] = modelKeys[modelIndex]
                                changes["menuMainItems"] = menuItemsValues[menuItemsIndex]
                                changes["previewSizeDp"] = sizeValues[sizeIndex]
                                changes["previewAlpha"] = alphaValues[alphaIndex]
                                changes["previewEdge"] = edgeValues[edgeIndex]
                                changes["previewYBasis"] = yValues[yIndex]
                                changes["gestureSwipeDistance"] = distance.toString()
                                changes["gestureTap"] = gestureActionValues[gestureTap]
                                changes["gestureDoubleTap"] = gestureActionValues[gestureDoubleTap]
                                changes["gestureLongPress"] = gestureActionValues[gestureLongPress]
                                changes["gestureSwipeLeft"] = gestureActionValues[gestureSwipeLeft]
                                changes["gestureSwipeRight"] = gestureActionValues[gestureSwipeRight]
                                changes["gestureSwipeUp"] = gestureActionValues[gestureSwipeUp]
                                changes["gestureSwipeDown"] = gestureActionValues[gestureSwipeDown]
                                changes["gestureVibrate"] = gestureVibrate
                                changes["gestureFollowTrack"] = gestureFollowTrack
                                changes["gestureSnapEdge"] = gestureSnapEdge
                                changes["gestureDoubleEdge"] = gestureDoubleEdge
                                changes["gestureLockScreen"] = gestureLockScreen
                                changes["gestureIme"] = gestureIme
                                changes["gestureFastMove"] = gestureFastMove
                                changes["circleEngine"] = if (circleEngineIndex == 1) "google" else "native"
                                changes["circleGooglePackage"] = circleGooglePackage.trim()
                                changes["selectionMinWidthDp"] = selectionMinWidth
                                changes["selectionMinHeightDp"] = selectionMinHeight
                                changes["selectionConfidence"] = selectionConfidence
                                changes["selectionPaddingDp"] = selectionPadding
                                changes["selectionCornerDp"] = selCorner
                                changes["selectionStrokeDp"] = selStroke
                                changes["selectionGlowDp"] = selGlow
                                changes["selectionScrimAlpha"] = selScrim
                                changes["selectionTrailDp"] = selTrail
                                changes["imageMinWidthDp"] = imageMinWidth
                                changes["imageMinHeightDp"] = imageMinHeight
                                changes["imageConfidence"] = imageConfidence
                                changes["imagePaddingDp"] = imagePadding
                                changes["edgeWakeThresholdDp"] = edgeWakeThreshold
                                changes["textHandleDp"] = textHandleDp
                                changes["cropPaddingDp"] = cropPaddingDp
                                changes["ocrShowText"] = ocrShowText
                                changes["ocrShowImage"] = ocrShowImage
                                changes["ocrCollapse"] = ocrCollapse
                                changes["circleBorderColor"] = borderColor.uppercase(Locale.ROOT)
                                changes["circleBorderWidth"] = borderWidth.toString()
                                saveSettings(zh, changes)
                            }
        }

        YHostedNavigationShell(navItems, tab.toString(), onSelect = { tab = it.id.toInt() }) {
            when (tab) {
                0 -> YPage {
                    val overlayGranted = perms?.overlay() == true
                    val accessibilityGranted = perms?.accessibility() == true
                    val accessibilityConnected = perms?.accessibilityConnected() == true
                    val backendLabel = backendLabels.getOrElse(backendIndex) { backendLabels[0] }
                    val modelKey = modelKeys.getOrElse(modelIndex) { "tiny" }
                    val previewShown = state.overlayStatus.contains("shown", true) || state.overlayStatus.contains("已显示")
                    val overall = when {
                        !overlayGranted && !accessibilityGranted -> PluginStatusState.NEEDS_SETUP
                        !overlayGranted || !accessibilityGranted -> PluginStatusState.PARTIAL
                        else -> PluginStatusState.READY
                    }
                    val summary = when (overall) {
                        PluginStatusState.NEEDS_SETUP -> tr("Overlay and accessibility need setup", "悬浮窗与无障碍尚未配置")
                        PluginStatusState.PARTIAL -> tr("Part of the runtime capabilities is available", "部分运行能力可用")
                        else -> tr("Overlay, accessibility and OCR are ready", "悬浮窗、无障碍与 OCR 已就绪")
                    }
                    PluginStatusOverview(
                        model = PluginStatusModel(
                            title = tr("Runtime status", "运行状态"),
                            summary = summary,
                            state = overall,
                            stateDetail = tr(
                                "$backendLabel · model $modelKey · ${state.history.size} OCR record(s)",
                                "$backendLabel · 模型 $modelKey · OCR 历史 ${state.history.size} 条"
                            ),
                            features = listOf(
                                PluginFeatureStatus(
                                    "overlay",
                                    tr("Overlay preview", "悬浮窗预览"),
                                    when {
                                        !overlayGranted -> PluginStatusState.NEEDS_SETUP
                                        previewShown -> PluginStatusState.VERIFIED
                                        else -> PluginStatusState.READY
                                    },
                                    when {
                                        !overlayGranted -> tr("Overlay capability is not granted", "尚未授予悬浮窗能力")
                                        previewShown -> state.overlayStatus
                                        else -> tr("Granted; preview has not been opened yet", "已授权，尚未打开测试预览")
                                    }
                                ),
                                PluginFeatureStatus(
                                    "accessibility",
                                    tr("Accessibility selection & capture", "无障碍选区与截图"),
                                    when {
                                        !accessibilityGranted -> PluginStatusState.NEEDS_SETUP
                                        accessibilityConnected -> PluginStatusState.READY
                                        else -> PluginStatusState.PARTIAL
                                    },
                                    when {
                                        !accessibilityGranted -> tr("Accessibility capability is not granted", "尚未授予无障碍能力")
                                        accessibilityConnected -> tr("Accessibility service is connected", "无障碍服务已连接")
                                        else -> tr("Granted; service is not connected yet", "已授权，服务尚未连接")
                                    }
                                ),
                                PluginFeatureStatus(
                                    "ocr",
                                    tr("OCR backend", "OCR 后端"),
                                    if (backendIndex == 0) PluginStatusState.OFF else PluginStatusState.READY,
                                    if (backendIndex == 0) tr("OCR backend is disabled", "OCR 后端未启用") else tr("$backendLabel · $modelKey", "$backendLabel · $modelKey")
                                ),
                                PluginFeatureStatus(
                                    "history",
                                    tr("OCR history", "OCR 历史"),
                                    if (state.history.isEmpty()) PluginStatusState.LOCAL else PluginStatusState.VERIFIED,
                                    if (state.history.isEmpty()) tr("No local OCR result yet", "暂无本地 OCR 结果") else tr("${state.history.size} local result(s)", "${state.history.size} 条本地记录")
                                )
                            ),
                            groups = listOf(
                                PluginStatusGroup(
                                    "capabilities",
                                    tr("Runtime capabilities", "运行能力"),
                                    "$backendLabel · $modelKey",
                                    listOf(
                                        PluginStatusRow(
                                            tr("Overlay", "悬浮窗"),
                                            if (overlayGranted) tr("Granted", "已授权") else tr("Not granted", "未授权"),
                                            state.overlayStatus.ifBlank { tr("Preview has not been opened", "尚未打开测试预览") },
                                            if (overlayGranted) YHostedTone.SUCCESS else YHostedTone.WARNING
                                        ),
                                        PluginStatusRow(
                                            tr("Accessibility", "无障碍"),
                                            if (accessibilityGranted) tr("Granted", "已授权") else tr("Not granted", "未授权"),
                                            if (accessibilityGranted && accessibilityConnected) tr("Service connected", "服务已连接") else if (accessibilityGranted) tr("Service not connected", "服务未连接") else "",
                                            if (accessibilityGranted && accessibilityConnected) YHostedTone.SUCCESS else YHostedTone.WARNING
                                        ),
                                        PluginStatusRow(
                                            tr("OCR backend", "OCR 后端"),
                                            backendLabel,
                                            tr("Model $modelKey", "模型 $modelKey"),
                                            if (backendIndex == 0) YHostedTone.NEUTRAL else YHostedTone.ACCENT
                                        ),
                                        PluginStatusRow(
                                            tr("OCR history", "OCR 历史"),
                                            state.history.size.toString(),
                                            state.resultSummary.ifBlank { tr("No OCR result yet", "尚无 OCR 结果") },
                                            if (state.history.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.INFO
                                        )
                                    )
                                ),
                                PluginStatusGroup(
                                    "runtime",
                                    tr("Plugin runtime", "插件运行状态"),
                                    state.status.ifBlank { tr("Idle", "空闲") },
                                    listOf(
                                        PluginStatusRow(
                                            tr("Recent status", "最近状态"),
                                            state.status.ifBlank { "—" },
                                            tr("Latest operation result", "最近一次操作结果"),
                                            if (state.status.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO
                                        ),
                                        PluginStatusRow(
                                            tr("Capture status", "截图状态"),
                                            state.captureStatus.ifBlank { "—" },
                                            tr("Accessibility capture", "无障碍截图"),
                                            if (state.captureStatus.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO
                                        ),
                                        PluginStatusRow(
                                            tr("Secure capture lease", "安全截图许可"),
                                            state.leaseStatus.ifBlank { tr("Not armed", "未开启") },
                                            tr("FLAG_SECURE capture policy", "FLAG_SECURE 截图策略"),
                                            if (state.leaseStatus.isBlank()) YHostedTone.NEUTRAL else YHostedTone.WARNING
                                        ),
                                        PluginStatusRow(
                                            tr("Host OCR", "宿主 OCR"),
                                            if (state.hostStatus.isBlank()) tr("On demand", "按需调用") else state.hostStatus,
                                            tr("Host capability", "宿主能力"),
                                            YHostedTone.NEUTRAL
                                        )
                                    )
                                )
                            ),
                            metrics = listOf(
                                PluginStatusMetric(tr("OCR backend", "OCR 后端"), backendLabel, tr("Model $modelKey", "模型 $modelKey"), if (backendIndex == 0) YHostedTone.NEUTRAL else YHostedTone.ACCENT),
                                PluginStatusMetric(tr("OCR history", "OCR 历史"), state.history.size.toString(), state.resultSummary.lineSequence().take(1).joinToString("").take(60).ifBlank { tr("No OCR result yet", "尚无 OCR 结果") }, if (state.history.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                PluginStatusMetric(tr("Circle engine", "圈选引擎"), if (circleEngineIndex == 1) "Google" else "Native", circleGooglePackage, YHostedTone.ACCENT),
                                PluginStatusMetric(tr("Custom actions", "自定义动作"), state.customActions.size.toString(), tr("Text menu extensions", "文本菜单扩展"), if (state.customActions.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                PluginStatusMetric(tr("Overlay button", "悬浮按钮"), "${sizeValues.getOrElse(sizeIndex) { 48 }} dp", tr("Opacity ${alphaValues.getOrElse(alphaIndex) { 100 }}%", "不透明度 ${alphaValues.getOrElse(alphaIndex) { 100 }}%"), YHostedTone.INFO),
                                PluginStatusMetric(tr("Operation logs", "操作记录"), state.log.size.toString(), tr("Recent plugin operations", "最近插件操作"), if (state.log.isEmpty()) YHostedTone.NEUTRAL else YHostedTone.INFO),
                                PluginStatusMetric(tr("Selection thresholds", "选区阈值"), "${selectionMinWidth}×${selectionMinHeight} dp", tr("Image ${imageMinWidth}×${imageMinHeight} dp", "图片 ${imageMinWidth}×${imageMinHeight} dp"), YHostedTone.NEUTRAL),
                                PluginStatusMetric(tr("Host output", "宿主输出"), if (state.hostStatus.isBlank()) "—" else tr("Available", "有输出"), tr("Scope / host OCR", "作用域 / 宿主 OCR"), if (state.hostStatus.isBlank()) YHostedTone.NEUTRAL else YHostedTone.INFO)
                            ),
                        ),
                        zh = zh,
                        pluginId = "yfloat",
                        onRefresh = { refreshPermissions(zh); refreshResults(zh) }
                    )
                }
                1 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(tr("Overlay policy", "悬浮窗策略")) {
                        YHostedSwitchRow(tr("Prefer high-layer overlay (Accessibility)", "优先高层级悬浮窗 (Accessibility)"), highLayer, { highLayer = it })
                        YHostedSwitchRow(tr("Edge wake strips", "侧边唤醒条"), edgeWake, { edgeWake = it })
                        YHostedSwitchRow(tr("Enable FLAG_SECURE capture policy entry", "启用 FLAG_SECURE 截图策略入口"), secureCapture, { secureCapture = it })
                    }
                    YSection(tr("Preview & actions", "预览与操作")) {
                        YHostedEvidenceView(
                            listOf(
                                YHostedEvidenceItem(tr("Overlay preview", "悬浮窗预览"), state.overlayStatus.ifBlank { tr("Preview not shown", "尚未打开测试预览") }, tr("Preview", "预览状态"), if (state.overlayStatus.isNotBlank()) YHostedTone.INFO else YHostedTone.NEUTRAL),
                                YHostedEvidenceItem(tr("Secure capture lease", "安全截图许可"), state.leaseStatus.ifBlank { tr("Secure capture lease not armed", "安全截图许可未开启") }, tr("Capture policy", "截图策略"), if (state.leaseStatus.isNotBlank()) YHostedTone.WARNING else YHostedTone.NEUTRAL)
                            )
                        )
                        YHostedActionRow(tr("Toggle overlay test preview", "切换悬浮窗测试预览"), icon = "play", onClick = {
                            if (!host.granted("overlay")) {
                                ui.update { it.copy(status = tr("Grant overlay capability on the Permissions tab first", "请先在“权限”页授权 overlay 能力")) }
                            } else {
                                togglePreview(context, sizeValues[sizeIndex], alphaValues[alphaIndex], edgeValues[edgeIndex], yValues[yIndex], zh)
                            }
                        })
                        YHostedActionRow(tr("Arm 30-second secure capture lease", "开启 30 秒安全截图许可"), icon = "play", onClick = { armSecureLease(zh) })
                    }
                    YSummary(tr("Default overlay appearance, selection/OCR engine options and saving are configured in Settings.", "默认悬浮窗外观、选区/OCR 引擎选项与保存操作已在“设置”页配置。"))
                }
                2 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YHostedSegmented(
                        labels = listOf(tr("Engine overview", "引擎概览"), tr("OCR results", "OCR 结果"), tr("Capture & host", "捕获与宿主")),
                        selected = ocrPage,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        onSelect = { ocrPage = it }
                    )
                    if (ocrPage == 0) {
                    YSection(tr("Selection & Circle engine", "选区检测与圈选引擎")) {
                        YSummary(if (zh)
                            "圈选引擎、选区阈值与外观、OCR 后端/模型、文本菜单项与显示外观均在“设置”页配置。Google 圈选通过 Root 或直接启动 MiCTS（com.parallelc.micts）触发 Circle to Search，不可用时回退打开 Google 目标应用。"
                        else "Circle engine, selection thresholds and appearance, OCR backend/model, text menu options and display appearance are configured in Settings. Google Circle launches MiCTS (com.parallelc.micts) via root or direct launch, falling back to the configured Google app.")
                        YHostedActionRow(tr("Open settings", "打开设置"), icon = "tune", onClick = { tab = 5 })
                    }
                    } else if (ocrPage == 1) {
                    YSection(tr("OCR results & history", "OCR 结果与历史")) {
                        YSummary(state.resultSummary.ifBlank { tr("No OCR result yet", "尚无 OCR 结果") })
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "ocr", tr("Result actions", "结果操作"), tr("Edit, copy or export the latest result", "编辑、复制或导出最近结果"),
                                    listOf(
                                        YHostedListItem(tr("Edit latest OCR text", "编辑最近 OCR 文本"), tr("Modify and save OCR text", "修改并保存识别结果"), icon = "edit"),
                                        YHostedListItem(tr("Copy latest OCR text", "复制最近 OCR 文本"), tr("Copy to clipboard", "复制到剪贴板"), icon = "copy"),
                                        YHostedListItem(tr("Export latest OCR text as TXT", "导出最近 OCR 文本为 TXT"), tr("Save to granted folder", "保存到授权文件夹"), icon = "download")
                                    )
                                )
                            ),
                            onItemClick = { _, index ->
                                when (index) {
                                    0 -> ui.update { it.copy(editOcrOpen = true) }
                                    1 -> {
                                        if (lastOcrText.isEmpty()) ui.update { it.copy(status = tr("No OCR result yet", "尚无 OCR 结果")) }
                                        else {
                                            copyToClipboard(lastOcrText)
                                            ui.update { it.copy(status = tr("Latest OCR text copied", "已复制最近 OCR 文本")) }
                                        }
                                    }
                                    2 -> {
                                        if (lastOcrText.isEmpty()) ui.update { it.copy(status = tr("No OCR result yet", "尚无 OCR 结果")) }
                                        else exportText(context, lastOcrText, zh)
                                    }
                                }
                            }
                        )
                        if (state.history.isNotEmpty()) {
                            YSummary(tr("History entries", "历史记录"))
                            YHostedAccordion(
                                sections = listOf(
                                    YHostedAccordionSection(
                                        "history", tr("OCR history", "OCR 历史"), tr("Tap an entry to copy or export", "点击条目执行复制或导出"),
                                        state.history.mapIndexed { index, entry -> YHostedListItem(entry.label, previewText(entry.text), icon = "file") },
                                        expanded = true
                                    )
                                ),
                                onItemClick = { _, item ->
                                    val index = state.history.indexOfFirst { it.label == item.title }
                                    if (index >= 0) ui.update { it.copy(historyActionIndex = index) }
                                }
                            )
                        }
                    }
                    } else {
                    YSection(tr("YPlugs host OCR engine", "YPlugs 宿主 OCR 引擎")) {
                        YHostedEvidenceView(
                            listOf(
                                YHostedEvidenceItem(tr("Host OCR engine", "宿主 OCR 引擎"), state.hostStatus.ifBlank { tr("OCR engine is provided by the YPlugs host", "OCR 识别引擎由 YPlugs 宿主提供") }, tr("Host capability", "宿主能力"), if (state.hostStatus.isNotBlank()) YHostedTone.INFO else YHostedTone.NEUTRAL),
                                YHostedEvidenceItem(tr("Accessibility capture", "无障碍截图"), state.captureStatus.ifBlank { tr("No capture yet", "尚未截图") }, tr("Screen capture", "屏幕捕获"), if (state.captureStatus.isNotBlank()) YHostedTone.INFO else YHostedTone.NEUTRAL)
                            )
                        )
                        YHostedActionRow(tr("Check host OCR engine", "检查宿主 OCR 引擎"), icon = "search", onClick = { checkHostOcrEngine(zh) })
                        YHostedActionRow(tr("Capture screen & OCR (Accessibility)", "无障碍截图并 OCR 取词"), icon = "play", tone = YHostedTone.SUCCESS, onClick = { captureAndRecognize(zh) })
                        YHostedActionRow(tr("Recognize image from granted folder", "扫描授权文件夹图片并 OCR 取词"), icon = "search", onClick = { chooseImageFromFolder(context, zh) })
                    }
                    }
                    YSummary(tr("Display appearance and saving are configured in Settings.", "显示外观与保存操作已在“设置”页配置。"))
                }
                3 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSummary(tr("Gesture mappings, gesture behavior and saving are configured in Settings.", "手势映射、手势行为与保存操作已在“设置”页配置。"))
                    YSection(tr("Custom text menu actions", "自定义文本菜单动作")) {
                        YSummary(tr(
                            "Add actions executable from OCR results or the floating text menu: launch app, open URL, search, dial, SMS, email, map, translate, send text or view text.",
                            "添加常用动作后，可在 OCR 结果或悬浮文本菜单中执行：启动应用、打开网址、搜索、拨号、短信、邮件、地图、翻译、发送文本或查看文本。"
                        ))
                        if (state.customActions.isEmpty()) YHostedEmptyState(title = tr("No custom actions", "暂无自定义动作"), summary = tr("Add one below", "点击下方按钮添加"))
                        else YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "custom", tr("Custom actions", "自定义动作"), tr("Tap to run or delete", "点击执行或删除"),
                                    state.customActions.map { item ->
                                        YHostedListItem(item.optString("label", item.optString("type")), item.optString("type") + " · " + item.optString("value"), icon = "play")
                                    }
                                )
                            ),
                            onItemClick = { _, index -> ui.update { it.copy(customActionIndex = index) } }
                        )
                        YHostedActionRow(tr("Add custom action", "添加自定义动作"), icon = "add", onClick = { ui.update { it.copy(addActionOpen = true) } })
                    }
                }
                4 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YSection(tr("LSPosed scope & hot reload", "LSPosed 作用域与热重载")) {
                        YSummary(tr("Request or check scope for system_server / Google Circle package", "请求或查询 system_server / Google 圈选包的作用域"))
                        YHostedSectionedList(
                            sections = listOf(
                                YHostedAccordionSection(
                                    "scope", tr("Scope operations", "作用域操作"), tr("Status, request, reload and remove", "查询、请求、热重载与移除"),
                                    listOf(
                                        YHostedListItem(tr("Check scope status", "查询作用域状态"), icon = "search"),
                                        YHostedListItem(tr("Request scope for configured targets", "为已配置目标请求作用域"), icon = "add"),
                                        YHostedListItem(tr("Hot reload first target", "热重载首个目标"), icon = "refresh"),
                                        YHostedListItem(tr("Remove scope for configured targets", "移除已配置目标作用域"), icon = "close")
                                    )
                                )
                            ),
                            onItemClick = { _, index ->
                                when (index) {
                                    0 -> scopeCall("status", zh)
                                    1 -> scopeCall("request", zh)
                                    2 -> scopeCall("reload", zh)
                                    3 -> scopeCall("remove", zh)
                                }
                            }
                        )
                    }

                }
                5 -> YPage {
                    if (state.status.isNotBlank()) YHostedBanner(text = state.status, tone = YHostedTone.INFO)
                    YHostedSegmented(
                        labels = listOf(tr("Appearance", "外观"), tr("Selection & OCR", "选区与 OCR"), tr("Gesture", "手势"), tr("Save & data", "保存与数据")),
                        selected = settingsPage,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        onSelect = { settingsPage = it }
                    )
                    when (settingsPage) {
                        0 -> YSection(tr("Default overlay appearance", "默认悬浮窗外观")) {
                            YHostedChoiceRow(tr("Button size", "按钮尺寸"), sizeValues.map { "$it dp" }, sizeIndex, { sizeIndex = it })
                            YHostedChoiceRow(tr("Opacity", "不透明度"), alphaValues.map { "$it%" }, alphaIndex, { alphaIndex = it })
                            YHostedChoiceRow(tr("Docked edge", "停靠边缘"), if (zh) listOf("屏幕左侧", "屏幕右侧") else listOf("Left edge", "Right edge"), edgeIndex, { edgeIndex = it })
                            YHostedChoiceRow(tr("Vertical position", "垂直位置"), listOf("10%", "25%", "40%", "50%", "75%", "90%"), yIndex, { yIndex = it })
                            YHostedSliderRow(
                                title = tr("Swipe trigger distance", "滑动触发距离"),
                                value = (swipeDistance.toIntOrNull() ?: 80).coerceIn(20, 300),
                                range = 20..300,
                                step = 10,
                                unit = " dp",
                                onValueChange = { swipeDistance = it.toString() },
                                summary = tr("20–300 dp", "20-300 dp")
                            )
                        }
                        1 -> {
                            YSection(tr("Selection & Circle defaults", "选区与圈选默认值")) {
                                YHostedChoiceRow(tr("Circle engine", "圈选引擎"), if (zh) listOf("YFloat Native Circle V3", "Google Circle to Search (LSPosed)") else listOf("YFloat Native Circle V3", "Google Circle to Search (LSPosed)"), circleEngineIndex, { circleEngineIndex = it })
                                YHostedActionRow(tr("Google target package", "Google 目标包名"), icon = "apps", summary = circleGooglePackage, onClick = { editCirclePackageOpen = true })
                                YHostedActionRow(tr("Text selection thresholds", "文本选区阈值"), icon = "tune", summary = "${selectionMinWidth}×${selectionMinHeight} dp · conf $selectionConfidence · pad ${selectionPadding}dp", onClick = { editSelectionOpen = true })
                                YHostedActionRow(tr("Image selection thresholds", "图片选区阈值"), icon = "tune", summary = "${imageMinWidth}×${imageMinHeight} dp · conf $imageConfidence · pad ${imagePadding}dp", onClick = { editImageSelectionOpen = true })
                                YHostedActionRow(tr("Selection appearance", "选区外观"), icon = "edit", summary = "corner ${selCorner}dp · stroke ${selStroke}dp · glow ${selGlow}dp · scrim ${selScrim}% · trail ${selTrail}dp", onClick = { editAppearanceOpen = true })
                                YHostedActionRow(tr("Handles, edge wake & crop", "手柄、边缘唤醒与裁剪"), icon = "tune", summary = "handle ${textHandleDp}dp · edge ${edgeWakeThreshold}dp · crop ${cropPaddingDp}dp", onClick = { editAdvancedSelectionOpen = true })
                            }
                            YSection(tr("OCR engine defaults", "OCR 引擎默认值")) {
                                YHostedChoiceRow(tr("OCR backend", "OCR 后端"), backendLabels, backendIndex, { backendIndex = it })
                                YHostedActionRow(tr("PP-OCR model", "PP-OCR 模型规格"), icon = "tune", summary = modelLabels.getOrElse(modelIndex) { modelLabels[0] }, onClick = { modelPickerOpen = true })
                                YHostedJsonTreeView(modelJson)
                                YHostedChoiceRow(tr("Text menu main items", "悬浮文本菜单主项"), menuItemsValues.map { it.toString() }, menuItemsIndex, { menuItemsIndex = it })
                            }
                            YSection(tr("Display & OCR appearance", "显示与 OCR 外观")) {
                                YHostedSwitchRow(tr("Show recognized text", "显示识别文本"), ocrShowText, { ocrShowText = it })
                                YHostedSwitchRow(tr("Show selection image", "显示选区图片"), ocrShowImage, { ocrShowImage = it })
                                YHostedSwitchRow(tr("Collapse results by default", "默认折叠结果"), ocrCollapse, { ocrCollapse = it })
                                YHostedActionRow(tr("Circle border color #AARRGGBB", "圈选边框颜色 #AARRGGBB"), icon = "edit", value = circleColor, onClick = { editColorOpen = true })
                                YHostedActionRow(tr("Pick circle border color preset", "选择圈选边框颜色预设"), icon = "tune", summary = tr("Choose from the shared color palette; custom #AARRGGBB remains available above", "从共享调色板选择颜色；自定义 #AARRGGBB 仍可在上方编辑"), onClick = { colorPickerOpen = true })
                                YHostedActionRow(tr("Circle border width 1-8 dp", "圈选边框宽度 1–8 dp"), icon = "edit", value = circleWidth, onClick = { editWidthOpen = true })
                            }
                        }
                        2 -> YSection(tr("Gesture defaults", "手势默认值")) {
                            YHostedChoiceRow(tr("Tap", "单击"), gestureLabels, gestureTap, { gestureTap = it })
                            YHostedChoiceRow(tr("Double tap", "双击"), gestureLabels, gestureDoubleTap, { gestureDoubleTap = it })
                            YHostedChoiceRow(tr("Long press", "长按"), gestureLabels, gestureLongPress, { gestureLongPress = it })
                            YHostedChoiceRow(tr("Swipe left", "左滑"), gestureLabels, gestureSwipeLeft, { gestureSwipeLeft = it })
                            YHostedChoiceRow(tr("Swipe right", "右滑"), gestureLabels, gestureSwipeRight, { gestureSwipeRight = it })
                            YHostedChoiceRow(tr("Swipe up", "上滑"), gestureLabels, gestureSwipeUp, { gestureSwipeUp = it })
                            YHostedChoiceRow(tr("Swipe down", "下滑"), gestureLabels, gestureSwipeDown, { gestureSwipeDown = it })
                            YHostedSwitchRow(tr("Gesture vibration", "手势振动反馈"), gestureVibrate, { gestureVibrate = it })
                            YHostedSwitchRow(tr("Follow finger tracking", "跟随手指拖动"), gestureFollowTrack, { gestureFollowTrack = it })
                            YHostedSwitchRow(tr("Snap to edge", "松手吸附边缘"), gestureSnapEdge, { gestureSnapEdge = it })
                            YHostedSwitchRow(tr("Both edge strips", "双侧边缘条"), gestureDoubleEdge, { gestureDoubleEdge = it })
                            YHostedSwitchRow(tr("Hide on lock screen", "锁屏时隐藏"), gestureLockScreen, { gestureLockScreen = it })
                            YHostedSwitchRow(tr("Avoid keyboard (IME)", "输入法弹出时避让"), gestureIme, { gestureIme = it })
                            YHostedSwitchRow(tr("Fast move mode", "快速移动模式"), gestureFastMove, { gestureFastMove = it })
                        }
                        else -> {
                            YSection(tr("Save & reset", "保存与重置")) {
                                YSummary(tr("Save overlay, selection, OCR and gesture settings together; static defaults are stored here, while overlay policy switches remain on the Overlay tab.", "统一保存悬浮窗、选区、OCR 与手势设置；静态默认值在此保存，悬浮窗策略开关保留在“悬浮窗”页。"))
                                YHostedActionRow(tr("Save all YFloat settings", "保存全部 YFloat 配置"), icon = "save", tone = YHostedTone.SUCCESS, onClick = saveAllConfig)
                                YHostedActionRow(tr("Restore default settings", "恢复默认设置"), icon = "restore", tone = YHostedTone.WARNING, onClick = { restoreDefaultsConfirm = true })
                                YHostedActionRow(tr("LSPosed scope maintenance", "LSPosed 作用域维护"), icon = "layers", summary = tr("Open scope operations in Logs & host", "在“日志与宿主”页执行作用域操作"), onClick = { tab = 4 })
                            }
                            YSection(tr("Data & maintenance", "数据与维护")) {
                                YSummary(tr("Clear local OCR history; exported OCR text and custom actions remain separate.", "清空本地 OCR 历史；导出的文本与自定义动作不受影响。"))
                                YHostedActionRow(tr("Clear OCR history", "清空 OCR 历史"), icon = "close", tone = YHostedTone.DANGER, onClick = { ui.update { it.copy(clearHistoryConfirm = true) } })
                            }
                        }
                    }
                }
                else -> Unit

            }
        }

        if (modelPickerOpen) {
            YHostedChoiceDialog(
                title = tr("PP-OCR model", "PP-OCR 模型规格"),
                labels = modelLabels,
                selected = modelIndex,
                onSelect = { index -> modelPickerOpen = false; modelIndex = index },
                onDismiss = { modelPickerOpen = false }
            )
        }
        if (state.imagePickerOpen && state.imageLabels.isNotEmpty()) {
            YHostedChoiceDialog(
                title = tr("Select image for OCR", "选择图片进行 OCR"),
                labels = state.imageLabels,
                selected = -1,
                onSelect = { index ->
                    val uri = state.imageUris.getOrNull(index)
                    ui.update { it.copy(imagePickerOpen = false) }
                    if (uri != null) recognizeImage(context, uri, zh)
                },
                onDismiss = { ui.update { it.copy(imagePickerOpen = false) } }
            )
        }
        state.ocrResultText?.let { text ->
            YHostedResultPanel(
                title = tr("OCR result", "OCR 识别结果"),
                message = if (text.length > 600) text.substring(0, 600) + "…" else text,
                onDismiss = { ui.update { it.copy(ocrResultText = null) } },
                actions = listOf(
                    YHostedAction(tr("Copy all", "复制全文"), null, YHostedTone.ACCENT, true, Runnable {
                        copyToClipboard(text)
                        ui.update { it.copy(status = tr("Copied all", "已复制全文")) }
                    }),
                    YHostedAction(tr("Select word", "选词"), null, YHostedTone.ACCENT, state.ocrTokenCount > 0, Runnable {
                        val tokens = currentOcrTokens
                        val spans = currentOcrSpans
                        val lines = currentOcrLines
                        val labels = tokens.indices.map { i -> OcrSelectionText.selected(tokens, spans, listOf(i), lines) }
                        ui.update { it.copy(wordPickerOpen = true, wordLabels = labels) }
                    }),
                    YHostedAction(tr("Export as TXT", "导出为 TXT"), null, YHostedTone.ACCENT, true, Runnable {
                        exportText(context, text, zh)
                    })
                )
            )
        }
        if (state.wordPickerOpen) {
            YHostedChoiceDialog(
                title = tr("Select OCR word", "选择 OCR 词"),
                labels = state.wordLabels,
                selected = -1,
                onSelect = { index ->
                    val word = state.wordLabels.getOrNull(index) ?: ""
                    copyToClipboard(word)
                    ui.update { it.copy(wordPickerOpen = false, status = tr("Selected word copied", "已复制所选词")) }
                },
                onDismiss = { ui.update { it.copy(wordPickerOpen = false) } }
            )
        }
        state.historyActionIndex?.let { index ->
            val entry = state.history.getOrNull(index)
            if (entry == null) {
                ui.update { it.copy(historyActionIndex = null) }
            } else {
                YHostedActionSheet(
                    title = tr("OCR history", "OCR 历史") + " · " + previewText(entry.text),
                    items = listOf(
                        YHostedAction(tr("Copy text", "复制文本"), null, YHostedTone.ACCENT, true, Runnable {
                            ui.update { it.copy(historyActionIndex = null) }
                            copyToClipboard(entry.text)
                            ui.update { it.copy(status = tr("History text copied", "已复制历史文本")) }
                        }),
                        YHostedAction(tr("Export as TXT", "导出为 TXT"), null, YHostedTone.ACCENT, true, Runnable {
                            ui.update { it.copy(historyActionIndex = null) }
                            exportText(context, entry.text, zh)
                        }),
                        YHostedAction(tr("Use as current text", "设为当前文本"), null, YHostedTone.ACCENT, true, Runnable {
                            ui.update { it.copy(historyActionIndex = null) }
                            lastOcrText = entry.text
                            refreshResults(zh)
                            ui.update { it.copy(status = tr("Set as current OCR text", "已设为当前 OCR 文本")) }
                        })
                    ),
                    onDismiss = { ui.update { it.copy(historyActionIndex = null) } }
                )
            }
        }
        state.customActionIndex?.let { index ->
            val action = state.customActions.getOrNull(index)
            if (action == null) {
                ui.update { it.copy(customActionIndex = null) }
            } else {
                YHostedActionSheet(
                    title = action.optString("label", action.optString("type")),
                    items = listOf(
                        YHostedAction(tr("Execute", "执行"), null, YHostedTone.ACCENT, true, Runnable {
                            ui.update { it.copy(customActionIndex = null) }
                            executeCustomAction(context, action, zh)
                        }),
                        YHostedAction(tr("Delete", "删除"), null, YHostedTone.DANGER, true, Runnable {
                            ui.update { it.copy(customActionIndex = null) }
                            deleteCustomAction(action, zh)
                        })
                    ),
                    onDismiss = { ui.update { it.copy(customActionIndex = null) } }
                )
            }
        }
        if (state.clearHistoryConfirm) {
            YHostedConfirmDialog(
                title = tr("Clear OCR history", "清空 OCR 历史"),
                message = tr("Stored OCR history text will be cleared.", "将清除本地保存的 OCR 历史文本。"),
                onConfirm = { ui.update { it.copy(clearHistoryConfirm = false) }; clearHistory(zh) },
                onDismiss = { ui.update { it.copy(clearHistoryConfirm = false) } },
                danger = true
            )
        }
        if (restoreDefaultsConfirm) {
            YHostedConfirmDialog(
                title = tr("Restore default settings?", "恢复默认设置？"),
                message = tr("This resets overlay appearance, selection/OCR defaults, display appearance and gesture mappings.", "将重置悬浮窗外观、选区/OCR 默认值、显示外观与手势映射。"),
                danger = true,
                onConfirm = {
                    restoreDefaultsConfirm = false
                    highLayer = false
                    edgeWake = false
                    secureCapture = false
                    backendIndex = backends.indexOf("none").coerceAtLeast(0)
                    modelIndex = modelKeys.indexOf("tiny").coerceAtLeast(0)
                    menuItemsIndex = menuItemsValues.indexOf(6).coerceAtLeast(0)
                    sizeIndex = sizeValues.indexOf(48).coerceAtLeast(0)
                    alphaIndex = alphaValues.indexOf(100).coerceAtLeast(0)
                    edgeIndex = edgeValues.indexOf(1).coerceAtLeast(0)
                    yIndex = yValues.indexOf(4000).coerceAtLeast(0)
                    swipeDistance = "80"
                    val noneIndex = gestureActionValues.indexOf("none").coerceAtLeast(0)
                    gestureTap = noneIndex
                    gestureDoubleTap = noneIndex
                    gestureLongPress = noneIndex
                    gestureSwipeLeft = noneIndex
                    gestureSwipeRight = noneIndex
                    gestureSwipeUp = noneIndex
                    gestureSwipeDown = noneIndex
                    gestureVibrate = false
                    gestureFollowTrack = true
                    gestureSnapEdge = true
                    gestureDoubleEdge = false
                    gestureLockScreen = false
                    gestureIme = true
                    gestureFastMove = false
                    ocrShowText = true
                    ocrShowImage = true
                    ocrCollapse = false
                    circleColor = "#FF2196F3"
                    circleWidth = "2"
                    circleEngineIndex = 0
                    circleGooglePackage = "com.google.android.googlequicksearchbox"
                    selectionMinWidth = "24"
                    selectionMinHeight = "24"
                    selectionConfidence = "0.5"
                    selectionPadding = "8"
                    selCorner = "8"
                    selStroke = "2"
                    selGlow = "0"
                    selScrim = "35"
                    selTrail = "6"
                    imageMinWidth = "32"
                    imageMinHeight = "32"
                    imageConfidence = "0.6"
                    imagePadding = "6"
                    edgeWakeThreshold = "24"
                    textHandleDp = "7"
                    cropPaddingDp = "4"
                    saveAllConfig()
                },
                onDismiss = { restoreDefaultsConfirm = false }
            )
        }
        if (state.editOcrOpen) {
            YHostedPromptDialog(
                title = tr("Edit OCR text", "编辑 OCR 文本"),
                initial = lastOcrText,
                multiline = true,
                hint = tr("OCR text", "OCR 文本"),
                onSave = { edited ->
                    ui.update { it.copy(editOcrOpen = false) }
                    saveOcrResult(edited, "edited", zh)
                    ui.update { it.copy(status = tr("Edited OCR text saved", "已保存编辑后的 OCR 文本")) }
                },
                onDismiss = { ui.update { it.copy(editOcrOpen = false) } }
            )
        }
        if (state.addActionOpen) {
            YHostedFormDialog(
                title = tr("Add custom action", "添加自定义动作"),
                fields = listOf(
                    YHostedFormField("type", tr("Action type", "动作类型"), "launch", customActionTypes.joinToString(" / ")),
                    YHostedFormField("label", tr("Label", "显示名称")),
                    YHostedFormField("value", tr("Value", "参数"), hint = tr("package / URL / text...", "包名 / 网址 / 文本等"))
                ),
                validator = { values ->
                    val type = values["type"].orEmpty().trim()
                    val label = values["label"].orEmpty().trim()
                    val value = values["value"].orEmpty().trim()
                    when {
                        type !in customActionTypes -> tr("Unknown action type", "未知动作类型")
                        label.isEmpty() || value.isEmpty() || label.length > 64 || value.length > 2048 -> tr("Invalid action label or value", "动作名称或参数无效")
                        else -> null
                    }
                },
                onSave = { values ->
                    val type = values["type"].orEmpty().trim()
                    val label = values["label"].orEmpty().trim()
                    val value = values["value"].orEmpty().trim()
                    try {
                        val array = customActions()
                        array.put(JSONObject().put("type", type).put("label", label).put("value", value))
                        saveCustomActions(array, zh)
                        ui.update { it.copy(addActionOpen = false) }
                    } catch (_: Exception) { ui.update { it.copy(status = tr("Add failed", "添加失败")) } }
                },
                onDismiss = { ui.update { it.copy(addActionOpen = false) } }
            )
        }
        if (editSwipeOpen) {
            YHostedPromptDialog(
                title = tr("Swipe distance dp (20-300)", "滑动触发距离 dp（20–300）"),
                initial = swipeDistance,
                numeric = true,
                validator = { raw ->
                    val parsed = raw.toIntOrNull()
                    if (parsed == null || parsed < 20 || parsed > 300) tr("Swipe distance must be 20-300 dp", "滑动距离需在 20–300 dp") else null
                },
                onSave = { swipeDistance = it; editSwipeOpen = false },
                onDismiss = { editSwipeOpen = false }
            )
        }
        if (editCirclePackageOpen) {
            YHostedPromptDialog(
                title = tr("Google Circle target package", "Google 圈选目标包名"),
                initial = circleGooglePackage,
                hint = "com.google.android.googlequicksearchbox",
                onSave = { value -> circleGooglePackage = value.trim(); editCirclePackageOpen = false },
                onDismiss = { editCirclePackageOpen = false }
            )
        }
        if (editSelectionOpen) {
            YHostedPromptDialog(
                title = tr("Selection thresholds (minW,minH,confidence,padding)", "选区阈值（最小宽,最小高,置信度,边距）"),
                initial = "$selectionMinWidth,$selectionMinHeight,$selectionConfidence,$selectionPadding",
                hint = "24,24,0.5,8",
                onSave = { value ->
                    val parts = value.split(',').map { it.trim() }
                    if (parts.size == 4 && parts[0].toIntOrNull() != null && parts[1].toIntOrNull() != null && parts[2].toFloatOrNull() != null && parts[3].toIntOrNull() != null) {
                        selectionMinWidth = parts[0]; selectionMinHeight = parts[1]; selectionConfidence = parts[2]; selectionPadding = parts[3]
                        ui.update { it.copy(status = tr("Selection thresholds updated; press Save settings", "选区阈值已更新，请点击保存配置")) }
                    } else ui.update { it.copy(status = tr("Invalid thresholds", "阈值格式无效")) }
                    editSelectionOpen = false
                },
                onDismiss = { editSelectionOpen = false }
            )
        }
        if (editAppearanceOpen) {
            YHostedPromptDialog(
                title = tr("Selection appearance (corner,stroke,glow,scrim,trail)", "选区外观（圆角,描边,发光,遮罩,轨迹）"),
                initial = "$selCorner,$selStroke,$selGlow,$selScrim,$selTrail",
                hint = "8,2,0,35,6",
                onSave = { value ->
                    val parts = value.split(',').map { it.trim() }
                    val c = parts.getOrNull(0)?.toIntOrNull()
                    val s = parts.getOrNull(1)?.toIntOrNull()
                    val g = parts.getOrNull(2)?.toIntOrNull()
                    val sc = parts.getOrNull(3)?.toIntOrNull()
                    val t = parts.getOrNull(4)?.toIntOrNull()
                    if (parts.size == 5 && c != null && s != null && g != null && sc != null && t != null &&
                        c in 0..32 && s in 1..8 && g in 0..16 && sc in 0..100 && t in 0..24) {
                        selCorner = c.toString(); selStroke = s.toString(); selGlow = g.toString(); selScrim = sc.toString(); selTrail = t.toString()
                        ui.update { it.copy(status = tr("Appearance updated; press Save settings", "外观已更新，请点击保存配置")) }
                    } else ui.update { it.copy(status = tr("Invalid appearance values", "外观参数无效")) }
                    editAppearanceOpen = false
                },
                onDismiss = { editAppearanceOpen = false }
            )
        }
        if (editImageSelectionOpen) {
            YHostedPromptDialog(
                title = tr("Image selection thresholds (minW,minH,confidence,padding)", "图片选区阈值（最小宽,最小高,置信度,边距）"),
                initial = "$imageMinWidth,$imageMinHeight,$imageConfidence,$imagePadding",
                hint = "32,32,0.6,6",
                onSave = { value ->
                    val parts = value.split(',').map { it.trim() }
                    val w = parts.getOrNull(0)?.toIntOrNull()
                    val h = parts.getOrNull(1)?.toIntOrNull()
                    val conf = parts.getOrNull(2)?.toFloatOrNull()
                    val pad = parts.getOrNull(3)?.toIntOrNull()
                    if (parts.size == 4 && w != null && h != null && conf != null && pad != null &&
                        w in 8..512 && h in 8..512 && conf in 0f..1f && pad in 0..64) {
                        imageMinWidth = w.toString(); imageMinHeight = h.toString(); imageConfidence = conf.toString(); imagePadding = pad.toString()
                        ui.update { it.copy(status = tr("Image thresholds updated; press Save settings", "图片阈值已更新，请点击保存配置")) }
                    } else ui.update { it.copy(status = tr("Invalid image thresholds", "图片阈值格式无效")) }
                    editImageSelectionOpen = false
                },
                onDismiss = { editImageSelectionOpen = false }
            )
        }
        if (editAdvancedSelectionOpen) {
            YHostedPromptDialog(
                title = tr("Handles, edge wake, crop (handle,edge,crop)", "手柄、边缘唤醒、裁剪（手柄,边缘,裁剪）"),
                initial = "$textHandleDp,$edgeWakeThreshold,$cropPaddingDp",
                hint = "7,24,4",
                onSave = { value ->
                    val parts = value.split(',').map { it.trim() }
                    val h = parts.getOrNull(0)?.toIntOrNull()
                    val e = parts.getOrNull(1)?.toIntOrNull()
                    val c = parts.getOrNull(2)?.toIntOrNull()
                    if (parts.size == 3 && h != null && e != null && c != null && h in 4..24 && e in 4..120 && c in 0..32) {
                        textHandleDp = h.toString(); edgeWakeThreshold = e.toString(); cropPaddingDp = c.toString()
                        ui.update { it.copy(status = tr("Selection details updated; press Save settings", "选区细节已更新，请点击保存配置")) }
                    } else ui.update { it.copy(status = tr("Invalid selection details", "选区细节格式无效")) }
                    editAdvancedSelectionOpen = false
                },
                onDismiss = { editAdvancedSelectionOpen = false }
            )
        }
        if (colorPickerOpen) {
            YHostedColorPickerDialog(
                initialColor = runCatching { android.graphics.Color.parseColor(circleColor) }.getOrDefault(0xFF2196F3.toInt()),
                onPicked = { color ->
                    colorPickerOpen = false
                    circleColor = String.format("#%08X", color)
                    ui.update { it.copy(status = tr("Circle border color updated; press Save settings", "圈选边框颜色已更新，请点击保存配置")) }
                },
                onDismiss = { colorPickerOpen = false }
            )
        }
        if (editColorOpen) {
            YHostedPromptDialog(
                title = tr("Circle border color", "圈选边框颜色"),
                initial = circleColor,
                hint = "#FF2196F3",
                validator = { raw -> if (!Regex("#[0-9A-Fa-f]{8}").matches(raw)) tr("Color must be #AARRGGBB", "颜色需为 #AARRGGBB") else null },
                onSave = { circleColor = it; editColorOpen = false },
                onDismiss = { editColorOpen = false }
            )
        }
        if (editWidthOpen) {
            YHostedPromptDialog(
                title = tr("Circle border width (1-8 dp)", "圈选边框宽度（1–8 dp）"),
                initial = circleWidth,
                numeric = true,
                validator = { raw ->
                    val parsed = raw.toIntOrNull()
                    if (parsed == null || parsed < 1 || parsed > 8) tr("Width must be 1-8 dp", "宽度需在 1–8 dp") else null
                },
                onSave = { circleWidth = it; editWidthOpen = false },
                onDismiss = { editWidthOpen = false }
            )
        }
    }
}
