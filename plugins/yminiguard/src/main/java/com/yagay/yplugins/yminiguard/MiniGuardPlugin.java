package com.yagay.yplugins.yminiguard;

import android.content.Context;
import android.view.View;
import com.yagay.common.YHostedViews;
import com.yagay.common.sdk.YCommon;
import com.yagay.common.sdk.concurrent.YTaskScope;
import com.yagay.common.sdk.config.YConfigStore;
import com.yagay.common.sdk.plugin.YPluginProtocol;
import com.yagay.common.sdk.plugin.hosted.YHostedPlugin;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetSpec;
import com.yagay.common.sdk.plugin.hosted.YHostedPluginAccess;
import com.yagay.common.services.hosted.YHostedServices;
import java.util.*;

/** Hosted YMiniGuard configuration plugin. system_server scope is strictly opt-in. */
public final class MiniGuardPlugin implements YHostedPlugin {
    private static final int MAX_LIST_LEN = 1024;
    private YHostedServices services;
    private YConfigStore config;
    private YTaskScope worker;
    private volatile AutoCloseable mediaFeed;
    private final Set<String> observedMediaPackages = Collections.synchronizedSet(new TreeSet<>());

    @Override
    public AutoCloseable start(Context application, YCommon common, YHostedPluginAccess access) throws Exception {
        services = YHostedServices.forPlugin(common, access);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("enabled", false);
        schema.put("foreground", "");
        schema.put("background", "");
        schema.put("forceSupport", "");
        schema.put("mediaBridge", false);
        schema.put("importanceTop", true);
        schema.put("hasResumed", true);
        schema.put("blockRemoveKill", true);
        config = services.config("yminiguard", schema);
        worker = new YTaskScope("yminiguard", 1, 8);
        applyMediaBridge();
        return () -> {
            stopMediaBridge();
            worker.close();
        };
    }

    private synchronized void stopMediaBridge() {
        AutoCloseable old = mediaFeed;
        mediaFeed = null;
        if (old != null) try { old.close(); } catch (Exception ignored) {}
        observedMediaPackages.clear();
    }

    private synchronized void applyMediaBridge() {
        stopMediaBridge();
        var v = config.snapshot().values();
        if (!v.flag("mediaBridge", false) || !services.notificationListenerAuthorized()) return;
        String bg = v.text("background", "");
        if (bg.isEmpty()) return;
        Set<String> targets = new TreeSet<>();
        for (String pkg : bg.split(",")) if (YPluginProtocol.validPackage(pkg)) targets.add(pkg);
        if (targets.isEmpty()) return;
        try {
            mediaFeed = services.subscribeNotifications(targets, false, false, entry -> {
                if ("posted".equals(entry.event())) observedMediaPackages.add(entry.packageName());
                else if ("removed".equals(entry.event())) observedMediaPackages.remove(entry.packageName());
            });
        } catch (RuntimeException ignored) {
            mediaFeed = null;
        }
    }

    private static String normalizePackages(String raw) {
        Set<String> list = new TreeSet<>();
        for (String part : raw.split("[,;\\s]+")) {
            if (part.isEmpty()) continue;
            if (!YPluginProtocol.validPackage(part))
                throw new IllegalArgumentException("invalid package: " + part);
            list.add(part);
        }
        String joined = String.join(",", list);
        if (joined.length() > MAX_LIST_LEN)
            throw new IllegalArgumentException("package list exceeds " + MAX_LIST_LEN + " chars");
        return joined;
    }

    @Override
    public List<YHostedTargetSpec> targetHooks() {
        var v = config.snapshot().values();
        if (!v.flag("enabled", false)) return List.of();
        Map<String, String> targetConfig = new TreeMap<>();
        targetConfig.put("enabled", "true");
        targetConfig.put("foreground", v.text("foreground", ""));
        targetConfig.put("background", v.text("background", ""));
        targetConfig.put("force.support", v.text("forceSupport", ""));
        targetConfig.put("importance.top", Boolean.toString(v.flag("importanceTop", true)));
        targetConfig.put("has.resumed", Boolean.toString(v.flag("hasResumed", true)));
        targetConfig.put("block.remove.kill", Boolean.toString(v.flag("blockRemoveKill", true)));
        return List.of(new YHostedTargetSpec("android", "system_server", MiniGuardTarget.class.getName(), targetConfig));
    }

    @Override
    public View createPage(Context context) {
        boolean zh = context.getResources().getConfiguration().getLocales().get(0).getLanguage().equals("zh");
        YHostedViews ui = new YHostedViews(context);
        var page = ui.page();
        var values = config.snapshot().values();

        var overview = ui.card(page);
        overview.addView(ui.label(zh ? "YMiniGuard 后台与小窗保活" : "YMiniGuard keep-alive"));
        overview.addView(ui.summary(zh
                ? "默认关闭，不自动请求 system_server 作用域。开启后需在 YPlugs 请求授权并重启设备/目标进程。OEM 系统反射钩子仍在迁移中。"
                : "Disabled by default; never requests system_server scope automatically. Enabling requires explicit LSPosed authorization and reboot. OEM reflection hooks are still being migrated."));
        boolean fallbackReady = MediaFallbackPolicy.shouldActivate(observedMediaPackages.size(), false);
        var status = ui.summary(zh
                ? ("通知监听：" + (services.notificationListenerAuthorized() ? "已授权" : "未授权")
                    + " · 观察到活跃包：" + observedMediaPackages.size()
                    + (fallbackReady ? "（回退候选）" : ""))
                : ("Notification listener: " + (services.notificationListenerAuthorized() ? "authorized" : "not authorized")
                    + " · Observed active packages: " + observedMediaPackages.size()));
        overview.addView(status);

        var flags = ui.card(page);
        var enabled = ui.switchControl(zh ? "启用 system_server 守护" : "Enable system_server guard", values.flag("enabled", false));
        var mediaBridge = ui.switchControl(zh ? "启用媒体桥接（需通知权限）" : "Enable media bridge (requires listener)", values.flag("mediaBridge", false));
        var importanceTop = ui.switchControl(zh ? "提升进程重要性 (TOP)" : "Boost process importance (TOP)", values.flag("importanceTop", true));
        var hasResumed = ui.switchControl(zh ? "保持 Resumed 状态" : "Preserve resumed state", values.flag("hasResumed", true));
        var blockRemoveKill = ui.switchControl(zh ? "阻止划卡杀进程" : "Block swipe-remove kill", values.flag("blockRemoveKill", true));
        flags.addView(enabled);
        flags.addView(mediaBridge);
        flags.addView(importanceTop);
        flags.addView(hasResumed);
        flags.addView(blockRemoveKill);

        var lists = ui.card(page);
        lists.addView(ui.label(zh ? "前台/小窗保活包名" : "Foreground / mini-window packages"));
        var foreground = ui.search(zh ? "逗号分隔包名" : "Comma-separated packages");
        foreground.setText(values.text("foreground", ""));
        lists.addView(foreground);
        lists.addView(ui.label(zh ? "后台播放保活包名" : "Background playback packages"));
        var background = ui.search(zh ? "逗号分隔包名" : "Comma-separated packages");
        background.setText(values.text("background", ""));
        lists.addView(background);
        lists.addView(ui.label(zh ? "强制支持包名" : "Force-support packages"));
        var forceSupport = ui.search(zh ? "逗号分隔包名" : "Comma-separated packages");
        forceSupport.setText(values.text("forceSupport", ""));
        lists.addView(forceSupport);

        lists.addView(ui.button(zh ? "从已安装应用追加到后台播放" : "Append installed app to background", () -> {
            status.setText(zh ? "读取应用列表…" : "Loading installed apps…");
            try {
                worker.submit(() -> {
                    var pm = context.getPackageManager();
                    String self = context.getPackageName();
                    var entries = new ArrayList<String[]>();
                    for (var info : pm.getInstalledApplications(0)) {
                        if (info.packageName.equals(self) || info.packageName.equals("android") || info.packageName.equals("com.android.systemui"))
                            continue;
                        entries.add(new String[]{pm.getApplicationLabel(info).toString(), info.packageName});
                    }
                    entries.sort(Comparator.comparing((String[] a) -> a[0].toLowerCase(Locale.ROOT)).thenComparing(a -> a[1]));
                    String[] labels = new String[entries.size()];
                    for (int i = 0; i < entries.size(); i++) labels[i] = entries.get(i)[0] + " (" + entries.get(i)[1] + ")";
                    status.post(() -> {
                        if (entries.isEmpty()) { status.setText(zh ? "无可选应用" : "No apps available"); return; }
                        status.setText("");
                        ui.dialog(zh ? "选择应用" : "Select app", "").setMessage(null)
                                .setItems(labels, (d, w) -> {
                                    String pkg = entries.get(w)[1];
                                    String existing = background.getText().toString().trim();
                                    background.setText(existing.isEmpty() ? pkg : existing + "," + pkg);
                                }).show();
                    });
                    return null;
                });
            } catch (RuntimeException busy) {
                status.setText(zh ? "任务繁忙" : "Busy");
            }
        }));

        var actions = ui.card(page);
        actions.addView(ui.button(zh ? "保存配置" : "Save settings", () -> {
            final String fg, bg, fs;
            try {
                fg = normalizePackages(foreground.getText().toString());
                bg = normalizePackages(background.getText().toString());
                fs = normalizePackages(forceSupport.getText().toString());
            } catch (IllegalArgumentException bad) {
                status.setText(zh ? "包名无效或超过长度上限 (1024)" : "Invalid package name or list exceeds 1024 chars");
                return;
            }
            Map<String, Object> changes = new LinkedHashMap<>();
            changes.put("enabled", enabled.isChecked());
            changes.put("mediaBridge", mediaBridge.isChecked());
            changes.put("importanceTop", importanceTop.isChecked());
            changes.put("hasResumed", hasResumed.isChecked());
            changes.put("blockRemoveKill", blockRemoveKill.isChecked());
            changes.put("foreground", fg);
            changes.put("background", bg);
            changes.put("forceSupport", fs);
            try {
                worker.submit(() -> {
                    try {
                        var current = config.refresh();
                        if (config.patch(current.revision(), changes) == YConfigStore.Result.STALE)
                            throw new IllegalStateException("settings busy");
                        applyMediaBridge();
                        services.events().publish("yminiguard", YHostedTargetContext.REFRESH_TOPIC, "changed");
                        status.post(() -> {
                            foreground.setText(fg);
                            background.setText(bg);
                            forceSupport.setText(fs);
                            status.setText(zh ? "已保存；请在 YPlugs 检查作用域状态" : "Saved; check scope status in YPlugs");
                        });
                    } catch (Exception e) {
                        status.post(() -> status.setText(zh ? "保存失败" : "Save failed"));
                    }
                    return null;
                });
            } catch (RuntimeException busy) {
                status.setText(zh ? "任务繁忙" : "Busy");
            }
        }));

        return ui.scroll(page);
    }
}
