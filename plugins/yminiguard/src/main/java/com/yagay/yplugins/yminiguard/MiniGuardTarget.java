package com.yagay.yplugins.yminiguard;

import android.content.ComponentName;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetPlugin;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Hosted system_server entry for YMiniGuard, ported from the YSuite GuardModule keep-alive hooks:
 * background playback STOP suppression (ActivityRecord.stopIfPossible and the OxygenOS
 * skipStopActivityWhenRemotePlaying hook), package foreground importance and resumed-state
 * preservation. Every hook is fail-open and gated by live target config; OEM flexible-window and
 * audio hooks remain pending device-verified migration.
 */
public final class MiniGuardTarget implements YHostedTargetPlugin {
    private static final int PROCESS_STATE_TOP = 2;

    @Override
    public void attach(YHostedTargetContext context) {
        Map<String, String> config = context.config();
        if (!"true".equals(config.get("enabled"))) {
            context.event("guard_disabled");
            return;
        }
        Set<String> background = split(config.getOrDefault("background", ""));
        Set<String> foreground = split(config.getOrDefault("foreground", ""));
        Set<String> targets = new LinkedHashSet<>(background);
        targets.addAll(foreground);
        boolean importanceTop = "true".equals(config.get("importance.top"));
        boolean hasResumed = "true".equals(config.get("has.resumed"));
        Set<String> forceSupport = split(config.getOrDefault("force.support", ""));
        if (!background.isEmpty()) installBackgroundStopGuard(context, background);
        if (importanceTop && !targets.isEmpty()) installImportanceHooks(context, targets);
        if (hasResumed && !targets.isEmpty()) installResumedHook(context, targets);
        if (!forceSupport.isEmpty() && !"false".equals(config.get("oem.flexible"))) {
            installOplusFlexibleWindowHooks(context, forceSupport);
        }
        context.event("guard_ready");
    }

    private static void installBackgroundStopGuard(YHostedTargetContext context, Set<String> background) {
        int installed = 0;
        Class<?> record = load(context.targetLoader(), "com.android.server.wm.ActivityRecord");
        if (record != null) {
            for (Method method : record.getDeclaredMethods()) {
                if (!"stopIfPossible".equals(method.getName()) || method.getReturnType() != void.class
                        || method.getParameterCount() != 0) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Object activity = call.receiver();
                        String pkg = packageOf(activity);
                        if (pkg != null && background.contains(pkg) && !finishing(activity)) {
                            Object task = invokeNoArg(activity, "getTask");
                            if (task != null) {
                                invokeNoArg(activity, "resumeKeyDispatchingLocked");
                                context.event("background_stop_blocked");
                                return null;
                            }
                        }
                        return call.proceed();
                    });
                    installed++;
                } catch (Throwable ignored) {
                    // Signature differs on this ROM.
                }
            }
        }
        Class<?> ext = load(context.targetLoader(), "com.android.server.wm.ActivityTaskSupervisorExtImpl");
        if (ext != null) {
            for (Method method : ext.getDeclaredMethods()) {
                if (!"skipStopActivityWhenRemotePlaying".equals(method.getName())
                        || method.getReturnType() != boolean.class || method.getParameterCount() != 1) continue;
                if (!"com.android.server.wm.ActivityRecord".equals(method.getParameterTypes()[0].getName())) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Object activity = call.arguments().isEmpty() ? null : call.arguments().get(0);
                        String pkg = packageOf(activity);
                        if (pkg != null && background.contains(pkg) && !finishing(activity)
                                && invokeNoArg(activity, "getTask") != null) {
                            context.event("oem_remote_stop_blocked");
                            return true;
                        }
                        return call.proceed();
                    });
                    installed++;
                } catch (Throwable ignored) {
                }
            }
        }
        context.event(installed > 0 ? "guard_hooked" : "guard_hook_unavailable");
    }

    private static void installImportanceHooks(YHostedTargetContext context, Set<String> targets) {
        Class<?> ams = load(context.targetLoader(), "com.android.server.am.ActivityManagerService");
        if (ams == null) return;
        for (Method method : ams.getDeclaredMethods()) {
            String name = method.getName();
            try {
                if ("getPackageProcessState".equals(name) && method.getReturnType() == int.class) {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Object first = call.arguments().isEmpty() ? null : call.arguments().get(0);
                        if (first instanceof String pkg && targets.contains(pkg)) {
                            context.event("importance_top_forced");
                            return PROCESS_STATE_TOP;
                        }
                        return call.proceed();
                    });
                } else if ("isAppForeground".equals(name) && method.getReturnType() == boolean.class
                        && method.getParameterCount() == 1 && method.getParameterTypes()[0] == int.class) {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Object first = call.arguments().isEmpty() ? null : call.arguments().get(0);
                        if (first instanceof Integer uid && uid > 0) {
                            for (String pkg : packagesForUid(context.targetLoader(), uid)) {
                                if (targets.contains(pkg)) {
                                    context.event("foreground_forced");
                                    return true;
                                }
                            }
                        }
                        return call.proceed();
                    });
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void installResumedHook(YHostedTargetContext context, Set<String> targets) {
        Class<?> atms = load(context.targetLoader(), "com.android.server.wm.ActivityTaskManagerService");
        if (atms == null) return;
        for (Method method : atms.getDeclaredMethods()) {
            if (!"hasResumedActivity".equals(method.getName()) || method.getReturnType() != boolean.class
                    || method.getParameterCount() != 1 || method.getParameterTypes()[0] != int.class) continue;
            try {
                method.setAccessible(true);
                context.hook(method, 0, call -> {
                    Object first = call.arguments().isEmpty() ? null : call.arguments().get(0);
                    if (first instanceof Integer uid && uid > 0) {
                        for (String pkg : packagesForUid(context.targetLoader(), uid)) {
                            if (targets.contains(pkg)) {
                                context.event("resumed_forced");
                                return true;
                            }
                        }
                    }
                    return call.proceed();
                });
            } catch (Throwable ignored) {
            }
        }
    }

    /** OEM OPlus flexible-window blacklist bypass and task-event observation, fail-open. */
    private static void installOplusFlexibleWindowHooks(YHostedTargetContext context, Set<String> forceSupport) {
        ClassLoader loader = context.targetLoader();
        int installed = 0;
        Class<?> utils = load(loader, "com.android.server.wm.FlexibleWindowUtils");
        if (utils != null) {
            for (Method method : utils.getDeclaredMethods()) {
                if (method.getReturnType() != boolean.class || installed >= 16) continue;
                String name = method.getName();
                boolean allow = "isSupportFlexibleWindow".equals(name);
                boolean deny = "isInFlexibleWindowBlackList".equals(name)
                        || "isInMultiWindowFlexibleBlackList".equals(name)
                        || "isFlexibleTaskInPSBlackList".equals(name)
                        || "isUnSupportCallerFlexibleWindow".equals(name);
                if (!allow && !deny) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        for (Object arg : call.arguments()) {
                            String pkg = packageOf(arg);
                            if (pkg != null && forceSupport.contains(pkg)) {
                                context.event("guard_flexible_policy");
                                return allow;
                            }
                        }
                        return call.proceed();
                    });
                    installed++;
                } catch (Throwable ignored) {
                }
            }
        }
        Class<?> service = load(loader, "com.android.server.wm.FlexibleWindowManagerService");
        if (service != null) {
            for (Method method : service.getDeclaredMethods()) {
                String name = method.getName();
                String code;
                if ("onFlexibleWindowTaskAppeared".equals(name)) code = "guard_flexible_appeared";
                else if ("onFlexibleWindowTaskInfoChanged".equals(name)) code = "guard_flexible_changed";
                else if ("onFlexibleWindowTaskVanished".equals(name)) code = "guard_flexible_vanished";
                else continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Object result = call.proceed();
                        context.event(code);
                        return result;
                    });
                    installed++;
                } catch (Throwable ignored) {
                }
            }
        }
        Class<?> controller = load(loader, "com.android.server.wm.FlexibleTaskController");
        if (controller != null) {
            for (Method method : controller.getDeclaredMethods()) {
                if (!"notifyFlexibleTaskEvent".equals(method.getName())) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Object result = call.proceed();
                        context.event("guard_flexible_event");
                        return result;
                    });
                    installed++;
                } catch (Throwable ignored) {
                }
            }
        }
        if (installed > 0) context.event("guard_flexible_hooked");
    }

    private static Set<String> packagesForUid(ClassLoader loader, int uid) {
        Set<String> out = new LinkedHashSet<>();
        try {
            Class<?> globals = Class.forName("android.app.AppGlobals", false, loader);
            Object manager = globals.getMethod("getPackageManager").invoke(null);
            Method getPackages = manager.getClass().getMethod("getPackagesForUid", int.class);
            Object value = getPackages.invoke(manager, uid);
            if (value instanceof String[] packages) {
                for (String pkg : packages) if (pkg != null) out.add(pkg);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static String packageOf(Object value) {
        if (value == null) return null;
        if (value instanceof String text) return text;
        if (value instanceof ComponentName component) return component.getPackageName();
        for (String field : new String[]{"packageName", "mPackageName"}) {
            Object candidate = fieldValue(value, field);
            if (candidate instanceof String text && !text.isEmpty()) return text;
        }
        for (String field : new String[]{"mActivityComponent", "topActivity", "baseActivity", "realActivity"}) {
            Object candidate = fieldValue(value, field);
            if (candidate instanceof ComponentName component) return component.getPackageName();
        }
        return null;
    }

    private static boolean finishing(Object activity) {
        return Boolean.TRUE.equals(fieldValue(activity, "finishing"));
    }

    private static Object fieldValue(Object target, String name) {
        if (target == null) return null;
        for (Class<?> type = target.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Object invokeNoArg(Object target, String name) {
        if (target == null) return null;
        for (Class<?> type = target.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            try {
                Method method = type.getDeclaredMethod(name);
                method.setAccessible(true);
                return method.invoke(target);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Class<?> load(ClassLoader loader, String name) {
        try {
            return Class.forName(name, false, loader);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Set<String> split(String raw) {
        Set<String> out = new LinkedHashSet<>();
        for (String token : raw.split("[,;\\s]+")) if (!token.isEmpty()) out.add(token);
        return out;
    }
}
