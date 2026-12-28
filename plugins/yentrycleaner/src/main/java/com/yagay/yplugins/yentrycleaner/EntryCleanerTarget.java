package com.yagay.yplugins.yentrycleaner;

import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetPlugin;

/** Opt-in system_server entry for YEntryCleaner. Discovery/state guard hooks are pending migration. */
public final class EntryCleanerTarget implements YHostedTargetPlugin {
    @Override
    public void attach(YHostedTargetContext context) {
        if (!"true".equals(context.config().get("enabled"))) {
            context.event("entry_cleaner_disabled");
            return;
        }
        context.event("entry_cleaner_ready");
    }
}
