package com.replier.replier.service

/**
 * The first gate every posted notification passes. Pure, so the rules are
 * unit tested instead of being buried in the listener.
 *
 * Ongoing notifications are never incoming messages (music, downloads,
 * navigation), and a notification the app posted minutes ago is a re-post, not
 * a new message: after a reboot or a rebind, replying to it answers something
 * the user already dealt with.
 */
object NotificationAdmission {
    const val DEFAULT_MAX_AGE_MS = 120_000L

    enum class Verdict { CONSIDER, IGNORE_UNSUPPORTED, IGNORE_ONGOING, IGNORE_SUMMARY, IGNORE_STALE }

    data class Input(
        val supportedPackage: Boolean,
        val ongoing: Boolean,
        val groupSummary: Boolean,
        val postTimeMs: Long,
        val nowMs: Long,
        val maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
    )

    fun decide(input: Input): Verdict = when {
        !input.supportedPackage -> Verdict.IGNORE_UNSUPPORTED
        input.ongoing -> Verdict.IGNORE_ONGOING
        input.groupSummary -> Verdict.IGNORE_SUMMARY
        // when == 0 means the app did not set a time; treat it as fresh, like Atomatic does.
        input.postTimeMs <= 0L -> Verdict.CONSIDER
        input.nowMs - input.postTimeMs > input.maxAgeMs -> Verdict.IGNORE_STALE
        else -> Verdict.CONSIDER
    }
}
