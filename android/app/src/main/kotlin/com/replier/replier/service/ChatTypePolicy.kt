package com.replier.replier.service

/** App-supplied notification evidence, never display names or AI guesses. */
object ChatTypePolicy {
    enum class Kind { DIRECT, GROUP, SUMMARY, UNKNOWN }

    data class Evidence(
        val supportedPackage: Boolean,
        val summary: Boolean = false,
        val explicitGroup: Boolean? = null,
        val messagingStyle: Boolean = false,
        val styleGroup: Boolean? = null,
        val hasConversationTitle: Boolean = false,
        val distinctSenders: Int = 0,
        val malformed: Boolean = false,
        /** The notification carries a stable conversation shortcut. */
        val hasShortcut: Boolean = false,
        /** The notification names a person as the sender. */
        val personSender: Boolean = false,
        /** Messages the notification's messaging style carries. */
        val messageCount: Int = 0,
        /** The package is a messaging app, where a DM is the normal case. */
        val messagingApp: Boolean = false,
    )

    /**
     * Apps whose notifications are conversations by nature. A DM from one of
     * these with one sender and no group marker is a one-to-one chat even when
     * the app exposes neither a conversation type nor a person shortcut, which
     * is what Instagram and Messenger do.
     */
    val MESSAGING_PACKAGES = setOf(
        "com.whatsapp",
        "com.instagram.android",
        "com.facebook.orca",
        "org.telegram.messenger",
        "com.google.android.apps.messaging",
        "com.android.mms",
        "com.samsung.android.messaging",
    )

    fun isMessagingApp(packageName: String) = packageName in MESSAGING_PACKAGES

    /**
     * Decided from what the notification carries, in this order:
     * group evidence refuses first, then an app that says "not a group", then the
     * shape of a one-to-one thread. Refusing a normal chat is as wrong as sending
     * to a group, so an absence of group markers is used rather than demanded.
     */
    fun classify(e: Evidence): Kind = when {
        !e.supportedPackage || e.malformed -> Kind.UNKNOWN
        e.summary -> Kind.SUMMARY
        e.explicitGroup == true || e.styleGroup == true ||
            e.hasConversationTitle || e.distinctSenders > 1 -> Kind.GROUP
        // The app says this conversation is not a group.
        e.explicitGroup == false -> Kind.DIRECT
        // WhatsApp never sets the group flag for a one-to-one chat. What it does
        // carry is a conversation shortcut and a person as the sender; with one
        // sender and no group marker that is a one-to-one thread.
        e.hasShortcut && e.personSender && e.distinctSenders <= 1 -> Kind.DIRECT
        // A messaging app's notification with one sender and no group marker is
        // a DM. Group evidence was already refused above.
        e.messagingApp && e.distinctSenders <= 1 -> Kind.DIRECT
        else -> Kind.UNKNOWN
    }

    /** Plain words for the Logs screen: what was actually seen, not a verdict. */
    fun describe(e: Evidence): String = buildString {
        append("saw ")
        append(if (e.messagingStyle) "a message notification" else "no message style")
        append(", ")
        append(
            when (e.explicitGroup) {
                true -> "group flag set"
                false -> "group flag clear"
                null -> "no group flag"
            }
        )
        append(", ")
        append(if (e.hasConversationTitle) "a chat title" else "no chat title")
        append(", ")
        append(e.distinctSenders)
        append(if (e.distinctSenders == 1) " sender" else " senders")
        append(", ")
        append(if (e.hasShortcut) "a shortcut" else "no shortcut")
        append(", ")
        append(if (e.personSender) "a person sender" else "no person sender")
        append(", ")
        append(if (e.messagingApp) "a messaging app" else "not a known messaging app")
    }
}

/** A fresh DIRECT classification AND an original stable identity are necessary
 * at every boundary. Notification bundling/groupKey is intentionally not used. */
class DirectChatGate {
    data class Target(val packageName: String, val key: String,
        val shortcut: String?, val tag: String?, val id: Int, val userId: Int = 0) {
        val stable: Boolean get() = !shortcut.isNullOrBlank() || !tag.isNullOrBlank()
        fun sameConversation(other: Target): Boolean {
            if (packageName != other.packageName || userId != other.userId) return false
            if (!shortcut.isNullOrBlank()) return shortcut == other.shortcut
            // Never downgrade a missing/changed shortcut to tag or display name.
            return other.shortcut.isNullOrBlank() && !tag.isNullOrBlank() && tag == other.tag && id == other.id
        }
    }
    private val admitted = linkedMapOf<String, Target>()
    @Synchronized fun record(target: Target, kind: ChatTypePolicy.Kind): List<Target> {
        // A group-summary notification (FLAG_GROUP_SUMMARY) is the bundle header WhatsApp
        // posts beside each chat notification and shares its shortcut id. It carries no
        // message and says nothing about the chat's type, so it neither admits nor revokes.
        if (kind == ChatTypePolicy.Kind.SUMMARY) return emptyList()
        val revoked = admitted.values.filter {
            it.key == target.key || (kind != ChatTypePolicy.Kind.DIRECT && it.sameConversation(target))
        }
        revoked.forEach { admitted.remove(it.key) }
        if (kind == ChatTypePolicy.Kind.DIRECT && target.stable) {
            admitted[target.key] = target
            // Bounded safety cache. Eviction refuses a future send, never widens it.
            while (admitted.size > 512) admitted.remove(admitted.keys.first())
        }
        return revoked.filter { kind != ChatTypePolicy.Kind.DIRECT || !it.sameConversation(target) }
    }
    @Synchronized fun permits(originalKey: String, candidate: Target, kind: ChatTypePolicy.Kind): Boolean {
        val original = admitted[originalKey] ?: return false
        return kind == ChatTypePolicy.Kind.DIRECT && candidate.stable && original.sameConversation(candidate)
    }
    @Synchronized fun original(key: String): Target? = admitted[key]
    @Synchronized fun clear() = admitted.clear()
}
