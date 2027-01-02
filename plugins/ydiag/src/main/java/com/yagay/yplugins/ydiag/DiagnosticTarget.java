package com.yagay.yplugins.ydiag;

import android.app.Activity;
import android.content.ContextWrapper;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.webkit.WebView;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetPlugin;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Executable;
import java.net.URL;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/** Hosted YDiag target observers with bounded local trace details (Intent/URL/path/stack). */
public final class DiagnosticTarget implements YHostedTargetPlugin {
    private static final String TRACE_TAG = "YDiagTrace";

    @Override public void attach(YHostedTargetContext context){
        Map<String,String> config=context.config();
        boolean traceAll="true".equals(config.get("method_trace"));
        boolean health="true".equals(config.get("hook_health"));
        boolean stack="true".equals(config.get("stack_trace"));
        int installed=0;
        if(option(config,"lifecycle",true)||traceAll){
            installed+=watch(context,config,"lifecycle",Activity.class,"onCreate","activity_create",Bundle.class);
            installed+=watch(context,config,"lifecycle",Activity.class,"onResume","activity_resume");
            installed+=watch(context,config,"lifecycle",Activity.class,"onPause","activity_pause");
            installed+=watch(context,config,"lifecycle",Activity.class,"onDestroy","activity_destroy");
        }
        if(option(config,"intent",false)||traceAll){
            installed+=watch(context,config,"intent",ContextWrapper.class,"startActivity","activity_start",Intent.class);
            installed+=watch(context,config,"intent",ContextWrapper.class,"startActivity","activity_start",Intent.class,Bundle.class);
            installed+=watch(context,config,"intent",ContextWrapper.class,"sendBroadcast","broadcast",Intent.class);
        }
        if(option(config,"webview",false)||traceAll){
            installed+=watch(context,config,"webview",WebView.class,"loadUrl","webview_load",String.class);
        }
        if(option(config,"network",false)||traceAll){
            installed+=watch(context,config,"network",URL.class,"openConnection","url_open_connection");
        }
        if(option(config,"file_io",false)||traceAll){
            installed+=watchConstructor(context,config,"file_io",FileInputStream.class,"file_read",File.class);
            installed+=watchConstructor(context,config,"file_io",FileOutputStream.class,"file_write",File.class);
            installed+=watchConstructor(context,config,"file_io",FileOutputStream.class,"file_write",File.class,boolean.class);
        }
        trace(context,"hook_installed","diag_observers_ready",detail("installed",installed,"trace_all",traceAll,"health",health,"stack",stack),null);
        if(health||stack)context.event("diag_observers_ready");
    }

    private static boolean option(Map<String,String> config,String key,boolean fallback){
        String value=config.get(key);
        return value==null?fallback:"true".equals(value);
    }

    private static int watch(YHostedTargetContext context,Map<String,String> config,String option,
                              Class<?> owner,String method,String event,Class<?>... args){
        try{return watchExecutable(context,config,option,owner.getDeclaredMethod(method,args),event,owner.getName(),method);}
        catch(NoSuchMethodException ignored){return 0;}
    }

    private static int watchConstructor(YHostedTargetContext context,Map<String,String> config,String option,
                                         Class<?> owner,String event,Class<?>... args){
        try{return watchExecutable(context,config,option,owner.getDeclaredConstructor(args),event,owner.getName(),"<init>");}
        catch(NoSuchMethodException ignored){return 0;}
    }

    private static int watchExecutable(YHostedTargetContext context,Map<String,String> config,String option,
                                        Executable executable,String event,String ownerName,String methodName){
        boolean traceAll="true".equals(config.get("method_trace"));
        boolean health="true".equals(config.get("hook_health"));
        boolean stack="true".equals(config.get("stack_trace"));
        if(!option(config,option,false)&&!traceAll&&!health&&!stack)return 0;
        AtomicLong hits=new AtomicLong();
        try{
            executable.setAccessible(true);
            context.hook(executable,0,call->{
                boolean trace=traceAll||option(config,option,false);
                long count=hits.incrementAndGet();
                String detail=describe(ownerName,methodName,event,call.arguments());
                if(trace){
                    context.event(event);
                    trace(context,event,event,detail,stack&&(count==1L||count%100L==0L)?stack(8):null);
                }
                if(health&&(count==1L||count%100L==0L)){
                    context.event("diag_hook_hit");
                    trace(context,"hook_hit",event,detail("hook",ownerName+"."+methodName,"event",event,"count",count,"detail",detail),null);
                }
                if(stack&&trace&&(count==1L||count%100L==0L)){
                    context.event("diag_stack_sampled");
                }
                return call.proceed();
            });
            trace(context,"hook_installed",event,detail("hook",ownerName+"."+methodName,"event",event,"option",option),null);
            return 1;
        }catch(Throwable failed){
            trace(context,"hook_failed",event,detail("hook",ownerName+"."+methodName,"event",event,"error",failed.getClass().getSimpleName()),null);
            return 0;
        }
    }

    private static String describe(String owner,String method,String event,java.util.List<Object> args){
        try{
            JSONObject out=new JSONObject();
            out.put("hook",owner+"."+method);
            if(args!=null&&!args.isEmpty()){
                Object first=args.get(0);
                if(first instanceof Intent){
                    Intent intent=(Intent)first;
                    out.put("action",limit(intent.getAction(),256));
                    out.put("data",limit(intent.getDataString(),512));
                    out.put("type",limit(intent.getType(),256));
                    out.put("component",intent.getComponent()==null?"":intent.getComponent().flattenToShortString());
                    out.put("flags",intent.getFlags());
                    Set<String> cats=intent.getCategories();
                    if(cats!=null){JSONArray array=new JSONArray();int n=0;for(String c:cats){if(n++>=8)break;array.put(limit(c,128));}out.put("categories",array);}
                    Bundle extras=intent.getExtras();
                    if(extras!=null){JSONArray keys=new JSONArray();int n=0;for(String k:extras.keySet()){if(n++>=20)break;keys.put(limit(k,128));}out.put("extrasKeys",keys);}
                }else if(first instanceof String){
                    String value=(String)first;
                    if("webview_load".equals(event)||"url_open_connection".equals(event))out.put("url",limit(value,512));
                    else out.put("value",limit(value,512));
                }else if(first instanceof File){
                    out.put("path",limit(((File)first).getAbsolutePath(),512));
                }else if(first instanceof Activity){
                    out.put("activity",first.getClass().getName());
                }else if(first instanceof Uri){
                    out.put("uri",limit(first.toString(),512));
                }else if(first!=null){
                    out.put("arg0",first.getClass().getName());
                }
            }
            return out.toString();
        }catch(Exception bad){return "{}";}
    }

    private static String stack(int frames){
        try{
            StackTraceElement[] trace=new Throwable().getStackTrace();
            JSONArray out=new JSONArray();
            int start=0;
            while(start<trace.length&&trace[start].getClassName().equals(DiagnosticTarget.class.getName()))start++;
            for(int i=start;i<trace.length&&out.length()<frames;i++){
                StackTraceElement f=trace[i];
                out.put(f.getClassName()+"."+f.getMethodName()+"("+f.getFileName()+":"+f.getLineNumber()+")");
            }
            return out.toString();
        }catch(Throwable bad){return "[]";}
    }

    private static String detail(Object... pairs){
        try{
            JSONObject out=new JSONObject();
            for(int i=0;i+1<pairs.length;i+=2)out.put(String.valueOf(pairs[i]),pairs[i+1]);
            return out.toString();
        }catch(Exception bad){return "{}";}
    }

    private static String limit(String value,int max){
        if(value==null)return "";
        return value.length()>max?value.substring(0,max):value;
    }

    private static void trace(YHostedTargetContext context,String type,String event,String detail,String stack){
        try{
            JSONObject out=new JSONObject();
            out.put("ts",System.currentTimeMillis());
            out.put("type",type);
            out.put("event",event);
            out.put("pkg",context.targetPackage()==null?"":context.targetPackage());
            out.put("process",context.process()==null?"":context.process());
            out.put("pid",android.os.Process.myPid());
            out.put("tid",android.os.Process.myTid());
            out.put("detail",detail==null?"{}":detail);
            if(stack!=null)out.put("stack",new JSONArray(stack));
            Log.i(TRACE_TAG,out.toString());
        }catch(Throwable ignored){}
    }
}
