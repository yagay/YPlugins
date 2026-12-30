package com.yagay.yplugins.ydiag;

import java.util.Locale;

/** Issue rules ported from the YSuite YDiag IssueDetector; pure Java so they can be unit tested. */
final class IssueDetector {
    record Issue(long timestamp, String severity, String category, String title, String detail) {}

    private IssueDetector() {}

    static Issue detect(String line, long timestamp) {
        if (line == null || line.isEmpty()) return null;
        String lower = line.toLowerCase(Locale.ROOT);
        String severity;
        String category;
        String title;
        if (lower.contains("fatal exception")) {
            severity = "FATAL"; category = "crash"; title = "Java crash";
        } else if (lower.contains("fatal signal 11") || lower.contains("sigsegv")) {
            severity = "FATAL"; category = "native"; title = "Native SIGSEGV";
        } else if (lower.contains("fatal signal 6") || lower.contains("sigabrt")) {
            severity = "FATAL"; category = "native"; title = "Native SIGABRT";
        } else if (lower.contains("anr in ")) {
            severity = "ERROR"; category = "anr"; title = "ANR";
        } else if (lower.contains("outofmemoryerror")) {
            severity = "FATAL"; category = "memory"; title = "OutOfMemoryError";
        } else if (lower.contains("transactiontoolargeexception")) {
            severity = "ERROR"; category = "binder"; title = "TransactionTooLargeException";
        } else if (lower.contains("deadobjectexception")) {
            severity = "ERROR"; category = "binder"; title = "DeadObjectException";
        } else if (lower.contains("securityexception")) {
            severity = "ERROR"; category = "permission"; title = "SecurityException";
        } else if (lower.contains("avc: denied")) {
            severity = "WARNING"; category = "selinux"; title = "SELinux denial";
        } else if (lower.contains("renderer process") && (lower.contains("gone") || lower.contains("crash"))) {
            severity = "ERROR"; category = "webview"; title = "WebView renderer gone";
        } else if (lower.contains("nosuchmethod") || lower.contains("no such method")) {
            severity = "ERROR"; category = "hook"; title = "NoSuchMethodError";
        } else if (lower.contains("classnotfoundexception")) {
            severity = "ERROR"; category = "hook"; title = "ClassNotFoundException";
        } else if (lower.contains("ydiag.hook") && (lower.contains("hook_failed") || lower.contains("error="))) {
            severity = "ERROR"; category = "hook"; title = "YDiag hook failure";
        } else {
            return null;
        }
        return new Issue(timestamp, severity, category, title, line.length() > 4000 ? line.substring(0, 4000) : line);
    }
}
