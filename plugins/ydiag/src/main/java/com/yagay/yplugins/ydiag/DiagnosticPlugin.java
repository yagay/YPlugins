package com.yagay.yplugins.ydiag;

import android.content.Context;
import android.net.Uri;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Switch;
import com.yagay.common.YHostedViews;
import com.yagay.common.hosted.YHostedEvidenceItem;
import com.yagay.common.hosted.YHostedEvidenceView;
import com.yagay.common.hosted.YHostedJsonTreeView;
import com.yagay.common.hosted.YHostedLogEntry;
import com.yagay.common.hosted.YHostedLogLevel;
import com.yagay.common.hosted.YHostedLogcatView;
import com.yagay.common.hosted.YHostedTone;
import com.yagay.common.sdk.YCommon;
import com.yagay.common.sdk.config.YConfigStore;
import com.yagay.common.sdk.diagnostic.YAppProcessDiagnostics;
import java.util.Map;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import com.yagay.common.sdk.plugin.hosted.YHostedPluginAccess;
import com.yagay.common.services.hosted.YHostedServices;
import com.yagay.common.sdk.concurrent.YTaskScope;
import com.yagay.common.sdk.plugin.hosted.YHostedPlugin;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetSpec;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedPluginResources;
import com.yagay.yplugins.ydiag.resources.R;
import com.yagay.common.sdk.plugin.YPluginProtocol;
import org.json.JSONObject;

/** Hosted diagnostic surface: Common snapshots, target events, bounded root logcat and AI-readable export. */
public final class DiagnosticPlugin implements YHostedPlugin {
    private final AtomicBoolean active=new AtomicBoolean();
    private YCommon common;
    private YTaskScope tasks;
    private YHostedServices services;
    private YConfigStore settings;
    private Context application;
    private YHostedPluginResources pluginResources;
    private AutoCloseable pendingExport;
    private List<IssueDetector.Issue> issues=new ArrayList<>();
    private List<String> timeline=new ArrayList<>();
    private List<String> rawLog=new ArrayList<>();
    private List<Long> marks=new ArrayList<>();
    private java.util.Map<String,String> evidence=new java.util.LinkedHashMap<>();
    private String processSnapshot="";
    private String hostReport="";
    private long sessionStart=0;

    private static Map<String,Object> defaultSettings(){
        var defaults=new java.util.HashMap<String,Object>();
        defaults.put("previousProcesses",false);defaults.put("targets","");
        defaults.put("lifecycle",true);defaults.put("intent",false);defaults.put("webview",false);
        defaults.put("network",false);defaults.put("file_io",false);defaults.put("method_trace",false);
        defaults.put("stack_trace",false);defaults.put("hook_health",false);
        defaults.put("logcat",true);defaults.put("crash",true);defaults.put("events",false);defaults.put("marks","");
        defaults.put("process",true);defaults.put("exit_info",true);defaults.put("anr",true);
        defaults.put("tombstone",true);defaults.put("memory",false);defaults.put("selinux",false);
        defaults.put("kernel",false);defaults.put("lsposed_status",true);
        defaults.put("binder",false);defaults.put("perfetto",false);defaults.put("root_module",false);
        defaults.put("lsposed_log",false);defaults.put("native",false);defaults.put("deepActivationMode","auto");
        return defaults;
    }
    @Override public void bindResources(YHostedPluginResources resources){pluginResources=resources;}
    @Override public AutoCloseable start(Context application,YCommon sdk, YHostedPluginAccess access)throws Exception{
        common=sdk;
        this.application=application;
        services=YHostedServices.forPlugin(sdk, access);
        settings=services.config("ydiag",defaultSettings());
        tasks=new YTaskScope("ydiag-hosted",1,2);
        marks=parseMarks(settings.snapshot().values().text("marks",""));
        active.set(true);
        common.log(4,"ydiag.hosted.start",null);
        return ()->{active.set(false);cancelExport();tasks.close();};
    }
    private static List<Long> parseMarks(String raw){
        var out=new ArrayList<Long>();
        for(String token:raw.split(",")){
            if(token.isBlank())continue;
            try{ long value=Long.parseLong(token.trim()); if(value>0)out.add(value); }catch(NumberFormatException ignored){}
            if(out.size()>=64)break;
        }
        return out;
    }
    private synchronized void cancelExport(){
        AutoCloseable request=pendingExport;
        pendingExport=null;
        if(request!=null)try{request.close();}catch(Exception ignored){}
    }

    private void writeDocument(Uri tree,String mime,String name,byte[] data) throws java.io.IOException {
        if(!active.get())throw new java.io.InterruptedIOException("Diagnostic plugin stopped");
        var root=services.openTree(application,tree).root();
        var resolver=application.getContentResolver();
        if(resolver.getPersistedUriPermissions().stream().noneMatch(grant->tree.equals(grant.getUri())&&grant.isWritePermission()))
            throw new java.io.IOException("Directory write grant unavailable");
        var document=android.provider.DocumentsContract.createDocument(resolver,root,mime,name);
        if(document==null)throw new java.io.IOException("Could not create diagnostic report");
        boolean complete=false;
        try {
            try(var output=resolver.openOutputStream(document,"w")){
                if(output==null)throw new java.io.IOException("Could not open diagnostic report");
                if(!active.get())throw new java.io.InterruptedIOException("Diagnostic plugin stopped");
                output.write(data);
            }
            complete=true;
        } finally {
            if(!complete)try{
                android.provider.DocumentsContract.deleteDocument(resolver,document);
            }catch(Exception ignored){ common.log(5,"ydiag.export_cleanup_failed",null); }
        }
    }
    private void writeReport(Uri tree,String report) throws java.io.IOException {
        writeDocument(tree,"text/plain","YDiag-"+System.currentTimeMillis()+".txt",
            report.getBytes(java.nio.charset.StandardCharsets.UTF_8));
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
            "intent",Boolean.toString(values.flag("intent",false)),"webview",Boolean.toString(values.flag("webview",false)),
            "network",Boolean.toString(values.flag("network",false)),"file_io",Boolean.toString(values.flag("file_io",false)),
            "method_trace",Boolean.toString(values.flag("method_trace",false)),
            "stack_trace",Boolean.toString(values.flag("stack_trace",false)),
            "hook_health",Boolean.toString(values.flag("hook_health",false)),
            "deep_activation",values.text("deepActivationMode","auto"));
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
        LinearLayout analysisPage=ui.page();
        LinearLayout reportPage=ui.page();
        LinearLayout hostPage=ui.page();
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
        var saved=ui.summary("");
        var lifecycle=ui.switchControl(zh?"Activity 生命周期（推荐）":"Activity lifecycle (recommended)",values.flag("lifecycle",true));
        var intent=ui.switchControl(zh?"Intent 调用":"Intent calls",values.flag("intent",false));
        var webview=ui.switchControl(zh?"WebView 载入":"WebView loads",values.flag("webview",false));
        var network=ui.switchControl(zh?"网络 URL 连接":"Network URL connections",values.flag("network",false));
        var fileIo=ui.switchControl(zh?"文件读写":"File I/O",values.flag("file_io",false));
        var methodTrace=ui.switchControl(zh?"全量方法追踪（含以上全部事件）":"Full method trace (all events above)",values.flag("method_trace",false));
        var stackTrace=ui.switchControl(zh?"堆栈采样（仅事件码）":"Stack sampling (event code only)",values.flag("stack_trace",false));
        var hookHealth=ui.switchControl(zh?"Hook 健康计数（推荐）":"Hook health counters (recommended)",values.flag("hook_health",false));
        var deepModes=List.of("auto","manual","root_only");
        var deepPicker=ui.choices(zh?List.of("深层 Hook 激活：自动","深层 Hook 激活：手动","深层 Hook 激活：仅 Root"):List.of("Deep hook activation: auto","Deep hook activation: manual","Deep hook activation: root only"));
        deepPicker.setSelection(Math.max(0,deepModes.indexOf(values.text("deepActivationMode","auto"))));
        targetCard.addView(ui.label(zh?"深层 Hook 激活模式":"Deep hook activation mode"));
        targetCard.addView(deepPicker);
        targetCard.addView(ui.summary(zh?"目标进程只上报短事件码，不传输 URL、文件路径、堆栈或用户内容。":"Target processes emit short event codes only; URLs, paths, stack frames and user content never leave the target."));
        targetCard.addView(targets);
        targetCard.addView(ui.secondaryButton(zh?"从已安装应用选择":"Pick installed app",()->{
            if(!active.get())return;
            try{
                tasks.submit(()->{
                    var labels=new ArrayList<String>();
                    var pkgs=new ArrayList<String>();
                    try{
                        for(var info:services.device().apps(false)){
                            if(pkgs.size()>=200)break;
                            String pkg=info.packageName();
                            if(pkg==null||pkg.equals(application.getPackageName()))continue;
                            labels.add(info.label()+" · "+pkg);
                            pkgs.add(pkg);
                        }
                    }catch(SecurityException denied){
                        var pm=application.getPackageManager();
                        for(var info:pm.getInstalledApplications(0)){
                            if(pkgs.size()>=200)break;
                            String pkg=info.packageName;
                            if(pkg==null||pkg.equals(application.getPackageName()))continue;
                            CharSequence label=info.loadLabel(pm);
                            labels.add((label==null?pkg:label.toString())+" · "+pkg);
                            pkgs.add(pkg);
                        }
                    }
                    final String[] items=labels.toArray(new String[0]);
                    final String[] values2=pkgs.toArray(new String[0]);
                    column.post(()->{
                        if(!active.get())return;
                        ui.dialog(zh?"选择目标应用":"Pick target app","").setMessage(null)
                            .setItems(items,(d,w)->{
                                String current=targets.getText().toString().trim();
                                String picked=values2[w];
                                if(current.isEmpty())targets.setText(picked);
                                else if(!current.matches("(^|[,;\\s]+)"+java.util.regex.Pattern.quote(picked)+"($|[,;\\s]+)"))
                                    targets.setText(current+","+picked);
                            }).setNegativeButton(android.R.string.cancel,null).show();
                    });
                    return null;
                });
            }catch(RuntimeException busy){saved.setText(zh?"任务不可用":"Task unavailable");}
        }));
        targetCard.addView(ui.secondaryButton(zh?"清空目标":"Clear targets",()->targets.setText("")));
        targetCard.addView(lifecycle);targetCard.addView(intent);targetCard.addView(webview);
        targetCard.addView(network);targetCard.addView(fileIo);targetCard.addView(methodTrace);
        targetCard.addView(stackTrace);targetCard.addView(hookHealth);
        targetCard.addView(ui.button(resources.getString(R.string.target_save),()->{
            String raw=targets.getText().toString();
            final String normalized;
            try{
                normalized=String.join(",",parseTargets(raw));
                if(normalized.length()>8192)throw new IllegalArgumentException();
            }catch(IllegalArgumentException e){saved.setText(zh?"包名或进程无效":"Invalid package or process");return;}
            var changes=Map.of("targets",normalized,"lifecycle",lifecycle.isChecked(),"intent",intent.isChecked(),"webview",webview.isChecked(),
                "network",network.isChecked(),"file_io",fileIo.isChecked(),"method_trace",methodTrace.isChecked(),
                "stack_trace",stackTrace.isChecked(),"hook_health",hookHealth.isChecked(),
                "deepActivationMode",deepModes.get(Math.max(0,deepPicker.getSelectedItemPosition())));
            try{tasks.submit(()->{
                try{
                    var current=settings.refresh();
                    if(settings.patch(current.revision(),changes)==YConfigStore.Result.STALE)throw new IllegalStateException("settings busy");
                    if(services.capabilityGranted("host_events"))services.events().publish("ydiag",YHostedTargetContext.REFRESH_TOPIC,"changed");
                    saved.post(()->saved.setText(zh?"设置已保存；作用域和运行状态请在管理器检查":"Saved; check scope and runtime status in the manager"));
                }catch(Exception e){saved.post(()->saved.setText(zh?"保存失败":"Save failed"));}
                return null;
            });}catch(RuntimeException e){saved.setText(zh?"任务不可用":"Task unavailable");}
        }));
        targetCard.addView(saved);

        LinearLayout analysisCard=ui.card(analysisPage);
        analysisCard.addView(ui.label(zh?"Root 日志与问题分析":"Root logcat & issue analysis"));
        analysisCard.addView(ui.summary(zh
            ?"需要 YPlugs 已授权 Root。通过 Common 采集 main/system/crash/events 日志，按目标过滤并识别崩溃、ANR、SELinux、Hook 失败等问题，可导出 AI 可读 ZIP 诊断包。"
            :"Requires Root in YPlugs. Collects main/system/crash/events logcat through Common, filters targets and detects crashes, ANR, SELinux and hook failures; exports an AI-readable ZIP package."));
        var logcat=ui.switchControl(zh?"采集 main/system 日志（推荐）":"Collect main/system logs (recommended)",values.flag("logcat",true));
        var crash=ui.switchControl(zh?"采集 crash 日志（推荐）":"Collect crash logs (recommended)",values.flag("crash",true));
        var events=ui.switchControl(zh?"采集 events 日志":"Collect events logs",values.flag("events",false));
        analysisCard.addView(logcat);analysisCard.addView(crash);analysisCard.addView(events);
        analysisCard.addView(ui.summary(zh
            ?"可选 Root 证据（需已授权 Root；每项上限 48KB，总计 192KB，写入诊断包 evidence/ 目录）："
            :"Optional root evidence (requires Root; max 48KB per item, 192KB total, stored under evidence/ in the ZIP):"));
        var evProcess=ui.switchControl(zh?"进程快照 ps -A（推荐）":"Process snapshot ps -A (recommended)",values.flag("process",true));
        var evExit=ui.switchControl(zh?"退出原因 exit-info（推荐）":"Exit info exit-info (recommended)",values.flag("exit_info",true));
        var evAnr=ui.switchControl(zh?"ANR traces /data/anr（推荐）":"ANR traces /data/anr (recommended)",values.flag("anr",true));
        var evTomb=ui.switchControl(zh?"Tombstones 原生崩溃（推荐）":"Tombstones native crashes (recommended)",values.flag("tombstone",true));
        var evMem=ui.switchControl(zh?"内存 meminfo（按目标）":"Memory meminfo (per target)",values.flag("memory",false));
        var evSel=ui.switchControl(zh?"SELinux AVC 拒绝":"SELinux AVC denials",values.flag("selinux",false));
        var evKern=ui.switchControl(zh?"内核 dmesg 末尾":"Kernel dmesg tail",values.flag("kernel",false));
        var evLsp=ui.switchControl(zh?"LSPosed 状态（推荐）":"LSPosed status (recommended)",values.flag("lsposed_status",true));
        var evBinder=ui.switchControl(zh?"Binder 调用统计":"Binder call stats",values.flag("binder",false));
        var evPerfetto=ui.switchControl(zh?"Perfetto 宿主采集（8 秒）":"Perfetto host capture (8s)",values.flag("perfetto",false));
        var evRootMod=ui.switchControl(zh?"Root 模块日志":"Root module logs",values.flag("root_module",false));
        var evLspLog=ui.switchControl(zh?"LSPosed 日志":"LSPosed logs",values.flag("lsposed_log",false));
        var evNative=ui.switchControl(zh?"原生崩溃 tombstone 摘要":"Native tombstone summary",values.flag("native",false));
        analysisCard.addView(evProcess);analysisCard.addView(evExit);analysisCard.addView(evAnr);analysisCard.addView(evTomb);
        analysisCard.addView(evMem);analysisCard.addView(evSel);analysisCard.addView(evKern);analysisCard.addView(evLsp);
        analysisCard.addView(evBinder);analysisCard.addView(evPerfetto);analysisCard.addView(evRootMod);analysisCard.addView(evLspLog);analysisCard.addView(evNative);
        var optionSwitches=new java.util.LinkedHashMap<String,Switch>();
        optionSwitches.put("logcat",logcat);optionSwitches.put("crash",crash);optionSwitches.put("events",events);
        optionSwitches.put("lifecycle",lifecycle);optionSwitches.put("intent",intent);optionSwitches.put("webview",webview);
        optionSwitches.put("network",network);optionSwitches.put("file_io",fileIo);optionSwitches.put("method_trace",methodTrace);
        optionSwitches.put("stack_trace",stackTrace);optionSwitches.put("hook_health",hookHealth);
        optionSwitches.put("process",evProcess);optionSwitches.put("exit_info",evExit);optionSwitches.put("anr",evAnr);
        optionSwitches.put("tombstone",evTomb);optionSwitches.put("memory",evMem);optionSwitches.put("selinux",evSel);
        optionSwitches.put("kernel",evKern);optionSwitches.put("lsposed_status",evLsp);
        optionSwitches.put("binder",evBinder);optionSwitches.put("perfetto",evPerfetto);optionSwitches.put("root_module",evRootMod);
        optionSwitches.put("lsposed_log",evLspLog);optionSwitches.put("native",evNative);
        analysisCard.addView(ui.secondaryButton(zh?"应用预设":"Apply preset",()->{
            final String[][] presets={
                {zh?"快速排查（推荐）":"Quick (recommended)","logcat,crash,exit_info,anr,process,lsposed_status,hook_health,tombstone"},
                {zh?"崩溃排查":"Crash investigation","logcat,crash,exit_info,anr,process,tombstone,native,lsposed_status"},
                {zh?"Hook 排查":"Hook investigation","logcat,process,lsposed_status,hook_health,lifecycle,intent,lsposed_log"},
                {zh?"WebView 排查":"WebView investigation","logcat,crash,exit_info,process,lsposed_status,hook_health,lifecycle,intent,webview,network"},
                {zh?"卡顿冻结":"Freeze investigation","logcat,anr,exit_info,process,memory,perfetto,binder"},
                {zh?"Root 排查":"Root investigation","logcat,crash,exit_info,process,kernel,selinux,root_module,lsposed_log,lsposed_status"},
                {zh?"完整采集":"Everything","logcat,crash,events,lifecycle,intent,webview,network,file_io,method_trace,stack_trace,hook_health,process,exit_info,anr,tombstone,native,memory,selinux,kernel,binder,perfetto,root_module,lsposed_log,lsposed_status"},
                {zh?"全部关闭":"Disable all",""}
            };
            String[] names=new String[presets.length];
            for(int i=0;i<presets.length;i++)names[i]=presets[i][0];
            ui.dialog(zh?"诊断预设":"Diagnostic preset",zh?"选择后立即应用到下方开关":"Applied to the switches below immediately")
                .setItems(names,(d,which)->{
                    var enabled=new LinkedHashSet<String>();
                    for(String id:presets[which][1].split(","))if(!id.isEmpty())enabled.add(id);
                    for(var entry:optionSwitches.entrySet())entry.getValue().setChecked(enabled.contains(entry.getKey()));
                }).setNegativeButton(android.R.string.cancel,null).show();
        }));
        var analysisStatus=ui.summary(zh?"尚未采集":"Not collected yet");
        var issueStatus=ui.summary("");
        var evidenceStatus=ui.summary("");
        var issueList=ui.list();
        var logcatView=ui.logcatView(1000);
        var evidenceView=ui.evidenceView();
        var collectBtn=ui.button(zh?"采集并分析日志":"Collect & analyze logs",()->{});
        var markBtn=ui.button(zh?"标记问题时间":"Mark problem time",()->{});
        var zipExport=ui.button(zh?"导出诊断包 (ZIP)":"Export diagnostic package (ZIP)",()->{});
        zipExport.setEnabled(false);
        analysisCard.addView(collectBtn);analysisCard.addView(markBtn);analysisCard.addView(zipExport);
        analysisCard.addView(analysisStatus);analysisCard.addView(issueStatus);
        analysisCard.addView(evidenceStatus);
        analysisCard.addView(ui.label(zh?"问题列表（点击查看详情）":"Issues (tap for details)"));
        analysisCard.addView(issueList);
        analysisCard.addView(ui.label(zh?"日志与 Root 证据视图":"Logcat & root evidence"));
        analysisCard.addView(logcatView);
        analysisCard.addView(evidenceView);
        issueList.setOnItemClickListener((parent,v,pos,id)->{
            final List<IssueDetector.Issue> copy;
            synchronized(DiagnosticPlugin.this){copy=new ArrayList<>(issues);}
            if(pos<0||pos>=copy.size())return;
            var issue=copy.get(pos);
            var time=new java.text.SimpleDateFormat("MM-dd HH:mm:ss",java.util.Locale.getDefault())
                .format(new java.util.Date(issue.timestamp()));
            String message=zh
                ?("级别："+issue.severity()+"\n类别："+issue.category()+"\n时间："+time+"\n\n"+issue.detail())
                :("Severity: "+issue.severity()+"\nCategory: "+issue.category()+"\nTime: "+time+"\n\n"+issue.detail());
            ui.dialog(issue.title(),"").setMessage(message)
                .setPositiveButton(android.R.string.ok,null).show();
        });
        Runnable collect=()->{
            if(!active.get())return;
            if(!services.capabilityGranted("root")||!"authorized".equals(services.permissions().root())){
                analysisStatus.setText(zh?"请先在 YPlugs 授权 Root":"Authorize Root in YPlugs first");return;
            }
            collectBtn.setEnabled(false);
            analysisStatus.setText(zh?"正在采集…":"Collecting…");
            final boolean wantLogcat=logcat.isChecked(),wantCrash=crash.isChecked(),wantEvents=events.isChecked();
            final boolean wantProcess=evProcess.isChecked(),wantExit=evExit.isChecked(),wantAnr=evAnr.isChecked(),
                wantTomb=evTomb.isChecked(),wantMem=evMem.isChecked(),wantSel=evSel.isChecked(),
                wantKern=evKern.isChecked(),wantLsp=evLsp.isChecked(),wantBinder=evBinder.isChecked(),
                wantPerfetto=evPerfetto.isChecked(),wantRootMod=evRootMod.isChecked(),
                wantLspLog=evLspLog.isChecked(),wantNative=evNative.isChecked();
            try{
                tasks.submit(()->{
                    try{
                        List<String> targetList=parseTargets(settings.snapshot().values().text("targets",""));
                        var processes=LogcatCollector.processes(services);
                        var lines=LogcatCollector.collect(services,wantLogcat,wantCrash,wantEvents,4000);
                        var collectedEvidence=DiagnosticEvidence.collect(services,targetList,true,
                            wantProcess,wantExit,wantAnr,wantTomb,wantMem,wantSel,wantKern,wantLsp,
                            wantBinder,wantPerfetto,wantRootMod,wantLspLog,wantNative);
                        var found=new ArrayList<IssueDetector.Issue>();
                        var tl=new ArrayList<String>();
                        var raw=new ArrayList<String>();
                        var logEntries=new ArrayList<YHostedLogEntry>();
                        for(String line:lines){
                            var parsed=LogcatCollector.parse(line);
                            if(logEntries.size()<1000)logEntries.add(new YHostedLogEntry(logTime(parsed.timestamp()),logLevel(parsed.level()),parsed.tag(),
                                parsed.message().length()>600?parsed.message().substring(0,600):parsed.message()));
                            var issue=IssueDetector.detect(parsed.raw(),parsed.timestamp());
                            boolean relevant=LogcatCollector.relevant(parsed,targetList,processes);
                            if(issue==null&&!relevant)continue;
                            if(raw.size()<4000){
                                raw.add(parsed.raw());
                                var event=new JSONObject();
                                event.put("ts",parsed.timestamp());event.put("level",parsed.level());
                                event.put("pid",parsed.pid()==null?JSONObject.NULL:parsed.pid());
                                event.put("tag",parsed.tag());
                                event.put("msg",parsed.message().length()>2000?parsed.message().substring(0,2000):parsed.message());
                                event.put("package",LogcatCollector.packageFor(processes,parsed.pid()));
                                tl.add(event.toString());
                            }
                            if(issue!=null)found.add(issue);
                        }
                        found.sort(Comparator.comparingLong(IssueDetector.Issue::timestamp).reversed());
                        var limited=new ArrayList<>(found.subList(0,Math.min(200,found.size())));
                        var snapshot=new StringBuilder();
                        int count=0;
                        for(var entry:processes.entrySet()){
                            if(++count>600)break;
                            snapshot.append(entry.getKey()).append(' ').append(entry.getValue()).append('\n');
                        }
                        String summary=IssueSummary.summarize(raw);
                        String report=common.diagnostics()+"\nHost permissions: "+services.permissions()+"\nLog lines: "+lines.size()
                            +"\nIssues: "+limited.size()+"\nCategories: "+summary+"\nEvidence: "+collectedEvidence.keySet()+"\n";
                        synchronized(DiagnosticPlugin.this){
                            issues=limited;timeline=tl;rawLog=raw;processSnapshot=snapshot.toString();hostReport=report;
                            evidence=new java.util.LinkedHashMap<>(collectedEvidence);
                            sessionStart=System.currentTimeMillis();
                        }
                        String text=zh
                            ?("日志 "+lines.size()+" 行 · 问题 "+limited.size()+" 个 · 标记 "+marks.size()+" 个\n"+summary)
                            :("Lines "+lines.size()+" · issues "+limited.size()+" · marks "+marks.size()+"\n"+summary);
                        var top=new StringBuilder();
                        int shown=0;
                        for(var issue:limited){
                            if(++shown>8)break;
                            top.append('[').append(issue.severity()).append("] ").append(issue.title()).append('\n');
                        }
                        var rows=new ArrayList<String>();
                        var timeFormat=new java.text.SimpleDateFormat("MM-dd HH:mm:ss",java.util.Locale.getDefault());
                        for(var issue:limited){
                            if(rows.size()>=80)break;
                            rows.add("["+issue.severity()+"] "+issue.title()+" · "
                                +timeFormat.format(new java.util.Date(issue.timestamp())));
                        }
                        var evText=new StringBuilder();
                        if(collectedEvidence.isEmpty()){
                            evText.append(zh?"未采集额外 Root 证据":"No extra root evidence collected");
                        }else{
                            evText.append(zh?"已采集证据：":"Evidence collected: ");
                            boolean firstEv=true;
                            for(var entry:collectedEvidence.entrySet()){
                                if(!firstEv)evText.append("，");
                                evText.append(entry.getKey()).append(" (").append(entry.getValue().length()).append("B)");
                                firstEv=false;
                            }
                        }
                        final String evidenceText=evText.toString();
                        var evidenceItems=new ArrayList<YHostedEvidenceItem>();
                        for(var entry:collectedEvidence.entrySet()){
                            String detail=entry.getValue();
                            if(detail.length()>500)detail=detail.substring(0,500)+"…";
                            evidenceItems.add(new YHostedEvidenceItem(entry.getKey(),detail,zh?"Root 证据":"Root evidence",YHostedTone.NEUTRAL));
                        }
                        column.post(()->{
                            if(!active.get())return;
                            collectBtn.setEnabled(true);zipExport.setEnabled(true);
                            analysisStatus.setText(text);issueStatus.setText(top.toString().trim());
                            evidenceStatus.setText(evidenceText);
                            logcatView.setEntries(logEntries);
                            evidenceView.setItems(evidenceItems);
                            ui.setRows(issueList,rows);
                        });
                    }catch(Exception error){
                        column.post(()->{if(active.get()){collectBtn.setEnabled(true);analysisStatus.setText(zh?"采集失败":"Collection failed");}});
                    }
                    return null;
                });
            }catch(RuntimeException busy){collectBtn.setEnabled(true);analysisStatus.setText(zh?"任务繁忙":"Task busy");}
        };
        collectBtn.setOnClickListener(v->collect.run());
        markBtn.setOnClickListener(v->{
            long now=System.currentTimeMillis();
            synchronized(DiagnosticPlugin.this){
                if(marks.size()>=64)marks.remove(0);
                marks.add(now);
            }
            var text=new StringBuilder();
            for(long mark:marks){if(text.length()>0)text.append(',');text.append(mark);}
            String joined=text.toString();
            issueStatus.setText(zh?("已标记 "+marks.size()+" 个问题时间"):("Marked "+marks.size()+" problem time(s)"));
            try{tasks.submit(()->{
                try{
                    var current=settings.refresh();
                    settings.patch(current.revision(),Map.of("marks",joined));
                }catch(Exception ignored){}
                return null;
            });}catch(RuntimeException ignored){}
        });
        zipExport.setOnClickListener(v->{
            if(!active.get())return;
            final List<IssueDetector.Issue> issuesCopy;
            final List<String> timelineCopy,rawCopy,targetsCopy;
            final String snapshotCopy,reportCopy;
            final List<Long> marksCopy;
            final java.util.Map<String,String> evidenceCopy;
            synchronized(DiagnosticPlugin.this){
                issuesCopy=new ArrayList<>(issues);timelineCopy=new ArrayList<>(timeline);rawCopy=new ArrayList<>(rawLog);
                snapshotCopy=processSnapshot;reportCopy=hostReport;marksCopy=new ArrayList<>(marks);
                evidenceCopy=new java.util.LinkedHashMap<>(evidence);
                targetsCopy=new ArrayList<>(parseTargets(settings.snapshot().values().text("targets","")));
            }
            if(issuesCopy.isEmpty()&&rawCopy.isEmpty()){issueStatus.setText(zh?"请先采集日志":"Collect logs first");return;}
            final boolean rootOk=services.capabilityGranted("root")&&"authorized".equals(services.permissions().root());
            cancelExport();
            try{
                synchronized(this){
                    pendingExport=services.requestTree(selection->{
                        cancelExport();
                        if(!active.get()||!column.isAttachedToWindow())return;
                        if(selection.tree()==null||!selection.writable()){
                            if(selection.tree()!=null)issueStatus.setText(zh?"目录没有写权限":"Folder write access unavailable");
                            return;
                        }
                        issueStatus.setText(zh?"正在导出诊断包…":"Exporting diagnostic package…");
                        try{
                            tasks.submit(()->{
                                try{
                                    long now=System.currentTimeMillis();
                                    var enabledOptions=new ArrayList<String>();
                                    var optValues=settings.snapshot().values();
                                    for(String key:List.of("logcat","crash","events","process","exit_info","anr","tombstone","native","memory","selinux","kernel","lsposed_status","binder","perfetto","root_module","lsposed_log","hook_health","lifecycle","intent","webview","network","file_io","method_trace","stack_trace")) if(optValues.flag(key,false)) enabledOptions.add(key);
                                    byte[] zip=DiagnosticArchive.build(sessionStart>0?sessionStart:now,now,targetsCopy,marksCopy,
                                        rootOk,issuesCopy,timelineCopy,rawCopy,snapshotCopy,reportCopy,IssueSummary.summarize(rawCopy),evidenceCopy,enabledOptions);
                                    writeDocument(selection.tree(),"application/zip","YDiag-"+now+".zip",zip);
                                    column.post(()->{if(active.get())issueStatus.setText(zh?"诊断包已保存":"Diagnostic package saved");});
                                }catch(Exception error){
                                    column.post(()->{if(active.get())issueStatus.setText(zh?"导出失败":"Export failed");});
                                }
                                return null;
                            });
                        }catch(RuntimeException busy){issueStatus.setText(zh?"任务繁忙":"Task busy");}
                    });
                }
            }catch(RuntimeException error){
                issueStatus.setText(zh?"请在 YPlugs 为 YDiag 授权文件夹访问":"Grant YDiag folder access in YPlugs");
            }
        });

        LinearLayout card=ui.card(reportPage);
        card.addView(previous);
        card.addView(refresh);
        var latest=new java.util.concurrent.atomic.AtomicReference<String>();
        var exportStatus=ui.summary("");
        var export=ui.button(zh?"导出当前文本报告":"Export current text report",()->{
            String report=latest.get();
            if(report==null || !active.get())return;
            cancelExport();
            try {
                synchronized(this){
                    pendingExport=services.requestTree(selection->{
                        cancelExport();
                        if(!active.get()||!column.isAttachedToWindow())return;
                        if(selection.tree()==null||!selection.writable()){
                            if(selection.tree()!=null)exportStatus.setText(zh?"目录没有写权限":"Folder write access unavailable");
                            return;
                        }
                        exportStatus.setText(zh?"正在导出…":"Exporting…");
                        try {
                            tasks.submit(()->{
                                try{
                                    writeReport(selection.tree(),report);
                                    column.post(()->{if(active.get())exportStatus.setText(zh?"诊断报告已保存":"Diagnostic report saved");});
                                }catch(Exception error){
                                    column.post(()->{if(active.get())exportStatus.setText(zh?"导出报告失败":"Could not export report");});
                                }
                                return null;
                            });
                        }catch(RuntimeException busy){exportStatus.setText(zh?"任务繁忙":"Task busy");}
                    });
                }
            }catch(RuntimeException error){
                exportStatus.setText(zh?"请在 YPlugs 为 YDiag 授权文件夹访问":"Grant YDiag folder access in YPlugs");
            }
        });
        export.setEnabled(false);
        card.addView(export);
        card.addView(exportStatus);
        column.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
            public void onViewAttachedToWindow(View view){}
            public void onViewDetachedFromWindow(View view){cancelExport();}
        });
        var hostCard=ui.card(hostPage);
        hostCard.addView(ui.label(zh?"YPlugs 宿主能力":"YPlugs host capabilities"));
        var hostJson=ui.jsonTree();
        hostCard.addView(hostJson);
        var hostStatus=ui.summary(zh?"Perfetto 与持久化会话由 YPlugs 宿主代为执行":"Perfetto capture and persistent sessions run in the YPlugs host");
        hostCard.addView(hostStatus);
        hostCard.addView(ui.button(zh?"宿主 Perfetto 采集（10 秒）":"Host Perfetto capture (10s)",()->{
            hostStatus.setText(zh?"正在请求宿主采集…":"Requesting host capture...");
            try{
                tasks.submit(()->{
                    var response=HostCapabilityClient.call(services,"ydiag","diag.perfetto",
                            new org.json.JSONObject().put("action","capture").put("seconds",10));
                    String text=response.optBoolean("ok")
                            ?(zh?"宿主采集完成：":"Host capture complete: ")+response.optString("status")
                                +" · "+response.optLong("traceBytes")+" B · "+response.optString("tracePath")
                            :(zh?"宿主采集失败：":"Host capture failed: ")+response.optString("status")+" "+response.optString("reason");
                    final String summary=text;
                    column.post(()->{if(active.get()){hostStatus.setText(summary);hostJson.setJsonObject(response);}});
                    return null;
                });
            }catch(RuntimeException busy){hostStatus.setText(zh?"任务繁忙":"Busy");}
        }));
        var sessionName=ui.search(zh?"会话名称（字母数字 ._-）":"Session name (alnum ._-)");
        sessionName.setText("session-"+System.currentTimeMillis());
        hostCard.addView(sessionName);
        hostCard.addView(ui.button(zh?"保存当前报告到宿主会话":"Save current report to host session",()->{
            String report=latest.get();
            if(report==null||report.isEmpty()){hostStatus.setText(zh?"请先采集报告":"Collect a report first");return;}
            String rawName=sessionName.getText().toString().trim().replaceAll("[^A-Za-z0-9_.-]","-");
            if(rawName.isEmpty())rawName="session-"+System.currentTimeMillis();
            final String name=rawName.length()>48?rawName.substring(0,48):rawName;
            try{
                tasks.submit(()->{
                    var response=HostCapabilityClient.call(services,"ydiag","diag.sessions",
                            new org.json.JSONObject().put("action","save")
                                    .put("name",name)
                                    .put("report",report.substring(0,Math.min(report.length(),8000))));
                    String text=response.optBoolean("ok")
                            ?(zh?"已保存到宿主会话：":"Saved to host session: ")+response.optString("name")
                            :(zh?"保存失败：":"Save failed: ")+response.optString("status");
                    final String summary=text;
                    column.post(()->{if(active.get()){hostStatus.setText(summary);hostJson.setJsonObject(response);}});
                    return null;
                });
            }catch(RuntimeException busy){hostStatus.setText(zh?"任务繁忙":"Busy");}
        }));
        hostCard.addView(ui.button(zh?"查看宿主会话列表":"List host sessions",()->{
            try{
                tasks.submit(()->{
                    var response=HostCapabilityClient.call(services,"ydiag","diag.sessions",
                            new org.json.JSONObject().put("action","list"));
                    if(!response.optBoolean("ok")){
                        final String failed=zh?"读取宿主会话失败：":"Could not list host sessions: "+response.optString("status");
                        column.post(()->{if(active.get())hostStatus.setText(failed);});
                        return null;
                    }
                    var sessions=response.optJSONArray("sessions");
                    int count=sessions==null?0:sessions.length();
                    if(count==0){
                        column.post(()->{if(active.get())hostStatus.setText(zh?"暂无宿主会话":"No host sessions saved yet");});
                        return null;
                    }
                    var labels=new ArrayList<String>();
                    var names=new ArrayList<String>();
                    var format=new java.text.SimpleDateFormat("MM-dd HH:mm",java.util.Locale.getDefault());
                    for(int i=0;i<count;i++){
                        var item=sessions.optJSONObject(i);
                        if(item==null)continue;
                        String name=item.optString("name","");
                        labels.add(name+"\n"+format.format(new java.util.Date(item.optLong("createdAt",0)))
                            +" · "+item.optInt("bytes",0)+" B");
                        names.add(name);
                    }
                    final String[] items=labels.toArray(new String[0]);
                    final String[] sessionNames=names.toArray(new String[0]);
                    column.post(()->{
                        if(!active.get())return;
                        ui.dialog(zh?"宿主会话":"Host sessions","").setMessage(null)
                            .setItems(items,(d,which)->{
                                final String picked=sessionNames[which];
                                try{
                                    tasks.submit(()->{
                                        var got=HostCapabilityClient.call(services,"ydiag","diag.sessions",
                                                new org.json.JSONObject().put("action","get").put("name",picked));
                                        if(!got.optBoolean("ok")){
                                            final String failed=zh?"读取会话失败：":"Could not load session: "+got.optString("status");
                                            column.post(()->{if(active.get())hostStatus.setText(failed);});
                                            return null;
                                        }
                                        var session=got.optJSONObject("session");
                                        String reportText=session==null?"":session.optString("report","");
                                        long created=session==null?0:session.optLong("createdAt",0);
                                        String header=format.format(new java.util.Date(created))+" · "+reportText.length()+" chars";
                                        column.post(()->{
                                            if(!active.get())return;
                                            ui.dialog(picked,header+"\n\n"+reportText)
                                                .setPositiveButton(zh?"复制全文":"Copy",(dd,ww)->{
                                                    try{services.device().writeClipboard("YDiag session",reportText);}catch(SecurityException denied){}
                                                    hostStatus.setText(zh?"已复制会话内容":"Session copied");
                                                })
                                                .setNegativeButton(android.R.string.cancel,null).show();
                                        });
                                        return null;
                                    });
                                }catch(RuntimeException busy){hostStatus.setText(zh?"任务繁忙":"Busy");}
                            }).setNegativeButton(android.R.string.cancel,null).show();
                    });
                    return null;
                });
            }catch(RuntimeException busy){hostStatus.setText(zh?"任务繁忙":"Busy");}
        }));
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
                        if(services.capabilityGranted("host_events"))report.append("Host event count: ").append(services.events().since(0).events().size()).append('\n');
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
                        column.post(()->{if(active.get()){latest.set(result);status.setText(result);export.setEnabled(true);refresh.setEnabled(true);previous.setEnabled(true);}});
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
        return ui.paged(
            List.of(zh?"目标与选项":"Targets & options",zh?"日志分析":"Log analysis",zh?"诊断报告":"Reports",zh?"宿主能力":"Host capabilities"),
            List.of(ui.scroll(column),ui.scroll(analysisPage),ui.scroll(reportPage),ui.scroll(hostPage)));
    }

    private static YHostedLogLevel logLevel(String level){
        if(level==null)return YHostedLogLevel.INFO;
        switch(level){
            case "E": case "F": return YHostedLogLevel.ERROR;
            case "W": return YHostedLogLevel.WARN;
            case "D": return YHostedLogLevel.DEBUG;
            case "V": return YHostedLogLevel.VERBOSE;
            default: return YHostedLogLevel.INFO;
        }
    }
    private static String logTime(long millis){
        return new java.text.SimpleDateFormat("HH:mm:ss.SSS",java.util.Locale.US).format(new java.util.Date(millis));
    }
}
