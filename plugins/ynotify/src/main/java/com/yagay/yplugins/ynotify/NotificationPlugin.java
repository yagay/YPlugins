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
    private final java.util.concurrent.atomic.AtomicLong captureEpoch=new java.util.concurrent.atomic.AtomicLong();
    private volatile int retention=90;
    @Override public AutoCloseable start(Context application,YCommon common, YHostedPluginAccess access)throws Exception{
        this.common=common;
        services=YHostedServices.forPlugin(common, access);
        config=services.config("ynotify",Map.of("capture",false,"allApps",false,"packages","","content",false,"retention",90,
            "ignoredPackages","","redactedPackages",""));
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
        var targets=ui.search(zh?"指定包名，逗号分隔":"Selected package names, comma separated");
        targets.setText(values.text("packages",""));
        List<Integer> days=List.of(7,30,90,0);
        var retentionPicker=ui.choices(zh?List.of("保留 7 天","保留 30 天","保留 90 天","永久保留"):List.of("Keep 7 days","Keep 30 days","Keep 90 days","Keep indefinitely"));
        retentionPicker.setSelection(Math.max(0,days.indexOf(values.integer("retention",90))));
        group.addView(ui.summary(zh?"通知权限在 YPlugs 状态页统一授权。默认不采集，正文不会写入诊断日志或发送到网络。":"Authorize notification access in YPlugs Status. Capture is off by default; content is never sent to network or diagnostic logs."));
        group.addView(enabled);group.addView(all);group.addView(content);group.addView(targets);group.addView(retentionPicker);
        var search=ui.search(zh?"在最近历史中搜索":"Search recent history");
        var appFilter=ui.search(zh?"按包名精确筛选（可空）":"Filter exact package (optional)");
        var list=ui.list();
        var rows=new ArrayList<NotificationHistory.Row>();
        var historyPage=new AtomicInteger();
        Runnable refresh=()->{
            if(!active.get())return;
            String q=search.getText().toString().trim(),pkg=appFilter.getText().toString().trim();
            int requestedPage=historyPage.get();
            try{worker.submit(()->{
                try{
                    var result=history.latest(q,pkg,requestedPage);
                    page.post(()->{
                        if(!active.get()||historyPage.get()!=requestedPage)return;
                        rows.clear();rows.addAll(result);
                        var format=java.text.DateFormat.getDateTimeInstance();
                        ui.setRows(list,result.stream().map(row->row.pkg()+" · "+format.format(new Date(row.time()))+" · "+row.event()+"\n"+
                            (row.redacted()?(zh?"已隐藏正文":"Content redacted"):preview(row.title()+" "+row.text()))).collect(java.util.stream.Collectors.toList()));
                        status.setText((services.notificationListenerAuthorized()?(zh?"通知权限已授权":"Listener authorized"):(zh?"通知权限未授权":"Listener not authorized"))+
                            " · "+(zh?"页 ":"Page ")+(requestedPage+1)+" · "+result.size()+" · "+(zh?"采集丢弃":"Capture drops")+": "+dropped.get());
                    });
                }catch(Exception e){page.post(()->status.setText(zh?"读取历史失败":"History unavailable"));}
                return null;
            });}catch(RuntimeException busy){status.setText(zh?"任务繁忙":"Busy");}
        };
        group.addView(ui.button(zh?"导入旧版应用规则":"Import legacy app rules",()->
            importAppRules(ui,page,status,zh,refresh)));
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
                    if(config.patch(old.revision(),Map.of("capture",on,"allApps",any,"content",body,"packages",names,"retention",keep))==YConfigStore.Result.STALE)
                        throw new IllegalStateException("settings busy");
                    applyCapture();history.prune(keep);
                    page.post(refresh);
                }catch(Exception e){page.post(()->status.setText(zh?"无法保存设置":"Could not save settings"));}
                return null;
            });}catch(RuntimeException busy){status.setText(zh?"任务繁忙":"Busy");}
        }));
        historyControls.addView(search);historyControls.addView(appFilter);
        historyControls.addView(ui.summary(zh?"每页读取 300 条，搜索当前页；翻页可查看更早记录。":"300 records per page; search this page, or browse older records."));
        historyControls.addView(ui.button(zh?"刷新 / 搜索":"Refresh / search",()->{historyPage.set(0);refresh.run();}));
        historyControls.addView(ui.button(zh?"上一页":"Previous page",()->{historyPage.updateAndGet(i->Math.max(0,i-1));refresh.run();}));
        historyControls.addView(ui.button(zh?"下一页":"Next page",()->{historyPage.updateAndGet(i->Math.min(100000,i+1));refresh.run();}));
        historyControls.addView(ui.button(zh?"清空历史":"Clear history",()->ui.dialog(zh?"清空通知历史":"Clear notification history",zh?"此操作不可撤销。":"This cannot be undone.")
            .setPositiveButton(android.R.string.ok,(d,w)->{
                try{worker.submit(()->{history.clear();historyPage.set(0);page.post(refresh);return null;});}catch(RuntimeException ignored){}
            }).show()));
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
            ui.dialog(row.pkg(),new Date(row.time())+"\n"+row.event()+" / "+row.category()+"\n\n"+row.title()+"\n"+row.text())
                .setPositiveButton(android.R.string.ok,null)
                .setNeutralButton(zh?"应用采集规则":"App capture rule",(dialog,which)->
                    editAppRule(ui,page,status,row.pkg(),zh,refresh)).show();
        });
        page.post(refresh);
        return page;
    }
}
