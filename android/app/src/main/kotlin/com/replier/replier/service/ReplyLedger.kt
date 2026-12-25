package com.replier.replier.service

import android.content.Context
import android.util.Log
import org.json.JSONObject

/**
 * Remembers on disk which incoming messages were already handled, so a process
 * restart, a reboot or a listener rebind cannot produce a second reply to the
 * same message. It also enforces a minimum gap between replies to one
 * conversation, which is what stops a burst of notification updates from
 * turning into several replies.
 *
 * A message that lands inside that gap is not dropped: it is queued here as a
 * reference to the conversation (never the message text), and the listener
 * answers the newest one when the gap ends. The queue lives in the same store
 * as the ledger, so it survives the process going away; the text is re-read
 * from the live notification at send time.
 *
 * The decision logic is pure and clock injected, so it is unit tested without
 * Android. Persistence is a two method store; [from] wires it to
 * SharedPreferences.
 */
class ReplyLedger(
    private val store: Store,
    private val clock: () -> Long = System::currentTimeMillis,
    private val instanceTtlMs: Long = DEFAULT_INSTANCE_TTL_MS,
    private val minGapMs: Long = DEFAULT_MIN_GAP_MS,
) {
    interface Store {
        fun read(): String?
        fun write(value: String)
    }

    enum class Verdict { ALLOW, SKIP_ALREADY_HANDLED, SKIP_TOO_SOON }

    /** A message held back by the gap, waiting for it to end. */
    data class Pending(
        val packageName: String,
        val conversation: String,
        val instanceId: String,
        val notificationKey: String,
        val dueAt: Long,
    )

    private val instances = LinkedHashMap<String, Long>()
    private val replies = LinkedHashMap<String, Long>()
    private val pending = LinkedHashMap<String, Pending>()
    private var loaded = false

    companion object {
        private const val TAG = "ReplyLedger"
        private const val PREFS_NAME = "reply_ledger"
        private const val PREFS_KEY = "entries"

        /** How long one notification instance is remembered. */
        const val DEFAULT_INSTANCE_TTL_MS = 24 * 60 * 60 * 1000L

        /**
         * Hard floor between two replies in the same conversation. Short on
         * purpose: the point is to absorb the burst of updates one message
         * produces, not to silence a chat. The instance record above is what
         * stops a second reply to the same message.
         */
        const val DEFAULT_MIN_GAP_MS = 3_000L

        /** A queued reply older than this is stale and dropped. */
        const val PENDING_TTL_MS = 10 * 60 * 1000L

        private const val MAX_INSTANCES = 500
        private const val MAX_REPLIES = 200
        private const val MIN_REPLY_RETENTION_MS = 60 * 60 * 1000L

        fun from(context: Context): ReplyLedger {
            val appContext = context.applicationContext
            return ReplyLedger(
                store = object : Store {
                    private val prefs =
                        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

                    override fun read(): String? = prefs.getString(PREFS_KEY, null)

                    override fun write(value: String) {
                        prefs.edit().putString(PREFS_KEY, value).apply()
                    }
                },
            )
        }

        private fun safe(value: String): String = value.replace('|', '_')
    }

    @Synchronized
    fun verdict(packageName: String, conversation: String, instanceId: String): Verdict {
        load()
        val now = clock()
        prune(now)
        val seen = instances[instanceKey(packageName, conversation, instanceId)]
        if (seen != null && now - seen < instanceTtlMs) return Verdict.SKIP_ALREADY_HANDLED
        val lastReply = replies[conversationKey(packageName, conversation)]
        if (lastReply != null && now - lastReply < minGapMs) return Verdict.SKIP_TOO_SOON
        return Verdict.ALLOW
    }

    /** Milliseconds left before this conversation may be answered again. */
    @Synchronized
    fun gapRemainingMs(packageName: String, conversation: String): Long {
        load()
        val lastReply = replies[conversationKey(packageName, conversation)] ?: return 0L
        val remaining = lastReply + minGapMs - clock()
        return if (remaining > 0L) remaining else 0L
    }

    /**
     * Hold a message back until [dueAt]. One entry per conversation: a newer
     * message replaces the older one, so a burst is answered once.
     */
    @Synchronized
    fun enqueue(
        packageName: String,
        conversation: String,
        instanceId: String,
        notificationKey: String,
        dueAt: Long,
    ) {
        load()
        prune(clock())
        pending[conversationKey(packageName, conversation)] = Pending(
            packageName = packageName,
            conversation = conversation,
            instanceId = instanceId,
            notificationKey = notificationKey,
            dueAt = dueAt,
        )
        persist()
    }

    /** Take the queued entry for a conversation, removing it. */
    @Synchronized
    fun takePending(packageName: String, conversation: String): Pending? {
        load()
        val entry = pending.remove(conversationKey(packageName, conversation)) ?: return null
        persist()
        return entry
    }

    /** Every queued entry, oldest due first. Does not remove anything. */
    @Synchronized
    fun pendingSnapshot(): List<Pending> {
        load()
        return pending.values.sortedBy { it.dueAt }
    }

    /**
     * Forget one handled instance, so a deliberately queued message can pass
     * the duplicate check when its turn comes.
     */
    @Synchronized
    fun forgetInstance(packageName: String, conversation: String, instanceId: String) {
        load()
        if (instances.remove(instanceKey(packageName, conversation, instanceId)) != null) persist()
    }

    @Synchronized
    fun clearPending(packageName: String, conversation: String) {
        load()
        if (pending.remove(conversationKey(packageName, conversation)) != null) persist()
    }

    /** Record that this notification instance was processed, without claiming a reply. */
    @Synchronized
    fun markHandled(packageName: String, conversation: String, instanceId: String) {
        load()
        val now = clock()
        instances[instanceKey(packageName, conversation, instanceId)] = now
        prune(now)
        persist()
    }

    /** Record a reply that actually went out. Call this only after the send succeeded. */
    @Synchronized
    fun markReplied(packageName: String, conversation: String, instanceId: String) {
        load()
        val now = clock()
        instances[instanceKey(packageName, conversation, instanceId)] = now
        replies[conversationKey(packageName, conversation)] = now
        prune(now)
        persist()
    }

    @Synchronized
    fun lastReplyAt(packageName: String, conversation: String): Long? {
        load()
        return replies[conversationKey(packageName, conversation)]
    }

    @Synchronized
    fun clear() {
        load()
        instances.clear()
        replies.clear()
        pending.clear()
        persist()
    }

    private fun load() {
        if (loaded) return
        loaded = true
        val raw = store.read() ?: return
        try {
            val root = JSONObject(raw)
            root.optJSONObject("instances")?.let { obj ->
                for (key in obj.keys()) instances[key] = obj.optLong(key, 0L)
            }
            root.optJSONObject("replies")?.let { obj ->
                for (key in obj.keys()) replies[key] = obj.optLong(key, 0L)
            }
            root.optJSONObject("pending")?.let { obj ->
                for (key in obj.keys()) {
                    val entry = obj.optJSONObject(key) ?: continue
                    pending[key] = Pending(
                        packageName = entry.optString("package"),
                        conversation = entry.optString("conversation"),
                        instanceId = entry.optString("instance"),
                        notificationKey = entry.optString("key"),
                        dueAt = entry.optLong("due", 0L),
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Stored ledger unreadable, starting empty")
            instances.clear()
            replies.clear()
            pending.clear()
        }
    }

    private fun prune(now: Long) {
        instances.entries.removeAll { now - it.value > instanceTtlMs }
        val replyRetention = maxOf(minGapMs * 2, MIN_REPLY_RETENTION_MS)
        replies.entries.removeAll { now - it.value > replyRetention }
        // A queued reply that could not be delivered this long after it was due
        // is stale: answering now would be a reply to a message from minutes ago.
        pending.entries.removeAll { now - it.value.dueAt > PENDING_TTL_MS }
        while (instances.size > MAX_INSTANCES) instances.remove(instances.keys.first())
        while (replies.size > MAX_REPLIES) replies.remove(replies.keys.first())
    }

    private fun persist() {
        try {
            val root = JSONObject()
            root.put("instances", JSONObject().apply { for ((k, v) in instances) put(k, v) })
            root.put("replies", JSONObject().apply { for ((k, v) in replies) put(k, v) })
            root.put("pending", JSONObject().apply {
                for ((k, v) in pending) {
                    put(k, JSONObject().apply {
                        put("package", v.packageName)
                        put("conversation", v.conversation)
                        put("instance", v.instanceId)
                        put("key", v.notificationKey)
                        put("due", v.dueAt)
                    })
                }
            })
            store.write(root.toString())
        } catch (e: Exception) {
            Log.w(TAG, "Could not persist ledger")
        }
    }

    private fun instanceKey(packageName: String, conversation: String, instanceId: String) =
        "${safe(packageName)}|${safe(conversation)}|${safe(instanceId)}"

    private fun conversationKey(packageName: String, conversation: String) =
        "${safe(packageName)}|${safe(conversation)}"
}
