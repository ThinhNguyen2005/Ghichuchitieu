package com.notepay.ai

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ReceiptOcrPiiRedactorTest {

    @Test
    fun `redact removes account numbers masked cards phones balances and refs`() {
        val raw = """
            Chuyen khoan thanh cong
            So tien: -250,000 VND
            Tu TK: 19034567890123
            The: 4111 2222 **** 3333
            Tai khoan nhan: ****5678
            SDT nguoi gui: 0901 234 567
            Hotline: +84 912 345 678
            So du kha dung: 45,200,000 VND
            Available Balance: 1,500,000 VND
            Ma GD: FT240812345678
            REF: 99887766
            Nguoi thu huong: HIGHLANDS COFFEE
            Noi dung: Thanh toan ca phe
        """.trimIndent()

        val redacted = ReceiptOcrPiiRedactor.redact(raw)

        assertThat(redacted).doesNotContain("19034567890123")
        assertThat(redacted).doesNotContain("4111 2222 **** 3333")
        assertThat(redacted).doesNotContain("****5678")
        assertThat(redacted).doesNotContain("0901 234 567")
        assertThat(redacted).doesNotContain("+84 912 345 678")
        assertThat(redacted).doesNotContain("45,200,000")
        assertThat(redacted).doesNotContain("1,500,000")
        assertThat(redacted).doesNotContain("FT240812345678")
        assertThat(redacted).doesNotContain("99887766")

        assertThat(redacted).contains("[REDACTED_ACCOUNT]")
        assertThat(redacted).contains("[REDACTED_PHONE]")
        assertThat(redacted).contains("[REDACTED_BALANCE]")
        assertThat(redacted).contains("[REDACTED_REF]")
        assertThat(redacted).contains("-250,000 VND")
        assertThat(redacted).contains("HIGHLANDS COFFEE")
        assertThat(redacted).contains("Thanh toan ca phe")
    }

    @Test
    fun `redact preserves large transaction amounts with currency or grouping`() {
        val raw = """
            Giao dich: 150,000,000 VND
            Tong tien: 150.000.000đ
            Bien dong: -250000000VND
            PS: -150000000 VND
            Thanh toan: +150000000₫
            Thoi gian: 08-05-2026 14:30
        """.trimIndent()

        val redacted = ReceiptOcrPiiRedactor.redact(raw)

        assertThat(redacted).contains("150,000,000 VND")
        assertThat(redacted).contains("150.000.000đ")
        assertThat(redacted).contains("-250000000VND")
        assertThat(redacted).contains("PS: -150000000 VND")
        assertThat(redacted).contains("+150000000₫")
        assertThat(redacted).contains("08-05-2026 14:30")
        assertThat(redacted).doesNotContain("[REDACTED_ACCOUNT]")
        assertThat(redacted).doesNotContain("[REDACTED_PHONE]")
    }

    @Test
    fun `redact strips uppercase Vietnamese balance line and masked x-cards`() {
        val raw = """
            SỐ DƯ: 98.500.000 VNĐ
            Card: XXXX1234
            TRACE#ABCD98765
            SO GD: 20260501999
            So tien: 75,000 VND
        """.trimIndent()

        val redacted = ReceiptOcrPiiRedactor.redact(raw)

        assertThat(redacted).doesNotContain("98.500.000")
        assertThat(redacted).doesNotContain("XXXX1234")
        assertThat(redacted).doesNotContain("ABCD98765")
        assertThat(redacted).doesNotContain("20260501999")
        assertThat(redacted).contains("[REDACTED_BALANCE]")
        assertThat(redacted).contains("[REDACTED_ACCOUNT]")
        assertThat(redacted).contains("[REDACTED_REF]")
        assertThat(redacted).contains("75,000 VND")
    }

    @Test
    fun `redact normalizes blank lines and truncates to max length`() {
        val longLine = "HIGHLANDS COFFEE ".repeat(120)
        val raw = "Header\n\n\n\n$longLine\n\n\n\nFooter"

        val redacted = ReceiptOcrPiiRedactor.redact(raw)

        assertThat(redacted.length).isAtMost(ReceiptOcrPiiRedactor.MAX_REDACTED_LENGTH)
        assertThat(redacted).doesNotContain("\n\n\n")
    }
}
