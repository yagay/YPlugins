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
import java.util.*;

/** Hosted YNFC configuration plugin. NFC service scope is strictly opt-in. */
public final class NfcPlugin implements YHostedPlugin {
    private YHostedServices services;
    private YConfigStore config;
    private YTaskScope worker;

    @Override
    public AutoCloseable start(Context application, YCommon common, YHostedPluginAccess access) throws Exception {
        services = YHostedServices.forPlugin(common, access);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("enabled", false);
        schema.put("hceOnly", false);
        schema.put("uidHex", "");
        config = services.config("ynfc", schema);
        worker = new YTaskScope("ynfc", 1, 8);
        return () -> worker.close();
    }

    private static String normalizeUid(String raw) {
        String clean = raw.replaceAll("[\\s:.-]", "").toUpperCase(Locale.ROOT);
        if (clean.isEmpty()) return "";
        if (!clean.matches("([0-9A-F]{8}|[0-9A-F]{14}|[0-9A-F]{20})"))
            throw new IllegalArgumentException("UID must be 4, 7 or 10 bytes hex");
        return clean;
    }

    @Override
    public List<YHostedTargetSpec> targetHooks() {
        var v = config.snapshot().values();
        if (!v.flag("enabled", false)) return List.of();
        Map<String, String> targetConfig = new TreeMap<>();
        targetConfig.put("enabled", "true");
        targetConfig.put("mode", NfcControlPolicy.mode(v.flag("hceOnly", false)).name());
        targetConfig.put("uid.hex", v.text("uidHex", ""));
        return List.of(new YHostedTargetSpec("com.android.nfc", "com.android.nfc", NfcTarget.class.getName(), targetConfig));
    }

    @Override
    public View createPage(Context context) {
        boolean zh = context.getResources().getConfiguration().getLocales().get(0).getLanguage().equals("zh");
        boolean hasNfc = context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_NFC);
        android.nfc.NfcAdapter adapter = hasNfc ? android.nfc.NfcAdapter.getDefaultAdapter(context) : null;
        String nfcState = !hasNfc || adapter == null
                ? (zh ? "不支持" : "unavailable")
                : (adapter.isEnabled() ? (zh ? "已开启" : "enabled") : (zh ? "已关闭" : "disabled"));
        YHostedViews ui = new YHostedViews(context);
        var page = ui.page();
        var values = config.snapshot().values();

        var overview = ui.card(page);
        overview.addView(ui.label(zh ? "YNFC 门禁卡与控制器策略" : "YNFC access-card & controller policy"));
        overview.addView(ui.summary(zh
                ? "默认关闭，不自动请求 com.android.nfc 作用域。厂商 NCI/轮询反射钩子与恢复状态机仍在迁移中。"
                : "Disabled by default; never requests com.android.nfc scope automatically. Vendor NCI/polling hooks and recovery state machine are still being migrated."));
        var status = ui.summary((zh ? "硬件 NFC: " : "NFC hardware: ") + nfcState);
        overview.addView(status);

        var card = ui.card(page);
        var enabled = ui.switchControl(zh ? "启用 com.android.nfc 目标入口" : "Enable com.android.nfc target entry", values.flag("enabled", false));
        var hceOnly = ui.switchControl(zh ? "仅 HCE 模式（抑制读卡轮询）" : "HCE-only mode (suppress polling)", values.flag("hceOnly", false));
        card.addView(enabled);
        card.addView(hceOnly);
        card.addView(ui.label(zh ? "测试 UID（4/7/10 字节十六进制，留空清除）" : "Test UID (4/7/10 bytes hex, blank clears)"));
        var uid = ui.search("01020304");
        uid.setText(values.text("uidHex", ""));
        card.addView(uid);
        card.addView(ui.button(zh ? "4 字节标准 UID (01020304)" : "4-byte UID (01020304)", () -> {
            uid.setText("01020304");
            status.setText(zh ? "已选择 4 字节标准卡 UID" : "4-byte UID selected");
        }));
        card.addView(ui.button(zh ? "7 字节 Ultralight (04A1B2C3D4E5F6)" : "7-byte UID (04A1B2C3D4E5F6)", () -> {
            uid.setText("04A1B2C3D4E5F6");
            status.setText(zh ? "已选择 7 字节 Ultralight 卡 UID" : "7-byte UID selected");
        }));

        var actions = ui.card(page);
        actions.addView(ui.button(zh ? "保存配置" : "Save settings", () -> {
            final String normalized;
            try {
                normalized = normalizeUid(uid.getText().toString());
            } catch (IllegalArgumentException bad) {
                status.setText(zh ? "UID 必须为 4/7/10 字节十六进制" : "UID must be 4, 7 or 10 bytes hex");
                return;
            }
            Map<String, Object> changes = new LinkedHashMap<>();
            changes.put("enabled", enabled.isChecked());
            changes.put("hceOnly", hceOnly.isChecked());
            changes.put("uidHex", normalized);
            try {
                worker.submit(() -> {
                    try {
                        var current = config.refresh();
                        if (config.patch(current.revision(), changes) == YConfigStore.Result.STALE)
                            throw new IllegalStateException("settings busy");
                        services.events().publish("ynfc", YHostedTargetContext.REFRESH_TOPIC, "changed");
                        status.post(() -> {
                            uid.setText(normalized);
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
