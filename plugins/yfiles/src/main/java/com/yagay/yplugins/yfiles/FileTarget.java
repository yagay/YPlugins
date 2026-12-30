package com.yagay.yplugins.yfiles;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetPlugin;
import java.lang.reflect.Method;
import java.util.Map;

/**
 * DocumentsUI default-sort and SAF picker intent patch, ported from the YSuite YFilesModule.
 * DocumentsUI remains the real picker and URI-grant owner; every hook fails open to the original
 * framework behaviour when a class, method or extra is unavailable.
 */
public final class FileTarget implements YHostedTargetPlugin {
    @Override
    public void attach(YHostedTargetContext context) {
        Map<String, String> config = context.config();
        if (!"true".equals(config.get("enabled"))) {
            context.event("file_disabled");
            return;
        }
        boolean documentsUi = looksLikeDocumentsUi(context.targetPackage()) || hasSortModel(context);
        if (documentsUi) installSortPatch(context, config);
        else installPickerPatch(context, config);
        context.event("file_target_ready");
    }

    private static boolean looksLikeDocumentsUi(String packageName) {
        if (packageName == null) return false;
        String normalized = packageName.toLowerCase(java.util.Locale.ROOT);
        return "com.android.documentsui".equals(packageName) || "com.google.android.documentsui".equals(packageName)
                || normalized.contains("documentsui") || normalized.endsWith(".documentsui");
    }

    private static boolean hasSortModel(YHostedTargetContext context) {
        try {
            Class.forName("com.android.documentsui.sorting.SortModel", false, context.targetLoader());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static int readSortConstant(Class<?> owner, String name, int inlinedValue) {
        try {
            return owner.getField(name).getInt(null);
        } catch (Throwable ignored) {
            return inlinedValue;
        }
    }

    private static Method findSortIdResolver(ClassLoader loader) {
        try {
            Class<?> config = Class.forName("com.android.documentsui.util.Material3Config", false, loader);
            return config.getMethod("getRes", int.class);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int resolveSortId(Method resolver, int id) {
        if (resolver == null) return id;
        try {
            Object value = resolver.invoke(null, id);
            return value instanceof Integer resolved ? resolved : id;
        } catch (Throwable ignored) {
            return id;
        }
    }

    private static int sortIdFor(String sort, int name, int date, int size, int type) {
        switch (sort == null ? "system" : sort) {
            case "name": return name;
            case "date": return date;
            case "size": return size;
            case "type": return type;
            default: return 0;
        }
    }

    private static void installSortPatch(YHostedTargetContext context, Map<String, String> config) {
        try {
            ClassLoader loader = context.targetLoader();
            Class<?> sortModel = Class.forName("com.android.documentsui.sorting.SortModel", false, loader);
            Method setDefaultDimension = sortModel.getDeclaredMethod("setDefaultDimension", int.class);
            int sortName = readSortConstant(sortModel, "SORT_DIMENSION_ID_TITLE", android.R.id.title);
            int sortDate = sortModel.getField("SORT_DIMENSION_ID_DATE").getInt(null);
            int sortSize = sortModel.getField("SORT_DIMENSION_ID_SIZE").getInt(null);
            int sortType = sortModel.getField("SORT_DIMENSION_ID_FILE_TYPE").getInt(null);
            Method resolver = findSortIdResolver(loader);
            setDefaultDimension.setAccessible(true);
            context.hook(setDefaultDimension, 0, call -> {
                int target = sortIdFor(config.getOrDefault("sort", "system"), sortName, sortDate, sortSize, sortType);
                if (target == 0) return call.proceed();
                return call.proceed(new Object[]{resolveSortId(resolver, target)});
            });
            try {
                Class<?> dimension = Class.forName("com.android.documentsui.sorting.SortDimension", false, loader);
                Method getDirection = dimension.getDeclaredMethod("getDefaultSortDirection");
                Method getId = dimension.getDeclaredMethod("getId");
                int ascending = readSortConstant(dimension, "SORT_DIRECTION_ASCENDING", 1);
                int descending = readSortConstant(dimension, "SORT_DIRECTION_DESCENDING", 2);
                getDirection.setAccessible(true);
                context.hook(getDirection, 0, call -> {
                    String direction = config.getOrDefault("direction", "system");
                    if (!"ascending".equals(direction) && !"descending".equals(direction)) return call.proceed();
                    int selectedId = sortIdFor(config.getOrDefault("sort", "system"), sortName, sortDate, sortSize, sortType);
                    Object instance = call.receiver();
                    if (selectedId == 0 || instance == null) return call.proceed();
                    int resolved = resolveSortId(resolver, selectedId);
                    Object id = getId.invoke(instance);
                    if (!Integer.valueOf(resolved).equals(id)) return call.proceed();
                    return "ascending".equals(direction) ? ascending : descending;
                });
            } catch (Throwable ignored) {
                // Direction hook is optional; sort dimension alone still applies.
            }
            context.event("file_sort_patched");
        } catch (Throwable ignored) {
            context.event("file_sort_skipped");
        }
    }

    private static void installPickerPatch(YHostedTargetContext context, Map<String, String> config) {
        int installed = 0;
        try {
            installed += hookActivity(context, config, Activity.class.getDeclaredMethod("startActivity", Intent.class));
            installed += hookActivity(context, config, Activity.class.getDeclaredMethod("startActivity", Intent.class, Bundle.class));
            installed += hookActivity(context, config, Activity.class.getDeclaredMethod("startActivityForResult", Intent.class, int.class));
            installed += hookActivity(context, config, Activity.class.getDeclaredMethod("startActivityForResult", Intent.class, int.class, Bundle.class));
        } catch (Throwable ignored) {
            // Individual signatures may be absent on some ROMs.
        }
        context.event(installed > 0 ? "file_picker_patched" : "file_picker_skipped");
    }

    private static int hookActivity(YHostedTargetContext context, Map<String, String> config, Method method) {
        try {
            method.setAccessible(true);
            context.hook(method, 0, call -> {
                try {
                    Object arg = call.arguments().isEmpty() ? null : call.arguments().get(0);
                    if (arg instanceof Intent intent) patchIntent(intent, config);
                } catch (Throwable ignored) {
                    // Fail-open: use the original intent.
                }
                return call.proceed();
            });
            return 1;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static void patchIntent(Intent intent, Map<String, String> config) {
        String action = intent.getAction();
        boolean openDocument = Intent.ACTION_OPEN_DOCUMENT.equals(action);
        boolean getContent = Intent.ACTION_GET_CONTENT.equals(action);
        boolean tree = Intent.ACTION_OPEN_DOCUMENT_TREE.equals(action);
        boolean create = Intent.ACTION_CREATE_DOCUMENT.equals(action);
        if (!openDocument && !getContent && !tree && !create) return;
        if ("true".equals(config.get("localOnly"))) intent.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
        if ((openDocument || getContent) && "true".equals(config.get("allowMultiple"))) {
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        }
        String initial = config.getOrDefault("initialUri", "");
        if ((openDocument || tree || create) && !initial.isBlank()) {
            try {
                Uri uri = Uri.parse(initial);
                if ("content".equalsIgnoreCase(uri.getScheme())) {
                    intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, uri);
                }
            } catch (Throwable ignored) {
                // Invalid initial URI keeps the system default.
            }
        }
    }
}
