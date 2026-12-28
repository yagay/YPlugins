package com.yagay.yplugins.yentrycleaner;

/** Pure policy, independent of Android and covered by JVM unit tests. */
public final class FilterPolicy {
    private FilterPolicy() {}

    public static boolean ordinaryAppCaller(int callerUid) {
        return callerUid >= 10_000;
    }

    public static boolean sameCaller(int callerUid, int targetUid) {
        return callerUid >= 0 && (!ordinaryAppCaller(callerUid) || callerUid == targetUid);
    }

    public static boolean catalogRestricted(boolean exported, int targetUid, int managerUid) {
        boolean sameUid = managerUid >= 0 && managerUid == targetUid;
        return !exported && !sameUid;
    }

    public static boolean restoreEmpty(String kind, int before, int after) {
        return before > 0 && after == 0 && !"PROCESS_TEXT".equals(kind);
    }
}
