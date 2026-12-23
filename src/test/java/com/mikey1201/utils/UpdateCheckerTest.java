package com.mikey1201.utils;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class UpdateCheckerTest {

    @Test
    void numericComparisonNotLexicographic() {
        assertTrue(UpdateChecker.compareVersions("1.2.2", "1.10") < 0);
        assertTrue(UpdateChecker.compareVersions("1.10", "1.2.2") > 0);
        assertTrue(UpdateChecker.compareVersions("1.2.2", "2.0.0") < 0);
        // 64-bit segments (date-style builds > Integer.MAX_VALUE)
        assertTrue(UpdateChecker.compareVersions("2026010101", "2026122201") < 0);
    }

    @Test
    void equalVersionsCompareEqual() {
        assertEquals(0, UpdateChecker.compareVersions("1.2.2", "1.2.2"));
        assertEquals(0, UpdateChecker.compareVersions("2.0", "2.0.0"));
    }

    @Test
    void differentSegmentCountsAndPreReleases() {
        assertTrue(UpdateChecker.compareVersions("1.2", "1.2.1") < 0);
        assertTrue(UpdateChecker.compareVersions("1.2.1", "1.2") > 0);
        assertTrue(UpdateChecker.compareVersions("1.2.2", "1.10-beta") < 0);
        // Pre-release sorts before final release of the same core version
        assertTrue(UpdateChecker.compareVersions("2.0.0-rc.1", "2.0.0") < 0);
        assertTrue(UpdateChecker.compareVersions("2.0.0", "2.0.0-beta") > 0);
        assertEquals("1.2.2", UpdateChecker.sanitizeVersion("v1.2.2-SNAPSHOT"));
    }

    @Test
    void stripsControlCharsAndAnsiSequencesFromRemoteVersions() {
        assertEquals("2.0.0", UpdateChecker.sanitizeVersion("v2.0.0\r\n\u001B[31m"));
        assertEquals("2.0.0-rc.1", UpdateChecker.sanitizeVersion("\t2.0.0-rc.1\n"));
    }

    @Test
    void parsesModrinthVersionsIgnoringBetasAndNonPrimitives() {
        String json = "["
                + "{\"version_number\":{\"bad\":true},\"version_type\":\"release\"},"
                + "{\"version_number\":\"2.1.0-beta1\",\"version_type\":\"beta\"},"
                + "{\"version_number\":\"1.2.2\",\"version_type\":\"release\"},"
                + "{\"version_number\":\"2.0.0\",\"version_type\":\"release\"}"
                + "]";
        assertEquals("2.0.0", UpdateChecker.extractLatestFromModrinthJson(json));
    }

    @Test
    void parsesGitHubReleaseJsonSafely() {
        assertEquals("2.0.0", UpdateChecker.extractLatestFromGitHubReleaseJson("{\"tag_name\":\"v2.0.0\"}"));
        assertNull(UpdateChecker.extractLatestFromGitHubReleaseJson("{\"tag_name\":[\"bad\"]}"));
        assertNull(UpdateChecker.extractLatestFromGitHubReleaseJson("not json"));
        assertNull(UpdateChecker.extractLatestFromModrinthJson("{}"));
    }
}
