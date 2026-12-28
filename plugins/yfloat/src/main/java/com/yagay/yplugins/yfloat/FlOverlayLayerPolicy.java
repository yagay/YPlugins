package com.yagay.yplugins.yfloat;

/** Pure overlay layer decision shared by screenshot, crop, Circle, menus and icons. */
final class FlOverlayLayerPolicy {
    static boolean elevate(String tag, boolean highLayerEnabled) {
        if (!highLayerEnabled) return false;
        return tag == null || !tag.startsWith("edge_wake_");
    }

    static boolean preferAccessibilityIconHost(boolean accessibilityAvailable,
                                               boolean applicationOverlayAllowed,
                                               boolean highLayerRequested,
                                               boolean runtimeTouchMismatch) {
        return accessibilityAvailable && (!applicationOverlayAllowed
                || (highLayerRequested && !runtimeTouchMismatch));
    }

    static boolean touchOutsideIconBounds(
            float rawX, float rawY, int ownerX, int ownerY,
            int iconWidth, int iconHeight) {
        float marginX = Math.max(32f, iconWidth * 0.75f);
        float marginY = Math.max(32f, iconHeight * 0.75f);
        return rawX < ownerX - marginX
                || rawX > ownerX + iconWidth + marginX
                || rawY < ownerY - marginY
                || rawY > ownerY + iconHeight + marginY;
    }

    private FlOverlayLayerPolicy() {}
}
