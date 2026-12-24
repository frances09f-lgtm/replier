package com.replier.replier.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelDownloadPlanTest {

    private val hf = "https://huggingface.co/bartowski/Llama-3.2-1B-Instruct-GGUF/resolve/main/Llama-3.2-1B-Instruct-Q4_K_M.gguf"
    private val gh = "https://github.com/frances09f-lgtm/replier/releases/download/model-llama-3.2-1b/llama-3.2-1b-instruct-q4_k_m.gguf"

    @Test
    fun sources_keepsPrimaryFirstThenMirrors() {
        assertEquals(listOf(hf, gh), ModelDownloadPlan.sources(hf, listOf(gh)))
    }

    @Test
    fun sources_dropsDuplicatesBlankAndInsecureUrls() {
        val sources = ModelDownloadPlan.sources(
            hf,
            listOf("  $hf  ", "", "http://example.com/model.gguf", gh, gh)
        )
        assertEquals(listOf(hf, gh), sources)
    }

    @Test
    fun sources_alwaysHasAtLeastThePrimary() {
        assertEquals(listOf(hf), ModelDownloadPlan.sources(hf))
    }

    @Test
    fun hostOf_namesTheServerForTheErrorMessage() {
        assertEquals("huggingface.co", ModelDownloadPlan.hostOf(hf))
        assertEquals("github.com", ModelDownloadPlan.hostOf(gh))
        assertEquals("model server", ModelDownloadPlan.hostOf("not a url"))
    }

    @Test
    fun backoff_growsAndThenStopsGrowing() {
        assertEquals(2_000L, ModelDownloadPlan.backoffMillis(1))
        assertEquals(5_000L, ModelDownloadPlan.backoffMillis(2))
        assertEquals(10_000L, ModelDownloadPlan.backoffMillis(3))
        assertEquals(20_000L, ModelDownloadPlan.backoffMillis(4))
        assertEquals(20_000L, ModelDownloadPlan.backoffMillis(9))
    }

    @Test
    fun nextOffset_resumesFromWhatIsOnDisk() {
        assertEquals(0L, ModelDownloadPlan.nextOffset(0L, 807_694_464L))
        assertEquals(123_456L, ModelDownloadPlan.nextOffset(123_456L, 807_694_464L))
        assertEquals(807_694_464L, ModelDownloadPlan.nextOffset(807_694_464L, 807_694_464L))
    }

    @Test
    fun nextOffset_restartsWhenThePartialFileIsLongerThanTheModel() {
        assertEquals(0L, ModelDownloadPlan.nextOffset(807_694_465L, 807_694_464L))
        assertEquals(0L, ModelDownloadPlan.nextOffset(-1L, 807_694_464L))
    }

    @Test
    fun failureMessage_namesEveryDistinctReason() {
        val message = ModelDownloadPlan.failureMessage(
            listOf("huggingface.co: Model server returned HTTP 403", "huggingface.co: Model server returned HTTP 403")
        )
        assertTrue(message.startsWith("Download failed:"))
        assertEquals(1, message.split("Model server returned HTTP 403").size - 1)
    }

    @Test
    fun failureMessage_hasAFallbackWhenNothingWasRecorded() {
        assertEquals("Download failed. Check your connection and try again.", ModelDownloadPlan.failureMessage(emptyList()))
    }

    @Test
    fun megabytes_isReadableNotExact() {
        assertEquals(807L, ModelDownloadPlan.megabytes(807_694_464L))
        assertFalse(ModelDownloadPlan.megabytes(999_999L) > 1L)
    }
}
