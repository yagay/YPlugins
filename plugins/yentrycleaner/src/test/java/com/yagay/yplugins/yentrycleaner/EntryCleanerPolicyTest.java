package com.yagay.yplugins.yentrycleaner;

import org.junit.Test;
import static org.junit.Assert.*;

public class EntryCleanerPolicyTest {
    @Test public void privilegedCallersAreAlwaysPreservedByResolverFilter() {
        assertTrue(FilterPolicy.sameCaller(1000, 10123));
        assertTrue(FilterPolicy.sameCaller(0, 10123));
    }

    @Test public void ordinaryAppsOnlyPreserveTheirOwnUid() {
        assertTrue(FilterPolicy.sameCaller(10123, 10123));
        assertFalse(FilterPolicy.sameCaller(10123, 10124));
    }

    @Test public void catalogPrivacyStillUsesExactUidEquality() {
        assertTrue(FilterPolicy.catalogRestricted(false, 10123, 1000));
        assertFalse(FilterPolicy.catalogRestricted(false, 10123, 10123));
        assertFalse(FilterPolicy.catalogRestricted(true, 10123, 1000));
    }

    @Test public void componentStatePolicyValidatesAndFormatsPmCommand() {
        assertEquals(Boolean.TRUE, ComponentStatePolicy.enabled(0, true));
        assertEquals(Boolean.TRUE, ComponentStatePolicy.enabled(1, false));
        assertEquals(Boolean.FALSE, ComponentStatePolicy.enabled(2, true));
        assertNull(ComponentStatePolicy.enabled(99, true));
        assertTrue(ComponentStatePolicy.valid("com.example.app", "com.example.app.ShareActivity", 0));
        assertFalse(ComponentStatePolicy.valid("com.example.app", "bad;rm -rf /", 0));
        assertEquals("/system/bin/pm disable --user 0 'com.example.app/com.example.app.ShareActivity'",
                ComponentStatePolicy.commandLine("com.example.app", "com.example.app.ShareActivity", 0, false));
    }
}
