package com.yagay.yplugins.ydiag;

import android.app.Activity;
import android.content.ContextWrapper;
import android.content.Intent;
import android.os.Bundle;
import android.webkit.WebView;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetPlugin;

/** Migrates original lifecycle, intent and WebView monitoring using Common dispatch.
 * Diagnostic events deliberately exclude Intent extras, URLs, paths and user content. */
public final class DiagnosticTarget implements YHostedTargetPlugin {
    @Override public void attach(YHostedTargetContext context){
        watch(context,Activity.class,"onCreate","lifecycle","activity_create",Bundle.class);
        watch(context,Activity.class,"onResume","lifecycle","activity_resume");
        watch(context,Activity.class,"onPause","lifecycle","activity_pause");
        watch(context,Activity.class,"onDestroy","lifecycle","activity_destroy");
        watch(context,ContextWrapper.class,"startActivity","intent","activity_start",Intent.class);
        watch(context,ContextWrapper.class,"sendBroadcast","intent","broadcast",Intent.class);
        watch(context,WebView.class,"loadUrl","webview","webview_load",String.class);
    }
    private static void watch(YHostedTargetContext context,Class<?> owner,String method,String option,String event,Class<?>... args){
        try {
            var target=owner.getDeclaredMethod(method,args);
            context.hook(target,0,call->{
                if("true".equals(context.config().get(option)))context.event(event);
                return call.proceed();
            });
        }catch(NoSuchMethodException ignored){/* method is optional on target Android build */}
    }
}
