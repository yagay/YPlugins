package com.yagay.yplugins.yminiguard;

import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetPlugin;
import java.util.Map;

/**
 * Hosted system_server entry for YMiniGuard.
 * Only attaches when explicitly enabled and authorized in LSPosed scope.
 * OEM FlexibleWindow/Audio reflection hooks are pending device-verified migration.
 */
public final class MiniGuardTarget implements YHostedTargetPlugin {
    @Override
    public void attach(YHostedTargetContext context) {
        Map<String, String> config = context.config();
        if (!"true".equals(config.get("enabled"))) {
            context.event("guard_disabled");
            return;
        }
        context.event("guard_ready");
    }
}
