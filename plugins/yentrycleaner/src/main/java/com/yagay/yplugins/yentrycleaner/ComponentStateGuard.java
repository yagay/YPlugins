package com.yagay.yplugins.yentrycleaner;

import android.content.ComponentName;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Process;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * system_server guard ported from YSuite ComponentStateGuardModule.
 *
 * Some apps re-enable their own manifest components during startup. Android permits an app to
 * change components running under its own UID, so a one-shot Root `pm disable` is not durable.
 * This guard keeps YEntryCleaner's persisted disabled policy authoritative by rejecting attempts
 * from ordinary app UIDs to switch protected components back to DEFAULT or ENABLED.
 *
 * The protected set is supplied through bounded host target config keys (guard.0..guard.47),
 * never through remote Xposed preferences.
 */
public final class ComponentStateGuard {
    private static final String[] PMS_CLASSES = {
            "com.android.server.pm.PackageManagerService$IPackageManagerImpl",
            "com.android.server.pm.IPackageManagerImpl",
            "com.android.server.pm.PackageManagerService"
    };
    private static final int MAX_GUARDED = 48;

    private ComponentStateGuard() {}

    public static int install(YHostedTargetContext context, Map<String, String> config) {
        Set<String> protectedKeys = protectedKeys(config);
        if (protectedKeys.isEmpty()) return 0;
        int installed = 0;
        for (String className : PMS_CLASSES) {
            Class<?> clazz;
            try {
                clazz = Class.forName(className, false, context.targetLoader());
            } catch (Throwable missing) {
                continue;
            }
            for (Class<?> current = clazz; current != null; current = current.getSuperclass()) {
                for (Method method : current.getDeclaredMethods()) {
                    if ("setComponentEnabledSetting".equals(method.getName())) {
                        if (installSingle(context, method, protectedKeys)) installed++;
                    } else if ("setComponentEnabledSettings".equals(method.getName())) {
                        if (installBatch(context, method, protectedKeys)) installed++;
                    }
                    if (installed >= 16) return installed;
                }
            }
        }
        return installed;
    }

    private static Set<String> protectedKeys(Map<String, String> config) {
        Set<String> out = new HashSet<>();
        int count = Math.min(MAX_GUARDED, parseInt(config.get("guard.count"), 0));
        for (int i = 0; i < count; i++) {
            String key = config.get("guard." + i);
            if (key != null && key.matches("[0-9]+\\|[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+\\|[A-Za-z_$][A-Za-z0-9_.$]*")) {
                out.add(key);
            }
        }
        return out;
    }

    private static int parseInt(String value, int fallback) {
        if (value == null) return fallback;
        try { return Integer.parseInt(value.trim()); } catch (NumberFormatException bad) { return fallback; }
    }

    private static boolean installSingle(YHostedTargetContext context, Method method, Set<String> protectedKeys) {
        Class<?>[] types = method.getParameterTypes();
        int componentIndex = indexOfAssignable(types, ComponentName.class);
        if (componentIndex < 0) return false;
        int stateIndex = componentIndex + 1;
        if (stateIndex >= types.length || types[stateIndex] != int.class) return false;
        int userIndex = lastIndexOf(types, int.class);
        if (userIndex < 0) return false;
        try {
            method.setAccessible(true);
            context.hook(method, 0, call -> {
                if (Binder.getCallingUid() < Process.FIRST_APPLICATION_UID) return call.proceed();
                List<Object> args = call.arguments();
                ComponentName component = arg(args, componentIndex, ComponentName.class);
                Integer state = arg(args, stateIndex, Integer.class);
                Integer user = arg(args, userIndex, Integer.class);
                if (component != null && state != null && user != null
                        && isProtectedEnable(user, component, state, protectedKeys)) {
                    context.event("entry_state_guard_blocked");
                    return null;
                }
                return call.proceed();
            });
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean installBatch(YHostedTargetContext context, Method method, Set<String> protectedKeys) {
        Class<?>[] types = method.getParameterTypes();
        int listIndex = indexOfAssignable(types, List.class);
        if (listIndex < 0) return false;
        int userIndex = lastIndexOf(types, int.class);
        if (userIndex < 0) return false;
        try {
            method.setAccessible(true);
            context.hook(method, 0, call -> {
                if (Binder.getCallingUid() < Process.FIRST_APPLICATION_UID) return call.proceed();
                List<Object> args = call.arguments();
                Integer user = arg(args, userIndex, Integer.class);
                Object raw = args.size() > listIndex ? args.get(listIndex) : null;
                if (user == null || !(raw instanceof List<?> settings)) return call.proceed();
                List<Object> allowed = new ArrayList<>(settings.size());
                boolean blocked = false;
                for (Object setting : settings) {
                    ComponentName component = invoke(setting, "getComponentName", ComponentName.class);
                    Integer state = invoke(setting, "getEnabledState", Integer.class);
                    if (component != null && state != null && isProtectedEnable(user, component, state, protectedKeys)) {
                        blocked = true;
                    } else {
                        allowed.add(setting);
                    }
                }
                if (!blocked) return call.proceed();
                context.event("entry_state_guard_blocked");
                if (allowed.isEmpty()) return null;
                Object[] replacement = args.toArray();
                replacement[listIndex] = allowed;
                return call.proceed(replacement);
            });
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isProtectedEnable(int user, ComponentName component, int state, Set<String> protectedKeys) {
        if (state != PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                && state != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) return false;
        return protectedKeys.contains(user + "|" + component.getPackageName() + "|" + component.getClassName());
    }

    private static int indexOfAssignable(Class<?>[] types, Class<?> wanted) {
        for (int i = 0; i < types.length; i++) if (wanted.isAssignableFrom(types[i])) return i;
        return -1;
    }

    private static int lastIndexOf(Class<?>[] types, Class<?> wanted) {
        for (int i = types.length - 1; i >= 0; i--) if (types[i] == wanted) return i;
        return -1;
    }

    private static <T> T arg(List<Object> args, int index, Class<T> type) {
        return index < args.size() && type.isInstance(args.get(index)) ? type.cast(args.get(index)) : null;
    }

    private static <T> T invoke(Object target, String method, Class<T> type) {
        if (target == null) return null;
        try {
            Object value = target.getClass().getMethod(method).invoke(target);
            return type.isInstance(value) ? type.cast(value) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
