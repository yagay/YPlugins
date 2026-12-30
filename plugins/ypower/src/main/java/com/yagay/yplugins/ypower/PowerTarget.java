package com.yagay.yplugins.ypower;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Debug;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetPlugin;
import java.io.File;
import java.lang.reflect.Method;
import org.json.JSONObject;

/**
 * Hosted target entry for YPower per-app profiles.
 * Installs bounded Java observation hooks gated by live profile config, plus opt-in identity and
 * permission simulation ported from the YSuite YPower hook providers. Only fixed lowercase token
 * event codes are emitted — never file paths, commands or secrets.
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

    private static String firstString(YHostedTargetContext.Call call) {
        if (call.arguments().isEmpty()) return null;
        Object arg = call.arguments().get(0);
        return arg instanceof String value ? value : null;
    }

    @Override
    public void attach(YHostedTargetContext context) {
        String profile = context.config().getOrDefault("profile", "{}");
        if (profile.isEmpty() || "{}".equals(profile)) {
            context.event("power_disabled");
            return;
        }
        installFileTrace(context);
        installCommandTrace(context);
        installDebuggerTrace(context);
        installPackageScanTrace(context);
        installPropertyTrace(context);
        installIdentitySimulation(context);
        installPermissionSimulation(context);
        installPermissionTrace(context);
        installNativeLoadTrace(context);
        context.event("power_ready");
    }

    private void installFileTrace(YHostedTargetContext context) {
        try {
            context.hook(File.class.getDeclaredConstructor(String.class), 0, call -> {
                if (enabled(context, "fileTrace", true)) {
                    String path = firstString(call);
                    if (path != null && !DetectionRuleIds.UNKNOWN.equals(DetectionRuleIds.forPath(path)))
                        context.event("file_probe");
                }
                return call.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
    }

    private void installCommandTrace(YHostedTargetContext context) {
        try {
            context.hook(Runtime.class.getDeclaredMethod("exec", String.class), 0, call -> {
                if (enabled(context, "cmdTrace", false)) {
                    String cmd = firstString(call);
                    if (cmd != null && !DetectionRuleIds.UNKNOWN.equals(DetectionRuleIds.forCommand(cmd)))
                        context.event("cmd_probe");
                }
                return call.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
        try {
            context.hook(ProcessBuilder.class.getDeclaredMethod("start"), 0, call -> {
                if (enabled(context, "cmdTrace", false) && call.receiver() instanceof ProcessBuilder builder) {
                    var command = builder.command();
                    if (command != null && !command.isEmpty()) {
                        String joined = String.join(" ", command);
                        if (!DetectionRuleIds.UNKNOWN.equals(DetectionRuleIds.forCommand(joined)))
                            context.event("cmd_probe");
                    }
                }
                return call.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
    }

    private void installDebuggerTrace(YHostedTargetContext context) {
        try {
            context.hook(Debug.class.getDeclaredMethod("isDebuggerConnected"), 0, call -> {
                if (enabled(context, "debuggerTrace", false)) context.event("debug_probe");
                return call.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
    }

    /** Observes package queries for known root/hook manager package names (YSuite PackageScanHookProvider). */
    private void installPackageScanTrace(YHostedTargetContext context) {
        if (!enabled(context, "packageScan", true)) return;
        try {
            Class<?> manager = Class.forName("android.app.ApplicationPackageManager", false, context.targetLoader());
            int installed = 0;
            for (Method method : manager.getDeclaredMethods()) {
                String name = method.getName();
                if (!(name.equals("getPackageInfo") || name.equals("getApplicationInfo")
                        || name.equals("getInstalledPackages") || name.equals("getInstalledApplications"))) continue;
                if (method.getParameterCount() == 0 || method.getParameterTypes()[0] != String.class) continue;
                if (installed >= 6) break;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        if (enabled(context, "packageScan", true)) {
                            String pkg = firstString(call);
                            if (pkg != null && !DetectionRuleIds.UNKNOWN.equals(DetectionRuleIds.forPackage(pkg)))
                                context.event("pkg_probe");
                        }
                        return call.proceed();
                    });
                    installed++;
                } catch (RuntimeException | LinkageError ignored) {
                    context.event("hook_skipped");
                }
            }
        } catch (ClassNotFoundException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
    }

    /** Observes SystemProperties reads of root/debug related keys (YSuite PropertyTraceHookProvider). */
    private void installPropertyTrace(YHostedTargetContext context) {
        if (!enabled(context, "propTrace", true)) return;
        try {
            Class<?> properties = Class.forName("android.os.SystemProperties", false, context.targetLoader());
            for (Class<?>[] signature : new Class<?>[][]{{String.class}, {String.class, String.class}}) {
                try {
                    Method getter = properties.getDeclaredMethod("get", signature);
                    getter.setAccessible(true);
                    context.hook(getter, 0, call -> {
                        if (enabled(context, "propTrace", true)) {
                            String key = firstString(call);
                            if (key != null && !DetectionRuleIds.UNKNOWN.equals(DetectionRuleIds.forProperty(key)))
                                context.event("prop_probe");
                        }
                        return call.proceed();
                    });
                } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
                    context.event("hook_skipped");
                }
            }
        } catch (ClassNotFoundException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
    }

    /** Opt-in System App identity simulation (YSuite IdentityHookProvider). Default off. */
    private void installIdentitySimulation(YHostedTargetContext context) {
        if (!enabled(context, "systemIdentity", false)) return;
        for (String name : new String[]{"isSystemApp", "isUpdatedSystemApp"}) {
            try {
                context.hook(ApplicationInfo.class.getDeclaredMethod(name), 0, call -> {
                    if (enabled(context, "systemIdentity", false)) return true;
                    return call.proceed();
                });
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
                context.event("hook_skipped");
            }
        }
    }

    /** Opt-in permission check observation (YSuite permission trace provider). */
    private void installPermissionTrace(YHostedTargetContext context) {
        if (!enabled(context, "tracePermissions", false) && !enabled(context, "traceSecurityApis", false)) return;
        try {
            context.hook(Context.class.getDeclaredMethod("checkPermission", String.class, int.class, int.class), 0, call -> {
                Object result = call.proceed();
                if (enabled(context, "tracePermissions", false)) context.event("perm_probe");
                return result;
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
        try {
            context.hook(Context.class.getDeclaredMethod("checkSelfPermission", String.class), 0, call -> {
                Object result = call.proceed();
                if (enabled(context, "tracePermissions", false)) context.event("perm_probe");
                return result;
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
    }

    /** Opt-in native library load observation (System.loadLibrary / System.load). */
    private void installNativeLoadTrace(YHostedTargetContext context) {
        if (!enabled(context, "traceNative", false) && !enabled(context, "traceSecurityApis", false)) return;
        try {
            context.hook(System.class.getDeclaredMethod("loadLibrary", String.class), 0, call -> {
                if (enabled(context, "traceNative", false) || enabled(context, "traceSecurityApis", false)) context.event("native_load");
                return call.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
        try {
            context.hook(System.class.getDeclaredMethod("load", String.class), 0, call -> {
                if (enabled(context, "traceNative", false) || enabled(context, "traceSecurityApis", false)) context.event("native_load");
                return call.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
    }

    /** Opt-in application-side permission check simulation (YSuite PermissionHookProvider). Default off. */
    private void installPermissionSimulation(YHostedTargetContext context) {
        if (!enabled(context, "permissionGrant", false)) return;
        try {
            context.hook(Context.class.getDeclaredMethod("checkSelfPermission", String.class), 0, call -> {
                if (enabled(context, "permissionGrant", false)) return PackageManager.PERMISSION_GRANTED;
                return call.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
    }
}
