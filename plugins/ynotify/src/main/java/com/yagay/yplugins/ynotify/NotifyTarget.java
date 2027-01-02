package com.yagay.yplugins.ynotify;

import android.app.Dialog;
import android.content.Context;
import android.widget.PopupWindow;
import android.widget.Toast;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetPlugin;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.Map;

/**
 * Hosted target entry for YNotify UI event observation, ported structurally from
 * YSuite YNotifyModule. Only bounded event codes cross the target boundary; no
 * toast/dialog/clipboard text, notification content or URL is ever transmitted.
 * All hooks are fail-open and strictly opt-in via plugin config.
 */
public final class NotifyTarget implements YHostedTargetPlugin {
    private static final Map<String, Long> RECENT = new HashMap<>();
    private static final long DEDUPE_MS = 700L;

    @Override
    public void attach(YHostedTargetContext context) {
        Map<String, String> config = context.config();
        if (!"true".equals(config.get("enabled"))) {
            context.event("notify_target_disabled");
            return;
        }
        String scope = config.getOrDefault("scope", "app");
        ClassLoader loader = context.targetLoader();
        int installed = 0;
        if ("system_server".equals(scope)) {
            installed += hookSystemServer(context, loader);
        } else if ("systemui".equals(scope)) {
            installed += hookSystemUi(context, loader, "true".equals(config.get("hideClipboardOverlay")), "true".equals(config.get("popupCapture")));
        } else {
            installed += hookAppUi(context, loader);
        }
        context.event(installed > 0 ? "notify_target_ready" : "notify_target_none");
    }

    private static int hookSystemServer(YHostedTargetContext context, ClassLoader loader) {
        Class<?> nms = load(loader, "com.android.server.notification.NotificationManagerService");
        if (nms == null) return 0;
        int count = 0;
        for (String name : new String[]{"enqueueTextToast", "enqueueToast"}) {
            for (Method method : nms.getDeclaredMethods()) {
                if (!name.equals(method.getName())) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Object result = call.proceed();
                        emit(context, "notify.toast");
                        return result;
                    });
                    count++;
                } catch (Throwable ignored) { }
            }
        }
        return count;
    }

    private static int hookSystemUi(YHostedTargetContext context, ClassLoader loader, boolean hideClipboard, boolean popupCapture) {
        int count = 0;
        for (String name : new String[]{
                "com.android.systemui.clipboardoverlay.ClipboardOverlayController",
                "com.android.systemui.clipboardoverlay.ClipboardOverlayView",
                "com.android.systemui.clipboard.ClipboardOverlayController"}) {
            Class<?> type = load(loader, name);
            if (type == null) continue;
            for (Method method : type.getDeclaredMethods()) {
                if (!"show".equals(method.getName()) && !"setClipData".equals(method.getName()) && !"animateIn".equals(method.getName())) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        if (hideClipboard) {
                            emit(context, "notify.clipboard_suppressed");
                            return method.getReturnType() == void.class ? null : defaultReturn(method.getReturnType());
                        }
                        Object result = call.proceed();
                        emit(context, "notify.clipboard_overlay_controller");
                        return result;
                    });
                    count++;
                } catch (Throwable ignored) { }
            }
        }
        for (String name : new String[]{
                "com.android.systemui.clipboardoverlay.ClipboardListener",
                "com.android.systemui.clipboard.ClipboardListener"}) {
            Class<?> type = load(loader, name);
            if (type == null) continue;
            for (Method method : type.getDeclaredMethods()) {
                if (!"onPrimaryClipChanged".equals(method.getName())
                        || method.getParameterCount() != 0
                        || method.getReturnType() != void.class) continue;
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        if (hideClipboard) {
                            emit(context, "notify.clipboard_suppressed");
                            return null;
                        }
                        call.proceed();
                        emit(context, "notify.clipboard_overlay");
                        return null;
                    });
                    count++;
                } catch (Throwable ignored) { }
            }
        }
        count += hookNamed(context, loader, "com.android.systemui.statusbar.notification.headsup.HeadsUpManagerImpl",
                "showNotification", "notify.heads_up");
        count += hookNamed(context, loader, "com.android.systemui.statusbar.phone.HeadsUpManagerPhone",
                "showNotification", "notify.heads_up");
        count += hookNamed(context, loader, "com.android.systemui.bubbles.BubbleController",
                "expandStackAndSelectBubble", "notify.bubble");
        count += hookNamed(context, loader, "com.android.wm.shell.bubbles.BubbleController",
                "expandStackAndSelectBubble", "notify.bubble");
        count += hookNamed(context, loader,
                "com.android.systemui.statusbar.phone.StatusBarNotificationActivityStarter",
                "launchFullScreenIntent", "notify.full_screen");
        return count;
    }

    private static int hookAppUi(YHostedTargetContext context, ClassLoader loader) {
        int count = 0;
        for (Method method : Toast.class.getDeclaredMethods()) {
            if ("show".equals(method.getName()) && method.getParameterCount() == 0) {
                try {
                    method.setAccessible(true);
                    context.hook(method, 0, call -> {
                        Object result = call.proceed();
                        emit(context, "notify.toast");
                        return result;
                    });
                    count++;
                } catch (Throwable ignored) { }
            }
        }
        count += hookNamed(context, null, Dialog.class.getName(), "show", "notify.dialog");
        count += hookNamed(context, null, PopupWindow.class.getName(), "showAsDropDown", "notify.popup");
        count += hookNamed(context, null, PopupWindow.class.getName(), "showAtLocation", "notify.popup");
        count += hookNamed(context, loader, "com.google.android.material.snackbar.Snackbar", "show", "notify.snackbar");
        return count;
    }

    private static int hookNamed(YHostedTargetContext context, ClassLoader loader,
                                 String className, String methodName, String code) {
        Class<?> type = load(loader, className);
        if (type == null) return 0;
        int count = 0;
        for (Method method : type.getDeclaredMethods()) {
            if (!methodName.equals(method.getName()) || Modifier.isStatic(method.getModifiers())) continue;
            try {
                method.setAccessible(true);
                context.hook(method, 0, call -> {
                    Object result = call.proceed();
                    emit(context, code);
                    return result;
                });
                count++;
            } catch (Throwable ignored) { }
        }
        return count;
    }

    private static Object defaultReturn(Class<?> type) {
        if (!type.isPrimitive() || type == void.class) return null;
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        if (type == short.class) return (short) 0;
        if (type == byte.class) return (byte) 0;
        if (type == char.class) return (char) 0;
        return null;
    }

    private static Class<?> load(ClassLoader loader, String name) {
        try { return Class.forName(name, false, loader == null ? NotifyTarget.class.getClassLoader() : loader); }
        catch (Throwable ignored) { return null; }
    }

    private static synchronized void emit(YHostedTargetContext context, String code) {
        long now = System.currentTimeMillis();
        Long previous = RECENT.get(code);
        if (RECENT.size() > 64) RECENT.clear();
        if (previous != null && now - previous < DEDUPE_MS) return;
        RECENT.put(code, now);
        context.event(code);
        try {
            String pkg = context.targetPackage() == null ? "" : context.targetPackage();
            android.util.Log.i("YNotifyTrace", "{\"pkg\":\"" + pkg + "\",\"code\":\"" + code + "\",\"ts\":" + now + "}");
        } catch (Throwable ignored) { }
    }
}
