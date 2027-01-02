package com.yagay.yplugins.ydiag;

import com.yagay.common.services.hosted.YHostedServices;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Bounded root logcat and process snapshot collection. All privileged work goes through Common. */
final class LogcatCollector {
    record Parsed(long timestamp, Integer pid, String level, String tag, String message, String raw) {}

    private static final Pattern EPOCH = Pattern.compile(
            "^\\s*(\\d+\\.\\d+)\\s+(\\d+)\\s+(\\d+)\\s+([VDIWEF])\\s+([^:]+):\\s?(.*)$");
    static final int MAX_OUTPUT_BYTES = 512 * 1024;

    private LogcatCollector() {}

    static List<String> collect(YHostedServices services, boolean main, boolean crash, boolean events, int limit) {
        List<String> buffers = new ArrayList<>();
        if (main) { buffers.add("main"); buffers.add("system"); }
        if (crash) buffers.add("crash");
        if (events) buffers.add("events");
        if (buffers.isEmpty()) buffers.add("main");
        StringBuilder command = new StringBuilder("logcat -d -v epoch");
        for (String buffer : buffers) command.append(" -b ").append(buffer);
        command.append(" -t ").append(Math.max(1, Math.min(limit, 8000)));
        var result = services.runRoot(command.toString(), 12, MAX_OUTPUT_BYTES, false);
        if (!result.ok()) throw new IllegalStateException("logcat unavailable: " + result.status());
        List<String> lines = new ArrayList<>();
        for (String line : result.output().split("\\r?\\n")) if (!line.isBlank()) lines.add(line);
        return lines;
    }

    static Parsed parse(String line) {
        Matcher matcher = EPOCH.matcher(line);
        if (!matcher.matches()) return new Parsed(System.currentTimeMillis(), null, "I", "", line, line);
        long timestamp = (long) (Double.parseDouble(matcher.group(1)) * 1000.0);
        if (timestamp <= 0) timestamp = System.currentTimeMillis();
        Integer pid = null;
        try { pid = Integer.parseInt(matcher.group(2)); } catch (NumberFormatException ignored) {}
        return new Parsed(timestamp, pid, matcher.group(4), matcher.group(5).trim(), matcher.group(6), line);
    }

    /** pid -> process name from a bounded ps snapshot. */
    static Map<Integer, String> processes(YHostedServices services) {
        Map<Integer, String> out = new LinkedHashMap<>();
        try {
            var result = services.runRoot("ps -A -o PID,NAME", 6, 256 * 1024, false);
            if (!result.ok()) return out;
            for (String line : result.output().split("\\r?\\n")) {
                String[] parts = line.trim().split("\\s+", 2);
                if (parts.length != 2) continue;
                int pid;
                try { pid = Integer.parseInt(parts[0]); } catch (NumberFormatException ignored) { continue; }
                if (pid > 0) out.put(pid, parts[1]);
            }
        } catch (RuntimeException | LinkageError ignored) {
            // Root may be revoked between permission check and sampling; the caller reports the gap.
        }
        return out;
    }

    static String packageFor(Map<Integer, String> processes, Integer pid) {
        if (pid == null) return null;
        String name = processes.get(pid);
        if (name == null) return null;
        int split = name.indexOf(':');
        return split > 0 ? name.substring(0, split) : name;
    }

    static boolean relevant(Parsed parsed, List<String> targets, Map<Integer, String> processes) {
        if (targets.isEmpty()) return true;
        String pkg = packageFor(processes, parsed.pid);
        if (pkg != null && targets.contains(pkg)) return true;
        String combined = parsed.tag + " " + parsed.message;
        for (String target : targets) if (combined.contains(target)) return true;
        return false;
    }

    /** Strict PID -> package/process match used when "only monitored processes" is enabled. */
    static boolean relevantProcess(Parsed parsed, List<String> targets, Map<Integer, String> processes) {
        if (targets.isEmpty()) return true;
        if (parsed.pid() == null) return false;
        String name = processes.get(parsed.pid());
        if (name == null) return false;
        String pkg = packageFor(processes, parsed.pid());
        for (String target : targets) {
            if (target.equals(name) || target.equals(pkg)) return true;
        }
        return false;
    }

    /** Redact common sensitive tokens before storing or exporting live log lines. */
    static String redact(String line) {
        if (line == null || line.isEmpty()) return line;
        String out = line;
        out = out.replaceAll("(?i)(https?|ftp|ws|wss)://[^\\s\"']+", "$1://[redacted]");
        out = out.replaceAll("(?i)[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}", "[email]");
        out = out.replaceAll("(?i)(bearer|token|password|passwd|secret|api[_-]?key|authorization)([=: ]+)[^\\s,;\"']+", "$1$2[redacted]");
        out = out.replaceAll("(?i)(/(?:data|storage|sdcard|mnt|system|vendor)/)[^\\s\"']+", "$1[path]");
        return out;
    }
}
