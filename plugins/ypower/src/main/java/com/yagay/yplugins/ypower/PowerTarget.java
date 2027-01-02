package com.yagay.yplugins.ypower;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Debug;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetPlugin;
import java.io.File;
import java.io.FileInputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.security.KeyStore;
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

    private static String stringify(Object value) {
        if (value == null) return "";
        if (value instanceof String text) return text;
        if (value instanceof String[] array) return String.join(" ", array);
        if (value instanceof File file) return file.getAbsolutePath();
        return value.toString();
    }

    private static boolean sensitiveFile(String path) {
        return path != null && !path.isEmpty() && !DetectionRuleIds.UNKNOWN.equals(DetectionRuleIds.forPath(path));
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
        installExceptionTrace(context);
        installSecurityApiTrace(context);
        installStackTrace(context);
        installExitTrace(context);
        context.event("power_ready");
    }

    private void installFileTrace(YHostedTargetContext context) {
        for (String methodName : new String[]{"exists", "canRead", "canExecute", "list", "listFiles"}) {
            try {
                Method method = File.class.getDeclaredMethod(methodName);
                context.hook(method, 0, call -> {
                    if (enabled(context, "fileTrace", true) && call.receiver() instanceof File file
                            && sensitiveFile(file.getAbsolutePath())) context.event("file_probe");
                    return call.proceed();
                });
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
                context.event("hook_skipped");
            }
        }
        for (Class<?> type : new Class<?>[]{FileInputStream.class, RandomAccessFile.class}) {
            for (Constructor<?> constructor : type.getDeclaredConstructors()) {
                if (constructor.getParameterCount() < 1) continue;
                Class<?> first = constructor.getParameterTypes()[0];
                if (first != String.class && first != File.class) continue;
                try {
                    constructor.setAccessible(true);
                    context.hook(constructor, 0, call -> {
                        if (enabled(context, "fileTrace", true) && !call.arguments().isEmpty()
                                && sensitiveFile(stringify(call.arguments().get(0)))) context.event("file_probe");
                        return call.proceed();
                    });
                } catch (RuntimeException | LinkageError ignored) {
                    context.event("hook_skipped");
                }
            }
        }
    }

    private void installCommandTrace(YHostedTargetContext context) {
        for (Method method : Runtime.class.getDeclaredMethods()) {
            if (!"exec".equals(method.getName()) || method.getParameterCount() < 1) continue;
            try {
                method.setAccessible(true);
                context.hook(method, 0, call -> {
                    if (enabled(context, "cmdTrace", false) && !call.arguments().isEmpty()) {
                        String cmd = stringify(call.arguments().get(0));
                        if (!DetectionRuleIds.UNKNOWN.equals(DetectionRuleIds.forCommand(cmd))) context.event("cmd_probe");
                    }
                    return call.proceed();
                });
            } catch (RuntimeException | LinkageError ignored) {
                context.event("hook_skipped");
            }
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
        for (String name : new String[]{"isDebuggerConnected", "waitingForDebugger"}) {
            try {
                context.hook(Debug.class.getDeclaredMethod(name), 0, call -> {
                    if (enabled(context, "debuggerTrace", false)) context.event("debug_probe");
                    return call.proceed();
                });
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
                context.event("hook_skipped");
            }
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
        for (Method method : System.class.getDeclaredMethods()) {
            if (!"getProperty".equals(method.getName()) || method.getParameterCount() < 1) continue;
            try {
                method.setAccessible(true);
                context.hook(method, 0, call -> {
                    if (enabled(context, "propTrace", true) && !call.arguments().isEmpty()) {
                        String key = stringify(call.arguments().get(0));
                        if (!DetectionRuleIds.UNKNOWN.equals(DetectionRuleIds.forProperty(key))) context.event("prop_probe");
                    }
                    return call.proceed();
                });
            } catch (RuntimeException | LinkageError ignored) {
                context.event("hook_skipped");
            }
        }
        try {
            Class<?> properties = Class.forName("android.os.SystemProperties", false, context.targetLoader());
            for (Method getter : properties.getDeclaredMethods()) {
                String name = getter.getName();
                if (!("get".equals(name) || "getBoolean".equals(name) || "getInt".equals(name) || "getLong".equals(name))) continue;
                if (getter.getParameterCount() < 1) continue;
                try {
                    getter.setAccessible(true);
                    context.hook(getter, 0, call -> {
                        if (enabled(context, "propTrace", true) && !call.arguments().isEmpty()) {
                            String key = stringify(call.arguments().get(0));
                            if (!DetectionRuleIds.UNKNOWN.equals(DetectionRuleIds.forProperty(key))) context.event("prop_probe");
                        }
                        return call.proceed();
                    });
                } catch (RuntimeException | LinkageError ignored) {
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
        try {
            Class<?> manager = Class.forName("android.app.ApplicationPackageManager", false, context.targetLoader());
            for (Method method : manager.getDeclaredMethods()) {
                if (!"getApplicationInfo".equals(method.getName()) || method.getParameterCount() < 1
                        || method.getParameterTypes()[0] != String.class) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Object result = call.proceed();
                        if (enabled(context, "systemIdentity", false) && result instanceof ApplicationInfo original
                                && context.targetPackage().equals(original.packageName)) {
                            ApplicationInfo copy = new ApplicationInfo(original);
                            copy.flags |= ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP;
                            return copy;
                        }
                        return result;
                    });
                } catch (RuntimeException | LinkageError ignored) {
                    context.event("hook_skipped");
                }
            }
        } catch (ClassNotFoundException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
    }

    /** Opt-in permission check observation (YSuite permission trace provider). */
    private void installPermissionTrace(YHostedTargetContext context) {
        if (!enabled(context, "tracePermissions", false) && !enabled(context, "traceSecurityApis", false)) return;
        try {
            context.hook(Context.class.getDeclaredMethod("checkPermission", String.class, int.class, int.class), 0, call -> {
                Object result = call.proceed();
                if (enabled(context, "tracePermissions", false) || enabled(context, "traceSecurityApis", false)) context.event("perm_probe");
                return result;
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
        try {
            context.hook(Context.class.getDeclaredMethod("checkSelfPermission", String.class), 0, call -> {
                Object result = call.proceed();
                if (enabled(context, "tracePermissions", false) || enabled(context, "traceSecurityApis", false)) context.event("perm_probe");
                return result;
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
        try {
            Class<?> manager = Class.forName("android.app.ApplicationPackageManager", false, context.targetLoader());
            for (Method method : manager.getDeclaredMethods()) {
                if (!"checkPermission".equals(method.getName()) || method.getParameterCount() < 2
                        || method.getParameterTypes()[0] != String.class) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Object result = call.proceed();
                        if (enabled(context, "tracePermissions", false) || enabled(context, "traceSecurityApis", false)) context.event("perm_probe");
                        return result;
                    });
                } catch (RuntimeException | LinkageError ignored) {
                    context.event("hook_skipped");
                }
            }
        } catch (ClassNotFoundException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
    }

    /** Opt-in native library load observation via Runtime loader hooks (caller-class safe). */
    private void installNativeLoadTrace(YHostedTargetContext context) {
        if (!enabled(context, "traceNative", false) && !enabled(context, "traceSecurityApis", false)) return;
        for (String name : new String[]{"loadLibrary0", "load0"}) {
            try {
                Method method = Runtime.class.getDeclaredMethod(name, Class.class, String.class);
                method.setAccessible(true);
                context.hook(method, 0, call -> {
                    if (enabled(context, "traceNative", false) || enabled(context, "traceSecurityApis", false)) context.event("native_load");
                    return call.proceed();
                });
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
                context.event("hook_skipped");
            }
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
        try {
            context.hook(Context.class.getDeclaredMethod("checkPermission", String.class, int.class, int.class), 0, call -> {
                if (enabled(context, "permissionGrant", false)) return PackageManager.PERMISSION_GRANTED;
                return call.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
    }

    /** Opt-in Java exception and uncaught-handler observation. */
    private void installExceptionTrace(YHostedTargetContext context) {
        if (!enabled(context, "traceExceptions", false)) return;
        try {
            context.hook(Thread.class.getDeclaredMethod("dispatchUncaughtException", Throwable.class), 0, call -> {
                if (enabled(context, "traceExceptions", false)) context.event("exception_probe");
                return call.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
        for (String name : new String[]{"setDefaultUncaughtExceptionHandler", "setUncaughtExceptionHandler"}) {
            try {
                context.hook(Thread.class.getDeclaredMethod(name, Thread.UncaughtExceptionHandler.class), 0, call -> {
                    if (enabled(context, "traceExceptions", false)) context.event("exception_handler");
                    return call.proceed();
                });
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
                context.event("hook_skipped");
            }
        }
    }

    /** Opt-in KeyStore / attestation API observation. */
    private void installSecurityApiTrace(YHostedTargetContext context) {
        if (!enabled(context, "traceSecurityApis", false)) return;
        try {
            context.hook(KeyStore.class.getDeclaredMethod("getCertificateChain", String.class), 0, call -> {
                if (enabled(context, "traceSecurityApis", false)) context.event("keystore_probe");
                return call.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
        try {
            Class<?> builder = Class.forName("android.security.keystore.KeyGenParameterSpec$Builder", false, context.targetLoader());
            context.hook(builder.getDeclaredMethod("setAttestationChallenge", byte[].class), 0, call -> {
                if (enabled(context, "traceSecurityApis", false)) context.event("attestation_probe");
                return call.proceed();
            });
        } catch (Throwable ignored) {
            context.event("hook_skipped");
        }
    }

    /** Opt-in stack-query observation. */
    private void installStackTrace(YHostedTargetContext context) {
        if (!enabled(context, "traceStacks", false)) return;
        try {
            context.hook(Thread.class.getDeclaredMethod("getStackTrace"), 0, call -> {
                if (enabled(context, "traceStacks", false)) context.event("stack_probe");
                return call.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
        try {
            context.hook(Throwable.class.getDeclaredMethod("getStackTrace"), 0, call -> {
                if (enabled(context, "traceStacks", false)) context.event("stack_probe");
                return call.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
    }

    /** Opt-in process exit observation. */
    private void installExitTrace(YHostedTargetContext context) {
        try {
            context.hook(System.class.getDeclaredMethod("exit", int.class), 0, call -> {
                if (enabled(context, "cmdTrace", false)) context.event("exit_probe");
                return call.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
        try {
            context.hook(Runtime.class.getDeclaredMethod("halt", int.class), 0, call -> {
                if (enabled(context, "cmdTrace", false)) context.event("exit_probe");
                return call.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
        try {
            context.hook(android.os.Process.class.getDeclaredMethod("killProcess", int.class), 0, call -> {
                if (enabled(context, "cmdTrace", false)) context.event("exit_probe");
                return call.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            context.event("hook_skipped");
        }
    }
}
