package com.yagay.yplugins.ynfc;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Single policy contract for NFC UI and in-process LSPosed runtime.
 */
public final class NfcControlPolicy {
    public enum Mode { NORMAL, HCE_ONLY }
    private volatile Boolean desiredBlock;
    private final AtomicLong revision = new AtomicLong();

    public static Mode mode(boolean persistentlyBlocked) {
        return persistentlyBlocked ? Mode.HCE_ONLY : Mode.NORMAL;
    }

    public static boolean canRead(Mode mode, boolean uidSimulationActive) {
        return mode == Mode.NORMAL && !uidSimulationActive;
    }

    public static boolean shouldSuppressPolling(Mode mode, int technologyMask) {
        return mode == Mode.HCE_ONLY && technologyMask != 0;
    }

    public static boolean shouldSkipRoutingRefresh(boolean blocked, int currentMask,
                                                   boolean automatic, boolean attemptedAuto) {
        if (blocked && currentMask == 0) return true;
        if (!automatic) return false;
        if (!blocked || attemptedAuto) return true;
        return currentMask < 0;
    }

    public Boolean desired() { return desiredBlock; }

    public synchronized boolean setDesired(boolean disabled) {
        Boolean previous = desiredBlock;
        desiredBlock = disabled;
        return previous == null || previous != disabled;
    }

    public long nextRevision() { return revision.incrementAndGet(); }
    public boolean isCurrent(long value) { return revision.get() == value; }
    public void invalidateRefresh() { revision.incrementAndGet(); }
}
