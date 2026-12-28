package com.yagay.yplugins.yentrycleaner;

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

/** Hosted YEntryCleaner plugin. Root component actions and system_server scope are opt-in. */
public final class EntryCleanerPlugin implements YHostedPlugin {
    private static final int MAX_LIST_LEN = 1024;
    private YHostedServices services;
    private YConfigStore config;
    private YTaskScope worker;

    @Override
    public AutoCloseable start(Context application, YCommon common, YHostedPluginAccess access) throws Exception {
        services = YHostedServices.forPlugin(common, access);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("enabled", false);
        schema.put("stateGuard", false);
        schema.put("discoveryFilter", false);
        schema.put("hiddenPackages", "");
        schema.put("userId", 0);
        config = services.config("yentrycleaner", schema);
        worker = new YTaskScope("yentrycleaner", 1, 8);
        return () -> worker.close();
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
        targetConfig.put("state.guard", Boolean.toString(v.flag("stateGuard", false)));
        targetConfig.put("discovery.filter", Boolean.toString(v.flag("discoveryFilter", false)));
        targetConfig.put("hidden.packages", v.text("hiddenPackages", ""));
        targetConfig.put("user.id", Integer.toString(v.integer("userId", 0)));
        return List.of(new YHostedTargetSpec("android", "system_server", EntryCleanerTarget.class.getName(), targetConfig));
    }

    @Override
    public View createPage(Context context) {
        boolean zh = context.getResources().getConfiguration().getLocales().get(0).getLanguage().equals("zh");
        YHostedViews ui = new YHostedViews(context);
        var page = ui.page();
        var values = config.snapshot().values();

        var overview = ui.card(page);
        overview.addView(ui.label(zh ? "YEntryCleaner 分享与打开方式清理" : "YEntryCleaner entry cleanup"));
        overview.addView(ui.summary(zh
                ? "默认关闭，不自动请求 system_server 作用域或 Root。单组件启停仅在 YPlugs 已授权 Root 时可用。"
                : "Disabled by default; never requests system_server scope or Root automatically. Per-component actions require explicit Root authorization in YPlugs."));
        var status = ui.summary("Root: " + services.permissions().root());
        overview.addView(status);

        var flags = ui.card(page);
        var enabled = ui.switchControl(zh ? "启用 system_server 入口" : "Enable system_server entry", values.flag("enabled", false));
        var stateGuard = ui.switchControl(zh ? "组件状态保护" : "Component state guard", values.flag("stateGuard", false));
        var discoveryFilter = ui.switchControl(zh ? "候选列表过滤" : "Discovery filter", values.flag("discoveryFilter", false));
        flags.addView(enabled);
        flags.addView(stateGuard);
        flags.addView(discoveryFilter);

        var form = ui.card(page);
        form.addView(ui.label(zh ? "隐藏/清理目标包名（逗号分隔）" : "Filtered packages (comma-separated)"));
        var packages = ui.search(zh ? "留空=无" : "Blank = none");
        packages.setText(values.text("hiddenPackages", ""));
        form.addView(packages);
        form.addView(ui.label(zh ? "目标用户 ID（默认 0）" : "Target user ID (default 0)"));
        var userInput = ui.search("0");
        userInput.setText(Integer.toString(values.integer("userId", 0)));
        form.addView(userInput);

        var compCard = ui.card(page);
        compCard.addView(ui.label(zh ? "单组件启停（Root）" : "Single-component state (Root)"));
        var compPkg = ui.search(zh ? "包名 (com.example.app)" : "Package (com.example.app)");
        var compCls = ui.search(zh ? "完整类名 (com.example.app.ShareActivity)" : "Full component class");
        compCard.addView(compPkg);
        compCard.addView(compCls);
        compCard.addView(ui.button(zh ? "选择已安装应用" : "Pick installed app", () -> {
            status.setText(zh ? "读取应用列表…" : "Loading installed apps…");
            try {
                worker.submit(() -> {
                    var pm = context.getPackageManager();
                    String self = context.getPackageName();
                    var entries = new ArrayList<String[]>();
                    for (var info : pm.getInstalledApplications(0)) {
                        if (info.packageName.equals(self) || info.packageName.equals("android")) continue;
                        entries.add(new String[]{pm.getApplicationLabel(info).toString(), info.packageName});
                    }
                    entries.sort(Comparator.comparing((String[] a) -> a[0].toLowerCase(Locale.ROOT)).thenComparing(a -> a[1]));
                    String[] labels = new String[entries.size()];
                    for (int i = 0; i < entries.size(); i++) labels[i] = entries.get(i)[0] + " (" + entries.get(i)[1] + ")";
                    status.post(() -> {
                        if (entries.isEmpty()) { status.setText(zh ? "无可选应用" : "No apps available"); return; }
                        status.setText("");
                        ui.dialog(zh ? "选择应用" : "Select app", "").setMessage(null)
                                .setItems(labels, (d, w) -> compPkg.setText(entries.get(w)[1])).show();
                    });
                    return null;
                });
            } catch (RuntimeException busy) {
                status.setText(zh ? "任务繁忙" : "Busy");
            }
        }));
        Runnable applyComponent = () -> {
            String pkg = compPkg.getText().toString().trim();
            String cls = compCls.getText().toString().trim();
            int userId;
            try { userId = Integer.parseInt(userInput.getText().toString().trim()); }
            catch (NumberFormatException bad) { status.setText(zh ? "用户 ID 无效" : "Invalid user ID"); return; }
            if (!ComponentStatePolicy.valid(pkg, cls, userId)) {
                status.setText(zh ? "组件标识无效" : "Invalid component identity");
                return;
            }
            if (!"authorized".equals(services.permissions().root())) {
                status.setText(zh ? "请先在 YPlugs 授权 Root" : "Authorize Root in YPlugs first");
                return;
            }
            String[] choices = zh ? new String[]{"启用此组件", "禁用此组件"} : new String[]{"Enable component", "Disable component"};
            ui.dialog(pkg + "/" + cls, "").setMessage(null).setItems(choices, (d, w) -> {
                boolean enable = w == 0;
                String cmd = ComponentStatePolicy.command(pkg, cls, userId, enable);
                status.setText(zh ? "执行中…" : "Running…");
                try {
                    worker.submit(() -> {
                        var res = services.runRoot(cmd, 8, 16384, false);
                        status.post(() -> status.setText((res.ok() ? (zh ? "已完成: " : "Done: ") : (zh ? "失败: " : "Failed: ")) + res.status()));
                        return null;
                    });
                } catch (RuntimeException busy) {
                    status.setText(zh ? "任务繁忙" : "Busy");
                }
            }).show();
        };
        compCard.addView(ui.button(zh ? "切换组件状态 (Root)" : "Toggle component state (Root)", applyComponent));

        var actions = ui.card(page);
        actions.addView(ui.button(zh ? "保存配置" : "Save settings", () -> {
            final String pkgs;
            final int userId;
            try {
                pkgs = normalizePackages(packages.getText().toString());
                userId = Integer.parseInt(userInput.getText().toString().trim());
                if (userId < 0 || userId > 21474) throw new IllegalArgumentException("userId");
            } catch (Exception bad) {
                status.setText(zh ? "包名或用户 ID 无效" : "Invalid package list or user ID");
                return;
            }
            Map<String, Object> changes = new LinkedHashMap<>();
            changes.put("enabled", enabled.isChecked());
            changes.put("stateGuard", stateGuard.isChecked());
            changes.put("discoveryFilter", discoveryFilter.isChecked());
            changes.put("hiddenPackages", pkgs);
            changes.put("userId", userId);
            try {
                worker.submit(() -> {
                    try {
                        var current = config.refresh();
                        if (config.patch(current.revision(), changes) == YConfigStore.Result.STALE)
                            throw new IllegalStateException("settings busy");
                        services.events().publish("yentrycleaner", YHostedTargetContext.REFRESH_TOPIC, "changed");
                        status.post(() -> {
                            packages.setText(pkgs);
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
