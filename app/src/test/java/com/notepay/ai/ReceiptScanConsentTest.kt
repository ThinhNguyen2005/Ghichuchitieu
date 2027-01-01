package com.notepay.ai

import android.graphics.Bitmap
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import com.google.common.truth.Truth.assertThat
import com.notepay.BuildConfig
import com.notepay.R
import com.notepay.data.datastore.AiSettingsDataStore
import com.notepay.data.security.JvmAesGcmSecretCipher
import com.notepay.domain.ingestion.ParsedTransactionResult
import com.notepay.domain.ingestion.RawTransactionPayload
import com.notepay.domain.ingestion.TransactionAnalyzer
import com.notepay.domain.ingestion.TransactionInputSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Uses the actual scanner pipeline and file-backed consent store. Only OCR text and the HTTP
 * transport are controlled: no account information, provider key or live HTTP is involved.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReceiptScanConsentTest {
    @get:Rule
    val files = TemporaryFolder()

    @Test
    fun `OCR keeps extracted amount but drops the full receipt note fallback`() = runBlocking {
        val advisor = mockk<CloudGeminiAdvisor>()
        coEvery { advisor.captureReceiptConsentRevision() } returns null
        val scanner = LocalTransactionImageScanner(RuntimeEnvironment.getApplication(), advisor, Dispatchers.Default)
        val uri = receiptImageUri()
        val accountLine = "Số tài khoản 123456789"

        val withoutNote = scanner.scan(uri) { listOf(accountLine, "mua 500") }
        assertThat(withoutNote.source).isEqualTo(LocalImageScanResult.Source.OCR)
        assertThat(withoutNote.amountInput).isEqualTo("500")
        assertThat(withoutNote.note).isNull()

        val withNote = scanner.scan(uri) { listOf(accountLine, "mua 500 Cà phê") }
        assertThat(withNote.source).isEqualTo(LocalImageScanResult.Source.OCR)
        assertThat(withNote.amountInput).isEqualTo("500")
        assertThat(withNote.note).isEqualTo("Cà phê")
        coVerify(exactly = 0) { advisor.extractReceiptInfo(any(), any()) }
    }

    @Test
    fun `cloud receipt note drops raw and redacted echoes but keeps legitimate fields`() = runBlocking {
        val advisor = mockk<CloudGeminiAdvisor>()
        coEvery { advisor.captureReceiptConsentRevision() } returns 1L
        val scanner = LocalTransactionImageScanner(RuntimeEnvironment.getApplication(), advisor, Dispatchers.Default)
        val uri = receiptImageUri()
        val source = listOf("TRACE QZXCVBNM", "Synthetic receipt")
        val rawText = source.joinToString("\n")
        val payload = RawTransactionPayload(rawText = rawText, source = TransactionInputSource.OCR_SCREENSHOT)
        assertThat(TransactionAnalyzer.analyze(payload)).isInstanceOf(ParsedTransactionResult.Unrecognized::class.java)
        val redactedText = ReceiptOcrPiiRedactor.redact(rawText)
        assertThat(redactedText).doesNotContain("QZXCVBNM")
        val redactedEcho = redactedText.replace("\n", "   ")

        val expectedNote = "Cửa hàng mẫu"
        for ((merchant, note) in listOf(expectedNote to rawText, redactedEcho to expectedNote)) {
            coEvery { advisor.extractReceiptInfo(rawText, 1L) } returns SmartReceiptExtractionResult(
                amountInCents = 50_000L,
                merchant = merchant,
                note = note,
            )
            val result = scanner.scan(uri) { source }
            assertThat(result.source).isEqualTo(LocalImageScanResult.Source.CLOUD_AI)
            assertThat(result.amountInput).isEqualTo("500")
            assertThat(result.note).isEqualTo(expectedNote)
        }
        coVerify(exactly = 2) { advisor.extractReceiptInfo(rawText, 1L) }
    }

    @Test
    fun `revoking and regranting during OCR cannot revive a scan`() = runBlocking {
        verifyScanConsent(initiallyGranted = true)
    }

    @Test
    fun `granting consent during OCR cannot authorize an existing scan`() = runBlocking {
        verifyScanConsent(initiallyGranted = false)
    }

    @Test
    fun `legacy true flags cannot send receipt until both permissions are explicitly confirmed`() = runBlocking {
        val job = SupervisorJob()
        try {
            val disk = PreferenceDataStoreFactory.create(
                scope = CoroutineScope(job + Dispatchers.IO),
                produceFile = { files.root.resolve("legacy-receipt.preferences_pb") },
            )
            val cipher = JvmAesGcmSecretCipher()
            disk.edit {
                it[AiSettingsDataStore.KEY_CLOUD_AI_ENABLED] = true
                it[AiSettingsDataStore.KEY_SMART_RECEIPT_AI_ENABLED] = true
                it[AiSettingsDataStore.KEY_GEMINI_API_KEY] = cipher.encrypt("synthetic-legacy-key")
            }
            val settings = AiSettingsDataStore(cipher, disk, smartReceiptFallbackAllowed = true)
            val transport = mockk<GeminiRestClient>()
            val advisor = CloudGeminiAdvisor(
                context = RuntimeEnvironment.getApplication(),
                aiSettings = settings,
                geminiNanoAdvisor = mockk(),
                ioDispatcher = Dispatchers.IO,
                restClient = transport,
            )
            val receipt = "Synthetic receipt"
            assertThat(advisor.captureReceiptConsentRevision()).isNull()
            assertThat(advisor.extractReceiptInfo(receipt, advisor.captureReceiptConsentRevision())).isNull()
            settings.setGeminiApiKey("synthetic-new-key")
            assertThat(advisor.captureReceiptConsentRevision()).isNull()
            settings.setCloudAiEnabled(true)
            assertThat(advisor.captureReceiptConsentRevision()).isNull()
            verify(exactly = 0) {
                transport.generateContent(any(), any(), any(), any(), any(), any(), any(), any())
            }

            every {
                transport.generateContent(
                    modelName = AiSettingsDataStore.DEFAULT_MODEL,
                    apiKey = "synthetic-new-key",
                    prompt = any(),
                    temperature = any(),
                    maxOutputTokens = any(),
                    responseMimeType = "application/json",
                    responseSchema = any(),
                    timeoutMillis = any(),
                )
            } returns """{"amount":12345}"""
            settings.setSmartReceiptAiEnabled(true)
            val fresh = checkNotNull(advisor.captureReceiptConsentRevision())
            assertThat(advisor.extractReceiptInfo(receipt, fresh)?.amountInCents).isEqualTo(1_234_500L)
            verify(exactly = 1) {
                transport.generateContent(any(), any(), any(), any(), any(), any(), any(), any())
            }
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun `build gate controls receipt fallback without changing saved consent or local OCR`() = runBlocking {
        verifyScanConsent(initiallyGranted = true, useBuildGate = true)
    }

    private suspend fun verifyScanConsent(
        initiallyGranted: Boolean,
        useBuildGate: Boolean = false,
    ) = withTimeout(30_000L) {
        val storeJob = SupervisorJob()
        try {
            val preferences = PreferenceDataStoreFactory.create(
                scope = CoroutineScope(storeJob + Dispatchers.IO),
                produceFile = { files.root.resolve("receipt.preferences_pb") },
            )
            val cipher = JvmAesGcmSecretCipher()
            val settings = AiSettingsDataStore(cipher, preferences, smartReceiptFallbackAllowed = true)
            settings.setGeminiApiKey("test-only-key")
            settings.setCloudAiEnabled(true)
            settings.setSmartReceiptAiEnabled(initiallyGranted)
            val context = RuntimeEnvironment.getApplication()
            val transport = mockk<GeminiRestClient>()
            every {
                transport.generateContent(
                    modelName = AiSettingsDataStore.DEFAULT_MODEL,
                    apiKey = "test-only-key",
                    prompt = any(),
                    temperature = any(),
                    maxOutputTokens = any(),
                    responseMimeType = "application/json",
                    responseSchema = any(),
                    timeoutMillis = any(),
                )
            } returns """{"amount":12345}"""
            val advisor = CloudGeminiAdvisor(
                context = context,
                aiSettings = if (useBuildGate) AiSettingsDataStore(cipher, preferences) else settings,
                geminiNanoAdvisor = mockk(),
                ioDispatcher = Dispatchers.IO,
                restClient = transport,
            )
            val scanner = LocalTransactionImageScanner(context, advisor, Dispatchers.Default)
            val uri = receiptImageUri()
            val ocrStarted = CompletableDeferred<Unit>()
            val releaseOcr = CompletableDeferred<Unit>()
            val oldScan = async {
                scanner.scan(uri) {
                    ocrStarted.complete(Unit)
                    releaseOcr.await()
                    listOf("Synthetic receipt")
                }
            }

            ocrStarted.await()
            if (initiallyGranted) {
                settings.setSmartReceiptAiEnabled(false)
            }
            settings.setSmartReceiptAiEnabled(true)
            releaseOcr.complete(Unit)

            val stale = oldScan.await()
            assertThat(stale.source).isNull()
            assertThat(stale.amountInput).isNull()
            assertThat(stale.message).isEqualTo(context.getString(R.string.image_scan_amount_not_found))
            verify(exactly = 0) {
                transport.generateContent(any(), any(), any(), any(), any(), any(), any(), any())
            }

            val fresh = scanner.scan(uri) { listOf("Synthetic receipt") }
            val allowed = !useBuildGate || BuildConfig.ALLOW_SMART_RECEIPT_FALLBACK
            if (allowed) {
                assertThat(fresh.source).isEqualTo(LocalImageScanResult.Source.CLOUD_AI)
                assertThat(fresh.amountInput).isEqualTo("12345")
            } else {
                assertThat(fresh.source).isNull()
                assertThat(fresh.amountInput).isNull()
                assertThat(fresh.message).isEqualTo(context.getString(R.string.image_scan_amount_not_found))
            }
            val expectedCalls = if (allowed) 1 else 0
            verify(exactly = expectedCalls) {
                transport.generateContent(any(), any(), any(), any(), any(), any(), any(), any())
            }

            if (!useBuildGate) settings.setSmartReceiptAiEnabled(false)
            val local = scanner.scan(uri) { listOf("GD -50,000 VND") }
            assertThat(local.source).isEqualTo(LocalImageScanResult.Source.OCR)
            assertThat(local.amountInput).isEqualTo("50000")
            if (useBuildGate) {
                assertThat(settings.cloudAiEnabled.first()).isTrue()
                assertThat(settings.smartReceiptAiEnabled.first()).isTrue()
                assertThat(settings.geminiApiKey.first()).isEqualTo("test-only-key")
            }
            verify(exactly = expectedCalls) {
                transport.generateContent(any(), any(), any(), any(), any(), any(), any(), any())
            }
        } finally {
            storeJob.cancelAndJoin()
        }
    }

    private fun receiptImageUri(): Uri {
        val image = files.newFile("receipt.png")
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        try {
            image.outputStream().use { stream ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
            }
        } finally {
            bitmap.recycle()
        }
        return Uri.fromFile(image)
    }
}
