package com.replier.replier.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SkipReasonsTest {

    @Test
    fun `the AI off skip carries the marker the Logs screen matches`() {
        val reason = SkipReasons.aiRepliesOff("WhatsApp")
        assertTrue(reason.startsWith(SkipReasons.AI_OFF_MARKER))
        assertEquals("AI replies are off", SkipReasons.AI_OFF_MARKER)
    }

    @Test
    fun `the AI off skip says what to do about it`() {
        val reason = SkipReasons.aiRepliesOff("WhatsApp")
        assertTrue(reason.contains("Settings"))
        assertTrue(reason.contains("AI Auto-Reply"))
    }

    @Test
    fun `the AI off skip names the app it skipped`() {
        assertTrue(SkipReasons.aiRepliesOff("Instagram").contains("Instagram"))
    }
}
