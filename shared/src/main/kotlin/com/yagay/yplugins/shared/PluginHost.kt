package com.yagay.yplugins.shared

import android.content.Context
import androidx.compose.runtime.Composable
import com.yagay.common.sdk.YCommon
import com.yagay.common.services.hosted.YHostedDeviceService
import com.yagay.common.services.hosted.YHostedServices
import org.json.JSONObject

/**
 * Host boundary for a YPlugins plugin.
 *
 * Hosted mode is implemented by [HostedPluginHost] on top of YCommon's hosted SDK.
 * A standalone app supplies [StandalonePluginHost] (or its own implementation) and renders
 * [com.yagay.common.compose.YHostedComposePlugin] content through the plugin's `PluginContent`.
 */
data class HostCommandResult(
    val ok: Boolean,
    val status: String,
    val output: String
)

interface PluginHost {
    val pluginId: String
    val common: YCommon?
    val services: YHostedServices?

    fun granted(capability: String): Boolean
    fun call(code: String, args: JSONObject): JSONObject
    fun openSystemSettings(context: Context, capability: String): Boolean
    fun writeClipboard(label: String, text: String): Boolean
    fun readClipboard(): String
    fun apps(includeSystem: Boolean): List<YHostedDeviceService.AppInfo>
    fun registerBackgroundWorker(application: Context, work: suspend () -> Boolean) {}
    fun log(level: String, message: String) {}
    fun logText(): String = ""
    fun clearLog() {}
    fun runRoot(
        command: String,
        timeoutSeconds: Int = 12,
        maxBytes: Int = 96 * 1024
    ): HostCommandResult = HostCommandResult(false, "ROOT_UNAVAILABLE", "Root execution is not configured")
}

/** Common entry point for both hosted payloads and a standalone app shell. */
interface SplittablePlugin {
    fun attach(application: Context, host: PluginHost): AutoCloseable

    @Composable
    fun PluginContent(host: PluginHost)

    /**
     * Bounded read-only diagnostic snapshot for host log export and standalone troubleshooting.
     * Must not mutate plugin state or start user-facing flows.
     */
    fun diagnosticSnapshot(): String = ""

    /**
     * Serialize this plugin's portable configuration and user data as a versioned JSON backup.
     * Hosts only transport the result to a file; standalone apps can call this directly.
     */
    fun backupData(): String = ""

    /**
     * Validate and restore a backup created by [backupData]. Returns a JSON result with
     * `ok`, `error` or restore counts. Hosts should reload the plugin after a successful restore.
     */
    fun restoreData(backup: String): String =
        PluginBackup.failure("backup restore is not supported by this plugin")
}

const val PLUGIN_DIAGNOSTIC_SNAPSHOT_LIMIT = 128 * 1024

fun boundDiagnosticSnapshot(text: String): String =
    if (text.length <= PLUGIN_DIAGNOSTIC_SNAPSHOT_LIMIT) text
    else text.take(PLUGIN_DIAGNOSTIC_SNAPSHOT_LIMIT) + "\n... (diagnostic snapshot truncated)"
