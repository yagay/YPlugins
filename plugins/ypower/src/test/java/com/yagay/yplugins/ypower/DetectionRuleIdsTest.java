package com.yagay.yplugins.ypower;

import org.junit.Test;
import static org.junit.Assert.*;

public class DetectionRuleIdsTest {
    @Test public void pathClassificationPrefersSpecificRules() {
        assertEquals(DetectionRuleIds.ROOT_FILE_MAGISK, DetectionRuleIds.forPath("/data/adb/magisk/busybox"));
        assertEquals(DetectionRuleIds.ROOT_FILE_KERNELSU, DetectionRuleIds.forPath("/data/adb/ksu/bin"));
        assertEquals(DetectionRuleIds.ROOT_FILE_SU, DetectionRuleIds.forPath("/system/bin/su"));
        assertEquals(DetectionRuleIds.HOOK_PROC_MAPS, DetectionRuleIds.forPath("/proc/self/maps"));
        assertEquals(DetectionRuleIds.MEMORY_SMAPS_QUERY, DetectionRuleIds.forPath("/proc/self/smaps"));
        assertEquals(DetectionRuleIds.ROOT_DATA_ADB, DetectionRuleIds.forPath("/data/adb/other"));
    }

    @Test public void packageAndPropertyClassificationMatchKnownIndicators() {
        assertEquals(DetectionRuleIds.PACKAGE_MAGISK, DetectionRuleIds.forPackage("com.topjohnwu.magisk"));
        assertEquals(DetectionRuleIds.PACKAGE_LSPOSED, DetectionRuleIds.forPackage("org.lsposed.manager"));
        assertEquals(DetectionRuleIds.PACKAGE_SHIZUKU, DetectionRuleIds.forPackage("moe.shizuku.privileged.api"));
        assertEquals(DetectionRuleIds.PROP_VERIFIED_BOOT, DetectionRuleIds.forProperty("ro.boot.verifiedbootstate"));
        assertTrue(DetectionRuleIds.propertyValueLooksMatched(DetectionRuleIds.PROP_VERIFIED_BOOT, "orange"));
        assertFalse(DetectionRuleIds.propertyValueLooksMatched(DetectionRuleIds.PROP_VERIFIED_BOOT, "green"));
        assertEquals(DetectionRuleIds.CMD_SU, DetectionRuleIds.forCommand("which su"));
    }
}
