package com.yagay.yplugins.ynfc;

import android.content.Context;
import android.content.pm.PackageManager;
import android.view.View;
import com.yagay.common.YHostedViews;
import com.yagay.common.sdk.YCommon;
import com.yagay.common.sdk.concurrent.YTaskScope;
import com.yagay.common.sdk.config.YConfigStore;
import com.yagay.common.sdk.plugin.hosted.YHostedPlugin;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetSpec;
import com.yagay.common.sdk.plugin.hosted.YHostedPluginAccess;
import com.yagay.common.services.hosted.YHostedServices;
import java.text.SimpleDateFormat;
import java.util.*;

/** Hosted YNFC configuration plugin with a saved access-card repository. NFC service scope is strictly opt-in. */
public final class NfcPlugin implements YHostedPlugin {
    private static final int MAX_LOG = 24;
    private YHostedServices services;
    private YConfigStore config;
    private YTaskScope worker;
    private final List<String> recent = Collections.synchronizedList(new ArrayList<>());

    @Override
    public AutoCloseable start(Context application, YCommon common, YHostedPluginAccess access) throws Exception {
        services = YHostedServices.forPlugin(common, access);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("enabled", false);
        schema.put("hceOnly", false);
        schema.put("uidHex", "");
        schema.put("sak", NfcCard.DEFAULT_SAK);
        schema.put("atqa", NfcCard.DEFAULT_ATQA);
        schema.put("cards", "");
        schema.put("selectedCard", "");
        config = services.config("ynfc", schema);
        worker = new YTaskScope("ynfc", 1, 8);
        return () -> worker.close();
    }

    private void note(String message) {
        String stamp = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        synchronized (recent) {
            recent.add(0, stamp + "  " + message);
            while (recent.size() > MAX_LOG) recent.remove(recent.size() - 1);
        }
    }

    private static String normalizeUid(String raw) {
        return NfcCard.normalizeUid(raw);
    }

    private static String nfcHardwareState(Context context, boolean zh) {
        try {
            boolean hasNfc = context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_NFC);
            android.nfc.NfcAdapter adapter = hasNfc ? android.nfc.NfcAdapter.getDefaultAdapter(context) : null;
            if (!hasNfc || adapter == null) return zh ? "不支持" : "unavailable";
            return adapter.isEnabled() ? (zh ? "已开启" : "enabled") : (zh ? "已关闭" : "disabled");
        } catch (Throwable ignored) {
            return zh ? "未知" : "unknown";
        }
    }

    @Override
    public List<YHostedTargetSpec> targetHooks() {
        var v = config.snapshot().values();
        if (!v.flag("enabled", false)) return List.of();
        Map<String, String> targetConfig = new TreeMap<>();
        targetConfig.put("enabled", "true");
        targetConfig.put("mode", NfcControlPolicy.mode(v.flag("hceOnly", false)).name());
        targetConfig.put("uid.hex", v.text("uidHex", ""));
        targetConfig.put("uid.sak", v.text("sak", NfcCard.DEFAULT_SAK));
        targetConfig.put("uid.atqa", v.text("atqa", NfcCard.DEFAULT_ATQA));
        return List.of(new YHostedTargetSpec("com.android.nfc", "com.android.nfc", NfcTarget.class.getName(), targetConfig));
    }

    @Override
    public View createPage(Context context) {
        boolean zh = context.getResources().getConfiguration().getLocales().get(0).getLanguage().equals("zh");
        YHostedViews ui = new YHostedViews(context);
        var page = ui.page();
        var cardsPage = ui.page();
        var configPage = ui.page();
        var hostPage = ui.page();
        var values = config.snapshot().values();

        var overview = ui.card(page);
        overview.addView(ui.label(zh ? "YNFC 门禁卡与控制器策略" : "YNFC access-card & controller policy"));
        overview.addView(ui.summary(zh
                ? "默认关闭，不自动请求 com.android.nfc 作用域。启用 HCE 模式后，通过宿主 Hook 将 NfcDiscoveryParameters 的轮询掩码安全归零；UID 模拟与厂商 NCI 原生注入不在托管接口范围内。"
                : "Disabled by default; never requests com.android.nfc scope automatically. HCE mode zeroes the NfcDiscoveryParameters tech mask via hosted hooks; UID emulation and vendor native NCI injection are outside the hosted API."));
        var status = ui.summary((zh ? "硬件 NFC: " : "NFC hardware: ") + nfcHardwareState(context, zh)
                + (zh ? " · Root: " : " · Root: ") + services.permissions().root()
                + (zh ? " · 已保存门禁卡: " : " · Saved cards: ") + NfcCardStore.parse(values.text("cards", "")).size());
        overview.addView(status);
        overview.addView(ui.button(zh ? "刷新硬件 NFC 状态" : "Refresh NFC hardware state", () ->
                status.setText((zh ? "硬件 NFC: " : "NFC hardware: ") + nfcHardwareState(context, zh)
                        + (zh ? " · 当前 UID: " : " · Current UID: ")
                        + (uidValueText(values.text("uidHex", "")).isEmpty() ? "—" : uidValueText(values.text("uidHex", ""))))));

        var card = ui.card(configPage);
        var enabled = ui.switchControl(zh ? "启用 com.android.nfc 目标入口" : "Enable com.android.nfc target entry", values.flag("enabled", false));
        var hceOnly = ui.switchControl(zh ? "仅 HCE 模式（抑制读卡轮询）" : "HCE-only mode (suppress polling)", values.flag("hceOnly", false));
        card.addView(enabled);
        card.addView(hceOnly);
        card.addView(ui.summary(zh
                ? "仅 HCE 模式会把发现参数的技术掩码归零，同时保留宿主路由、读卡器模式与低功耗发现标志；适用于让手机以门禁卡身份被读卡器读取，同时避免与读卡轮询冲突。"
                : "HCE-only zeroes the discovery tech mask while preserving host routing, reader mode and low-power discovery flags. Use it to present the phone as an access card without reader polling conflicts."));
        card.addView(ui.label(zh ? "测试 UID（4/7/10 字节十六进制，留空清除）" : "Test UID (4/7/10 bytes hex, blank clears)"));
        var uid = ui.search("01020304");
        uid.setText(values.text("uidHex", ""));
        card.addView(uid);
        var sak = ui.search(zh ? "SAK（1 字节，默认 08）" : "SAK (1 byte, default 08)");
        sak.setText(values.text("sak", NfcCard.DEFAULT_SAK));
        var atqa = ui.search(zh ? "ATQA（2 字节，默认 0400）" : "ATQA (2 bytes, default 0400)");
        atqa.setText(values.text("atqa", NfcCard.DEFAULT_ATQA));
        card.addView(sak);
        card.addView(atqa);
        card.addView(ui.button(zh ? "4 字节标准 UID (01020304)" : "4-byte UID (01020304)", () -> {
            uid.setText("01020304");
            sak.setText(NfcCard.DEFAULT_SAK);
            atqa.setText(NfcCard.DEFAULT_ATQA);
            status.setText(zh ? "已选择 4 字节标准卡 UID" : "4-byte UID selected");
        }));
        card.addView(ui.button(zh ? "7 字节 Ultralight (04A1B2C3D4E5F6)" : "7-byte UID (04A1B2C3D4E5F6)", () -> {
            uid.setText("04A1B2C3D4E5F6");
            sak.setText(NfcCard.DEFAULT_SAK);
            atqa.setText(NfcCard.DEFAULT_ATQA);
            status.setText(zh ? "已选择 7 字节 Ultralight 卡 UID" : "7-byte UID selected");
        }));
        card.addView(ui.button(zh ? "10 字节扩展 UID (04A1B2C3D4E5F6070809)" : "10-byte extended UID (04A1B2C3D4E5F6070809)", () -> {
            uid.setText("04A1B2C3D4E5F6070809");
            sak.setText(NfcCard.DEFAULT_SAK);
            atqa.setText(NfcCard.DEFAULT_ATQA);
            status.setText(zh ? "已选择 10 字节扩展卡 UID" : "10-byte UID selected");
        }));
        var profileStatus = ui.summary(zh ? "尚未生成 NFC-A 配置预览" : "No NFC-A profile preview yet");
        card.addView(ui.button(zh ? "预览 NFC-A 配置 JSON" : "Preview NFC-A profile JSON", () -> {
            try {
                NfcCard preview = new NfcCard(zh ? "当前测试卡" : "Current test card",
                        uid.getText().toString(), sak.getText().toString(), atqa.getText().toString());
                profileStatus.setText(NfcProfile.encode(preview));
            } catch (IllegalArgumentException bad) {
                profileStatus.setText((zh ? "字段无效：" : "Invalid field: ") + bad.getMessage());
            }
        }));
        card.addView(profileStatus);

        var cardsCard = ui.card(cardsPage);
        cardsCard.addView(ui.label(zh ? "已保存门禁卡（一键切换）" : "Saved access cards (one-tap switch)"));
        var cardsSummary = ui.summary(zh ? "保存常用门禁卡后，点按列表项即可切换 UID、SAK 与 ATQA。" : "Save frequently used cards, then tap a row to switch UID, SAK and ATQA.");
        cardsCard.addView(cardsSummary);
        var cardList = ui.list();
        cardsCard.addView(cardList);
        final List<NfcCard> cards = new ArrayList<>(NfcCardStore.parse(values.text("cards", "")));
        final Runnable[] renderCards = new Runnable[1];
        renderCards[0] = () -> {
            String selected = config.snapshot().values().text("selectedCard", "");
            ui.setRows(cardList, cards.stream().map(c -> {
                boolean active = !selected.isEmpty() && selected.equalsIgnoreCase(c.uid());
                return (active ? "● " : "○ ") + c.name() + "\n" + c.uid() + " · " + NfcCard.uidType(c.uid())
                        + " · SAK " + c.sak() + " · ATQA " + c.atqa();
            }).toList());
            cardsSummary.setText((zh ? "已保存 " : "Saved ") + cards.size() + (zh ? " 张门禁卡" : " card(s)")
                    + (selected.isEmpty() ? "" : (zh ? " · 当前选择 " : " · Selected ") + selected));
        };
        renderCards[0].run();

        java.util.function.BiConsumer<Map<String, Object>, Runnable> patchConfig = (changes, after) -> {
            try {
                worker.submit(() -> {
                    try {
                        var current = config.refresh();
                        if (config.patch(current.revision(), changes) == YConfigStore.Result.STALE)
                            throw new IllegalStateException("settings busy");
                        if(services.capabilityGranted("host_events"))services.events().publish("ynfc", YHostedTargetContext.REFRESH_TOPIC, "changed");
                        page.post(() -> {
                            if (after != null) after.run();
                        });
                    } catch (Exception error) {
                        page.post(() -> status.setText(zh ? "保存失败" : "Save failed"));
                    }
                    return null;
                });
            } catch (RuntimeException busy) {
                status.setText(zh ? "任务繁忙" : "Busy");
            }
        };
        java.util.function.BiConsumer<NfcCard, Boolean> applyCard = (chosen, switchNow) -> {
            uid.setText(chosen.uid());
            sak.setText(chosen.sak());
            atqa.setText(chosen.atqa());
            if (switchNow) {
                Map<String, Object> changes = new LinkedHashMap<>();
                changes.put("uidHex", chosen.uid());
                changes.put("sak", chosen.sak());
                changes.put("atqa", chosen.atqa());
                changes.put("selectedCard", chosen.uid());
                patchConfig.accept(changes, () -> {
                    note((zh ? "切换门禁卡：" : "Switched card: ") + chosen.name() + " · " + chosen.uid());
                    status.setText(zh
                            ? "已切换到 " + chosen.name() + "（" + chosen.uid() + "）；请勿在支付时切换门禁卡"
                            : "Switched to " + chosen.name() + " (" + chosen.uid() + "); do not switch cards during payment");
                    renderCards[0].run();
                });
            } else {
                status.setText(zh ? "已填入卡片字段，请点击保存配置" : "Card fields loaded; press Save settings");
            }
        };

        java.util.function.Consumer<NfcCard> openEditor = existing -> {
            var editor = ui.page();
            editor.addView(ui.label(zh ? "卡片名称（最多 48 字符）" : "Card name (max 48 chars)"));
            var nameField = ui.search("门禁卡");
            nameField.setText(existing == null ? (zh ? "门禁卡" : "Access card") : existing.name());
            editor.addView(nameField);
            editor.addView(ui.label(zh ? "UID（4/7/10 字节十六进制）" : "UID (4/7/10 bytes hex)"));
            var uidField = ui.search("01020304");
            uidField.setText(existing == null ? uid.getText().toString() : existing.uid());
            editor.addView(uidField);
            editor.addView(ui.label(zh ? "SAK（1 字节十六进制）" : "SAK (1 byte hex)"));
            var sakField = ui.search(NfcCard.DEFAULT_SAK);
            sakField.setText(existing == null ? sak.getText().toString() : existing.sak());
            editor.addView(sakField);
            editor.addView(ui.label(zh ? "ATQA（2 字节十六进制）" : "ATQA (2 bytes hex)"));
            var atqaField = ui.search(NfcCard.DEFAULT_ATQA);
            atqaField.setText(existing == null ? atqa.getText().toString() : existing.atqa());
            editor.addView(atqaField);
            var dialog = ui.dialog(existing == null ? (zh ? "新增门禁卡" : "Add access card") : (zh ? "编辑门禁卡" : "Edit access card"), "")
                    .setMessage(null).setView(ui.scroll(editor))
                    .setPositiveButton(android.R.string.ok, null)
                    .setNegativeButton(android.R.string.cancel, null).show();
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
                final NfcCard parsed;
                try {
                    parsed = new NfcCard(nameField.getText().toString(), uidField.getText().toString(),
                            sakField.getText().toString(), atqaField.getText().toString());
                } catch (IllegalArgumentException bad) {
                    status.setText((zh ? "卡片字段无效：" : "Invalid card field: ") + bad.getMessage());
                    return;
                }
                List<NfcCard> base = new ArrayList<>(cards);
                if (existing != null && !existing.uid().equalsIgnoreCase(parsed.uid()))
                    base = NfcCardStore.remove(base, existing.uid());
                List<NfcCard> updated = NfcCardStore.upsert(base, parsed);
                cards.clear();
                cards.addAll(updated);
                String selected = config.snapshot().values().text("selectedCard", "");
                if (existing != null && !existing.uid().equalsIgnoreCase(parsed.uid()) && existing.uid().equalsIgnoreCase(selected))
                    selected = parsed.uid();
                Map<String, Object> changes = new LinkedHashMap<>();
                changes.put("cards", NfcCardStore.serialize(cards));
                changes.put("selectedCard", selected);
                patchConfig.accept(changes, () -> {
                    note((zh ? "保存门禁卡：" : "Saved card: ") + parsed.name());
                    status.setText(zh ? "已保存门禁卡" : "Access card saved");
                    renderCards[0].run();
                });
                dialog.dismiss();
            });
        };

        cardsCard.addView(ui.button(zh ? "导入卡片 JSON" : "Import cards JSON", () -> {
            var input = ui.search(zh ? "粘贴 NFC-A 配置或卡片数组 JSON" : "Paste NFC-A profile or cards array JSON");
            input.setSingleLine(false);
            input.setMinLines(4);
            ui.dialog(zh ? "导入门禁卡 JSON" : "Import access cards JSON", "").setView(input)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(zh ? "导入" : "Import", (d, w) -> {
                    try {
                        String raw = input.getText().toString().trim();
                        if (raw.length() > 32_768) throw new IllegalArgumentException("JSON too large");
                        var incoming = new ArrayList<NfcCard>();
                        if (raw.startsWith("[")) {
                            var array = new org.json.JSONArray(raw);
                            for (int i = 0; i < array.length() && incoming.size() < NfcCardStore.MAX_CARDS; i++) {
                                var obj = array.optJSONObject(i);
                                if (obj != null) incoming.add(NfcProfile.decode(obj.toString()));
                            }
                        } else {
                            var obj = new org.json.JSONObject(raw);
                            if (obj.has("cards")) {
                                var array = obj.optJSONArray("cards");
                                if (array != null) for (int i = 0; i < array.length() && incoming.size() < NfcCardStore.MAX_CARDS; i++) {
                                    var entry = array.optJSONObject(i);
                                    if (entry != null) incoming.add(NfcProfile.decode(entry.toString()));
                                }
                            } else incoming.add(NfcProfile.decode(raw));
                        }
                        if (incoming.isEmpty()) throw new IllegalArgumentException("No cards");
                        List<NfcCard> merged = new ArrayList<>(cards);
                        for (NfcCard importedCard : incoming) merged = NfcCardStore.upsert(merged, importedCard);
                        cards.clear();
                        cards.addAll(merged);
                        patchConfig.accept(new LinkedHashMap<>(Map.of("cards", NfcCardStore.serialize(cards))), () -> {
                            note((zh ? "导入门禁卡 " : "Imported cards ") + incoming.size());
                            status.setText((zh ? "已导入 " : "Imported ") + incoming.size() + (zh ? " 张门禁卡" : " card(s)"));
                            renderCards[0].run();
                        });
                    } catch (Exception error) {
                        status.setText(zh ? "卡片 JSON 无效" : "Invalid cards JSON");
                    }
                }).show();
        }));
        cardsCard.addView(ui.button(zh ? "导出卡片 JSON" : "Export cards JSON", () -> {
            var array = new org.json.JSONArray();
            for (NfcCard savedCard : cards) {
                try { array.put(new org.json.JSONObject(NfcProfile.encode(savedCard))); } catch (Exception ignored) {}
            }
            String json = array.toString();
            ui.dialog(zh ? "门禁卡 JSON" : "Access cards JSON", json)
                .setPositiveButton(zh ? "复制" : "Copy", (d, w) -> {
                    try { services.device().writeClipboard("YNFC cards", json); } catch (SecurityException denied) {}
                    status.setText(zh ? "已复制门禁卡 JSON" : "Cards JSON copied");
                })
                .setNeutralButton(zh ? "保存到文件夹" : "Save to folder", (d, w) -> {
                    if (!services.capabilityGranted("documents")) {
                        status.setText(zh ? "请在 YPlugs 为 YNFC 授权文件夹访问" : "Grant YNFC folder access in YPlugs");
                        return;
                    }
                    try {
                        services.requestTree(selection -> {
                            if (selection.tree() == null || !selection.writable()) {
                                status.setText(zh ? "目录没有写权限" : "Folder write access unavailable");
                                return;
                            }
                            try {
                                worker.submit(() -> {
                                    try {
                                        var root = services.openTree(context, selection.tree()).root();
                                        var resolver = context.getContentResolver();
                                        if (resolver.getPersistedUriPermissions().stream().noneMatch(grant -> selection.tree().equals(grant.getUri()) && grant.isWritePermission()))
                                            throw new java.io.IOException("write grant unavailable");
                                        var document = android.provider.DocumentsContract.createDocument(resolver, root, "application/json", "YNFC-cards-" + System.currentTimeMillis() + ".json");
                                        if (document == null) throw new java.io.IOException("document unavailable");
                                        try (var out = resolver.openOutputStream(document, "w")) {
                                            if (out == null) throw new java.io.IOException("stream unavailable");
                                            out.write(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                        }
                                        note(zh ? "导出门禁卡 JSON" : "Exported cards JSON");
                                        page.post(() -> status.setText(zh ? "门禁卡 JSON 已保存" : "Cards JSON saved"));
                                    } catch (Exception error) {
                                        page.post(() -> status.setText(zh ? "保存失败" : "Save failed"));
                                    }
                                    return null;
                                });
                            } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
                        });
                    } catch (RuntimeException error) { status.setText(zh ? "目录选择器不可用" : "Picker unavailable"); }
                }).show();
        }));
        cardsCard.addView(ui.button(zh ? "新增门禁卡" : "Add access card", () -> openEditor.accept(null)));
        cardsCard.addView(ui.button(zh ? "将当前 UID 保存为门禁卡" : "Save current UID as card", () -> {
            try {
                NfcCard current = new NfcCard(zh ? "门禁卡" : "Access card",
                        uid.getText().toString(), sak.getText().toString(), atqa.getText().toString());
                openEditor.accept(current);
            } catch (IllegalArgumentException bad) {
                status.setText((zh ? "请先填写有效的 UID/SAK/ATQA：" : "Enter valid UID/SAK/ATQA first: ") + bad.getMessage());
            }
        }));
        cardList.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= cards.size()) return;
            NfcCard chosen = cards.get(position);
            String[] actions = zh
                    ? new String[]{"一键切换并应用", "仅填入字段", "编辑卡片", "复制 UID", "预览 NFC-A 配置", "删除卡片"}
                    : new String[]{"Switch and apply", "Load fields only", "Edit card", "Copy UID", "Preview NFC-A profile", "Delete card"};
            ui.dialog(chosen.name(), chosen.uid() + " · SAK " + chosen.sak() + " · ATQA " + chosen.atqa())
                    .setNegativeButton(android.R.string.cancel, null)
                    .setItems(actions, (dialog, which) -> {
                        switch (which) {
                            case 0 -> applyCard.accept(chosen, true);
                            case 1 -> applyCard.accept(chosen, false);
                            case 2 -> openEditor.accept(chosen);
                            case 3 -> {
                                try { services.device().writeClipboard("YNFC UID", chosen.uid()); } catch (SecurityException denied) {}
                                status.setText(zh ? "已复制 UID" : "UID copied");
                            }
                            case 4 -> {
                                ui.dialog(zh ? "NFC-A 配置" : "NFC-A profile", NfcProfile.encode(chosen))
                                        .setPositiveButton(android.R.string.ok, null).show();
                            }
                            case 5 -> ui.dialog(zh ? "删除门禁卡？" : "Delete access card?", chosen.name() + " · " + chosen.uid())
                                    .setNegativeButton(android.R.string.cancel, null)
                                    .setPositiveButton(android.R.string.ok, (d, w) -> {
                                        List<NfcCard> updated = NfcCardStore.remove(new ArrayList<>(cards), chosen.uid());
                                        cards.clear();
                                        cards.addAll(updated);
                                        String selected = config.snapshot().values().text("selectedCard", "");
                                        if (chosen.uid().equalsIgnoreCase(selected)) selected = "";
                                        Map<String, Object> changes = new LinkedHashMap<>();
                                        changes.put("cards", NfcCardStore.serialize(cards));
                                        changes.put("selectedCard", selected);
                                        patchConfig.accept(changes, () -> {
                                            note((zh ? "删除门禁卡：" : "Deleted card: ") + chosen.name());
                                            status.setText(zh ? "已删除门禁卡" : "Access card deleted");
                                            renderCards[0].run();
                                        });
                                    }).show();
                        }
                    }).show();
        });

        var actions = ui.card(configPage);
        actions.addView(ui.button(zh ? "保存配置" : "Save settings", () -> {
            final String normalized, sakHex, atqaHex;
            try {
                normalized = normalizeUid(uid.getText().toString());
                sakHex = NfcCard.normalizedHex(sak.getText().toString().isBlank() ? NfcCard.DEFAULT_SAK : sak.getText().toString(), 1);
                atqaHex = NfcCard.normalizedHex(atqa.getText().toString().isBlank() ? NfcCard.DEFAULT_ATQA : atqa.getText().toString(), 2);
            } catch (IllegalArgumentException bad) {
                status.setText((zh ? "字段无效：" : "Invalid field: ") + bad.getMessage());
                return;
            }
            Map<String, Object> changes = new LinkedHashMap<>();
            changes.put("enabled", enabled.isChecked());
            changes.put("hceOnly", hceOnly.isChecked());
            changes.put("uidHex", normalized);
            changes.put("sak", sakHex);
            changes.put("atqa", atqaHex);
            patchConfig.accept(changes, () -> {
                uid.setText(normalized);
                sak.setText(sakHex);
                atqa.setText(atqaHex);
                note((zh ? "保存配置：UID " : "Saved settings: UID ") + (normalized.isEmpty() ? "—" : normalized));
                status.setText(zh ? "已保存；请在 YPlugs 检查作用域状态" : "Saved; check scope status in YPlugs");
            });
        }));
        actions.addView(ui.button(zh ? "清除测试 UID" : "Clear test UID", () -> {
            uid.setText("");
            patchConfig.accept(new LinkedHashMap<>(Map.of("uidHex", "", "selectedCard", "")), () -> {
                note(zh ? "已清除测试 UID" : "Cleared test UID");
                status.setText(zh ? "已清除测试 UID" : "Test UID cleared");
                renderCards[0].run();
            });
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
        logCard.addView(ui.button(zh ? "清空操作记录" : "Clear operations", () -> {
            recent.clear();
            renderLog.run();
        }));

        var hostCard = ui.card(hostPage);
        hostCard.addView(ui.label(zh ? "YPlugs 宿主 NFC 控制器" : "YPlugs host NFC controller"));
        var hostStatus = ui.summary(zh ? "通过宿主 Root 查询或切换控制器状态" : "Query or toggle controller state through host Root");
        hostCard.addView(hostStatus);
        java.util.function.BiConsumer<String, Boolean> hostCall = (action, enableFlag) -> {
            try {
                worker.submit(() -> {
                    var args = new org.json.JSONObject().put("action", action);
                    if ("set".equals(action)) args.put("enabled", enableFlag).put("confirmed", true);
                    var response = HostCapabilityClient.call(services, "ynfc", "nfc.controller", args);
                    String text = response.optBoolean("ok")
                            ? response.optString("output", "(" + response.optString("status") + ")")
                            : (zh ? "宿主请求失败：" : "Host request failed: ") + response.optString("status") + " " + response.optString("reason");
                    final String summary = text.substring(0, Math.min(text.length(), 4000));
                    page.post(() -> {
                        hostStatus.setText(summary);
                        note((zh ? "宿主控制器：" : "Host controller: ") + action + (("set".equals(action)) ? (" " + enableFlag) : ""));
                        renderLog.run();
                    });
                    return null;
                });
            } catch (RuntimeException busy) {
                hostStatus.setText(zh ? "任务繁忙" : "Busy");
            }
        };
        hostCard.addView(ui.label(zh ? "NFC 诊断信息" : "NFC diagnostics"));
        var diagSummary = ui.summary(zh ? "尚未运行诊断" : "Diagnostics not run");
        hostCard.addView(diagSummary);
        hostCard.addView(ui.button(zh ? "运行 NFC 诊断" : "Run NFC diagnostics", () -> {
            diagSummary.setText(zh ? "正在收集诊断…" : "Collecting diagnostics…");
            try {
                worker.submit(() -> {
                    var out = new StringBuilder();
                    out.append("hardware=").append(nfcHardwareState(context, zh)).append("\n");
                    out.append("root=").append(services.permissions().root()).append("\n");
                    try {
                        var result = services.runRoot(
                            "echo '=== nfc props ==='; getprop | grep -i nfc | head -n 60; " +
                            "echo '=== nfc process ==='; pidof com.android.nfc; ps -A | grep -i nfc | head -n 10; " +
                            "echo '=== nfc service ==='; dumpsys nfc 2>/dev/null | head -n 220; " +
                            "echo '=== HAL libs ==='; ls -l /vendor/lib64/*nfc* /system/lib64/*nfc* /vendor/lib/*nfc* /system/lib/*nfc* 2>/dev/null | head -n 40; " +
                            "echo '=== nfc config ==='; ls -l /vendor/etc/*nfc* /system/etc/*nfc* /data/vendor/nfc 2>/dev/null | head -n 40; " +
                            "echo '=== nfc logcat ==='; logcat -d -t 300 2>/dev/null | grep -iE 'nfc|NxpNci|Sn220|st21|pn5' | tail -n 140",
                            25, 128 * 1024, false);
                        out.append(result.ok() ? result.output() : ("collector status=" + result.status() + "\n"));
                    } catch (RuntimeException error) {
                        out.append("collector failed: ").append(error.getClass().getSimpleName()).append("\n");
                    }
                    final String text = out.substring(0, Math.min(out.length(), 8000));
                    page.post(() -> {
                        diagSummary.setText(text);
                        note(zh ? "运行 NFC 诊断" : "Ran NFC diagnostics");
                        renderLog.run();
                    });
                    return null;
                });
            } catch (RuntimeException busy) { diagSummary.setText(zh ? "任务繁忙" : "Busy"); }
        }));
        hostCard.addView(ui.button(zh ? "导出 NFC 诊断报告" : "Export NFC diagnostics", () -> {
            if (!services.capabilityGranted("documents")) {
                diagSummary.setText(zh ? "请在 YPlugs 为 YNFC 授权文件夹访问" : "Grant YNFC folder access in YPlugs");
                return;
            }
            String report = diagSummary.getText().toString();
            if (report.isBlank() || report.equals(zh ? "尚未运行诊断" : "Diagnostics not run")) {
                diagSummary.setText(zh ? "请先运行 NFC 诊断" : "Run NFC diagnostics first");
                return;
            }
            try {
                services.requestTree(selection -> {
                    if (selection.tree() == null || !selection.writable()) {
                        diagSummary.setText(zh ? "目录没有写权限" : "Folder write access unavailable");
                        return;
                    }
                    try {
                        worker.submit(() -> {
                            try {
                                var root = services.openTree(context, selection.tree()).root();
                                var resolver = context.getContentResolver();
                                if (resolver.getPersistedUriPermissions().stream().noneMatch(grant -> selection.tree().equals(grant.getUri()) && grant.isWritePermission()))
                                    throw new java.io.IOException("write grant unavailable");
                                var document = android.provider.DocumentsContract.createDocument(resolver, root, "text/plain", "YNFC-diagnostics-" + System.currentTimeMillis() + ".txt");
                                if (document == null) throw new java.io.IOException("document unavailable");
                                try (var out = resolver.openOutputStream(document, "w")) {
                                    if (out == null) throw new java.io.IOException("stream unavailable");
                                    out.write(report.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                }
                                note(zh ? "导出 NFC 诊断报告" : "Exported NFC diagnostics");
                                page.post(() -> diagSummary.setText(zh ? "诊断报告已导出" : "Diagnostics exported"));
                            } catch (Exception error) {
                                page.post(() -> diagSummary.setText(zh ? "导出失败" : "Export failed"));
                            }
                            return null;
                        });
                    } catch (RuntimeException busy) { diagSummary.setText(zh ? "任务繁忙" : "Busy"); }
                });
            } catch (RuntimeException error) { diagSummary.setText(zh ? "目录选择器不可用" : "Picker unavailable"); }
        }));
        hostCard.addView(ui.button(zh ? "查询宿主 NFC 状态" : "Query host NFC status", () -> hostCall.accept("status", false)));
        hostCard.addView(ui.button(zh ? "宿主启用 NFC" : "Enable NFC in host", () -> hostCall.accept("set", true)));
        hostCard.addView(ui.button(zh ? "宿主关闭 NFC" : "Disable NFC in host", () -> hostCall.accept("set", false)));
        return ui.paged(
                zh ? List.of("概览", "门禁卡", "配置", "宿主与日志") : List.of("Overview", "Access cards", "Config", "Host & logs"),
                List.of(ui.scroll(page), ui.scroll(cardsPage), ui.scroll(configPage), ui.scroll(hostPage)));
    }

    private static String uidValueText(String raw) {
        return raw == null ? "" : raw.trim();
    }
}
