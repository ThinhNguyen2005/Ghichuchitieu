package com.notepay.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.core.net.toUri
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.notepay.core.designsystem.util.VietQrCardData
import com.notepay.core.designsystem.util.VietQrCardRenderer
import com.notepay.core.designsystem.util.VietQrGenerator
import com.notepay.domain.billsplit.BillSplitEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VietQrGeneratorTest {

    private val bankBinTpbank = "970423"
    private val accountNumber = "000123456789"
    private val testAmountCents = 20_000L * 100
    private val testMemo = "NP15 BAN A"

    @Test
    fun `generateImageUrl formats host path parameters and normalizes Vietnamese text`() {
        val baseUrl = VietQrGenerator.generateImageUrl(bankBinTpbank, accountNumber, testAmountCents, testMemo)
        assertTrue(baseUrl.startsWith("https://img.vietqr.io/image/"))
        assertTrue(baseUrl.contains("$bankBinTpbank-$accountNumber-compact2.png"))
        assertTrue(baseUrl.contains("amount=20000"))
        assertTrue(baseUrl.contains("addInfo=NP15+BAN+A"))
        assertEquals(
            baseUrl,
            VietQrGenerator.generateImageUrl(bankBinTpbank, accountNumber, testAmountCents, testMemo),
        )

        val customTemplate = VietQrGenerator.generateImageUrl(
            bankBinTpbank,
            accountNumber,
            testAmountCents,
            testMemo,
            template = "qr_only",
            accountName = "  ",
        )
        assertTrue(customTemplate.contains("-qr_only.png"))
        assertFalse(customTemplate.contains("accountName="))

        listOf(
            Triple("Nguyễn Văn A", "bữa ăn", listOf("accountName=NGUYEN+VAN+A", "addInfo=BUA+AN")),
            Triple("", "ngan hang", listOf("addInfo=NGAN+HANG")),
        ).forEach { (accName, memo, expectedFragments) ->
            val url = VietQrGenerator.generateImageUrl(
                bankBinTpbank,
                accountNumber,
                testAmountCents,
                memo,
                accountName = accName,
            )
            expectedFragments.forEach { fragment -> assertTrue(url.contains(fragment)) }
            assertFalse(url.contains("ữ"))
        }

        val changedAmount = VietQrGenerator.generateImageUrl(bankBinTpbank, accountNumber, 30_000_00L, testMemo)
        val changedMemo = VietQrGenerator.generateImageUrl(bankBinTpbank, accountNumber, testAmountCents, "NP15 BAN B")
        val vcbQr = VietQrGenerator.generateImageUrl("970436", accountNumber, testAmountCents, testMemo)
        assertFalse(baseUrl == changedAmount)
        assertFalse(baseUrl == changedMemo)
        assertFalse(baseUrl == vcbQr)
        assertTrue(vcbQr.contains("970436"))
    }

    @Test
    fun `production memo includes transaction ID and normalized debtor name`() {
        assertEquals("NP15 BAN A", BillSplitEngine.formatMemoCode(15L, "Ban A"))
        assertEquals("NP15 BAN B", BillSplitEngine.formatMemoCode(15L, "Ban B"))
        assertEquals("NP10 BAN A", BillSplitEngine.formatMemoCode(10L, "Ban A"))
        assertEquals("NP42 NGUYEN VAN A", BillSplitEngine.formatMemoCode(42L, "  Nguyễn   Văn A "))
    }

    @Test
    fun `generateEmvCoPayload respects exact dynamic and static Napas TLV wire formats`() {
        val dynamic = VietQrGenerator.generateEmvCoPayload(
            bankBinTpbank,
            accountNumber,
            testAmountCents,
            testMemo,
            accountName = "QA SYNTHETIC",
        )
        assertEquals(DYNAMIC_PAYLOAD, dynamic)
        val tags = verifiedTags(dynamic)
        assertEquals(listOf("00", "01", "38", "53", "54", "58", "59", "62", "63"), tags.keys.toList())
        assertEquals("01", tags["00"])
        assertEquals("12", tags["01"])
        assertEquals("704", tags["53"])
        assertEquals("20000", tags["54"])
        assertEquals("VN", tags["58"])
        assertEquals("QA SYNTHETIC", tags["59"])
        assertEquals(mapOf("08" to testMemo), parseTlv(tags.getValue("62")))

        val merchant = parseTlv(tags.getValue("38"))
        assertEquals(listOf("00", "01", "02"), merchant.keys.toList())
        assertEquals("A000000727", merchant["00"])
        assertEquals("QRIBFTTA", merchant["02"])
        assertEquals(mapOf("00" to bankBinTpbank, "01" to accountNumber), parseTlv(merchant.getValue("01")))

        val static = VietQrGenerator.generateEmvCoPayload(bankBinTpbank, accountNumber)
        assertEquals(STATIC_PAYLOAD, static)
        val staticTags = verifiedTags(static)
        assertEquals("11", staticTags["01"])
        assertFalse(staticTags.containsKey("54"))
        assertFalse(staticTags.containsKey("59"))
        assertFalse(staticTags.containsKey("62"))
    }

    @Test
    fun `calculateCrc16 matches independent CCITT FALSE known answers`() {
        assertEquals("FFFF", VietQrGenerator.calculateCrc16(""))
        assertEquals("29B1", VietQrGenerator.calculateCrc16("123456789"))
        assertEquals("5F47", VietQrGenerator.calculateCrc16(DYNAMIC_PAYLOAD.dropLast(4)))
        assertEquals("CCE3", VietQrGenerator.calculateCrc16(STATIC_PAYLOAD.dropLast(4)))
    }

    @Test
    fun `TLV validation rejects a changed amount with stale CRC and truncated or duplicate tags`() {
        assertEquals("20000", verifiedTags(DYNAMIC_PAYLOAD)["54"])
        val altered = DYNAMIC_PAYLOAD.replace("540520000", "540520001")
        assertFalse(altered == DYNAMIC_PAYLOAD)
        assertThrows(IllegalArgumentException::class.java) { verifiedTags(altered) }
        assertThrows(IllegalArgumentException::class.java) { verifiedTags(DYNAMIC_PAYLOAD.dropLast(1)) }
        assertThrows(IllegalArgumentException::class.java) { parseTlv("000201000201") }
    }

    @Test
    fun `offline bitmap decodes through ZXing to the exact dynamic payload`() {
        val payload = VietQrGenerator.generateEmvCoPayload(
            bankBinTpbank,
            accountNumber,
            testAmountCents,
            testMemo,
            accountName = "QA SYNTHETIC",
        )
        val bitmap = VietQrGenerator.generateLocalQrBitmap(payload, 200, 200, ErrorCorrectionLevel.H)
        try {
            assertEquals(200, bitmap.width)
            assertEquals(200, bitmap.height)
            assertEquals(DYNAMIC_PAYLOAD, decodeQr(bitmap))
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun `QR decoder rejects a blank bitmap of the same dimensions`() {
        val blank = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
        try {
            blank.eraseColor(Color.WHITE)
            assertThrows(ReaderException::class.java) { decodeQr(blank) }
        } finally {
            blank.recycle()
        }
    }

    @Test
    fun `renderCardBitmap allocates requested card dimensions and share intent carries exact PNG URI`() {
        val context = RuntimeEnvironment.getApplication()
        val payload = VietQrGenerator.generateEmvCoPayload(bankBinTpbank, accountNumber, testAmountCents, testMemo)
        val data = VietQrCardData(
            emvPayload = payload,
            bankShortName = "TPBank",
            bankFullName = "Ngân hàng TMCP Tiên Phong",
            bankLogoUrl = "file:///android_asset/vietqr/logos/TPB.png",
            accountName = "QA SYNTHETIC",
            accountNumber = accountNumber,
            amountFormatted = "20.000 ₫",
            memo = testMemo,
        )

        val cardBitmap = VietQrCardRenderer.renderCardBitmap(context = context, data = data, cardWidthPx = 720)
        assertEquals(720, cardBitmap.width)
        assertTrue(cardBitmap.height > 720)
        cardBitmap.recycle()

        val testUri = "content://com.notepay.fileprovider/shared_images/test_qr.png".toUri()
        val chooserIntent = VietQrCardRenderer.buildShareImageIntent(testUri, "Chia sẻ ảnh QR")
        assertEquals(Intent.ACTION_CHOOSER, chooserIntent.action)
        @Suppress("DEPRECATION")
        val targetIntent = chooserIntent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertNotNull(targetIntent)
        assertEquals(Intent.ACTION_SEND, targetIntent?.action)
        assertEquals("image/png", targetIntent?.type)
        @Suppress("DEPRECATION")
        val stream = targetIntent?.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        assertEquals(testUri, stream)
        assertEquals(testUri, targetIntent?.clipData?.getItemAt(0)?.uri)
        assertNull(targetIntent?.getStringExtra(Intent.EXTRA_TEXT))
        assertTrue((targetIntent?.flags ?: 0) and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }

    private fun decodeQr(bitmap: Bitmap): String {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val source = RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
        return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
    }

    private fun verifiedTags(payload: String): Map<String, String> {
        val tags = parseTlv(payload)
        require(tags.keys.lastOrNull() == "63")
        val checksum = tags.getValue("63")
        require(checksum.length == 4 && payload.endsWith("6304$checksum"))
        require(checksum == referenceCrc(payload.dropLast(4)))
        return tags
    }

    private fun parseTlv(value: String): Map<String, String> {
        val tags = linkedMapOf<String, String>()
        var offset = 0
        while (offset < value.length) {
            require(value.length - offset >= 4)
            val tag = value.substring(offset, offset + 2)
            val lengthText = value.substring(offset + 2, offset + 4)
            require(tag.all { it in '0'..'9' } && lengthText.all { it in '0'..'9' })
            val length = lengthText.toInt()
            offset += 4
            require(length <= value.length - offset)
            require(tag !in tags)
            tags[tag] = value.substring(offset, offset + length)
            offset += length
        }
        return tags
    }

    // Bytewise reference CRC-16/CCITT-FALSE, with masking on every shift.
    // The literal vectors below were independently verified with binascii.crc_hqx.
    private fun referenceCrc(value: String): String {
        var remainder = 0xFFFF
        for (byte in value.toByteArray(Charsets.ISO_8859_1)) {
            remainder = remainder xor ((byte.toInt() and 0xFF) shl 8)
            repeat(8) {
                remainder = if (remainder and 0x8000 != 0) {
                    ((remainder shl 1) xor 0x1021) and 0xFFFF
                } else {
                    (remainder shl 1) and 0xFFFF
                }
            }
        }
        return remainder.toString(16).uppercase().padStart(4, '0')
    }

    private companion object {
        const val DYNAMIC_PAYLOAD = "00020101021238560010A0000007270126000697042301120001234567890208QRIBFTTA" +
            "53037045405200005802VN5912QA SYNTHETIC62140810NP15 BAN A63045F47"
        const val STATIC_PAYLOAD = "00020101021138560010A0000007270126000697042301120001234567890208QRIBFTTA" +
            "53037045802VN6304CCE3"
    }
}
