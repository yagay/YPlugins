package com.yagay.yplugins.ynfc;

import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetPlugin;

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

    @Override
    public void attach(YHostedTargetContext context) {
        Map<String, String> config = context.config();
        if (!"true".equals(config.get("enabled"))) {
            context.event("nfc_disabled");
            return;
        }
        if (NfcControlPolicy.Mode.HCE_ONLY != parseMode(config.get("mode"))) {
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
        Method compute = findCompute(service, params);
        if (compute != null) {
            try {
                compute.setAccessible(true);
                context.hook(compute, 0, call -> {
                    Object original = call.proceed();
                    if (original == null) return original;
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
