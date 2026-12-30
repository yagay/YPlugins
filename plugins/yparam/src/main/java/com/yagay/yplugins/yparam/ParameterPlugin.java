package com.yagay.yplugins.yparam;

import android.content.Context;
import android.content.res.Configuration;
import android.util.DisplayMetrics;
import android.view.View;
import android.widget.EditText;
import android.widget.Spinner;
import com.yagay.common.sdk.YCommon;
import com.yagay.common.YHostedViews;
import com.yagay.common.sdk.plugin.hosted.*;
import com.yagay.common.sdk.concurrent.YTaskScope;
import com.yagay.common.sdk.plugin.hosted.YHostedPluginAccess;
import com.yagay.common.services.hosted.YHostedServices;
import java.util.*;
import org.json.JSONObject;

public final class ParameterPlugin implements YHostedPlugin {
    private YHostedTargetProfiles profiles;
    private com.yagay.common.sdk.config.YConfigStore store;
    private YHostedServices services;
    private YTaskScope worker;

    @Override public AutoCloseable start(Context app, YCommon common, YHostedPluginAccess access) throws Exception {
        services = YHostedServices.forPlugin(common, access);
        Map<String,Object> schema = new LinkedHashMap<>(YHostedTargetProfiles.schema());
        schema.put("showSystem", false);
        schema.put("configuredOnly", false);
        schema.put("baselines", "{}");
        store = services.config("yparam", schema);
        profiles = new YHostedTargetProfiles(store, EnvironmentTarget.class.getName(), app.getPackageName());
        worker = new YTaskScope("yparam", 1, 16);
        return () -> worker.close();
    }

    @Override public List<YHostedTargetSpec> targetHooks() { return profiles.targets(); }

    private record Field(String key, String label, String english, String kind, double min, double max, String[] presets) {
        boolean choice() { return presets != null || kind.contains("|"); }
        boolean enumChoice() { return kind.contains("|"); }
    }

    private static Field preset(String key, String label, String english, String kind, double min, double max, String... presets) {
        return new Field(key, label, english, kind, min, max, presets);
    }

    private static Field enumField(String key, String label, String english, String kind) {
        return new Field(key, label, english, kind, 0, 0, null);
    }

    private static final List<Field> FIELDS = List.of(
        preset("densityDpi", "显示密度 DPI", "Density DPI", "int", 72, 2000,
            "120", "160", "213", "240", "280", "320", "360", "380", "400", "420", "440", "480", "560", "640"),
        preset("widthPixels", "屏幕宽度 px", "Width px", "int", 100, 16000, "720", "900", "1080", "1200", "1440"),
        preset("heightPixels", "屏幕高度 px", "Height px", "int", 100, 16000, "1280", "1600", "1920", "2160", "2340", "2400", "2520", "2670", "2772", "3120", "3200"),
        preset("smallestWidthDp", "最小宽度 dp", "Smallest width dp", "int", 100, 16000, "320", "360", "384", "392", "411", "480", "600", "720", "840"),
        preset("screenWidthDp", "逻辑宽度 dp", "Width dp", "int", 100, 16000, "320", "360", "384", "392", "411", "480", "600", "720", "840"),
        preset("screenHeightDp", "逻辑高度 dp", "Height dp", "int", 100, 16000, "640", "720", "800", "840", "891", "960", "1080", "1280"),
        preset("fontScale", "字体缩放", "Font scale", "number", 0.5, 5, "0.80", "0.90", "0.95", "1.00", "1.05", "1.10", "1.15", "1.20", "1.30"),
        new Field("xdpi", "水平 DPI", "Horizontal DPI", "number", 20, 2000, null),
        new Field("ydpi", "垂直 DPI", "Vertical DPI", "number", 20, 2000, null),
        preset("refreshRate", "刷新率 Hz", "Refresh rate Hz", "number", 1, 500, "60", "90", "120", "144", "165"),
        preset("localeTag", "语言（zh-CN / en-GB）", "Locale (zh-CN / en-GB)", "locale", 0, 0, "zh-CN", "zh-TW", "en-GB", "en-US", "ja-JP", "ko-KR", "de-DE", "fr-FR"),
        preset("timeZoneId", "时区（Europe/London）", "Time zone (Europe/London)", "zone", 0, 0, "UTC", "Asia/Shanghai", "Asia/Hong_Kong", "Asia/Tokyo", "Asia/Seoul", "Asia/Kuala_Lumpur", "Asia/Singapore", "Europe/London", "Europe/Paris", "Europe/Berlin", "America/New_York", "America/Chicago", "America/Denver", "America/Los_Angeles"),
        enumField("nightMode", "主题 light / dark", "Theme light / dark", "light|dark"),
        enumField("orientation", "方向 portrait / landscape / sensor / locked", "Orientation portrait / landscape / sensor / locked", "portrait|landscape|sensor|locked"),
        new Field("userAgent", "WebView User-Agent", "WebView User-Agent", "text", 0, 512, null),
        enumField("allowScreenshots", "允许截图 true / false", "Allow screenshots true / false", "true|false"),
        enumField("keepScreenOn", "常亮 true / false", "Keep screen on true / false", "true|false"),
        enumField("locationMode", "测试定位 fixed / random", "Test location fixed / random", "fixed|random"),
        new Field("latitude", "纬度", "Latitude", "number", -90, 90, null),
        new Field("longitude", "经度", "Longitude", "number", -180, 180, null),
        new Field("altitude", "海拔 m", "Altitude m", "number", -12000, 100000, null),
        preset("accuracy", "精度 m", "Accuracy m", "number", 0, 100000, "3", "5", "10", "20", "50", "100"),
        preset("speed", "速度 m/s", "Speed m/s", "number", 0, 10000, "0", "1.4", "5", "10", "20", "30"),
        preset("bearing", "方向角", "Bearing", "number", 0, 359.999, "0", "45", "90", "135", "180", "225", "270", "315"),
        preset("randomRadiusMeters", "随机半径 m", "Random radius m", "number", 0, 100000, "0", "10", "50", "100", "500", "1000", "5000"),
        preset("locationUpdateIntervalMs", "随机间隔 ms", "Random interval ms", "int", 1000, 86400000, "1000", "3000", "5000", "10000", "30000", "60000")
    );

    private static Object parse(Field f, String s) {
        if (f.kind().equals("int") || f.kind().equals("number")) {
            double d = Double.parseDouble(s);
            if (!Double.isFinite(d) || d < f.min() || d > f.max()) throw new IllegalArgumentException(f.key());
            if (f.kind().equals("int")) return Integer.parseInt(s);
            return d;
        }
        if (f.kind().equals("locale")) { if (new Locale.Builder().setLanguageTag(s).build().getLanguage().isBlank()) throw new IllegalArgumentException(f.key()); return s; }
        if (f.kind().equals("zone")) { java.time.ZoneId.of(s); return s; }
        if (f.kind().equals("text")) { if (s.length() > f.max() || s.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException(f.key()); return s; }
        if (!Arrays.asList(f.kind().split("\\|")).contains(s)) throw new IllegalArgumentException(f.key());
        return f.kind().equals("true|false") ? Boolean.valueOf(s) : s;
    }

    private static String baselineValue(Field f, DisplayMetrics dm, Configuration cf) {
        return switch (f.key()) {
            case "densityDpi" -> String.valueOf(dm.densityDpi);
            case "widthPixels" -> String.valueOf(dm.widthPixels);
            case "heightPixels" -> String.valueOf(dm.heightPixels);
            case "smallestWidthDp" -> String.valueOf(cf.smallestScreenWidthDp);
            case "screenWidthDp" -> String.valueOf(cf.screenWidthDp);
            case "screenHeightDp" -> String.valueOf(cf.screenHeightDp);
            case "fontScale" -> String.format(Locale.US, "%.2f", cf.fontScale);
            case "xdpi" -> String.format(Locale.US, "%.1f", dm.xdpi);
            case "ydpi" -> String.format(Locale.US, "%.1f", dm.ydpi);
            case "refreshRate" -> "—";
            case "localeTag" -> Locale.getDefault().toLanguageTag();
            case "timeZoneId" -> TimeZone.getDefault().getID();
            case "nightMode" -> (cf.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES ? "dark" : "light";
            case "orientation" -> cf.orientation == Configuration.ORIENTATION_LANDSCAPE ? "landscape" : "portrait";
            case "allowScreenshots", "keepScreenOn" -> "应用默认";
            case "userAgent" -> "WebView 默认";
            case "locationMode", "latitude", "longitude", "altitude", "accuracy", "speed", "bearing", "randomRadiusMeters", "locationUpdateIntervalMs" -> "真实定位";
            default -> "—";
        };
    }

    private static String enumLabel(String value, boolean zh) {
        return switch (value) {
            case "light" -> zh ? "浅色" : "Light";
            case "dark" -> zh ? "深色" : "Dark";
            case "portrait" -> zh ? "竖屏" : "Portrait";
            case "landscape" -> zh ? "横屏" : "Landscape";
            case "sensor" -> zh ? "跟随传感器" : "Sensor";
            case "locked" -> zh ? "锁定当前" : "Lock current";
            case "true" -> zh ? "是 / 允许" : "Yes / allow";
            case "false" -> zh ? "否 / 禁止" : "No / block";
            case "fixed" -> zh ? "固定位置" : "Fixed";
            case "random" -> zh ? "随机半径" : "Random radius";
            default -> value;
        };
    }

    @Override public View createPage(Context context) {
        boolean zh = context.getResources().getConfiguration().getLocales().get(0).getLanguage().equals("zh");
        var ui = new YHostedViews(context);
        var page = ui.page();
        var presetsPage = ui.page();
        var fieldsPage = ui.page();
        var appsPage = ui.page();
        var diagPage = ui.page();
        var group = ui.card(page);
        group.addView(ui.label(zh ? "应用参数配置" : "Application environment profiles"));
        group.addView(ui.summary(zh ? "每个包名或具体进程独立配置。留空保留系统原值。新作用域需在 YPlugs 授权并重启目标进程。定位仅修改已有位置对象的返回值，不授予定位权限。" : "Each package or exact process has a separate profile. Blank preserves the original value. New scope requires authorization and process restart. Location testing changes existing location getters, not permissions."));
        var target = ui.search(zh ? "目标包名或包名:进程" : "Package or package:process");
        group.addView(target);
        var picker = ui.choices(List.of(zh ? "选择已有配置" : "Select saved profile"));
        group.addView(picker);
        var status = ui.summary("");
        group.addView(status);
        var baseline = ui.card(page);
        baseline.addView(ui.label(zh ? "当前设备基准值" : "Current device baseline"));
        var dm = context.getResources().getDisplayMetrics();
        var cf = context.getResources().getConfiguration();
        baseline.addView(ui.summary(String.format(Locale.US,
            "%dx%d px · %d dpi · SW %ddp (%dx%ddp) · font %.2f · %s · %s",
            dm.widthPixels, dm.heightPixels, dm.densityDpi,
            cf.smallestScreenWidthDp, cf.screenWidthDp, cf.screenHeightDp, cf.fontScale,
            Locale.getDefault().toLanguageTag(), TimeZone.getDefault().getID())));

        var inputs = new LinkedHashMap<Field, EditText>();
        var spinners = new LinkedHashMap<Field, Spinner>();
        var optionValues = new LinkedHashMap<Field, List<String>>();
        var customLabels = new LinkedHashMap<Field, String>();

        java.util.function.Function<Field, String> valueOf = f -> {
            Spinner spinner = spinners.get(f);
            if (spinner == null) {
                EditText input = inputs.get(f);
                return input == null ? "" : input.getText().toString().trim();
            }
            int position = spinner.getSelectedItemPosition();
            List<String> values = optionValues.get(f);
            if (position <= 0 || values == null || position > values.size()) return "";
            String value = values.get(position - 1);
            if ("__custom__".equals(value)) {
                EditText input = inputs.get(f);
                return input == null ? "" : input.getText().toString().trim();
            }
            return value;
        };
        java.util.function.BiConsumer<Field, String> setValue = (f, raw) -> {
            String value = raw == null ? "" : raw;
            Spinner spinner = spinners.get(f);
            if (spinner == null) {
                EditText input = inputs.get(f);
                if (input != null) input.setText(value);
                return;
            }
            List<String> values = optionValues.get(f);
            if (value.isEmpty()) { spinner.setSelection(0); return; }
            for (int i = 0; i < values.size(); i++) {
                if (values.get(i).equals(value)) { spinner.setSelection(i + 1); return; }
            }
            int customIndex = values.indexOf("__custom__");
            EditText input = inputs.get(f);
            if (customIndex >= 0 && input != null) {
                input.setText(value);
                spinner.setSelection(customIndex + 1);
            } else if (input != null) {
                input.setText(value);
            }
        };
        java.util.function.Consumer<Field> clearField = f -> setValue.accept(f, "");

        var presetCard = ui.card(presetsPage);
        presetCard.addView(ui.label(zh ? "快捷预设（填充后请点击保存）" : "Quick presets (review and save)"));
        java.util.function.BiConsumer<String, Map<String, String>> applyPreset = (message, valuesToSet) -> {
            for (Field field : FIELDS) {
                if (valuesToSet.containsKey(field.key())) setValue.accept(field, valuesToSet.get(field.key()));
                else if (field.key().equals("densityDpi") || field.key().equals("fontScale") || field.key().equals("smallestWidthDp") || field.key().equals("localeTag") || field.key().equals("timeZoneId") || field.key().equals("latitude") || field.key().equals("longitude"))
                    clearField.accept(field);
            }
            status.setText(message);
        };
        presetCard.addView(ui.button(zh ? "紧凑显示 (360dpi / 0.9x)" : "Compact (360dpi / 0.9x)", () ->
            applyPreset.accept(zh ? "已填充紧凑显示预设" : "Compact display preset applied", Map.of("densityDpi", "360", "fontScale", "0.9"))));
        presetCard.addView(ui.button(zh ? "平板宽度 (SW 600dp)" : "Tablet width (SW 600dp)", () ->
            applyPreset.accept(zh ? "已填充平板布局预设 (SW 600dp)" : "Tablet layout preset applied (SW 600dp)", Map.of("smallestWidthDp", "600", "densityDpi", "320"))));
        presetCard.addView(ui.button(zh ? "大字体 (1.25x)" : "Large font (1.25x)", () ->
            applyPreset.accept(zh ? "已填充大字体预设" : "Large font preset applied", Map.of("fontScale", "1.25"))));
        presetCard.addView(ui.button(zh ? "英国区域 (en-GB / Europe/London)" : "UK region (en-GB / Europe/London)", () ->
            applyPreset.accept(zh ? "已填充英国区域预设" : "UK region preset applied", Map.of("localeTag", "en-GB", "timeZoneId", "Europe/London"))));
        presetCard.addView(ui.button(zh ? "北京定位与时区" : "Beijing (39.9N, 116.4E / Asia/Shanghai)", () ->
            applyPreset.accept(zh ? "已填充北京定位与时区" : "Beijing location & time zone applied", Map.of("locationMode", "fixed", "latitude", "39.9042", "longitude", "116.4074", "timeZoneId", "Asia/Shanghai", "localeTag", "zh-CN"))));
        presetCard.addView(ui.button(zh ? "伦敦定位与时区" : "London (51.5N, -0.1E / Europe/London)", () ->
            applyPreset.accept(zh ? "已填充伦敦定位与时区" : "London location & time zone applied", Map.of("locationMode", "fixed", "latitude", "51.5074", "longitude", "-0.1278", "timeZoneId", "Europe/London", "localeTag", "en-GB"))));
        presetCard.addView(ui.button(zh ? "东京定位与时区" : "Tokyo (35.7N, 139.7E / Asia/Tokyo)", () ->
            applyPreset.accept(zh ? "已填充东京定位与时区" : "Tokyo location & time zone applied", Map.of("locationMode", "fixed", "latitude", "35.6762", "longitude", "139.6503", "timeZoneId", "Asia/Tokyo", "localeTag", "ja-JP"))));

        group.addView(ui.button(zh ? "导入旧版配置 JSON" : "Import legacy profile JSON", () -> {
            var input = ui.search(zh ? "粘贴旧版单应用配置" : "Paste a legacy single-app profile");
            input.setSingleLine(false);
            input.setMinLines(4);
            ui.dialog(zh ? "导入旧版配置" : "Import legacy profile", "")
                .setView(input)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    try {
                        String raw = input.getText().toString().trim();
                        if (raw.length() > 32_768) throw new IllegalArgumentException("profile too large");
                        var legacy = new JSONObject(raw);
                        var imported = new LinkedHashMap<Field, String>();
                        for (Field field : FIELDS) {
                            if (field.key().equals("allowScreenshots") || !legacy.has(field.key()) || legacy.isNull(field.key()))
                                continue;
                            Object entry = legacy.get(field.key());
                            if (!(entry instanceof String || entry instanceof Number || entry instanceof Boolean))
                                throw new IllegalArgumentException("invalid field: " + field.key());
                            String value = entry.toString();
                            parse(field, value);
                            imported.put(field, value);
                        }
                        if (imported.isEmpty()) throw new IllegalArgumentException("no recognized fields");
                        imported.forEach((field, value) -> setValue.accept(field, value));
                        status.setText(zh ? "已填入旧版配置，请选择目标应用并检查后保存" : "Review imported fields and save for the selected target");
                    } catch (Exception e) {
                        status.setText(zh ? "旧版配置格式无效" : "Invalid legacy profile");
                    }
                }).show();
        }));

        var fields = ui.card(fieldsPage);
        fields.addView(ui.label(zh ? "参数覆盖（留空 = 跟随系统/应用默认）" : "Parameter overrides (blank = system/app default)"));
        for (Field f : FIELDS) {
            fields.addView(ui.label(zh ? f.label() : f.english()));
            fields.addView(ui.summary((zh ? "系统当前值：" : "Current: ") + baselineValue(f, dm, cf)));
            if (f.choice()) {
                List<String> values = new ArrayList<>();
                List<String> labels = new ArrayList<>();
                labels.add(zh ? "默认（不覆盖）" : "Default (no override)");
                if (f.enumChoice()) {
                    for (String option : f.kind().split("\\|")) {
                        values.add(option);
                        labels.add(enumLabel(option, zh));
                    }
                } else {
                    values.addAll(Arrays.asList(f.presets()));
                    labels.addAll(Arrays.asList(f.presets()));
                    values.add("__custom__");
                    labels.add(zh ? "自定义…" : "Custom…");
                }
                var spinner = ui.choices(labels);
                spinners.put(f, spinner);
                optionValues.put(f, values);
                fields.addView(spinner);
                if (!f.enumChoice()) {
                    var custom = ui.search(zh ? "自定义值" : "Custom value");
                    custom.setVisibility(View.GONE);
                    inputs.put(f, custom);
                    fields.addView(custom);
                    final int customPosition = values.indexOf("__custom__") + 1;
                    spinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
                        public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                            custom.setVisibility(position == customPosition ? View.VISIBLE : View.GONE);
                        }
                        public void onNothingSelected(android.widget.AdapterView<?> parent) {}
                    });
                }
            } else {
                var input = ui.search(zh ? "留空=默认" : "Blank = default");
                inputs.put(f, input);
                fields.addView(input);
            }
            fields.addView(ui.secondaryButton(zh ? "恢复默认" : "Reset to default", () -> clearField.accept(f)));
        }

        Runnable load = () -> {
            try {
                JSONObject j = new JSONObject(profiles.profiles().getOrDefault(target.getText().toString().trim(), "{}"));
                for (Field f : FIELDS) setValue.accept(f, j.has(f.key()) ? j.optString(f.key()) : "");
                status.setText(zh ? "已读取配置" : "Profile loaded");
            } catch (Exception e) { status.setText(zh ? "读取失败" : "Read failed"); }
        };
        Runnable refresh = () -> {
            var names = new ArrayList<String>();
            names.add(zh ? "选择已有配置" : "Select saved profile");
            names.addAll(profiles.profiles().keySet());
            var adapter = ui.choices(names).getAdapter();
            picker.setAdapter(adapter);
        };
        refresh.run();
        picker.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            public void onItemSelected(android.widget.AdapterView<?> p, View v, int position, long id) {
                if (position > 0) { target.setText(p.getItemAtPosition(position).toString()); load.run(); }
            }
            public void onNothingSelected(android.widget.AdapterView<?> p) {}
        });
        group.addView(ui.button(zh ? "选择已安装应用" : "Pick installed app", () -> {
            status.setText(zh ? "读取应用列表…" : "Loading installed apps…");
            try {
                worker.submit(() -> {
                    String self = context.getPackageName();
                    var entries = new ArrayList<String[]>();
                    try {
                        for (var info : services.device().apps(false)) {
                            String pkg = info.packageName();
                            if (pkg.equals(self) || pkg.equals("android") || pkg.equals("com.android.systemui")) continue;
                            entries.add(new String[]{info.label(), pkg});
                        }
                    } catch (SecurityException denied) {
                        var pm = context.getPackageManager();
                        for (var info : pm.getInstalledApplications(0)) {
                            if (info.packageName.equals(self) || info.packageName.equals("android") || info.packageName.equals("com.android.systemui")) continue;
                            String label = pm.getApplicationLabel(info).toString();
                            entries.add(new String[]{label, info.packageName});
                        }
                    }
                    entries.sort(Comparator.comparing((String[] a) -> a[0].toLowerCase(Locale.ROOT)).thenComparing(a -> a[1]));
                    String[] labels = new String[entries.size()];
                    for (int i = 0; i < entries.size(); i++) labels[i] = entries.get(i)[0] + " (" + entries.get(i)[1] + ")";
                    status.post(() -> {
                        if (entries.isEmpty()) { status.setText(zh ? "没有可选应用" : "No apps available"); return; }
                        status.setText("");
                        ui.dialog(zh ? "选择目标应用" : "Select target app", "").setMessage(null)
                            .setItems(labels, (d, w) -> { target.setText(entries.get(w)[1]); load.run(); }).show();
                    });
                    return null;
                });
            } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
        }));
        group.addView(ui.button(zh ? "读取目标配置" : "Load target profile", load));

        java.util.function.Supplier<String> buildJson = () -> {
            try {
                JSONObject j = new JSONObject();
                for (Field f : FIELDS) {
                    String s = valueOf.apply(f);
                    if (!s.isEmpty()) j.put(f.key(), parse(f, s));
                }
                if (j.has("locationMode") && (!j.has("latitude") || !j.has("longitude"))) throw new IllegalArgumentException("coordinates");
                return j.toString();
            } catch (Exception invalid) {
                return null;
            }
        };

        var actions = ui.card(page);
        actions.addView(ui.button(zh ? "保存配置" : "Save profile", () -> {
            String process = target.getText().toString().trim();
            String raw = buildJson.get();
            if (raw == null) { status.setText(zh ? "参数不合法，请检查范围及格式" : "Invalid value or format"); return; }
            save(process, raw, status, refresh, zh);
        }));
        actions.addView(ui.button(zh ? "复制当前配置 JSON" : "Copy current profile JSON", () -> {
            String raw = buildJson.get();
            if (raw == null) { status.setText(zh ? "参数不合法，请检查范围及格式" : "Invalid value or format"); return; }
            try { services.device().writeClipboard("YParam", raw); } catch (SecurityException denied) {}
            status.setText(zh ? "已复制当前配置 JSON" : "Profile JSON copied");
        }));
        actions.addView(ui.button(zh ? "重置全部参数（恢复默认）" : "Reset all overrides (restore defaults)", () ->
            ui.dialog(zh ? "重置全部参数" : "Reset all overrides",
                zh ? "将清空当前表单中的所有覆盖项并保存为空配置，确定继续？" : "All override fields will be cleared and saved as an empty profile. Continue?")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    for (Field f : FIELDS) clearField.accept(f);
                    save(target.getText().toString().trim(), "{}", status, () -> { refresh.run(); load.run(); }, zh);
                }).show()));
        actions.addView(ui.button(zh ? "删除此配置" : "Delete this profile", () ->
            ui.dialog(zh ? "删除配置" : "Delete profile", target.getText().toString())
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    for (Field f : FIELDS) clearField.accept(f);
                    save(target.getText().toString().trim(), "{}", status, () -> { refresh.run(); load.run(); }, zh);
                }).show()));

        var appsCard = ui.card(appsPage);
        appsCard.addView(ui.label(zh ? "已安装应用列表" : "Installed applications"));
        appsCard.addView(ui.summary(zh ? "点击应用即可载入其配置；显示已覆盖字段数与配置状态。" : "Tap an app to load its profile; shows override count and configuration state."));
        var appFilter = ui.search(zh ? "搜索应用名称或包名" : "Search app name or package");
        appsCard.addView(appFilter);
        var appPrefs = store.snapshot().values();
        var showSystem = ui.switchControl(zh ? "显示系统应用" : "Show system apps", appPrefs.flag("showSystem", false));
        var configuredOnly = ui.switchControl(zh ? "仅显示已配置应用" : "Configured apps only", appPrefs.flag("configuredOnly", false));
        appsCard.addView(showSystem);
        appsCard.addView(configuredOnly);
        var appStatus = ui.summary("");
        appsCard.addView(appStatus);
        var appList = ui.list();
        appsCard.addView(appList);
        Runnable[] reloadApps = new Runnable[1];
        reloadApps[0] = () -> {
            try {
                String self = context.getPackageName();
                String query = appFilter.getText().toString().trim().toLowerCase(Locale.ROOT);
                var configured = profiles.profiles();
                var rows = new ArrayList<String[]>();
                var deviceApps = new ArrayList<com.yagay.common.services.hosted.YHostedDeviceService.AppInfo>();
                try {
                    deviceApps.addAll(services.device().apps(true));
                } catch (SecurityException denied) {
                    var pm = context.getPackageManager();
                    for (var info : pm.getInstalledApplications(0)) {
                        boolean system = (info.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0;
                        deviceApps.add(new com.yagay.common.services.hosted.YHostedDeviceService.AppInfo(
                            info.packageName, pm.getApplicationLabel(info).toString(), "", 0, system, info.enabled, false));
                    }
                }
                for (var info : deviceApps) {
                    String pkg = info.packageName();
                    if (pkg.equals(self) || pkg.equals("android") || pkg.equals("com.android.systemui")) continue;
                    boolean system = info.system();
                    if (system && !showSystem.isChecked()) continue;
                    String profile = configured.getOrDefault(pkg, "{}");
                    int overrides = new AppConfig().overrideCount();
                    try { overrides = new AppConfig().fromJson(profile).overrideCount(); } catch (Exception ignored) {}
                    boolean hasProfile = !"{}".equals(profile) && !profile.isEmpty();
                    if (configuredOnly.isChecked() && !hasProfile) continue;
                    String label = info.label();
                    if (!query.isEmpty() && !label.toLowerCase(Locale.ROOT).contains(query) && !pkg.toLowerCase(Locale.ROOT).contains(query)) continue;
                    rows.add(new String[]{label + " (" + pkg + ") · " + (hasProfile ? (zh ? "已配置 " : "configured ") + overrides : (zh ? "未配置" : "no profile")), pkg});
                }
                rows.sort(Comparator.comparing((String[] a) -> a[0].toLowerCase(Locale.ROOT)));
                var labels = new ArrayList<String>();
                for (String[] row : rows) labels.add(row[0]);
                ui.setRows(appList, labels);
                appStatus.setText(zh ? "共 " + rows.size() + " 个应用 · 点击载入配置" : rows.size() + " apps · tap to load profile");
                appList.setOnItemClickListener((parent, view, position, id) -> {
                    if (position < 0 || position >= rows.size()) return;
                    target.setText(rows.get(position)[1]);
                    load.run();
                    appStatus.setText(zh ? "已选择 " + rows.get(position)[1] + "，切换到配置页编辑" : "Selected " + rows.get(position)[1] + "; edit on Profile page");
                });
            } catch (Exception error) { appStatus.setText(zh ? "读取应用列表失败" : "Failed to load apps"); }
        };
        Runnable saveAppPrefs = () -> {
            try {
                var snap = store.refresh();
                store.patch(snap.revision(), Map.of("showSystem", showSystem.isChecked(), "configuredOnly", configuredOnly.isChecked()));
            } catch (Exception ignored) {}
        };
        showSystem.setOnCheckedChangeListener((b, c) -> { saveAppPrefs.run(); reloadApps[0].run(); });
        configuredOnly.setOnCheckedChangeListener((b, c) -> { saveAppPrefs.run(); reloadApps[0].run(); });
        appFilter.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) { reloadApps[0].run(); }
            public void afterTextChanged(android.text.Editable s) {}
        });
        appsCard.addView(ui.button(zh ? "刷新应用列表" : "Refresh app list", () -> reloadApps[0].run()));
        appsCard.addView(ui.button(zh ? "复制已选包名" : "Copy selected package", () -> {
            try { services.device().writeClipboard("YParam", target.getText().toString().trim()); } catch (SecurityException denied) {}
            appStatus.setText(zh ? "已复制包名" : "Package copied");
        }));
        reloadApps[0].run();

        var diagCard = ui.card(diagPage);
        diagCard.addView(ui.label(zh ? "目标应用信息诊断" : "Target app diagnostics"));
        var diagText = ui.summary(zh ? "输入或选择包名后点击读取" : "Enter or pick a package, then load");
        diagCard.addView(diagText);
        diagCard.addView(ui.button(zh ? "读取应用信息" : "Load app info", () -> {
            String raw = target.getText().toString().trim();
            String pkg = raw.split(":", 2)[0];
            try {
                var pm = context.getPackageManager();
                var info = pm.getApplicationInfo(pkg, 0);
                var pkgInfo = pm.getPackageInfo(pkg, 0);
                String flags = (info.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0 ? "system" : "user";
                if ((info.flags & android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0) flags += "+updated";
                if ((info.flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) flags += "+debuggable";
                String profile = profiles.profiles().getOrDefault(raw, "{}");
                diagText.setText("package=" + pkg + "\nuid=" + info.uid + " · " + flags
                    + "\ntargetSdk=" + info.targetSdkVersion + " · minSdk=" + (info.minSdkVersion >= 0 ? info.minSdkVersion : "?")
                    + "\nversion=" + (pkgInfo.versionName != null ? pkgInfo.versionName : "?") + " (" + pkgInfo.getLongVersionCode() + ")"
                    + "\nprocess=" + (info.processName != null ? info.processName : pkg)
                    + "\nprofile=" + (profile.length() > 600 ? profile.substring(0, 600) + "…" : profile));
            } catch (Exception e) { diagText.setText(zh ? "未找到该应用" : "App not found"); }
        }));
        diagCard.addView(ui.button(zh ? "探测 YSuite 旧配置（宿主 Root）" : "Probe legacy YSuite config (host Root)", () -> {
            try {
                worker.submit(() -> {
                    var response = HostCapabilityClient.call(services, "yparam", "param.migrate",
                        new org.json.JSONObject().put("action", "probe").put("package", "com.yagay.ysuite"));
                    String text = response.optBoolean("ok")
                        ? response.optString("output", "(empty)")
                        : (zh ? "探测失败：" : "Probe failed: ") + response.optString("status") + " " + response.optString("reason");
                    final String summary = text.substring(0, Math.min(text.length(), 4000));
                    page.post(() -> diagText.setText(summary));
                    return null;
                });
            } catch (RuntimeException busy) { diagText.setText(zh ? "任务繁忙" : "Busy"); }
        }));
        diagCard.addView(ui.button(zh ? "从 YSuite 旧配置迁移目标应用配置" : "Migrate target profile from legacy YSuite config", () -> {
            String raw = target.getText().toString().trim();
            String pkg = raw.split(":", 2)[0];
            if (!pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) {
                status.setText(zh ? "目标包名无效" : "Invalid target package"); return;
            }
            if (!"authorized".equals(services.permissions().root())) {
                status.setText(zh ? "请先在 YPlugs 授权 Root" : "Authorize Root in YPlugs first"); return;
            }
            try {
                worker.submit(() -> {
                    var response = HostCapabilityClient.call(services, "yparam", "param.migrate",
                        new org.json.JSONObject().put("action", "read").put("package", "com.yagay.ysuite").put("target", pkg));
                    if (!response.optBoolean("ok")) {
                        page.post(() -> diagText.setText((zh ? "迁移读取失败：" : "Migration read failed: ") + response.optString("status") + " " + response.optString("reason")));
                        return null;
                    }
                    String escaped = response.optString("output", "").trim();
                    if (escaped.isEmpty()) {
                        page.post(() -> diagText.setText(zh ? "未找到该应用的 YSuite 旧配置" : "No legacy YSuite profile for this app"));
                        return null;
                    }
                    String json = escaped.replace("&quot;", "\"").replace("&apos;", "'")
                        .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
                    final LinkedHashMap<Field, String> imported;
                    try {
                        var legacy = new JSONObject(json);
                        imported = new LinkedHashMap<>();
                        for (Field field : FIELDS) {
                            if (!legacy.has(field.key()) || legacy.isNull(field.key())) continue;
                            Object entry = legacy.get(field.key());
                            if (!(entry instanceof String || entry instanceof Number || entry instanceof Boolean))
                                throw new IllegalArgumentException("invalid field: " + field.key());
                            String value = entry.toString();
                            parse(field, value);
                            imported.put(field, value);
                        }
                        if (imported.isEmpty()) throw new IllegalArgumentException("no recognized fields");
                    } catch (Exception invalid) {
                        page.post(() -> status.setText(zh ? "旧配置格式无效" : "Invalid legacy profile"));
                        return null;
                    }
                    page.post(() -> {
                        imported.forEach((field, value) -> setValue.accept(field, value));
                        save(raw, json, status, refresh, zh);
                        diagText.setText(zh ? "已迁移 " + imported.size() + " 个字段并保存" : "Migrated " + imported.size() + " fields and saved");
                    });
                    return null;
                });
            } catch (RuntimeException busy) { diagText.setText(zh ? "任务繁忙" : "Busy"); }
        }));
        return ui.paged(
                zh ? List.of("配置", "预设", "参数", "应用", "诊断") : List.of("Profile", "Presets", "Parameters", "Apps", "Diagnostics"),
                List.of(ui.scroll(page), ui.scroll(presetsPage), ui.scroll(fieldsPage), ui.scroll(appsPage), ui.scroll(diagPage)));
    }

    private void save(String process, String raw, android.widget.TextView status, Runnable refresh, boolean zh) {
        try {
            worker.submit(() -> {
                try {
                    profiles.save(process, raw);
                    if(services.capabilityGranted("host_events"))services.events().publish("yparam", YHostedTargetContext.REFRESH_TOPIC, "changed");
                    status.post(() -> { refresh.run(); status.setText(zh ? "已保存；请检查作用域或重启目标进程" : "Saved; check scope or restart target process"); });
                } catch (Exception e) { status.post(() -> status.setText(zh ? "保存失败：目标或配置无效 / 超过上限" : "Save failed: invalid target/profile or limit exceeded")); }
                return null;
            });
        } catch (RuntimeException busy) { status.setText(zh ? "任务繁忙" : "Busy"); }
    }
}
