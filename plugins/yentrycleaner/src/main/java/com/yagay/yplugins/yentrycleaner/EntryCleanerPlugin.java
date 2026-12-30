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
import org.json.JSONObject;
import java.text.SimpleDateFormat;
import java.util.*;

/** Hosted YEntryCleaner plugin with rule categories, priority editing, locks, extended entries and backups. */
public final class EntryCleanerPlugin implements YHostedPlugin {
    private static final int MAX_LIST_LEN = 1024;
    private YHostedServices services;
    private YConfigStore config;
    private YTaskScope worker;
    private Context application;
    private volatile AutoCloseable pendingExport;
    private final List<String> recent = Collections.synchronizedList(new ArrayList<>());

    @Override
    public AutoCloseable start(Context application, YCommon common, YHostedPluginAccess access) throws Exception {
        this.application = application;
        services = YHostedServices.forPlugin(common, access);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("enabled", false);
        schema.put("stateGuard", false);
        schema.put("discoveryFilter", false);
        schema.put("hiddenPackages", "");
        schema.put("userId", 0);
        schema.put("displayMode", "hide");
        schema.put("share", "");
        schema.put("open", "");
        schema.put("browser", "");
        schema.put("text", "");
        schema.put("contextRules", "");
        schema.put("disabledComponents", "");
        schema.put("lockedComponents", "");
        config = services.config("yentrycleaner", schema);
        worker = new YTaskScope("yentrycleaner", 1, 8);
        return () -> {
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

    /** Preserves user order because list order is the resolver priority order. */
    private static String normalizeOrdered(String raw) {
        Set<String> list = new LinkedHashSet<>();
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
        targetConfig.put("mode", v.text("displayMode", "hide"));
        targetConfig.put("list.share", v.text("share", ""));
        targetConfig.put("list.multiShare", v.text("share", ""));
        targetConfig.put("list.open", v.text("open", ""));
        targetConfig.put("list.browser", v.text("browser", ""));
        targetConfig.put("list.text", v.text("text", ""));
        targetConfig.put("context.rules", v.text("contextRules", ""));
        if (v.flag("stateGuard", false)) {
            List<String> keys = parseComponentKeys(v.text("disabledComponents", ""));
            targetConfig.put("guard.count", Integer.toString(Math.min(48, keys.size())));
            for (int i = 0; i < Math.min(48, keys.size()); i++) {
                targetConfig.put("guard." + i, keys.get(i));
            }
        }
        return List.of(new YHostedTargetSpec("android", "system_server", EntryCleanerTarget.class.getName(), targetConfig));
    }

    private static List<String> parseComponentKeys(String raw) {
        Set<String> out = new LinkedHashSet<>();
        for (String token : raw.split("[;\\s]+")) {
            if (token.isEmpty()) continue;
            if (!token.matches("[0-9]+\\|[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+\\|[A-Za-z_$][A-Za-z0-9_.$]*"))
                throw new IllegalArgumentException("invalid component key");
            out.add(token);
        }
        return new ArrayList<>(out);
    }

    private static String joinDisabledComponents(List<String> keys) {
        return String.join(";", keys);
    }

    private static List<String> normalizeSafe(String raw) {
        List<String> out = new ArrayList<>();
        for (String part : raw.split("[,;\\s]+")) {
            if (!part.isEmpty() && YPluginProtocol.validPackage(part)) out.add(part);
        }
        return out;
    }

    private static String componentKey(int userId, String pkg, String cls) {
        return userId + "|" + pkg + "|" + cls;
    }

    @Override
    public View createPage(Context context) {
        boolean zh = context.getResources().getConfiguration().getLocales().get(0).getLanguage().equals("zh");
        YHostedViews ui = new YHostedViews(context);
        var page = ui.page();
        var rulesPage = ui.page();
        var compPage = ui.page();
        var hostPage = ui.page();
        var values = config.snapshot().values();

        var overview = ui.card(page);
        overview.addView(ui.label(zh ? "YEntryCleaner 分享与打开方式清理" : "YEntryCleaner entry cleanup"));
        overview.addView(ui.summary(zh
                ? "默认关闭，不自动请求 system_server 作用域或 Root。启用后 system_server 入口会按下方规则过滤分享、打开方式、浏览器与文本处理候选并支持优先排序；单组件、磁贴、快捷方式与小组件启停仅在 YPlugs 已授权 Root 时可用。"
                : "Disabled by default; never requests system_server scope or Root automatically. When enabled, the system_server entry filters share, open-with, browser and text candidates using the rules below and applies priority ordering. Component, tile, shortcut and widget actions require explicit Root authorization in YPlugs."));
        var status = ui.summary("");
        Runnable refreshStatus = () -> {
            var v = config.snapshot().values();
            status.setText((zh ? "Root：" : "Root: ") + services.permissions().root()
                + (zh ? " · 已隐藏包：" : " · Hidden packages: ") + normalizeSafe(v.text("hiddenPackages", "")).size()
                + (zh ? " · 已锁定组件：" : " · Locked components: ") + parseComponentKeysSafe(v.text("lockedComponents", "")).size()
                + (zh ? " · 已禁用组件：" : " · Disabled components: ") + parseComponentKeysSafe(v.text("disabledComponents", "")).size());
        };
        refreshStatus.run();
        overview.addView(status);

        var flags = ui.card(page);
        var enabled = ui.switchControl(zh ? "启用 system_server 入口" : "Enable system_server entry", values.flag("enabled", false));
        var stateGuard = ui.switchControl(zh ? "组件状态保护" : "Component state guard", values.flag("stateGuard", false));
        var discoveryFilter = ui.switchControl(zh ? "候选列表过滤" : "Discovery filter", values.flag("discoveryFilter", false));
        flags.addView(enabled);
        flags.addView(stateGuard);
        flags.addView(discoveryFilter);

        var form = ui.card(rulesPage);
        form.addView(ui.label(zh ? "隐藏/清理目标包名（逗号分隔）" : "Filtered packages (comma-separated)"));
        var packages = ui.search(zh ? "留空=无" : "Blank = none");
        packages.setText(values.text("hiddenPackages", ""));
        form.addView(packages);
        form.addView(ui.label(zh ? "目标用户 ID（默认 0）" : "Target user ID (default 0)"));
        var userInput = ui.search("0");
        userInput.setText(Integer.toString(values.integer("userId", 0)));
        form.addView(userInput);

        var ruleCard = ui.card(rulesPage);
        ruleCard.addView(ui.label(zh ? "分享/打开方式过滤规则" : "Share / open-with filter rules"));
        ruleCard.addView(ui.summary(zh
                ? "在 system_server 中过滤 queryIntentActivities 候选：隐藏选中=从候选移除列表内应用；只显示选中=仅保留列表内应用；全部显示=暂停过滤。列表顺序即优先排序（靠前优先）。"
                : "Filters queryIntentActivities candidates in system_server: Hide selected removes listed apps; Only selected keeps listed apps; Show all disables filtering. List order is the priority order."));
        var modeLabels = List.of(zh ? "隐藏选中" : "Hide selected", zh ? "只显示选中" : "Only selected", zh ? "全部显示" : "Show all");
        var modeValues = List.of("hide", "only", "all");
        var mode = ui.choices(modeLabels);
        mode.setSelection(Math.max(0, modeValues.indexOf(values.text("displayMode", "hide"))));
        ruleCard.addView(mode);
        var shareInput = ui.search(zh ? "分享候选包名（逗号分隔）" : "Share candidate packages (comma-separated)");
        shareInput.setText(values.text("share", ""));
        var openInput = ui.search(zh ? "打开方式候选包名" : "Open-with candidate packages");
        openInput.setText(values.text("open", ""));
        var browserInput = ui.search(zh ? "浏览器候选包名" : "Browser candidate packages");
        browserInput.setText(values.text("browser", ""));
        var textInput = ui.search(zh ? "文本处理候选包名" : "Text processing candidate packages");
        textInput.setText(values.text("text", ""));
        ruleCard.addView(ui.label(zh ? "分享 / 多文件分享" : "Share / multi-share"));
        ruleCard.addView(shareInput);
        ruleCard.addView(ui.label(zh ? "打开方式 / 编辑" : "Open with / edit"));
        ruleCard.addView(openInput);
        ruleCard.addView(ui.label(zh ? "浏览器（http/https 链接）" : "Browser (http/https links)"));
        ruleCard.addView(browserInput);
        ruleCard.addView(ui.label(zh ? "文本处理（PROCESS_TEXT）" : "Text processing (PROCESS_TEXT)"));
        ruleCard.addView(textInput);
        ruleCard.addView(ui.label(zh ? "上下文规则（浏览器域名 / MIME / 扩展名）" : "Context rules (browser host / MIME / extension)"));
        ruleCard.addView(ui.summary(zh
            ? "每行一条：类别|匹配|模式|包名列表。类别：browser/open/share/text；browser 匹配域名（含子域名），open/share/text 匹配 MIME 或 .扩展名；模式 hide/only/all。匹配时覆盖该类别默认规则。"
            : "One per line: kind|match|mode|packages. Kinds: browser/open/share/text; browser matches host (and subdomains), open/share/text match MIME or .extension; mode hide/only/all. Overrides the kind rule when matched."));
        var contextRulesInput = ui.search("browser|example.com|hide|com.example.browser");
        contextRulesInput.setSingleLine(false);
        contextRulesInput.setMinLines(3);
        contextRulesInput.setText(values.text("contextRules", ""));
        ruleCard.addView(contextRulesInput);
        ruleCard.addView(ui.button(zh ? "按类别扫描候选应用" : "Scan candidates by category", () -> {
            var categories = EntryComponentCatalog.categories();
            String[] labels = categories.stream().map(c -> zh ? c.titleZh() : c.titleEn()).toArray(String[]::new);
            ui.dialog(zh ? "选择意图类别" : "Select intent category", "").setMessage(null)
                .setNegativeButton(android.R.string.cancel, null)
                .setItems(labels, (d, which) -> {
                    var category = categories.get(which);
                    status.setText(zh ? "正在扫描候选…" : "Scanning candidates…");
                    try {
                        worker.submit(() -> {
                            var candidates = EntryComponentCatalog.resolveCategory(context, category, 64);
                            page.post(() -> {
                                if (candidates.isEmpty()) { status.setText(zh ? "未发现候选应用" : "No candidates found"); return; }
                                String[] names = candidates.stream().map(c -> c[0] + " (" + c[1] + ")").toArray(String[]::new);
                                ui.dialog((zh ? category.titleZh() : category.titleEn()) + (zh ? " 候选" : " candidates"), "").setMessage(null)
                                    .setNegativeButton(android.R.string.cancel, null)
                                    .setItems(names, (dd, w) -> {
                                        String pkg = candidates.get(w)[1];
                                        String[] actions = zh
                                            ? new String[]{"加入打开方式优先列表", "加入浏览器优先列表", "加入分享优先列表", "加入隐藏/清理包名", "复制包名"}
                                            : new String[]{"Add to open-with priority", "Add to browser priority", "Add to share priority", "Add to hidden packages", "Copy package"};
                                        ui.dialog(pkg, "").setMessage(null).setNegativeButton(android.R.string.cancel, null)
                                            .setItems(actions, (ddd, ww) -> {
                                                switch (ww) {
                                                    case 0 -> appendOrdered(openInput, pkg);
                                                    case 1 -> appendOrdered(browserInput, pkg);
                                                    case 2 -> appendOrdered(shareInput, pkg);
                                                    case 3 -> appendSet(packages, pkg);
                                                    default -> {
                                                        try { services.device().writeClipboard("YEntryCleaner", pkg); } catch (SecurityException denied) {}
                                                        status.setText(zh ? "已复制包名" : "Package copied");
                                                    }
                                                }
                                            }).show();
                                    }).show();
                            });
                            return null;
                        });
                    } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
                }).show();
        }));
        ruleCard.addView(ui.button(zh ? "扫描浏览器深链候选" : "Scan browser deep-link candidates", () -> {
            try {
                worker.submit(() -> {
                    var intent = new android.content.Intent(android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse("https://example.com/"));
                    var resolved = context.getPackageManager().queryIntentActivities(intent, 0);
                    var names = new ArrayList<String>();
                    var pkgs = new ArrayList<String>();
                    for (var info : resolved) {
                        if (info.activityInfo == null) continue;
                        String pkg = info.activityInfo.packageName;
                        if (pkgs.contains(pkg)) continue;
                        pkgs.add(pkg);
                        String label;
                        try { label = info.loadLabel(context.getPackageManager()).toString(); }
                        catch (Throwable ignored) { label = pkg; }
                        names.add(label + " (" + pkg + ")");
                        if (pkgs.size() >= 64) break;
                    }
                    status.post(() -> {
                        if (names.isEmpty()) { status.setText(zh ? "未发现浏览器候选" : "No browser candidates found"); return; }
                        ui.dialog(zh ? "选择浏览器加入优先列表" : "Add browser to priority list", "")
                            .setMessage(null)
                            .setItems(names.toArray(new String[0]), (d, w) -> appendOrdered(browserInput, pkgs.get(w))).show();
                    });
                    return null;
                });
            } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
        }));

        var priorityCard = ui.card(rulesPage);
        priorityCard.addView(ui.label(zh ? "优先排序编辑（靠前优先）" : "Priority order editor (first wins)"));
        var priorityLabels = zh ? List.of("分享 / 多文件分享", "打开方式 / 编辑", "浏览器", "文本处理") : List.of("Share / multi-share", "Open with / edit", "Browser", "Text processing");
        var priorityPicker = ui.choices(priorityLabels);
        priorityCard.addView(priorityPicker);
        var priorityList = ui.list();
        var priorityRows = new ArrayList<String>();
        Runnable renderPriority = () -> {
            android.widget.EditText target = priorityInput(priorityPicker.getSelectedItemPosition(), shareInput, openInput, browserInput, textInput);
            priorityRows.clear();
            int rank = 1;
            for (String pkg : normalizeSafe(target.getText().toString())) {
                priorityRows.add((rank++) + ". " + pkg);
            }
            ui.setRows(priorityList, priorityRows.isEmpty() ? List.of(zh ? "（列表为空）" : "(empty list)") : priorityRows);
        };
        renderPriority.run();
        priorityCard.addView(priorityList);
        var priorityPkg = ui.search(zh ? "添加包名到当前类别末尾" : "Append package to current category");
        priorityCard.addView(priorityPkg);
        priorityCard.addView(ui.button(zh ? "添加到当前类别" : "Add to current category", () -> {
            String pkg = priorityPkg.getText().toString().trim();
            if (!YPluginPluginValid(pkg)) { status.setText(zh ? "包名无效" : "Invalid package"); return; }
            android.widget.EditText target = priorityInput(priorityPicker.getSelectedItemPosition(), shareInput, openInput, browserInput, textInput);
            appendOrdered(target, pkg);
            priorityPkg.setText("");
            renderPriority.run();
        }));
        priorityCard.addView(ui.button(zh ? "调整顺序 / 移除所选" : "Reorder / remove selected", () -> {
            android.widget.EditText target = priorityInput(priorityPicker.getSelectedItemPosition(), shareInput, openInput, browserInput, textInput);
            var list = normalizeSafe(target.getText().toString());
            if (list.isEmpty()) { status.setText(zh ? "列表为空" : "List is empty"); return; }
            ui.dialog(zh ? "选择要调整的包名" : "Select package", "").setMessage(null)
                .setNegativeButton(android.R.string.cancel, null)
                .setItems(list.toArray(new String[0]), (d, w) -> {
                    String[] actions = zh ? new String[]{"上移", "下移", "移除"} : new String[]{"Move up", "Move down", "Remove"};
                    ui.dialog(list.get(w), "").setMessage(null).setNegativeButton(android.R.string.cancel, null)
                        .setItems(actions, (dd, ww) -> {
                            int from = w;
                            if (ww == 0 && from > 0) { Collections.swap(list, from, from - 1); }
                            else if (ww == 1 && from < list.size() - 1) { Collections.swap(list, from, from + 1); }
                            else if (ww == 2) { list.remove(from); }
                            target.setText(String.join(",", list));
                            renderPriority.run();
                        }).show();
                }).show();
        }));
        priorityCard.addView(ui.button(zh ? "清空当前类别" : "Clear current category", () -> {
            android.widget.EditText target = priorityInput(priorityPicker.getSelectedItemPosition(), shareInput, openInput, browserInput, textInput);
            target.setText("");
            renderPriority.run();
        }));
        priorityPicker.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            public void onNothingSelected(android.widget.AdapterView<?> p) {}
            public void onItemSelected(android.widget.AdapterView<?> p, View v, int position, long id) { renderPriority.run(); }
        });

        var extendedCard = ui.card(compPage);
        extendedCard.addView(ui.label(zh ? "扩展入口：磁贴 / 快捷方式 / 小组件" : "Extended entries: tiles / shortcuts / widgets"));
        extendedCard.addView(ui.summary(zh
                ? "只读发现系统登记的快捷设置磁贴、快捷方式与小组件；启停需要 Root，且已锁定的组件不会被修改。"
                : "Read-only discovery of registered Quick Settings tiles, shortcuts and widgets; toggling needs Root and locked components are never modified."));
        var extendedFilter = ui.search(zh ? "筛选名称 / 包名 / 类名" : "Filter label / package / class");
        extendedCard.addView(extendedFilter);
        var extendedList = ui.list();
        var extendedEntries = new ArrayList<EntryComponentCatalog.Entry>();
        extendedCard.addView(extendedList);
        Runnable[] renderExtended = new Runnable[1];
        java.util.function.Consumer<String> scanExtended = query -> {
            try {
                worker.submit(() -> {
                    var found = EntryComponentCatalog.scan(context, query, 200);
                    page.post(() -> {
                        extendedEntries.clear();
                        extendedEntries.addAll(found);
                        renderExtended[0].run();
                        status.setText((zh ? "发现扩展入口：" : "Extended entries found: ") + found.size());
                    });
                    return null;
                });
            } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
        };
        renderExtended[0] = () -> {
            var locked = new HashSet<>(parseComponentKeysSafe(config.snapshot().values().text("lockedComponents", "")));
            int userId = parseIntSafe(userInput.getText().toString(), 0);
            ui.setRows(extendedList, extendedEntries.isEmpty()
                ? List.of(zh ? "点击“扫描扩展入口”开始" : "Press \"Scan extended entries\"")
                : extendedEntries.stream().map(e -> {
                    String key = componentKey(userId, e.pkg(), e.cls());
                    String lockMark = locked.contains(key) ? (zh ? " [已锁定]" : " [locked]") : "";
                    return EntryComponentCatalog.kindLabel(e.kind(), zh) + lockMark + "\n" + e.label() + " · " + e.pkg()
                        + "\n" + e.cls() + " · " + (e.enabled() ? (zh ? "已启用" : "enabled") : (zh ? "已禁用" : "disabled"));
                }).toList());
        };
        renderExtended[0].run();
        extendedCard.addView(ui.button(zh ? "扫描扩展入口" : "Scan extended entries", () -> scanExtended.accept(extendedFilter.getText().toString())));
        extendedList.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= extendedEntries.size()) return;
            var entry = extendedEntries.get(position);
            int userId = parseIntSafe(userInput.getText().toString(), 0);
            String key = componentKey(userId, entry.pkg(), entry.cls());
            var locked = new HashSet<>(parseComponentKeysSafe(config.snapshot().values().text("lockedComponents", "")));
            boolean isLocked = locked.contains(key);
            String[] actions = zh
                ? new String[]{"启用此组件 (Root)", "禁用此组件 (Root)", isLocked ? "解除锁定" : "锁定此组件", "复制组件标识"}
                : new String[]{"Enable component (Root)", "Disable component (Root)", isLocked ? "Unlock" : "Lock component", "Copy component id"};
            ui.dialog(entry.label(), entry.pkg() + "/" + entry.cls()).setMessage(null)
                .setNegativeButton(android.R.string.cancel, null)
                .setItems(actions, (d, w) -> {
                    if (w == 3) {
                        try { services.device().writeClipboard("YEntryCleaner", entry.pkg() + "/" + entry.cls()); } catch (SecurityException denied) {}
                        status.setText(zh ? "已复制组件标识" : "Component copied");
                    } else if (w == 2) {
                        toggleLock(entry.pkg(), entry.cls(), userId, !isLocked, zh, page, status, () -> {
                            renderExtended[0].run();
                            refreshStatus.run();
                        });
                    } else {
                        if (isLocked) { status.setText(zh ? "组件已锁定，请先解除锁定" : "Component is locked; unlock it first"); return; }
                        applyComponentState(entry.pkg(), entry.cls(), userId, w == 0, zh, page, status, () -> {
                            renderExtended[0].run();
                            refreshStatus.run();
                        });
                    }
                }).show();
        });

        var compCard = ui.card(compPage);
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
            } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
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
            String[] choices = zh ? new String[]{"启用此组件", "禁用此组件", "锁定 / 解除锁定"} : new String[]{"Enable component", "Disable component", "Lock / unlock"};
            ui.dialog(pkg + "/" + cls, "").setMessage(null).setItems(choices, (d, w) -> {
                var locked = new HashSet<>(parseComponentKeysSafe(config.snapshot().values().text("lockedComponents", "")));
                String key = componentKey(userId, pkg, cls);
                if (w == 2) {
                    toggleLock(pkg, cls, userId, !locked.contains(key), zh, page, status, refreshStatus);
                    return;
                }
                if (locked.contains(key)) { status.setText(zh ? "组件已锁定，请先解除锁定" : "Component is locked; unlock it first"); return; }
                applyComponentState(pkg, cls, userId, w == 0, zh, page, status, refreshStatus);
            }).show();
        };
        compCard.addView(ui.button(zh ? "切换组件状态 (Root)" : "Toggle component state (Root)", applyComponent));
        compCard.addView(ui.button(zh ? "重新应用禁用列表 (Root)" : "Reapply disabled list (Root)", () -> {
            if (!"authorized".equals(services.permissions().root())) { status.setText(zh ? "请先在 YPlugs 授权 Root" : "Authorize Root in YPlugs first"); return; }
            var keys = parseComponentKeysSafe(config.snapshot().values().text("disabledComponents", ""));
            if (keys.isEmpty()) { status.setText(zh ? "禁用列表为空" : "Disabled list is empty"); return; }
            status.setText(zh ? "正在重新应用…" : "Reapplying…");
            try {
                worker.submit(() -> {
                    int ok = 0, failed = 0;
                    for (String key : keys) {
                        String[] parts = key.split("\\|", 3);
                        if (parts.length != 3) { failed++; continue; }
                        int uid;
                        try { uid = Integer.parseInt(parts[0]); } catch (NumberFormatException bad) { failed++; continue; }
                        if (!ComponentStatePolicy.valid(parts[1], parts[2], uid)) { failed++; continue; }
                        var res = services.runRoot(ComponentStatePolicy.command(parts[1], parts[2], uid, false), 8, 8192, false);
                        if (res.ok()) ok++; else failed++;
                    }
                    final int done = ok, bad = failed;
                    note((zh ? "重新应用禁用列表 " : "Reapplied disabled list ") + done + "/" + keys.size());
                    page.post(() -> { status.setText((zh ? "已重新应用 " : "Reapplied ") + done + (zh ? "，失败 " : ", failed ") + bad); refreshStatus.run(); });
                    return null;
                });
            } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
        }));

        var actions = ui.card(compPage);
        actions.addView(ui.button(zh ? "保存配置" : "Save settings", () -> {
            final String pkgs;
            final int userId;
            final String shareList, openList, browserList, textList;
            try {
                pkgs = normalizePackages(packages.getText().toString());
                userId = Integer.parseInt(userInput.getText().toString().trim());
                if (userId < 0 || userId > 21474) throw new IllegalArgumentException("userId");
                shareList = normalizeOrdered(shareInput.getText().toString());
                openList = normalizeOrdered(openInput.getText().toString());
                browserList = normalizeOrdered(browserInput.getText().toString());
                textList = normalizeOrdered(textInput.getText().toString());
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
            changes.put("displayMode", modeValues.get(Math.max(0, mode.getSelectedItemPosition())));
            changes.put("share", shareList);
            changes.put("open", openList);
            changes.put("browser", browserList);
            changes.put("text", textList);
            changes.put("contextRules", contextRulesInput.getText().toString().trim());
            try {
                worker.submit(() -> {
                    try {
                        var current = config.refresh();
                        if (config.patch(current.revision(), changes) == YConfigStore.Result.STALE)
                            throw new IllegalStateException("settings busy");
                        if(services.capabilityGranted("host_events"))services.events().publish("yentrycleaner", YHostedTargetContext.REFRESH_TOPIC, "changed");
                        note(zh ? "保存配置" : "Saved settings");
                        status.post(() -> {
                            packages.setText(pkgs);
                            refreshStatus.run();
                            status.setText(zh ? "已保存；请在 YPlugs 检查作用域状态" : "Saved; check scope status in YPlugs");
                        });
                    } catch (Exception e) {
                        status.post(() -> status.setText(zh ? "保存失败" : "Save failed"));
                    }
                    return null;
                });
            } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
        }));
        actions.addView(ui.button(zh ? "复制规则配置 JSON" : "Copy rules JSON", () -> {
            try {
                var snapshot = config.snapshot().values().snapshot();
                try { services.device().writeClipboard("YEntryCleaner", new JSONObject(snapshot).toString(2)); } catch (SecurityException denied) {}
                status.setText(zh ? "已复制规则 JSON" : "Rules JSON copied");
            } catch (Exception error) { status.setText(zh ? "复制失败" : "Copy failed"); }
        }));
        actions.addView(ui.button(zh ? "导入规则 JSON" : "Import rules JSON", () -> {
            var input = ui.search(zh ? "粘贴规则 JSON" : "Paste rules JSON");
            input.setSingleLine(false);
            input.setMinLines(4);
            ui.dialog(zh ? "导入规则" : "Import rules", "").setView(input)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    try {
                        var imported = new JSONObject(input.getText().toString().trim());
                        packages.setText(normalizePackages(imported.optString("hiddenPackages", packages.getText().toString())));
                        shareInput.setText(normalizeOrdered(imported.optString("share", shareInput.getText().toString())));
                        openInput.setText(normalizeOrdered(imported.optString("open", openInput.getText().toString())));
                        browserInput.setText(normalizeOrdered(imported.optString("browser", browserInput.getText().toString())));
                        textInput.setText(normalizeOrdered(imported.optString("text", textInput.getText().toString())));
                        contextRulesInput.setText(imported.optString("contextRules", contextRulesInput.getText().toString()));
                        int m = modeValues.indexOf(imported.optString("displayMode", "hide"));
                        if (m >= 0) mode.setSelection(m);
                        enabled.setChecked(imported.optBoolean("enabled", enabled.isChecked()));
                        stateGuard.setChecked(imported.optBoolean("stateGuard", stateGuard.isChecked()));
                        discoveryFilter.setChecked(imported.optBoolean("discoveryFilter", discoveryFilter.isChecked()));
                        if (imported.has("userId")) userInput.setText(Integer.toString(imported.optInt("userId", 0)));
                        renderPriority.run();
                        status.setText(zh ? "已填入导入规则，请点击保存配置" : "Imported rules loaded; press Save settings");
                    } catch (Exception error) { status.setText(zh ? "规则 JSON 无效" : "Invalid rules JSON"); }
                }).show();
        }));
        actions.addView(ui.button(zh ? "导出规则备份 JSON" : "Export rules backup JSON", () -> {
            if (!services.capabilityGranted("documents")) {
                status.setText(zh ? "请在 YPlugs 为 YEntryCleaner 授权文件夹访问" : "Grant YEntryCleaner folder access in YPlugs");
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
                                    var backup = new JSONObject(config.snapshot().values().snapshot());
                                    backup.put("exportedAt", System.currentTimeMillis());
                                    String json = backup.toString(2);
                                    var root = services.openTree(application, selection.tree()).root();
                                    var resolver = application.getContentResolver();
                                    if (resolver.getPersistedUriPermissions().stream().noneMatch(grant -> selection.tree().equals(grant.getUri()) && grant.isWritePermission()))
                                        throw new java.io.IOException("write grant unavailable");
                                    var document = android.provider.DocumentsContract.createDocument(resolver, root, "application/json", "YEntryCleaner-backup-" + System.currentTimeMillis() + ".json");
                                    if (document == null) throw new java.io.IOException("document unavailable");
                                    try (var out = resolver.openOutputStream(document, "w")) {
                                        if (out == null) throw new java.io.IOException("stream unavailable");
                                        out.write(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                    }
                                    note(zh ? "导出规则备份" : "Exported rules backup");
                                    page.post(() -> status.setText(zh ? "规则备份已导出" : "Rules backup exported"));
                                } catch (Exception error) {
                                    page.post(() -> status.setText(zh ? "导出失败" : "Export failed"));
                                }
                                return null;
                            });
                        } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
                    });
                }
            } catch (RuntimeException error) {
                status.setText(zh ? "请在 YPlugs 为 YEntryCleaner 授权文件夹访问" : "Grant YEntryCleaner folder access in YPlugs");
            }
        }));

        var hostCard = ui.card(hostPage);
        hostCard.addView(ui.label(zh ? "YPlugs 宿主组件审计" : "YPlugs host component audit"));
        var hostStatus = ui.summary(zh ? "通过宿主 Root 读取组件启用状态与解析器信息" : "Inspect component state and resolver info through host Root");
        hostCard.addView(hostStatus);
        var auditPkg = ui.search(zh ? "审计包名（默认首个隐藏包）" : "Package to audit (defaults to first hidden package)");
        hostCard.addView(auditPkg);
        hostCard.addView(ui.button(zh ? "审计指定包名" : "Audit package", () -> {
            String pkg = auditPkg.getText().toString().trim();
            if (pkg.isEmpty()) pkg = packages.getText().toString().trim().split("[,\\s]+")[0];
            if (pkg.isEmpty()) { hostStatus.setText(zh ? "请先填写包名" : "Enter a package first"); return; }
            if (!YPluginProtocol.validPackage(pkg)) { hostStatus.setText(zh ? "包名无效" : "Invalid package"); return; }
            final String target = pkg;
            try {
                worker.submit(() -> {
                    var response = HostCapabilityClient.call(services, "yentrycleaner", "entry.state_audit",
                        new JSONObject().put("action", "audit").put("package", target));
                    String text = response.optBoolean("ok")
                        ? response.optString("output", "")
                        : (zh ? "审计失败：" : "Audit failed: ") + response.optString("status") + " " + response.optString("reason");
                    final String summary = text.substring(0, Math.min(text.length(), 4000));
                    page.post(() -> { hostStatus.setText(summary); note((zh ? "审计 " : "Audited ") + target); });
                    return null;
                });
            } catch (RuntimeException busy) { hostStatus.setText(zh ? "任务繁忙" : "Busy"); }
        }));
        hostCard.addView(ui.button(zh ? "审计上方首个包名" : "Audit first package above", () -> {
            String first = packages.getText().toString().trim().split("[,\\s]+")[0];
            if (first.isEmpty()) { hostStatus.setText(zh ? "请先填写包名" : "Enter a package first"); return; }
            try {
                worker.submit(() -> {
                    var response = HostCapabilityClient.call(services, "yentrycleaner", "entry.state_audit",
                        new JSONObject().put("action", "audit").put("package", first));
                    String text = response.optBoolean("ok")
                        ? response.optString("output", "")
                        : (zh ? "审计失败：" : "Audit failed: ") + response.optString("status") + " " + response.optString("reason");
                    final String summary = text.substring(0, Math.min(text.length(), 4000));
                    page.post(() -> { hostStatus.setText(summary); note((zh ? "审计 " : "Audited ") + first); });
                    return null;
                });
            } catch (RuntimeException busy) { hostStatus.setText(zh ? "任务繁忙" : "Busy"); }
        }));
        hostCard.addView(ui.button(zh ? "导出诊断 ZIP" : "Export diagnostics ZIP", () -> {
            if (!services.capabilityGranted("documents")) { hostStatus.setText(zh ? "请在 YPlugs 为 YEntryCleaner 授权文件夹访问" : "Grant YEntryCleaner folder access in YPlugs"); return; }
            cancelExport();
            try {
                synchronized (this) {
                    pendingExport = services.requestTree(selection -> {
                        cancelExport();
                        if (selection.tree() == null || !selection.writable()) { hostStatus.setText(zh ? "目录没有写权限" : "Folder write access unavailable"); return; }
                        try {
                            worker.submit(() -> {
                                try {
                                    var buffer = new java.io.ByteArrayOutputStream();
                                    try (var zip = new java.util.zip.ZipOutputStream(buffer)) {
                                        var snapshot = config.snapshot().values().snapshot();
                                        var cfg = new JSONObject(snapshot);
                                        cfg.put("exportedAt", System.currentTimeMillis());
                                        cfg.put("recentOperations", new org.json.JSONArray(new ArrayList<>(recent)));
                                        zip.putNextEntry(new java.util.zip.ZipEntry("config.json"));
                                        zip.write(cfg.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                        zip.closeEntry();
                                        zip.putNextEntry(new java.util.zip.ZipEntry("recent-operations.txt"));
                                        zip.write(String.join("\n", new ArrayList<>(recent)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                        zip.closeEntry();
                                        if ("authorized".equals(services.permissions().root())) {
                                            var diag = services.runRoot(
                                                "echo '=== LSPosed ==='; ls -ld /data/adb/lspd /data/adb/modules 2>/dev/null; " +
                                                "for f in /data/adb/lspd/log/*.log; do [ -f \"$f\" ] || continue; echo; echo \"=== $f ===\"; tail -n 200 \"$f\"; done; " +
                                                "echo; echo '=== package state ==='; pm list packages -d 2>/dev/null | head -n 100", 20, 96 * 1024, false);
                                            zip.putNextEntry(new java.util.zip.ZipEntry("host-root-diagnostics.txt"));
                                            zip.write((diag.ok() ? diag.output() : "status=" + diag.status()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                            zip.closeEntry();
                                        }
                                    }
                                    byte[] bytes = buffer.toByteArray();
                                    var root = services.openTree(application, selection.tree()).root();
                                    var resolver = application.getContentResolver();
                                    if (resolver.getPersistedUriPermissions().stream().noneMatch(grant -> selection.tree().equals(grant.getUri()) && grant.isWritePermission()))
                                        throw new java.io.IOException("write grant unavailable");
                                    var document = android.provider.DocumentsContract.createDocument(resolver, root, "application/zip", "YEntryCleaner-diagnostics-" + System.currentTimeMillis() + ".zip");
                                    if (document == null) throw new java.io.IOException("document unavailable");
                                    try (var out = resolver.openOutputStream(document, "w")) {
                                        if (out == null) throw new java.io.IOException("stream unavailable");
                                        out.write(bytes);
                                    }
                                    note(zh ? "导出诊断 ZIP" : "Exported diagnostics ZIP");
                                    page.post(() -> hostStatus.setText(zh ? "诊断 ZIP 已导出" : "Diagnostics ZIP exported"));
                                } catch (Exception error) {
                                    page.post(() -> hostStatus.setText(zh ? "导出失败" : "Export failed"));
                                }
                                return null;
                            });
                        } catch (RuntimeException busy) { hostStatus.setText(zh ? "任务繁忙" : "Busy"); }
                    });
                }
            } catch (RuntimeException error) { hostStatus.setText(zh ? "请在 YPlugs 为 YEntryCleaner 授权文件夹访问" : "Grant YEntryCleaner folder access in YPlugs"); }
        }));
        hostCard.addView(ui.button(zh ? "审计所有隐藏包名" : "Audit all hidden packages", () -> {
            var targets = normalizeSafe(packages.getText().toString());
            if (targets.isEmpty()) { hostStatus.setText(zh ? "隐藏包名列表为空" : "Hidden package list is empty"); return; }
            var limited = new ArrayList<>(targets.subList(0, Math.min(8, targets.size())));
            try {
                worker.submit(() -> {
                    var out = new StringBuilder();
                    for (String pkg : limited) {
                        if (out.length() > 3600) { out.append("\n…"); break; }
                        var response = HostCapabilityClient.call(services, "yentrycleaner", "entry.state_audit",
                            new JSONObject().put("action", "audit").put("package", pkg));
                        out.append("== ").append(pkg).append('\n')
                            .append(response.optBoolean("ok") ? response.optString("output", "") : response.optString("status") + " " + response.optString("reason"))
                            .append('\n');
                    }
                    final String summary = out.substring(0, Math.min(out.length(), 4000));
                    page.post(() -> { hostStatus.setText(summary); note((zh ? "批量审计 " : "Batch audited ") + limited.size() + (zh ? " 个包" : " package(s)")); });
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
                zh ? List.of("概览", "过滤规则", "组件入口", "宿主与日志") : List.of("Overview", "Filter rules", "Components", "Host & logs"),
                List.of(ui.scroll(page), ui.scroll(rulesPage), ui.scroll(compPage), ui.scroll(hostPage)));
    }

    private static List<String> parseComponentKeysSafe(String raw) {
        try { return parseComponentKeys(raw); } catch (Exception ignored) { return List.of(); }
    }

    private static int parseIntSafe(String raw, int fallback) {
        try { return Integer.parseInt(raw.trim()); } catch (Exception ignored) { return fallback; }
    }

    private static boolean YPluginPluginValid(String pkg) {
        return pkg != null && YPluginProtocol.validPackage(pkg);
    }

    private static android.widget.EditText priorityInput(int index, android.widget.EditText share,
                                                         android.widget.EditText open, android.widget.EditText browser,
                                                         android.widget.EditText text) {
        return switch (index) {
            case 0 -> share;
            case 1 -> open;
            case 2 -> browser;
            default -> text;
        };
    }

    private static void appendOrdered(android.widget.EditText field, String pkg) {
        Set<String> ordered = new LinkedHashSet<>(normalizeSafe(field.getText().toString()));
        ordered.remove(pkg);
        ordered.add(pkg);
        field.setText(String.join(",", ordered));
    }

    private static void appendSet(android.widget.EditText field, String pkg) {
        Set<String> set = new TreeSet<>(normalizeSafe(field.getText().toString()));
        set.add(pkg);
        field.setText(String.join(",", set));
    }

    private void toggleLock(String pkg, String cls, int userId, boolean lock, boolean zh, View page,
                            android.widget.TextView status, Runnable after) {
        if (!ComponentStatePolicy.valid(pkg, cls, userId)) {
            status.setText(zh ? "组件标识无效" : "Invalid component identity");
            return;
        }
        String key = componentKey(userId, pkg, cls);
        try {
            worker.submit(() -> {
                try {
                    var current = config.refresh();
                    var keys = new LinkedHashSet<>(parseComponentKeys(current.values().text("lockedComponents", "")));
                    if (lock) keys.add(key); else keys.remove(key);
                    if (config.patch(current.revision(), Map.of("lockedComponents", String.join(";", keys))) == YConfigStore.Result.STALE)
                        throw new IllegalStateException("settings busy");
                    note((lock ? (zh ? "锁定组件 " : "Locked ") : (zh ? "解除锁定 " : "Unlocked ")) + pkg + "/" + cls);
                    page.post(() -> {
                        status.setText(lock ? (zh ? "已锁定组件" : "Component locked") : (zh ? "已解除锁定" : "Component unlocked"));
                        if (after != null) after.run();
                    });
                } catch (Exception error) {
                    page.post(() -> status.setText(zh ? "锁定状态保存失败" : "Could not save lock state"));
                }
                return null;
            });
        } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
    }

    private void applyComponentState(String pkg, String cls, int userId, boolean enable, boolean zh, View page,
                                     android.widget.TextView status, Runnable after) {
        if (!ComponentStatePolicy.valid(pkg, cls, userId)) {
            status.setText(zh ? "组件标识无效" : "Invalid component identity");
            return;
        }
        if (!"authorized".equals(services.permissions().root())) {
            status.setText(zh ? "请先在 YPlugs 授权 Root" : "Authorize Root in YPlugs first");
            return;
        }
        String cmd = ComponentStatePolicy.command(pkg, cls, userId, enable);
        status.setText(zh ? "执行中…" : "Running…");
        try {
            worker.submit(() -> {
                var res = services.runRoot(cmd, 8, 16384, false);
                if (res.ok()) {
                    String key = componentKey(userId, pkg, cls);
                    try {
                        var current = config.refresh();
                        List<String> keys = parseComponentKeys(current.values().text("disabledComponents", ""));
                        if (enable) keys.remove(key);
                        else if (!keys.contains(key)) keys.add(key);
                        if (config.patch(current.revision(),
                            Map.of("disabledComponents", joinDisabledComponents(keys))) != YConfigStore.Result.STALE) {
                            if(services.capabilityGranted("host_events"))services.events().publish("yentrycleaner", YHostedTargetContext.REFRESH_TOPIC, "component_state");
                        }
                    } catch (Exception ignored) {
                        // Root action succeeded; guard policy refresh will retry on next save.
                    }
                    note((enable ? (zh ? "启用组件 " : "Enabled ") : (zh ? "禁用组件 " : "Disabled ")) + pkg + "/" + cls);
                }
                page.post(() -> {
                    status.setText((res.ok() ? (zh ? "已完成: " : "Done: ") : (zh ? "失败: " : "Failed: ")) + res.status());
                    if (res.ok() && after != null) after.run();
                });
                return null;
            });
        } catch (RuntimeException busy) {
            status.setText(zh ? "任务繁忙" : "Busy");
        }
    }
}
