package com.yagay.yplugins.yfloat;

import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetPlugin;

/** Opt-in system_server entry for YFloat secure-capture policy. Reflection hooks pending migration. */
public final class FloatTarget implements YHostedTargetPlugin {
    @Override
    public void attach(YHostedTargetContext context) {
        if (!"true".equals(context.config().get("enabled"))) {
            context.event("float_disabled");
            return;
        }
        context.event("float_ready");
    }
}
