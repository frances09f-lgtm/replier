package com.replier.replier.service

/**
 * Chooses which notification action to send a reply through.
 *
 * Apps attach several actions with remote inputs (Reply, Mark as read, quick
 * replies). Writing the model's sentence into the wrong one is a real failure
 * mode, so free form inputs are preferred and an action titled "Reply" wins
 * over one that is not.
 */
object ReplyActionSelector {
    data class Candidate(
        val title: String?,
        val allowFreeFormInput: Boolean,
        val remoteInputCount: Int,
    )

    private val replyWords = listOf("reply", "respond", "answer", "antwort", "répondre", "rispondi")

    /** Indices of [candidates], best first. Actions with no remote input are dropped. */
    fun order(candidates: List<Candidate>): List<Int> {
        return candidates.indices
            .filter { candidates[it].remoteInputCount > 0 }
            .sortedWith(
                compareByDescending<Int> { candidates[it].allowFreeFormInput }
                    .thenByDescending { looksLikeReply(candidates[it].title) }
                    .thenBy { it },
            )
    }

    private fun looksLikeReply(title: String?): Boolean {
        val lower = title?.lowercase() ?: return false
        return replyWords.any { lower.contains(it) }
    }
}
