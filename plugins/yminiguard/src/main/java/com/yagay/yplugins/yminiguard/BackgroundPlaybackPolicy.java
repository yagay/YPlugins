package com.yagay.yplugins.yminiguard;

/**
 * Pure background transition classification, kept separate from system_server
 * hooks so OxygenOS lifecycle regressions can be unit-tested on the JVM.
 */
final class BackgroundPlaybackPolicy {
    private BackgroundPlaybackPolicy() {}

    static boolean isBackgroundTransition(String reason) {
        return reason != null
                && (reason.contains("makeInvisible")
                || reason.contains("setVisibility")
                || reason.contains("finishTransition")
                || reason.contains("pauseInRecentsAnim")
                || reason.contains("pauseBackTasks"));
    }

    static boolean isVisibilityHide(String reason) {
        return reason != null
                && (reason.contains("makeInvisible")
                || reason.contains("setVisibility"));
    }

    static boolean shouldArmHiddenBackground(
            boolean selected, boolean finishing,
            boolean samePackageCandidate, String resumingPackage,
            String reason
    ) {
        return selected && !finishing && !samePackageCandidate
                && resumingPackage == null && isVisibilityHide(reason);
    }

    static boolean shouldRetainArmedProtection(
            boolean backgroundProtected,
            String reason
    ) {
        return backgroundProtected && isBackgroundTransition(reason);
    }
}
