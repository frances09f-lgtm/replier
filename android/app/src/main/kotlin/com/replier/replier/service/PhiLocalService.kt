package com.replier.replier.service

import android.content.Context
import android.util.Log
import dev.ffmpegkit.llama.Llama
import dev.ffmpegkit.llama.LlamaConfig
import dev.ffmpegkit.llama.LlamaModel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PhiLocalService private constructor(private val context: Context) {

    companion object {
        private const val TAG = "PhiLocalService"

        @Volatile
        private var instance: PhiLocalService? = null

        fun getInstance(context: Context): PhiLocalService {
            return instance ?: synchronized(this) {
                instance ?: PhiLocalService(context.applicationContext).also { instance = it }
            }
        }

        data class ModelConfig(
            val id: String,
            val displayName: String,
            val filename: String,
            val url: String,
            val sizeBytes: Long,
            val sha256: String,
            val description: String,
            val mirrors: List<String> = emptyList(),
            val threads: Int = 4,
            val contextSize: Int = 2048,
        )

        val MODEL_REGISTRY = mapOf(
            "llama_3_2_1b" to ModelConfig(
                id = "llama_3_2_1b",
                displayName = "Llama 3.2 1B Instruct",
                filename = "llama-3.2-1b-instruct-q4_k_m.gguf",
                url = "https://huggingface.co/bartowski/Llama-3.2-1B-Instruct-GGUF/resolve/main/Llama-3.2-1B-Instruct-Q4_K_M.gguf",
                sizeBytes = 807_694_464L,
                sha256 = "6f85a640a97cf2bf5b8e764087b1e83da0fdb51d7c9fab7d0fece9385611df83",
                description = "~800MB, blazing fast for basic replies",
                mirrors = listOf(MODEL_MIRROR_GITHUB),
                threads = 4,
                contextSize = 4096,
            ),
        )

        // Second source for the same bytes, used when Hugging Face is unreachable.
        // CI publishes this file once under the model-llama-3.2-1b release.
        const val MODEL_MIRROR_GITHUB =
            "https://github.com/frances09f-lgtm/replier/releases/download/model-llama-3.2-1b/llama-3.2-1b-instruct-q4_k_m.gguf"

        private const val LLAMA_BEGIN = "<|begin_of_text|>"
        private const val LLAMA_HDR_START = "<|" + "start_header_id|>"
        private const val LLAMA_HDR_END = "<|" + "end_header_id|>"
        private const val LLAMA_EOT = "<|eot_id|>"
    }

    data class AiUsage(
        val tokensUsed: Int = 0,
        val tokensRemaining: Int = 0,
        val tokensLimit: Int = 0,
        val resetInSeconds: Int = 0,
        val error: String? = null,
        val requestsRemaining: Int? = null,
        val requestsLimit: Int? = null,
        val isLimitReached: Boolean = false,
    )

    private val loadedModels = ConcurrentHashMap<String, LlamaModel>()
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val preloadExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val queueWatchdogHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val loadLock = Any()
    private val downloadExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val downloadProgressMap = ConcurrentHashMap<String, Int>()
    private val downloadingMap = ConcurrentHashMap<String, Boolean>()

    fun getModelConfig(modelId: String): ModelConfig? = MODEL_REGISTRY[modelId]

    fun isModelAvailable(modelId: String): Boolean {
        val effectiveId = if (MODEL_REGISTRY.containsKey(modelId)) modelId else "llama_3_2_1b"
        return isModelAvailableExact(effectiveId)
    }

    private fun isModelAvailableExact(modelId: String): Boolean {
        val config = MODEL_REGISTRY[modelId] ?: return false
        val f = getModelFile(config)
        return f.exists() && f.length() == config.sizeBytes && validGguf(f)
    }

    private fun validGguf(file: File): Boolean = try { file.inputStream().use { input -> val magic=ByteArray(4); input.read(magic)==4 && magic.contentEquals(byteArrayOf(71,71,85,70)) } } catch (_: Exception) { false }

    fun getModelFile(config: ModelConfig): File = File(context.filesDir, config.filename)

    fun isDownloading(modelId: String): Boolean = downloadingMap[modelId] == true

    fun getDownloadProgress(modelId: String): Int = downloadProgressMap[modelId] ?: 0

    fun downloadModel(
        modelId: String,
        onProgress: ((Int) -> Unit)? = null,
        onComplete: ((Boolean, String?) -> Unit)? = null
    ) {
        val config = MODEL_REGISTRY[modelId]
        if (config == null) {
            onComplete?.invoke(false, "Unknown model: $modelId")
            return
        }
        if (downloadingMap[modelId] == true) {
            onComplete?.invoke(false, "Already downloading")
            return
        }
        if (isModelAvailable(modelId)) {
            onComplete?.invoke(true, null)
            return
        }

        downloadingMap[modelId] = true
        downloadProgressMap[modelId] = 0

        downloadExecutor.execute {
            var ok = false
            var error: String? = null
            try {
                val target = getModelFile(config)
                val partial = File(target.path + ".part")
                if (partial.length() > config.sizeBytes) partial.delete()

                val free = context.filesDir.usableSpace
                val needed = config.sizeBytes - partial.length() + ModelDownloadPlan.FREE_SPACE_HEADROOM
                if (free < needed) {
                    throw IOException(
                        "Not enough free space: ${config.displayName} needs about " +
                            "${ModelDownloadPlan.megabytes(needed)} MB free, but only " +
                            "${ModelDownloadPlan.megabytes(free)} MB is available."
                    )
                }

                val sources = ModelDownloadPlan.sources(config.url, config.mirrors)
                val failures = ArrayList<String>()
                sourceLoop@ for (source in sources) {
                    for (attempt in 1..ModelDownloadPlan.MAX_ATTEMPTS_PER_SOURCE) {
                        try {
                            downloadFromSource(source, config, partial, modelId, onProgress)
                            if (!installVerifiedModel(partial, target, config)) {
                                throw IOException("Downloaded file failed the size or checksum check")
                            }
                            ok = true
                            break@sourceLoop
                        } catch (e: IOException) {
                            val detail = e.message ?: e.javaClass.simpleName
                            failures += "${ModelDownloadPlan.hostOf(source)}: $detail"
                            Log.w(TAG, "Model download from ${ModelDownloadPlan.hostOf(source)} failed (try $attempt/${ModelDownloadPlan.MAX_ATTEMPTS_PER_SOURCE}): $detail")
                            if (attempt < ModelDownloadPlan.MAX_ATTEMPTS_PER_SOURCE) {
                                try { Thread.sleep(ModelDownloadPlan.backoffMillis(attempt)) } catch (_: InterruptedException) {}
                            }
                        }
                    }
                }
                if (!ok) throw IOException(ModelDownloadPlan.failureMessage(failures))
                downloadProgressMap[modelId] = 100
                onProgress?.invoke(100)
            } catch (e: Exception) {
                Log.e(TAG, "Download failed for $modelId", e)
                error = e.message ?: "Download failed. Check your connection and free storage."
            } finally {
                downloadingMap[modelId] = false
            }
            setLastDownloadError(modelId, if (ok) null else error)
            deliverOnMain { onComplete?.invoke(ok, error) }
        }
    }

    /** Last download failure kept for the model tile, so it stays visible after the snackbar. */
    fun getLastDownloadError(modelId: String): String? =
        modelPrefs().getString("download_error_$modelId", null)

    private fun setLastDownloadError(modelId: String, message: String?) {
        val editor = modelPrefs().edit()
        if (message == null) editor.remove("download_error_$modelId") else editor.putString("download_error_$modelId", message)
        editor.apply()
    }

    private fun modelPrefs() =
        context.getSharedPreferences("replier_local_model", Context.MODE_PRIVATE)

    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    private fun deliverOnMain(block: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    /**
     * One download attempt from one source. Resumes from the .part file when it
     * can, follows redirects by hand (so an insecure hop is refused), and throws
     * IOException with a readable reason on anything else.
     */
    private fun downloadFromSource(
        sourceUrl: String,
        config: ModelConfig,
        partial: File,
        modelId: String,
        onProgress: ((Int) -> Unit)?,
    ) {
        var offset = ModelDownloadPlan.nextOffset(partial.length(), config.sizeBytes)
        var next = URL(sourceUrl)
        var redirects = 0
        var conn: HttpURLConnection? = null
        try {
            while (true) {
                if (next.protocol != "https") throw IOException("Download redirected to an insecure URL")
                val c = next.openConnection() as HttpURLConnection
                conn = c
                c.connectTimeout = ModelDownloadPlan.CONNECT_TIMEOUT_MS
                c.readTimeout = ModelDownloadPlan.READ_TIMEOUT_MS
                c.instanceFollowRedirects = false
                c.useCaches = false
                c.setRequestProperty("User-Agent", ModelDownloadPlan.USER_AGENT)
                c.setRequestProperty("Accept-Encoding", "identity")
                if (offset > 0) c.setRequestProperty("Range", "bytes=$offset-")
                val code = c.responseCode
                if (code in 300..399) {
                    if (++redirects > 10) throw IOException("Too many download redirects")
                    val location = c.getHeaderField("Location") ?: throw IOException("Missing redirect destination")
                    next = URL(next, location)
                    c.disconnect(); conn = null
                    continue
                }
                if (code == 416) {
                    partial.delete()
                    throw IOException("The server rejected the resume point; starting again from zero")
                }
                if (code == 200) offset = 0
                if (code != 200 && code != 206) throw IOException("Model server returned HTTP $code")
                if (code == 206) {
                    val range = c.getHeaderField("Content-Range")
                    if (range == null || !range.startsWith("bytes $offset-")) {
                        partial.delete()
                        throw IOException("The server sent an unexpected byte range; starting again from zero")
                    }
                }
                break
            }
            var totalRead = offset
            conn!!.inputStream.use { input ->
                FileOutputStream(partial, offset > 0).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        totalRead += count
                        if (totalRead > config.sizeBytes) throw IOException("Server sent more data than the model should be")
                        val progress = (totalRead * 100 / config.sizeBytes).toInt().coerceIn(0, 99)
                        if (progress != downloadProgressMap[modelId]) {
                            downloadProgressMap[modelId] = progress
                            onProgress?.invoke(progress)
                        }
                    }
                }
            }
            if (partial.length() != config.sizeBytes) {
                throw IOException(
                    "Connection stopped at ${ModelDownloadPlan.megabytes(partial.length())} of " +
                        "${ModelDownloadPlan.megabytes(config.sizeBytes)} MB"
                )
            }
        } finally {
            conn?.disconnect()
        }
    }

    /** Size, GGUF header and SHA-256 must all match before the file replaces the model. */
    private fun installVerifiedModel(partial: File, target: File, config: ModelConfig): Boolean {
        if (!partial.exists() || partial.length() != config.sizeBytes) return false
        if (!validGguf(partial)) {
            partial.delete()
            return false
        }
        val hash = sha256Hex(partial)
        if (hash != config.sha256) {
            Log.e(TAG, "Model checksum mismatch: got $hash expected ${config.sha256}")
            partial.delete()
            return false
        }
        if (target.exists() && !target.delete()) throw IOException("Could not replace the old model file")
        if (!partial.renameTo(target)) throw IOException("Could not save the model into app storage")
        return true
    }

    private fun sha256Hex(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun deleteModel(modelId: String) {
        val config = MODEL_REGISTRY[modelId] ?: return
        // Release loaded model first
        loadedModels.remove(modelId)?.let {
            try { Llama.releaseModel(it) } catch (_: Exception) {}
        }
        val file = getModelFile(config)
        if (file.exists()) file.delete()
    }

    /**
     * Warm the default local model in the background when the service starts,
     * so the first reply does not wait on a ~1GB model load. No-op unless the
     * model is already downloaded.
     */
    fun preloadModel(modelId: String = "llama_3_2_1b") {
        if (loadedModels.containsKey(modelId) || !isModelAvailable(modelId)) return
        preloadExecutor.execute {
            try {
                Log.d(TAG, "Preloading local model $modelId")
                loadModel(modelId)
            } catch (e: Throwable) {
                Log.e(TAG, "Model preload failed for $modelId", e)
            }
        }
    }

    private fun loadModel(modelId: String): LlamaModel? = synchronized(loadLock) {
        loadedModels[modelId]?.let { return@synchronized it }
        val config = MODEL_REGISTRY[modelId] ?: run {
            if (modelId != "llama_3_2_1b") {
                Log.w(TAG, "Unknown local model $modelId - falling back to llama_3_2_1b")
                return loadModel("llama_3_2_1b")
            }
            return@synchronized null
        }
        try {
            val modelFile = getModelFile(config)
            if (!modelFile.exists()) {
                Log.w(TAG, "Model file not found for $modelId")
                return@synchronized null
            }

            val loaded = runBlocking {
                Llama.loadModel(
                    modelPath = modelFile.absolutePath,
                    config = LlamaConfig(contextSize = config.contextSize, threads = config.threads)
                )
            }
            loadedModels[modelId] = loaded
            Log.d(TAG, "Model $modelId loaded successfully")
            return@synchronized loaded
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to load model $modelId", e)
            return@synchronized null
        }
    }

    fun getAiReply(
        modelId: String,
        senderName: String,
        incomingMessage: String,
        systemPrompt: String,
        conversationHistory: List<ConversationHistory.ChatMessage> = emptyList(),
        callback: (String?, AiUsage?) -> Unit,
    ) {
        getAiReplyBatch(modelId, senderName, listOf(incomingMessage), systemPrompt, conversationHistory, callback = callback)
    }

    fun getAiReplyBatch(
        modelId: String,
        senderName: String,
        incomingMessages: List<String>,
        systemPrompt: String,
        conversationHistory: List<ConversationHistory.ChatMessage> = emptyList(),
        shouldContinue: () -> Boolean = { true },
        remainingBudgetMs: (() -> Long)? = null,
        callback: (String?, AiUsage?) -> Unit,
    ) {
        val queuedAt = android.os.SystemClock.elapsedRealtime()
        fun budget() = remainingBudgetMs?.invoke()
            ?: (AnalysisAttempts.LIMIT_MS - (android.os.SystemClock.elapsedRealtime() - queuedAt)).coerceAtLeast(0)

        // Single-flight callback + queue watchdog. The inference executor is
        // single-threaded and llama JNI cannot be interrupted; if a previous
        // call wedges inside native code, queued requests would wait forever
        // with no callback (the "stuck, nothing happens" state). The watchdog
        // fires the error callback if this request never STARTS within its
        // budget, so the failure always surfaces instead of hanging silently.
        val started = java.util.concurrent.atomic.AtomicBoolean(false)
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        fun fireOnce(reply: String?, usage: AiUsage?) {
            if (finished.compareAndSet(false, true)) callback(reply, usage)
        }
        queueWatchdogHandler.postDelayed({
            if (started.compareAndSet(false, true)) {
                android.util.Log.w(TAG, "Reply for $senderName never started within budget - inference executor stuck behind a hung native call")
                fireOnce(null, AiUsage(error = "Local model busy: a previous reply never finished. Please reopen the app."))
            }
        }, budget().coerceAtLeast(1))

        executor.execute {
            if (!started.compareAndSet(false, true)) return@execute
            try {
                if (!shouldContinue() || budget() <= 0) {
                    fireOnce(null, AiUsage(error = "Analysis expired before model load"))
                    return@execute
                }
                if (!isModelAvailable(modelId)) {
                    fireOnce(null, AiUsage(error = "Model not downloaded"))
                    return@execute
                }

                val loadedModel = loadModel(modelId)
                if (loadedModel == null) {
                    fireOnce(null, AiUsage(error = "Failed to load model"))
                    return@execute
                }

                if (!shouldContinue() || budget() <= 0) {
                    fireOnce(null, AiUsage(error = "Analysis expired during model load"))
                    return@execute
                }
                val combinedMessage = incomingMessages.joinToString("\n") { it }
                if (combinedMessage.isBlank()) {
                    fireOnce(null, AiUsage(error = "Empty incoming message"))
                    return@execute
                }

                Log.d(TAG, "Pipeline event")

                val prompt = buildPrompt(modelId, systemPrompt, conversationHistory, combinedMessage, senderName)
                Log.d(TAG, "Running inference for $modelId (prompt: ${prompt.length} chars)")

                val result = runBlocking {
                    withTimeoutOrNull(budget().coerceAtLeast(1)) {
                        Llama.complete(
                            model = loadedModel,
                            prompt = prompt,
                            maxTokens = 40
                        )
                    }
                }

                // llama JNI is not assumed cancellable. Never surface a late
                // answer, even if it ignores coroutine cancellation.
                if (!shouldContinue() || budget() <= 0) {
                    fireOnce(null, AiUsage(error = "Analysis timed out"))
                    return@execute
                }
                if (result == null) {
                    Log.e(TAG, "Inference timed out for $modelId")
                    fireOnce(null, AiUsage(error = "Inference timed out"))
                } else {
                    val reply = result.text?.trim()
                    Log.d(TAG, "Raw inference result for $modelId: '${reply?.take(200) ?: "NULL"}'")
                    if (reply != null && reply.isNotBlank()) {
                        val cleanReply = postProcess(reply, senderName, combinedMessage)
                        Log.d(TAG, "Inference complete for $modelId: ${result.tokensPerSecond} tok/s")
                        if (cleanReply.isNotBlank()) {
                            Log.d(TAG, "Local AI final reply ($modelId): '$cleanReply'")
                            fireOnce(cleanReply, AiUsage(tokensUsed = prompt.length / 4 + cleanReply.length / 4))
                        } else {
                            Log.e(TAG, "Clean reply is blank after postProcess for $modelId")
                            fireOnce(null, AiUsage(error = "Local model reply was empty after cleanup (raw ${reply.length} chars)"))
                        }
                    } else {
                        Log.e(TAG, "Raw reply is null or empty for $modelId")
                        fireOnce(null, AiUsage(error = "Local model returned no text"))
                    }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Inference failed for $modelId", e)
                fireOnce(null, AiUsage(error = e.message ?: e.javaClass.simpleName))
            }
        }
    }

    private fun buildSystemPrompt(userSystemPrompt: String, senderName: String = "User"): String {
        return CloudAiRequestBuilder.buildFormattedSystemPrompt(userSystemPrompt, senderName)
    }

    private fun buildPrompt(
        modelId: String,
        systemPrompt: String,
        history: List<ConversationHistory.ChatMessage>,
        incomingMessage: String,
        senderName: String = "User"
    ): String {
        val sb = StringBuilder()
        
        val optimizedSystemPrompt = buildSystemPrompt(systemPrompt, senderName)
        
        run {
            // Llama 3.2 Instruct chat template (for 1B)
            sb.append("${LLAMA_BEGIN}${LLAMA_HDR_START}system${LLAMA_HDR_END}\n\n$optimizedSystemPrompt${LLAMA_EOT}\n")

            for (msg in history) {
                val role = if (msg.role == "user") "user" else "assistant"
                val content = if (msg.role == "user" && !msg.content.startsWith("$senderName:")) {
                    "$senderName: ${msg.content}"
                } else {
                    msg.content
                }
                sb.append("${LLAMA_HDR_START}$role${LLAMA_HDR_END}\n\n$content${LLAMA_EOT}\n")
            }

            val currentTurnContent = if (!incomingMessage.startsWith("$senderName:")) {
                "$senderName: $incomingMessage"
            } else {
                incomingMessage
            }
            sb.append("${LLAMA_HDR_START}user${LLAMA_HDR_END}\n\n$currentTurnContent${LLAMA_EOT}\n")
            sb.append("${LLAMA_HDR_START}assistant${LLAMA_HDR_END}\n\n")
        }
        
        val finalPrompt = sb.toString()
        Log.d(TAG, "Built prompt for $modelId (${finalPrompt.length} chars)")
        return finalPrompt
    }

    private fun postProcess(text: String, senderName: String = "", incomingMessage: String = ""): String {
        Log.d(TAG, "postProcess input: '${text.take(200)}'")
        val finalResult = AiReplyCleaner.clean(text, senderName, incomingMessage)
        Log.d(TAG, "postProcess output: '$finalResult'")
        return finalResult
    }

    fun close() {
        loadedModels.values.forEach {
            try { Llama.releaseModel(it) } catch (_: Exception) {}
        }
        loadedModels.clear()
        executor.shutdown()
        preloadExecutor.shutdown()
    }
}

/**
 * Pure decisions for the local-model download: which sources to try, how long
 * to wait between attempts, and how a failure reads. No Android types, so it
 * is unit tested on the JVM.
 */
object ModelDownloadPlan {
    const val MAX_ATTEMPTS_PER_SOURCE = 4
    const val FREE_SPACE_HEADROOM = 100_000_000L
    const val CONNECT_TIMEOUT_MS = 30_000
    const val READ_TIMEOUT_MS = 60_000
    const val USER_AGENT = "Replier Android model download"

    fun sources(primary: String, mirrors: List<String> = emptyList()): List<String> =
        (listOf(primary) + mirrors)
            .map { it.trim() }
            .filter { it.startsWith("https://") && it.length > 8 }
            .distinct()

    fun hostOf(url: String): String = try {
        java.net.URI(url).host ?: "model server"
    } catch (_: Exception) {
        "model server"
    }

    fun backoffMillis(attempt: Int): Long = when {
        attempt <= 1 -> 2_000L
        attempt == 2 -> 5_000L
        attempt == 3 -> 10_000L
        else -> 20_000L
    }

    /** Bytes already on disk that can be kept and resumed from. */
    fun nextOffset(partialLength: Long, expectedBytes: Long): Long =
        if (partialLength in 0..expectedBytes) partialLength else 0L

    fun megabytes(bytes: Long): Long = bytes / 1_000_000L

    fun failureMessage(failures: List<String>): String {
        val distinct = failures.distinct()
        if (distinct.isEmpty()) return "Download failed. Check your connection and try again."
        return "Download failed: " + distinct.joinToString("; ")
    }
}
