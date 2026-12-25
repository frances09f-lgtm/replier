package com.replier.replier.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The report behind this file: "the first message gets a reply, a second message
 * arriving quickly does not". The gap between replies was skipping the second
 * message instead of holding it.
 *
 * [Chat] is the listener's decision path for one conversation reduced to what
 * the ledger decides: reply, hold, or ignore a duplicate. The listener's own
 * timer only decides *when* to call flush; the rules are all here.
 */
class ReplyQueueTest {

    private class FakeStore(var value: String? = null) : ReplyLedger.Store {
        override fun read(): String? = value
        override fun write(value: String) { this.value = value }
    }

    private var now = 1_000_000L
    private val store = FakeStore()

    private fun ledger() = ReplyLedger(store = store, clock = { now })

    private inner class Chat(val ledger: ReplyLedger) {
        var replies = 0
        var queued = 0
        val sent = mutableListOf<String>()

        /** One posted notification for the chat. */
        fun onMessage(instanceId: String, text: String): String =
            when (ledger.verdict("com.whatsapp", "chat-1", instanceId)) {
                ReplyLedger.Verdict.SKIP_ALREADY_HANDLED -> "duplicate"
                ReplyLedger.Verdict.SKIP_TOO_SOON -> {
                    val wait = ledger
                        .gapRemainingMs("com.whatsapp", "chat-1")
                        .coerceAtLeast(500L)
                    ledger.enqueue(
                        "com.whatsapp", "chat-1", instanceId, "key", now + wait,
                    )
                    queued++
                    "queued"
                }
                ReplyLedger.Verdict.ALLOW -> {
                    ledger.markHandled("com.whatsapp", "chat-1", instanceId)
                    send(instanceId, text)
                    "replied"
                }
            }

        /** The gap ended: the listener re-reads the newest live message and sends once. */
        fun flush(newestInstanceId: String, newestText: String): String {
            val entry = ledger.takePending("com.whatsapp", "chat-1") ?: return "nothing"
            if (entry.dueAt > now + 500L) {
                ledger.enqueue(
                    "com.whatsapp", "chat-1", entry.instanceId, entry.notificationKey, entry.dueAt,
                )
                return "still-waiting"
            }
            ledger.forgetInstance("com.whatsapp", "chat-1", newestInstanceId)
            return when (ledger.verdict("com.whatsapp", "chat-1", newestInstanceId)) {
                ReplyLedger.Verdict.ALLOW -> {
                    ledger.markHandled("com.whatsapp", "chat-1", newestInstanceId)
                    send(newestInstanceId, newestText)
                    "replied"
                }
                else -> "dropped"
            }
        }

        private fun send(instanceId: String, text: String) {
            replies++
            sent.add(text)
            ledger.markReplied("com.whatsapp", "chat-1", instanceId)
        }
    }

    @Test
    fun `the first message gets a reply`() {
        val chat = Chat(ledger())
        assertEquals("replied", chat.onMessage("key|100", "hi"))
        assertEquals(1, chat.replies)
    }

    @Test
    fun `a message one second later is held, then answered once when the gap ends`() {
        val chat = Chat(ledger())
        assertEquals("replied", chat.onMessage("key|100", "hi"))

        now += 1_000L
        assertEquals("queued", chat.onMessage("key|200", "are you there"))
        assertEquals("nothing is sent while it waits", 1, chat.replies)

        now += 2_000L // the 3 second gap is over
        assertEquals("replied", chat.flush("key|200", "are you there"))
        assertEquals(2, chat.replies)
        assertEquals("exactly one reply for the queued message", "nothing",
            chat.flush("key|200", "are you there"))
        assertEquals(2, chat.replies)
    }

    @Test
    fun `a message thirty seconds later gets an immediate reply`() {
        val chat = Chat(ledger())
        chat.onMessage("key|100", "hi")
        now += 30_000L
        assertEquals("replied", chat.onMessage("key|200", "still there?"))
        assertEquals(2, chat.replies)
        assertEquals(0, chat.queued)
    }

    @Test
    fun `a burst of three gets one reply to the newest`() {
        val chat = Chat(ledger())
        assertEquals("replied", chat.onMessage("key|100", "hi"))

        now += 500L
        assertEquals("queued", chat.onMessage("key|200", "one"))
        now += 500L
        assertEquals("queued", chat.onMessage("key|300", "two"))
        now += 500L
        assertEquals("queued", chat.onMessage("key|400", "three"))

        // Only the newest is kept, so the burst cannot turn into three replies.
        assertEquals(1, ledger().pendingSnapshot().size)
        assertEquals("key|400", ledger().pendingSnapshot().first().instanceId)
        assertEquals(1, chat.replies)

        now += 2_000L
        assertEquals("replied", chat.flush("key|400", "three"))
        assertEquals(2, chat.replies)
        assertEquals(listOf("hi", "three"), chat.sent)
        assertEquals("nothing", chat.flush("key|400", "three"))
    }

    @Test
    fun `a queued reply survives the process going away`() {
        Chat(ledger()).onMessage("key|100", "hi")
        now += 1_000L
        Chat(ledger()).onMessage("key|200", "still there")

        // The process dies and comes back: a new ledger over the same store.
        val afterRestart = ledger()
        assertEquals(1, afterRestart.pendingSnapshot().size)
        assertEquals("key|200", afterRestart.pendingSnapshot().first().instanceId)

        now += 2_000L
        val revived = Chat(afterRestart)
        assertEquals("replied", revived.flush("key|200", "still there"))
        assertEquals(1, revived.replies)
        assertTrue(afterRestart.pendingSnapshot().isEmpty())
    }

    @Test
    fun `a held reply that fires early waits for the rest of the gap`() {
        val chat = Chat(ledger())
        chat.onMessage("key|100", "hi")
        now += 1_000L
        chat.onMessage("key|200", "still there")

        now += 500L // early: 1.5s of the 3s gap used
        assertEquals("still-waiting", chat.flush("key|200", "still there"))
        assertEquals(1, chat.replies)

        now += 1_500L
        assertEquals("replied", chat.flush("key|200", "still there"))
        assertEquals(2, chat.replies)
    }

    @Test
    fun `a queued reply is dropped when a newer reply already went out`() {
        val chat = Chat(ledger())
        chat.onMessage("key|100", "hi")
        now += 1_000L
        chat.onMessage("key|200", "one")

        // While it waits, the chat is answered again by another path.
        now += 500L
        chat.ledger.markReplied("com.whatsapp", "chat-1", "key|300")

        now += 2_000L
        assertEquals("dropped", chat.flush("key|200", "one"))
        assertEquals(1, chat.replies)
    }
}
