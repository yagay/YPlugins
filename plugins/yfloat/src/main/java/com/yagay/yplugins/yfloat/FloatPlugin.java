package com.yagay.yplugins.yfloat;

import android.content.Context;
import android.view.View;
import com.yagay.common.YHostedViews;
import com.yagay.common.sdk.YCommon;
import com.yagay.common.sdk.concurrent.YTaskScope;
import com.yagay.common.sdk.config.YConfigStore;
import com.yagay.common.sdk.plugin.hosted.YHostedPlugin;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetSpec;
import com.yagay.common.services.hosted.YHostedServices;
import java.util.*;

/** Hosted YFloat configuration plugin. Overlay, accessibility and system_server scope are opt-in. */
public final class FloatPlugin implements YHostedPlugin {
    private YHostedServices services;
    private YConfigStore config;
    private YTaskScope worker;

    @Override
    public AutoCloseable start(Context application, YCommon common) throws Exception {
        services = common.services().require(YHostedServices.class);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("highLayer", false);
        schema.put("secureCapture", false);
        schema.put("edgeWake", false);
        schema.put("ocrBackend", "none");
        config = services.config("yfloat", schema);
        worker = new YTaskScope("yfloat", 1, 8);
        return () -> worker.close();
    }

    @Override
    public List<YHostedTargetSpec> targetHooks() {
        var v = config.snapshot().values();
        if (!v.flag("secureCapture", false)) return List.of();
        Map<String, String> targetConfig = new TreeMap<>();
        targetConfig.put("enabled", "true");
        targetConfig.put("secure.capture", "true");
        return List.of(new YHostedTargetSpec("android", "system_server", FloatTarget.class.getName(), targetConfig));
    }

    @Override
    public View createPage(Context context) {
        boolean zh = context.getResources().getConfiguration().getLocales().get(0).getLanguage().equals("zh");
        YHostedViews ui = new YHostedViews(context);
        var page = ui.page();
        var values = config.snapshot().values();
        var perms = services.permissions();

        var overview = ui.card(page);
        overview.addView(ui.label(zh ? "YFloat 悬浮操作与取词" : "YFloat floating actions & OCR"));
        overview.addView(ui.summary(zh
                ? "所有系统权限均由 YPlugs 宿主管理，默认不请求 system_server 作用域。悬浮交互、OCR 模型与手势引擎仍在迁移中。"
                : "Permissions are owned by YPlugs host; system_server scope is opt-in. Overlay gestures, OCR models and native libs are still being migrated."));
        var status = ui.summary((zh ? "悬浮窗：" : "Overlay: ") + (perms.overlay() ? (zh ? "已授权" : "granted") : (zh ? "未授权" : "denied"))
                + " · " + (zh ? "无障碍：" : "Accessibility: ") + (perms.accessibility() ? (zh ? "已授权" : "granted") : (zh ? "未授权" : "denied")));
        overview.addView(status);

        var card = ui.card(page);
        var highLayer = ui.switchControl(zh ? "优先高层级悬浮窗 (Accessibility)" : "Prefer high-layer overlay (Accessibility)", values.flag("highLayer", false));
        var edgeWake = ui.switchControl(zh ? "侧边唤醒条" : "Edge wake strips", values.flag("edgeWake", false));
        var secureCapture = ui.switchControl(zh ? "启用 FLAG_SECURE 截图策略入口" : "Enable FLAG_SECURE capture policy entry", values.flag("secureCapture", false));
        var backends = List.of("none", "mlkit", "ppocr");
        var ocrPicker = ui.choices(List.of(zh ? "OCR 后端：未启用" : "OCR backend: none", "ML Kit", "PaddleOCR (pending model cache)"));
        ocrPicker.setSelection(Math.max(0, backends.indexOf(values.text("ocrBackend", "none"))));
        card.addView(highLayer);
        card.addView(edgeWake);
        card.addView(secureCapture);
        card.addView(ocrPicker);

        var actions = ui.card(page);
        actions.addView(ui.button(zh ? "保存配置" : "Save settings", () -> {
            Map<String, Object> changes = new LinkedHashMap<>();
            changes.put("highLayer", highLayer.isChecked());
            changes.put("edgeWake", edgeWake.isChecked());
            changes.put("secureCapture", secureCapture.isChecked());
            changes.put("ocrBackend", backends.get(Math.max(0, ocrPicker.getSelectedItemPosition())));
            try {
                worker.submit(() -> {
                    try {
                        var current = config.refresh();
                        if (config.patch(current.revision(), changes) == YConfigStore.Result.STALE)
                            throw new IllegalStateException("settings busy");
                        services.events().publish("yfloat", YHostedTargetContext.REFRESH_TOPIC, "changed");
                        status.post(() -> status.setText(zh ? "已保存；请在 YPlugs 检查权限与作用域状态" : "Saved; check permissions & scope in YPlugs"));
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
