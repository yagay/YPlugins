package com.yagay.yplugins.ypower;

import android.os.Debug;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetPlugin;
import java.io.File;
import org.json.JSONObject;

/**
 * Hosted target entry for YPower per-app profiles.
 * Installs bounded Java observation hooks gated by live profile config.
 * Only fixed lowercase token event codes are emitted — never file paths, commands or secrets.
 * C++ native tracing remains pending target-side SO delivery.
 */
public final class PowerTarget implements YHostedTargetPlugin {
    private static boolean enabled(YHostedTargetContext context, String key, boolean fallback) {
        try {
            String raw = context.config().getOrDefault("profile", "{}");
            if (raw.isEmpty() || "{}".equals(raw)) return false;
            return new JSONObject(raw).optBoolean(key, fallback);
        } catch (Exception ignored) {
            return false;
        }
    }

    @Override
    public void attach(YHostedTargetContext context) {
        String profile = context.config().getOrDefault("profile", "{}");
        if (profile.isEmpty() || "{}".equals(profile)) {
            context.event("power_disabled");
            return;
        }
        try {
            context.hook(File.class.getDeclaredConstructor(String.class), 0, call -> {
                if (enabled(context, "fileTrace", true)) {
                    Object arg = call.arguments().isEmpty() ? null : call.arguments().get(0);
                    if (arg instanceof String path) {
                        String rule = DetectionRuleIds.forPath(path);
                        if (!DetectionRuleIds.UNKNOWN.equals(rule)) context.event("file_probe");
                    }
                }
                return call.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
        try {
            context.hook(Runtime.class.getDeclaredMethod("exec", String.class), 0, call -> {
                if (enabled(context, "cmdTrace", false)) {
                    Object arg = call.arguments().isEmpty() ? null : call.arguments().get(0);
                    if (arg instanceof String cmd) {
                        String rule = DetectionRuleIds.forCommand(cmd);
                        if (!DetectionRuleIds.UNKNOWN.equals(rule)) context.event("cmd_probe");
                    }
                }
                return call.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
        try {
            context.hook(Debug.class.getDeclaredMethod("isDebuggerConnected"), 0, call -> {
                if (enabled(context, "debuggerTrace", false)) context.event("debug_probe");
                return call.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
        context.event("power_ready");
    }
}
