package com.yagay.yplugins.ypower;

import android.content.Context;
import android.view.View;
import com.yagay.common.YHostedViews;
import com.yagay.common.sdk.YCommon;
import com.yagay.common.sdk.concurrent.YTaskScope;
import com.yagay.common.sdk.config.YConfigStore;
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
    private YCommon common;
    private Context application;
    private YConfigStore diagnosticsConfig;
    private final List<PowerDiagnostics.Finding> findings = new ArrayList<>();
    private final List<String> recent = Collections.synchronizedList(new ArrayList<>());
    private volatile AutoCloseable pendingExport;

    @Override
    public AutoCloseable start(Context app, YCommon common, YHostedPluginAccess access) throws Exception {
        this.common = common;
        this.application = app;
        services = YHostedServices.forPlugin(common, access);
        var schema = new LinkedHashMap<String, Object>(YHostedTargetProfiles.schema());
        schema.put("active", false);
        schema.put("startedAt", 0L);
        schema.put("lastReport", "");
        diagnosticsConfig = services.config("ypower", schema);
        profiles = new YHostedTargetProfiles(diagnosticsConfig, PowerTarget.class.getName(), app.getPackageName());
        worker = new YTaskScope("ypower", 1, 16);
        return () -> {
            synchronized (this) {
                AutoCloseable old = pendingExport;
                pendingExport = null;
                if (old != null) try { old.close(); } catch (Exception ignored) {}
            }
            worker.close();
        };
    }

    private void note(String message) {
        String stamp = new java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        synchronized (recent) {
            recent.add(0, stamp + "  " + message);
            while (recent.size() > 24) recent.remove(recent.size() - 1);
        }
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
        var rootPage = ui.page();
        var diagPage = ui.page();
        var hostPage = ui.page();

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
        var systemIdentity = ui.switchControl(zh ? "模拟系统应用身份（isSystemApp）" : "Simulate System App identity (isSystemApp)", false);
        var permissionGrant = ui.switchControl(zh ? "模拟应用侧权限检查为已授予" : "Simulate app-side permission checks as granted", false);
        var tracePermissions = ui.switchControl(zh ? "权限检查观察" : "Permission check observation", false);
        var traceExceptions = ui.switchControl(zh ? "异常观察（配置项）" : "Exception observation (config)", false);
        var traceSecurityApis = ui.switchControl(zh ? "安全 API 观察（权限/加载）" : "Security API observation (permission/load)", false);
        var traceStacks = ui.switchControl(zh ? "堆栈查询观察（配置项）" : "Stack query observation (config)", false);
        var traceNative = ui.switchControl(zh ? "原生库加载观察" : "Native library load observation", false);
        var traceSyscalls = ui.switchControl(zh ? "系统调用观察（需宿主原生追踪）" : "Syscall observation (host native trace required)", false);
        flags.addView(systemIdentity);
        flags.addView(permissionGrant);
        flags.addView(tracePermissions);
        flags.addView(traceExceptions);
        flags.addView(traceSecurityApis);
        flags.addView(traceStacks);
        flags.addView(traceNative);
        flags.addView(traceSyscalls);

        Runnable load = () -> {
            try {
                JSONObject j = new JSONObject(profiles.profiles().getOrDefault(target.getText().toString().trim(), "{}"));
                fileTrace.setChecked(j.optBoolean("fileTrace", true));
                packageScan.setChecked(j.optBoolean("packageScan", true));
                propTrace.setChecked(j.optBoolean("propTrace", true));
                cmdTrace.setChecked(j.optBoolean("cmdTrace", false));
                debuggerTrace.setChecked(j.optBoolean("debuggerTrace", false));
                systemIdentity.setChecked(j.optBoolean("systemIdentity", false));
                permissionGrant.setChecked(j.optBoolean("permissionGrant", false));
                tracePermissions.setChecked(j.optBoolean("tracePermissions", false));
                traceExceptions.setChecked(j.optBoolean("traceExceptions", false));
                traceSecurityApis.setChecked(j.optBoolean("traceSecurityApis", false));
                traceStacks.setChecked(j.optBoolean("traceStacks", false));
                traceNative.setChecked(j.optBoolean("traceNative", false));
                traceSyscalls.setChecked(j.optBoolean("traceSyscalls", false));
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
                j.put("systemIdentity", systemIdentity.isChecked());
                j.put("permissionGrant", permissionGrant.isChecked());
                j.put("tracePermissions", tracePermissions.isChecked());
                j.put("traceExceptions", traceExceptions.isChecked());
                j.put("traceSecurityApis", traceSecurityApis.isChecked());
                j.put("traceStacks", traceStacks.isChecked());
                j.put("traceNative", traceNative.isChecked());
                j.put("traceSyscalls", traceSyscalls.isChecked());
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

        var rootCard = ui.card(rootPage);
        rootCard.addView(ui.label(zh ? "Root 增强（需要 YPlugs 授权 Root）" : "Root enhancement (requires Root in YPlugs)"));
        rootCard.addView(ui.summary(zh
                ? "按目标包应用 Doze 白名单、后台 AppOps、待机活跃、后台数据白名单与已声明危险权限授予；仅作用于上面填写的目标包名。"
                : "Applies Doze whitelist, background AppOps, active standby bucket, background-data whitelist and declared dangerous permission grants for the target package above."));
        var doze = ui.switchControl(zh ? "Doze 白名单" : "Doze whitelist", true);
        var backgroundOps = ui.switchControl(zh ? "后台运行 AppOps（RUN_IN_BACKGROUND 等）" : "Background AppOps (RUN_IN_BACKGROUND etc.)", true);
        var standbyActive = ui.switchControl(zh ? "待机桶设为 active" : "Standby bucket active", true);
        var backgroundData = ui.switchControl(zh ? "后台数据白名单" : "Background data whitelist", false);
        var autoGrant = ui.switchControl(zh ? "自动授予已声明的危险权限" : "Grant declared dangerous permissions", false);
        rootCard.addView(doze); rootCard.addView(backgroundOps); rootCard.addView(standbyActive);
        rootCard.addView(backgroundData); rootCard.addView(autoGrant);
        var rootStatus = ui.summary("");
        rootCard.addView(ui.button(zh ? "应用 Root 增强" : "Apply root enhancement", () -> {
            if (!"authorized".equals(services.permissions().root()) || !services.capabilityGranted("root")) {
                rootStatus.setText(zh ? "请先在 YPlugs 授权 Root" : "Authorize Root in YPlugs first");
                return;
            }
            String pkg = target.getText().toString().trim().split(":", 2)[0];
            if (!pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) {
                rootStatus.setText(zh ? "包名无效" : "Invalid package");
                return;
            }
            final boolean fDoze = doze.isChecked(), fOps = backgroundOps.isChecked(), fStandby = standbyActive.isChecked(),
                    fData = backgroundData.isChecked(), fGrant = autoGrant.isChecked();
            rootStatus.setText(zh ? "正在应用…" : "Applying…");
            try {
                worker.submit(() -> {
                    String result = applyRootEnhancement(context, pkg, fDoze, fOps, fStandby, fData, fGrant);
                    rootStatus.post(() -> rootStatus.setText(result));
                    return null;
                });
            } catch (RuntimeException busy) {
                rootStatus.setText(zh ? "任务繁忙" : "Busy");
            }
        }));
        rootCard.addView(ui.button(zh ? "撤销 Root 增强" : "Reset root enhancement", () -> {
            if (!"authorized".equals(services.permissions().root()) || !services.capabilityGranted("root")) {
                rootStatus.setText(zh ? "请先在 YPlugs 授权 Root" : "Authorize Root in YPlugs first");
                return;
            }
            String pkg = target.getText().toString().trim().split(":", 2)[0];
            if (!pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) {
                rootStatus.setText(zh ? "包名无效" : "Invalid package");
                return;
            }
            rootStatus.setText(zh ? "正在撤销…" : "Resetting…");
            try {
                worker.submit(() -> {
                    String result = resetRootEnhancement(context, pkg);
                    rootStatus.post(() -> rootStatus.setText(result));
                    return null;
                });
            } catch (RuntimeException busy) {
                rootStatus.setText(zh ? "任务繁忙" : "Busy");
            }
        }));
        rootCard.addView(rootStatus);

        var recommended = ui.card(page);
        recommended.addView(ui.label(zh ? "推荐应用（一键应用观察配置）" : "Recommended apps (one-tap observation profile)"));
        recommended.addView(ui.summary(zh
                ? "内置规则来自 YSuite YPower：抖音、抖音极速版、红果免费短剧、红果短剧海外版。默认仅启用诊断型观察，不开启身份/权限模拟。"
                : "Built-in rules from YSuite YPower: Douyin, Douyin Lite, Hongguo and Hongguo Overseas. Only diagnostic observation is enabled by default; identity/permission simulation stays off."));
        String[][] recommendedApps = {
                {"com.ss.android.ugc.aweme", "抖音", "Douyin"},
                {"com.ss.android.ugc.aweme.lite", "抖音极速版", "Douyin Lite"},
                {"com.phoenix.read", "红果免费短剧", "Hongguo"},
                {"com.phoenix.read.oversea.gp", "红果短剧海外版", "Hongguo Overseas"}
        };
        for (String[] app : recommendedApps) {
            recommended.addView(ui.button((zh ? app[1] : app[2]) + " · " + app[0], () -> {
                target.setText(app[0]);
                fileTrace.setChecked(true); packageScan.setChecked(true); propTrace.setChecked(true);
                cmdTrace.setChecked(true); debuggerTrace.setChecked(true);
                systemIdentity.setChecked(false); permissionGrant.setChecked(false);
                tracePermissions.setChecked(false); traceExceptions.setChecked(false); traceSecurityApis.setChecked(false);
                traceStacks.setChecked(false); traceNative.setChecked(false); traceSyscalls.setChecked(false);
                try {
                    JSONObject j = new JSONObject();
                    j.put("fileTrace", true); j.put("packageScan", true); j.put("propTrace", true);
                    j.put("cmdTrace", true); j.put("debuggerTrace", true);
                    j.put("systemIdentity", false); j.put("permissionGrant", false);
                    j.put("tracePermissions", false); j.put("traceExceptions", false); j.put("traceSecurityApis", false);
                    j.put("traceStacks", false); j.put("traceNative", false); j.put("traceSyscalls", false);
                    save(app[0], j.toString(), status, refresh, zh);
                } catch (Exception e) {
                    status.setText(zh ? "编码失败" : "Encode failed");
                }
            }));
        }
        var diagCard = ui.card(diagPage);
        diagCard.addView(ui.label(zh ? "诊断中心（YSuite 规则目录）" : "Diagnostics center (YSuite rule catalog)"));
        var diagSummary = ui.summary("");
        var diagList = ui.list();
        final List<PowerDiagnostics.Finding>[] visibleFindings = new List[]{List.of()};
        Runnable renderDiag = () -> {
            var counts = PowerDiagnostics.categoryCounts();
            var text = new StringBuilder();
            text.append(zh ? "规则目录：" : "Rule catalog: ").append(PowerDiagnostics.catalog().size()).append(zh ? " 条 · 分类 " : " rules · ").append(counts.size()).append(zh ? " 个" : " categories");
            for (var entry : counts.entrySet()) text.append(" · ").append(entry.getKey()).append(' ').append(entry.getValue());
            synchronized (findings) {
                visibleFindings[0] = new ArrayList<>(findings);
                if (!findings.isEmpty()) {
                    var summary = PowerDiagnostics.summarize(findings);
                    text.append("\n").append(zh ? "最近检测：" : "Last scan: ");
                    for (var entry : summary.entrySet()) text.append(entry.getKey()).append(' ').append(entry.getValue()).append("  ");
                } else {
                    text.append("\n").append(zh ? "尚未运行环境检测" : "No environment scan yet");
                }
            }
            diagSummary.setText(text.toString());
            ui.setRows(diagList, visibleFindings[0].stream().map(f -> {
                var rule = PowerDiagnostics.rule(f.ruleId());
                String title = rule == null ? f.ruleId() : (zh ? rule.titleZh() : rule.titleEn());
                return f.status() + " · " + f.category() + " · " + f.ruleId() + "\n" + title
                    + (f.evidence() == null || f.evidence().isEmpty() ? "" : "\n" + f.evidence());
            }).toList());
        };
        renderDiag.run();
        diagCard.addView(diagSummary);
        diagCard.addView(ui.button(zh ? "运行环境检测" : "Run environment scan", () -> {
            diagSummary.setText(zh ? "正在检测…" : "Scanning…");
            try {
                worker.submit(() -> {
                    try {
                        boolean rootAuthorized = "authorized".equals(services.permissions().root()) && services.capabilityGranted("root");
                        var result = PowerDiagnostics.run(context, services, rootAuthorized);
                        synchronized (findings) {
                            findings.clear();
                            findings.addAll(result);
                        }
                        try {
                            var report = PowerDiagnostics.toJson(result, PowerDiagnostics.summarize(result));
                            var current = diagnosticsConfig.refresh();
                            String raw = report.toString();
                            diagnosticsConfig.patch(current.revision(), Map.of("lastReport", raw.length() > 24000 ? raw.substring(0, 24000) : raw));
                        } catch (Exception ignored) {}
                        note(zh ? "运行环境检测" : "Environment scan");
                        page.post(() -> { renderDiag.run(); status.setText(zh ? "环境检测完成" : "Environment scan complete"); });
                    } catch (Exception error) {
                        page.post(() -> { diagSummary.setText(zh ? "检测失败" : "Scan failed"); status.setText(zh ? "检测失败" : "Scan failed"); });
                    }
                    return null;
                });
            } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
        }));
        diagCard.addView(ui.button(zh ? "分析 YPowerTrace 日志与退出信息" : "Analyze YPowerTrace logs & exit info", () -> {
            String pkg = target.getText().toString().trim().split(":", 2)[0];
            if (!pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) { status.setText(zh ? "请先填写目标包名" : "Enter a target package first"); return; }
            diagSummary.setText(zh ? "正在分析追踪日志…" : "Analyzing trace logs…");
            try {
                worker.submit(() -> {
                    String text = analyzeTrace(pkg, zh);
                    page.post(() -> {
                        diagSummary.setText(text.length() > 800 ? text.substring(0, 800) + "…" : text);
                        ui.dialog(zh ? "YPowerTrace 日志分析" : "YPowerTrace log analysis", text)
                            .setPositiveButton(zh ? "复制" : "Copy", (d, w) -> {
                                try { services.device().writeClipboard("YPower trace", text); } catch (SecurityException denied) {}
                                status.setText(zh ? "已复制分析结果" : "Analysis copied");
                            }).setNegativeButton(android.R.string.cancel, null).show();
                    });
                    return null;
                });
            } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
        }));
        diagCard.addView(ui.button(zh ? "静态扫描目标 APK API" : "Static scan target APK APIs", () -> {
            String pkg = target.getText().toString().trim().split(":", 2)[0];
            if (!pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) { status.setText(zh ? "请先填写目标包名" : "Enter a target package first"); return; }
            if (!"authorized".equals(services.permissions().root())) { status.setText(zh ? "请先在 YPlugs 授权 Root" : "Authorize Root in YPlugs first"); return; }
            diagSummary.setText(zh ? "正在静态扫描 APK DEX…" : "Scanning APK DEX…");
            try {
                worker.submit(() -> {
                    String text = scanStaticApis(pkg, zh);
                    page.post(() -> {
                        diagSummary.setText(text.length() > 800 ? text.substring(0, 800) + "…" : text);
                        ui.dialog(zh ? "APK 静态 API 扫描" : "APK static API scan", text)
                            .setPositiveButton(zh ? "复制" : "Copy", (d, w) -> {
                                try { services.device().writeClipboard("YPower static scan", text); } catch (SecurityException denied) {}
                                status.setText(zh ? "已复制扫描结果" : "Scan copied");
                            }).setNegativeButton(android.R.string.cancel, null).show();
                    });
                    return null;
                });
            } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
        }));
        diagCard.addView(ui.button(zh ? "生成修复建议" : "Generate fix recommendations", () -> {
            List<PowerDiagnostics.Finding> snapshotFindings;
            synchronized (findings) { snapshotFindings = new ArrayList<>(findings); }
            if (snapshotFindings.isEmpty()) { status.setText(zh ? "请先运行环境检测" : "Run an environment scan first"); return; }
            String advice = recommendations(snapshotFindings, zh);
            ui.dialog(zh ? "修复建议" : "Fix recommendations", advice)
                .setPositiveButton(zh ? "复制" : "Copy", (d, w) -> {
                    try { services.device().writeClipboard("YPower recommendations", advice); } catch (SecurityException denied) {}
                    status.setText(zh ? "已复制修复建议" : "Recommendations copied");
                }).setNegativeButton(android.R.string.cancel, null).show();
        }));
        diagCard.addView(ui.button(zh ? "查看规则目录" : "View rule catalog", () -> {
            var counts = PowerDiagnostics.categoryCounts();
            var categories = new ArrayList<>(counts.keySet());
            String[] labels = categories.stream().map(c -> c + " (" + counts.get(c) + ")").toArray(String[]::new);
            ui.dialog(zh ? "规则分类" : "Rule categories", "").setMessage(null)
                .setNegativeButton(android.R.string.cancel, null)
                .setItems(labels, (d, which) -> {
                    var rules = PowerDiagnostics.rulesFor(categories.get(which));
                    var ruleLabels = rules.stream().map(r -> r.id() + "\n" + (zh ? r.titleZh() + " — " + r.descZh() : r.titleEn() + " — " + r.descEn())).toArray(String[]::new);
                    ui.dialog(categories.get(which), "").setMessage(null).setPositiveButton(android.R.string.ok, null)
                        .setItems(ruleLabels, null).show();
                }).show();
        }));
        var diagSessionSwitch = ui.switchControl(zh ? "诊断会话进行中" : "Diagnostics session active", diagnosticsConfig.snapshot().values().flag("active", false));
        diagCard.addView(diagSessionSwitch);
        diagCard.addView(ui.button(zh ? "保存诊断会话状态" : "Save diagnostics session state", () -> {
            try {
                worker.submit(() -> {
                    try {
                        var current = diagnosticsConfig.refresh();
                        boolean active = diagSessionSwitch.isChecked();
                        diagnosticsConfig.patch(current.revision(), Map.of("active", active,
                            "startedAt", active ? (current.values().longValue("startedAt", 0L) > 0 ? current.values().longValue("startedAt", 0L) : System.currentTimeMillis()) : 0L));
                        note(active ? (zh ? "开始诊断会话" : "Diagnostics session started") : (zh ? "停止诊断会话" : "Diagnostics session stopped"));
                        page.post(() -> status.setText(zh ? "诊断会话状态已保存" : "Diagnostics session saved"));
                    } catch (Exception error) {
                        page.post(() -> status.setText(zh ? "诊断会话保存失败" : "Could not save diagnostics session"));
                    }
                    return null;
                });
            } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
        }));
        diagCard.addView(diagList);
        diagCard.addView(ui.button(zh ? "导出诊断报告 JSON" : "Export diagnostics report JSON", () -> {
            if (!services.capabilityGranted("documents")) {
                status.setText(zh ? "请在 YPlugs 为 YPower 授权文件夹访问" : "Grant YPower folder access in YPlugs");
                return;
            }
            synchronized (this) {
                AutoCloseable old = pendingExport;
                pendingExport = null;
                if (old != null) try { old.close(); } catch (Exception ignored) {}
                try {
                    pendingExport = services.requestTree(selection -> {
                        if (selection.tree() == null || !selection.writable()) {
                            status.setText(zh ? "目录没有写权限" : "Folder write access unavailable");
                            return;
                        }
                        try {
                            worker.submit(() -> {
                                try {
                                    var report = new JSONObject();
                                    report.put("generatedAt", System.currentTimeMillis());
                                    report.put("permissions", services.permissions().toString());
                                    synchronized (findings) {
                                        report.put("findings", PowerDiagnostics.toJson(new ArrayList<>(findings), PowerDiagnostics.summarize(findings)).getJSONArray("findings"));
                                    }
                                    report.put("profileTargets", new org.json.JSONArray(new ArrayList<>(profiles.profiles().keySet())));
                                    report.put("diagnosticsConfig", new JSONObject(diagnosticsConfig.snapshot().values().snapshot()));
                                    report.put("hostDiagnostics", common == null ? "" : common.diagnostics().toString());
                                    synchronized (recent) { report.put("recentOperations", new org.json.JSONArray(new ArrayList<>(recent))); }
                                    String json = report.toString(2);
                                    var root = services.openTree(application, selection.tree()).root();
                                    var resolver = application.getContentResolver();
                                    if (resolver.getPersistedUriPermissions().stream().noneMatch(grant -> selection.tree().equals(grant.getUri()) && grant.isWritePermission()))
                                        throw new java.io.IOException("write grant unavailable");
                                    var document = android.provider.DocumentsContract.createDocument(resolver, root, "application/json", "YPower-diagnostics-" + System.currentTimeMillis() + ".json");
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
                } catch (RuntimeException error) {
                    status.setText(zh ? "请在 YPlugs 为 YPower 授权文件夹访问" : "Grant YPower folder access in YPlugs");
                }
            }
        }));
        diagCard.addView(ui.button(zh ? "清空检测结果" : "Clear scan results", () -> {
            synchronized (findings) { findings.clear(); }
            renderDiag.run();
        }));

        var hostCard=ui.card(hostPage);
        hostCard.addView(ui.label(zh?"YPlugs 宿主能力":"YPlugs host capabilities"));
        var hostStatus=ui.summary(zh?"原生追踪与安全审计由 YPlugs 宿主代为执行":"Native trace and security audit run in the YPlugs host");
        hostCard.addView(hostStatus);
        hostCard.addView(ui.button(zh?"宿主原生追踪（atrace 8 秒）":"Host native trace (atrace 8s)",()->{
            hostStatus.setText(zh?"正在请求宿主追踪…":"Requesting host trace...");
            try {
                worker.submit(()->{
                    var response=HostCapabilityClient.call(services,"ypower","power.native_trace",
                            new JSONObject().put("action","capture").put("seconds",8));
                    String text=response.optBoolean("ok")
                            ?(zh?"宿主追踪完成：":"Host trace complete: ")+response.optString("status")
                            +"\n"+response.optString("output","")
                            :(zh?"宿主追踪失败：":"Host trace failed: ")+response.optString("status")+" "+response.optString("reason");
                    final String summary=text.substring(0,Math.min(text.length(),4000));
                    page.post(()->hostStatus.setText(summary));
                    return null;
                });
            }catch(RuntimeException busy){hostStatus.setText(zh?"任务繁忙":"Busy");}
        }));
        hostCard.addView(ui.button(zh?"宿主安全审计（SELinux/UID/包）":"Host security audit (SELinux/UID/package)",()->{
            String pkg=target.getText().toString().trim();
            try {
                worker.submit(()->{
                    var args=new JSONObject().put("action","audit");
                    if(!pkg.isEmpty())args.put("package",pkg);
                    var response=HostCapabilityClient.call(services,"ypower","power.security_audit",args);
                    String text=response.optBoolean("ok")
                            ?response.optString("output","")
                            :(zh?"审计失败：":"Audit failed: ")+response.optString("status")+" "+response.optString("reason");
                    final String summary=text.substring(0,Math.min(text.length(),4000));
                    page.post(()->hostStatus.setText(summary));
                    return null;
                });
            }catch(RuntimeException busy){hostStatus.setText(zh?"任务繁忙":"Busy");}
        }));
        return ui.paged(
                zh ? List.of("配置", "Root", "诊断", "宿主") : List.of("Profile", "Root", "Diagnostics", "Host"),
                List.of(ui.scroll(page), ui.scroll(rootPage), ui.scroll(diagPage), ui.scroll(hostPage)));
    }

    private String analyzeTrace(String pkg, boolean zh) {
        String command = "echo '=== YPowerTrace events ==='; " +
            "logcat -d -t 3000 2>/dev/null | grep -aE 'ypower|YPower|file_probe|pkg_probe|prop_probe|cmd_probe|debug_probe|perm_probe|native_load|stack_probe|power_ready' | tail -n 500; " +
            "echo; echo '=== exit info ==='; dumpsys activity exit-info " + shellQuote(pkg) + " 2>/dev/null | head -n 160; " +
            "echo; echo '=== process ==='; ps -A -o PID,PPID,UID,RSS,NAME 2>/dev/null | grep " + shellQuote(pkg) + " | head -n 20";
        try {
            var result = services.runRoot(command, 25, 128 * 1024, false);
            if (!result.ok()) return (zh ? "采集失败：" : "Collect failed: ") + result.status();
            String raw = result.output();
            var counts = new LinkedHashMap<String, Integer>();
            for (String token : new String[]{"file_probe", "pkg_probe", "prop_probe", "cmd_probe", "debug_probe", "perm_probe", "native_load", "stack_probe", "power_ready"}) {
                int count = 0, index = 0;
                while ((index = raw.indexOf(token, index)) >= 0) { count++; index += token.length(); }
                if (count > 0) counts.put(token, count);
            }
            var out = new StringBuilder();
            out.append(zh ? "目标：" : "Target: ").append(pkg).append('\n');
            out.append(zh ? "事件聚合：" : "Event totals: ");
            if (counts.isEmpty()) out.append(zh ? "未发现事件码" : "no event codes");
            else for (var entry : counts.entrySet()) out.append(entry.getKey()).append('=').append(entry.getValue()).append("  ");
            out.append("\n\n").append(raw);
            String text = out.toString();
            return text.length() > 12000 ? text.substring(0, 12000) + "\n[truncated]" : text;
        } catch (RuntimeException error) {
            return (zh ? "采集异常：" : "Collect error: ") + error.getClass().getSimpleName();
        }
    }

    private String scanStaticApis(String pkg, boolean zh) {
        String command = "apk=$(pm path " + shellQuote(pkg) + " 2>/dev/null | head -n 1 | cut -d: -f2); " +
            "echo \"apk=$apk\"; [ -n \"$apk\" ] || exit 0; " +
            "echo '=== dex API references ==='; " +
            "unzip -p \"$apk\" 'classes*.dex' 2>/dev/null | grep -aoE 'Landroid/os/Debug;|getprop|/system/bin/su|/system/xbin/su|magisk|kernelsu|frida|xposed|lsposed|ptrace|Runtime;->exec|System;->loadLibrary|checkPermission|getStackTrace|/proc/self|/data/adb|getInstalledPackages|getPackageInfo' | sort | uniq -c | sort -rn | head -n 80; " +
            "echo '=== native libraries ==='; unzip -l \"$apk\" 2>/dev/null | grep -E '\\.so$' | head -n 40; " +
            "echo '=== manifest flags ==='; dumpsys package " + shellQuote(pkg) + " 2>/dev/null | grep -E 'flags=|versionName|targetSdk|DEBUGGABLE' | head -n 20";
        try {
            var result = services.runRoot(command, 30, 96 * 1024, false);
            if (!result.ok()) return (zh ? "扫描失败：" : "Scan failed: ") + result.status();
            String raw = result.output();
            return (zh ? "静态扫描（仅本地 Root 读取，不修改 APK）\n" : "Static scan (read-only via Root; APK untouched)\n") + raw;
        } catch (RuntimeException error) {
            return (zh ? "扫描异常：" : "Scan error: ") + error.getClass().getSimpleName();
        }
    }

    private static String recommendations(List<PowerDiagnostics.Finding> findings, boolean zh) {
        var out = new StringBuilder();
        int hits = 0;
        for (var finding : findings) {
            if (!"HIT".equals(finding.status())) continue;
            hits++;
            String advice = switch (finding.category()) {
                case "root", "mount" -> zh ? "隐藏 Root 路径与挂载痕迹（DenyList / Hide My Applist），避免目标应用读取 /data/adb 与 overlay 挂载。" : "Hide root paths and mounts (DenyList / Hide My Applist) so the app cannot read /data/adb or overlay mounts.";
                case "hook" -> zh ? "检查 LSPosed 作用域，仅对必要应用启用模块，并隐藏 Hook 框架映射。" : "Review LSPosed scope, enable modules only for required apps and hide hook framework maps.";
                case "debugger" -> zh ? "关闭 USB 调试和开发者选项中的调试器，重启目标进程后复测。" : "Disable USB debugging and debugger attachment, restart the target process and rescan.";
                case "package" -> zh ? "隐藏 Root/模块管理器应用（工作资料、多用户或 HMA 隔离）。" : "Hide root/module manager apps via work profile, secondary user or HMA isolation.";
                case "property" -> zh ? "设备属性暴露了 Bootloader/调试状态，考虑完整性修复模块并避免 test-keys。" : "Device properties expose bootloader/debug state; consider integrity fixes and avoid test-keys.";
                case "selinux" -> zh ? "保持 SELinux Enforcing，避免 permissive 模式。" : "Keep SELinux enforcing and avoid permissive mode.";
                case "command" -> zh ? "目标应用检测 su/getprop/mount/getenforce，结合 YPowerTrace 事件定位调用路径。" : "Target probes su/getprop/mount/getenforce; use YPowerTrace events to locate call paths.";
                case "static" -> zh ? "DEX 中存在检测相关字符串，考虑代码混淆/移除检测引用。" : "DEX contains detection strings; consider obfuscation or removing detection references.";
                case "native", "binder" -> zh ? "原生层存在探测行为，使用宿主原生追踪（atrace）进一步确认。" : "Native-layer probing observed; confirm with host native tracing (atrace).";
                default -> zh ? "检查对应规则证据并复测。" : "Review the rule evidence and rescan.";
            };
            out.append("• ").append(finding.ruleId()).append(" (").append(finding.category()).append("): ").append(advice);
            if (finding.evidence() != null && !finding.evidence().isBlank()) out.append("  [").append(finding.evidence().substring(0, Math.min(120, finding.evidence().length()))).append("]");
            out.append('\n');
        }
        if (hits == 0) return zh ? "未发现命中项，无需修复。可继续使用诊断会话与追踪日志观察。" : "No hits found; no fix needed. Continue with diagnostics session and trace logs.";
        return out.toString();
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private void runCommand(StringBuilder log, String label, String command) {
        try {
            var result = services.runRoot(command, 10, 16 * 1024, false);
            log.append(result.ok() ? "OK " : "FAIL ").append(label);
            if (!result.ok()) log.append(" (").append(result.status()).append(')');
            log.append('\n');
        } catch (RuntimeException error) {
            log.append("ERR ").append(label).append('\n');
        }
    }

    private String applyRootEnhancement(Context context, String pkg, boolean doze, boolean ops, boolean standby,
                                        boolean data, boolean grant) {
        StringBuilder log = new StringBuilder();
        final int uid;
        try {
            uid = context.getPackageManager().getApplicationInfo(pkg, 0).uid;
        } catch (Exception e) {
            return "Package not found: " + pkg;
        }
        String qp = shellQuote(pkg);
        runCommand(log, "Doze", (doze ? "cmd deviceidle whitelist +" : "cmd deviceidle whitelist -") + qp);
        if (ops) {
            runCommand(log, "RUN_IN_BACKGROUND", "cmd appops set " + qp + " RUN_IN_BACKGROUND allow || true");
            runCommand(log, "RUN_ANY_IN_BACKGROUND", "cmd appops set " + qp + " RUN_ANY_IN_BACKGROUND allow || true");
            runCommand(log, "START_FOREGROUND", "cmd appops set " + qp + " START_FOREGROUND allow || true");
        } else {
            runCommand(log, "RUN_IN_BACKGROUND reset", "cmd appops set " + qp + " RUN_IN_BACKGROUND default || true");
            runCommand(log, "RUN_ANY_IN_BACKGROUND reset", "cmd appops set " + qp + " RUN_ANY_IN_BACKGROUND default || true");
        }
        if (standby) {
            runCommand(log, "Standby active", "am set-inactive " + qp + " false; am set-standby-bucket " + qp + " active || true");
        }
        if (data) {
            runCommand(log, "Background data", "cmd netpolicy add restrict-background-whitelist " + uid + " || true");
        }
        if (grant) {
            try {
                var info = context.getPackageManager().getPackageInfo(pkg, android.content.pm.PackageManager.GET_PERMISSIONS);
                if (info.requestedPermissions != null) {
                    for (String permission : info.requestedPermissions) {
                        try {
                            var pi = context.getPackageManager().getPermissionInfo(permission, 0);
                            int base = pi.protectionLevel & android.content.pm.PermissionInfo.PROTECTION_MASK_BASE;
                            if (base != android.content.pm.PermissionInfo.PROTECTION_DANGEROUS) continue;
                            if (permission.contains("'") || permission.contains(" ")) continue;
                            var result = services.runRoot("pm grant --user current " + qp + " " + shellQuote(permission), 8, 4096, false);
                            log.append(result.ok() ? "Granted " : "Could not grant ").append(permission).append('\n');
                        } catch (Exception ignored) {
                        }
                    }
                }
            } catch (Exception e) {
                log.append("Permission scan failed\n");
            }
        }
        String result = log.toString().trim();
        return result.isEmpty() ? "No changes" : result;
    }

    private String resetRootEnhancement(Context context, String pkg) {
        StringBuilder log = new StringBuilder();
        String qp = shellQuote(pkg);
        runCommand(log, "Doze -", "cmd deviceidle whitelist -" + qp);
        runCommand(log, "RUN_IN_BACKGROUND reset", "cmd appops set " + qp + " RUN_IN_BACKGROUND default || true");
        runCommand(log, "RUN_ANY_IN_BACKGROUND reset", "cmd appops set " + qp + " RUN_ANY_IN_BACKGROUND default || true");
        runCommand(log, "START_FOREGROUND reset", "cmd appops set " + qp + " START_FOREGROUND default || true");
        try {
            int uid = context.getPackageManager().getApplicationInfo(pkg, 0).uid;
            runCommand(log, "Background data reset", "cmd netpolicy remove restrict-background-whitelist " + uid + " || true");
        } catch (Exception ignored) {
        }
        String result = log.toString().trim();
        return result.isEmpty() ? "No changes" : result;
    }

    private void save(String process, String raw, android.widget.TextView status, Runnable refresh, boolean zh) {
        try {
            worker.submit(() -> {
                try {
                    profiles.save(process, raw);
                    if(services.capabilityGranted("host_events"))services.events().publish("ypower", YHostedTargetContext.REFRESH_TOPIC, "changed");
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
