package com.replier.replier.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class ReplyLedgerTest {

    private class FakeStore(var value: String? = null) : ReplyLedger.Store {
        override fun read(): String? = value
        override fun write(value: String) { this.value = value }
    }

    private var now = 1_000_000L

    private fun ledger(store: FakeStore, minGapMs: Long = ReplyLedger.DEFAULT_MIN_GAP_MS, ttlMs: Long = 24 * 60 * 60 * 1000L) =
        ReplyLedger(store = store, clock = { now }, instanceTtlMs = ttlMs, minGapMs = minGapMs)

    @Test
    fun `same notification instance is suppressed after a process restart`() {
        val store = FakeStore()
        ledger(store).markHandled("com.whatsapp", "chat-1", "key|100")

        // A new instance is what a restarted process, a reboot or a rebind gets.
        val afterRestart = ledger(store)
        now += 30_000L
        assertEquals(
            ReplyLedger.Verdict.SKIP_ALREADY_HANDLED,
            afterRestart.verdict("com.whatsapp", "chat-1", "key|100"),
        )
    }

    @Test
    fun `a different notification instance in the same chat is allowed`() {
        val store = FakeStore()
        ledger(store).markHandled("com.whatsapp", "chat-1", "key|100")
        now += 30_000L
        assertEquals(
            ReplyLedger.Verdict.ALLOW,
            ledger(store).verdict("com.whatsapp", "chat-1", "key|200"),
        )
    }

    @Test
    fun `same instance id in a different chat is allowed`() {
        val store = FakeStore()
        ledger(store).markHandled("com.whatsapp", "chat-1", "key|100")
        now += 30_000L
        assertEquals(
            ReplyLedger.Verdict.ALLOW,
            ledger(store).verdict("com.whatsapp", "chat-2", "key|100"),
        )
    }

    @Test
    fun `a second reply inside the minimum gap is refused`() {
        val store = FakeStore()
        val ledger = ledger(store, minGapMs = 10_000L)
        ledger.markReplied("com.whatsapp", "chat-1", "key|100")

        now += 4_000L
        assertEquals(
            ReplyLedger.Verdict.SKIP_TOO_SOON,
            ledger.verdict("com.whatsapp", "chat-1", "key|200"),
        )

        now += 7_000L
        assertEquals(
            ReplyLedger.Verdict.ALLOW,
            ledger.verdict("com.whatsapp", "chat-1", "key|200"),
        )
    }

    @Test
    fun `the default gap is three seconds`() {
        assertEquals(3_000L, ReplyLedger.DEFAULT_MIN_GAP_MS)
    }

    @Test
    fun `the gap survives a restart`() {
        val store = FakeStore()
        ledger(store).markReplied("com.whatsapp", "chat-1", "key|100")
        now += 2_000L
        assertEquals(
            ReplyLedger.Verdict.SKIP_TOO_SOON,
            ledger(store).verdict("com.whatsapp", "chat-1", "key|200"),
        )
    }

    @Test
    fun `an old handled instance is forgotten after the ttl`() {
        val store = FakeStore()
        val ttl = 60_000L
        ledger(store, ttlMs = ttl).markHandled("com.whatsapp", "chat-1", "key|100")
        now += ttl + 1
        assertEquals(
            ReplyLedger.Verdict.ALLOW,
            ledger(store, ttlMs = ttl).verdict("com.whatsapp", "chat-1", "key|100"),
        )
    }

    @Test
    fun `an unreadable store does not crash and starts empty`() {
        val store = FakeStore("not json at all")
        assertEquals(
            ReplyLedger.Verdict.ALLOW,
            ledger(store).verdict("com.whatsapp", "chat-1", "key|100"),
        )
    }

    @Test
    fun `lastReplyAt reports what was recorded`() {
        val store = FakeStore()
        val ledger = ledger(store)
        assertNull(ledger.lastReplyAt("com.whatsapp", "chat-1"))
        ledger.markReplied("com.whatsapp", "chat-1", "key|100")
        assertEquals(now, ledger.lastReplyAt("com.whatsapp", "chat-1"))
    }

    @Test
    fun `the ledger stays bounded`() {
        val store = FakeStore()
        val ledger = ledger(store, minGapMs = 0L)
        repeat(700) { i ->
            now += 1
            ledger.markHandled("com.whatsapp", "chat-$i", "key|$i")
        }
        val stored = store.value ?: ""
        val instances = org.json.JSONObject(stored).getJSONObject("instances")
        assertTrue(instances.length() <= 500)
    }
}
