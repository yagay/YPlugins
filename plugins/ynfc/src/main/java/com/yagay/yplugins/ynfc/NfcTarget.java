package com.yagay.yplugins.ynfc;

import com.yagay.common.sdk.plugin.hosted.YHostedTargetContext;
import com.yagay.common.sdk.plugin.hosted.YHostedTargetPlugin;

/** Opt-in com.android.nfc target entry for YNFC. Vendor NCI/polling hooks are pending migration. */
public final class NfcTarget implements YHostedTargetPlugin {
    @Override
    public void attach(YHostedTargetContext context) {
        if (!"true".equals(context.config().get("enabled"))) {
            context.event("nfc_disabled");
            return;
        }
        context.event("nfc_ready");
    }
}
