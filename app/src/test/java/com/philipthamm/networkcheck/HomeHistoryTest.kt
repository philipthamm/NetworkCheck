package com.philipthamm.networkcheck

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeHistoryTest {
    @Test
    fun unchangedStatusesAreEligibleAtFiveMinutes() {
        assertFalse(shouldRecord(309_999, 10_000, "PASS,FAIL", "PASS,FAIL"))
        assertTrue(shouldRecord(310_000, 10_000, "PASS,FAIL", "PASS,FAIL"))
    }

    @Test
    fun changedStatusesAreEligibleImmediately() {
        assertTrue(shouldRecord(10_001, 10_000, "PASS,PASS", "PASS,FAIL"))
    }
}
