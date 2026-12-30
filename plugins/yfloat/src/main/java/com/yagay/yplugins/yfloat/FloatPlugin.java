package com.yagay.yplugins.yfloat;

import android.content.Context;
import android.content.Intent;
import android.view.View;
import com.yagay.common.YHostedViews;
import com.yagay.common.sdk.YCommon;
import com.yagay.common.sdk.concurrent.YTaskScope;
import com.yagay.common.sdk.config.YConfigStore;
import com.yagay.common.sdk.plugin.hosted.YHostedPlugin;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetSpec;
import com.yagay.common.services.YOverlayController;
import com.yagay.common.sdk.plugin.hosted.YHostedPluginAccess;
import com.yagay.common.services.hosted.YHostedServices;
import org.json.JSONArray;
import org.json.JSONObject;
import java.text.SimpleDateFormat;
import java.util.*;

/** Hosted YFloat plugin: overlay preview, OCR result workspace, model catalog and capture policy. */
public final class FloatPlugin implements YHostedPlugin {
    private YHostedServices services;
    private YConfigStore config;
    private YTaskScope worker;
    private Context application;
    private YOverlayController previewOverlay;
    private volatile AutoCloseable pendingOcrTree;
    private volatile AutoCloseable pendingExport;
    private volatile String lastOcrText = "";
    private final List<String> recent = Collections.synchronizedList(new ArrayList<>());

    private record ModelSpec(String key, String title, String det, String rec, long detMin, long recMin, long detMax, long recMax) {}

    private static final List<ModelSpec> MODELS = List.of(
        new ModelSpec("tiny", "PP-OCRv6 Tiny", "PP-OCRv6_tiny_det_onnx", "PP-OCRv6_tiny_rec_onnx", 1500000, 4000000, 8000000, 16000000),
        new ModelSpec("small", "PP-OCRv6 Small", "PP-OCRv6_small_det_onnx", "PP-OCRv6_small_rec_onnx", 9000000, 20000000, 24000000, 50000000),
        new ModelSpec("medium", "PP-OCRv6 Medium", "PP-OCRv6_medium_det_onnx", "PP-OCRv6_medium_rec_onnx", 60000000, 74000000, 100000000, 125000000),
        new ModelSpec("mobile", "PP-OCRv5 Mobile", "PP-OCRv5_mobile_det_onnx", "PP-OCRv5_mobile_rec_onnx", 4000000, 14000000, 14000000, 35000000)
    );

    private static ModelSpec model(String key) {
        for (ModelSpec spec : MODELS) if (spec.key().equals(key)) return spec;
        return MODELS.get(0);
    }

    private void note(String message) {
        String stamp = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        synchronized (recent) {
            recent.add(0, stamp + "  " + message);
            while (recent.size() > 24) recent.remove(recent.size() - 1);
        }
    }

    private synchronized void cancelOcrTree() {
        AutoCloseable old = pendingOcrTree;
        pendingOcrTree = null;
        if (old != null) try { old.close(); } catch (Exception ignored) {}
    }

    private synchronized void cancelExport() {
        AutoCloseable old = pendingExport;
        pendingExport = null;
        if (old != null) try { old.close(); } catch (Exception ignored) {}
    }

    @Override
    public AutoCloseable start(Context application, YCommon common, YHostedPluginAccess access) throws Exception {
        this.application = application;
        services = YHostedServices.forPlugin(common, access);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("highLayer", false);
        schema.put("secureCapture", false);
        schema.put("edgeWake", false);
        schema.put("ocrBackend", "none");
        schema.put("secureCaptureUntil", 0L);
        schema.put("ocrModel", "tiny");
        schema.put("menuMainItems", 6);
        schema.put("previewSizeDp", 48);
        schema.put("previewAlpha", 100);
        schema.put("previewYBasis", 4000);
        schema.put("previewEdge", 1);
        schema.put("ocrHistory", "");
        schema.put("gestureTap", "none");
        schema.put("gestureDoubleTap", "none");
        schema.put("gestureLongPress", "none");
        schema.put("gestureSwipeLeft", "none");
        schema.put("gestureSwipeRight", "none");
        schema.put("gestureSwipeUp", "none");
        schema.put("gestureSwipeDown", "none");
        schema.put("gestureSwipeDistance", "80");
        schema.put("gestureVibrate", false);
        schema.put("gestureFollowTrack", true);
        schema.put("gestureSnapEdge", true);
        schema.put("gestureDoubleEdge", false);
        schema.put("gestureLockScreen", false);
        schema.put("gestureIme", true);
        schema.put("gestureFastMove", false);
        schema.put("customMenuActions", "[]");
        schema.put("ocrShowText", true);
        schema.put("ocrShowImage", true);
        schema.put("ocrCollapse", false);
        schema.put("circleBorderColor", "#FF2196F3");
        schema.put("circleBorderWidth", "2");
        config = services.config("yfloat", schema);
        lastOcrText = latestHistoryText();
        worker = new YTaskScope("yfloat", 1, 8);
        return () -> {
            new android.os.Handler(android.os.Looper.getMainLooper()).post(this::hidePreview);
            cancelOcrTree();
            cancelExport();
            worker.close();
        };
    }

    private String latestHistoryText() {
        try {
            var history = new JSONArray(config.snapshot().values().text("ocrHistory", ""));
            if (history.length() > 0) return history.getJSONObject(0).optString("text", "");
        } catch (Exception ignored) {}
        return "";
    }

    private List<JSONObject> historyEntries() {
        List<JSONObject> entries = new ArrayList<>();
        try {
            var history = new JSONArray(config.snapshot().values().text("ocrHistory", ""));
            for (int i = 0; i < history.length() && entries.size() < 12; i++) {
                var item = history.optJSONObject(i);
                if (item != null) entries.add(item);
            }
        } catch (Exception ignored) {}
        return entries;
    }

    private void saveOcrResult(View page, String text, String source, boolean zh) {
        lastOcrText = text;
        note((zh ? "OCR 识别 " : "OCR recognized ") + text.length() + (zh ? " 字符" : " chars"));
        try {
            worker.submit(() -> {
                try {
                    var entries = historyEntries();
                    var updated = new JSONArray();
                    var item = new JSONObject();
                    item.put("ts", System.currentTimeMillis());
                    item.put("source", source);
                    item.put("text", text.length() > 4000 ? text.substring(0, 4000) : text);
                    updated.put(item);
                    for (var existing : entries) if (updated.length() < 10) updated.put(existing);
                    var current = config.refresh();
                    config.patch(current.revision(), Map.of("ocrHistory", updated.toString()));
                    page.post(() -> {});
                } catch (Exception ignored) {}
                return null;
            });
        } catch (RuntimeException ignored) {}
    }

    private void hidePreview() {
        YOverlayController old;
        synchronized (this) {
            old = previewOverlay;
            previewOverlay = null;
        }
        if (old != null) {
            try { old.close(); } catch (RuntimeException ignored) {}
        }
    }

    @Override
    public List<YHostedTargetSpec> targetHooks() {
        var v = config.snapshot().values();
        if (!v.flag("secureCapture", false)) return List.of();
        Map<String, String> targetConfig = new TreeMap<>();
        targetConfig.put("enabled", "true");
        targetConfig.put("secure.capture", "true");
        targetConfig.put("until", Long.toString(v.longValue("secureCaptureUntil", 0L)));
        return List.of(new YHostedTargetSpec("android", "system_server", FloatTarget.class.getName(), targetConfig));
    }

    private void recognizeImage(Context context, YHostedViews ui, View page, android.widget.TextView status,
                                android.net.Uri uri, boolean zh) {
        status.setText(zh ? "正在请求宿主 OCR…" : "Requesting host OCR…");
        try {
            worker.submit(() -> {
                byte[] bytes;
                try (var in = context.getContentResolver().openInputStream(uri)) {
                    if (in == null) throw new java.io.IOException("unreadable image");
                    var out = new java.io.ByteArrayOutputStream();
                    byte[] buffer = new byte[16 * 1024];
                    int read;
                    while ((read = in.read(buffer)) > 0) {
                        if (out.size() + read > 2 * 1024 * 1024) throw new java.io.IOException("image too large");
                        out.write(buffer, 0, read);
                    }
                    bytes = out.toByteArray();
                }
                String encoded = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP);
                var response = HostCapabilityClient.call(services, "yfloat", "float.ocr",
                    new JSONObject().put("action", "recognize").put("imageBase64", encoded));
                final String text = response.optBoolean("ok")
                    ? response.optString("text", "")
                    : (zh ? "识别失败：" : "Recognition failed: ") + response.optString("status") + " " + response.optString("reason");
                page.post(() -> {
                    status.setText(zh ? "OCR 完成" : "OCR complete");
                    if (!response.optBoolean("ok")) return;
                    saveOcrResult(page, text, uri.toString(), zh);
                    var tokens = OcrSelectionText.tokens(text);
                    var spans = OcrSelectionText.align(text, tokens, 0);
                    var lines = new ArrayList<Integer>();
                    for (int i = 0; i < tokens.size(); i++) lines.add(0);
                    String[] actions = zh ? new String[]{"复制全文", "选词", "导出为 TXT"} : new String[]{"Copy all", "Select word", "Export as TXT"};
                    ui.dialog(zh ? "OCR 识别结果" : "OCR result", text.length() > 600 ? text.substring(0, 600) + "…" : text)
                        .setMessage(null).setItems(actions, (d, w) -> {
                            if (w == 0) {
                                copyToClipboard(text);
                                status.setText(zh ? "已复制全文" : "Copied all");
                            } else if (w == 1 && !tokens.isEmpty()) {
                                var labels = new ArrayList<String>();
                                var indices = new ArrayList<Integer>();
                                for (int i = 0; i < tokens.size(); i++) {
                                    labels.add(OcrSelectionText.selected(tokens, spans, List.of(i), lines));
                                    indices.add(i);
                                }
                                ui.dialog(zh ? "选择 OCR 词" : "Select OCR word", "").setMessage(null)
                                    .setItems(labels.toArray(new String[0]), (dd, ww) -> {
                                        String word = OcrSelectionText.selected(tokens, spans, List.of(indices.get(ww)), lines);
                                        copyToClipboard(word);
                                        status.setText(zh ? "已复制所选词" : "Selected word copied");
                                    }).show();
                            } else if (w == 2) {
                                exportText(context, ui, page, status, text, zh);
                            }
                        }).show();
                });
                return null;
            });
        } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
    }

    private void copyToClipboard(String text) {
        try { services.device().writeClipboard("YFloat OCR", text); } catch (SecurityException denied) {}
    }

    private void exportText(Context context, YHostedViews ui, View page, android.widget.TextView status, String text, boolean zh) {
        if (!services.capabilityGranted("documents")) {
            status.setText(zh ? "请在 YPlugs 为 YFloat 授权文件夹访问" : "Grant YFloat folder access in YPlugs");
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
                                var root = services.openTree(application, selection.tree()).root();
                                var resolver = application.getContentResolver();
                                if (resolver.getPersistedUriPermissions().stream().noneMatch(grant -> selection.tree().equals(grant.getUri()) && grant.isWritePermission()))
                                    throw new java.io.IOException("write grant unavailable");
                                var document = android.provider.DocumentsContract.createDocument(resolver, root, "text/plain", "YFloat-OCR-" + System.currentTimeMillis() + ".txt");
                                if (document == null) throw new java.io.IOException("document unavailable");
                                try (var out = resolver.openOutputStream(document, "w")) {
                                    if (out == null) throw new java.io.IOException("stream unavailable");
                                    out.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                }
                                note(zh ? "已导出 OCR 文本" : "Exported OCR text");
                                page.post(() -> status.setText(zh ? "OCR 文本已导出" : "OCR text exported"));
                            } catch (Exception error) {
                                page.post(() -> status.setText(zh ? "导出失败" : "Export failed"));
                            }
                            return null;
                        });
                    } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
                });
            }
        } catch (RuntimeException error) {
            status.setText(zh ? "请在 YPlugs 为 YFloat 授权文件夹访问" : "Grant YFloat folder access in YPlugs");
        }
    }

    private static String previewText(String text) {
        return text.length() > 160 ? text.substring(0, 160) + "…" : text;
    }

    private void executeCustomAction(Context context, JSONObject action, android.widget.TextView status, boolean zh) {
        String type = action.optString("type", "view_text");
        String value = action.optString("value", "");
        try {
            Intent intent = null;
            switch (type) {
                case "launch" -> {
                    intent = context.getPackageManager().getLaunchIntentForPackage(value);
                    if (intent == null) { status.setText(zh ? "无法启动应用" : "Cannot launch app"); return; }
                }
                case "view_web" -> intent = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(value.startsWith("http") ? value : "https://" + value));
                case "web_search" -> intent = new Intent(Intent.ACTION_WEB_SEARCH).putExtra(android.app.SearchManager.QUERY, value);
                case "dial" -> intent = new Intent(Intent.ACTION_DIAL, android.net.Uri.parse("tel:" + android.net.Uri.encode(value)));
                case "sms" -> intent = new Intent(Intent.ACTION_SENDTO, android.net.Uri.parse("smsto:" + android.net.Uri.encode(value)));
                case "email" -> intent = new Intent(Intent.ACTION_SENDTO, android.net.Uri.parse("mailto:" + android.net.Uri.encode(value)));
                case "map" -> intent = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(value.startsWith("geo:") ? value : "geo:0,0?q=" + android.net.Uri.encode(value)));
                case "send_text" -> intent = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, value);
                case "translate" -> intent = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://translate.google.com/?text=" + android.net.Uri.encode(value)));
                case "view_text" -> {
                    uiDialogText(action.optString("label", "YFloat"), value, status, zh);
                    return;
                }
                default -> { status.setText(zh ? "未知动作类型" : "Unknown action type"); return; }
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            status.setText((zh ? "已执行：" : "Ran: ") + action.optString("label", type));
        } catch (Exception error) {
            status.setText(zh ? "动作执行失败" : "Action failed");
        }
    }

    private void uiDialogText(String title, String text, android.widget.TextView status, boolean zh) {
        try { services.device().writeClipboard("YFloat", text); } catch (SecurityException denied) {}
        status.setText(zh ? "文本已复制到剪贴板" : "Text copied to clipboard");
    }

    private JSONArray customActions() {
        try { return new JSONArray(config.snapshot().values().text("customMenuActions", "[]")); }
        catch (Exception error) { return new JSONArray(); }
    }

    private void saveCustomActions(View page, JSONArray actions, android.widget.TextView status, boolean zh) {
        String raw = actions.toString();
        if (raw.length() > 16384) { status.setText(zh ? "自定义动作过多" : "Too many custom actions"); return; }
        try {
            worker.submit(() -> {
                try {
                    var current = config.refresh();
                    config.patch(current.revision(), Map.of("customMenuActions", raw));
                    note(zh ? "保存自定义菜单动作" : "Saved custom menu actions");
                    page.post(() -> status.setText(zh ? "自定义动作已保存" : "Custom actions saved"));
                } catch (Exception error) { page.post(() -> status.setText(zh ? "保存失败" : "Save failed")); }
                return null;
            });
        } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
    }

    @Override
    public View createPage(Context context) {
        boolean zh = context.getResources().getConfiguration().getLocales().get(0).getLanguage().equals("zh");
        YHostedViews ui = new YHostedViews(context);
        var page = ui.page();
        var overlayPage = ui.page();
        var ocrPage = ui.page();
        var logPage = ui.page();
        var values = config.snapshot().values();
        var perms = services.permissions();

        var overview = ui.card(page);
        overview.addView(ui.label(zh ? "YFloat 悬浮操作与取词" : "YFloat floating actions & OCR"));
        overview.addView(ui.summary(zh
            ? "所有系统权限均由 YPlugs 宿主管理，默认不请求 system_server 作用域。OCR 识别由宿主引擎执行，支持原词精确选词；原生 PaddleOCR 模型与系统级无障碍手势需宿主集成。"
            : "Permissions are owned by YPlugs host; system_server scope is opt-in. OCR runs through the host engine with source-accurate word selection; native PaddleOCR models and system-level accessibility gestures require host integration."));
        var status = ui.summary((zh ? "悬浮窗：" : "Overlay: ") + (perms.overlay() ? (zh ? "已授权" : "granted") : (zh ? "未授权" : "denied"))
            + " · " + (zh ? "无障碍：" : "Accessibility: ") + (perms.accessibility() ? (zh ? "已授权" : "granted") : (zh ? "未授权" : "denied")));
        overview.addView(status);
        overview.addView(ui.button(zh ? "打开悬浮窗权限设置" : "Open overlay permission settings", () -> openSettings(context, "overlay", status, zh)));
        overview.addView(ui.button(zh ? "打开无障碍设置（高层级悬浮窗）" : "Open accessibility settings", () -> openSettings(context, "accessibility", status, zh)));

        var card = ui.card(overlayPage);
        var highLayer = ui.switchControl(zh ? "优先高层级悬浮窗 (Accessibility)" : "Prefer high-layer overlay (Accessibility)", values.flag("highLayer", false));
        var edgeWake = ui.switchControl(zh ? "侧边唤醒条" : "Edge wake strips", values.flag("edgeWake", false));
        var secureCapture = ui.switchControl(zh ? "启用 FLAG_SECURE 截图策略入口" : "Enable FLAG_SECURE capture policy entry", values.flag("secureCapture", false));
        var backends = List.of("none", "mlkit", "ppocr");
        var ocrPicker = ui.choices(List.of(zh ? "OCR 后端：未启用" : "OCR backend: none", "ML Kit", "PaddleOCR"));
        ocrPicker.setSelection(Math.max(0, backends.indexOf(values.text("ocrBackend", "none"))));
        card.addView(highLayer);
        card.addView(edgeWake);
        card.addView(secureCapture);
        card.addView(ocrPicker);
        var modelKeys = MODELS.stream().map(ModelSpec::key).toList();
        var modelLabels = MODELS.stream().map(s -> s.title() + " · " + (zh ? "检测 " : "det ") + (s.detMin() / 1000000) + "–" + (s.detMax() / 1000000) + " MB").toList();
        var modelPicker = ui.choices(modelLabels);
        modelPicker.setSelection(Math.max(0, modelKeys.indexOf(values.text("ocrModel", "tiny"))));
        card.addView(ui.label(zh ? "PP-OCR 模型规格（由宿主下载与校验）" : "PP-OCR model variant (downloaded and verified by host)"));
        card.addView(modelPicker);
        var modelInfo = ui.summary("");
        Runnable renderModel = () -> {
            ModelSpec spec = model(MODELS.get(modelPicker.getSelectedItemPosition()).key());
            modelInfo.setText(spec.title() + "\n"
                + (zh ? "检测模型：" : "Detection: ") + spec.det() + " (" + spec.detMin() / 1000000 + "–" + spec.detMax() / 1000000 + " MB)\n"
                + (zh ? "识别模型：" : "Recognition: ") + spec.rec() + " (" + spec.recMin() / 1000000 + "–" + spec.recMax() / 1000000 + " MB)\n"
                + (zh ? "来源：huggingface.co/PaddlePaddle" : "Source: huggingface.co/PaddlePaddle"));
        };
        renderModel.run();
        card.addView(modelInfo);
        modelPicker.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            public void onNothingSelected(android.widget.AdapterView<?> p) {}
            public void onItemSelected(android.widget.AdapterView<?> p, View v, int position, long id) { renderModel.run(); }
        });
        var menuItemsValues = List.of(2, 4, 6, 8, 12, 16, 32);
        var menuItemsLabels = menuItemsValues.stream().map(n -> zh ? ("悬浮文本菜单主项：" + n) : ("Text menu main items: " + n)).toList();
        var menuItemsPicker = ui.choices(menuItemsLabels);
        menuItemsPicker.setSelection(Math.max(0, menuItemsValues.indexOf(values.integer("menuMainItems", 6))));
        card.addView(menuItemsPicker);

        var previewCard = ui.card(overlayPage);
        previewCard.addView(ui.label(zh ? "悬浮窗预览外观" : "Overlay preview appearance"));
        var sizeValues = List.of(36, 48, 64, 80);
        var sizeLabels = sizeValues.stream().map(n -> zh ? (n + " dp") : (n + " dp")).toList();
        var sizePicker = ui.choices(sizeLabels);
        sizePicker.setSelection(Math.max(0, sizeValues.indexOf(values.integer("previewSizeDp", 48))));
        previewCard.addView(ui.label(zh ? "按钮尺寸" : "Button size"));
        previewCard.addView(sizePicker);
        var alphaValues = List.of(100, 80, 60, 40);
        var alphaLabels = alphaValues.stream().map(n -> n + "%").toList();
        var alphaPicker = ui.choices(alphaLabels);
        alphaPicker.setSelection(Math.max(0, alphaValues.indexOf(values.integer("previewAlpha", 100))));
        previewCard.addView(ui.label(zh ? "不透明度" : "Opacity"));
        previewCard.addView(alphaPicker);
        var edgeValues = List.of(0, 1);
        var edgePicker = ui.choices(zh ? List.of("屏幕左侧", "屏幕右侧") : List.of("Left edge", "Right edge"));
        edgePicker.setSelection(Math.max(0, edgeValues.indexOf(values.integer("previewEdge", 1))));
        previewCard.addView(ui.label(zh ? "停靠边缘" : "Docked edge"));
        previewCard.addView(edgePicker);
        var yValues = List.of(1000, 2500, 4000, 5000, 7500, 9000);
        var yLabels = List.of("10%", "25%", "40%", "50%", "75%", "90%");
        var yPicker = ui.choices(yLabels);
        yPicker.setSelection(Math.max(0, yValues.indexOf(values.integer("previewYBasis", 4000))));
        previewCard.addView(ui.label(zh ? "垂直位置" : "Vertical position"));
        previewCard.addView(yPicker);

        var gestureCard = ui.card(overlayPage);
        gestureCard.addView(ui.label(zh ? "手势动作映射" : "Gesture action mapping"));
        gestureCard.addView(ui.summary(zh
            ? "配置悬浮按钮的点击、双击、长按与滑动动作；这些动作由宿主无障碍/悬浮服务读取，托管插件只保存映射与参数。"
            : "Configure tap, double-tap, long-press and swipe actions for the floating button; the host accessibility/overlay service reads these mappings, while the hosted plugin stores mappings and parameters."));
        var gestureActionValues = List.of("none", "back", "home", "recents", "notifications", "quick_settings", "power", "screenshot", "ocr", "lock_screen");
        var gestureActionLabels = zh
            ? List.of("无动作", "返回", "主页", "最近任务", "通知栏", "快捷设置", "电源菜单", "截图", "OCR", "锁屏")
            : List.of("None", "Back", "Home", "Recents", "Notifications", "Quick settings", "Power menu", "Screenshot", "OCR", "Lock screen");
        String[] gestureKeys = {"gestureTap", "gestureDoubleTap", "gestureLongPress", "gestureSwipeLeft", "gestureSwipeRight", "gestureSwipeUp", "gestureSwipeDown"};
        String[] gestureTitles = zh
            ? new String[]{"单击", "双击", "长按", "左滑", "右滑", "上滑", "下滑"}
            : new String[]{"Tap", "Double tap", "Long press", "Swipe left", "Swipe right", "Swipe up", "Swipe down"};
        var gesturePickers = new LinkedHashMap<String, android.widget.Spinner>();
        for (int i = 0; i < gestureKeys.length; i++) {
            gestureCard.addView(ui.label(gestureTitles[i]));
            var picker = ui.choices(gestureActionLabels);
            picker.setSelection(Math.max(0, gestureActionValues.indexOf(values.text(gestureKeys[i], "none"))));
            gestureCard.addView(picker);
            gesturePickers.put(gestureKeys[i], picker);
        }
        var swipeDistance = ui.search(zh ? "滑动触发距离 dp（20–300）" : "Swipe distance dp (20-300)");
        swipeDistance.setText(values.text("gestureSwipeDistance", "80"));
        gestureCard.addView(swipeDistance);
        var gestureVibrate = ui.switchControl(zh ? "手势振动反馈" : "Gesture vibration", values.flag("gestureVibrate", false));
        var gestureFollowTrack = ui.switchControl(zh ? "跟随手指拖动" : "Follow finger tracking", values.flag("gestureFollowTrack", true));
        var gestureSnapEdge = ui.switchControl(zh ? "松手吸附边缘" : "Snap to edge", values.flag("gestureSnapEdge", true));
        var gestureDoubleEdge = ui.switchControl(zh ? "双侧边缘条" : "Both edge strips", values.flag("gestureDoubleEdge", false));
        var gestureLockScreen = ui.switchControl(zh ? "锁屏时隐藏" : "Hide on lock screen", values.flag("gestureLockScreen", false));
        var gestureIme = ui.switchControl(zh ? "输入法弹出时避让" : "Avoid keyboard (IME)", values.flag("gestureIme", true));
        var gestureFastMove = ui.switchControl(zh ? "快速移动模式" : "Fast move mode", values.flag("gestureFastMove", false));
        for (var control : List.of(gestureVibrate, gestureFollowTrack, gestureSnapEdge, gestureDoubleEdge, gestureLockScreen, gestureIme, gestureFastMove)) gestureCard.addView(control);

        var customCard = ui.card(overlayPage);
        customCard.addView(ui.label(zh ? "自定义文本菜单动作" : "Custom text menu actions"));
        customCard.addView(ui.summary(zh
            ? "添加常用动作后，可在 OCR 结果或悬浮文本菜单中执行：启动应用、打开网址、搜索、拨号、短信、邮件、地图、翻译、发送文本或查看文本。"
            : "Add actions executable from OCR results or the floating text menu: launch app, open URL, search, dial, SMS, email, map, translate, send text or view text."));
        var customList = ui.list();
        customCard.addView(customList);
        var customRows = new ArrayList<JSONObject>();
        Runnable renderCustom = () -> {
            customRows.clear();
            var array = customActions();
            var labels = new ArrayList<String>();
            for (int i = 0; i < array.length(); i++) {
                var item = array.optJSONObject(i);
                if (item == null) continue;
                customRows.add(item);
                labels.add(item.optString("label", item.optString("type")) + "\n" + item.optString("type") + " · " + item.optString("value"));
            }
            ui.setRows(customList, labels.isEmpty() ? List.of(zh ? "（暂无自定义动作）" : "(no custom actions)") : labels);
        };
        renderCustom.run();
        customCard.addView(ui.button(zh ? "添加自定义动作" : "Add custom action", () -> {
            var editor = ui.page();
            var typeValues = List.of("launch", "view_web", "web_search", "dial", "sms", "email", "map", "translate", "send_text", "view_text");
            var typePicker = ui.choices(typeValues);
            editor.addView(ui.label(zh ? "动作类型" : "Action type"));
            editor.addView(typePicker);
            var labelInput = ui.search(zh ? "显示名称" : "Label");
            var valueInput = ui.search(zh ? "参数（包名 / 网址 / 文本等）" : "Value (package / URL / text...)");
            editor.addView(ui.label(zh ? "显示名称" : "Label"));
            editor.addView(labelInput);
            editor.addView(ui.label(zh ? "参数" : "Value"));
            editor.addView(valueInput);
            ui.dialog(zh ? "添加自定义动作" : "Add custom action", "").setView(ui.scroll(editor))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    String type = typeValues.get(Math.max(0, typePicker.getSelectedItemPosition()));
                    String label = labelInput.getText().toString().trim();
                    String value = valueInput.getText().toString().trim();
                    if (label.isEmpty() || value.isEmpty() || label.length() > 64 || value.length() > 2048) {
                        status.setText(zh ? "动作名称或参数无效" : "Invalid action label or value"); return;
                    }
                    try {
                        var array = customActions();
                        array.put(new JSONObject().put("type", type).put("label", label).put("value", value));
                        saveCustomActions(page, array, status, zh);
                        renderCustom.run();
                    } catch (Exception error) { status.setText(zh ? "添加失败" : "Add failed"); }
                }).show();
        }));
        customList.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= customRows.size()) return;
            executeCustomAction(context, customRows.get(position), status, zh);
        });
        customList.setOnItemLongClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= customRows.size()) return false;
            var target = customRows.get(position);
            ui.dialog(zh ? "删除自定义动作" : "Delete custom action", target.optString("label", ""))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    try {
                        var old = customActions();
                        var updated = new JSONArray();
                        for (int i = 0; i < old.length(); i++) {
                            var item = old.optJSONObject(i);
                            if (item != null && !(item.optString("type").equals(target.optString("type")) && item.optString("label").equals(target.optString("label")) && item.optString("value").equals(target.optString("value")))) updated.put(item);
                        }
                        saveCustomActions(page, updated, status, zh);
                        renderCustom.run();
                    } catch (Exception ignored) {}
                }).show();
            return true;
        });

        var actions = ui.card(overlayPage);
        actions.addView(ui.button(zh ? "切换悬浮窗测试预览" : "Toggle overlay test preview", () -> {
            synchronized (FloatPlugin.this) {
                if (previewOverlay != null) {
                    hidePreview();
                    status.setText(zh ? "已关闭悬浮窗测试预览" : "Overlay preview hidden");
                    return;
                }
                var dm = context.getResources().getDisplayMetrics();
                int sizeDp = Math.max(36, Math.min(80, sizeValues.get(Math.max(0, sizePicker.getSelectedItemPosition()))));
                int size = (int) (dm.density * sizeDp);
                int edge = edgeValues.get(edgePicker.getSelectedItemPosition());
                int x = FloatingPositionMath.edgeX(edge, dm.widthPixels, size);
                int y = FloatingPositionMath.yFromBasisPoints(yValues.get(yPicker.getSelectedItemPosition()), Math.max(0, dm.heightPixels - size));
                YOverlayController controller = services.overlay(size, size);
                var badge = ui.label("YF");
                badge.setAlpha(alphaValues.get(alphaPicker.getSelectedItemPosition()) / 100f);
                badge.setOnTouchListener(controller.dragListener());
                YOverlayController.State state = controller.show(badge, x, y);
                if (state == YOverlayController.State.SHOWN) {
                    previewOverlay = controller;
                    status.setText(zh ? "悬浮窗预览已显示（再次点击或离开页面关闭）" : "Overlay preview shown (tap again or leave page to hide)");
                    note(zh ? "显示悬浮窗预览" : "Overlay preview shown");
                } else {
                    controller.close();
                    status.setText((zh ? "无法显示悬浮窗: " : "Overlay unavailable: ") + state.name());
                }
            }
        }));
        actions.addView(ui.button(zh ? "保存配置" : "Save settings", () -> {
            Map<String, Object> changes = new LinkedHashMap<>();
            changes.put("highLayer", highLayer.isChecked());
            changes.put("edgeWake", edgeWake.isChecked());
            changes.put("secureCapture", secureCapture.isChecked());
            changes.put("ocrBackend", backends.get(Math.max(0, ocrPicker.getSelectedItemPosition())));
            changes.put("ocrModel", modelKeys.get(Math.max(0, modelPicker.getSelectedItemPosition())));
            changes.put("menuMainItems", menuItemsValues.get(Math.max(0, menuItemsPicker.getSelectedItemPosition())));
            changes.put("previewSizeDp", sizeValues.get(Math.max(0, sizePicker.getSelectedItemPosition())));
            changes.put("previewAlpha", alphaValues.get(Math.max(0, alphaPicker.getSelectedItemPosition())));
            changes.put("previewEdge", edgeValues.get(Math.max(0, edgePicker.getSelectedItemPosition())));
            changes.put("previewYBasis", yValues.get(Math.max(0, yPicker.getSelectedItemPosition())));
            int distance = 80;
            try { distance = Integer.parseInt(swipeDistance.getText().toString().trim()); } catch (Exception ignored) {}
            if (distance < 20 || distance > 300) { status.setText(zh ? "滑动距离需在 20–300 dp" : "Swipe distance must be 20-300 dp"); return; }
            changes.put("gestureSwipeDistance", Integer.toString(distance));
            for (var entry : gesturePickers.entrySet()) changes.put(entry.getKey(), gestureActionValues.get(Math.max(0, entry.getValue().getSelectedItemPosition())));
            changes.put("gestureVibrate", gestureVibrate.isChecked());
            changes.put("gestureFollowTrack", gestureFollowTrack.isChecked());
            changes.put("gestureSnapEdge", gestureSnapEdge.isChecked());
            changes.put("gestureDoubleEdge", gestureDoubleEdge.isChecked());
            changes.put("gestureLockScreen", gestureLockScreen.isChecked());
            changes.put("gestureIme", gestureIme.isChecked());
            changes.put("gestureFastMove", gestureFastMove.isChecked());
            try {
                worker.submit(() -> {
                    try {
                        var current = config.refresh();
                        if (config.patch(current.revision(), changes) == YConfigStore.Result.STALE)
                            throw new IllegalStateException("settings busy");
                        if(services.capabilityGranted("host_events"))services.events().publish("yfloat", YHostedTargetContext.REFRESH_TOPIC, "changed");
                        note(zh ? "保存配置" : "Saved settings");
                        status.post(() -> status.setText(zh ? "已保存；请在 YPlugs 检查权限与作用域状态" : "Saved; check permissions & scope in YPlugs"));
                    } catch (Exception e) {
                        status.post(() -> status.setText(zh ? "保存失败" : "Save failed"));
                    }
                    return null;
                });
            } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
        }));
        var leaseStatus = ui.summary(zh ? "安全截图许可未开启" : "Secure capture lease not armed");
        actions.addView(ui.button(zh ? "开启 30 秒安全截图许可" : "Arm 30-second secure capture lease", () -> {
            long until = System.currentTimeMillis() + 30000L;
            try {
                worker.submit(() -> {
                    try {
                        var current = config.refresh();
                        if (config.patch(current.revision(), Map.of("secureCaptureUntil", until)) == YConfigStore.Result.STALE)
                            throw new IllegalStateException("settings busy");
                        if(services.capabilityGranted("host_events"))services.events().publish("yfloat", YHostedTargetContext.REFRESH_TOPIC, "changed");
                        note(zh ? "开启 30 秒安全截图许可" : "Armed 30s secure capture lease");
                        status.post(() -> leaseStatus.setText(zh
                            ? "已开启 30 秒安全截图许可；请立即执行截图操作"
                            : "Secure capture lease armed for 30 seconds; capture now"));
                    } catch (Exception e) {
                        status.post(() -> leaseStatus.setText(zh ? "开启失败" : "Could not arm lease"));
                    }
                    return null;
                });
            } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
        }));
        actions.addView(leaseStatus);

        var resultCard = ui.card(ocrPage);
        resultCard.addView(ui.label(zh ? "OCR 结果与历史" : "OCR results & history"));
        var resultSummary = ui.summary("");
        var historyList = ui.list();
        final List<JSONObject>[] visibleHistory = new List[]{List.of()};
        Runnable renderResults = () -> {
            String latest = lastOcrText;
            resultSummary.setText(latest.isEmpty()
                ? (zh ? "尚无 OCR 结果" : "No OCR result yet")
                : (zh ? "最近结果：" : "Latest: ") + previewText(latest));
            visibleHistory[0] = historyEntries();
            var format = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US);
            ui.setRows(historyList, visibleHistory[0].stream().map(item -> {
                String text = item.optString("text", "");
                return format.format(new Date(item.optLong("ts", 0L))) + " · " + text.length() + (zh ? " 字符\n" : " chars\n") + previewText(text);
            }).toList());
        };
        renderResults.run();
        resultCard.addView(resultSummary);
        resultCard.addView(ui.button(zh ? "编辑最近 OCR 文本" : "Edit latest OCR text", () -> {
            var input = ui.search(zh ? "OCR 文本" : "OCR text");
            input.setSingleLine(false);
            input.setMinLines(4);
            input.setText(lastOcrText);
            ui.dialog(zh ? "编辑 OCR 文本" : "Edit OCR text", "").setView(ui.scroll(input))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    String edited = input.getText().toString();
                    saveOcrResult(page, edited, "edited", zh);
                    renderResults.run();
                    status.setText(zh ? "已保存编辑后的 OCR 文本" : "Edited OCR text saved");
                }).show();
        }));
        resultCard.addView(ui.button(zh ? "复制最近 OCR 文本" : "Copy latest OCR text", () -> {
            if (lastOcrText.isEmpty()) { status.setText(zh ? "尚无 OCR 结果" : "No OCR result yet"); return; }
            copyToClipboard(lastOcrText);
            status.setText(zh ? "已复制最近 OCR 文本" : "Latest OCR text copied");
        }));
        resultCard.addView(ui.button(zh ? "导出最近 OCR 文本为 TXT" : "Export latest OCR text as TXT", () -> {
            if (lastOcrText.isEmpty()) { status.setText(zh ? "尚无 OCR 结果" : "No OCR result yet"); return; }
            exportText(context, ui, page, status, lastOcrText, zh);
        }));
        resultCard.addView(historyList);
        historyList.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= visibleHistory[0].size()) return;
            String text = visibleHistory[0].get(position).optString("text", "");
            String[] choices = zh ? new String[]{"复制文本", "导出为 TXT", "设为当前文本"} : new String[]{"Copy text", "Export as TXT", "Use as current text"};
            ui.dialog(zh ? "OCR 历史" : "OCR history", previewText(text)).setMessage(null)
                .setNegativeButton(android.R.string.cancel, null)
                .setItems(choices, (d, w) -> {
                    if (w == 0) { copyToClipboard(text); status.setText(zh ? "已复制历史文本" : "History text copied"); }
                    else if (w == 1) exportText(context, ui, page, status, text, zh);
                    else { lastOcrText = text; renderResults.run(); status.setText(zh ? "已设为当前 OCR 文本" : "Set as current OCR text"); }
                }).show();
        });
        resultCard.addView(ui.button(zh ? "清空 OCR 历史" : "Clear OCR history", () ->
            ui.dialog(zh ? "清空 OCR 历史" : "Clear OCR history", zh ? "将清除本地保存的 OCR 历史文本。" : "Stored OCR history text will be cleared.")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    try {
                        worker.submit(() -> {
                            try {
                                var current = config.refresh();
                                config.patch(current.revision(), Map.of("ocrHistory", ""));
                                lastOcrText = "";
                                page.post(() -> { renderResults.run(); status.setText(zh ? "OCR 历史已清空" : "OCR history cleared"); });
                            } catch (Exception ignored) {}
                            return null;
                        });
                    } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
                }).show()));

        var displayCard = ui.card(ocrPage);
        displayCard.addView(ui.label(zh ? "OCR / 圈选显示设置" : "OCR / circle selection display"));
        var ocrShowText = ui.switchControl(zh ? "显示识别文本" : "Show recognized text", values.flag("ocrShowText", true));
        var ocrShowImage = ui.switchControl(zh ? "显示选区图片" : "Show selection image", values.flag("ocrShowImage", true));
        var ocrCollapse = ui.switchControl(zh ? "默认折叠结果" : "Collapse results by default", values.flag("ocrCollapse", false));
        var circleColor = ui.search(zh ? "圈选边框颜色 #AARRGGBB" : "Circle border color #AARRGGBB");
        circleColor.setText(values.text("circleBorderColor", "#FF2196F3"));
        var circleWidth = ui.search(zh ? "圈选边框宽度 1–8 dp" : "Circle border width 1-8 dp");
        circleWidth.setText(values.text("circleBorderWidth", "2"));
        for (var control : List.of(ocrShowText, ocrShowImage, ocrCollapse, circleColor, circleWidth)) displayCard.addView(control);
        displayCard.addView(ui.button(zh ? "保存 OCR 显示设置" : "Save OCR display settings", () -> {
            String color = circleColor.getText().toString().trim();
            int width;
            try { width = Integer.parseInt(circleWidth.getText().toString().trim()); } catch (Exception error) { width = -1; }
            if (!color.matches("#[0-9A-Fa-f]{8}") || width < 1 || width > 8) {
                status.setText(zh ? "颜色需为 #AARRGGBB，宽度 1–8" : "Color must be #AARRGGBB and width 1-8"); return;
            }
            final int borderWidth = width;
            Map<String, Object> changes = new LinkedHashMap<>();
            changes.put("ocrShowText", ocrShowText.isChecked());
            changes.put("ocrShowImage", ocrShowImage.isChecked());
            changes.put("ocrCollapse", ocrCollapse.isChecked());
            changes.put("circleBorderColor", color.toUpperCase(Locale.ROOT));
            changes.put("circleBorderWidth", Integer.toString(borderWidth));
            try {
                worker.submit(() -> {
                    try {
                        var current = config.refresh();
                        if (config.patch(current.revision(), changes) == YConfigStore.Result.STALE) throw new IllegalStateException("settings busy");
                        if(services.capabilityGranted("host_events"))services.events().publish("yfloat", YHostedTargetContext.REFRESH_TOPIC, "changed");
                        note(zh ? "保存 OCR 显示设置" : "Saved OCR display settings");
                        page.post(() -> status.setText(zh ? "OCR 显示设置已保存" : "OCR display settings saved"));
                    } catch (Exception error) { page.post(() -> status.setText(zh ? "保存失败" : "Save failed")); }
                    return null;
                });
            } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
        }));

        var hostCard = ui.card(ocrPage);
        hostCard.addView(ui.label(zh ? "YPlugs 宿主 OCR 引擎" : "YPlugs host OCR engine"));
        var hostStatus = ui.summary(zh ? "OCR 识别引擎由 YPlugs 宿主提供" : "OCR engine is provided by the YPlugs host");
        hostCard.addView(hostStatus);
        hostCard.addView(ui.button(zh ? "检查宿主 OCR 引擎" : "Check host OCR engine", () -> {
            try {
                worker.submit(() -> {
                    var response = HostCapabilityClient.call(services, "yfloat", "float.ocr",
                        new JSONObject().put("action", "status"));
                    boolean available = response.optBoolean("available", false);
                    String text = response.optBoolean("ok")
                        ? (available
                            ? (zh ? "宿主 OCR 引擎已就绪" : "Host OCR engine available")
                            : (zh ? "宿主 OCR 引擎未安装（可在 YPlugs 集成原生/MLKit 引擎后启用）" : "Host OCR engine not installed; integrate a native/MLKit engine in YPlugs to enable"))
                        : (zh ? "查询失败：" : "Query failed: ") + response.optString("status");
                    final String summary = text;
                    page.post(() -> { hostStatus.setText(summary); note(zh ? "检查宿主 OCR 引擎" : "Checked host OCR engine"); });
                    return null;
                });
            } catch (RuntimeException busy) { hostStatus.setText(zh ? "任务繁忙" : "Busy"); }
        }));
        hostCard.addView(ui.button(zh ? "扫描授权文件夹图片并 OCR 取词" : "Recognize image from granted folder", () -> {
            cancelOcrTree();
            try {
                synchronized (FloatPlugin.this) {
                    pendingOcrTree = services.requestTree(selection -> {
                        cancelOcrTree();
                        if (!page.isAttachedToWindow()) return;
                        if (selection.tree() == null || !selection.readable()) {
                            hostStatus.setText(zh ? "未获得文件夹读取权限" : "Folder read access unavailable");
                            return;
                        }
                        hostStatus.setText(zh ? "正在读取图片列表…" : "Reading images…");
                        try {
                            worker.submit(() -> {
                                var root = services.openTree(context, selection.tree()).root();
                                var resolver = context.getContentResolver();
                                var names = new ArrayList<String>();
                                var uris = new ArrayList<android.net.Uri>();
                                try (var cursor = resolver.query(android.provider.DocumentsContract.buildDocumentUriUsingTree(root,
                                    android.provider.DocumentsContract.getTreeDocumentId(root)), null, null, null, null)) {
                                    if (cursor != null) while (cursor.moveToNext()) {
                                        int nameIdx = cursor.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                                        int mimeIdx = cursor.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE);
                                        int idIdx = cursor.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID);
                                        if (nameIdx < 0 || mimeIdx < 0 || idIdx < 0) continue;
                                        String mime = cursor.getString(mimeIdx);
                                        if (mime == null || !mime.startsWith("image/")) continue;
                                        names.add(cursor.getString(nameIdx));
                                        uris.add(android.provider.DocumentsContract.buildDocumentUriUsingTree(root, cursor.getString(idIdx)));
                                        if (uris.size() >= 64) break;
                                    }
                                }
                                final ArrayList<String> fNames = names;
                                final ArrayList<android.net.Uri> fUris = uris;
                                page.post(() -> {
                                    if (fNames.isEmpty()) { hostStatus.setText(zh ? "文件夹内没有图片" : "No images in folder"); return; }
                                    ui.dialog(zh ? "选择图片进行 OCR" : "Select image for OCR", "").setMessage(null)
                                        .setItems(fNames.toArray(new String[0]), (d, w) -> recognizeImage(context, ui, page, hostStatus, fUris.get(w), zh));
                                });
                                return null;
                            });
                        } catch (RuntimeException busy) { hostStatus.setText(zh ? "任务繁忙" : "Busy"); }
                    });
                }
            } catch (RuntimeException error) { hostStatus.setText(zh ? "请选择 YPlugs 已授权文件夹" : "Grant a folder in YPlugs first"); }
        }));

        var logCard = ui.card(logPage);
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
        logCard.addView(ui.button(zh ? "导出诊断日志" : "Export diagnostics log", () -> {
            var out = new StringBuilder();
            out.append("YFloat diagnostics\n");
            try { out.append("config=").append(new JSONObject(config.snapshot().values().snapshot()).toString(2)).append("\n"); } catch (Exception ignored) {}
            out.append("recent=\n");
            synchronized (recent) { for (String line : recent) out.append(line).append('\n'); }
            exportText(context, ui, page, status, out.toString(), zh);
        }));

        page.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            public void onViewAttachedToWindow(View v) {}
            public void onViewDetachedFromWindow(View v) { hidePreview(); cancelExport(); }
        });
        return ui.paged(
                zh ? List.of("概览", "设置与预览", "OCR", "日志") : List.of("Overview", "Settings & preview", "OCR", "Log"),
                List.of(ui.scroll(page), ui.scroll(overlayPage), ui.scroll(ocrPage), ui.scroll(logPage)));
    }

    private void openSettings(Context context, String capability, android.widget.TextView status, boolean zh) {
        try {
            Intent intent = services.settings(capability);
            if (intent == null) { status.setText(zh ? "宿主未提供该设置入口" : "Settings unavailable"); return; }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Exception error) {
            status.setText(zh ? "无法打开设置" : "Cannot open settings");
        }
    }
}
