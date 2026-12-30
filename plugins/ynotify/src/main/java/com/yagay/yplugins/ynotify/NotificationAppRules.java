package com.yagay.yplugins.ynotify;

import com.yagay.common.services.hosted.YHostedNotificationFeed;
import java.util.Set;

record NotificationAppRules(Set<String> ignored, Set<String> metadataOnly) {
    NotificationAppRules {
        ignored = Set.copyOf(ignored);
        metadataOnly = Set.copyOf(metadataOnly);
    }

    YHostedNotificationFeed.Entry apply(YHostedNotificationFeed.Entry entry) {
        if (ignored.contains(entry.packageName())) return null;
        if (!metadataOnly.contains(entry.packageName()) || entry.redacted()) return entry;
        return new YHostedNotificationFeed.Entry(entry.packageName(), entry.keyDigest(), entry.postedAt(),
            entry.observedAt(), entry.event(), entry.category(), entry.channel(), entry.ongoing(), true, "", "",
            entry.clearable(), entry.groupSummary(), entry.bubble(), entry.fullscreen(),
            entry.flags(), entry.visibility(), entry.number(), entry.groupDigest());
    }
}
