package com.replier.replier.service

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * One diagnostic record: what Replier saw, what it decided and why.
 *
 * Replier posts these to its own diagnostics Worker so a failure can be traced
 * without anyone having to describe it. Pure Kotlin (no Android APIs) so the
 * record shape, the decision mapping and the redaction rules are unit tested on
 * the JVM.
 */
object DiagnosticRecord {

    const val DECISION_ADMITTED = "admitted"
    const val DECISION_SKIPPED = "skipped"
    const val DECISION_DRAFTED = "drafted"
    const val DECISION_REPLIED = "replied"
    const val DECISION_FAILED = "failed"

    const val MAX_MESSAGE_CHARS = 1200
    const val MAX_REASON_CHARS = 500
    const val MAX_REPLY_CHARS = 800

    private const val REDACTED = "[redacted]"

    /**
     * Anything that looks like a credential is replaced before a record leaves
     * the phone. Labels are kept ("token=[redacted]") so a record still reads
     * sensibly.
     */
    private val REDACTIONS: List<Pair<Regex, (MatchResult) -> String>> = listOf(
        Regex("(?i)bearer\\s+[A-Za-z0-9._\\-]{10,}") to { _: MatchResult -> "Bearer $REDACTED" },
        Regex("\\b(?:gsk|cfut|ghp|gho|ghs|ghu|shpat|AIza)[-_A-Za-z0-9]{8,}") to { _: MatchResult -> REDACTED },
        Regex("\\bsk-(?:proj-|ant-)?[A-Za-z0-9_\\-]{8,}") to { _: MatchResult -> REDACTED },
        Regex("\\bgithub_pat_[A-Za-z0-9_]{10,}") to { _: MatchResult -> REDACTED },
        Regex(
            "(?i)\\b(api[_-]?key|token|secret|password|passwd|pwd)\\b\\s*[:=]\\s*\\S+"
        ) to { m: MatchResult -> "${m.groupValues[1]}=$REDACTED" },
        Regex("\\b[A-Za-z0-9_\\-]{40,}\\b") to { _: MatchResult -> REDACTED },
    )

    /** Replaces anything credential-shaped with [redacted]. */
    fun redact(text: String): String {
        if (text.isEmpty()) return text
        var out = text
        for ((pattern, replace) in REDACTIONS) out = pattern.replace(out, replace)
        return out
    }

    /**
     * Maps the pipeline's own wording to a decision. Returns null for reasons
     * that are not a per-notification decision (they are recorded by their own
     * callers instead, so nothing is counted twice).
     */
    fun decisionForPipelineReason(reason: String): String? {
        val text = reason.trim().lowercase(Locale.US)
        if (text.isEmpty()) return null
        return when {
            text.startsWith("got a notification") -> DECISION_ADMITTED
            text.startsWith("skipped") || text.startsWith("ignored") -> DECISION_SKIPPED
            else -> null
        }
    }

    /** Short, stable stand-in for a contact name: the same person keeps the same hash. */
    fun senderHash(sender: String): String {
        val normalized = sender.trim().lowercase(Locale.US)
        if (normalized.isEmpty()) return ""
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
        return digest.take(6).joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    fun isoUtc(ts: Long): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date(ts))
    }

    private fun clip(text: String, max: Int): String =
        if (text.length <= max) text else text.take(max) + "..."

    /** One record as the JSON object the Worker stores. */
    fun build(
        ts: Long,
        packageName: String,
        appName: String,
        decision: String,
        reason: String,
        message: String,
        senderHash: String,
        replyText: String,
        sendResult: String,
        aiOn: Boolean,
        provider: String,
        device: Map<String, String>,
    ): String {
        val record = JSONObject()
        record.put("ts", ts)
        record.put("time", isoUtc(ts))
        record.put("appPackage", packageName)
        record.put("appName", appName)
        record.put("decision", decision)
        record.put("reason", clip(redact(reason), MAX_REASON_CHARS))
        record.put("message", clip(redact(message), MAX_MESSAGE_CHARS))
        record.put("senderHash", senderHash)
        record.put("replyText", clip(redact(replyText), MAX_REPLY_CHARS))
        record.put("sendResult", sendResult)
        record.put("aiReplies", if (aiOn) "on" else "off")
        record.put("provider", provider)
        record.put("appVersion", device["appVersion"] ?: "")
        record.put("versionCode", device["versionCode"] ?: "")
        record.put("deviceModel", device["deviceModel"] ?: "")
        record.put("androidVersion", device["androidVersion"] ?: "")
        return record.toString()
    }

    /** The POST body: the device summary plus every queued record. */
    fun payload(records: List<String>, device: Map<String, String>): String {
        val array = JSONArray()
        for (raw in records) {
            try {
                array.put(JSONObject(raw))
            } catch (_: Exception) {
                // A single unreadable record must not block the rest.
            }
        }
        val body = JSONObject()
        body.put("device", JSONObject(device as Map<*, *>))
        body.put("records", array)
        return body.toString()
    }
}

/**
 * The on-phone queue. Records wait here until an upload succeeds; the oldest
 * are dropped so it cannot grow without bound.
 */
object DiagnosticQueue {
    const val MAX_RECORDS = 300

    fun append(existing: List<String>, record: String, max: Int = MAX_RECORDS): List<String> {
        val out = ArrayList<String>(existing.size + 1)
        out.addAll(existing)
        out.add(record)
        while (out.size > max) out.removeAt(0)
        return out
    }
}
