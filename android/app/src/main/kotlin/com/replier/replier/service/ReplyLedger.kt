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

    private val instances = LinkedHashMap<String, Long>()
    private val replies = LinkedHashMap<String, Long>()
    private var loaded = false

    companion object {
        private const val TAG = "ReplyLedger"
        private const val PREFS_NAME = "reply_ledger"
        private const val PREFS_KEY = "entries"

        /** How long one notification instance is remembered. */
        const val DEFAULT_INSTANCE_TTL_MS = 24 * 60 * 60 * 1000L

        /** Hard floor between two replies in the same conversation. */
        const val DEFAULT_MIN_GAP_MS = 10_000L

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
        } catch (e: Exception) {
            Log.w(TAG, "Stored ledger unreadable, starting empty")
            instances.clear()
            replies.clear()
        }
    }

    private fun prune(now: Long) {
        instances.entries.removeAll { now - it.value > instanceTtlMs }
        val replyRetention = maxOf(minGapMs * 2, MIN_REPLY_RETENTION_MS)
        replies.entries.removeAll { now - it.value > replyRetention }
        while (instances.size > MAX_INSTANCES) instances.remove(instances.keys.first())
        while (replies.size > MAX_REPLIES) replies.remove(replies.keys.first())
    }

    private fun persist() {
        try {
            val root = JSONObject()
            root.put("instances", JSONObject().apply { for ((k, v) in instances) put(k, v) })
            root.put("replies", JSONObject().apply { for ((k, v) in replies) put(k, v) })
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
