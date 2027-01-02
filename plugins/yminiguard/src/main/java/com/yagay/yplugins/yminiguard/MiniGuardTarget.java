package com.yagay.yplugins.yminiguard;

import android.content.ComponentName;
import android.content.Intent;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetPlugin;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Hosted system_server entry for YMiniGuard keep-alive, flexible-window, lock-screen and media hooks. */
public final class MiniGuardTarget implements YHostedTargetPlugin {
    private static final int PROCESS_STATE_TOP = 2;
    private static final Set<String> FLEXIBLE = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final Set<String> EDGE_HUNG = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final Set<String> RESUMED = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static volatile boolean screenLocked = false;
    private static volatile long lastReloadSeq = -1L;

    @Override
    public void attach(YHostedTargetContext context) {
        Map<String, String> config = context.config();
        if (!"true".equals(config.get("enabled"))) {
            context.event("guard_disabled");
            return;
        }
        Set<String> background = split(config.getOrDefault("background", ""));
        Set<String> foreground = split(config.getOrDefault("foreground", ""));
        Set<String> forceSupport = split(config.getOrDefault("force.support", ""));
        Set<String> targets = new LinkedHashSet<>(background);
        targets.addAll(foreground);
        boolean importanceTop = "true".equals(config.get("importance.top"));
        boolean hasResumed = "true".equals(config.get("has.resumed"));
        boolean blockRemoveKill = "true".equals(config.get("block.remove.kill"));
        boolean oemFlexible = !"false".equals(config.get("oem.flexible"));
        long seq = parseLong(config.get("reload.seq"), 0L);
        lastReloadSeq = seq;
        int installed = 0;
        if (!background.isEmpty()) installed += installBackgroundStopGuard(context, background, foreground);
        if (importanceTop && !targets.isEmpty()) installed += installImportanceHooks(context, targets, foreground);
        if (hasResumed && !targets.isEmpty()) installed += installResumedHook(context, targets, foreground);
        if (oemFlexible && (!forceSupport.isEmpty() || !foreground.isEmpty())) installed += installOplusFlexibleWindowHooks(context, forceSupport, foreground);
        if (oemFlexible && !foreground.isEmpty()) installed += installEdgeKeepaliveHooks(context, foreground);
        if (!foreground.isEmpty()) installed += installLockScreenHooks(context, foreground);
        if (blockRemoveKill && !foreground.isEmpty()) installed += installRemoveTaskGuard(context, foreground);
        if (!foreground.isEmpty()) installed += installMediaLaunchObserver(context, foreground);
        installed += installResumedObserver(context, targets);
        trace(context, "bootstrap", "guard_ready", "installed=" + installed + " seq=" + seq + " flexible=" + FLEXIBLE.size(), null);
        context.event("guard_ready");
    }

    private static boolean isProtectedForeground(String pkg, Set<String> foreground) {
        return pkg != null && foreground.contains(pkg) && (FLEXIBLE.contains(pkg) || (screenLocked && !FLEXIBLE.isEmpty()));
    }

    private static boolean isLockKeep(Map<String, String> config, String pkg) {
        if (!"true".equals(config.get("lock.keep")) || pkg == null) return false;
        Set<String> list = split(config.getOrDefault("lock.keep.packages", ""));
        return list.isEmpty() || list.contains(pkg);
    }

    private static int installBackgroundStopGuard(YHostedTargetContext context, Set<String> background, Set<String> foreground) {
        int installed = 0;
        Class<?> record = load(context.targetLoader(), "com.android.server.wm.ActivityRecord");
        if (record != null) {
            for (Method method : record.getDeclaredMethods()) {
                if (!"stopIfPossible".equals(method.getName()) || method.getReturnType() != void.class || method.getParameterCount() != 0) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Object activity = call.receiver();
                        String pkg = packageOf(activity);
                        boolean protectedFg = isProtectedForeground(pkg, foreground) && !finishing(activity);
                        if (pkg != null && (background.contains(pkg) || protectedFg) && !finishing(activity)) {
                            Object task = invokeNoArg(activity, "getTask");
                            if (task != null) {
                                invokeNoArg(activity, "resumeKeyDispatchingLocked");
                                context.event(protectedFg ? "flexible_stop_blocked" : "background_stop_blocked");
                                trace(context, "stop_guard", protectedFg ? "flexible_stop_blocked" : "background_stop_blocked", "pkg=" + pkg, null);
                                return null;
                            }
                        }
                        return call.proceed();
                    });
                    installed++;
                } catch (Throwable ignored) { }
            }
        }
        Class<?> ext = load(context.targetLoader(), "com.android.server.wm.ActivityTaskSupervisorExtImpl");
        if (ext != null) {
            for (Method method : ext.getDeclaredMethods()) {
                if (!"skipStopActivityWhenRemotePlaying".equals(method.getName()) || method.getReturnType() != boolean.class || method.getParameterCount() != 1) continue;
                if (!"com.android.server.wm.ActivityRecord".equals(method.getParameterTypes()[0].getName())) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Object activity = call.arguments().isEmpty() ? null : call.arguments().get(0);
                        String pkg = packageOf(activity);
                        if (pkg != null && (background.contains(pkg) || isProtectedForeground(pkg, foreground)) && !finishing(activity) && invokeNoArg(activity, "getTask") != null) {
                            context.event("oem_remote_stop_blocked");
                            return true;
                        }
                        return call.proceed();
                    });
                    installed++;
                } catch (Throwable ignored) { }
            }
        }
        context.event(installed > 0 ? "guard_hooked" : "guard_hook_unavailable");
        return installed;
    }

    private static int installImportanceHooks(YHostedTargetContext context, Set<String> targets, Set<String> foreground) {
        Class<?> ams = load(context.targetLoader(), "com.android.server.am.ActivityManagerService");
        if (ams == null) return 0;
        int installed = 0;
        for (Method method : ams.getDeclaredMethods()) {
            String name = method.getName();
            try {
                if ("getPackageProcessState".equals(name) && method.getReturnType() == int.class) {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Object first = call.arguments().isEmpty() ? null : call.arguments().get(0);
                        if (first instanceof String pkg && targets.contains(pkg) && (isProtectedForeground(pkg, foreground) || !foreground.contains(pkg))) {
                            context.event("importance_top_forced");
                            return PROCESS_STATE_TOP;
                        }
                        return call.proceed();
                    });
                    installed++;
                } else if ("getUidProcessState".equals(name) && method.getReturnType() == int.class) {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Object first = call.arguments().isEmpty() ? null : call.arguments().get(0);
                        if (first instanceof Integer uid && uid > 0) {
                            for (String pkg : packagesForUid(context.targetLoader(), uid)) {
                                if (targets.contains(pkg) && (isProtectedForeground(pkg, foreground) || !foreground.contains(pkg))) {
                                    context.event("importance_top_forced");
                                    return PROCESS_STATE_TOP;
                                }
                            }
                        }
                        return call.proceed();
                    });
                    installed++;
                } else if ("isAppForeground".equals(name) && method.getReturnType() == boolean.class && method.getParameterCount() == 1 && method.getParameterTypes()[0] == int.class) {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Object first = call.arguments().isEmpty() ? null : call.arguments().get(0);
                        if (first instanceof Integer uid && uid > 0) {
                            for (String pkg : packagesForUid(context.targetLoader(), uid)) {
                                if (targets.contains(pkg) && (isProtectedForeground(pkg, foreground) || !foreground.contains(pkg))) {
                                    context.event("foreground_forced");
                                    return true;
                                }
                            }
                        }
                        return call.proceed();
                    });
                    installed++;
                }
            } catch (Throwable ignored) { }
        }
        return installed;
    }

    private static int installResumedHook(YHostedTargetContext context, Set<String> targets, Set<String> foreground) {
        Class<?> atms = load(context.targetLoader(), "com.android.server.wm.ActivityTaskManagerService");
        if (atms == null) return 0;
        int installed = 0;
        for (Method method : atms.getDeclaredMethods()) {
            if (!"hasResumedActivity".equals(method.getName()) || method.getReturnType() != boolean.class || method.getParameterCount() != 1 || method.getParameterTypes()[0] != int.class) continue;
            try {
                method.setAccessible(true);
                context.hook(method, 0, call -> {
                    Object first = call.arguments().isEmpty() ? null : call.arguments().get(0);
                    if (first instanceof Integer uid && uid > 0) {
                        for (String pkg : packagesForUid(context.targetLoader(), uid)) {
                            if (targets.contains(pkg) && (isProtectedForeground(pkg, foreground) || !foreground.contains(pkg))) {
                                context.event("resumed_forced");
                                return true;
                            }
                        }
                    }
                    return call.proceed();
                });
                installed++;
            } catch (Throwable ignored) { }
        }
        return installed;
    }

    private static int installOplusFlexibleWindowHooks(YHostedTargetContext context, Set<String> forceSupport, Set<String> foreground) {
        ClassLoader loader = context.targetLoader();
        int installed = 0;
        Class<?> utils = load(loader, "com.android.server.wm.FlexibleWindowUtils");
        if (utils != null) {
            for (Method method : utils.getDeclaredMethods()) {
                if (method.getReturnType() != boolean.class || installed >= 16) continue;
                String name = method.getName();
                boolean allow = "isSupportFlexibleWindow".equals(name);
                boolean deny = "isInFlexibleWindowBlackList".equals(name) || "isInMultiWindowFlexibleBlackList".equals(name)
                    || "isFlexibleTaskInPSBlackList".equals(name) || "isUnSupportCallerFlexibleWindow".equals(name);
                if (!allow && !deny) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        for (Object arg : call.arguments()) {
                            String pkg = packageOf(arg);
                            if (pkg != null && (forceSupport.contains(pkg) || foreground.contains(pkg))) {
                                context.event("guard_flexible_policy");
                                return allow;
                            }
                        }
                        return call.proceed();
                    });
                    installed++;
                } catch (Throwable ignored) { }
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
                        Set<String> pkgs = packagesIn(call.arguments());
                        if ("guard_flexible_vanished".equals(code)) {
                            for (String pkg : pkgs) { FLEXIBLE.remove(pkg); EDGE_HUNG.remove(pkg); }
                        } else {
                            FLEXIBLE.addAll(pkgs);
                            for (String pkg : pkgs) trace(context, "flexible", code, "pkg=" + pkg, null);
                        }
                        context.event(code);
                        return result;
                    });
                    installed++;
                } catch (Throwable ignored) { }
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
                        Set<String> pkgs = packagesIn(call.arguments());
                        FLEXIBLE.addAll(pkgs);
                        context.event("guard_flexible_event");
                        return result;
                    });
                    installed++;
                } catch (Throwable ignored) { }
            }
        }
        Class<?> handle = load(loader, "com.android.server.wm.FloatHandleController");
        if (handle != null) {
            for (Method method : handle.getDeclaredMethods()) {
                if (!"startActivityByFloatInfo".equals(method.getName())) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Object result = call.proceed();
                        Set<String> pkgs = packagesIn(call.arguments());
                        FLEXIBLE.addAll(pkgs);
                        context.event("guard_float_handle");
                        trace(context, "float_handle", "startActivityByFloatInfo", "pkgs=" + pkgs, null);
                        return result;
                    });
                    installed++;
                } catch (Throwable ignored) { }
            }
        }
        Class<?> zoom = load(loader, "com.android.server.wm.OplusZoomWindowConfig");
        if (zoom != null) {
            for (Method method : zoom.getDeclaredMethods()) {
                if (!"isSupportZoomMode".equals(method.getName()) || method.getReturnType() != boolean.class) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        for (Object arg : call.arguments()) {
                            String pkg = packageOf(arg);
                            if (pkg != null && forceSupport.contains(pkg)) return true;
                        }
                        return call.proceed();
                    });
                    installed++;
                } catch (Throwable ignored) { }
            }
        }
        if (installed > 0) context.event("guard_flexible_hooked");
        return installed;
    }

    private static int installEdgeKeepaliveHooks(YHostedTargetContext context, Set<String> foreground) {
        ClassLoader loader = context.targetLoader();
        int installed = 0;
        Class<?> taskFragment = load(loader, "com.android.server.wm.TaskFragment");
        if (taskFragment != null) {
            for (Method method : taskFragment.getDeclaredMethods()) {
                if ("startPausing".equals(method.getName()) && method.getReturnType() == boolean.class) {
                    try {
                        method.setAccessible(true);
                        context.hook(method, 0, call -> {
                            Object receiver = call.receiver();
                            String pkg = packageFromObject(receiver);
                            if (pkg == null) pkg = packageOf(call.arguments().isEmpty() ? null : call.arguments().get(0));
                            String reason = stringArg(call.arguments());
                            boolean edge = reason != null && (reason.contains("pauseInRecentsAnim") || reason.contains("edge") || reason.contains("minimize"));
                            if (pkg != null && foreground.contains(pkg) && (FLEXIBLE.contains(pkg) || edge) && (reason == null || edge || reason.contains("makeInvisible"))) {
                                EDGE_HUNG.add(pkg);
                                context.event("edge_pause_blocked");
                                trace(context, "edge", "edge_pause_blocked", "pkg=" + pkg + " reason=" + reason, null);
                                return false;
                            }
                            return call.proceed();
                        });
                        installed++;
                    } catch (Throwable ignored) { }
                }
            }
        }
        Class<?> taskExt = load(loader, "com.android.server.wm.TaskExtImpl");
        if (taskExt != null) {
            for (Method method : taskExt.getDeclaredMethods()) {
                if (!"moveTaskToBackForPanorama".equals(method.getName())) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        String pkg = packageFromObject(findTaskArg(call.arguments()));
                        if (pkg != null && foreground.contains(pkg) && (FLEXIBLE.contains(pkg) || EDGE_HUNG.contains(pkg))) {
                            context.event("edge_move_back_blocked");
                            trace(context, "edge", "edge_move_back_blocked", "pkg=" + pkg, null);
                            return null;
                        }
                        return call.proceed();
                    });
                    installed++;
                } catch (Throwable ignored) { }
            }
        }
        Class<?> display = load(loader, "com.android.server.wm.DisplayContent");
        if (display != null) {
            for (Method method : display.getDeclaredMethods()) {
                if (!"setFocusedApp".equals(method.getName()) || method.getParameterCount() < 1) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Object app = call.arguments().get(0);
                        String pkg = packageOf(app);
                        if (pkg != null && EDGE_HUNG.contains(pkg) && foreground.contains(pkg)) {
                            context.event("edge_focus_redirect");
                            return null;
                        }
                        return call.proceed();
                    });
                    installed++;
                } catch (Throwable ignored) { }
            }
        }
        return installed;
    }

    private static int installLockScreenHooks(YHostedTargetContext context, Set<String> foreground) {
        ClassLoader loader = context.targetLoader();
        int installed = 0;
        Class<?> keyguard = load(loader, "com.android.server.wm.KeyguardController");
        if (keyguard != null) {
            for (Method method : keyguard.getDeclaredMethods()) {
                if (!"setKeyguardShown".equals(method.getName()) || method.getReturnType() != void.class || method.getParameterCount() < 2) continue;
                if (method.getParameterTypes()[0] != int.class || method.getParameterTypes()[1] != boolean.class) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        boolean shown = Boolean.TRUE.equals(call.arguments().get(1));
                        screenLocked = shown;
                        context.event(shown ? "keyguard_prearm" : "keyguard_release");
                        trace(context, "lock", shown ? "keyguard_prearm" : "keyguard_release", "foreground=" + foreground + " flexible=" + FLEXIBLE, null);
                        return call.proceed();
                    });
                    installed++;
                } catch (Throwable ignored) { }
            }
        }
        Class<?> flexController = load(loader, "com.android.server.wm.FlexibleTaskController");
        if (flexController != null) {
            for (Method method : flexController.getDeclaredMethods()) {
                String name = method.getName();
                if (!"notifyKeyguardStateChanged".equals(name) && !"onScreenLockedChanged".equals(name)) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        boolean locked = anyBoolean(call.arguments());
                        if ("onScreenLockedChanged".equals(name) || locked) screenLocked = locked;
                        context.event(locked ? "lock_prearm" : "lock_release");
                        trace(context, "lock", locked ? "lock_prearm" : "lock_release", "method=" + name, null);
                        return call.proceed();
                    });
                    installed++;
                } catch (Throwable ignored) { }
            }
        }
        Class<?> taskFragment = load(loader, "com.android.server.wm.TaskFragment");
        if (taskFragment != null) {
            for (Method method : taskFragment.getDeclaredMethods()) {
                if ("sleepIfPossible".equals(method.getName()) && method.getReturnType() == boolean.class) {
                    try {
                        method.setAccessible(true);
                        context.hook(method, 0, call -> {
                            String pkg = packageFromObject(call.receiver());
                            if (pkg != null && isProtectedForeground(pkg, foreground) && isLockKeep(context.config(), pkg)) {
                                context.event("lock_sleep_blocked");
                                trace(context, "lock", "lock_sleep_blocked", "pkg=" + pkg, null);
                                return false;
                            }
                            return call.proceed();
                        });
                        installed++;
                    } catch (Throwable ignored) { }
                }
            }
        }
        Class<?> hans = load(loader, "com.android.server.hans.freeze.HansCGroup");
        if (hans != null) {
            for (Method method : hans.getDeclaredMethods()) {
                if (!"hansFreezeLocked".equals(method.getName()) || method.getReturnType() != boolean.class) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Set<String> pkgs = packagesIn(call.arguments());
                        for (String pkg : pkgs) if (isProtectedForeground(pkg, foreground) && isLockKeep(context.config(), pkg)) {
                            context.event("hans_freeze_blocked");
                            return false;
                        }
                        String pkg = packageFromObject(call.receiver());
                        if (isProtectedForeground(pkg, foreground) && isLockKeep(context.config(), pkg)) { context.event("hans_freeze_blocked"); return false; }
                        return call.proceed();
                    });
                    installed++;
                } catch (Throwable ignored) { }
            }
        }
        Class<?> optimizer = load(loader, "com.android.server.am.CachedAppOptimizer");
        if (optimizer != null) {
            for (Method method : optimizer.getDeclaredMethods()) {
                if (!"freezeAppAsyncInternalLSP".equals(method.getName())) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Set<String> pkgs = packagesIn(call.arguments());
                        for (String pkg : pkgs) if (isProtectedForeground(pkg, foreground) && isLockKeep(context.config(), pkg)) {
                            context.event("aosp_freeze_blocked");
                            return null;
                        }
                        return call.proceed();
                    });
                    installed++;
                } catch (Throwable ignored) { }
            }
        }
        Class<?> ams = load(loader, "com.android.server.am.ActivityManagerService");
        if (ams != null) {
            for (Method method : ams.getDeclaredMethods()) {
                if (!"doStopUidLocked".equals(method.getName())) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Set<String> pkgs = packagesIn(call.arguments());
                        if (pkgs.isEmpty()) {
                            Object uid = call.arguments().isEmpty() ? null : call.arguments().get(0);
                            if (uid instanceof Integer value && value > 0) pkgs = packagesForUid(context.targetLoader(), (Integer) uid);
                        }
                        for (String pkg : pkgs) if (isProtectedForeground(pkg, foreground) && isLockKeep(context.config(), pkg)) {
                            context.event("stop_uid_blocked");
                            return null;
                        }
                        return call.proceed();
                    });
                    installed++;
                } catch (Throwable ignored) { }
            }
        }
        return installed;
    }

    private static int installRemoveTaskGuard(YHostedTargetContext context, Set<String> foreground) {
        ClassLoader loader = context.targetLoader();
        int installed = 0;
        Class<?> atms = load(loader, "com.android.server.wm.ActivityTaskManagerService");
        if (atms != null) {
            for (Method method : atms.getDeclaredMethods()) {
                String name = method.getName();
                if (!name.contains("removeTask") || method.getReturnType() != boolean.class) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Set<String> pkgs = packagesIn(call.arguments());
                        for (String pkg : pkgs) if (isProtectedForeground(pkg, foreground) || (FLEXIBLE.contains(pkg) && foreground.contains(pkg))) {
                            context.event("remove_task_blocked");
                            trace(context, "remove_guard", "remove_task_blocked", "method=" + name + " pkg=" + pkg, null);
                            return true;
                        }
                        return call.proceed();
                    });
                    installed++;
                } catch (Throwable ignored) { }
            }
        }
        Class<?> ams = load(loader, "com.android.server.am.ActivityManagerService");
        if (ams != null) {
            for (Method method : ams.getDeclaredMethods()) {
                if (!"cleanUpRemovedTaskLocked".equals(method.getName())) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        for (String pkg : packagesIn(call.arguments())) if (isProtectedForeground(pkg, foreground) || (FLEXIBLE.contains(pkg) && foreground.contains(pkg))) {
                            context.event("remove_task_blocked");
                            return null;
                        }
                        return call.proceed();
                    });
                    installed++;
                } catch (Throwable ignored) { }
            }
        }
        return installed;
    }

    private static int installMediaLaunchObserver(YHostedTargetContext context, Set<String> foreground) {
        ClassLoader loader = context.targetLoader();
        int installed = 0;
        Class<?> starter = load(loader, "com.android.server.wm.ActivityStarter");
        if (starter != null) {
            for (Method method : starter.getDeclaredMethods()) {
                if (!"executeRequest".equals(method.getName()) || method.getReturnType() != int.class || method.getParameterCount() != 1) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        try {
                            Object request = call.arguments().get(0);
                            Intent intent = (Intent) fieldValue(request, "intent");
                            if (intent != null && intent.getComponent() != null && foreground.contains(intent.getComponent().getPackageName())) {
                                boolean main = Intent.ACTION_MAIN.equals(intent.getAction());
                                boolean launcher = intent.hasCategory(Intent.CATEGORY_LAUNCHER);
                                if (main && launcher) {
                                    context.event("media_launch_observed");
                                    trace(context, "media", "media_launch_observed", "pkg=" + intent.getComponent().getPackageName(), null);
                                }
                            }
                        } catch (Throwable ignored) { }
                        return call.proceed();
                    });
                    installed++;
                } catch (Throwable ignored) { }
            }
        }
        return installed;
    }

    private static int installResumedObserver(YHostedTargetContext context, Set<String> targets) {
        ClassLoader loader = context.targetLoader();
        Class<?> record = load(loader, "com.android.server.wm.ActivityRecord");
        if (record == null) return 0;
        int installed = 0;
        for (Method method : record.getDeclaredMethods()) {
            if (!"setState".equals(method.getName()) || method.getReturnType() != void.class || method.getParameterCount() < 1) continue;
            try {
                method.setAccessible(true);
                context.hook(method, 0, call -> {
                    Object result = call.proceed();
                    Object state = call.arguments().isEmpty() ? null : call.arguments().get(0);
                    if ("RESUMED".equals(String.valueOf(state))) {
                        String pkg = packageOf(call.receiver());
                        if (pkg != null && targets.contains(pkg)) {
                            RESUMED.add(pkg);
                            trace(context, "resumed", "activity_resumed", "pkg=" + pkg, null);
                        }
                    }
                    return result;
                });
                installed++;
            } catch (Throwable ignored) { }
        }
        return installed;
    }

    private static Set<String> packagesForUid(ClassLoader loader, int uid) {
        Set<String> out = new LinkedHashSet<>();
        try {
            Class<?> globals = Class.forName("android.app.AppGlobals", false, loader);
            Object manager = globals.getMethod("getPackageManager").invoke(null);
            Method getPackages = manager.getClass().getMethod("getPackagesForUid", int.class);
            Object value = getPackages.invoke(manager, uid);
            if (value instanceof String[] packages) for (String pkg : packages) if (pkg != null) out.add(pkg);
        } catch (Throwable ignored) { }
        return out;
    }

    private static Set<String> packagesIn(List<Object> args) {
        Set<String> out = new LinkedHashSet<>();
        if (args == null) return out;
        for (Object arg : args) collectPackages(arg, out, 0);
        return out;
    }

    private static void collectPackages(Object value, Set<String> out, int depth) {
        if (value == null || depth > 3) return;
        String pkg = packageOf(value);
        if (pkg != null && !pkg.isEmpty()) out.add(pkg);
        if (value instanceof Intent intent) {
            if (intent.getComponent() != null) out.add(intent.getComponent().getPackageName());
            return;
        }
        if (value instanceof String) return;
        for (String field : new String[]{"mActivityComponent", "topActivity", "baseActivity", "realActivity", "mIntent", "intent", "mTaskInfo", "taskInfo", "mActivityRecord", "activityRecord", "mTask", "task"}) {
            Object child = fieldValue(value, field);
            if (child != null && child != value) collectPackages(child, out, depth + 1);
        }
    }

    private static Object findTaskArg(List<Object> args) {
        if (args == null) return null;
        for (Object arg : args) {
            String pkg = packageFromObject(arg);
            if (pkg != null) return arg;
        }
        return args.isEmpty() ? null : args.get(0);
    }

    private static String stringArg(List<Object> args) {
        if (args == null) return null;
        for (Object arg : args) if (arg instanceof String text) return text;
        return null;
    }

    private static boolean anyBoolean(List<Object> args) {
        if (args == null) return false;
        for (Object arg : args) if (arg instanceof Boolean value) return value;
        return false;
    }

    private static String packageFromObject(Object value) {
        String pkg = packageOf(value);
        if (pkg != null) return pkg;
        Set<String> pkgs = new LinkedHashSet<>();
        collectPackages(value, pkgs, 0);
        return pkgs.isEmpty() ? null : pkgs.iterator().next();
    }

    private static String packageOf(Object value) {
        if (value == null) return null;
        if (value instanceof String text) return text.contains(".") && !text.contains(" ") ? text : null;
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
            } catch (Throwable ignored) { }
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
            } catch (Throwable ignored) { }
        }
        return null;
    }

    private static Class<?> load(ClassLoader loader, String name) {
        try { return Class.forName(name, false, loader); }
        catch (Throwable ignored) { return null; }
    }

    private static Set<String> split(String raw) {
        Set<String> out = new LinkedHashSet<>();
        for (String token : raw.split("[,;\\s]+")) if (!token.isEmpty()) out.add(token);
        return out;
    }

    private static long parseLong(String value, long fallback) {
        try { return value == null ? fallback : Long.parseLong(value.trim()); }
        catch (NumberFormatException ignored) { return fallback; }
    }

    private static void trace(YHostedTargetContext context, String type, String event, String detail, String stack) {
        try {
            android.util.Log.i("YGuardTrace", "{\"ts\":" + System.currentTimeMillis() + ",\"type\":\"" + type + "\",\"event\":\"" + event
                + "\",\"pkg\":\"" + context.targetPackage() + "\",\"detail\":\"" + (detail == null ? "" : detail.replace("\"", "'")) + "\"}");
        } catch (Throwable ignored) { }
    }
}
