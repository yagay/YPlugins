package com.yagay.yplugins.ydiag;

import com.yagay.common.services.hosted.YHostedServices;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Optional bounded root evidence collectors ported from YSuite YDiag EvidenceCollector. */
final class DiagnosticEvidence {
    private static final int MAX_PER_ENTRY = 48 * 1024;
    private static final int MAX_TOTAL = 192 * 1024;

    private DiagnosticEvidence() {}

    static Map<String, String> collect(YHostedServices services, List<String> targets, boolean rootAvailable,
                                       boolean process, boolean exitInfo, boolean anr, boolean tombstone,
                                       boolean memory, boolean selinux, boolean kernel, boolean lsposed) {
        Map<String, String> out = new LinkedHashMap<>();
        if (!rootAvailable) return out;
        int[] total = {0};
        if (process) {
            append(out, total, "process-snapshot", run(services, "ps -A -o PID,PPID,UID,RSS,NAME", 8));
        }
        if (lsposed) {
            append(out, total, "lsposed-status", run(services,
                "echo '=== LSPosed ==='; ls -ld /data/adb/lspd /data/adb/modules 2>/dev/null; "
                    + "for f in /data/adb/lspd/manager.apk /data/adb/lspd/config/modules_config.db; do [ -e \"$f\" ] && echo \"found $f\"; done; "
                    + "getprop ro.build.version.sdk", 8));
        }
        String pattern = targets.isEmpty() ? "" : String.join("|", targets.stream().map(DiagnosticEvidence::safeToken).filter(s -> !s.isEmpty()).toList());
        for (String pkg : targets.stream().limit(6).toList()) {
            if (!pkg.matches("[A-Za-z0-9_.]+")) continue;
            if (exitInfo) {
                append(out, total, "exit-info-" + pkg, run(services, "dumpsys activity exit-info " + pkg + " 2>/dev/null | head -n 400", 12));
            }
            if (memory) {
                append(out, total, "meminfo-" + pkg, run(services, "dumpsys meminfo " + pkg + " 2>/dev/null | head -n 300", 15));
            }
        }
        if (anr) {
            String command = "echo '=== /data/anr ==='; ls -lt /data/anr 2>/dev/null | head -n 20; "
                + (pattern.isEmpty() ? "" : "for f in /data/anr/*; do [ -f \"$f\" ] || continue; grep -Eq '" + pattern + "' \"$f\" 2>/dev/null && { echo; echo \"=== $f ===\"; head -n 300 \"$f\"; }; done");
            append(out, total, "anr", run(services, command, 20));
        }
        if (tombstone) {
            String command = "echo '=== /data/tombstones ==='; ls -lt /data/tombstones 2>/dev/null | head -n 20; "
                + (pattern.isEmpty() ? "" : "for f in /data/tombstones/tombstone_*; do [ -f \"$f\" ] || continue; grep -Eq '" + pattern + "' \"$f\" 2>/dev/null && { echo; echo \"=== $f ===\"; head -n 300 \"$f\"; }; done");
            append(out, total, "tombstones", run(services, command, 25));
        }
        if (kernel) {
            append(out, total, "kernel-dmesg", run(services, "dmesg 2>&1 | tail -n 1200", 15));
        }
        if (selinux) {
            append(out, total, "selinux-denials", run(services, "dmesg 2>&1 | grep -i 'avc: denied' | tail -n 800", 15));
        }
        return out;
    }

    private static String safeToken(String value) {
        return value == null ? "" : value.replaceAll("[^A-Za-z0-9_.]", "");
    }

    private static String run(YHostedServices services, String command, int timeoutSeconds) {
        try {
            var result = services.runRoot(command, timeoutSeconds, 128 * 1024, false);
            if (!result.ok()) return "collector status=" + result.status();
            return result.output();
        } catch (RuntimeException error) {
            return "collector failed: " + error.getClass().getSimpleName();
        }
    }

    private static void append(Map<String, String> out, int[] total, String name, String content) {
        if (content == null || content.isBlank() || total[0] >= MAX_TOTAL) return;
        int budget = Math.min(MAX_PER_ENTRY, MAX_TOTAL - total[0]);
        String bounded = content.length() > budget ? content.substring(0, budget) + "\n[truncated]" : content;
        out.put(name, bounded);
        total[0] += bounded.length();
    }
}
