package com.yagay.yplugins.ynotify;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Person;
import android.content.Context;
import android.os.Bundle;
import android.os.Parcelable;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import com.yagay.common.services.hosted.YHostedNotificationFeed;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Bounded, local-only extraction of full notification metadata for history rows. */
final class NotificationDetail {
    private static final int MAX_EXTRAS = 80;
    private static final int MAX_TEXT = 512;
    private static final int MAX_MESSAGES = 50;

    private NotificationDetail() {}

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder();
            for (byte b : digest) out.append(String.format("%02x", b));
            return out.toString();
        } catch (Exception e) { return ""; }
    }

    private static String limit(Object value, int max) {
        if (value == null) return "";
        String text = String.valueOf(value);
        return text.length() > max ? text.substring(0, max) : text;
    }

    private static StatusBarNotification findActive(Context app, YHostedNotificationFeed.Entry e) {
        try {
            NotificationManager manager = app.getSystemService(NotificationManager.class);
            if (manager == null) return null;
            StatusBarNotification[] active = manager.getActiveNotifications();
            if (active == null) return null;
            for (StatusBarNotification sbn : active) {
                if (sbn == null || sbn.getNotification() == null || sbn.getKey() == null) continue;
                if (!e.packageName().equals(sbn.getPackageName())) continue;
                if (e.keyDigest().equals(sha256(sbn.getKey()))) return sbn;
            }
            for (StatusBarNotification sbn : active) {
                if (sbn == null || sbn.getNotification() == null) continue;
                if (!e.packageName().equals(sbn.getPackageName())) continue;
                if (sbn.getPostTime() == e.postedAt()) return sbn;
            }
        } catch (Exception | LinkageError ignored) { }
        return null;
    }

    private static JSONArray actions(Notification n) {
        JSONArray out = new JSONArray();
        if (n == null || n.actions == null) return out;
        for (Notification.Action action : n.actions) {
            if (action == null) continue;
            try {
                JSONObject item = new JSONObject();
                item.put("title", limit(action.title, 256));
                item.put("hasActionIntent", action.actionIntent != null);
                item.put("icon", action.icon);
                Bundle extras = action.getExtras();
                if (extras != null) {
                    JSONArray keys = new JSONArray();
                    for (String key : extras.keySet()) if (keys.length() < 16) keys.put(key);
                    item.put("extrasKeys", keys);
                }
                try {
                    Object remoteInputs = Notification.Action.class.getMethod("getRemoteInputs").invoke(action);
                    item.put("remoteInputs", remoteInputs == null ? 0 : java.lang.reflect.Array.getLength(remoteInputs));
                } catch (Throwable ignored) { item.put("remoteInputs", 0); }
                out.put(item);
            } catch (Exception ignored) { }
            if (out.length() >= 16) break;
        }
        return out;
    }

    private static JSONArray messages(Bundle extras) {
        JSONArray out = new JSONArray();
        if (extras == null) return out;
        for (String key : new String[]{Notification.EXTRA_MESSAGES, Notification.EXTRA_HISTORIC_MESSAGES}) {
            try {
                Parcelable[] items = extras.getParcelableArray(key);
                if (items == null) continue;
                for (Parcelable parcel : items) {
                    if (!(parcel instanceof Bundle message)) continue;
                    if (out.length() >= MAX_MESSAGES) return out;
                    JSONObject item = new JSONObject();
                    String sender = limit(message.getCharSequence("sender"), 256);
                    try {
                        Object person = message.getParcelable("sender_person");
                        if (person instanceof Person named) {
                            if (named.getName() != null) sender = limit(named.getName(), 256);
                            item.put("senderKey", limit(named.getKey(), 256));
                            item.put("senderUri", limit(named.getUri(), 256));
                            item.put("senderBot", named.isBot());
                        }
                    } catch (Exception | LinkageError ignored) { }
                    item.put("sender", sender);
                    item.put("text", limit(message.getCharSequence("text"), 2048));
                    item.put("timestamp", message.getLong("timestamp", 0L));
                    item.put("mimeType", limit(message.getString("type"), 128));
                    item.put("uri", limit(message.getString("uri"), 512));
                    item.put("historic", message.getBoolean("historic", false));
                    Bundle messageExtras = message.getBundle("extras");
                    if (messageExtras != null) {
                        JSONArray keys = new JSONArray();
                        for (String k : messageExtras.keySet()) if (keys.length() < 16) keys.put(k);
                        item.put("extrasKeys", keys);
                    }
                    out.put(item);
                }
            } catch (Exception | LinkageError ignored) { }
        }
        return out;
    }

    private static JSONObject extras(Bundle extras) {
        JSONObject out = new JSONObject();
        if (extras == null) return out;
        int count = 0;
        for (String key : new LinkedHashSet<>(extras.keySet())) {
            if (count++ >= MAX_EXTRAS) break;
            if (key == null || key.length() > 128) continue;
            try {
                Object value = extras.get(key);
                if (value == null) { out.put(key, JSONObject.NULL); continue; }
                if (value instanceof CharSequence || value instanceof Number || value instanceof Boolean) {
                    out.put(key, limit(value, MAX_TEXT));
                } else if (value instanceof CharSequence[]) {
                    JSONArray array = new JSONArray();
                    for (CharSequence line : (CharSequence[]) value) if (array.length() < 32) array.put(limit(line, MAX_TEXT));
                    out.put(key, array);
                } else if (value instanceof Parcelable[]) {
                    out.put(key, "Parcelable[" + java.lang.reflect.Array.getLength(value) + "]");
                } else {
                    out.put(key, value.getClass().getSimpleName());
                }
            } catch (Exception | LinkageError ignored) { }
        }
        return out;
    }

    private static JSONObject channelInfo(Context app, String pkg, String channelId) {
        JSONObject out = new JSONObject();
        try {
            NotificationManager manager = app.getSystemService(NotificationManager.class);
            if (manager == null) return out;
            NotificationChannel channel = manager.getNotificationChannel(pkg, channelId);
            if (channel == null) return out;
            out.put("id", channel.getId());
            out.put("name", limit(channel.getName(), 256));
            out.put("description", limit(channel.getDescription(), 512));
            out.put("importance", channel.getImportance());
            out.put("group", limit(channel.getGroup(), 256));
            out.put("showBadge", channel.canShowBadge());
            out.put("bypassDnd", channel.canBypassDnd());
            out.put("lockscreenVisibility", channel.getLockscreenVisibility());
            out.put("sound", channel.getSound() == null ? "" : channel.getSound().toString());
            out.put("vibration", channel.shouldVibrate());
            out.put("lights", channel.shouldShowLights());
        } catch (Exception | LinkageError ignored) { }
        return out;
    }

    private static Object invokeOptional(Object target, String method) {
        try { return target.getClass().getMethod(method).invoke(target); }
        catch (Throwable ignored) { return null; }
    }

    private static JSONObject ranking(Context app, String key) {
        JSONObject out = new JSONObject();
        if (key == null || key.isEmpty()) return out;
        try {
            NotificationManager manager = app.getSystemService(NotificationManager.class);
            if (manager == null) return out;
            Object map = null;
            try { map = NotificationManager.class.getMethod("getCurrentRanking").invoke(manager); }
            catch (Throwable ignored) { }
            if (map == null) {
                try {
                    Object service = manager.getClass().getField("sService").get(null);
                    if (service != null) map = invokeOptional(service, "getCurrentRanking");
                } catch (Throwable ignored) { }
            }
            if (!(map instanceof NotificationListenerService.RankingMap)) return out;
            NotificationListenerService.Ranking rank = new NotificationListenerService.Ranking();
            if (!((NotificationListenerService.RankingMap) map).getRanking(key, rank)) return out;
            out.put("importance", rank.getImportance());
            out.put("ambient", rank.isAmbient());
            out.put("suspended", rank.isSuspended());
            Object score = invokeOptional(rank, "getRankingScore");
            if (score instanceof Number) out.put("rankingScore", ((Number) score).doubleValue());
            Object hidden = invokeOptional(rank, "isHidden");
            if (hidden instanceof Boolean) out.put("hidden", (Boolean) hidden);
            Object interruptive = invokeOptional(rank, "visuallyInterruptive");
            if (interruptive instanceof Boolean) out.put("interruptive", (Boolean) interruptive);
            out.put("channel", rank.getChannel() == null ? "" : rank.getChannel().getId());
            try {
                Object shortcut = rank.getClass().getMethod("getShortcutInfo").invoke(rank);
                if (shortcut != null) out.put("hasShortcutInfo", true);
            } catch (Throwable ignored) { }
            try {
                Object conversation = rank.getClass().getMethod("getConversationShortcutInfo").invoke(rank);
                if (conversation != null) out.put("hasConversationShortcutInfo", true);
            } catch (Throwable ignored) { }
        } catch (Exception | LinkageError ignored) { }
        return out;
    }

    static JSONObject extract(Context app, YHostedNotificationFeed.Entry e) {
        JSONObject detail = new JSONObject();
        try {
            detail.put("packageName", e.packageName());
            detail.put("keyDigest", e.keyDigest());
            detail.put("event", e.event());
            detail.put("classificationSource", "heuristic-v2");
            detail.put("classificationVersion", 2);
            detail.put("classificationLocked", false);
            detail.put("mergedInto", JSONObject.NULL);
            StatusBarNotification sbn = findActive(app, e);
            Notification n = sbn == null ? null : sbn.getNotification();
            if (sbn != null) {
                detail.put("activeAtCapture", true);
                detail.put("id", sbn.getId());
                detail.put("tag", limit(sbn.getTag(), 256));
                detail.put("uid", sbn.getUid());
                detail.put("userId", sbn.getUserId());
                detail.put("key", limit(sbn.getKey(), 512));
                detail.put("postTime", sbn.getPostTime());
                detail.put("groupKeyDigest", sbn.getGroupKey() == null ? "" : sha256(sbn.getGroupKey()));
                detail.put("overrideGroupKey", limit(sbn.getOverrideGroupKey(), 256));
                detail.put("notification", true);
            } else {
                detail.put("activeAtCapture", false);
            }
            detail.put("channelInfo", channelInfo(app, e.packageName(), e.channel()));
            detail.put("ranking", ranking(app, sbn == null ? null : sbn.getKey()));
            if (n != null) {
                detail.put("category", limit(n.category, 128));
                detail.put("template", limit(n.extras == null ? "" : n.extras.getString(Notification.EXTRA_TEMPLATE), 256));
                detail.put("group", limit(n.getGroup(), 256));
                detail.put("sortKeyDigest", n.getSortKey() == null ? "" : sha256(n.getSortKey()));
                detail.put("shortcutId", limit(n.getShortcutId(), 256));
                detail.put("when", n.when);
                detail.put("timeoutAfter", n.getTimeoutAfter());
                detail.put("priority", n.priority);
                detail.put("badgeIconType", n.getBadgeIconType());
                detail.put("flags", n.flags);
                detail.put("visibility", n.visibility);
                detail.put("number", n.number);
                detail.put("actions", actions(n));
                detail.put("messages", messages(n.extras));
                detail.put("rawExtras", extras(n.extras));
            } else {
                detail.put("actions", new JSONArray());
                detail.put("messages", new JSONArray());
                detail.put("rawExtras", new JSONObject());
            }
            if ("removed".equals(e.event())) {
                detail.put("removalReason", "host_feed_removed");
                detail.put("removalNote", "Host feed does not carry NotificationListenerService removal reason; active check=" + (sbn != null));
            }
        } catch (Exception ignored) { }
        return detail;
    }

    static String enrich(Context app, YHostedNotificationFeed.Entry e) {
        return extract(app, e).toString();
    }

    static JSONObject uiDetail(Context app, String pkg, String kind, long observedAt, List<String> texts, List<String> classes, boolean accessibilityConnected) {
        JSONObject detail = new JSONObject();
        try {
            detail.put("packageName", pkg);
            detail.put("event", kind);
            detail.put("observedAt", observedAt);
            detail.put("accessibilityConnected", accessibilityConnected);
            detail.put("classificationSource", "ui-event-v2");
            JSONArray textArray = new JSONArray();
            for (String text : texts) if (textArray.length() < 30) textArray.put(limit(text, 256));
            detail.put("texts", textArray);
            JSONArray classArray = new JSONArray();
            for (String cls : classes) if (classArray.length() < 30) classArray.put(limit(cls, 256));
            detail.put("classes", classArray);
            detail.put("rawExtras", new JSONObject());
            detail.put("actions", new JSONArray());
            detail.put("messages", new JSONArray());
        } catch (Exception ignored) { }
        return detail;
    }
}
