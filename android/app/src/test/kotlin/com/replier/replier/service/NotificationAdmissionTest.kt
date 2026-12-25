package com.replier.replier.service

import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationAdmissionTest {

    private fun input(
        supported: Boolean = true,
        ongoing: Boolean = false,
        summary: Boolean = false,
        postTime: Long = 1_000_000L,
        now: Long = 1_030_000L,
    ) = NotificationAdmission.Input(
        supportedPackage = supported,
        ongoing = ongoing,
        groupSummary = summary,
        postTimeMs = postTime,
        nowMs = now,
    )

    @Test
    fun `a fresh message is considered`() {
        assertEquals(NotificationAdmission.Verdict.CONSIDER, NotificationAdmission.decide(input()))
    }

    @Test
    fun `ongoing notifications are never messages`() {
        assertEquals(
            NotificationAdmission.Verdict.IGNORE_ONGOING,
            NotificationAdmission.decide(input(ongoing = true)),
        )
    }

    @Test
    fun `group summaries are ignored`() {
        assertEquals(
            NotificationAdmission.Verdict.IGNORE_SUMMARY,
            NotificationAdmission.decide(input(summary = true)),
        )
    }

    @Test
    fun `a re-post older than the window is ignored`() {
        assertEquals(
            NotificationAdmission.Verdict.IGNORE_STALE,
            NotificationAdmission.decide(input(postTime = 1_000_000L, now = 1_000_000L + 121_000L)),
        )
    }

    @Test
    fun `a notification without a timestamp is treated as fresh`() {
        assertEquals(
            NotificationAdmission.Verdict.CONSIDER,
            NotificationAdmission.decide(input(postTime = 0L, now = 9_999_999L)),
        )
    }

    @Test
    fun `unsupported packages are ignored`() {
        assertEquals(
            NotificationAdmission.Verdict.IGNORE_UNSUPPORTED,
            NotificationAdmission.decide(input(supported = false)),
        )
    }
}
