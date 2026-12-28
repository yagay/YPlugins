package com.yagay.yplugins.ypower;

import android.content.Context;
import android.view.View;
import com.yagay.common.YHostedViews;
import com.yagay.common.sdk.YCommon;
import com.yagay.common.sdk.concurrent.YTaskScope;
import com.yagay.common.sdk.plugin.hosted.*;
import com.yagay.common.sdk.plugin.hosted.YHostedPluginAccess;
import com.yagay.common.services.hosted.YHostedServices;
import java.util.*;
import org.json.JSONObject;

/** Hosted YPower configuration plugin backed by Common YHostedTargetProfiles. */
public final class PowerPlugin implements YHostedPlugin {
    private YHostedTargetProfiles profiles;
    private YHostedServices services;
    private YTaskScope worker;

    @Override
    public AutoCloseable start(Context app, YCommon common, YHostedPluginAccess access) throws Exception {
        services = YHostedServices.forPlugin(common, access);
        profiles = new YHostedTargetProfiles(services.config("ypower", YHostedTargetProfiles.schema()),
                PowerTarget.class.getName(), app.getPackageName());
        worker = new YTaskScope("ypower", 1, 16);
        return () -> worker.close();
    }

    @Override
    public List<YHostedTargetSpec> targetHooks() {
        return profiles.targets();
    }

    @Override
    public View createPage(Context context) {
        boolean zh = context.getResources().getConfiguration().getLocales().get(0).getLanguage().equals("zh");
        YHostedViews ui = new YHostedViews(context);
        var page = ui.page();

        var overview = ui.card(page);
        overview.addView(ui.label(zh ? "YPower 应用增强与检测策略" : "YPower app policies & detection rules"));
        overview.addView(ui.summary(zh
                ? "每个目标包名独立配置。排除系统核心进程。底层 HookProvider 与 C++ Native 追踪仍依赖目标进程 SO 支持及后续迁移。"
                : "Per-package profiles excluding protected system processes. Java HookProviders and C++ native tracing remain pending target-side SO delivery."));
        var target = ui.search(zh ? "目标包名或包名:进程" : "Package or package:process");
        overview.addView(target);
        var picker = ui.choices(List.of(zh ? "选择已有配置" : "Select saved profile"));
        overview.addView(picker);
        var status = ui.summary("");
        overview.addView(status);

        var flags = ui.card(page);
        var fileTrace = ui.switchControl(zh ? "文件与路径检测观察" : "File & path observation", true);
        var packageScan = ui.switchControl(zh ? "包扫描观察" : "Package scan observation", true);
        var propTrace = ui.switchControl(zh ? "系统属性观察" : "System property observation", true);
        var cmdTrace = ui.switchControl(zh ? "命令执行观察" : "Command execution observation", false);
        var debuggerTrace = ui.switchControl(zh ? "调试器检测观察" : "Debugger probe observation", false);
        flags.addView(fileTrace);
        flags.addView(packageScan);
        flags.addView(propTrace);
        flags.addView(cmdTrace);
        flags.addView(debuggerTrace);

        Runnable load = () -> {
            try {
                JSONObject j = new JSONObject(profiles.profiles().getOrDefault(target.getText().toString().trim(), "{}"));
                fileTrace.setChecked(j.optBoolean("fileTrace", true));
                packageScan.setChecked(j.optBoolean("packageScan", true));
                propTrace.setChecked(j.optBoolean("propTrace", true));
                cmdTrace.setChecked(j.optBoolean("cmdTrace", false));
                debuggerTrace.setChecked(j.optBoolean("debuggerTrace", false));
                status.setText(zh ? "已读取配置" : "Profile loaded");
            } catch (Exception e) {
                status.setText(zh ? "读取失败" : "Read failed");
            }
        };
        Runnable refresh = () -> {
            var names = new ArrayList<String>();
            names.add(zh ? "选择已有配置" : "Select saved profile");
            names.addAll(profiles.profiles().keySet());
            picker.setAdapter(ui.choices(names).getAdapter());
        };
        refresh.run();
        picker.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            public void onItemSelected(android.widget.AdapterView<?> p, View v, int position, long id) {
                if (position > 0) { target.setText(p.getItemAtPosition(position).toString()); load.run(); }
            }
            public void onNothingSelected(android.widget.AdapterView<?> p) {}
        });

        overview.addView(ui.button(zh ? "选择已安装应用" : "Pick installed app", () -> {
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
                        ui.dialog(zh ? "选择目标应用" : "Select target app", "").setMessage(null)
                                .setItems(labels, (d, w) -> { target.setText(entries.get(w)[1]); load.run(); }).show();
                    });
                    return null;
                });
            } catch (RuntimeException busy) {
                status.setText(zh ? "任务繁忙" : "Busy");
            }
        }));
        overview.addView(ui.button(zh ? "读取目标配置" : "Load target profile", load));

        var presetsCard = ui.card(page);
        presetsCard.addView(ui.label(zh ? "推荐观察规则预设" : "Recommended observation presets"));
        presetsCard.addView(ui.button(zh ? "短视频/媒体应用 (全路径/包/命令观察)" : "Short video / media (full trace)", () -> {
            fileTrace.setChecked(true); packageScan.setChecked(true); propTrace.setChecked(true); cmdTrace.setChecked(true); debuggerTrace.setChecked(true);
            status.setText(zh ? "已填充短视频/媒体应用观察预设" : "Short video / media preset applied");
        }));
        presetsCard.addView(ui.button(zh ? "社交与支付应用 (轻量包/属性观察)" : "Social & payment (lightweight trace)", () -> {
            fileTrace.setChecked(true); packageScan.setChecked(true); propTrace.setChecked(true); cmdTrace.setChecked(false); debuggerTrace.setChecked(false);
            status.setText(zh ? "已填充社交与支付应用观察预设" : "Social & payment preset applied");
        }));
        presetsCard.addView(ui.button(zh ? "游戏/高抗性应用 (命令/调试观察)" : "Games & anti-analysis (cmd & debugger)", () -> {
            fileTrace.setChecked(true); packageScan.setChecked(false); propTrace.setChecked(true); cmdTrace.setChecked(true); debuggerTrace.setChecked(true);
            status.setText(zh ? "已填充游戏与高抗性应用观察预设" : "Games & anti-analysis preset applied");
        }));

        var actions = ui.card(page);
        actions.addView(ui.button(zh ? "保存配置" : "Save profile", () -> {
            String process = target.getText().toString().trim();
            JSONObject j = new JSONObject();
            try {
                j.put("fileTrace", fileTrace.isChecked());
                j.put("packageScan", packageScan.isChecked());
                j.put("propTrace", propTrace.isChecked());
                j.put("cmdTrace", cmdTrace.isChecked());
                j.put("debuggerTrace", debuggerTrace.isChecked());
            } catch (Exception e) {
                status.setText(zh ? "编码失败" : "Encode failed");
                return;
            }
            save(process, j.toString(), status, refresh, zh);
        }));
        actions.addView(ui.button(zh ? "删除此配置" : "Delete this profile", () ->
                ui.dialog(zh ? "删除配置" : "Delete profile", target.getText().toString())
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(android.R.string.ok, (d, w) -> save(target.getText().toString().trim(), "{}", status, () -> { refresh.run(); load.run(); }, zh))
                        .show()));
        return ui.scroll(page);
    }

    private void save(String process, String raw, android.widget.TextView status, Runnable refresh, boolean zh) {
        try {
            worker.submit(() -> {
                try {
                    profiles.save(process, raw);
                    services.events().publish("ypower", YHostedTargetContext.REFRESH_TOPIC, "changed");
                    status.post(() -> { refresh.run(); status.setText(zh ? "已保存；请检查作用域或重启目标进程" : "Saved; check scope or restart target process"); });
                } catch (Exception e) {
                    status.post(() -> status.setText(zh ? "保存失败：目标或配置无效" : "Save failed: invalid target or profile"));
                }
                return null;
            });
        } catch (RuntimeException busy) {
            status.setText(zh ? "任务繁忙" : "Busy");
        }
    }
}
