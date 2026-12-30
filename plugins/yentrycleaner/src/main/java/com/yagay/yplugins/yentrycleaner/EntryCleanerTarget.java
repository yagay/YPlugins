package com.yagay.yplugins.yentrycleaner;

import android.content.Intent;
import android.content.pm.ResolveInfo;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetPlugin;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Hosted resolver entry for YEntryCleaner, ported from the YSuite YEntryCleanerModule query
 * filter. Hooks queryIntentActivities family methods in system_server (PackageManagerService
 * layers) and in resolver clients (ApplicationPackageManager), then hides, keeps or reorders
 * candidates according to the configured per-kind package rules. Fail-open: any error keeps the
 * original framework result.
 */
public final class EntryCleanerTarget implements YHostedTargetPlugin {
    private static final String[] QUERY_CLASSES = {
            "com.android.server.pm.PackageManagerService$IPackageManagerImpl",
            "com.android.server.pm.IPackageManagerImpl",
            "com.android.server.pm.PackageManagerService",
            "com.android.server.pm.ComputerEngine",
            "com.android.server.pm.ComputerLocked",
            "android.app.ApplicationPackageManager"
    };
    private static final Set<String> QUERY_METHODS = Set.of(
            "queryIntentActivities", "queryIntentActivitiesAsUser", "queryIntentActivitiesInternal");
    private static final Set<String> KIND_NAMES = Set.of("share", "multiShare", "open", "browser", "text");

    @Override
    public void attach(YHostedTargetContext context) {
        if (!"true".equals(context.config().get("enabled"))) {
            context.event("entry_cleaner_disabled");
            return;
        }
        Map<String, String> config = context.config();
        int guardInstalled = 0;
        if ("true".equals(config.get("state.guard"))) {
            guardInstalled = ComponentStateGuard.install(context, config);
        }
        EntryFilterPolicy.Rule rule = rule(context);
        if ("all".equals(rule.mode) && rule.hidden.isEmpty() && context.config().getOrDefault("context.rules", "").isBlank()) {
            context.event(guardInstalled > 0 ? "entry_state_guard_ready" : "entry_cleaner_ready");
            return;
        }
        int installed = 0;
        for (String className : QUERY_CLASSES) {
            Class<?> clazz;
            try {
                clazz = Class.forName(className, false, context.targetLoader());
            } catch (Throwable missing) {
                continue;
            }
            for (Method method : clazz.getDeclaredMethods()) {
                if (!QUERY_METHODS.contains(method.getName()) || !hasIntentParameter(method)) continue;
                String returnName = method.getReturnType().getName();
                boolean listResult = List.class.isAssignableFrom(method.getReturnType());
                boolean sliceResult = "android.content.pm.ParceledListSlice".equals(returnName);
                if (!listResult && !sliceResult) continue;
                if (installed >= 24) break;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Object original = call.proceed();
                        try {
                            return filter(context, call.arguments(), original);
                        } catch (Throwable failure) {
                            return original;
                        }
                    });
                    installed++;
                } catch (Throwable ignored) {
                    // Optional method signature on this ROM.
                }
            }
        }
        context.event(installed > 0 || guardInstalled > 0 ? "entry_cleaner_hooked" : "entry_cleaner_unavailable");
    }

    private static boolean hasIntentParameter(Method method) {
        for (Class<?> type : method.getParameterTypes()) if (Intent.class.isAssignableFrom(type)) return true;
        return false;
    }

    private static EntryFilterPolicy.Rule ruleFor(YHostedTargetContext context, String kind, Intent intent) {
        EntryFilterPolicy.Rule base = rule(context);
        String raw = context.config().getOrDefault("context.rules", "");
        if (raw.isBlank()) return base;
        String host = intent.getData() != null ? intent.getData().getHost() : null;
        String mime = intent.getType() != null ? intent.getType().split(";", 2)[0].trim() : null;
        String path = intent.getData() != null ? intent.getData().getPath() : null;
        for (String line : raw.split("\n")) {
            String[] parts = line.trim().split("\\|", 4);
            if (parts.length < 4) continue;
            String ruleKind = parts[0].trim();
            if (!kind.equals(ruleKind)) continue;
            String match = parts[1].trim();
            if (match.isEmpty()) continue;
            boolean hit = false;
            if ("browser".equals(kind) && host != null) {
                hit = host.equalsIgnoreCase(match) || host.toLowerCase(java.util.Locale.ROOT).endsWith("." + match.toLowerCase(java.util.Locale.ROOT));
            } else if (mime != null && mime.equalsIgnoreCase(match)) {
                hit = true;
            } else if (path != null && match.startsWith(".") && path.toLowerCase(java.util.Locale.ROOT).endsWith(match.toLowerCase(java.util.Locale.ROOT))) {
                hit = true;
            }
            if (!hit) continue;
            String mode = parts[2].trim();
            if (!mode.equals("hide") && !mode.equals("only") && !mode.equals("all")) continue;
            List<String> packages = splitList(parts[3]);
            Map<String, List<String>> selected = new HashMap<>(base.selected);
            selected.put(kind, packages);
            return new EntryFilterPolicy.Rule(mode, base.hidden, selected);
        }
        return base;
    }

    private static EntryFilterPolicy.Rule rule(YHostedTargetContext context) {
        Map<String, String> config = context.config();
        String mode = config.getOrDefault("mode", "hide");
        Set<String> hidden = splitSet(config.getOrDefault("hidden.packages", ""));
        Map<String, List<String>> selected = new HashMap<>();
        for (String kind : KIND_NAMES) selected.put(kind, splitList(config.getOrDefault("list." + kind, "")));
        return new EntryFilterPolicy.Rule(mode, hidden, selected);
    }

    private static Set<String> splitSet(String raw) {
        Set<String> out = new LinkedHashSet<>();
        for (String token : raw.split("[,;\\s]+")) if (!token.isEmpty()) out.add(token);
        return out;
    }

    private static List<String> splitList(String raw) {
        List<String> out = new ArrayList<>();
        for (String token : raw.split("[,;\\s]+")) if (!token.isEmpty()) out.add(token);
        return out;
    }

    private static Object filter(YHostedTargetContext context, List<Object> arguments, Object original) throws Exception {
        if (original == null) return null;
        Intent intent = null;
        for (Object argument : arguments) {
            if (argument instanceof Intent value) {
                intent = value;
                break;
            }
        }
        if (intent == null) return original;
        Intent effective = intent.getSelector() != null ? intent.getSelector() : intent;
        boolean multiple = "android.intent.action.SEND_MULTIPLE".equals(effective.getAction());
        String scheme = effective.getData() != null ? effective.getData().getScheme() : null;
        String kind = EntryFilterPolicy.kindOf(effective.getAction(), scheme, multiple);
        if (kind == null) return original;
        List<?> items = listOf(original);
        if (items == null || items.isEmpty()) return original;
        List<String> packages = new ArrayList<>(items.size());
        for (Object item : items) packages.add(packageOf(item));
        EntryFilterPolicy.Rule rule = ruleFor(context, kind, effective);
        List<Integer> keep = EntryFilterPolicy.apply(packages, kind, rule);
        boolean unchanged = keep.size() == items.size();
        if (unchanged) {
            for (int i = 0; i < keep.size(); i++) {
                if (keep.get(i) != i) {
                    unchanged = false;
                    break;
                }
            }
        }
        if (unchanged) return original;
        List<Object> filtered = new ArrayList<>(keep.size());
        for (int index : keep) filtered.add(items.get(index));
        Object rebuilt = rebuild(original, filtered);
        if (rebuilt != null) context.event("entry_filtered");
        return rebuilt == null ? original : rebuilt;
    }

    private static String packageOf(Object item) {
        if (item instanceof ResolveInfo info) {
            return info.activityInfo != null ? info.activityInfo.packageName : null;
        }
        return null;
    }

    private static List<?> listOf(Object original) {
        if (original instanceof List<?> list) return list;
        try {
            Method getList = original.getClass().getDeclaredMethod("getList");
            getList.setAccessible(true);
            Object value = getList.invoke(original);
            return value instanceof List<?> list ? list : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object rebuild(Object original, List<Object> filtered) {
        if (original instanceof List<?>) return filtered;
        try {
            Constructor<?> constructor = original.getClass().getDeclaredConstructor(List.class);
            constructor.setAccessible(true);
            return constructor.newInstance(filtered);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
