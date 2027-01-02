package com.yagay.yplugins.yentrycleaner;

import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Read-only discovery of Quick Settings tiles, shortcuts and widgets ported from YSuite RootComponentCatalog. */
public final class EntryComponentCatalog {
    public record Entry(String kind, String pkg, String cls, String label, boolean enabled) {}

    public record Category(String key, String titleZh, String titleEn, Intent intent) {}

    private EntryComponentCatalog() {}

    public static List<Category> categories() {
        List<Category> out = new ArrayList<>();
        out.add(new Category("browser", "浏览器", "Browser", new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://example.com/"))));
        out.add(new Category("pdf", "PDF 文档", "PDF", mime("application/pdf")));
        out.add(new Category("word", "Word 文档", "Word", mime("application/msword")));
        out.add(new Category("excel", "Excel 表格", "Excel", mime("application/vnd.ms-excel")));
        out.add(new Category("ppt", "PowerPoint 演示", "PowerPoint", mime("application/vnd.ms-powerpoint")));
        out.add(new Category("image", "图片", "Image", mime("image/*")));
        out.add(new Category("video", "视频", "Video", mime("video/*")));
        out.add(new Category("audio", "音频", "Audio", mime("audio/*")));
        out.add(new Category("text", "文本", "Text", mime("text/plain")));
        out.add(new Category("apk", "安装包", "APK", mime("application/vnd.android.package-archive")));
        out.add(new Category("archive", "压缩包", "Archive", mime("application/zip")));
        out.add(new Category("mailto", "邮件", "Mail", new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("mailto:test@example.com"))));
        out.add(new Category("tel", "电话", "Dialer", new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("tel:10086"))));
        out.add(new Category("sms", "短信", "SMS", new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("sms:10086"))));
        out.add(new Category("geo", "地图", "Maps", new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("geo:39.9,116.4"))));
        out.add(new Category("magnet", "磁力链接", "Magnet", new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567"))));
        return out;
    }

    private static Intent mime(String type) {
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(android.net.Uri.parse("content://com.example.document"), type);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        return intent;
    }

    public static List<String[]> resolveCategory(Context context, Category category, int limit) {
        List<String[]> out = new ArrayList<>();
        try {
            PackageManager pm = context.getPackageManager();
            List<ResolveInfo> resolved = pm.queryIntentActivities(category.intent(), PackageManager.MATCH_DEFAULT_ONLY);
            Map<String, String> seen = new LinkedHashMap<>();
            for (ResolveInfo info : resolved) {
                if (info.activityInfo == null) continue;
                String pkg = info.activityInfo.packageName;
                if (seen.containsKey(pkg)) continue;
                String label;
                try { label = info.loadLabel(pm).toString(); } catch (Throwable ignored) { label = pkg; }
                seen.put(pkg, label);
                out.add(new String[]{label, pkg});
                if (out.size() >= limit) break;
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static int flags() {
        int flags = PackageManager.MATCH_DISABLED_COMPONENTS | PackageManager.GET_META_DATA;
        if (Build.VERSION.SDK_INT >= 24) flags |= PackageManager.MATCH_ALL;
        return flags;
    }

    public static List<Entry> scan(Context context, String query, int limit) {
        Map<String, Entry> out = new LinkedHashMap<>();
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        PackageManager pm = context.getPackageManager();
        int flags = flags();
        collect(out, pm, new Intent("android.service.quicksettings.action.QS_TILE"), flags, "tile", q);
        collect(out, pm, new Intent(Intent.ACTION_CREATE_SHORTCUT), flags, "shortcut", q);
        try {
            List<ResolveInfo> widgets = pm.queryBroadcastReceivers(new Intent("android.appwidget.action.APPWIDGET_UPDATE"), flags);
            for (ResolveInfo info : widgets) {
                if (info.activityInfo == null) continue;
                add(out, "widget", info.activityInfo.packageName, info.activityInfo.name,
                    label(pm, info), info.activityInfo.enabled, q, limit);
            }
        } catch (Throwable ignored) {}
        try {
            AppWidgetManager manager = AppWidgetManager.getInstance(context);
            List<AppWidgetProviderInfo> providers = manager == null ? null : manager.getInstalledProviders();
            if (providers != null) {
                for (AppWidgetProviderInfo provider : providers) {
                    if (provider == null || provider.provider == null) continue;
                    ComponentName cn = provider.provider;
                    boolean enabled = pm.getComponentEnabledSetting(cn) != android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
                    String label = provider.loadLabel(pm) == null ? cn.getClassName() : provider.loadLabel(pm).toString();
                    add(out, "widget", cn.getPackageName(), cn.getClassName(), label, enabled, q, limit);
                }
            }
        } catch (Throwable ignored) {}
        try {
            LauncherApps launcher = context.getSystemService(LauncherApps.class);
            if (launcher != null) {
                LauncherApps.ShortcutQuery shortcutQuery = new LauncherApps.ShortcutQuery()
                    .setQueryFlags(LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC
                        | LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST
                        | LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED);
                List<android.content.pm.ShortcutInfo> shortcuts = launcher.getShortcuts(shortcutQuery, android.os.Process.myUserHandle());
                if (shortcuts != null) {
                    for (android.content.pm.ShortcutInfo shortcut : shortcuts) {
                        if (shortcut == null) continue;
                        String pkg = shortcut.getPackage();
                        String cls = shortcut.getActivity() != null ? shortcut.getActivity().getClassName() : shortcut.getId();
                        String label = shortcut.getShortLabel() != null ? shortcut.getShortLabel().toString() : shortcut.getLongLabel() != null ? shortcut.getLongLabel().toString() : cls;
                        add(out, "shortcut", pkg, cls, label, shortcut.isEnabled(), q, limit);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return out.values().stream().limit(limit).toList();
    }

    private static void collect(Map<String, Entry> out, PackageManager pm, Intent intent, int flags, String kind, String query) {
        try {
            List<ResolveInfo> resolved = pm.queryIntentServices(intent, flags);
            for (ResolveInfo info : resolved) {
                if (info.serviceInfo == null) continue;
                add(out, kind, info.serviceInfo.packageName, info.serviceInfo.name,
                    label(pm, info), info.serviceInfo.enabled, query, 300);
            }
        } catch (Throwable ignored) {}
        if ("shortcut".equals(kind)) {
            try {
                List<ResolveInfo> activities = pm.queryIntentActivities(intent, flags);
                for (ResolveInfo info : activities) {
                    if (info.activityInfo == null) continue;
                    add(out, kind, info.activityInfo.packageName, info.activityInfo.name,
                        label(pm, info), info.activityInfo.enabled, query, 300);
                }
            } catch (Throwable ignored) {}
        }
    }

    private static String label(PackageManager pm, ResolveInfo info) {
        try {
            CharSequence value = info.loadLabel(pm);
            if (value != null && value.length() > 0) return value.toString();
        } catch (Throwable ignored) {}
        return info.activityInfo != null ? info.activityInfo.name : info.serviceInfo != null ? info.serviceInfo.name : "";
    }

    private static void add(Map<String, Entry> out, String kind, String pkg, String cls, String label,
                            boolean enabled, String query, int limit) {
        if (out.size() >= limit) return;
        String key = kind + "|" + pkg + "|" + cls;
        if (out.containsKey(key)) return;
        if (!query.isEmpty()) {
            String haystack = (label + " " + pkg + " " + cls).toLowerCase(Locale.ROOT);
            if (!haystack.contains(query)) return;
        }
        out.put(key, new Entry(kind, pkg, cls, label == null || label.isEmpty() ? cls : label, enabled));
    }

    public static String kindLabel(String kind, boolean zh) {
        return switch (kind) {
            case "tile" -> zh ? "快捷设置磁贴" : "Quick Settings tile";
            case "shortcut" -> zh ? "快捷方式" : "Shortcut";
            case "widget" -> zh ? "小组件" : "Widget";
            default -> kind;
        };
    }

    public static ComponentName component(Entry entry) {
        return new ComponentName(entry.pkg(), entry.cls());
    }
}
