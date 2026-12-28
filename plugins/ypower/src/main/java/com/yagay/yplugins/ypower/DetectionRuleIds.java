package com.yagay.yplugins.ypower;

import java.util.Locale;

/** Pure detection rule classifier ported from YSuite origin/main YPower. */
public final class DetectionRuleIds {
    private DetectionRuleIds() {}

    public static final String UNKNOWN = "UNKNOWN";
    public static final String ROOT_FILE_SU = "ROOT_FILE_SU";
    public static final String ROOT_FILE_MAGISK = "ROOT_FILE_MAGISK";
    public static final String ROOT_FILE_KERNELSU = "ROOT_FILE_KERNELSU";
    public static final String ROOT_FILE_APATCH = "ROOT_FILE_APATCH";
    public static final String ROOT_DATA_ADB = "ROOT_DATA_ADB";
    public static final String HOOK_PROC_MAPS = "HOOK_PROC_MAPS";
    public static final String DEBUG_PROC_STATUS = "DEBUG_PROC_STATUS";
    public static final String MOUNT_PROC_MOUNT = "MOUNT_PROC_MOUNT";
    public static final String MEMORY_SMAPS_QUERY = "MEMORY_SMAPS_QUERY";
    public static final String MEMORY_FD_QUERY = "MEMORY_FD_QUERY";
    public static final String MEMORY_TASK_QUERY = "MEMORY_TASK_QUERY";
    public static final String KERNEL_PROC_VERSION = "KERNEL_PROC_VERSION";
    public static final String KERNEL_CMDLINE_QUERY = "KERNEL_CMDLINE_QUERY";
    public static final String KERNEL_OSRELEASE_QUERY = "KERNEL_OSRELEASE_QUERY";
    public static final String KERNEL_SYS_VERSION_QUERY = "KERNEL_SYS_VERSION_QUERY";
    public static final String KERNEL_KPTR_QUERY = "KERNEL_KPTR_QUERY";
    public static final String SELINUX_ACCESS_PROBE = "SELINUX_ACCESS_PROBE";
    public static final String SELINUX_STATUS_SEQNO = "SELINUX_STATUS_SEQNO";
    public static final String SELINUX_POLICYLOAD_QUERY = "SELINUX_POLICYLOAD_QUERY";
    public static final String SELINUX_ENFORCE_READ = "SELINUX_ENFORCE_READ";
    public static final String SELINUX_CONTEXT_READ = "SELINUX_CONTEXT_READ";
    public static final String SELINUX_POLICY_READ = "SELINUX_POLICY_READ";
    public static final String PACKAGE_MAGISK = "PACKAGE_MAGISK";
    public static final String PACKAGE_KERNELSU = "PACKAGE_KERNELSU";
    public static final String PACKAGE_APATCH = "PACKAGE_APATCH";
    public static final String PACKAGE_LSPOSED = "PACKAGE_LSPOSED";
    public static final String PACKAGE_XPOSED = "PACKAGE_XPOSED";
    public static final String PACKAGE_FRIDA = "PACKAGE_FRIDA";
    public static final String PACKAGE_SHIZUKU = "PACKAGE_SHIZUKU";
    public static final String PACKAGE_HMA = "PACKAGE_HMA";
    public static final String PACKAGE_LSPATCH = "PACKAGE_LSPATCH";
    public static final String PACKAGE_TAICHI = "PACKAGE_TAICHI";
    public static final String PACKAGE_SUPERSU = "PACKAGE_SUPERSU";
    public static final String PACKAGE_KSU_NEXT = "PACKAGE_KSU_NEXT";
    public static final String PACKAGE_LUCKY_PATCHER = "PACKAGE_LUCKY_PATCHER";
    public static final String PACKAGE_MT_MANAGER = "PACKAGE_MT_MANAGER";
    public static final String PACKAGE_QAUXILIARY = "PACKAGE_QAUXILIARY";
    public static final String PACKAGE_HYPERCEILER = "PACKAGE_HYPERCEILER";
    public static final String PACKAGE_THANOX = "PACKAGE_THANOX";
    public static final String PACKAGE_SHORTX = "PACKAGE_SHORTX";
    public static final String PACKAGE_SCENE = "PACKAGE_SCENE";
    public static final String PACKAGE_TERMUX = "PACKAGE_TERMUX";
    public static final String PACKAGE_ORBOT = "PACKAGE_ORBOT";
    public static final String PROP_VERIFIED_BOOT = "PROP_VERIFIED_BOOT";
    public static final String PROP_VBMETA_STATE = "PROP_VBMETA_STATE";
    public static final String PROP_FLASH_LOCKED = "PROP_FLASH_LOCKED";
    public static final String PROP_DEBUGGABLE = "PROP_DEBUGGABLE";
    public static final String PROP_SECURE = "PROP_SECURE";
    public static final String PROP_BUILD_TAGS = "PROP_BUILD_TAGS";
    public static final String PROP_BUILD_TYPE = "PROP_BUILD_TYPE";
    public static final String PROP_GENERIC = "PROP_GENERIC";
    public static final String CMD_SU = "CMD_SU";
    public static final String CMD_GETPROP = "CMD_GETPROP";
    public static final String CMD_MOUNT = "CMD_MOUNT";
    public static final String CMD_SELINUX = "CMD_SELINUX";

    public static String forPath(String value) {
        String s = lower(value);
        if (s.contains("magisk")) return ROOT_FILE_MAGISK;
        if (s.contains("kernelsu") || s.contains("/data/adb/ksu")) return ROOT_FILE_KERNELSU;
        if (s.contains("apatch") || s.contains("/data/adb/ap")) return ROOT_FILE_APATCH;
        if (s.endsWith("/su") || s.contains("/system/bin/su") || s.contains("/system/xbin/su") || s.equals("/sbin/su")) {
            return ROOT_FILE_SU;
        }
        if (s.contains("/proc/self/smaps")) return MEMORY_SMAPS_QUERY;
        if (s.contains("/proc/self/maps")) return HOOK_PROC_MAPS;
        if (s.contains("/proc/self/status")) return DEBUG_PROC_STATUS;
        if (s.contains("/proc/self/fd") || s.matches(".*/proc/[0-9]+/fd(/.*)?")) return MEMORY_FD_QUERY;
        if (s.contains("/proc/self/task") || s.matches(".*/proc/[0-9]+/task(/.*)?")) return MEMORY_TASK_QUERY;
        if (s.equals("/proc/version")) return KERNEL_PROC_VERSION;
        if (s.equals("/proc/cmdline")) return KERNEL_CMDLINE_QUERY;
        if (s.equals("/proc/sys/kernel/osrelease")) return KERNEL_OSRELEASE_QUERY;
        if (s.equals("/proc/sys/kernel/version")) return KERNEL_SYS_VERSION_QUERY;
        if (s.equals("/proc/sys/kernel/kptr_restrict")) return KERNEL_KPTR_QUERY;
        if (s.equals("/sys/fs/selinux/access")) return SELINUX_ACCESS_PROBE;
        if (s.equals("/sys/fs/selinux/status")) return SELINUX_STATUS_SEQNO;
        if (s.equals("/sys/fs/selinux/policyload")) return SELINUX_POLICYLOAD_QUERY;
        if (s.equals("/sys/fs/selinux/enforce")) return SELINUX_ENFORCE_READ;
        if (s.equals("/proc/self/attr/current")) return SELINUX_CONTEXT_READ;
        if (s.startsWith("/sys/fs/selinux/")) return SELINUX_POLICY_READ;
        if (s.contains("mountinfo") || s.contains("/proc/mount")) return MOUNT_PROC_MOUNT;
        if (s.contains("/data/adb")) return ROOT_DATA_ADB;
        return UNKNOWN;
    }

    public static String forPackage(String value) {
        String s = lower(value);
        if (s.contains("com.topjohnwu.magisk") || s.contains("io.github.vvb2060.magisk") || s.contains("magisk")) return PACKAGE_MAGISK;
        if (s.contains("com.rifsxd.ksunext")) return PACKAGE_KSU_NEXT;
        if (s.contains("kernelsu") || s.contains("ksunext")) return PACKAGE_KERNELSU;
        if (s.contains("apatch")) return PACKAGE_APATCH;
        if (s.contains("org.lsposed.lspatch") || s.contains("lspatch")) return PACKAGE_LSPATCH;
        if (s.contains("lsposed")) return PACKAGE_LSPOSED;
        if (s.contains("xposed")) return PACKAGE_XPOSED;
        if (s.contains("frida")) return PACKAGE_FRIDA;
        if (s.contains("shizuku")) return PACKAGE_SHIZUKU;
        if (s.contains("com.tsng.hidemyapplist") || s.contains("com.tsng.pzyhrx.hma") || s.contains("hidemyapplist")) return PACKAGE_HMA;
        if (s.contains("me.weishu.exp")) return PACKAGE_TAICHI;
        if (s.contains("eu.chainfire.supersu") || s.contains("supersu") || s.contains("com.noshufou.android.su") || s.contains("com.koushikdutta.superuser")) return PACKAGE_SUPERSU;
        if (s.contains("lucky.patcher") || s.contains("com.chelpus.lackypatch") || s.contains("inappbillingservice.luck")) return PACKAGE_LUCKY_PATCHER;
        if (s.contains("bin.mt.termex")) return PACKAGE_MT_MANAGER;
        if (s.contains("io.github.qauxv")) return PACKAGE_QAUXILIARY;
        if (s.contains("com.sevtinge.hyperceiler")) return PACKAGE_HYPERCEILER;
        if (s.contains("github.tornaco.android.thanos")) return PACKAGE_THANOX;
        if (s.contains("tornaco.apps.shortx")) return PACKAGE_SHORTX;
        if (s.contains("com.omarea.vtools")) return PACKAGE_SCENE;
        if (s.contains("com.termux")) return PACKAGE_TERMUX;
        if (s.contains("org.torproject.android") || s.contains("orbot")) return PACKAGE_ORBOT;
        return UNKNOWN;
    }

    public static String forProperty(String value) {
        String s = lower(value);
        if (s.contains("verifiedbootstate")) return PROP_VERIFIED_BOOT;
        if (s.contains("vbmeta.device_state")) return PROP_VBMETA_STATE;
        if (s.contains("flash.locked")) return PROP_FLASH_LOCKED;
        if (s.contains("ro.debuggable")) return PROP_DEBUGGABLE;
        if (s.contains("ro.secure")) return PROP_SECURE;
        if (s.contains("ro.build.tags")) return PROP_BUILD_TAGS;
        if (s.contains("ro.build.type")) return PROP_BUILD_TYPE;
        return PROP_GENERIC;
    }

    public static String forCommand(String value) {
        String s = lower(value);
        if (s.contains("which su") || s.matches(".*(^|\\s|/)su(\\s|$).*")) return CMD_SU;
        if (s.contains("getprop")) return CMD_GETPROP;
        if (s.contains("mount")) return CMD_MOUNT;
        if (s.contains("getenforce")) return CMD_SELINUX;
        return UNKNOWN;
    }

    public static boolean propertyValueLooksMatched(String ruleId, String result) {
        String s = lower(result).trim();
        return switch (ruleId) {
            case PROP_VERIFIED_BOOT -> !s.isEmpty() && !"green".equals(s);
            case PROP_VBMETA_STATE -> "unlocked".equals(s) || "orange".equals(s);
            case PROP_FLASH_LOCKED -> "0".equals(s) || "false".equals(s);
            case PROP_DEBUGGABLE -> "1".equals(s) || "true".equals(s);
            case PROP_SECURE -> "0".equals(s) || "false".equals(s);
            case PROP_BUILD_TAGS -> s.contains("test-keys");
            default -> false;
        };
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }
}
