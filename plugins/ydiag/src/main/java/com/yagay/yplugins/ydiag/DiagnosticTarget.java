package com.yagay.yplugins.ydiag;

import android.app.Activity;
import android.content.ContextWrapper;
import android.content.Intent;
import android.os.Bundle;
import android.webkit.WebView;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetPlugin;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Executable;
import java.net.URL;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Migrates YSuite YDiagModule lifecycle, intent, WebView, network and file I/O monitoring
 * using Common target dispatch. Diagnostic events deliberately exclude Intent extras,
 * URLs, paths, stack frames and any other user content: only fixed short event codes
 * leave the target process.
 */
public final class DiagnosticTarget implements YHostedTargetPlugin {
    @Override public void attach(YHostedTargetContext context){
        Map<String,String> config=context.config();
        boolean traceAll="true".equals(config.get("method_trace"));
        boolean health="true".equals(config.get("hook_health"));
        boolean stack="true".equals(config.get("stack_trace"));
        if(option(config,"lifecycle",true)||traceAll){
            watch(context,config,"lifecycle",Activity.class,"onCreate","activity_create",Bundle.class);
            watch(context,config,"lifecycle",Activity.class,"onResume","activity_resume");
            watch(context,config,"lifecycle",Activity.class,"onPause","activity_pause");
            watch(context,config,"lifecycle",Activity.class,"onDestroy","activity_destroy");
        }
        if(option(config,"intent",false)||traceAll){
            watch(context,config,"intent",ContextWrapper.class,"startActivity","activity_start",Intent.class);
            watch(context,config,"intent",ContextWrapper.class,"sendBroadcast","broadcast",Intent.class);
        }
        if(option(config,"webview",false)||traceAll){
            watch(context,config,"webview",WebView.class,"loadUrl","webview_load",String.class);
        }
        if(option(config,"network",false)||traceAll){
            watch(context,config,"network",URL.class,"openConnection","url_open_connection");
        }
        if(option(config,"file_io",false)||traceAll){
            watchConstructor(context,config,"file_io",FileInputStream.class,"file_read",File.class);
            watchConstructor(context,config,"file_io",FileOutputStream.class,"file_write",File.class);
            watchConstructor(context,config,"file_io",FileOutputStream.class,"file_write",File.class,boolean.class);
        }
        if(health||stack)context.event("diag_observers_ready");
    }
    private static boolean option(Map<String,String> config,String key,boolean fallback){
        String value=config.get(key);
        return value==null?fallback:"true".equals(value);
    }
    private static void watch(YHostedTargetContext context,Map<String,String> config,String option,
                              Class<?> owner,String method,String event,Class<?>... args){
        try{watchExecutable(context,config,option,owner.getDeclaredMethod(method,args),event);}
        catch(NoSuchMethodException ignored){/* method is optional on target Android build */}
    }
    private static void watchConstructor(YHostedTargetContext context,Map<String,String> config,String option,
                                         Class<?> owner,String event,Class<?>... args){
        try{watchExecutable(context,config,option,owner.getDeclaredConstructor(args),event);}
        catch(NoSuchMethodException ignored){/* constructor is optional on target Android build */}
    }
    private static void watchExecutable(YHostedTargetContext context,Map<String,String> config,String option,
                                        Executable executable,String event){
        boolean traceAll="true".equals(config.get("method_trace"));
        boolean health="true".equals(config.get("hook_health"));
        boolean stack="true".equals(config.get("stack_trace"));
        if(!option(config,option,false)&&!traceAll&&!health&&!stack)return;
        AtomicLong hits=new AtomicLong();
        try{
            executable.setAccessible(true);
            context.hook(executable,0,call->{
                boolean trace=traceAll||option(config,option,false);
                long count=hits.incrementAndGet();
                if(trace)context.event(event);
                if(health&&(count==1L||count%100L==0L))context.event("diag_hook_hit");
                if(stack&&trace&&(count==1L||count%100L==0L))context.event("diag_stack_sampled");
                return call.proceed();
            });
        }catch(Throwable ignored){/* fail-open when a framework method cannot be hooked */}
    }
}
