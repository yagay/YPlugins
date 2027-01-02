package com.yagay.yplugins.ynfc;

import android.content.Context;
import android.nfc.Tag;
import android.util.Log;

import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetPlugin;

import org.json.JSONObject;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Opt-in com.android.nfc target entry for YNFC.
 *
 * Implements the HCE-only discovery policy through the hosted hook SDK:
 * structurally verified computeDiscoveryParameters and native discovery-driver
 * hooks replace NfcDiscoveryParameters with a field-identical copy whose tech
 * mask is zero. No libxposed, native NCI or vendor RF replay is used.
 */
public final class NfcTarget implements YHostedTargetPlugin {
    private static final String SERVICE = "com.android.nfc.NfcService";
    private static final String PARAMS = "com.android.nfc.NfcDiscoveryParameters";
    private static final String[] DRIVERS = {
            "com.android.nfc.dhimpl.NativeNfcManager",
            "com.android.nfc.dhimpl.NxpNativeNfcManager",
            "com.android.nfc.dhimpl.StNativeNfcManager",
            "com.android.nfc.dhimpl.TmsNativeNfcManager",
            "com.android.nfc.dhimpl.BrcmNativeNfcManager"
    };

    private final java.util.concurrent.atomic.AtomicReference<String> lastEmulatedUid = new java.util.concurrent.atomic.AtomicReference<>("");
    private volatile long lastEmulationAttemptAt = 0L;

    @Override
    public void attach(YHostedTargetContext context) {
        Map<String, String> config = context.config();
        if (!"true".equals(config.get("enabled"))) {
            context.event("nfc_disabled");
            return;
        }
        boolean hceOnly = NfcControlPolicy.Mode.HCE_ONLY == parseMode(config.get("mode"));
        boolean readMode = "true".equals(config.get("read.mode"));
        String emulateUid = config.getOrDefault("emulate.uid", "");
        if (!hceOnly && !readMode && emulateUid.isEmpty()) {
            context.event("nfc_normal");
            return;
        }
        if (!"com.android.nfc".equals(context.targetPackage())) {
            context.event("nfc_wrong_target");
            return;
        }
        ClassLoader loader = context.targetLoader();
        if (loader == null) {
            context.event("nfc_no_loader");
            return;
        }
        Class<?> service = null;
        Class<?> params = null;
        try {
            service = Class.forName(SERVICE, false, loader);
            params = Class.forName(PARAMS, false, loader);
        } catch (Throwable ignored) {
            context.event("nfc_types_missing");
            return;
        }
        int installed = 0;
        if (readMode) {
            installed += installTagReadHook(context);
        }
        if (!emulateUid.isEmpty()) {
            lastEmulatedUid.set("");
            trace(context, "emulation", "uid_pending", emulateUid, "UNVERIFIED");
        }
        Method compute = findCompute(service, params);
        if (compute != null) {
            try {
                compute.setAccessible(true);
                context.hook(compute, 0, call -> {
                    Object original = call.proceed();
                    if (original == null) return original;
                    if (emulateUid.length() > 0) {
                        maybeApplyEmulation(context, loader, call.receiver(), emulateUid);
                    }
                    if (!hceOnly) return original;
                    try {
                        Object updated = NfcPollingGuard.withoutPolling(original);
                        if (updated != original) context.event("nfc_polling_blocked");
                        return updated;
                    } catch (Throwable incompatible) {
                        context.event("nfc_incompatible_params");
                        return original;
                    }
                });
                installed++;
            } catch (Throwable ignored) {
                context.event("nfc_compute_hook_rejected");
            }
        }
        installed += installVendorNciObservation(context, loader);
        Map<String, Method> drivers = findDrivers(loader, params);
        for (Method driver : drivers.values()) {
            try {
                driver.setAccessible(true);
                context.hook(driver, 0, call -> {
                    List<Object> args = call.arguments();
                    Object original = args.isEmpty() ? null : args.get(0);
                    Object replacement = original;
                    if (original != null) {
                        try {
                            replacement = NfcPollingGuard.withoutPolling(original);
                        } catch (Throwable incompatible) {
                            context.event("nfc_driver_incompatible");
                            return call.proceed();
                        }
                    }
                    if (replacement == original) {
                        return call.proceed();
                    }
                    if (args.size() == 1) {
                        context.event("nfc_polling_blocked");
                        return call.proceed(new Object[]{replacement});
                    }
                    Object[] next = new Object[args.size()];
                    for (int i = 0; i < args.size(); i++) next[i] = args.get(i);
                    next[0] = replacement;
                    context.event("nfc_polling_blocked");
                    return call.proceed(next);
                });
                installed++;
            } catch (Throwable ignored) {
                context.event("nfc_driver_hook_rejected");
            }
        }
        if (installed == 0) {
            context.event("nfc_no_target");
        } else {
            context.event("nfc_ready");
        }
    }

    private static void trace(YHostedTargetContext context, String type, String event, String detail, String status) {
        try {
            JSONObject json = new JSONObject();
            json.put("ts", System.currentTimeMillis());
            json.put("type", type);
            json.put("event", event);
            json.put("detail", detail == null ? "" : detail);
            json.put("status", status == null ? "" : status);
            json.put("pid", android.os.Process.myPid());
            Log.i("YNfcTrace", json.toString());
        } catch (Throwable ignored) { }
        context.event(event);
    }

    private static String toHex(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        StringBuilder out = new StringBuilder();
        for (byte b : bytes) out.append(String.format("%02X", b & 0xFF));
        return out.toString();
    }

    private int installTagReadHook(YHostedTargetContext context) {
        int installed = 0;
        try {
            for (Constructor<?> constructor : Tag.class.getDeclaredConstructors()) {
                Class<?>[] types = constructor.getParameterTypes();
                if (types.length < 2 || types[0] != byte[].class) continue;
                try {
                    constructor.setAccessible(true);
                    context.hook(constructor, 0, call -> {
                        Object result = call.proceed();
                        try {
                            List<Object> args = call.arguments();
                            if (!args.isEmpty() && args.get(0) instanceof byte[] id) {
                                String tech = "";
                                if (args.size() > 1 && args.get(1) instanceof int[] techList) {
                                    StringBuilder builder = new StringBuilder();
                                    for (int value : techList) {
                                        if (builder.length() > 0) builder.append(',');
                                        builder.append(value);
                                    }
                                    tech = builder.toString();
                                }
                                trace(context, "read", "tag_discovered", toHex(id) + "|tech=" + tech, "READ");
                            }
                        } catch (Throwable ignored) { }
                        return result;
                    });
                    installed++;
                } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }
        return installed;
    }

    private void maybeApplyEmulation(YHostedTargetContext context, ClassLoader loader, Object service, String uidHex) {
        long now = System.currentTimeMillis();
        if (uidHex.equals(lastEmulatedUid.get()) && now - lastEmulationAttemptAt < 30_000L) return;
        if (now - lastEmulationAttemptAt < 3000L) return;
        lastEmulationAttemptAt = now;
        byte[] uid;
        try {
            String clean = uidHex.replace(":", "").replace(" ", "").trim();
            if (clean.isEmpty() || (clean.length() % 2) != 0) throw new IllegalArgumentException("odd hex");
            uid = new byte[clean.length() / 2];
            for (int i = 0; i < uid.length; i++) uid[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16);
        } catch (Throwable bad) {
            trace(context, "emulation", "uid_invalid", uidHex, "INVALID");
            lastEmulatedUid.set(uidHex);
            return;
        }
        Object host = null;
        try {
            if (service != null) {
                for (Field field : service.getClass().getDeclaredFields()) {
                    String typeName = field.getType().getName();
                    if (typeName.contains("NativeNfcManager") || typeName.contains("DeviceHost")) {
                        field.setAccessible(true);
                        host = field.get(service);
                        if (host != null) break;
                    }
                }
            }
        } catch (Throwable ignored) { }
        boolean invoked = false;
        String methodName = "";
        if (host != null) {
            for (Method method : host.getClass().getMethods()) {
                if (!"setNciConfig".equals(method.getName())) continue;
                Class<?>[] types = method.getParameterTypes();
                try {
                    if (types.length == 4 && types[0] == int.class && types[1] == byte[].class && types[2] == int.class && types[3] == boolean.class) {
                        method.invoke(host, 0x33, uid, uid.length, true);
                        invoked = true;
                        methodName = "setNciConfig(4)";
                        break;
                    } else if (types.length == 3 && types[0] == int.class && types[1] == byte[].class && types[2] == int.class) {
                        method.invoke(host, 0x33, uid, uid.length);
                        invoked = true;
                        methodName = "setNciConfig(3)";
                        break;
                    }
                } catch (Throwable ignored) { }
            }
        }
        lastEmulatedUid.set(uidHex);
        if (invoked) {
            trace(context, "emulation", "uid_apply_unverified", uidHex + "|" + methodName, "UNVERIFIED");
        } else {
            trace(context, "emulation", "uid_writer_unavailable", uidHex, "UNSUPPORTED");
        }
    }

    /** Read-only short-code observation of vendor NCI writes; never mutates NFC frames or UID. */
    private static int installVendorNciObservation(YHostedTargetContext context, ClassLoader loader) {
        int installed = 0;
        for (String name : DRIVERS) {
            try {
                Class<?> type = Class.forName(name, false, loader);
                for (Method method : type.getDeclaredMethods()) {
                    String code;
                    if ("sendVendorNciMessage".equals(method.getName())) code = "nfc_vendor_nci";
                    else if ("setNciConfig".equals(method.getName())) code = "nfc_config_write";
                    else continue;
                    try {
                        method.setAccessible(true);
                        context.hook(method, 0, call -> {
                            Object result = call.proceed();
                            context.event(code);
                            return result;
                        });
                        installed++;
                    } catch (Throwable ignored) {
                    }
                    if (installed >= 8) return installed;
                }
            } catch (Throwable ignored) {
            }
        }
        return installed;
    }

    private static NfcControlPolicy.Mode parseMode(String raw) {
        return "HCE_ONLY".equals(raw) ? NfcControlPolicy.Mode.HCE_ONLY : NfcControlPolicy.Mode.NORMAL;
    }

    private static Method findCompute(Class<?> service, Class<?> params) {
        if (service == null || params == null || !NfcPollingGuard.supportsType(params)) return null;
        Method strong = null;
        Method structural = null;
        int matches = 0;
        for (Method method : service.getDeclaredMethods()) {
            if (Modifier.isStatic(method.getModifiers())
                    || method.getParameterCount() != 1
                    || method.getParameterTypes()[0] != int.class
                    || method.getReturnType() != params) continue;
            matches++;
            structural = method;
            if ("computeDiscoveryParameters".equals(method.getName())) strong = method;
        }
        return strong != null ? strong : matches == 1 ? structural : null;
    }

    private static Map<String, Method> findDrivers(ClassLoader loader, Class<?> params) {
        Map<String, Method> result = new LinkedHashMap<>();
        if (params == null || !NfcPollingGuard.supportsType(params)) return result;
        for (String name : DRIVERS) {
            try {
                Class<?> type = Class.forName(name, false, loader);
                for (Method method : type.getDeclaredMethods()) {
                    if (!isDiscoveryDriver(method, params)) continue;
                    String fingerprint = method.getDeclaringClass().getName() + "#" + method.getName()
                            + java.util.Arrays.toString(method.getParameterTypes());
                    result.put(fingerprint, method);
                }
            } catch (Throwable ignored) {
                // Optional vendor driver must never fail NFC startup.
            }
        }
        return result;
    }

    private static boolean isDiscoveryDriver(Method method, Class<?> params) {
        if (method == null || params == null
                || Modifier.isStatic(method.getModifiers())
                || method.getReturnType() != void.class) return false;
        Class<?>[] args = method.getParameterTypes();
        if (args.length < 1 || args.length > 3 || args[0] != params) return false;
        for (int i = 1; i < args.length; i++) if (args[i] != boolean.class) return false;
        String name = method.getName();
        return "enableDiscovery".equals(name) || "setDiscovery".equals(name)
                || "configureDiscovery".equals(name);
    }
}
