package com.yagay.yplugins.ydiag;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Switch;
import com.yagay.common.YHostedViews;
import com.yagay.common.sdk.YCommon;
import com.yagay.common.sdk.config.YConfigStore;
import com.yagay.common.sdk.diagnostic.YAppProcessDiagnostics;
import java.util.Map;
import java.util.ArrayList;
import com.yagay.common.services.hosted.YHostedServices;
import com.yagay.common.sdk.concurrent.YTaskScope;
import com.yagay.common.sdk.plugin.hosted.YHostedPlugin;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetSpec;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedPluginResources;
import com.yagay.yplugins.ydiag.resources.R;
import com.yagay.common.sdk.plugin.YPluginProtocol;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.concurrent.atomic.AtomicBoolean;

/** New hosted diagnostic surface. Uses Common's actual snapshots and bounded process logs.
 * Deep target tracking and Perfetto still require migration; see migration.json. */
public final class DiagnosticPlugin implements YHostedPlugin {
    private final AtomicBoolean active=new AtomicBoolean();
    private YCommon common;
    private YTaskScope tasks;
    private YHostedServices services;
    private YConfigStore settings;
    private Context application;
    private YHostedPluginResources pluginResources;
    @Override public void bindResources(YHostedPluginResources resources){pluginResources=resources;}
    @Override public AutoCloseable start(Context application,YCommon sdk)throws Exception{
        common=sdk;
        this.application=application;
        services=sdk.services().require(YHostedServices.class);
        settings=services.config("ydiag",Map.of("previousProcesses",false,"targets","","lifecycle",true,"intent",false,"webview",false));
        tasks=new YTaskScope("ydiag-hosted",1,2);
        active.set(true);
        common.log(4,"ydiag.hosted.start",null);
        return ()->{active.set(false);tasks.close();};
    }
    private static List<String> parseTargets(String raw){
        var out=new LinkedHashSet<String>();
        for(String token:raw.split("[,;\\s]+")){
            if(token.isEmpty())continue;
            String pkg=token.split(":",2)[0];
            if(!YPluginProtocol.validPackage(pkg)||!token.matches("[A-Za-z0-9_.$:]+")||token.length()>255)
                throw new IllegalArgumentException("invalid target package/process");
            out.add(token);
            if(out.size()>32)throw new IllegalArgumentException("target count");
        }
        return List.copyOf(out);
    }
    @Override public List<YHostedTargetSpec> targetHooks(){
        var values=settings.snapshot().values();
        var config=Map.of("lifecycle",Boolean.toString(values.flag("lifecycle",true)),
            "intent",Boolean.toString(values.flag("intent",false)),"webview",Boolean.toString(values.flag("webview",false)));
        var out=new ArrayList<YHostedTargetSpec>();
        for(String process:parseTargets(values.text("targets",""))){
            String pkg=process.split(":",2)[0];
            if(!pkg.equals(application.getPackageName()))
                out.add(new YHostedTargetSpec(pkg,process,DiagnosticTarget.class.getName(),config));
        }
        return out;
    }
    @Override public View createPage(Context context){
        boolean zh=context.getResources().getConfiguration().getLocales().get(0).getLanguage().equals("zh");
        YHostedViews ui=new YHostedViews(context);
        var resources=pluginResources.resources(context);
        LinearLayout column=ui.page();
        TextView refresh=ui.button(zh?"刷新诊断":"Refresh diagnostics",()->{});
        TextView status=ui.label("");
        Switch previous=ui.switchControl(zh?"包括历史进程日志":"Include previous process logs",
            settings.snapshot().values().flag("previousProcesses",false));
        LinearLayout targetCard=ui.card(column);
        targetCard.addView(ui.label(resources.getString(R.string.target_title)));
        targetCard.addView(ui.summary(resources.getString(R.string.target_help)));
        var values=settings.snapshot().values();
        var targets=ui.search(resources.getString(R.string.target_hint));
        targets.setText(values.text("targets",""));
        var lifecycle=ui.switchControl(zh?"Activity 生命周期":"Activity lifecycle",values.flag("lifecycle",true));
        var intent=ui.switchControl(zh?"Intent 调用":"Intent calls",values.flag("intent",false));
        var webview=ui.switchControl(zh?"WebView 载入":"WebView loads",values.flag("webview",false));
        targetCard.addView(targets);targetCard.addView(lifecycle);targetCard.addView(intent);targetCard.addView(webview);
        var saved=ui.summary("");
        targetCard.addView(ui.button(resources.getString(R.string.target_save),()->{
            String raw=targets.getText().toString();
            final String normalized;
            try{
                normalized=String.join(",",parseTargets(raw));
                if(normalized.length()>8192)throw new IllegalArgumentException();
            }catch(IllegalArgumentException e){saved.setText(zh?"包名或进程无效":"Invalid package or process");return;}
            var changes=Map.of("targets",normalized,"lifecycle",lifecycle.isChecked(),"intent",intent.isChecked(),"webview",webview.isChecked());
            try{tasks.submit(()->{
                try{
                    var current=settings.refresh();
                    if(settings.patch(current.revision(),changes)==YConfigStore.Result.STALE)throw new IllegalStateException("settings busy");
                    services.events().publish("ydiag",YHostedTargetContext.REFRESH_TOPIC,"changed");
                    saved.post(()->saved.setText(zh?"设置已保存；作用域和运行状态请在管理器检查":"Saved; check scope and runtime status in the manager"));
                }catch(Exception e){saved.post(()->saved.setText(zh?"保存失败":"Save failed"));}
                return null;
            });}catch(RuntimeException e){saved.setText(zh?"任务不可用":"Task unavailable");}
        }));
        targetCard.addView(saved);
        LinearLayout card=ui.card(column);
        card.addView(previous);
        card.addView(refresh);
        column.addView(status);
        Runnable read=()->{
            if(!active.get())return;
            refresh.setEnabled(false);
            previous.setEnabled(false);
            boolean includePrevious=previous.isChecked();
            try {
                tasks.submit(()->{
                    try {
                        StringBuilder report=new StringBuilder(common.diagnostics().toString()).append('\n');
                        report.append("Host permission state: ").append(services.permissions()).append('\n');
                        report.append("Host event count: ").append(services.events().since(0).events().size()).append('\n');
                        var snapshot=settings.refresh();
                        if(settings.patch(snapshot.revision(),Map.of("previousProcesses",includePrevious))==YConfigStore.Result.STALE)
                            throw new IllegalStateException("settings busy");
                        var tails=new ArrayList<>(common.collectLogTails().values());
                        if(includePrevious) {
                            var history=YAppProcessDiagnostics.collect(application.getFilesDir().toPath());
                            report.append("Process logs: ").append(history.processes()).append(", truncated: ").append(history.truncated()).append('\n');
                            tails.addAll(history.tails().values());
                        }
                        report.append("Issue categories: ").append(IssueSummary.summarize(tails)).append('\n');
                        for(String log:tails){
                            if(report.length()>=48000)break;
                            report.append('\n').append(log,0,Math.min(log.length(),48000-report.length()));
                        }
                        String result=report.toString();
                        column.post(()->{if(active.get()){status.setText(result);refresh.setEnabled(true);previous.setEnabled(true);}});
                    }catch(Exception e){
                        column.post(()->{if(active.get()){status.setText(zh?"读取失败":"Collection failed");refresh.setEnabled(true);previous.setEnabled(true);}});
                    }
                    return null;
                });
            }catch(RuntimeException e){status.setText(zh?"任务不可用":"Task unavailable");refresh.setEnabled(true);previous.setEnabled(true);}
        };
        refresh.setOnClickListener(v->read.run());
        previous.setOnCheckedChangeListener((button,checked)->read.run());
        column.post(read);
        return ui.scroll(column);
    }
}
