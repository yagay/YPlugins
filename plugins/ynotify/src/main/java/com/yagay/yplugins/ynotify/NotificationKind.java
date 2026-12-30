package com.yagay.yplugins.ynotify;

/** Notification kind classification ported from the YSuite YNotify NotificationKindClassifier. */
final class NotificationKind {
    private NotificationKind() {}

    static String classify(String category, boolean ongoing, boolean redacted, String event) {
        if ("call".equals(category)) return "call";
        if ("alarm".equals(category)) return "alarm";
        if ("transport".equals(category)) return "media";
        if ("progress".equals(category)) return "progress";
        if ("msg".equals(category)) return "message";
        if ("system".equals(category) || "status".equals(category) || "service".equals(category)) return "system";
        if (ongoing) return "ongoing";
        if ("removed".equals(event)) return "removed";
        if (redacted) return "redacted";
        return "standard";
    }

    static boolean matches(String filter, String kind) {
        return filter == null || filter.isEmpty() || "all".equals(filter) || filter.equals(kind);
    }
}
