package com.yagay.yplugins.yminiguard;

/**
 * Keyguard visibility is independent of process/background playback protection.
 */
final class LockScreenPolicy {
    static boolean preservePlaybackOnLock(boolean uiSleeping, boolean keyguardShowing) {
        return uiSleeping || keyguardShowing;
    }

    static boolean keepWindowVisible(boolean foregroundSelected,
                                     boolean backgroundSelected,
                                     boolean nativeOplusWindow,
                                     boolean lockKeepAlive,
                                     boolean edgeHung,
                                     boolean edgeMinimizeRequested) {
        return foregroundSelected && !backgroundSelected
                && (nativeOplusWindow || lockKeepAlive
                    || edgeHung || edgeMinimizeRequested);
    }

    private LockScreenPolicy() {}
}
