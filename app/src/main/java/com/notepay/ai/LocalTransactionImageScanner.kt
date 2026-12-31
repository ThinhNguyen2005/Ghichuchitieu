package com.notepay.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.notepay.R
import dagger.hilt.android.qualifiers.ApplicationContext
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import com.notepay.di.DefaultDispatcher
import androidx.core.graphics.scale

/** Result is intentionally limited to a draft amount; the original image is never persisted. */
data class LocalImageScanResult(
    val amountInput: String? = null,
    val note: String? = null,
    val message: String,
    val source: Source? = null,
    val isAiKeyOrQuotaError: Boolean = false,
) {
    enum class Source { VIET_QR, OCR, CLOUD_AI }
}

/**
 * Reads a user-selected screenshot on-device before any optional cloud fallback.
 * VietQR's EMV amount (tag 54) is preferred; otherwise ML Kit OCR selects a conservative amount
 * candidate and never uses account numbers or balances as a draft amount.
 * When regex heuristics fail, optionally enhances extraction via Cloud Gemini if configured.
 */
@Singleton
class LocalTransactionImageScanner @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val cloudAdvisor: CloudGeminiAdvisor,
    @param:DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
) {
    suspend fun scan(uri: Uri): LocalImageScanResult = scan(uri, ::recognizeLines)

    internal suspend fun scan(
        uri: Uri,
        recognize: suspend (Bitmap) -> List<String>,
    ): LocalImageScanResult = withContext(defaultDispatcher) {
        val consentRevision = cloudAdvisor.captureReceiptConsentRevision()
        val bitmap = decodeBitmap(uri)
            ?: return@withContext LocalImageScanResult(message = context.getString(R.string.image_scan_read_error))
        try {
            val vietQrAmount = extractVietQrAmount(bitmap)
            if (vietQrAmount != null) {
                return@withContext LocalImageScanResult(
                    amountInput = vietQrAmount.toString(),
                    message = context.getString(R.string.image_scan_vietqr_success),
                    source = LocalImageScanResult.Source.VIET_QR,
                )
            }

            val reconstructedLines = recognize(bitmap)
            val fullRawText = reconstructedLines.joinToString("\n")
            val normalizedOcrText = fullRawText.normalizedReceiptText()
            val payload = com.notepay.domain.ingestion.RawTransactionPayload(
                rawText = fullRawText,
                source = com.notepay.domain.ingestion.TransactionInputSource.OCR_SCREENSHOT
            )
            when (val result = com.notepay.domain.ingestion.TransactionAnalyzer.analyze(payload)) {
                is com.notepay.domain.ingestion.ParsedTransactionResult.Success -> {
                    val majorUnits = result.amount.amountInCents / 100L
                    LocalImageScanResult(
                        amountInput = majorUnits.toString(),
                        note = result.note.takeUnlessOcrEcho(normalizedOcrText),
                        message = context.getString(R.string.image_scan_ocr_success),
                        source = LocalImageScanResult.Source.OCR,
                    )
                }

                is com.notepay.domain.ingestion.ParsedTransactionResult.Unrecognized -> {
                    val aiExtraction = cloudAdvisor.extractReceiptInfo(fullRawText, consentRevision)

                    if (aiExtraction?.amountInCents != null) {
                        val majorUnits = aiExtraction.amountInCents / 100L
                        val redactedOcrText = ReceiptOcrPiiRedactor.redact(fullRawText).normalizedReceiptText()
                        val noteText = listOfNotNull(aiExtraction.merchant, aiExtraction.note)
                            .mapNotNull { it.takeUnlessOcrEcho(normalizedOcrText, redactedOcrText) }
                            .joinToString(" - ")
                            .takeIf { it.isNotBlank() }
                        LocalImageScanResult(
                            amountInput = majorUnits.toString(),
                            note = noteText,
                            message = context.getString(R.string.image_scan_ai_success),
                            source = LocalImageScanResult.Source.CLOUD_AI,
                        )
                    } else {
                        // Fallback to extraction from candidates if raw string wasn't structured
                        val fallbackAmount = extractAmount(reconstructedLines)
                        if (fallbackAmount != null) {
                            LocalImageScanResult(
                                amountInput = fallbackAmount.toString(),
                                message = context.getString(R.string.image_scan_ocr_success),
                                source = LocalImageScanResult.Source.OCR,
                            )
                        } else if (aiExtraction?.isAiAuthOrQuotaError == true) {
                            LocalImageScanResult(
                                message = context.getString(R.string.ocr_ai_quota_or_key_error),
                                isAiKeyOrQuotaError = true,
                            )
                        } else {
                            LocalImageScanResult(message = context.getString(R.string.image_scan_amount_not_found))
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            LocalImageScanResult(message = context.getString(R.string.image_scan_read_error))
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun String.takeUnlessOcrEcho(vararg ocrTexts: String): String? {
        val normalized = normalizedReceiptText()
        if (normalized.isEmpty()) return null
        return takeUnless { ocrTexts.any { normalized.equals(it, ignoreCase = true) } }
    }

    private fun String.normalizedReceiptText(): String = trim().replace(RECEIPT_WHITESPACE, " ")

    private suspend fun recognizeLines(bitmap: Bitmap): List<String> {
        val recognizer: TextRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        return try {
            reconstructHorizontalLines(recognizer.process(InputImage.fromBitmap(bitmap, 0)).await())
        } finally {
            runCatching { recognizer.close() }
        }
    }

    private fun decodeBitmap(uri: Uri): Bitmap? {
        return try {
            val resolver = context.contentResolver
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val width = bounds.outWidth
            val height = bounds.outHeight
            if (width <= 0 || height <= 0) return null

            var sampleSize = 1
            while (width / sampleSize > MAX_IMAGE_SIDE || height / sampleSize > MAX_IMAGE_SIDE) {
                sampleSize *= 2
            }
            val options = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        } catch (_: Throwable) {
            null
        }
    }

    private fun extractVietQrAmount(bitmap: Bitmap): Long? {
        var qrBitmap: Bitmap? = null
        return try {
            val maxQrSide = 1024
            qrBitmap = if (bitmap.width > maxQrSide || bitmap.height > maxQrSide) {
                val scale = maxQrSide.toFloat() / kotlin.math.max(bitmap.width, bitmap.height)
                bitmap.scale((bitmap.width * scale).toInt(), (bitmap.height * scale).toInt())
            } else {
                bitmap
            }
            val pixels = IntArray(qrBitmap.width * qrBitmap.height)
            qrBitmap.getPixels(pixels, 0, qrBitmap.width, 0, 0, qrBitmap.width, qrBitmap.height)
            val source = RGBLuminanceSource(qrBitmap.width, qrBitmap.height, pixels)
            val payload = QRCodeReader()
                .decode(BinaryBitmap(HybridBinarizer(source)))
                .text
            parseEmvAmount(payload)
        } catch (_: Throwable) {
            null
        } finally {
            if (qrBitmap != null && qrBitmap !== bitmap && !qrBitmap.isRecycled) {
                qrBitmap.recycle()
            }
        }
    }

    private fun extractAmount(lines: List<String>): Long? {
        val candidates = lines.flatMap { line ->
            amountPattern.findAll(line).mapNotNull { match ->
                val raw = match.value
                val value = raw.filter(Char::isDigit).toLongOrNull() ?: return@mapNotNull null
                val normalizedLine = normalize(line)
                val hasCurrency = currencyPattern.containsMatchIn(raw)
                val hasStructure = raw.any { it == '.' || it == ',' || it == ' ' }
                val hasAmountContext = amountMarkers.any { it in normalizedLine }
                val hasEvidence = hasCurrency || hasStructure || hasAmountContext
                if (value !in 1..9_999_999_999L || !hasEvidence) {
                    return@mapNotNull null
                }
                var score = 0
                if (hasAmountContext) score += 5
                if (hasCurrency) score += 3
                if (hasStructure) score += 1
                if (balanceMarkers.any { it in normalizedLine }) score -= 8
                if (accountMarkers.any { it in normalizedLine }) score -= 6
                AmountCandidate(value, score)
            }
        }
        return candidates
            .filter { it.score >= 2 }
            .maxWithOrNull(compareBy<AmountCandidate> { it.score }.thenBy { it.value })
            ?.value
    }

    private fun reconstructHorizontalLines(text: com.google.mlkit.vision.text.Text): List<String> {
        val linesWithRect = text.textBlocks.flatMap { block ->
            block.lines.mapNotNull { line ->
                val rect = line.boundingBox ?: return@mapNotNull null
                LineWithBoundingBox(line.text, rect)
            }
        }
        if (linesWithRect.isEmpty()) return emptyList()

        // Sắp xếp các dòng từ trên xuống dưới theo tọa độ y (top)
        val sortedByTop = linesWithRect.sortedBy { it.rect.top }

        val rows = mutableListOf<MutableList<LineWithBoundingBox>>()

        for (line in sortedByTop) {
            var placed = false
            for (row in rows) {
                val representative = row.first()
                val repHeight = representative.rect.bottom - representative.rect.top
                val lineHeight = line.rect.bottom - line.rect.top
                val minHeight = kotlin.math.min(repHeight, lineHeight)

                val repCenter = (representative.rect.top + representative.rect.bottom) / 2
                val lineCenter = (line.rect.top + line.rect.bottom) / 2
                val centerDiff = kotlin.math.abs(repCenter - lineCenter)
                val threshold = minHeight * 0.5f // Lệch tâm không quá 50% chiều cao dòng

                if (centerDiff < threshold) {
                    row.add(line)
                    placed = true
                    break
                }
            }
            if (!placed) {
                rows.add(mutableListOf(line))
            }
        }

        // Với mỗi dòng hàng ngang được ghép, ta sắp xếp các chữ từ trái qua phải (trục x)
        return rows.map { row ->
            row.sortedBy { it.rect.left }
                .joinToString(" ") { it.text }
        }
    }

    private data class LineWithBoundingBox(
        val text: String,
        val rect: Rect
    )

    private fun normalize(value: String): String = value.lowercase(Locale.ROOT)

    private data class AmountCandidate(val value: Long, val score: Int)

    internal companion object {
        private val RECEIPT_WHITESPACE = Regex("""\s+""")
        const val MAX_IMAGE_SIDE = 2048
        private val EMV_AMOUNT_REGEX = Regex("^\\d+(\\.\\d+)?$")

        internal fun parseEmvAmount(payload: String): Long? {
            if (!payload.startsWith("000201") && !payload.startsWith("000202")) return null
            var index = 0
            while (index + 4 <= payload.length) {
                val tag = payload.substring(index, index + 2)
                val length = payload.substring(index + 2, index + 4).toIntOrNull() ?: return null
                val valueStart = index + 4
                val valueEnd = valueStart + length
                if (valueEnd > payload.length) return null
                if (tag == "54") {
                    val raw = payload.substring(valueStart, valueEnd).trim()
                    if (!EMV_AMOUNT_REGEX.matches(raw)) return null
                    return try {
                        BigDecimal(raw).setScale(0, RoundingMode.HALF_UP).longValueExact().takeIf { it > 0L }
                    } catch (_: ArithmeticException) {
                        null
                    } catch (_: NumberFormatException) {
                        null
                    }
                }
                index = valueEnd
            }
            return null
        }

        val currencyPattern = Regex("""(?i)(?:đ|vnđ|vnd)""")
        val amountPattern = Regex(
            """(?<!\d)(?:\d{1,3}(?:[.,\s]\d{3})+|\d{4,})(?:\s*(?:đ|vnđ|vnd))?(?!\d)""",
            RegexOption.IGNORE_CASE,
        )
        val amountMarkers = setOf(
            "số tiền",
            "so tien",
            "thanh toán",
            "thanh toan",
            "giao dịch",
            "giao dich",
            "chuyển khoản",
            "chuyen khoan",
            "tổng tiền",
            "tong tien",
            "amount"
        )
        val balanceMarkers = setOf("số dư", "so du", "balance")
        val accountMarkers =
            setOf("tài khoản", "tai khoan", "stk", "account", "mã giao dịch", "ma giao dich")
    }
}
