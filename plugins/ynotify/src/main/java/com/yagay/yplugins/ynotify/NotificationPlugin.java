package com.yagay.yplugins.ynotify;

import android.content.Context;
import android.view.View;
import com.yagay.common.YHostedViews;
import com.yagay.common.sdk.YCommon;
import com.yagay.common.sdk.concurrent.YTaskScope;
import com.yagay.common.sdk.config.YConfigStore;
import com.yagay.common.sdk.plugin.YPluginProtocol;
import com.yagay.common.sdk.plugin.hosted.YHostedPlugin;
import com.yagay.common.sdk.plugin.hosted.YHostedPluginAccess;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetSpec;
import com.yagay.common.services.hosted.YHostedServices;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Hosted notification history; no independent Android service, APK or LSPosed entry. */
public final class NotificationPlugin implements YHostedPlugin {
    private final AtomicBoolean active=new AtomicBoolean();
    private final AtomicInteger dropped=new AtomicInteger();
    private YCommon common;
    private YHostedServices services;
    private YConfigStore config;
    private YTaskScope worker;
    private NotificationHistory history;
    private volatile AutoCloseable capture;
    private volatile AutoCloseable pendingExport;
    private Context application;
    private final java.util.concurrent.atomic.AtomicLong captureEpoch=new java.util.concurrent.atomic.AtomicLong();
    private volatile int retention=90;
    @Override public AutoCloseable start(Context application,YCommon common, YHostedPluginAccess access)throws Exception{
        this.application=application;
        this.common=common;
        services=YHostedServices.forPlugin(common, access);
        config=services.config("ynotify",Map.of("capture",false,"allApps",false,"packages","","content",false,"retention",90,
            "ignoredPackages","","redactedPackages","","uiHooks",false,"hideClipboardOverlay",false));
        history=new NotificationHistory(application);
        worker=new YTaskScope("ynotify",1,256);
        active.set(true);
        try{applyCapture();}
        catch(Exception|LinkageError error){active.set(false);worker.close();history.close();throw error;}
        return ()->{active.set(false);stopCapture();worker.close();history.close();};
    }
    private static Set<String> packages(String raw){
        Set<String> list=new TreeSet<>();
        for(String part:raw.split("[,;\\s]+")){
            if(part.isEmpty())continue;
            if(!YPluginProtocol.validPackage(part))throw new IllegalArgumentException("package name");
            list.add(part);
        }
        if(list.size()>512)throw new IllegalArgumentException("package count");
        return list;
    }
    private synchronized void stopCapture()throws Exception{
        captureEpoch.incrementAndGet();
        AutoCloseable old=capture;capture=null;
        if(old!=null)old.close();
    }
    private synchronized void applyCapture()throws Exception{
        stopCapture();
        var v=config.snapshot().values();
        retention=v.integer("retention",90);
        if(!active.get()||!v.flag("capture",false))return;
        var rules = new NotificationAppRules(packages(v.text("ignoredPackages","")),packages(v.text("redactedPackages","")));
        long epoch=captureEpoch.get();
        capture=services.subscribeNotifications(packages(v.text("packages","")),v.flag("allApps",false),v.flag("content",false),entry->{
            if(!active.get()||captureEpoch.get()!=epoch)return;
            var allowed = rules.apply(entry);
            if(allowed == null)return;
            try{worker.submit(()->{
                if(active.get()&&captureEpoch.get()==epoch){
                    try{history.add(allowed,retention);}
                    catch(Exception e){dropped.incrementAndGet();common.log(5,"ynotify.history_write_failed",null);}
                }
                return null;
            });}catch(RuntimeException busy){dropped.incrementAndGet();}
        });
    }
    private void editAppRule(YHostedViews ui, View page, android.widget.TextView status,
                             String pkg, boolean zh, Runnable refresh) {
        if (!YPluginProtocol.validPackage(pkg)) {
            status.setText(zh?"请输入有效的应用包名":"Enter a valid application package");
            return;
        }
        var snapshot = config.snapshot().values();
        var controls = ui.page();
        var ignore = ui.switchControl(zh?"暂停采集此应用":"Pause capture for this app",
            packages(snapshot.text("ignoredPackages","")).contains(pkg));
        var redact = ui.switchControl(zh?"仅保留通知元数据":"Keep metadata only",
            packages(snapshot.text("redactedPackages","")).contains(pkg));
        redact.setEnabled(!ignore.isChecked());
        ignore.setOnCheckedChangeListener((button,checked)->redact.setEnabled(!checked));
        controls.addView(ignore);
        controls.addView(redact);
        ui.dialog(pkg,"").setView(controls)
            .setNegativeButton(android.R.string.cancel,null)
            .setPositiveButton(android.R.string.ok,(dialog,which)->{
                boolean ignored = ignore.isChecked(), metadataOnly = redact.isChecked();
                try {
                    worker.submit(()->{
                        try {
                            if (!active.get()) return null;
                            var old = config.refresh();
                            var ignoredSet = packages(old.values().text("ignoredPackages",""));
                            var redactedSet = packages(old.values().text("redactedPackages",""));
                            if (ignored) ignoredSet.add(pkg); else ignoredSet.remove(pkg);
                            if (metadataOnly) redactedSet.add(pkg); else redactedSet.remove(pkg);
                            String ignoredText = String.join(",",ignoredSet);
                            String redactedText = String.join(",",redactedSet);
                            if (ignoredSet.size()>512 || redactedSet.size()>512 || ignoredText.length()>8192 || redactedText.length()>8192)
                                throw new IllegalArgumentException("app rule limit");
                            if (config.patch(old.revision(),Map.of("ignoredPackages",ignoredText,"redactedPackages",redactedText))
                                == YConfigStore.Result.STALE) throw new IllegalStateException("settings changed");
                            applyCapture();
                            page.post(refresh);
                        } catch (Exception e) {
                            page.post(()->status.setText(zh?"无法保存应用规则":"Could not save app rule"));
                        }
                        return null;
                    });
                } catch (RuntimeException busy) {
                    status.setText(zh?"任务繁忙":"Busy");
                }
            }).show();
    }

    private void importAppRules(YHostedViews ui, View page, android.widget.TextView status,
                                boolean zh, Runnable refresh) {
        var input = ui.search("capture_policy.xml");
        input.setSingleLine(false);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(LegacyNotificationRules.MAX_XML + 1)});
        input.setSaveEnabled(false);
        ui.dialog(zh?"导入旧版采集规则":"Import legacy capture rules",
                zh?"粘贴旧版 capture_policy.xml 的内容。":"Paste the old capture_policy.xml contents.")
            .setView(input).setNegativeButton(android.R.string.cancel,null)
            .setPositiveButton(android.R.string.ok,(dialog,button)->{
                final NotificationAppRules incoming;
                try {
                    incoming = LegacyNotificationRules.parse(input.getText().toString());
                } catch (Exception bad) {
                    status.setText(zh?"旧版采集规则格式无效":"Invalid legacy capture rules");
                    return;
                }
                String summary = (zh?"暂停采集：":"Paused: ") + incoming.ignored().size()
                    + "\n" + (zh?"仅保留元数据：":"Metadata only: ") + incoming.metadataOnly().size()
                    + "\n" + (zh?"导入规则将合并到当前规则。":"Imported rules will be merged with current rules.");
                ui.dialog(zh?"确认导入":"Confirm import",summary)
                    .setNegativeButton(android.R.string.cancel,null)
                    .setPositiveButton(android.R.string.ok,(confirm,which)->{
                        try {
                            worker.submit(()->{
                                try {
                                    if (!active.get()) return null;
                                    var old = config.refresh();
                                    var ignored = packages(old.values().text("ignoredPackages",""));
                                    var redacted = packages(old.values().text("redactedPackages",""));
                                    ignored.addAll(incoming.ignored());
                                    redacted.addAll(incoming.metadataOnly());
                                    String ignoredText = String.join(",",ignored);
                                    String redactedText = String.join(",",redacted);
                                    if (ignored.size()>512 || redacted.size()>512 ||
                                        ignoredText.length()>8192 || redactedText.length()>8192)
                                        throw new IllegalArgumentException("app rule limit");
                                    if (config.patch(old.revision(),Map.of("ignoredPackages",ignoredText,"redactedPackages",redactedText))
                                        == YConfigStore.Result.STALE) throw new IllegalStateException("settings changed");
                                    applyCapture();
                                    page.post(refresh);
                                } catch (Exception error) {
                                    page.post(()->status.setText(zh?"无法导入应用规则":"Could not import app rules"));
                                }
                                return null;
                            });
                        } catch (RuntimeException busy) {
                            status.setText(zh?"任务繁忙":"Busy");
                        }
                    }).show();
            }).show();
    }

    private static String preview(String text){return text.length()>180?text.substring(0,180)+"…":text;}

    private void updateAppRule(View page, android.widget.TextView status, String pkg, String mode, boolean zh, Runnable onDone) {
        if (!YPluginProtocol.validPackage(pkg)) {
            status.setText(zh ? "请输入有效的应用包名" : "Enter a valid application package");
            return;
        }
        try {
            worker.submit(() -> {
                try {
                    if (!active.get()) return null;
                    var old = config.refresh();
                    var ignored = packages(old.values().text("ignoredPackages", ""));
                    var redacted = packages(old.values().text("redactedPackages", ""));
                    if ("ignore".equals(mode)) { ignored.add(pkg); redacted.remove(pkg); }
                    else if ("redact".equals(mode)) { redacted.add(pkg); ignored.remove(pkg); }
                    else { ignored.remove(pkg); redacted.remove(pkg); }
                    String ignoredText = String.join(",", ignored);
                    String redactedText = String.join(",", redacted);
                    if (ignored.size() > 512 || redacted.size() > 512 || ignoredText.length() > 8192 || redactedText.length() > 8192)
                        throw new IllegalArgumentException("app rule limit");
                    if (config.patch(old.revision(), Map.of("ignoredPackages", ignoredText, "redactedPackages", redactedText)) == YConfigStore.Result.STALE)
                        throw new IllegalStateException("settings changed");
                    applyCapture();
                    page.post(() -> {
                        status.setText("ignore".equals(mode) ? (zh ? "已暂停此应用采集" : "Capture paused for this app")
                                : "redact".equals(mode) ? (zh ? "此应用仅保留元数据" : "Metadata only for this app")
                                : (zh ? "已恢复此应用采集" : "Capture resumed for this app"));
                        if (onDone != null) onDone.run();
                    });
                } catch (Exception error) {
                    page.post(() -> status.setText(zh ? "无法保存应用规则" : "Could not save app rule"));
                }
                return null;
            });
        } catch (RuntimeException busy) {
            status.setText(zh ? "任务繁忙" : "Busy");
        }
    }

    @Override public List<YHostedTargetSpec> targetHooks(){
        var v=config.snapshot().values();
        if(!v.flag("capture",false)||!v.flag("uiHooks",false))return List.of();
        List<YHostedTargetSpec> out=new ArrayList<>();
        Map<String,String> systemServer=new TreeMap<>();
        systemServer.put("enabled","true");systemServer.put("scope","system_server");
        out.add(new YHostedTargetSpec("android","system_server",NotifyTarget.class.getName(),systemServer));
        Map<String,String> systemUi=new TreeMap<>();
        systemUi.put("enabled","true");systemUi.put("scope","systemui");
        systemUi.put("hideClipboardOverlay",Boolean.toString(v.flag("hideClipboardOverlay",false)));
        out.add(new YHostedTargetSpec("com.android.systemui","com.android.systemui",NotifyTarget.class.getName(),systemUi));
        try{
            int added=0;
            for(String pkg:packages(v.text("packages",""))){
                if(added>=16)break;
                Map<String,String> target=new TreeMap<>();
                target.put("enabled","true");target.put("scope","app");
                out.add(new YHostedTargetSpec(pkg,pkg,NotifyTarget.class.getName(),target));
                added++;
            }
        }catch(IllegalArgumentException ignored){}
        return out;
    }

    @Override public View createPage(Context context){
        boolean zh=context.getResources().getConfiguration().getLocales().get(0).getLanguage().equals("zh");
        YHostedViews ui=new YHostedViews(context);
        var page=ui.page();
        var mode=ui.choices(zh?List.of("通知历史","采集设置"):List.of("History","Capture settings"));
        page.addView(mode);
        var status=ui.summary("");page.addView(status);
        var settingsPage=ui.page();var group=ui.card(settingsPage);
        var settingsScroll=ui.scroll(settingsPage);
        var historyControls=ui.card(page);
        var values=config.snapshot().values();
        var enabled=ui.switchControl(zh?"保存通知历史":"Save notification history",values.flag("capture",false));
        var all=ui.switchControl(zh?"捕获所有应用":"Capture all apps",values.flag("allApps",false));
        var content=ui.switchControl(zh?"保存通知正文（本地加密）":"Save notification content (local encryption)",values.flag("content",false));
        var uiHooks=ui.switchControl(zh?"启用目标进程界面事件观测（Toast/弹窗/悬浮通知）":"Observe UI surfaces in target processes (Toast/dialog/heads-up)",values.flag("uiHooks",false));
        var hideClipboard=ui.switchControl(zh?"抑制 SystemUI 剪贴板浮层":"Suppress SystemUI clipboard overlay",values.flag("hideClipboardOverlay",false));
        var targets=ui.search(zh?"指定包名，逗号分隔":"Selected package names, comma separated");
        targets.setText(values.text("packages",""));
        List<Integer> days=List.of(7,30,90,0);
        var retentionPicker=ui.choices(zh?List.of("保留 7 天","保留 30 天","保留 90 天","永久保留"):List.of("Keep 7 days","Keep 30 days","Keep 90 days","Keep indefinitely"));
        retentionPicker.setSelection(Math.max(0,days.indexOf(values.integer("retention",90))));
        group.addView(ui.summary(zh?"通知权限在 YPlugs 状态页统一授权。默认不采集，正文不会写入诊断日志或发送到网络。":"Authorize notification access in YPlugs Status. Capture is off by default; content is never sent to network or diagnostic logs."));
        group.addView(enabled);group.addView(all);group.addView(content);group.addView(uiHooks);group.addView(hideClipboard);group.addView(targets);group.addView(retentionPicker);
        var search=ui.search(zh?"在最近历史中搜索":"Search recent history");
        var appFilter=ui.search(zh?"按包名精确筛选（可空）":"Filter exact package (optional)");
        var kindValues=List.of("all","standard","message","call","alarm","media","progress","system","ongoing","removed");
        var kindPicker=ui.choices(zh?List.of("类型：全部","标准","消息","通话","闹钟","媒体","进度","系统","常驻","已移除"):List.of("Kind: all","Standard","Message","Call","Alarm","Media","Progress","System","Ongoing","Removed"));
        var timeValues=List.of(0L,24L*3600000L,7L*86400000L,30L*86400000L);
        var timePicker=ui.choices(zh?List.of("时间：全部","最近 24 小时","最近 7 天","最近 30 天"):List.of("Time: all","Last 24 hours","Last 7 days","Last 30 days"));
        var eventValues=List.of("","posted","removed","ui");
        var eventPicker=ui.choices(zh?List.of("事件：全部","通知发布","通知移除","界面事件"):List.of("Event: all","Posted","Removed","UI surfaces"));
        var appSummary=ui.summary(zh?"应用统计：暂无":"Apps: none");
        var diagnosticStatus=ui.summary(zh?"诊断信息：尚未刷新":"Diagnostics: not refreshed");
        var list=ui.list();
        var rows=new ArrayList<NotificationHistory.Row>();
        final List<String[]> appRows=new ArrayList<>();
        var historyPage=new AtomicInteger();
        Runnable refresh=()->{
            if(!active.get())return;
            String q=search.getText().toString().trim(),pkg=appFilter.getText().toString().trim();
            String kind=kindValues.get(Math.max(0,kindPicker.getSelectedItemPosition()));
            String eventFilter=eventValues.get(Math.max(0,eventPicker.getSelectedItemPosition()));
            long window=timeValues.get(Math.max(0,timePicker.getSelectedItemPosition()));
            long sinceMs=window<=0L?0L:System.currentTimeMillis()-window;
            int requestedPage=historyPage.get();
            try{worker.submit(()->{
                try{
                    var result=history.latest(q,pkg,requestedPage,sinceMs,eventFilter,kind);
                    var summary=history.appSummary(12);
                    var filtered=result;
                    long total=history.count();
                    long[] range=history.range();
                    var kinds=history.kindCounts();
                    page.post(()->{
                        if(!active.get()||historyPage.get()!=requestedPage)return;
                        rows.clear();rows.addAll(filtered);
                        appRows.clear();appRows.addAll(summary);
                        var format=java.text.DateFormat.getDateTimeInstance();
                        ui.setRows(list,filtered.stream().map(row->row.pkg()+" · "+format.format(new Date(row.time()))+" · "+row.event()+" · "+row.kind()+"\n"+
                            (row.redacted()?(zh?"已隐藏正文":"Content redacted"):preview(row.title()+" "+row.text()))).collect(java.util.stream.Collectors.toList()));
                        var summaryText=new StringBuilder(zh?"应用统计：":"Apps: ");
                        for(String[] item:summary){
                            if(summaryText.length()>(zh?5:6))summaryText.append(" | ");
                            summaryText.append(item[0]).append(" ×").append(item[1]);
                        }
                        if(summary.isEmpty())summaryText.append(zh?"暂无":"none");
                        appSummary.setText(summaryText.toString());
                        var kindsText=new StringBuilder();
                        for(var entry:kinds.entrySet()){
                            if(kindsText.length()>0)kindsText.append(" · ");
                            kindsText.append(entry.getKey()).append(' ').append(entry.getValue());
                        }
                        var v=config.snapshot().values();
                        var diag=new StringBuilder();
                        diag.append(zh?"监听权限：":"Listener: ").append(services.notificationListenerAuthorized()?(zh?"已授权":"authorized"):(zh?"未授权":"not authorized"));
                        diag.append(" · ").append(zh?"历史采集：":"Capture: ").append(v.flag("capture",false)?(zh?"开启":"on"):(zh?"关闭":"off"));
                        diag.append(" · ").append(zh?"正文保存：":"Content: ").append(v.flag("content",false)?(zh?"开启":"on"):(zh?"关闭":"off"));
                        diag.append(" · ").append(zh?"保留天数：":"Retention: ").append(v.integer("retention",90)==0?(zh?"永久":"forever"):v.integer("retention",90)+"d");
                        diag.append("\n").append(zh?"总记录：":"Total rows: ").append(total);
                        if(range[1]>0)diag.append(" · ").append(zh?"最早 ":"oldest ").append(format.format(new Date(range[0])))
                            .append(" · ").append(zh?"最新 ":"latest ").append(format.format(new Date(range[1])));
                        if(kindsText.length()>0)diag.append("\n").append(zh?"类型分布：":"Kinds: ").append(kindsText);
                        diag.append("\n").append(zh?"数据库：":"Database: ").append(history.sizeBytes()/1024).append(" KiB")
                            .append(" · ").append(zh?"全局搜索：":"Global search: ").append(q.isEmpty()&&"all".equals(kind)?(zh?"当前页":"page only"):(zh?"全库（最多 5000 条）":"all rows (max 5000)"))
                            .append(" · ").append(zh?"采集丢弃：":"Capture drops: ").append(dropped.get());
                        diagnosticStatus.setText(diag.toString());
                        status.setText((services.notificationListenerAuthorized()?(zh?"通知权限已授权":"Listener authorized"):(zh?"通知权限未授权":"Listener not authorized"))+
                            " · "+(zh?"页 ":"Page ")+(requestedPage+1)+" · "+filtered.size()+" · "+(zh?"采集丢弃":"Capture drops")+": "+dropped.get());
                    });
                }catch(Exception e){page.post(()->status.setText(zh?"读取历史失败":"History unavailable"));}
                return null;
            });}catch(RuntimeException busy){status.setText(zh?"任务繁忙":"Busy");}
        };
        group.addView(ui.button(zh?"导入旧版应用规则":"Import legacy app rules",()->
            importAppRules(ui,page,status,zh,refresh)));
        var ruleCard=ui.card(settingsPage);
        ruleCard.addView(ui.label(zh?"应用采集规则":"App capture rules"));
        ruleCard.addView(ui.summary(zh?"按包名暂停采集或仅保留元数据（不保存正文）。修改立即生效。":"Pause capture or keep metadata only per package. Changes apply immediately."));
        var rulePkg=ui.search(zh?"应用包名 (com.example.app)":"Application package (com.example.app)");
        ruleCard.addView(rulePkg);
        var ruleStatus=ui.summary("");
        Runnable renderRules=()->{
            var rv=config.snapshot().values();
            String ignoredText=rv.text("ignoredPackages",""), redactedText=rv.text("redactedPackages","");
            ruleStatus.setText((zh?"暂停采集：":"Paused: ")+(ignoredText.isEmpty()?(zh?"无":"none"):ignoredText)
                +"\n"+(zh?"仅保留元数据：":"Metadata only: ")+(redactedText.isEmpty()?(zh?"无":"none"):redactedText));
        };
        renderRules.run();
        ruleCard.addView(ruleStatus);
        ruleCard.addView(ui.button(zh?"暂停采集此应用":"Pause capture for this app",()->
            updateAppRule(page,status,rulePkg.getText().toString().trim(),"ignore",zh,renderRules)));
        ruleCard.addView(ui.button(zh?"仅保留元数据":"Keep metadata only",()->
            updateAppRule(page,status,rulePkg.getText().toString().trim(),"redact",zh,renderRules)));
        ruleCard.addView(ui.button(zh?"恢复采集此应用":"Resume capture for this app",()->
            updateAppRule(page,status,rulePkg.getText().toString().trim(),"allow",zh,renderRules)));
        ruleCard.addView(ui.button(zh?"选择已安装应用":"Pick installed app",()->{
            try{worker.submit(()->{
                var entries=new ArrayList<String[]>();
                try{
                    for(var info:services.device().apps(false)){
                        entries.add(new String[]{info.label(),info.packageName()});
                    }
                }catch(SecurityException denied){
                    var pm=context.getPackageManager();
                    for(var info:pm.getInstalledApplications(0)){
                        entries.add(new String[]{pm.getApplicationLabel(info).toString(),info.packageName});
                    }
                }
                entries.sort(Comparator.comparing((String[] a)->a[0].toLowerCase(Locale.ROOT)).thenComparing(a->a[1]));
                String[] labels=new String[entries.size()];
                for(int i=0;i<entries.size();i++)labels[i]=entries.get(i)[0]+" ("+entries.get(i)[1]+")";
                page.post(()->{
                    if(entries.isEmpty()){status.setText(zh?"无可选应用":"No apps available");return;}
                    ui.dialog(zh?"选择应用":"Select app","").setMessage(null)
                        .setNegativeButton(android.R.string.cancel,null)
                        .setItems(labels,(d,w)->rulePkg.setText(entries.get(w)[1])).show();
                });
                return null;
            });}catch(RuntimeException busy){status.setText(zh?"任务繁忙":"Busy");}
        }));
        group.addView(ui.button(zh?"保存采集设置":"Save capture settings",()->{
            boolean on=enabled.isChecked(),any=all.isChecked(),body=content.isChecked();
            int keep=days.get(retentionPicker.getSelectedItemPosition());
            String names;
            try{
                var selected=packages(targets.getText().toString());
                if(on&&!any&&selected.isEmpty())throw new IllegalArgumentException();
                names=String.join(",",selected);
                if(names.length()>8192)throw new IllegalArgumentException();
            }catch(IllegalArgumentException bad){status.setText(zh?"请选择有效应用包名或明确启用所有应用":"Select valid packages or explicitly enable all apps");return;}
            // Invalidate queued entries from the previous consent scope immediately.
            captureEpoch.incrementAndGet();
            try{worker.submit(()->{
                try{
                    var old=config.refresh();
                    if(config.patch(old.revision(),Map.of("capture",on,"allApps",any,"content",body,"packages",names,"retention",keep,
                        "uiHooks",uiHooks.isChecked(),"hideClipboardOverlay",hideClipboard.isChecked()))==YConfigStore.Result.STALE)
                        throw new IllegalStateException("settings busy");
                    applyCapture();history.prune(keep);
                    if(services.capabilityGranted("host_events"))services.events().publish("ynotify",com.yagay.common.sdk.plugin.hosted.YHostedTargetContext.REFRESH_TOPIC,"changed");
                    page.post(refresh);
                }catch(Exception e){page.post(()->status.setText(zh?"无法保存设置":"Could not save settings"));}
                return null;
            });}catch(RuntimeException busy){status.setText(zh?"任务繁忙":"Busy");}
        }));
        historyControls.addView(search);historyControls.addView(appFilter);
        historyControls.addView(kindPicker);historyControls.addView(timePicker);historyControls.addView(eventPicker);
        historyControls.addView(appSummary);
        historyControls.addView(ui.button(zh?"按应用查看历史":"Browse history by app",()->{
            if(appRows.isEmpty()){status.setText(zh?"暂无应用统计":"No app statistics yet");return;}
            var labels=new ArrayList<String>();
            var format=java.text.DateFormat.getDateTimeInstance();
            for(String[] item:appRows)labels.add(item[0]+" · ×"+item[1]+" · "+format.format(new Date(Long.parseLong(item[2]))));
            ui.dialog(zh?"选择应用查看历史":"Choose app history","").setMessage(null)
                .setNegativeButton(android.R.string.cancel,null)
                .setItems(labels.toArray(new String[0]),(d,w)->{
                    appFilter.setText(appRows.get(w)[0]);
                    historyPage.set(0);
                    refresh.run();
                }).show();
        }));
        historyControls.addView(ui.label(zh?"诊断与采集状态":"Diagnostics & capture status"));
        historyControls.addView(diagnosticStatus);
        historyControls.addView(ui.button(zh?"导出诊断报告 JSON":"Export diagnostics JSON",()->{
            if(!active.get())return;
            if(!services.capabilityGranted("documents")){status.setText(zh?"请在 YPlugs 为 YNotify 授权文件夹访问":"Grant YNotify folder access in YPlugs");return;}
            try{worker.submit(()->{
                try{
                    long total=history.count();long[] range=history.range();
                    var report=new org.json.JSONObject();
                    report.put("generatedAt",System.currentTimeMillis());
                    report.put("listenerAuthorized",services.notificationListenerAuthorized());
                    report.put("dropped",dropped.get());
                    report.put("totalRows",total);
                    report.put("oldest",range[0]);report.put("latest",range[1]);
                    report.put("kinds",new org.json.JSONObject(new TreeMap<>(history.kindCounts())));
                    report.put("config",new org.json.JSONObject(config.snapshot().values().snapshot()));
                    String json=report.toString(2);
                    pendingExport=services.requestTree(selection->{
                        if(selection.tree()==null||!selection.writable()){page.post(()->status.setText(zh?"目录没有写权限":"Folder write access unavailable"));return;}
                        try{worker.submit(()->{
                            try{writeNamedJson(selection.tree(),"YNotify-diagnostics-"+System.currentTimeMillis()+".json",json);
                                page.post(()->status.setText(zh?"诊断报告已导出":"Diagnostics exported"));}
                            catch(Exception error){page.post(()->status.setText(zh?"导出失败":"Export failed"));}
                            return null;});}catch(RuntimeException busy){page.post(()->status.setText(zh?"任务繁忙":"Busy"));}
                    });
                }catch(Exception e){page.post(()->status.setText(zh?"导出失败":"Export failed"));}
                return null;
            });}catch(RuntimeException busy){status.setText(zh?"任务繁忙":"Busy");}
        }));
        historyControls.addView(ui.summary(zh?"每页读取 300 条，搜索当前页；翻页可查看更早记录。":"300 records per page; search this page, or browse older records."));
        historyControls.addView(ui.button(zh?"刷新 / 搜索":"Refresh / search",()->{historyPage.set(0);refresh.run();}));
        historyControls.addView(ui.button(zh?"上一页":"Previous page",()->{historyPage.updateAndGet(i->Math.max(0,i-1));refresh.run();}));
        historyControls.addView(ui.button(zh?"下一页":"Next page",()->{historyPage.updateAndGet(i->Math.min(100000,i+1));refresh.run();}));
        historyControls.addView(ui.button(zh?"修复 / 压缩历史数据库":"Repair / compact history database",()->{
            try{worker.submit(()->{String result=history.repair();page.post(()->{diagnosticStatus.setText(result);status.setText(zh?"数据库修复完成":"Database repair complete");refresh.run();});return null;});}
            catch(RuntimeException busy){status.setText(zh?"任务繁忙":"Busy");}
        }));
        historyControls.addView(ui.button(zh?"清空历史":"Clear history",()->ui.dialog(zh?"清空通知历史":"Clear notification history",zh?"此操作不可撤销。":"This cannot be undone.")
            .setPositiveButton(android.R.string.ok,(d,w)->{
                try{worker.submit(()->{history.clear();historyPage.set(0);page.post(refresh);return null;});}catch(RuntimeException ignored){}
            }).show()));
        historyControls.addView(ui.button(zh?"导出历史 JSON":"Export history JSON",()->{
            if(!active.get())return;
            if(!services.capabilityGranted("documents")){status.setText(zh?"请在 YPlugs 为 YNotify 授权文件夹访问":"Grant YNotify folder access in YPlugs");return;}
            status.setText(zh?"准备导出…":"Preparing export…");
            try{worker.submit(()->{
                try{
                    var exported=history.exportRows(5000);
                    var array=new org.json.JSONArray();
                    for(var row:exported){
                        var item=new org.json.JSONObject();
                        item.put("package",row.pkg());item.put("time",row.time());item.put("event",row.event());
                        item.put("category",row.category());item.put("kind",row.kind());item.put("redacted",row.redacted());
                        if(!row.redacted()){item.put("title",row.title());item.put("text",row.text());}
                        array.put(item);
                    }
                    String json=array.toString(2);
                    pendingExport=services.requestTree(selection->{
                        if(selection.tree()==null||!selection.writable()){page.post(()->status.setText(zh?"目录没有写权限":"Folder write access unavailable"));return;}
                        try{
                            worker.submit(()->{
                                try{
                                    writeJson(selection.tree(),json);
                                    page.post(()->status.setText(zh?"历史已导出":"History exported"));
                                }catch(Exception error){page.post(()->status.setText(zh?"导出失败":"Export failed"));}
                                return null;
                            });
                        }catch(RuntimeException busy){page.post(()->status.setText(zh?"任务繁忙":"Busy"));}
                    });
                }catch(Exception e){page.post(()->status.setText(zh?"导出失败":"Export failed"));}
                return null;
            });}catch(RuntimeException busy){status.setText(zh?"任务繁忙":"Busy");}
        }));
        ui.body(page,list);ui.body(page,settingsScroll);
        settingsScroll.setVisibility(View.GONE);
        mode.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener(){
            public void onNothingSelected(android.widget.AdapterView<?> parent){}
            public void onItemSelected(android.widget.AdapterView<?> parent,View view,int pos,long id){
                boolean settingsPage=pos==1;
                settingsScroll.setVisibility(settingsPage?View.VISIBLE:View.GONE);
                historyControls.setVisibility(settingsPage?View.GONE:View.VISIBLE);
                list.setVisibility(settingsPage?View.GONE:View.VISIBLE);
                if(!settingsPage)refresh.run();
            }
        });
        list.setOnItemClickListener((parent,v,pos,id)->{
            if(pos<0||pos>=rows.size())return;
            var row=rows.get(pos);
            var format=java.text.DateFormat.getDateTimeInstance();
            var detail=new StringBuilder();
            detail.append(zh?"时间：":"Time: ").append(format.format(new Date(row.time()))).append('\n');
            detail.append(zh?"应用：":"Package: ").append(row.pkg()).append('\n');
            detail.append(zh?"事件：":"Event: ").append(row.event()).append(" / ").append(row.category()).append(" / ").append(row.kind()).append('\n');
            detail.append(zh?"发布：":"Posted: ").append(format.format(new Date(row.postedAt()))).append(" · ").append(zh?"常驻：":"Ongoing: ").append(row.ongoing()?"yes":"no").append('\n');
            if(!row.channel().isEmpty())detail.append(zh?"渠道：":"Channel: ").append(row.channel()).append('\n');
            if(!row.keyDigest().isEmpty())detail.append("Key: ").append(row.keyDigest().substring(0,Math.min(16,row.keyDigest().length()))).append("…\n");
            if(row.redacted())detail.append(zh?"正文：已隐藏（仅元数据）":"Content: redacted (metadata only)").append('\n');
            else detail.append('\n').append(row.title()).append('\n').append(row.text());
            ui.dialog(row.pkg(),detail.toString())
                .setPositiveButton(android.R.string.ok,null)
                .setNeutralButton(zh?"应用采集规则":"App capture rule",(dialog,which)->
                    editAppRule(ui,page,status,row.pkg(),zh,refresh))
                .setNegativeButton(zh?"复制全文":"Copy all",(dialog,which)->{
                    try{services.device().writeClipboard("YNotify",row.title()+"\n"+row.text());}catch(SecurityException denied){}
                    status.setText(zh?"已复制通知内容":"Notification copied");
                }).show();
        });
        list.setOnItemLongClickListener((parent,v,pos,id)->{
            if(pos<0||pos>=rows.size())return false;
            var row=rows.get(pos);
            String[] actions=zh?new String[]{"仅看此应用","删除此记录","暂停此应用采集","仅保留此应用元数据"}:new String[]{"Only this app","Delete record","Pause this app","Metadata only for this app"};
            ui.dialog(row.pkg(),"").setMessage(null).setNegativeButton(android.R.string.cancel,null)
                .setItems(actions,(dialog,which)->{
                    switch(which){
                        case 0 -> { appFilter.setText(row.pkg()); historyPage.set(0); refresh.run(); }
                        case 1 -> { try{worker.submit(()->{history.deleteRow(row.id());page.post(()->{status.setText(zh?"记录已删除":"Record deleted");refresh.run();});return null;});}catch(RuntimeException busy){status.setText(zh?"任务繁忙":"Busy");} }
                        case 2 -> updateAppRule(page,status,row.pkg(),"ignore",zh,null);
                        case 3 -> updateAppRule(page,status,row.pkg(),"redact",zh,null);
                    }
                }).show();
            return true;
        });
        page.post(refresh);
        return page;
    }
    private void writeJson(android.net.Uri tree,String json)throws Exception{
        writeNamedJson(tree,"YNotify-"+System.currentTimeMillis()+".json",json);
    }
    private void writeNamedJson(android.net.Uri tree,String name,String json)throws Exception{
        var root=services.openTree(application,tree).root();
        var resolver=application.getContentResolver();
        if(resolver.getPersistedUriPermissions().stream().noneMatch(grant->tree.equals(grant.getUri())&&grant.isWritePermission()))
            throw new java.io.IOException("write grant unavailable");
        var document=android.provider.DocumentsContract.createDocument(resolver,root,"application/json",name);
        if(document==null)throw new java.io.IOException("document unavailable");
        try(var out=resolver.openOutputStream(document,"w")){
            if(out==null)throw new java.io.IOException("stream unavailable");
            out.write(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }
}
