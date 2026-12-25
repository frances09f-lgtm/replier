package com.replier.replier.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The wrong-chat guard: a reply may only go to the conversation that was admitted. */
class DirectChatGateTest {

    private fun target(
        key: String,
        shortcut: String? = "chat-1",
        tag: String? = "tag-1",
        id: Int = 1,
        pkg: String = "com.whatsapp",
    ) = DirectChatGate.Target(pkg, key, shortcut, tag, id)

    @Test
    fun `an admitted direct chat permits its own reply`() {
        val gate = DirectChatGate()
        val original = target("k1")
        gate.record(original, ChatTypePolicy.Kind.DIRECT)
        assertTrue(gate.permits("k1", target("k2"), ChatTypePolicy.Kind.DIRECT))
    }

    @Test
    fun `a group notification revokes the admission`() {
        val gate = DirectChatGate()
        gate.record(target("k1"), ChatTypePolicy.Kind.DIRECT)
        gate.record(target("k2"), ChatTypePolicy.Kind.GROUP)
        assertFalse(gate.permits("k1", target("k2"), ChatTypePolicy.Kind.DIRECT))
    }

    @Test
    fun `a group summary neither admits nor revokes`() {
        val gate = DirectChatGate()
        gate.record(target("k1"), ChatTypePolicy.Kind.DIRECT)
        val revoked = gate.record(target("k2"), ChatTypePolicy.Kind.SUMMARY)
        assertTrue(revoked.isEmpty())
        assertTrue(gate.permits("k1", target("k3"), ChatTypePolicy.Kind.DIRECT))
    }

    @Test
    fun `a changed shortcut refuses the send`() {
        val gate = DirectChatGate()
        gate.record(target("k1", shortcut = "chat-1"), ChatTypePolicy.Kind.DIRECT)
        assertFalse(gate.permits("k1", target("k2", shortcut = "chat-9"), ChatTypePolicy.Kind.DIRECT))
    }

    @Test
    fun `a different package refuses the send`() {
        val gate = DirectChatGate()
        gate.record(target("k1"), ChatTypePolicy.Kind.DIRECT)
        assertFalse(
            gate.permits("k1", target("k2", pkg = "com.instagram.android"), ChatTypePolicy.Kind.DIRECT)
        )
    }

    @Test
    fun `an unstable target is never admitted`() {
        val gate = DirectChatGate()
        gate.record(target("k1", shortcut = null, tag = null), ChatTypePolicy.Kind.DIRECT)
        assertFalse(gate.permits("k1", target("k1", shortcut = null, tag = null), ChatTypePolicy.Kind.DIRECT))
    }

    @Test
    fun `a send is refused when the original was never admitted`() {
        val gate = DirectChatGate()
        assertFalse(gate.permits("k1", target("k1"), ChatTypePolicy.Kind.DIRECT))
    }

    @Test
    fun `an unknown chat type is never direct`() {
        assertEquals(
            ChatTypePolicy.Kind.UNKNOWN,
            ChatTypePolicy.classify(ChatTypePolicy.Evidence(supportedPackage = true)),
        )
    }

    @Test
    fun `a conversation title makes it a group`() {
        assertEquals(
            ChatTypePolicy.Kind.GROUP,
            ChatTypePolicy.classify(
                ChatTypePolicy.Evidence(
                    supportedPackage = true,
                    explicitGroup = false,
                    messagingStyle = true,
                    styleGroup = false,
                    hasConversationTitle = true,
                )
            ),
        )
    }
}
