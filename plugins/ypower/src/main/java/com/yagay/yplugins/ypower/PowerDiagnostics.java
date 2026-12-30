package com.yagay.yplugins.ypower;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Debug;
import com.yagay.common.services.hosted.YHostedServices;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** On-device static environment diagnostics ported from YSuite YPower's rule catalog. */
public final class PowerDiagnostics {
    public record Rule(String id, String category, String titleZh, String titleEn, String descZh, String descEn) {}
    public record Finding(String ruleId, String category, String status, String evidence) {}

    private static final List<Rule> CATALOG = List.of(
        new Rule("ROOT_FILE_SU", "root", "su 二进制文件", "su binary", "检测 /system/bin/su、/system/xbin/su、/sbin/su 等路径", "Checks /system/bin/su, /system/xbin/su, /sbin/su paths"),
        new Rule("ROOT_FILE_MAGISK", "root", "Magisk 文件痕迹", "Magisk files", "检测 magisk 相关文件与挂载路径", "Detects magisk files and mount paths"),
        new Rule("ROOT_FILE_KERNELSU", "root", "KernelSU 文件痕迹", "KernelSU files", "检测 kernelsu / /data/adb/ksu 路径", "Detects kernelsu / /data/adb/ksu paths"),
        new Rule("ROOT_FILE_APATCH", "root", "APatch 文件痕迹", "APatch files", "检测 apatch / /data/adb/ap 路径", "Detects apatch / /data/adb/ap paths"),
        new Rule("ROOT_DATA_ADB", "mount", "/data/adb 目录", "/data/adb directory", "检测 /data/adb 目录是否存在", "Checks whether /data/adb exists"),
        new Rule("HOOK_PROC_MAPS", "hook", "Hook 框架映射", "Hook framework maps", "检测 /proc/self/maps 中的 LSPosed/ByteHook/ShadowHook 映射", "Detects LSPosed/ByteHook/ShadowHook maps"),
        new Rule("DEBUG_PROC_STATUS", "debugger", "调试器状态", "Debugger status", "检测 /proc/self/status 的 TracerPid 与调试器连接", "Checks TracerPid and debugger connection"),
        new Rule("MOUNT_PROC_MOUNT", "mount", "挂载表异常", "Mount table", "检测 /proc/mounts 中 overlay/magisk 挂载", "Detects overlay/magisk mounts in /proc/mounts"),
        new Rule("SELINUX_ENFORCE_READ", "selinux", "SELinux 强制状态", "SELinux enforce", "读取 /sys/fs/selinux/enforce", "Reads /sys/fs/selinux/enforce"),
        new Rule("SELINUX_ACCESS_PROBE", "selinux", "SELinux 访问探测", "SELinux access probe", "检测 /sys/fs/selinux/access 探测", "Detects /sys/fs/selinux/access probes"),
        new Rule("PACKAGE_MAGISK", "package", "Magisk 应用", "Magisk app", "检测已安装的 Magisk 管理器", "Detects installed Magisk manager"),
        new Rule("PACKAGE_KERNELSU", "package", "KernelSU 应用", "KernelSU app", "检测已安装的 KernelSU / KSU Next", "Detects installed KernelSU / KSU Next"),
        new Rule("PACKAGE_APATCH", "package", "APatch 应用", "APatch app", "检测已安装的 APatch", "Detects installed APatch"),
        new Rule("PACKAGE_LSPOSED", "package", "LSPosed 管理器", "LSPosed manager", "检测已安装的 LSPosed", "Detects installed LSPosed"),
        new Rule("PACKAGE_XPOSED", "package", "Xposed 管理器", "Xposed manager", "检测已安装的 Xposed", "Detects installed Xposed"),
        new Rule("PACKAGE_FRIDA", "package", "Frida", "Frida", "检测已安装的 Frida 相关应用", "Detects installed Frida packages"),
        new Rule("PACKAGE_SHIZUKU", "package", "Shizuku", "Shizuku", "检测已安装的 Shizuku", "Detects installed Shizuku"),
        new Rule("PACKAGE_HMA", "package", "Hide My Applist", "Hide My Applist", "检测 Hide My Applist 应用", "Detects Hide My Applist"),
        new Rule("PACKAGE_LSPATCH", "package", "LSPatch", "LSPatch", "检测 LSPatch", "Detects LSPatch"),
        new Rule("PACKAGE_TAICHI", "package", "太极", "TaiChi", "检测太极应用", "Detects TaiChi"),
        new Rule("PACKAGE_SUPERSU", "package", "SuperSU", "SuperSU", "检测 SuperSU 类应用", "Detects SuperSU-like apps"),
        new Rule("PACKAGE_LUCKY_PATCHER", "package", "幸运破解器", "Lucky Patcher", "检测 Lucky Patcher", "Detects Lucky Patcher"),
        new Rule("PACKAGE_MT_MANAGER", "package", "MT 管理器", "MT Manager", "检测 MT 管理器", "Detects MT Manager"),
        new Rule("PACKAGE_QAUXILIARY", "package", "QAuxiliary", "QAuxiliary", "检测 QAuxiliary 模块", "Detects QAuxiliary"),
        new Rule("PACKAGE_HYPERCEILER", "package", "HyperCeiler", "HyperCeiler", "检测 HyperCeiler 模块", "Detects HyperCeiler"),
        new Rule("PACKAGE_THANOX", "package", "Thanox", "Thanox", "检测 Thanox", "Detects Thanox"),
        new Rule("PACKAGE_SHORTX", "package", "ShortX", "ShortX", "检测 ShortX", "Detects ShortX"),
        new Rule("PACKAGE_SCENE", "package", "Scene", "Scene", "检测 Scene 工具", "Detects Scene"),
        new Rule("PACKAGE_TERMUX", "package", "Termux", "Termux", "检测 Termux", "Detects Termux"),
        new Rule("PACKAGE_ORBOT", "package", "Orbot", "Orbot", "检测 Orbot", "Detects Orbot"),
        new Rule("PROP_VERIFIED_BOOT", "property", "Verified Boot 状态", "Verified Boot state", "读取 ro.boot.verifiedbootstate", "Reads ro.boot.verifiedbootstate"),
        new Rule("PROP_VBMETA_STATE", "property", "vbmeta 设备状态", "vbmeta device state", "读取 ro.boot.vbmeta.device_state", "Reads ro.boot.vbmeta.device_state"),
        new Rule("PROP_FLASH_LOCKED", "property", "Bootloader 锁状态", "Bootloader lock", "读取 ro.boot.flash.locked", "Reads ro.boot.flash.locked"),
        new Rule("PROP_DEBUGGABLE", "property", "可调试构建", "Debuggable build", "读取 ro.debuggable", "Reads ro.debuggable"),
        new Rule("PROP_SECURE", "property", "安全构建标志", "Secure build flag", "读取 ro.secure", "Reads ro.secure"),
        new Rule("PROP_BUILD_TAGS", "property", "构建标签", "Build tags", "读取 ro.build.tags（test-keys）", "Reads ro.build.tags (test-keys)"),
        new Rule("PROP_BUILD_TYPE", "property", "构建类型", "Build type", "读取 ro.build.type", "Reads ro.build.type"),
        new Rule("CMD_SU", "command", "su 命令", "su command", "检测 which su / 命令执行", "Detects which su / command execution"),
        new Rule("CMD_GETPROP", "command", "getprop 命令", "getprop command", "检测 getprop 调用", "Detects getprop calls"),
        new Rule("CMD_MOUNT", "command", "mount 命令", "mount command", "检测 mount 调用", "Detects mount calls"),
        new Rule("CMD_SELINUX", "command", "getenforce 命令", "getenforce command", "检测 getenforce 调用", "Detects getenforce calls"),
        new Rule("NATIVE_UNIX_SOCKET_CONNECT", "native", "Unix Socket 连接", "Unix socket connect", "检测原生层 Unix Socket 连接", "Detects native Unix socket connects"),
        new Rule("BINDER_DESCRIPTOR_QUERY", "binder", "Binder 描述符查询", "Binder descriptor query", "检测 Binder 服务描述符枚举", "Detects binder descriptor enumeration"),
        new Rule("STATIC_DEX_ROOT_REF", "static", "静态 Root 引用", "Static root reference", "DEX 中 Root 相关字符串引用", "Root-related strings in DEX"),
        new Rule("STATIC_DEX_DEBUG_REF", "static", "静态调试引用", "Static debug reference", "DEX 中调试检测引用", "Debug-detection references in DEX"),
        new Rule("STATIC_DEX_INTEGRITY_REF", "static", "静态完整性引用", "Static integrity reference", "DEX 中完整性/签名校验引用", "Integrity/signature checks in DEX"),
        new Rule("VIRTUALIZATION_FLOW", "virtualization", "虚拟化环境流", "Virtualization flow", "应用虚拟化环境特征", "App virtualization characteristics"),
        new Rule("NETWORK_ENVIRONMENT_FLOW", "network", "网络环境流", "Network environment flow", "网络环境探测特征", "Network environment probing"),
        new Rule("UNIX_SOCKET_FLOW", "native", "Unix Socket 流", "Unix socket flow", "Unix Socket 行为关联", "Unix socket behavior correlation")
    );

    private PowerDiagnostics() {}

    public static List<Rule> catalog() { return CATALOG; }

    public static Map<String, Integer> categoryCounts() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Rule rule : CATALOG) counts.merge(rule.category(), 1, Integer::sum);
        return counts;
    }

    public static List<Rule> rulesFor(String category) {
        List<Rule> out = new ArrayList<>();
        for (Rule rule : CATALOG) if (rule.category().equals(category)) out.add(rule);
        return out;
    }

    public static Rule rule(String id) {
        for (Rule rule : CATALOG) if (rule.id().equals(id)) return rule;
        return null;
    }

    public static List<Finding> run(Context context, YHostedServices services, boolean rootAuthorized) {
        List<Finding> findings = new ArrayList<>();
        findings.addAll(packageScan(context));
        findings.addAll(propertyChecks(services, rootAuthorized));
        findings.addAll(fileChecks(services, rootAuthorized));
        findings.addAll(selinuxCheck(services, rootAuthorized));
        findings.add(debuggerCheck());
        return findings;
    }

    private static List<Finding> packageScan(Context context) {
        Map<String, List<String>> hits = new LinkedHashMap<>();
        try {
            PackageManager pm = context.getPackageManager();
            for (var info : pm.getInstalledPackages(0)) {
                String rule = DetectionRuleIds.forPackage(info.packageName);
                if (!DetectionRuleIds.UNKNOWN.equals(rule)) {
                    hits.computeIfAbsent(rule, k -> new ArrayList<>()).add(info.packageName);
                }
            }
        } catch (Throwable ignored) {}
        List<Finding> out = new ArrayList<>();
        for (Rule rule : CATALOG) {
            if (!"package".equals(rule.category())) continue;
            List<String> packages = hits.get(rule.id());
            out.add(new Finding(rule.id(), rule.category(), packages == null || packages.isEmpty() ? "NOT_HIT" : "HIT",
                packages == null || packages.isEmpty() ? "" : String.join(", ", packages)));
        }
        return out;
    }

    private static List<Finding> propertyChecks(YHostedServices services, boolean rootAuthorized) {
        String[] keys = {"ro.boot.verifiedbootstate", "ro.boot.vbmeta.device_state", "ro.boot.flash.locked",
            "ro.debuggable", "ro.secure", "ro.build.tags", "ro.build.type"};
        Map<String, String> values = new LinkedHashMap<>();
        if (rootAuthorized) {
            StringBuilder script = new StringBuilder();
            for (String key : keys) script.append("getprop ").append(key).append("; ");
            try {
                var result = services.runRoot(script.toString().trim(), 8, 16 * 1024, false);
                if (result.ok()) {
                    String[] lines = result.output().split("\\r?\\n");
                    for (int i = 0; i < keys.length && i < lines.length; i++) values.put(keys[i], lines[i].trim());
                }
            } catch (RuntimeException ignored) {}
        }
        List<Finding> out = new ArrayList<>();
        for (String key : keys) {
            String ruleId = DetectionRuleIds.forProperty(key);
            String value = values.get(key);
            if (value == null) {
                out.add(new Finding(ruleId, "property", "UNKNOWN", rootAuthorized ? "property read failed" : "Root not authorized"));
            } else {
                boolean hit = DetectionRuleIds.propertyValueLooksMatched(ruleId, value);
                out.add(new Finding(ruleId, "property", hit ? "HIT" : "NOT_HIT", key + "=" + value));
            }
        }
        return out;
    }

    private static List<Finding> fileChecks(YHostedServices services, boolean rootAuthorized) {
        String[] paths = {"/system/bin/su", "/system/xbin/su", "/sbin/su", "/data/adb", "/data/adb/magisk", "/data/adb/ksu", "/data/adb/ap"};
        List<Finding> out = new ArrayList<>();
        if (!rootAuthorized) {
            for (String ruleId : new String[]{"ROOT_FILE_SU", "ROOT_FILE_MAGISK", "ROOT_FILE_KERNELSU", "ROOT_FILE_APATCH", "ROOT_DATA_ADB"}) {
                out.add(new Finding(ruleId, ruleId.equals("ROOT_DATA_ADB") ? "mount" : "root", "UNKNOWN", "Root not authorized"));
            }
            out.add(new Finding("MOUNT_PROC_MOUNT", "mount", "UNKNOWN", "Root not authorized"));
            return out;
        }
        Map<String, List<String>> found = new LinkedHashMap<>();
        StringBuilder script = new StringBuilder("ls -ld");
        for (String path : paths) script.append(' ').append(path);
        script.append(" 2>/dev/null; echo ---; cat /proc/mounts 2>/dev/null | grep -Ei 'magisk|overlay|kernelsu|apatch' | head -n 8");
        String mounts = "";
        try {
            var result = services.runRoot(script.toString(), 8, 32 * 1024, false);
            if (result.ok()) {
                String[] sections = result.output().split("---", 2);
                for (String line : sections[0].split("\\r?\\n")) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty()) continue;
                    for (String path : paths) {
                        if (trimmed.endsWith(" " + path) || trimmed.matches(".*\\s" + java.util.regex.Pattern.quote(path) + "$")) {
                            found.computeIfAbsent(path, k -> new ArrayList<>()).add(trimmed);
                        }
                    }
                }
                if (sections.length > 1) mounts = sections[1].trim();
            }
        } catch (RuntimeException ignored) {}
        String[] ruleIds = {"ROOT_FILE_SU", "ROOT_FILE_MAGISK", "ROOT_FILE_KERNELSU", "ROOT_FILE_APATCH", "ROOT_DATA_ADB"};
        for (String ruleId : ruleIds) {
            List<String> evidence = new ArrayList<>();
            for (String path : paths) {
                if (!DetectionRuleIds.forPath(path).equals(ruleId)) continue;
                List<String> lines = found.get(path);
                if (lines != null) evidence.addAll(lines);
            }
            out.add(new Finding(ruleId, ruleId.equals("ROOT_DATA_ADB") ? "mount" : "root",
                evidence.isEmpty() ? "NOT_HIT" : "HIT", String.join("; ", evidence)));
        }
        out.add(new Finding("MOUNT_PROC_MOUNT", "mount", mounts.isEmpty() ? "NOT_HIT" : "HIT",
            mounts.length() > 400 ? mounts.substring(0, 400) : mounts));
        return out;
    }

    private static List<Finding> selinuxCheck(YHostedServices services, boolean rootAuthorized) {
        List<Finding> out = new ArrayList<>();
        if (!rootAuthorized) {
            out.add(new Finding("SELINUX_ENFORCE_READ", "selinux", "UNKNOWN", "Root not authorized"));
            return out;
        }
        String value = "";
        try {
            var result = services.runRoot("getenforce", 6, 1024, false);
            if (result.ok()) value = result.output().trim();
        } catch (RuntimeException ignored) {}
        if (value.isEmpty()) out.add(new Finding("SELINUX_ENFORCE_READ", "selinux", "UNKNOWN", "getenforce failed"));
        else out.add(new Finding("SELINUX_ENFORCE_READ", "selinux",
            value.equalsIgnoreCase("Permissive") || value.equals("0") ? "HIT" : "NOT_HIT", "getenforce=" + value));
        return out;
    }

    private static Finding debuggerCheck() {
        boolean connected = Debug.isDebuggerConnected() || Debug.waitingForDebugger();
        return new Finding("DEBUG_PROC_STATUS", "debugger", connected ? "HIT" : "NOT_HIT",
            connected ? "debugger connected" : "no debugger attached");
    }

    public static JSONObject toJson(List<Finding> findings, Map<String, Integer> summary) throws Exception {
        var report = new JSONObject();
        report.put("generatedAt", System.currentTimeMillis());
        var array = new JSONArray();
        for (Finding finding : findings) {
            var item = new JSONObject();
            item.put("ruleId", finding.ruleId());
            item.put("category", finding.category());
            item.put("status", finding.status());
            item.put("evidence", finding.evidence());
            Rule rule = rule(finding.ruleId());
            if (rule != null) item.put("title", rule.titleZh());
            array.put(item);
        }
        report.put("findings", array);
        report.put("summary", new JSONObject(summary));
        return report;
    }

    public static Map<String, Integer> summarize(List<Finding> findings) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Finding finding : findings) counts.merge(finding.status(), 1, Integer::sum);
        return counts;
    }
}
