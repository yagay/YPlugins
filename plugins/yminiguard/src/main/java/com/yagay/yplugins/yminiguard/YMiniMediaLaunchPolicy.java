package com.yagay.yplugins.yminiguard;

/**
 * Distinguishes OxygenOS media panel launches from normal launcher taps.
 */
public final class YMiniMediaLaunchPolicy {
    private YMiniMediaLaunchPolicy() {}

    public static boolean shouldRedirect(
            boolean mainAction, boolean launcherCategory, boolean ownMainActivity,
            boolean newTask, boolean resetTask, String launchingPackage) {
        if (!mainAction || !launcherCategory || !ownMainActivity || !newTask || resetTask)
            return false;
        return launchingPackage == null
                || "com.android.systemui".equals(launchingPackage)
                || "com.oplus.systemui".equals(launchingPackage);
    }
}
