package com.replier.replier.service

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Replier reports on itself.
 *
 * Every notification decision (admitted, skipped, drafted, replied, failed) is
 * queued and posted to Replier's own Cloudflare Worker, so a problem can be
 * traced from the records instead of from a description of the symptom.
 *
 * Uploads happen when a decision is made, every 15 minutes while the app is
 * running, and once when the app or the listener service starts. A failed
 * upload keeps the records on the phone and retries on the next trigger; the
 * queue is capped so it cannot grow without bound. Nothing here depends on the
 * user tapping anything.
 */
object DiagnosticReporter {

    private const val TAG = "DiagnosticReporter"
    private const val ENDPOINT = "https://replier-diagnostics.frances09f.workers.dev/ingest"
    private const val SECRET = "75df064dbdf12bce2382933dab88e992d709f65c7185aa36"

    private const val PREFS = "replier_diagnostics"
    private const val KEY_QUEUE = "queue"

    private const val UPLOAD_EVERY_MS = 15 * 60_000L
    private const val MIN_UPLOAD_GAP_MS = 60_000L
    private const val RECORDS_PER_UPLOAD = 50
    private const val MAX_UPLOADS_PER_RUN = 8
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 10_000

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "replier-diagnostics").apply { isDaemon = true }
    }
    private val lastAttemptAt = AtomicLong(0L)
    private val started = AtomicBoolean(false)
    private val retryHandler = Handler(Looper.getMainLooper())
    private val retry = Runnable { appContext?.let { uploadSoon(it, force = true) } }

    private var scheduler: ScheduledExecutorService? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var current: CurrentMessage? = null

    private data class CurrentMessage(
        val packageName: String,
        val appName: String,
        val message: String,
        val senderHash: String,
    )

    /** Called when the app or the listener service starts: flush and arm the 15-minute timer. */
    fun start(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (started.compareAndSet(false, true)) {
            try {
                scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
                    Thread(runnable, "replier-diagnostics-timer").apply { isDaemon = true }
                }.also { timer ->
                    timer.scheduleWithFixedDelay(
                        { runCatching { upload(app) } },
                        UPLOAD_EVERY_MS,
                        UPLOAD_EVERY_MS,
                        TimeUnit.MILLISECONDS,
                    )
                }
            } catch (t: Throwable) {
                Log.w(TAG, "could not start the diagnostics timer: ${t.message}")
            }
        }
        uploadSoon(app, force = true)
    }

    /** The notification currently being processed; later records reuse it. */
    fun beginMessage(packageName: String, appName: String, message: String) {
        current = CurrentMessage(packageName, appName, message, "")
    }

    fun setSender(sender: String) {
        val ctx = current ?: return
        current = ctx.copy(senderHash = DiagnosticRecord.senderHash(sender))
    }

    /** Feeds the pipeline's own event wording in; unknown wording is ignored. */
    fun recordPipeline(reason: String) {
        val decision = DiagnosticRecord.decisionForPipelineReason(reason) ?: return
        emit(decision, reason, current, replyText = "", sendResult = "")
    }

    fun recordSkipped(reason: String) {
        emit(DiagnosticRecord.DECISION_SKIPPED, reason, current, replyText = "", sendResult = "")
    }

    fun recordFailure(reason: String) {
        emit(DiagnosticRecord.DECISION_FAILED, reason, current, replyText = "", sendResult = "")
    }

    fun recordDraft(
        packageName: String,
        appName: String,
        message: String,
        replyText: String,
        modelType: String,
    ) {
        val suffix = if (modelType.isEmpty()) "" else " ($modelType)"
        emit(
            DiagnosticRecord.DECISION_DRAFTED,
            "draft ready for approval$suffix",
            CurrentMessage(packageName, appName, message, ""),
            replyText = replyText,
            sendResult = "waiting for approval",
        )
    }

    fun recordReply(
        packageName: String,
        appName: String,
        message: String,
        sender: String,
        replyText: String,
        sendResult: String,
        isAiReply: Boolean,
        modelType: String,
    ) {
        val sent = sendResult == "sent"
        val reason = when {
            !sent -> "reply not sent: $sendResult"
            isAiReply -> "AI reply sent" + if (modelType.isEmpty()) "" else " ($modelType)"
            else -> "rule reply sent"
        }
        emit(
            if (sent) DiagnosticRecord.DECISION_REPLIED else DiagnosticRecord.DECISION_FAILED,
            reason,
            CurrentMessage(packageName, appName, message, DiagnosticRecord.senderHash(sender)),
            replyText = replyText,
            sendResult = sendResult,
        )
    }

    private fun emit(
        decision: String,
        reason: String,
        context: CurrentMessage?,
        replyText: String,
        sendResult: String,
    ) {
        val app = appContext ?: return
        try {
            val engine = RuleEngine(app)
            val aiOn = engine.isMasterEnabled() && engine.isAiReplyEnabled()
            val record = DiagnosticRecord.build(
                ts = System.currentTimeMillis(),
                packageName = context?.packageName ?: "",
                appName = context?.appName ?: "",
                decision = decision,
                reason = reason,
                message = context?.message ?: "",
                senderHash = context?.senderHash ?: "",
                replyText = replyText,
                sendResult = sendResult,
                aiOn = aiOn,
                provider = engine.getAiModelType(),
                device = deviceInfo(app),
            )
            enqueue(app, record)
        } catch (t: Throwable) {
            Log.w(TAG, "could not record a diagnostic: ${t.message}")
        }
    }

    private fun enqueue(app: Context, record: String) {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        synchronized(this) {
            val next = DiagnosticQueue.append(readQueue(prefs), record)
            prefs.edit().putString(KEY_QUEUE, JSONArray(next).toString()).apply()
        }
        uploadSoon(app)
    }

    private fun readQueue(prefs: android.content.SharedPreferences): List<String> {
        val raw = prefs.getString(KEY_QUEUE, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                array.optString(index).takeIf { it.isNotEmpty() }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun uploadSoon(app: Context, force: Boolean = false) {
        val now = System.currentTimeMillis()
        val wait = MIN_UPLOAD_GAP_MS - (now - lastAttemptAt.get())
        if (!force && wait > 0) {
            retryHandler.removeCallbacks(retry)
            retryHandler.postDelayed(retry, wait + 50)
            return
        }
        lastAttemptAt.set(now)
        runCatching { worker.execute { runCatching { upload(app) } } }
    }

    private fun upload(app: Context) {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val device = deviceInfo(app)
        // Small batches keep each request well inside the Worker's body cap, and
        // a rejected batch is never left stuck at the head of the queue.
        repeat(MAX_UPLOADS_PER_RUN) {
            val pending = synchronized(this) { readQueue(prefs) }
            if (pending.isEmpty()) return
            val slice = pending.take(RECORDS_PER_UPLOAD)
            if (!post(DiagnosticRecord.payload(slice, device))) return
            synchronized(this) {
                val remaining = readQueue(prefs).drop(slice.size)
                prefs.edit().putString(KEY_QUEUE, JSONArray(remaining).toString()).apply()
            }
        }
    }

    private fun post(body: String): Boolean {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("content-type", "application/json; charset=utf-8")
                setRequestProperty("x-replier-secret", SECRET)
            }
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code !in 200..299) Log.w(TAG, "diagnostics upload rejected with HTTP $code")
            code in 200..299
        } catch (t: Throwable) {
            Log.w(TAG, "diagnostics upload failed: ${t.message}")
            false
        } finally {
            try {
                connection?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun deviceInfo(app: Context): Map<String, String> {
        var versionName = ""
        var versionCode = ""
        try {
            val info = app.packageManager.getPackageInfo(app.packageName, 0)
            versionName = info.versionName ?: ""
            versionCode = info.versionCode.toString()
        } catch (_: Exception) {
        }
        val model = listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .trim()
        return mapOf(
            "appVersion" to versionName,
            "versionCode" to versionCode,
            "deviceModel" to model,
            "androidVersion" to "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
        )
    }
}
