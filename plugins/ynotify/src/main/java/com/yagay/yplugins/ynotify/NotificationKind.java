package com.yagay.yplugins.ynotify;

/** Notification and UI-surface classification ported from the YSuite YNotify classifiers. */
final class NotificationKind {
    private NotificationKind() {}

    static String classify(String category, boolean ongoing, boolean redacted, String event,
                           boolean bubble, boolean fullscreen, boolean silent, boolean foregroundService,
                           boolean conversation, int progressMax, boolean progressIndeterminate,
                           boolean mediaSession) {
        if ("ui".equals(category)) return event == null || event.isEmpty() ? "other_ui" : event;
        if ("removed".equals(event)) return "removed";
        if (fullscreen) return "full_screen";
        if (bubble) return "bubble";
        if ("call".equals(category)) return "call";
        if ("alarm".equals(category)) return "alarm";
        if ("transport".equals(category) || mediaSession) return "media";
        if (progressMax > 0 || progressIndeterminate) return "progress";
        if (foregroundService) return "foreground_service";
        if ("msg".equals(category) || "message".equals(category) || conversation) return "message";
        if ("system".equals(category) || "status".equals(category) || "service".equals(category)) return "system";
        if (ongoing) return "ongoing";
        if (silent) return "silent";
        if (redacted) return "redacted";
        return "standard";
    }

    static String subtype(String kind, String category, String event, String title, String text, String channel, String actions) {
        String cat = category == null ? "" : category.toLowerCase(java.util.Locale.ROOT);
        String all = ((title == null ? "" : title) + " " + (text == null ? "" : text) + " " + (channel == null ? "" : channel) + " " + (actions == null ? "" : actions)).toLowerCase(java.util.Locale.ROOT);
        if ("ui".equals(cat) || event == null) return "other";
        if ("removed".equals(event)) return "removed";
        switch (cat) {
            case "missed_call": return "missed_call";
            case "call": return all.contains("missed") || all.contains("未接") ? "missed_call" : "call";
            case "voicemail": return "voicemail";
            case "email": return "email";
            case "social": return "social";
            case "event": return "event";
            case "reminder": return "reminder";
            case "navigation": return "navigation";
            case "location": return "location";
            case "workout": return "workout";
            case "stopwatch": return "stopwatch";
            case "service": return "service";
            case "status": return "status";
            case "error": case "err": return "error";
            case "promo": return "promo";
            case "recommendation": return "recommendation";
            default: break;
        }
        if (all.contains("voicemail") || all.contains("语音信箱")) return "voicemail";
        if (all.contains("missed call") || all.contains("未接来电")) return "missed_call";
        if (all.contains("gmail") || all.contains("email") || all.contains("邮件")) return "email";
        if (all.contains("navigation") || all.contains("导航") || all.contains("maps")) return "navigation";
        if (all.contains("workout") || all.contains("运动") || all.contains("健身")) return "workout";
        if (all.contains("stopwatch") || all.contains("秒表") || all.contains("计时")) return "stopwatch";
        if (all.contains("failed") || all.contains("error") || all.contains("错误") || all.contains("失败")) return "error";
        if (all.contains("promo") || all.contains("offer") || all.contains("优惠") || all.contains("促销") || all.contains("推荐") || all.contains("recommend")) return "recommendation";
        if (all.contains("social") || all.contains("社交") || all.contains("comment") || all.contains("评论")) return "social";
        if (all.contains("reminder") || all.contains("提醒") || all.contains("日程")) return "reminder";
        if (all.contains("location") || all.contains("定位")) return "location";
        if ("message".equals(kind) || "msg".equals(cat)) return "message";
        if ("call".equals(kind)) return "call";
        if ("alarm".equals(kind)) return "alarm";
        if ("media".equals(kind)) return "media";
        if ("progress".equals(kind)) return "progress";
        if ("system".equals(kind)) return "status";
        if ("foreground_service".equals(kind)) return "service";
        return "other";
    }

    static boolean matches(String filter, String kind) {
        return filter == null || filter.isEmpty() || "all".equals(filter) || filter.equals(kind);
    }
}
