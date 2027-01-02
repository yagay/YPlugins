package com.yagay.yplugins.shared

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.yagay.common.androidx.YHostedBackgroundWorker
import com.yagay.common.sdk.YCommon
import com.yagay.common.sdk.plugin.hosted.YHostedPluginAccess
import com.yagay.common.services.hosted.YHostedCapabilityClient
import com.yagay.common.services.hosted.YHostedDeviceService
import com.yagay.common.services.hosted.YHostedServices
import org.json.JSONObject

/** YPlugs hosted implementation of [PluginHost]. */
class HostedPluginHost(
    override val pluginId: String,
    private val runtime: YCommon,
    private val access: YHostedPluginAccess,
    context: Context? = null
) : PluginHost {
    private val store = PluginLogStore(context, pluginId)

    override val common: YCommon get() = runtime

    override val services: YHostedServices by lazy { YHostedServices.forPlugin(runtime, access) }

    override fun granted(capability: String): Boolean = access.granted(capability)

    override fun call(code: String, args: JSONObject): JSONObject {
        val keys = args.keys().asSequence().joinToString(",")
        store.append("INFO", "host.call $code args=[$keys]")
        val response = YHostedCapabilityClient.call(services, pluginId, code, args)
        val ok = response.optBoolean("ok", false)
        val status = response.optString("status", if (ok) "OK" else "ERROR")
        store.append(if (ok) "INFO" else "WARN", "host.call $code -> ok=$ok status=$status")
        return response
    }

    override fun openSystemSettings(context: Context, capability: String): Boolean {
        store.append("INFO", "openSystemSettings $capability")
        if (services.openSettings(context, capability)) return true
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
        return try { services.device().writeClipboard(label, text) } catch (_: SecurityException) { false }
    }

    override fun readClipboard(): String {
        store.append("INFO", "readClipboard")
        return try { services.device().readClipboard() } catch (_: Exception) { "" }
    }

    override fun apps(includeSystem: Boolean): List<YHostedDeviceService.AppInfo> {
        val result = try { services.device().apps(includeSystem) } catch (_: Exception) { emptyList() }
        store.append("INFO", "apps includeSystem=$includeSystem count=${result.size}")
        return result
    }

    override fun registerBackgroundWorker(application: Context, work: suspend () -> Boolean) {
        store.append("INFO", "registerBackgroundWorker")
        YHostedBackgroundWorker.register(application, access, work)
    }

    override fun log(level: String, message: String) {
        store.append(level, message)
    }

    override fun logText(): String = store.read()

    override fun clearLog() {
        store.clear()
    }

    override fun runRoot(command: String, timeoutSeconds: Int, maxBytes: Int): HostCommandResult {
        if (!access.granted("root")) {
            store.append("WARN", "runRoot denied: root capability not granted")
            return HostCommandResult(false, "CAPABILITY_DENIED", "root capability not granted")
        }
        store.append("INFO", "runRoot start chars=${command.length} timeout=${timeoutSeconds}s limit=${maxBytes}B")
        return try {
            val result = services.runRoot(command, timeoutSeconds, maxBytes, false)
            val status = result.status().toString()
            store.append(if (result.ok()) "INFO" else "WARN", "runRoot done status=$status bytes=${result.output().length}")
            HostCommandResult(result.ok(), status, result.output())
        } catch (error: Exception) {
            store.append("ERROR", "runRoot failed ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
            HostCommandResult(false, error.javaClass.simpleName, error.message.orEmpty())
        }
    }
}
