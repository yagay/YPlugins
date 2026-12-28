package com.yagay.yplugins.yparam;

import android.content.Context;
import android.view.View;
import android.widget.EditText;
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
    private YHostedServices services;
    private YTaskScope worker;
    @Override public AutoCloseable start(Context app,YCommon common, YHostedPluginAccess access)throws Exception{
        services=YHostedServices.forPlugin(common, access);
        profiles=new YHostedTargetProfiles(services.config("yparam",YHostedTargetProfiles.schema()),EnvironmentTarget.class.getName(),app.getPackageName());
        worker=new YTaskScope("yparam",1,16);
        return ()->worker.close();
    }
    @Override public List<YHostedTargetSpec> targetHooks(){return profiles.targets();}

    private record Field(String key,String label,String english,String kind,double min,double max){}
    private static final List<Field> FIELDS=List.of(
        new Field("densityDpi","显示密度 DPI","Density DPI","int",72,2000),
        new Field("widthPixels","屏幕宽度 px","Width px","int",100,16000),
        new Field("heightPixels","屏幕高度 px","Height px","int",100,16000),
        new Field("smallestWidthDp","最小宽度 dp","Smallest width dp","int",100,16000),
        new Field("screenWidthDp","逻辑宽度 dp","Width dp","int",100,16000),
        new Field("screenHeightDp","逻辑高度 dp","Height dp","int",100,16000),
        new Field("fontScale","字体缩放","Font scale","number",0.5,5),
        new Field("xdpi","水平 DPI","Horizontal DPI","number",20,2000),
        new Field("ydpi","垂直 DPI","Vertical DPI","number",20,2000),
        new Field("refreshRate","刷新率 Hz","Refresh rate Hz","number",1,500),
        new Field("localeTag","语言（zh-CN / en-GB）","Locale (zh-CN / en-GB)","locale",0,0),
        new Field("timeZoneId","时区（Europe/London）","Time zone (Europe/London)","zone",0,0),
        new Field("nightMode","主题 light / dark","Theme light / dark","light|dark",0,0),
        new Field("orientation","方向 portrait / landscape / sensor / locked","Orientation portrait / landscape / sensor / locked","portrait|landscape|sensor|locked",0,0),
        new Field("userAgent","WebView User-Agent","WebView User-Agent","text",0,512),
        new Field("allowScreenshots","允许截图 true / false","Allow screenshots true / false","true|false",0,0),
        new Field("keepScreenOn","常亮 true / false","Keep screen on true / false","true|false",0,0),
        new Field("locationMode","测试定位 fixed / random","Test location fixed / random","fixed|random",0,0),
        new Field("latitude","纬度","Latitude","number",-90,90),
        new Field("longitude","经度","Longitude","number",-180,180),
        new Field("altitude","海拔 m","Altitude m","number",-12000,100000),
        new Field("accuracy","精度 m","Accuracy m","number",0,100000),
        new Field("speed","速度 m/s","Speed m/s","number",0,10000),
        new Field("bearing","方向角","Bearing","number",0,359.999),
        new Field("randomRadiusMeters","随机半径 m","Random radius m","number",0,100000),
        new Field("locationUpdateIntervalMs","随机间隔 ms","Random interval ms","int",1000,86400000)
    );
    private static Object parse(Field f,String s){
        if(f.kind().equals("int")||f.kind().equals("number")){
            double d=Double.parseDouble(s);
            if(!Double.isFinite(d)||d<f.min()||d>f.max())throw new IllegalArgumentException(f.key());
            if(f.kind().equals("int"))return Integer.parseInt(s);
            return d;
        }
        if(f.kind().equals("locale")){if(new Locale.Builder().setLanguageTag(s).build().getLanguage().isBlank())throw new IllegalArgumentException(f.key());return s;}
        if(f.kind().equals("zone")){java.time.ZoneId.of(s);return s;}
        if(f.kind().equals("text")){if(s.length()>f.max()||s.chars().anyMatch(Character::isISOControl))throw new IllegalArgumentException(f.key());return s;}
        if(!Arrays.asList(f.kind().split("\\|")).contains(s))throw new IllegalArgumentException(f.key());
        return f.kind().equals("true|false")?Boolean.valueOf(s):s;
    }
    @Override public View createPage(Context context){
        boolean zh=context.getResources().getConfiguration().getLocales().get(0).getLanguage().equals("zh");
        var ui=new YHostedViews(context);
        var page=ui.page();
        var group=ui.card(page);
        group.addView(ui.label(zh?"应用参数配置":"Application environment profiles"));
        group.addView(ui.summary(zh?"每个包名或具体进程独立配置。留空保留系统原值。新作用域需在 YPlugs 授权并重启目标进程。定位仅修改已有位置对象的返回值，不授予定位权限。":"Each package or exact process has a separate profile. Blank preserves the original value. New scope requires authorization and process restart. Location testing changes existing location getters, not permissions."));
        var target=ui.search(zh?"目标包名或包名:进程":"Package or package:process");group.addView(target);
        var picker=ui.choices(List.of(zh?"选择已有配置":"Select saved profile"));group.addView(picker);
        var status=ui.summary("");group.addView(status);
        var baseline=ui.card(page);
        baseline.addView(ui.label(zh?"当前设备基准值":"Current device baseline"));
        var dm=context.getResources().getDisplayMetrics();
        var cf=context.getResources().getConfiguration();
        baseline.addView(ui.summary(String.format(Locale.US,
            "%dx%d px · %d dpi · SW %ddp (%dx%ddp) · font %.2f · %s · %s",
            dm.widthPixels,dm.heightPixels,dm.densityDpi,
            cf.smallestScreenWidthDp,cf.screenWidthDp,cf.screenHeightDp,cf.fontScale,
            Locale.getDefault().toLanguageTag(),TimeZone.getDefault().getID())));
        var values=new LinkedHashMap<Field,EditText>();
        var presetCard=ui.card(page);
        presetCard.addView(ui.label(zh?"快捷预设（填充后请点击保存）":"Quick presets (review and save)"));
        Runnable applyCompact=()->{
            Map<String,String> p=Map.of("densityDpi","360","fontScale","0.9");
            values.forEach((f,v)->v.setText(p.getOrDefault(f.key(),"")));
            status.setText(zh?"已填充紧凑显示预设":"Compact display preset applied");
        };
        Runnable applyTablet=()->{
            Map<String,String> p=Map.of("smallestWidthDp","600","densityDpi","320");
            values.forEach((f,v)->v.setText(p.getOrDefault(f.key(),"")));
            status.setText(zh?"已填充平板布局预设 (SW 600dp)":"Tablet layout preset applied (SW 600dp)");
        };
        Runnable applyLargeFont=()->{
            Map<String,String> p=Map.of("fontScale","1.25");
            values.forEach((f,v)->v.setText(p.getOrDefault(f.key(),"")));
            status.setText(zh?"已填充大字体预设":"Large font preset applied");
        };
        presetCard.addView(ui.button(zh?"紧凑显示 (360dpi / 0.9x)":"Compact (360dpi / 0.9x)",applyCompact));
        presetCard.addView(ui.button(zh?"平板宽度 (SW 600dp)":"Tablet width (SW 600dp)",applyTablet));
        presetCard.addView(ui.button(zh?"大字体 (1.25x)":"Large font (1.25x)",applyLargeFont));
        Runnable applyBeijing=()->{
            Map<String,String> p=Map.of("locationMode","fixed","latitude","39.9042","longitude","116.4074","timeZoneId","Asia/Shanghai","localeTag","zh-CN");
            values.forEach((f,v)->v.setText(p.getOrDefault(f.key(),v.getText().toString())));
            status.setText(zh?"已填充北京定位与时区预设":"Beijing location & time zone preset applied");
        };
        Runnable applyLondon=()->{
            Map<String,String> p=Map.of("locationMode","fixed","latitude","51.5074","longitude","-0.1278","timeZoneId","Europe/London","localeTag","en-GB");
            values.forEach((f,v)->v.setText(p.getOrDefault(f.key(),v.getText().toString())));
            status.setText(zh?"已填充伦敦定位与时区预设":"London location & time zone preset applied");
        };
        Runnable applyTokyo=()->{
            Map<String,String> p=Map.of("locationMode","fixed","latitude","35.6762","longitude","139.6503","timeZoneId","Asia/Tokyo","localeTag","ja-JP");
            values.forEach((f,v)->v.setText(p.getOrDefault(f.key(),v.getText().toString())));
            status.setText(zh?"已填充东京定位与时区预设":"Tokyo location & time zone preset applied");
        };
        presetCard.addView(ui.button(zh?"北京定位与时区":"Beijing (39.9N, 116.4E / Asia/Shanghai)",applyBeijing));
        presetCard.addView(ui.button(zh?"伦敦定位与时区":"London (51.5N, -0.1E / Europe/London)",applyLondon));
        presetCard.addView(ui.button(zh?"东京定位与时区":"Tokyo (35.7N, 139.7E / Asia/Tokyo)",applyTokyo));
        var fields=ui.card(page);
        for(Field f:FIELDS){fields.addView(ui.label(zh?f.label():f.english()));var input=ui.search(zh?"留空=默认":"Blank = default");values.put(f,input);fields.addView(input);}
        group.addView(ui.button(zh?"\u5bfc\u5165\u65e7\u914d\u7f6e JSON":"Import legacy profile JSON",()->{
            var input=ui.search(zh?"\u7c98\u8d34\u65e7\u7248\u5355\u5e94\u7528\u914d\u7f6e":"Paste a legacy single-app profile");
            input.setSingleLine(false);
            input.setMinLines(4);
            ui.dialog(zh?"\u5bfc\u5165\u65e7\u914d\u7f6e":"Import legacy profile","")
                .setView(input)
                .setPositiveButton(android.R.string.ok,(dialog,which)->{
                    try {
                        String raw=input.getText().toString().trim();
                        if (raw.length()>32_768) throw new IllegalArgumentException("profile too large");
                        var legacy=new JSONObject(raw);
                        var imported=new LinkedHashMap<Field,String>();
                        for (Field field:FIELDS) {
                            if (field.key().equals("allowScreenshots") || !legacy.has(field.key()) || legacy.isNull(field.key()))
                                continue;
                            Object entry=legacy.get(field.key());
                            if (!(entry instanceof String || entry instanceof Number || entry instanceof Boolean))
                                throw new IllegalArgumentException("invalid field: "+field.key());
                            imported.put(field,entry.toString());
                        }
                        if (imported.isEmpty()) throw new IllegalArgumentException("no recognized fields");
                        imported.forEach((field,value)->values.get(field).setText(value));
                        status.setText(zh?"\u5df2\u586b\u5165\u65e7\u914d\u7f6e\uff0c\u8bf7\u9009\u62e9\u76ee\u6807\u5e94\u7528\u5e76\u68c0\u67e5\u540e\u4fdd\u5b58":"Review imported fields and save for the selected target");
                    } catch (Exception e) {
                        status.setText(zh?"\u65e7\u914d\u7f6e\u683c\u5f0f\u65e0\u6548":"Invalid legacy profile");
                    }
                }).show();
        }));
        Runnable load=()->{
            try{
                JSONObject j=new JSONObject(profiles.profiles().getOrDefault(target.getText().toString().trim(),"{}"));
                values.forEach((f,v)->v.setText(j.has(f.key())?j.optString(f.key()):""));
                status.setText(zh?"已读取配置":"Profile loaded");
            }catch(Exception e){status.setText(zh?"读取失败":"Read failed");}
        };
        Runnable refresh=()->{
            var names=new ArrayList<String>();names.add(zh?"选择已有配置":"Select saved profile");names.addAll(profiles.profiles().keySet());
            // Common provides the spinner widget and themed adapter; replace rows through its public API.
            var adapter=ui.choices(names).getAdapter();picker.setAdapter(adapter);
        };
        refresh.run();
        picker.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener(){
            public void onItemSelected(android.widget.AdapterView<?> p,View v,int position,long id){
                if(position>0){target.setText(p.getItemAtPosition(position).toString());load.run();}
            }
            public void onNothingSelected(android.widget.AdapterView<?> p){}
        });
        group.addView(ui.button(zh?"选择已安装应用":"Pick installed app",()->{
            status.setText(zh?"读取应用列表…":"Loading installed apps…");
            try{worker.submit(()->{
                var pm=context.getPackageManager();
                String self=context.getPackageName();
                var entries=new ArrayList<String[]>();
                for(var info:pm.getInstalledApplications(0)){
                    if(info.packageName.equals(self)||info.packageName.equals("android")||info.packageName.equals("com.android.systemui"))continue;
                    String label=pm.getApplicationLabel(info).toString();
                    entries.add(new String[]{label,info.packageName});
                }
                entries.sort(Comparator.comparing((String[] a)->a[0].toLowerCase(Locale.ROOT)).thenComparing(a->a[1]));
                String[] labels=new String[entries.size()];
                for(int i=0;i<entries.size();i++)labels[i]=entries.get(i)[0]+" ("+entries.get(i)[1]+")";
                status.post(()->{
                    if(entries.isEmpty()){status.setText(zh?"没有可选应用":"No apps available");return;}
                    status.setText("");
                    ui.dialog(zh?"选择目标应用":"Select target app","").setMessage(null)
                        .setItems(labels,(d,w)->{target.setText(entries.get(w)[1]);load.run();}).show();
                });
                return null;
            });}catch(RuntimeException busy){status.setText(zh?"任务繁忙":"Busy");}
        }));
        group.addView(ui.button(zh?"读取目标配置":"Load target profile",load));
        var actions=ui.card(page);
        actions.addView(ui.button(zh?"保存配置":"Save profile",()->{
            String process=target.getText().toString().trim();
            String raw;
            try{
                JSONObject j=new JSONObject();
                for(var e:values.entrySet()){String s=e.getValue().getText().toString().trim();if(!s.isEmpty())j.put(e.getKey().key(),parse(e.getKey(),s));}
                if(j.has("locationMode")&&(!j.has("latitude")||!j.has("longitude")))throw new IllegalArgumentException("coordinates");
                raw=j.toString();
            }catch(Exception invalid){status.setText(zh?"参数不合法，请检查范围及格式":"Invalid value or format");return;}
            save(process,raw,status,refresh,zh);
        }));
        actions.addView(ui.button(zh?"删除此配置":"Delete this profile",()->ui.dialog(zh?"删除配置":"Delete profile",target.getText().toString()).setNegativeButton(android.R.string.cancel,null).setPositiveButton(android.R.string.ok,(d,w)->{
            save(target.getText().toString().trim(),"{}",status,()->{refresh.run();load.run();},zh);
        }).show()));
        return ui.scroll(page);
    }
    private void save(String process,String raw,android.widget.TextView status,Runnable refresh,boolean zh){
        try{worker.submit(()->{
            try{profiles.save(process,raw);services.events().publish("yparam",YHostedTargetContext.REFRESH_TOPIC,"changed");
                status.post(()->{refresh.run();status.setText(zh?"已保存；请检查作用域或重启目标进程":"Saved; check scope or restart target process");});
            }catch(Exception e){status.post(()->status.setText(zh?"保存失败：目标或配置无效 / 超过上限":"Save failed: invalid target/profile or limit exceeded"));}
            return null;
        });}catch(RuntimeException busy){status.setText(zh?"任务繁忙":"Busy");}
    }
}
