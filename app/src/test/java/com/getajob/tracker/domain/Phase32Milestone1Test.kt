package com.getajob.tracker.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase32Milestone1Test {

    @Test
    fun def04_followUpPolicy_helperMatchesIdleVsRunningState() {
        var running = false
        var followUp = false
        fun markIfRunning(): Boolean = if (running) { followUp = true; true } else false
        fun consume(): Boolean { val v = followUp; followUp = false; return v }

        assertFalse(markIfRunning())
        assertFalse(consume())

        running = true
        assertTrue(markIfRunning())
        assertTrue(consume())
        assertFalse(consume())
    }
}
