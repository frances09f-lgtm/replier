package com.replier.replier.service

import org.junit.Assert.assertEquals
import org.junit.Test

class ReplyActionSelectorTest {

    @Test
    fun `free form actions come first`() {
        val order = ReplyActionSelector.order(
            listOf(
                ReplyActionSelector.Candidate("Mark as read", allowFreeFormInput = false, remoteInputCount = 1),
                ReplyActionSelector.Candidate("Reply", allowFreeFormInput = true, remoteInputCount = 1),
            )
        )
        assertEquals(listOf(1, 0), order)
    }

    @Test
    fun `a reply titled action wins among free form actions`() {
        val order = ReplyActionSelector.order(
            listOf(
                ReplyActionSelector.Candidate("Mark as read", allowFreeFormInput = true, remoteInputCount = 1),
                ReplyActionSelector.Candidate("Reply", allowFreeFormInput = true, remoteInputCount = 1),
            )
        )
        assertEquals(1, order.first())
    }

    @Test
    fun `actions without remote input are dropped`() {
        val order = ReplyActionSelector.order(
            listOf(
                ReplyActionSelector.Candidate("Open", allowFreeFormInput = false, remoteInputCount = 0),
                ReplyActionSelector.Candidate("Reply", allowFreeFormInput = true, remoteInputCount = 1),
            )
        )
        assertEquals(listOf(1), order)
    }

    @Test
    fun `no candidates means nothing to try`() {
        assertEquals(emptyList<Int>(), ReplyActionSelector.order(emptyList()))
    }

    @Test
    fun `equal candidates keep their original order`() {
        val order = ReplyActionSelector.order(
            listOf(
                ReplyActionSelector.Candidate("A", allowFreeFormInput = true, remoteInputCount = 1),
                ReplyActionSelector.Candidate("B", allowFreeFormInput = true, remoteInputCount = 1),
            )
        )
        assertEquals(listOf(0, 1), order)
    }
}
