package com.yagay.yplugins.ydiag;

import android.content.Context;
import android.view.View;
import android.widget.*;
import com.yagay.common.sdk.YCommon;
import com.yagay.common.sdk.config.YConfigStore;
import com.yagay.common.sdk.diagnostic.YAppProcessDiagnostics;
import java.util.Map;
import java.util.ArrayList;
import com.yagay.common.services.hosted.YHostedServices;
import com.yagay.common.sdk.concurrent.YTaskScope;
import com.yagay.common.sdk.plugin.hosted.YHostedPlugin;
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
    @Override public AutoCloseable start(Context application,YCommon sdk)throws Exception{
        common=sdk;
        this.application=application;
        services=sdk.services().require(YHostedServices.class);
        settings=services.config("ydiag",Map.of("previousProcesses",false));
        tasks=new YTaskScope("ydiag-hosted",1,2);
        active.set(true);
        common.log(4,"ydiag.hosted.start",null);
        return ()->{active.set(false);tasks.close();};
    }
    @Override public View createPage(Context context){
        boolean zh=context.getResources().getConfiguration().getLocales().get(0).getLanguage().equals("zh");
        LinearLayout column=new LinearLayout(context);column.setOrientation(LinearLayout.VERTICAL);
        Button refresh=new Button(context);refresh.setText(zh?"刷新诊断":"Refresh diagnostics");
        TextView status=new TextView(context);status.setTextSize(14);
        ScrollView scroll=new ScrollView(context);scroll.addView(status);
        Switch previous=new Switch(context);
        previous.setText(zh?"包括历史进程日志":"Include previous process logs");
        previous.setChecked(settings.snapshot().values().flag("previousProcesses",false));
        column.addView(previous);
        column.addView(refresh);
        column.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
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
        return column;
    }
}
