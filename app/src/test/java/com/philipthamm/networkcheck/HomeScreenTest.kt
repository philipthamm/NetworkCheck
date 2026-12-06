package com.philipthamm.networkcheck

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeScreenTest {
    @Test
    fun searchesDateAndStatusPhrasesAndFiltersTheSelectedCheck() {
        val report = HomeReport(0, mapOf(Check.IPV4 to Status.PASS, Check.IPV6 to Status.FAIL))
        val timestamp = "Dec 6, 2026 · 14:31 2026-12-06"
        assertTrue(matchesHomeReport(report, Check.IPV6, Status.FAIL, "ipv6 failed", timestamp))
        assertTrue(matchesHomeReport(report, null, Status.FAIL, "2026-12-06", timestamp))
        assertFalse(matchesHomeReport(report, null, null, "ipv4 failed", timestamp))
        assertFalse(matchesHomeReport(report, Check.IPV4, Status.FAIL, "", timestamp))
        assertFalse(matchesHomeReport(report, Check.IPV6, null, "ipv4 passed", timestamp))
    }
}
