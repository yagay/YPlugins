package com.yagay.yplugins.ypower;

import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetPlugin;

/**
 * Hosted target entry for YPower per-app profiles.
 * Java/native observation providers (including C++ native trace) remain pending target-side SO support.
 */
public final class PowerTarget implements YHostedTargetPlugin {
    @Override
    public void attach(YHostedTargetContext context) {
        String profile = context.config().getOrDefault("profile", "{}");
        if (profile.isEmpty() || "{}".equals(profile)) {
            context.event("power_disabled");
            return;
        }
        context.event("power_ready");
    }
}
