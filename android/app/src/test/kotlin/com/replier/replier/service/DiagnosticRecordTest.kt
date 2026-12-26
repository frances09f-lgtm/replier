package com.replier.replier.service

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticRecordTest {

    private val device = mapOf(
        "appVersion" to "1.2.3",
        "versionCode" to "43",
        "deviceModel" to "OnePlus CPH2581",
        "androidVersion" to "Android 14 (SDK 34)",
    )

    @Test
    fun pipelineReasonsBecomeDecisions() {
        assertEquals(
            DiagnosticRecord.DECISION_ADMITTED,
            DiagnosticRecord.decisionForPipelineReason("Got a notification from WhatsApp"),
        )
        assertEquals(
            DiagnosticRecord.DECISION_SKIPPED,
            DiagnosticRecord.decisionForPipelineReason("Skipped: master switch is off"),
        )
        assertEquals(
            DiagnosticRecord.DECISION_SKIPPED,
            DiagnosticRecord.decisionForPipelineReason("Ignored WhatsApp summary notification"),
        )
        // Failures are recorded by their own callers, never through this path.
        assertNull(DiagnosticRecord.decisionForPipelineReason("AI attempt timed out before any reply was ready"))
        assertNull(DiagnosticRecord.decisionForPipelineReason(""))
    }

    @Test
    fun redactRemovesCredentialShapedText() {
        val text = "groq key gsk_abcdefghijklmnop12345 and Bearer abcdefghijklmnop12345"
        val cleaned = DiagnosticRecord.redact(text)
        assertFalse(cleaned.contains("gsk_abcdefghijklmnop12345"))
        assertFalse(cleaned.contains("abcdefghijklmnop12345"))
        assertTrue(cleaned.contains("[redacted]"))
    }

    @Test
    fun redactKeepsTheLabelOfALabelledSecret() {
        val cleaned = DiagnosticRecord.redact("password: hunter2 and token=abcd1234efgh")
        assertEquals("password=[redacted] and token=[redacted]", cleaned)
    }

    @Test
    fun redactLeavesOrdinaryMessagesAlone() {
        val message = "Kal milte hain, 7 baje theek hai? See you then."
        assertEquals(message, DiagnosticRecord.redact(message))
    }

    @Test
    fun recordCarriesEveryFieldTheReportNeeds() {
        val record = JSONObject(
            DiagnosticRecord.build(
                ts = 1766745000000L,
                packageName = "com.whatsapp",
                appName = "WhatsApp",
                decision = DiagnosticRecord.DECISION_SKIPPED,
                reason = "Skipped: master switch is off",
                message = "hello",
                senderHash = DiagnosticRecord.senderHash("Demo Contact"),
                replyText = "",
                sendResult = "",
                aiOn = true,
                provider = "groq",
                device = device,
            )
        )
        assertEquals("com.whatsapp", record.getString("appPackage"))
        assertEquals("WhatsApp", record.getString("appName"))
        assertEquals("skipped", record.getString("decision"))
        assertEquals("Skipped: master switch is off", record.getString("reason"))
        assertEquals("hello", record.getString("message"))
        assertEquals("on", record.getString("aiReplies"))
        assertEquals("groq", record.getString("provider"))
        assertEquals("1.2.3", record.getString("appVersion"))
        assertEquals("43", record.getString("versionCode"))
        assertEquals("OnePlus CPH2581", record.getString("deviceModel"))
        assertEquals("Android 14 (SDK 34)", record.getString("androidVersion"))
        assertEquals("2025-12-26T10:30:00Z", record.getString("time"))
    }

    @Test
    fun longOpaqueRunsAreRedacted() {
        // A 60-character unbroken run is treated as a possible credential.
        assertEquals("[redacted]", DiagnosticRecord.redact("x".repeat(60)))
    }

    @Test
    fun longMessagesAreClipped() {
        val message = "word ".repeat(300)
        val record = JSONObject(
            DiagnosticRecord.build(
                ts = 1L,
                packageName = "com.whatsapp",
                appName = "WhatsApp",
                decision = DiagnosticRecord.DECISION_REPLIED,
                reason = "AI reply sent (groq)",
                message = message,
                senderHash = "",
                replyText = "ok",
                sendResult = "sent",
                aiOn = true,
                provider = "groq",
                device = device,
            )
        )
        assertEquals(DiagnosticRecord.MAX_MESSAGE_CHARS + 3, record.getString("message").length)
    }

    @Test
    fun senderHashIsStableAndDoesNotLeakTheName() {
        val first = DiagnosticRecord.senderHash("Demo Contact")
        assertEquals(first, DiagnosticRecord.senderHash("  demo contact "))
        assertFalse(first.contains("demo", ignoreCase = true))
        assertEquals("", DiagnosticRecord.senderHash("  "))
        assertTrue(first.length == 12)
        assertFalse(first == DiagnosticRecord.senderHash("Someone Else"))
    }

    @Test
    fun queueDropsTheOldestRecordsAtTheCap() {
        var queue = emptyList<String>()
        repeat(5) { index -> queue = DiagnosticQueue.append(queue, "record-$index", max = 3) }
        assertEquals(listOf("record-2", "record-3", "record-4"), queue)
    }

    @Test
    fun queueNeverExceedsTheDefaultCap() {
        var queue = emptyList<String>()
        repeat(DiagnosticQueue.MAX_RECORDS + 10) { index -> queue = DiagnosticQueue.append(queue, "r$index") }
        assertEquals(DiagnosticQueue.MAX_RECORDS, queue.size)
        assertEquals("r10", queue.first())
    }

    @Test
    fun payloadCarriesTheDeviceAndEveryReadableRecord() {
        val record = DiagnosticRecord.build(
            ts = 1L,
            packageName = "com.instagram.android",
            appName = "Instagram",
            decision = DiagnosticRecord.DECISION_ADMITTED,
            reason = "Got a notification from Instagram",
            message = "hey",
            senderHash = "",
            replyText = "",
            sendResult = "",
            aiOn = false,
            provider = "phi_local",
            device = device,
        )
        val body = JSONObject(DiagnosticRecord.payload(listOf(record, "not json"), device))
        assertEquals("1.2.3", body.getJSONObject("device").getString("appVersion"))
        assertEquals(1, body.getJSONArray("records").length())
        assertEquals(
            "com.instagram.android",
            body.getJSONArray("records").getJSONObject(0).getString("appPackage"),
        )
    }
}
