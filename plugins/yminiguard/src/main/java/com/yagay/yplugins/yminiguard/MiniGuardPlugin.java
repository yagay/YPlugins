package com.yagay.yplugins.yminiguard;

import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.widget.EditText;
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
import java.text.SimpleDateFormat;
import java.util.*;

/** Hosted YMiniGuard configuration plugin with media observation, diagnostics and host audits. system_server scope is strictly opt-in. */
public final class MiniGuardPlugin implements YHostedPlugin {
    private static final int MAX_LIST_LEN = 1024;
    private YHostedServices services;
    private YConfigStore config;
    private YTaskScope worker;
    private YCommon common;
    private Context application;
    private volatile AutoCloseable mediaFeed;
    private final Set<String> observedMediaPackages = Collections.synchronizedSet(new TreeSet<>());
    private final List<String> recent = Collections.synchronizedList(new ArrayList<>());
    private volatile AutoCloseable pendingExport;

    @Override
    public AutoCloseable start(Context application, YCommon common, YHostedPluginAccess access) throws Exception {
        this.application = application;
        this.common = common;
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
        schema.put("oemFlexible", true);
        schema.put("lockKeepAlive", true);
        schema.put("diagnostics", false);
        schema.put("diagnosticsStartedAt", 0L);
        schema.put("autoReload", false);
        schema.put("reloadSeq", 0L);
        schema.put("lastError", "");
        config = services.config("yminiguard", schema);
        worker = new YTaskScope("yminiguard", 1, 8);
        applyMediaBridge();
        return () -> {
            stopMediaBridge();
            cancelExport();
            worker.close();
        };
    }

    private void note(String message) {
        String stamp = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        synchronized (recent) {
            recent.add(0, stamp + "  " + message);
            while (recent.size() > 24) recent.remove(recent.size() - 1);
        }
    }

    private synchronized void cancelExport() {
        AutoCloseable old = pendingExport;
        pendingExport = null;
        if (old != null) try { old.close(); } catch (Exception ignored) {}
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
        targetConfig.put("oem.flexible", Boolean.toString(v.flag("oemFlexible", true)));
        targetConfig.put("lock.keep", Boolean.toString(v.flag("lockKeepAlive", true)));
        targetConfig.put("auto.reload", Boolean.toString(v.flag("autoReload", false)));
        targetConfig.put("reload.seq", Long.toString(v.longValue("reloadSeq", 0L)));
        return List.of(new YHostedTargetSpec("android", "system_server", MiniGuardTarget.class.getName(), targetConfig));
    }

    private void appendInstalledApp(Context context, YHostedViews ui, View page, android.widget.TextView status,
                                    boolean zh, EditText target, String label, YTaskScope worker) {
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
                page.post(() -> {
                    if (entries.isEmpty()) { status.setText(zh ? "无可选应用" : "No apps available"); return; }
                    status.setText("");
                    ui.dialog(zh ? ("选择应用 · " + label) : ("Select app · " + label), "").setMessage(null)
                        .setItems(labels, (d, w) -> {
                            String pkg = entries.get(w)[1];
                            String existing = target.getText().toString().trim();
                            if (Arrays.asList(existing.split("[,;\\s]+")).contains(pkg)) {
                                status.setText(zh ? "应用已在列表中" : "App already in list");
                                return;
                            }
                            target.setText(existing.isEmpty() ? pkg : existing + "," + pkg);
                        }).show();
                });
                return null;
            });
        } catch (RuntimeException busy) {
            status.setText(zh ? "任务繁忙" : "Busy");
        }
    }

    private void saveLastError(String message) {
        try {
            var current = config.refresh();
            config.patch(current.revision(), Map.of("lastError", message == null ? "" : message.substring(0, Math.min(500, message.length()))));
        } catch (Exception ignored) {}
    }

    @Override
    public View createPage(Context context) {
        boolean zh = context.getResources().getConfiguration().getLocales().get(0).getLanguage().equals("zh");
        YHostedViews ui = new YHostedViews(context);
        var page = ui.page();
        var listsPage = ui.page();
        var diagPage = ui.page();
        var hostPage = ui.page();
        var values = config.snapshot().values();

        var overview = ui.card(page);
        overview.addView(ui.label(zh ? "YMiniGuard 后台与小窗保活" : "YMiniGuard keep-alive"));
        overview.addView(ui.summary(zh
                ? "默认关闭，不自动请求 system_server 作用域。开启后需在 YPlugs 请求授权并重启目标进程；已实现后台 STOP 抑制与优先级保活，OEM 自由窗口/音频反射钩子仍在迁移中。"
                : "Disabled by default; never requests system_server scope automatically. Enabling requires explicit authorization and target restart. Background STOP suppression and importance hooks are active; OEM flexible-window/audio hooks remain pending."));
        var status = ui.summary("");
        Runnable refreshStatus = () -> {
            boolean fallbackReady = MediaFallbackPolicy.shouldActivate(observedMediaPackages.size(), false);
            var observed = new ArrayList<String>();
            synchronized (observedMediaPackages) { observed.addAll(observedMediaPackages); }
            status.setText((zh ? "通知监听：" : "Notification listener: ")
                + (services.notificationListenerAuthorized() ? (zh ? "已授权" : "authorized") : (zh ? "未授权" : "not authorized"))
                + (zh ? " · 媒体桥接：" : " · Media bridge: ") + (mediaFeed != null ? (zh ? "运行中" : "active") : (zh ? "未启用" : "off"))
                + (zh ? " · 观察到活跃包：" : " · Observed active packages: ") + observed.size()
                + (fallbackReady ? (zh ? "（回退候选）" : " (fallback candidate)") : "")
                + (observed.isEmpty() ? "" : "\n" + String.join(", ", observed))
                + (zh ? " · Root：" : " · Root: ") + services.permissions().root());
        };
        refreshStatus.run();
        overview.addView(status);
        overview.addView(ui.button(zh ? "刷新运行状态" : "Refresh runtime status", refreshStatus));
        overview.addView(ui.button(zh ? "打开通知监听设置" : "Open notification listener settings", () -> {
            try {
                Intent intent = services.settings("notification_listener");
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(intent);
            } catch (Exception error) {
                status.setText(zh ? "无法打开设置" : "Cannot open settings");
            }
        }));

        var flags = ui.card(page);
        var enabled = ui.switchControl(zh ? "启用 system_server 守护" : "Enable system_server guard", values.flag("enabled", false));
        var mediaBridge = ui.switchControl(zh ? "启用媒体桥接（需通知权限）" : "Enable media bridge (requires listener)", values.flag("mediaBridge", false));
        var importanceTop = ui.switchControl(zh ? "提升进程重要性 (TOP)" : "Boost process importance (TOP)", values.flag("importanceTop", true));
        var hasResumed = ui.switchControl(zh ? "保持 Resumed 状态" : "Preserve resumed state", values.flag("hasResumed", true));
        var blockRemoveKill = ui.switchControl(zh ? "阻止划卡杀进程" : "Block swipe-remove kill", values.flag("blockRemoveKill", true));
        var oemFlexible = ui.switchControl(zh ? "OEM 小窗黑名单绕过" : "OEM flexible-window blacklist bypass", values.flag("oemFlexible", true));
        var lockKeepAlive = ui.switchControl(zh ? "锁屏保持前台/小窗可见" : "Keep foreground window alive on lock screen", values.flag("lockKeepAlive", true));
        var autoReload = ui.switchControl(zh ? "配置变更自动热重载目标" : "Auto hot-reload target on config change", values.flag("autoReload", false));
        flags.addView(enabled);
        flags.addView(mediaBridge);
        flags.addView(importanceTop);
        flags.addView(hasResumed);
        flags.addView(blockRemoveKill);
        flags.addView(oemFlexible);
        flags.addView(lockKeepAlive);
        flags.addView(autoReload);
        flags.addView(ui.summary(zh
                ? "锁屏保持：屏幕休眠或锁屏时保留受保护应用的前台/小窗可见状态；媒体桥接只读取所选后台包的通知状态，不保存通知内容。"
                : "Lock-screen keep-alive preserves the protected foreground/mini-window visibility while the screen sleeps or is locked. The media bridge only tracks notification state for selected background packages, never content."));

        var lists = ui.card(listsPage);
        lists.addView(ui.label(zh ? "前台/小窗保活包名" : "Foreground / mini-window packages"));
        var foreground = ui.search(zh ? "逗号分隔包名" : "Comma-separated packages");
        foreground.setText(values.text("foreground", ""));
        lists.addView(foreground);
        lists.addView(ui.button(zh ? "从已安装应用追加到前台" : "Append installed app to foreground", () ->
            appendInstalledApp(context, ui, page, status, zh, foreground, zh ? "前台/小窗" : "Foreground", worker)));
        lists.addView(ui.label(zh ? "后台播放保活包名" : "Background playback packages"));
        var background = ui.search(zh ? "逗号分隔包名" : "Comma-separated packages");
        background.setText(values.text("background", ""));
        lists.addView(background);
        lists.addView(ui.button(zh ? "从已安装应用追加到后台播放" : "Append installed app to background", () ->
            appendInstalledApp(context, ui, page, status, zh, background, zh ? "后台播放" : "Background playback", worker)));
        lists.addView(ui.label(zh ? "强制支持包名" : "Force-support packages"));
        var forceSupport = ui.search(zh ? "逗号分隔包名" : "Comma-separated packages");
        forceSupport.setText(values.text("forceSupport", ""));
        lists.addView(forceSupport);
        lists.addView(ui.button(zh ? "从已安装应用追加到强制支持" : "Append installed app to force-support", () ->
            appendInstalledApp(context, ui, page, status, zh, forceSupport, zh ? "强制支持" : "Force-support", worker)));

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
            changes.put("oemFlexible", oemFlexible.isChecked());
            changes.put("lockKeepAlive", lockKeepAlive.isChecked());
            changes.put("autoReload", autoReload.isChecked());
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
                        if(services.capabilityGranted("host_events"))services.events().publish("yminiguard", YHostedTargetContext.REFRESH_TOPIC, "changed");
                        note(zh ? "保存配置" : "Saved settings");
                        page.post(() -> {
                            foreground.setText(fg);
                            background.setText(bg);
                            forceSupport.setText(fs);
                            status.setText(zh ? "已保存；请在 YPlugs 检查作用域状态" : "Saved; check scope status in YPlugs");
                            refreshStatus.run();
                        });
                    } catch (Exception e) {
                        page.post(() -> status.setText(zh ? "保存失败" : "Save failed"));
                    }
                    return null;
                });
            } catch (RuntimeException busy) {
                status.setText(zh ? "任务繁忙" : "Busy");
            }
        }));
        actions.addView(ui.button(zh ? "重载目标配置（递增序列）" : "Reload target config (increment sequence)", () -> {
            try {
                worker.submit(() -> {
                    try {
                        var current = config.refresh();
                        long next = current.values().longValue("reloadSeq", 0L) + 1L;
                        config.patch(current.revision(), Map.of("reloadSeq", next));
                        if(services.capabilityGranted("host_events"))services.events().publish("yminiguard", YHostedTargetContext.REFRESH_TOPIC, "reload");
                        note((zh ? "重载目标配置序列 " : "Reload target sequence ") + next);
                        page.post(() -> status.setText((zh ? "已递增重载序列：" : "Reload sequence incremented: ") + next));
                    } catch (Exception error) { page.post(() -> status.setText(zh ? "重载失败" : "Reload failed")); }
                    return null;
                });
            } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
        }));
        actions.addView(ui.button(zh ? "复制配置 JSON" : "Copy config JSON", () -> {
            try {
                var snapshot = config.snapshot().values().snapshot();
                try { services.device().writeClipboard("YMiniGuard", new org.json.JSONObject(snapshot).toString(2)); } catch (SecurityException denied) {}
                status.setText(zh ? "已复制配置 JSON" : "Config JSON copied");
            } catch (Exception error) {
                status.setText(zh ? "复制失败" : "Copy failed");
            }
        }));
        actions.addView(ui.button(zh ? "导入配置 JSON" : "Import config JSON", () -> {
            var input = ui.search(zh ? "粘贴配置 JSON" : "Paste config JSON");
            input.setSingleLine(false);
            input.setMinLines(4);
            ui.dialog(zh ? "导入配置" : "Import config", "").setView(input)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    try {
                        var imported = new org.json.JSONObject(input.getText().toString().trim());
                        if (imported.optBoolean("enabled", enabled.isChecked())) enabled.setChecked(imported.optBoolean("enabled", enabled.isChecked()));
                        mediaBridge.setChecked(imported.optBoolean("mediaBridge", mediaBridge.isChecked()));
                        importanceTop.setChecked(imported.optBoolean("importanceTop", importanceTop.isChecked()));
                        hasResumed.setChecked(imported.optBoolean("hasResumed", hasResumed.isChecked()));
                        blockRemoveKill.setChecked(imported.optBoolean("blockRemoveKill", blockRemoveKill.isChecked()));
                        oemFlexible.setChecked(imported.optBoolean("oemFlexible", oemFlexible.isChecked()));
                        lockKeepAlive.setChecked(imported.optBoolean("lockKeepAlive", lockKeepAlive.isChecked()));
                        autoReload.setChecked(imported.optBoolean("autoReload", autoReload.isChecked()));
                        foreground.setText(normalizePackages(imported.optString("foreground", foreground.getText().toString())));
                        background.setText(normalizePackages(imported.optString("background", background.getText().toString())));
                        forceSupport.setText(normalizePackages(imported.optString("forceSupport", forceSupport.getText().toString())));
                        status.setText(zh ? "已填入导入配置，请点击保存配置" : "Imported fields loaded; press Save settings");
                    } catch (Exception error) {
                        status.setText(zh ? "配置 JSON 无效" : "Invalid config JSON");
                    }
                }).show();
        }));

        var mediaCard = ui.card(listsPage);
        mediaCard.addView(ui.label(zh ? "媒体观察与通知桥接" : "Media observation & notification bridge"));
        var mediaSummary = ui.summary("");
        Runnable renderMedia = () -> {
            var observed = new ArrayList<String>();
            synchronized (observedMediaPackages) { observed.addAll(observedMediaPackages); }
            mediaSummary.setText((zh ? "媒体桥接：" : "Media bridge: ") + (mediaFeed != null ? (zh ? "已订阅后台包通知" : "subscribed to background packages") : (zh ? "未启用（需启用媒体桥接并授权通知监听）" : "inactive (enable media bridge and listener)"))
                + "\n" + (zh ? "当前观察到活跃媒体通知的包：" : "Packages with active media notifications: ")
                + (observed.isEmpty() ? (zh ? "无" : "none") : String.join(", ", observed))
                + (observed.isEmpty() ? "" : "\n" + (zh ? "单包回退策略：" : "Single-package fallback: ") + (MediaFallbackPolicy.shouldActivate(observed.size(), true) ? (zh ? "可触发" : "eligible") : (zh ? "不触发" : "not eligible"))));
        };
        renderMedia.run();
        mediaCard.addView(mediaSummary);
        mediaCard.addView(ui.button(zh ? "刷新媒体观察" : "Refresh media observation", () -> { refreshStatus.run(); renderMedia.run(); }));
        mediaCard.addView(ui.label(zh ? "活跃媒体会话" : "Active media sessions"));
        var mediaSessionSummary = ui.summary(zh ? "点击刷新读取系统活跃媒体会话" : "Refresh to read active system media sessions");
        var mediaSessionList = ui.list();
        var mediaControllers = new ArrayList<android.media.session.MediaController>();
        Runnable refreshSessions = () -> {
            mediaControllers.clear();
            var labels = new ArrayList<String>();
            try {
                var manager = (android.media.session.MediaSessionManager) context.getSystemService(Context.MEDIA_SESSION_SERVICE);
                if (manager == null) throw new IllegalStateException("no manager");
                var active = manager.getActiveSessions(null);
                for (var controller : active) {
                    if (controller == null) continue;
                    mediaControllers.add(controller);
                    String title = "—", artist = "—", state = "—";
                    var metadata = controller.getMetadata();
                    if (metadata != null) {
                        title = metadata.getString(android.media.MediaMetadata.METADATA_KEY_TITLE);
                        if (title == null || title.isBlank()) title = metadata.getString(android.media.MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
                        artist = metadata.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST);
                        if (artist == null || artist.isBlank()) artist = metadata.getString(android.media.MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
                    }
                    var playback = controller.getPlaybackState();
                    if (playback != null) state = switch (playback.getState()) {
                        case android.media.session.PlaybackState.STATE_PLAYING -> zh ? "播放中" : "playing";
                        case android.media.session.PlaybackState.STATE_PAUSED -> zh ? "已暂停" : "paused";
                        case android.media.session.PlaybackState.STATE_BUFFERING -> zh ? "缓冲中" : "buffering";
                        case android.media.session.PlaybackState.STATE_STOPPED -> zh ? "已停止" : "stopped";
                        default -> "state " + playback.getState();
                    };
                    labels.add((title == null || title.isBlank() ? controller.getPackageName() : title) + " — " + (artist == null || artist.isBlank() ? "—" : artist)
                        + "\n" + controller.getPackageName() + " · " + state);
                }
                if (labels.isEmpty()) mediaSessionSummary.setText(zh ? "当前没有活跃媒体会话" : "No active media sessions");
                else mediaSessionSummary.setText((zh ? "活跃媒体会话：" : "Active media sessions: ") + labels.size());
            } catch (SecurityException denied) {
                mediaSessionSummary.setText(zh ? "无法读取媒体会话：需要通知监听权限或媒体控制权限" : "Media sessions unavailable: notification listener or media control permission required");
            } catch (Exception error) {
                mediaSessionSummary.setText((zh ? "读取媒体会话失败：" : "Media session read failed: ") + error.getClass().getSimpleName());
            }
            ui.setRows(mediaSessionList, labels.isEmpty() ? List.of(zh ? "（无）" : "(none)") : labels);
        };
        mediaCard.addView(ui.button(zh ? "刷新媒体会话" : "Refresh media sessions", refreshSessions));
        mediaCard.addView(mediaSessionSummary);
        mediaCard.addView(mediaSessionList);
        mediaSessionList.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= mediaControllers.size()) return;
            var controller = mediaControllers.get(position);
            String title = "—", artist = "—";
            var metadata = controller.getMetadata();
            if (metadata != null) {
                title = metadata.getString(android.media.MediaMetadata.METADATA_KEY_TITLE);
                artist = metadata.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST);
            }
            String info = controller.getPackageName() + "\n" + (title == null ? "—" : title) + " — " + (artist == null ? "—" : artist);
            String[] controls = zh ? new String[]{"播放", "暂停", "上一曲", "下一曲", "停止", "复制会话信息"} : new String[]{"Play", "Pause", "Previous", "Next", "Stop", "Copy session info"};
            ui.dialog(zh ? "媒体控制" : "Media control", info).setMessage(null)
                .setNegativeButton(android.R.string.cancel, null)
                .setItems(controls, (dialog, which) -> {
                    try {
                        switch (which) {
                            case 0 -> controller.getTransportControls().play();
                            case 1 -> controller.getTransportControls().pause();
                            case 2 -> controller.getTransportControls().skipToPrevious();
                            case 3 -> controller.getTransportControls().skipToNext();
                            case 4 -> controller.getTransportControls().stop();
                            default -> {
                                try { services.device().writeClipboard("YMiniGuard media", info); } catch (SecurityException denied) {}
                                status.setText(zh ? "已复制媒体会话信息" : "Media session info copied");
                            }
                        }
                        note((zh ? "媒体控制：" : "Media control: ") + controls[which] + " · " + controller.getPackageName());
                    } catch (Exception error) {
                        status.setText(zh ? "媒体控制失败" : "Media control failed");
                        saveLastError("media control: " + error.getClass().getSimpleName());
                    }
                }).show();
        });

        var diagCard = ui.card(diagPage);
        diagCard.addView(ui.label(zh ? "诊断采集" : "Diagnostics capture"));
        var diagnostics = ui.switchControl(zh ? "启用诊断会话" : "Enable diagnostics session", values.flag("diagnostics", false));
        diagCard.addView(diagnostics);
        var diagStatus = ui.summary("");
        Runnable renderDiag = () -> {
            var v = config.snapshot().values();
            boolean on = v.flag("diagnostics", false);
            long started = v.longValue("diagnosticsStartedAt", 0L);
            var observed = new ArrayList<String>();
            synchronized (observedMediaPackages) { observed.addAll(observedMediaPackages); }
            diagStatus.setText((zh ? "诊断会话：" : "Diagnostics session: ") + (on ? (zh ? "采集中" : "collecting") : (zh ? "未开启" : "off"))
                + (on && started > 0 ? (zh ? " · 开始于 " : " · started ") + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(started)) : "")
                + "\n" + (zh ? "Root：" : "Root: ") + services.permissions().root()
                + (zh ? " · 通知监听：" : " · Listener: ") + (services.notificationListenerAuthorized() ? (zh ? "已授权" : "authorized") : (zh ? "未授权" : "not authorized"))
                + (zh ? " · 活跃媒体包：" : " · Active media: ") + observed.size()
                + (v.text("lastError", "").isBlank() ? "" : "\n" + (zh ? "最近错误：" : "Last error: ") + v.text("lastError", "")));
        };
        renderDiag.run();
        diagCard.addView(diagStatus);
        diagCard.addView(ui.button(zh ? "开始 / 更新诊断会话" : "Start / update diagnostics session", () -> {
            try {
                worker.submit(() -> {
                    try {
                        var current = config.refresh();
                        config.patch(current.revision(), Map.of("diagnostics", diagnostics.isChecked(),
                            "diagnosticsStartedAt", diagnostics.isChecked() ? System.currentTimeMillis() : 0L));
                        note(zh ? "诊断会话状态已更新" : "Diagnostics session updated");
                        page.post(() -> { renderDiag.run(); status.setText(zh ? "诊断会话状态已保存" : "Diagnostics session saved"); });
                    } catch (Exception error) {
                        page.post(() -> status.setText(zh ? "诊断会话保存失败" : "Could not save diagnostics session"));
                    }
                    return null;
                });
            } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
        }));
        diagCard.addView(ui.button(zh ? "导出诊断报告 JSON" : "Export diagnostics JSON", () -> {
            if (!services.capabilityGranted("documents")) {
                status.setText(zh ? "请在 YPlugs 为 YMiniGuard 授权文件夹访问" : "Grant YMiniGuard folder access in YPlugs");
                return;
            }
            cancelExport();
            try {
                synchronized (this) {
                    pendingExport = services.requestTree(selection -> {
                        cancelExport();
                        if (selection.tree() == null || !selection.writable()) {
                            status.setText(zh ? "目录没有写权限" : "Folder write access unavailable");
                            return;
                        }
                        try {
                            worker.submit(() -> {
                                try {
                                    var report = new org.json.JSONObject();
                                    report.put("generatedAt", System.currentTimeMillis());
                                    report.put("permissions", services.permissions().toString());
                                    report.put("notificationListener", services.notificationListenerAuthorized());
                                    report.put("mediaBridgeActive", mediaFeed != null);
                                    report.put("observedMedia", new org.json.JSONArray(new ArrayList<>(observedMediaPackages)));
                                    report.put("config", new org.json.JSONObject(config.snapshot().values().snapshot()));
                                    report.put("hostDiagnostics", common == null ? "" : common.diagnostics().toString());
                                    synchronized (recent) { report.put("recentOperations", new org.json.JSONArray(new ArrayList<>(recent))); }
                                    String json = report.toString(2);
                                    var root = services.openTree(application, selection.tree()).root();
                                    var resolver = application.getContentResolver();
                                    if (resolver.getPersistedUriPermissions().stream().noneMatch(grant -> selection.tree().equals(grant.getUri()) && grant.isWritePermission()))
                                        throw new java.io.IOException("write grant unavailable");
                                    var document = android.provider.DocumentsContract.createDocument(resolver, root, "application/json", "YMiniGuard-diagnostics-" + System.currentTimeMillis() + ".json");
                                    if (document == null) throw new java.io.IOException("document unavailable");
                                    try (var out = resolver.openOutputStream(document, "w")) {
                                        if (out == null) throw new java.io.IOException("stream unavailable");
                                        out.write(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                    }
                                    page.post(() -> status.setText(zh ? "诊断报告已导出" : "Diagnostics exported"));
                                } catch (Exception error) {
                                    page.post(() -> status.setText(zh ? "导出失败" : "Export failed"));
                                }
                                return null;
                            });
                        } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
                    });
                }
            } catch (RuntimeException error) {
                status.setText(zh ? "请在 YPlugs 为 YMiniGuard 授权文件夹访问" : "Grant YMiniGuard folder access in YPlugs");
            }
        }));

        var hostCard = ui.card(hostPage);
        hostCard.addView(ui.label(zh ? "YPlugs 宿主进程审计" : "YPlugs host process audit"));
        var hostStatus = ui.summary(zh ? "通过宿主 Root 查询目标包的进程状态" : "Query target package process state through host Root");
        hostCard.addView(hostStatus);
        var auditPkg = ui.search(zh ? "要审计的包名（默认首个后台包）" : "Package to audit (defaults to first background package)");
        hostCard.addView(auditPkg);
        diagCard.addView(ui.button(zh ? "导出诊断 ZIP" : "Export diagnostics ZIP", () -> {
            if (!services.capabilityGranted("documents")) {
                status.setText(zh ? "请在 YPlugs 为 YMiniGuard 授权文件夹访问" : "Grant YMiniGuard folder access in YPlugs");
                return;
            }
            cancelExport();
            try {
                synchronized (this) {
                    pendingExport = services.requestTree(selection -> {
                        cancelExport();
                        if (selection.tree() == null || !selection.writable()) {
                            status.setText(zh ? "目录没有写权限" : "Folder write access unavailable");
                            return;
                        }
                        try {
                            worker.submit(() -> {
                                try {
                                    var buffer = new java.io.ByteArrayOutputStream();
                                    try (var zip = new java.util.zip.ZipOutputStream(buffer)) {
                                        zip.putNextEntry(new java.util.zip.ZipEntry("config.json"));
                                        zip.write(new org.json.JSONObject(config.snapshot().values().snapshot()).toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                        zip.closeEntry();
                                        zip.putNextEntry(new java.util.zip.ZipEntry("permissions.txt"));
                                        zip.write((services.permissions().toString() + "\nlistener=" + services.notificationListenerAuthorized()
                                            + "\nmediaBridge=" + (mediaFeed != null)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                        zip.closeEntry();
                                        zip.putNextEntry(new java.util.zip.ZipEntry("recent-operations.txt"));
                                        synchronized (recent) { zip.write(String.join("\n", recent).getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
                                        zip.closeEntry();
                                        if ("authorized".equals(services.permissions().root())) {
                                            var result = services.runRoot(
                                                "echo '=== processes ==='; ps -A -o PID,PPID,UID,RSS,NAME | grep -E 'media|audio|system_server|android' | head -n 80; " +
                                                "echo '=== media sessions ==='; dumpsys media_session 2>/dev/null | head -n 220; " +
                                                "echo '=== audio ==='; dumpsys audio 2>/dev/null | head -n 160; " +
                                                "echo '=== logcat ==='; logcat -d -t 300 2>/dev/null | grep -iE 'miniguard|media|audio|ActivityManager' | tail -n 120",
                                                25, 128 * 1024, false);
                                            zip.putNextEntry(new java.util.zip.ZipEntry("host-root-diagnostics.txt"));
                                            zip.write((result.ok() ? result.output() : "status=" + result.status()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                            zip.closeEntry();
                                        }
                                    }
                                    var root = services.openTree(application, selection.tree()).root();
                                    var resolver = application.getContentResolver();
                                    if (resolver.getPersistedUriPermissions().stream().noneMatch(grant -> selection.tree().equals(grant.getUri()) && grant.isWritePermission()))
                                        throw new java.io.IOException("write grant unavailable");
                                    var document = android.provider.DocumentsContract.createDocument(resolver, root, "application/zip", "YMiniGuard-diagnostics-" + System.currentTimeMillis() + ".zip");
                                    if (document == null) throw new java.io.IOException("document unavailable");
                                    try (var out = resolver.openOutputStream(document, "w")) {
                                        if (out == null) throw new java.io.IOException("stream unavailable");
                                        out.write(buffer.toByteArray());
                                    }
                                    note(zh ? "导出诊断 ZIP" : "Exported diagnostics ZIP");
                                    page.post(() -> { status.setText(zh ? "诊断 ZIP 已导出" : "Diagnostics ZIP exported"); renderDiag.run(); });
                                } catch (Exception error) {
                                    saveLastError("export zip: " + error.getClass().getSimpleName());
                                    page.post(() -> { status.setText(zh ? "导出失败" : "Export failed"); renderDiag.run(); });
                                }
                                return null;
                            });
                        } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
                    });
                }
            } catch (RuntimeException error) {
                status.setText(zh ? "请在 YPlugs 为 YMiniGuard 授权文件夹访问" : "Grant YMiniGuard folder access in YPlugs");
            }
        }));
        diagCard.addView(ui.button(zh ? "清除最近错误记录" : "Clear last error", () -> {
            try {
                worker.submit(() -> { saveLastError(""); page.post(() -> { renderDiag.run(); status.setText(zh ? "已清除错误记录" : "Last error cleared"); }); return null; });
            } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
        }));
        hostCard.addView(ui.button(zh ? "运行宿主媒体/进程诊断" : "Run host media/process diagnostics", () -> {
            hostStatus.setText(zh ? "正在采集宿主诊断…" : "Collecting host diagnostics…");
            try {
                worker.submit(() -> {
                    var out = new StringBuilder();
                    try {
                        var result = services.runRoot(
                            "echo '=== media_session ==='; dumpsys media_session 2>/dev/null | head -n 200; " +
                            "echo '=== audio ==='; dumpsys audio 2>/dev/null | head -n 140; " +
                            "echo '=== processes ==='; ps -A -o PID,PPID,UID,RSS,NAME | grep -iE 'media|audio' | head -n 60",
                            20, 96 * 1024, false);
                        out.append(result.ok() ? result.output() : ("status=" + result.status() + "\n"));
                    } catch (RuntimeException error) {
                        out.append("collector failed: ").append(error.getClass().getSimpleName()).append("\n");
                    }
                    final String summary = out.substring(0, Math.min(out.length(), 6000));
                    page.post(() -> { hostStatus.setText(summary); note(zh ? "运行宿主媒体诊断" : "Ran host media diagnostics"); });
                    return null;
                });
            } catch (RuntimeException busy) { hostStatus.setText(zh ? "任务繁忙" : "Busy"); }
        }));
        hostCard.addView(ui.button(zh ? "审计指定包名" : "Audit package", () -> {
            String pkg = auditPkg.getText().toString().trim();
            if (pkg.isEmpty()) pkg = background.getText().toString().trim().split("[,\\s]+")[0];
            if (pkg.isEmpty()) { hostStatus.setText(zh ? "请先填写包名" : "Enter a package first"); return; }
            if (!YPluginProtocol.validPackage(pkg)) { hostStatus.setText(zh ? "包名无效" : "Invalid package"); return; }
            final String target = pkg;
            try {
                worker.submit(() -> {
                    var response = HostCapabilityClient.call(services, "yminiguard", "guard.state_audit",
                        new org.json.JSONObject().put("action", "audit").put("package", target));
                    String text = response.optBoolean("ok")
                        ? response.optString("output", "")
                        : (zh ? "审计失败：" : "Audit failed: ") + response.optString("status") + " " + response.optString("reason");
                    final String summary = text.substring(0, Math.min(text.length(), 4000));
                    page.post(() -> { hostStatus.setText(summary); note((zh ? "审计 " : "Audited ") + target); });
                    return null;
                });
            } catch (RuntimeException busy) { hostStatus.setText(zh ? "任务繁忙" : "Busy"); }
        }));
        hostCard.addView(ui.button(zh ? "审计首个后台包名" : "Audit first background package", () -> {
            String first = background.getText().toString().trim().split("[,\\s]+")[0];
            if (first.isEmpty()) { hostStatus.setText(zh ? "请先填写后台包名" : "Enter a background package first"); return; }
            try {
                worker.submit(() -> {
                    var response = HostCapabilityClient.call(services, "yminiguard", "guard.state_audit",
                        new org.json.JSONObject().put("action", "audit").put("package", first));
                    String text = response.optBoolean("ok")
                        ? response.optString("output", "")
                        : (zh ? "审计失败：" : "Audit failed: ") + response.optString("status") + " " + response.optString("reason");
                    final String summary = text.substring(0, Math.min(text.length(), 4000));
                    page.post(() -> { hostStatus.setText(summary); note((zh ? "审计 " : "Audited ") + first); });
                    return null;
                });
            } catch (RuntimeException busy) { hostStatus.setText(zh ? "任务繁忙" : "Busy"); }
        }));
        hostCard.addView(ui.button(zh ? "审计所有已配置包名" : "Audit all configured packages", () -> {
            Set<String> targets = new LinkedHashSet<>();
            for (String raw : new String[]{foreground.getText().toString(), background.getText().toString(), forceSupport.getText().toString()}) {
                try { targets.addAll(Arrays.asList(normalizePackages(raw).split(","))); } catch (IllegalArgumentException ignored) {}
            }
            targets.remove("");
            if (targets.isEmpty()) { hostStatus.setText(zh ? "没有已配置的包名" : "No configured packages"); return; }
            var list = new ArrayList<>(targets);
            if (list.size() > 8) list = new ArrayList<>(list.subList(0, 8));
            final List<String> auditList = list;
            try {
                worker.submit(() -> {
                    var out = new StringBuilder();
                    for (String pkg : auditList) {
                        if (out.length() > 3600) { out.append("\n…"); break; }
                        var response = HostCapabilityClient.call(services, "yminiguard", "guard.state_audit",
                            new org.json.JSONObject().put("action", "audit").put("package", pkg));
                        out.append("== ").append(pkg).append('\n')
                            .append(response.optBoolean("ok") ? response.optString("output", "") : response.optString("status") + " " + response.optString("reason"))
                            .append('\n');
                    }
                    final String summary = out.substring(0, Math.min(out.length(), 4000));
                    page.post(() -> { hostStatus.setText(summary); note((zh ? "批量审计 " : "Batch audited ") + auditList.size() + (zh ? " 个包" : " package(s)")); });
                    return null;
                });
            } catch (RuntimeException busy) { hostStatus.setText(zh ? "任务繁忙" : "Busy"); }
        }));

        var logCard = ui.card(hostPage);
        logCard.addView(ui.label(zh ? "最近操作记录" : "Recent operations"));
        var logSummary = ui.summary(zh ? "暂无操作记录" : "No operations yet");
        Runnable renderLog = () -> {
            synchronized (recent) {
                logSummary.setText(recent.isEmpty() ? (zh ? "暂无操作记录" : "No operations yet") : String.join("\n", recent));
            }
        };
        logCard.addView(logSummary);
        logCard.addView(ui.button(zh ? "刷新操作记录" : "Refresh operations", renderLog));
        logCard.addView(ui.button(zh ? "清空操作记录" : "Clear operations", () -> { recent.clear(); renderLog.run(); }));
        return ui.paged(
                zh ? List.of("概览", "应用与媒体", "诊断", "宿主与日志") : List.of("Overview", "Apps & media", "Diagnostics", "Host & logs"),
                List.of(ui.scroll(page), ui.scroll(listsPage), ui.scroll(diagPage), ui.scroll(hostPage)));
    }
}
