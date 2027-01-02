package com.yagay.yplugins.shared

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.yagay.common.sdk.YCommon
import com.yagay.common.services.hosted.YHostedDeviceService
import com.yagay.common.services.hosted.YHostedServices
import org.json.JSONObject

/**
 * Starter [PluginHost] for a standalone app built from one YPlugins plugin.
 *
 * Privileged operations are delegated to [services] when supplied. Otherwise standard Android
 * APIs are used for clipboard, settings intents and package listing, and [call] returns a
 * structured `HOST_UNSUPPORTED` response until the app supplies its own [capabilityHandler].
 */
open class StandalonePluginHost(
    override val pluginId: String,
    private val context: Context? = null,
    override val common: YCommon? = null,
    override val services: YHostedServices? = null,
    private val grantPolicy: (String) -> Boolean = { true },
    private val capabilityHandler: (String, JSONObject) -> JSONObject = { code, _ -> errorJson("HOST_UNSUPPORTED", code) },
    private val backgroundWorkerRegistrar: ((Context, suspend () -> Boolean) -> Unit)? = null,
    private val rootExecutor: ((String, Int, Int) -> HostCommandResult)? = null
) : PluginHost {
    private val store = PluginLogStore(context, pluginId)

    override fun granted(capability: String): Boolean = grantPolicy(capability)

    override fun call(code: String, args: JSONObject): JSONObject {
        store.append("INFO", "host.call $code args=[${args.keys().asSequence().joinToString(",")}]")
        val response = capabilityHandler(code, args)
        val ok = response.optBoolean("ok", false)
        store.append(if (ok) "INFO" else "WARN", "host.call $code -> ok=$ok status=${response.optString("status")}")
        return response
    }

    override fun log(level: String, message: String) {
        store.append(level, message)
    }

    override fun logText(): String = store.read()

    override fun clearLog() {
        store.clear()
    }

    override fun openSystemSettings(context: Context, capability: String): Boolean {
        store.append("INFO", "openSystemSettings $capability")
        val hosted = services
        if (hosted != null && hosted.openSettings(context, capability)) return true
        val pkg = context.packageName
        val intent = when (capability) {
            "overlay" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$pkg"))
            "accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            "notification_listener" -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            "post_notifications" -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, pkg)
            "install_packages" -> Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$pkg"))
            "app" -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
            else -> return false
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    override fun writeClipboard(label: String, text: String): Boolean {
        store.append("INFO", "writeClipboard label=$label chars=${text.length}")
        val hosted = services
        if (hosted != null) return runCatching { hosted.device().writeClipboard(label, text) }.getOrDefault(false)
        val app = context ?: return false
        return runCatching {
            val manager = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            manager.setPrimaryClip(ClipData.newPlainText(label, text))
            true
        }.getOrDefault(false)
    }

    override fun readClipboard(): String {
        store.append("INFO", "readClipboard")
        val hosted = services
        if (hosted != null) return runCatching { hosted.device().readClipboard() }.getOrDefault("")
        val app = context ?: return ""
        return runCatching {
            val manager = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            manager.primaryClip?.getItemAt(0)?.coerceToText(app)?.toString().orEmpty()
        }.getOrDefault("")
    }

    override fun apps(includeSystem: Boolean): List<YHostedDeviceService.AppInfo> {
        val hosted = services
        if (hosted != null) return runCatching { hosted.device().apps(includeSystem) }.getOrDefault(emptyList())
        val app = context ?: return emptyList()
        val pm = app.packageManager
        return runCatching {
            val result = ArrayList<YHostedDeviceService.AppInfo>()
            for (info in pm.getInstalledApplications(PackageManager.GET_META_DATA)) {
                val system = info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0
                if (system && !includeSystem) continue
                var versionName = ""
                var versionCode = 0L
                try {
                    val pkg = pm.getPackageInfo(info.packageName, 0)
                    versionName = pkg.versionName.orEmpty()
                    versionCode = if (Build.VERSION.SDK_INT >= 28) pkg.longVersionCode else pkg.versionCode.toLong()
                } catch (_: PackageManager.NameNotFoundException) { }
                result.add(YHostedDeviceService.AppInfo(
                    info.packageName,
                    pm.getApplicationLabel(info).toString(),
                    versionName,
                    versionCode,
                    system,
                    info.enabled,
                    pm.getLaunchIntentForPackage(info.packageName) != null
                ))
            }
            result
        }.getOrDefault(emptyList())
    }

    override fun registerBackgroundWorker(application: Context, work: suspend () -> Boolean) {
        backgroundWorkerRegistrar?.invoke(application, work)
    }

    override fun runRoot(command: String, timeoutSeconds: Int, maxBytes: Int): HostCommandResult {
        if (!granted("root")) {
            store.append("WARN", "runRoot denied: root capability not granted")
            return HostCommandResult(false, "CAPABILITY_DENIED", "root capability not granted")
        }
        store.append("INFO", "runRoot start chars=${command.length} timeout=${timeoutSeconds}s limit=${maxBytes}B")
        val hosted = services
        if (hosted != null) {
            return try {
                val result = hosted.runRoot(command, timeoutSeconds, maxBytes, false)
                val status = result.status().toString()
                store.append(if (result.ok()) "INFO" else "WARN", "runRoot done status=$status bytes=${result.output().length}")
                HostCommandResult(result.ok(), status, result.output())
            } catch (error: Exception) {
                store.append("ERROR", "runRoot failed ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
                HostCommandResult(false, error.javaClass.simpleName, error.message.orEmpty())
            }
        }
        val executor = rootExecutor
            ?: return HostCommandResult(false, "ROOT_UNAVAILABLE", "No root executor configured")
        return runCatching { executor(command, timeoutSeconds, maxBytes) }
            .onSuccess { store.append(if (it.ok) "INFO" else "WARN", "runRoot done status=${it.status} bytes=${it.output.length}") }
            .getOrElse {
                store.append("ERROR", "runRoot failed ${it.javaClass.simpleName}: ${it.message.orEmpty()}")
                HostCommandResult(false, it.javaClass.simpleName, it.message.orEmpty())
            }
    }

    companion object {
        fun errorJson(status: String, code: String): JSONObject = try {
            JSONObject().put("ok", false).put("status", status).put("code", code)
        } catch (_: Exception) {
            JSONObject()
        }
    }
}
