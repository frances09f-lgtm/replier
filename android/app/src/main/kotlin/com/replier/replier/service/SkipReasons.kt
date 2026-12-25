package com.replier.replier.service

/**
 * The wording of the skips the app must never hide.
 *
 * The Logs screen turns a skip into an action ("Turn on AI replies") by
 * matching [AI_OFF_MARKER], so the sentence lives in one place and a unit test
 * pins it. Rewording the listener by accident would otherwise turn the action
 * back into a dead end.
 */
object SkipReasons {
    /** Present in every AI-off skip. The Logs screen matches on this text. */
    const val AI_OFF_MARKER = "AI replies are off"

    fun aiRepliesOff(appName: String): String =
        "$AI_OFF_MARKER, so nothing was sent. No rule matched the message from " +
            "$appName. Turn AI Auto-Reply on in Settings."
}
