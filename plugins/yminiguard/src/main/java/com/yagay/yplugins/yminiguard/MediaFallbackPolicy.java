package com.yagay.yplugins.yminiguard;

/**
 * Conservative fallback policy for OEM media sessions with null state/metadata.
 */
final class MediaFallbackPolicy {
    private MediaFallbackPolicy() {}

    static boolean shouldActivate(int uniqueEligiblePackages, boolean musicActive) {
        return uniqueEligiblePackages == 1 && musicActive;
    }
}
