package com.yagay.yplugins.yfloat;

import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetPlugin;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;

/**
 * Hosted system_server entry for YFloat, ported from the YSuite SecureScreenshotHook.
 * Never removes a window/surface secure flag: only changes system screenshot capture arguments
 * while a short user-armed lease (config "until" epoch millis) is active.
 */
public final class FloatTarget implements YHostedTargetPlugin {
    @Override
    public void attach(YHostedTargetContext context) {
        Map<String, String> config = context.config();
        if (!"true".equals(config.get("enabled"))) {
            context.event("float_disabled");
            return;
        }
        if (!"true".equals(config.get("secure.capture"))) {
            context.event("float_ready");
            return;
        }
        int hooks = 0;
        try {
            hooks += installCaptureArgsHook(context, "android.window.ScreenCaptureInternal",
                    "android.window.ScreenCaptureInternal$CaptureArgs", "mSecureContentPolicy", true);
        } catch (Throwable ignored) {
        }
        if (hooks == 0) {
            try {
                hooks += installCaptureArgsHook(context, "android.window.ScreenCapture",
                        "android.window.ScreenCapture$CaptureArgs", "mCaptureSecureLayers", false);
            } catch (Throwable ignored) {
            }
        }
        installWindowStateHook(context);
        context.event(hooks > 0 ? "float_secure_capture_ready" : "float_secure_capture_skipped");
    }

    private static boolean leaseActive(YHostedTargetContext context) {
        try {
            String raw = context.config().get("until");
            if (raw == null) return false;
            long until = Long.parseLong(raw.trim());
            long now = System.currentTimeMillis();
            return until > now && until - now <= 120_000L;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static int installCaptureArgsHook(YHostedTargetContext context, String captureClassName,
                                              String argsClassName, String secureFieldName, boolean integerPolicy) throws Exception {
        ClassLoader loader = context.targetLoader();
        Class<?> captureClass = Class.forName(captureClassName, false, loader);
        Class<?> argsClass = Class.forName(argsClassName, false, loader);
        Field secureField = argsClass.getDeclaredField(secureFieldName);
        secureField.setAccessible(true);
        int installed = 0;
        for (Method method : captureClass.getDeclaredMethods()) {
            String name = method.getName();
            if (!"nativeCaptureDisplay".equals(name) && !"nativeCaptureLayers".equals(name)) continue;
            try {
                method.setAccessible(true);
                context.hook(method, 0, call -> {
                    if (!leaseActive(context)) return call.proceed();
                    Object captureArgs = call.arguments().isEmpty() ? null : call.arguments().get(0);
                    if (captureArgs != null && argsClass.isInstance(captureArgs)) {
                        try {
                            if (integerPolicy) secureField.setInt(captureArgs, 1);
                            else secureField.setBoolean(captureArgs, true);
                            context.event("secure_capture_leased");
                        } catch (Throwable ignored) {
                        }
                    }
                    return call.proceed();
                });
                installed++;
            } catch (Throwable ignored) {
            }
        }
        return installed;
    }

    /** WindowState.isSecureLocked returns false only during the short lease, never during surface setup. */
    private static void installWindowStateHook(YHostedTargetContext context) {
        try {
            Class<?> windowState = Class.forName("com.android.server.wm.WindowState", false, context.targetLoader());
            Method isSecureLocked = windowState.getDeclaredMethod("isSecureLocked");
            isSecureLocked.setAccessible(true);
            context.hook(isSecureLocked, 0, call -> {
                if (!leaseActive(context) || isSurfaceSecuritySetupCall()) return call.proceed();
                return false;
            });
        } catch (Throwable ignored) {
        }
    }

    private static boolean isSurfaceSecuritySetupCall() {
        for (StackTraceElement frame : new Throwable().getStackTrace()) {
            String method = frame.getMethodName();
            if (!"setInitialSurfaceControlProperties".equals(method) && !"createSurfaceLocked".equals(method)) continue;
            String clazz = frame.getClassName();
            if (clazz != null && clazz.startsWith("com.android.server.wm.")) return true;
        }
        return false;
    }
}
