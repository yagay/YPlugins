package com.yagay.yplugins.ydownload

import android.app.DownloadManager
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext
import com.yagay.common.sdk.plugin.hosted.YHostedTargetPlugin

/**
 * Patch-first DownloadManager integration ported from the YSuite YDownloadModule.
 * Never replaces DownloadProvider, never swallows enqueue() and never fabricates download IDs.
 * Only tightens request policy for explicitly scoped target packages; any error keeps the
 * original framework call unchanged.
 *
 * Per-app throttle rules cap the number of DownloadManager.enqueue calls per rolling minute
 * inside the target process. When a package exceeds its quota, the request policy is tightened
 * (metered/roaming denied, charging required) so DownloadProvider defers it instead of
 * dropping or swallowing the call.
 */
class DownloadTarget : YHostedTargetPlugin {
    override fun attach(context: YHostedTargetContext) {
        val config = context.config()
        if (config["enabled"] != "true") {
            context.event("download_disabled")
            return
        }
        val maxPerMinute = config["throttleMaxPerMinute"]?.toIntOrNull()?.coerceIn(1, 600) ?: 0
        val window = ArrayDeque<Long>()
        try {
            val enqueue = DownloadManager::class.java.getDeclaredMethod(
                "enqueue", DownloadManager.Request::class.java
            )
            enqueue.isAccessible = true
            context.hook(enqueue, 0) { call ->
                try {
                    val request = call.arguments().firstOrNull() as? DownloadManager.Request
                    if (request != null) {
                        if (config["allowMetered"] != "true") request.setAllowedOverMetered(false)
                        if (config["allowRoaming"] != "true") request.setAllowedOverRoaming(false)
                        if (config["forceCompletionNotification"] == "true") {
                            request.setNotificationVisibility(
                                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                            )
                        }
                        if (config["requireCharging"] == "true") request.setRequiresCharging(true)
                        if (config["requireDeviceIdle"] == "true") request.setRequiresDeviceIdle(true)
                        if (maxPerMinute > 0) {
                            val now = System.currentTimeMillis()
                            synchronized(window) {
                                while (window.isNotEmpty() && now - window.first() >= 60_000L) {
                                    window.removeFirst()
                                }
                                if (window.size >= maxPerMinute) {
                                    request.setAllowedOverMetered(false)
                                    request.setAllowedOverRoaming(false)
                                    request.setRequiresCharging(true)
                                    context.event("download_request_throttled")
                                } else {
                                    window.addLast(now)
                                    context.event("download_request_patched")
                                }
                            }
                        } else {
                            context.event("download_request_patched")
                        }
                    }
                } catch (_: Throwable) {
                    // Fail-open: fall through to the original enqueue call.
                }
                call.proceed()
            }
            context.event("download_ready")
        } catch (_: Throwable) {
            context.event("download_hook_skipped")
        }
    }
}
