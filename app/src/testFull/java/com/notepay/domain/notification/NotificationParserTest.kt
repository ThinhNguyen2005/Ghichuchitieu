package com.notepay.domain.notification

import com.google.common.truth.Truth.assertThat
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.money.Money
import org.junit.Test

class NotificationParserTest {

    @Test
    fun `parses valid bank and Momo notifications across income and expense`() {
        data class Case(
            val title: String,
            val body: String,
            val expectedAmount: Money,
            val expectedType: TransactionType,
            val expectedNote: String,
        )
        listOf(
            Case(
                title = "Vietcombank",
                body = "VCB: GD +500,000 VND luc 15:30. So du 1,200,000 VND. ND: Luong thang",
                expectedAmount = Money(500_000_00),
                expectedType = TransactionType.INCOME,
                expectedNote = "Luong thang",
            ),
            Case(
                title = "Techcombank",
                body = "TCB: GD -150,000 VND. ND: Mua Circle K",
                expectedAmount = Money(150_000_00),
                expectedType = TransactionType.EXPENSE,
                expectedNote = "Mua Circle K",
            ),
            Case(
                title = "TPBank",
                body = """
                    (TPBank): 14/06/26;05:51
                    TK: xxxx1234
                    PS: +100,000VND
                    SD: 2,500,000VND
                    SD KHA DUNG: 2,500,000VND
                    ND: Chuyen khoan mua banh mi
                    SO GD: 987654321
                    05:51
                """.trimIndent(),
                expectedAmount = Money(100_000_00),
                expectedType = TransactionType.INCOME,
                expectedNote = "Chuyen khoan mua banh mi",
            ),
            Case(
                title = "TPBank",
                body = """
                    (TPBank): 14/06/26;05:51
                    TK: xxxx1234
                    PS: -50,000VND
                    SD: 2,450,000VND
                    SD KHA DUNG: 2,450,000VND
                    ND: Mua ca phe chieu
                    SO GD: 987654322
                    05:51
                """.trimIndent(),
                expectedAmount = Money(50_000_00),
                expectedType = TransactionType.EXPENSE,
                expectedNote = "Mua ca phe chieu",
            ),
            Case(
                title = "Momo",
                body = "Momo: Bạn đã thanh toán 45,000đ cho Circle K. Mã giao dịch 123.",
                expectedAmount = Money(45_000_00),
                expectedType = TransactionType.EXPENSE,
                expectedNote = "Thanh toán cho Circle K",
            ),
            Case(
                title = "Momo",
                body = "Momo: Bạn đã nhận 100,000đ từ Nguyen Van A. Lời nhắn: Tra tien com",
                expectedAmount = Money(100_000_00),
                expectedType = TransactionType.INCOME,
                expectedNote = "Tra tien com",
            ),
        ).forEach { c ->
            val result = NotificationParser.parse(c.title, c.body)
            assertThat(result).isNotNull()
            assertThat(result!!.amount).isEqualTo(c.expectedAmount)
            assertThat(result.type).isEqualTo(c.expectedType)
            assertThat(result.note).isEqualTo(c.expectedNote)
        }
    }

    @Test
    fun `bank parser rejects malformed amounts and unsupported currency boundaries`() {
        listOf(
            "GD: -12.50 VND",
            "GD: -500\n100 VND",
            "GD: -500\nVND",
            "GD: -1,234.567 VND",
            "GD: -1 234 56 VND",
            "GD: -50,000 VNDX",
            "GD: -50,000 USD",
            "GD: -50,000 đồng địa phương",
        ).forEach { fields ->
            assertThat(NotificationParser.parse("Bank", "TK: xxxx1234\n$fields")).isNull()
        }
    }

    @Test
    fun `bank parser rejects competing posted fields and memo only amounts`() {
        listOf(
            "GD: -500 VND\nGD: +100 VND",
            "GD: -500 USD\nGD: -100 VND",
            "ND: GD: -50,000 VND",
            "Nội dung GD: PS: -50,000 VND",
        ).forEach { fields ->
            assertThat(NotificationParser.parse("Bank", "TK: xxxx1234\n$fields")).isNull()
        }
    }

    @Test
    fun `bank parser accepts consistent grouping and ignores a memo amount`() {
        for (input in listOf("1234567", "1.234.567", "1,234,567", "1 234 567", "1\u00A0234\u202F567")) {
            val result = checkNotNull(
                NotificationParser.parse("Bank", "TK: xxxx1234 | ND: GD: -500 VND | GD: + $input đ"),
            )
            assertThat(result.amount).isEqualTo(Money.fromMajorUnit(1_234_567L))
            assertThat(result.type).isEqualTo(TransactionType.INCOME)
        }
    }

    @Test
    fun `unsigned bank amount takes its direction from a transaction field only`() {
        val fields = "TK: xxxx1234\nGD: 50,000 VND"
        assertThat(NotificationParser.parse("Bank", "$fields\nND: Nhận tiền")).isNull()
        assertThat(NotificationParser.parse("Bank", "$fields\nND: Ghi nợ")).isNull()
        val result = checkNotNull(
            NotificationParser.parse("Bank", "$fields\nLoại giao dịch: Ghi có\nND: Ghi nợ"),
        )
        assertThat(result.type).isEqualTo(TransactionType.INCOME)
        assertThat(result.hasExplicitDirection).isFalse()
        assertThat(
            NotificationParser.parse("Bank", "$fields\nLoại giao dịch: Ghi có | Direction: Debit"),
        ).isNull()
    }

    @Test
    fun `bank parser rejects a signed amount that contradicts its direction field`() {
        for ((sign, field) in listOf("+" to "Loại giao dịch: Ghi nợ", "-" to "Direction: Credit")) {
            assertThat(NotificationParser.parse("Bank", "TK: xxxx1234\nGD: ${sign}50,000 VND\n$field")).isNull()
        }
        val result = checkNotNull(
            NotificationParser.parse("Bank", "TK: xxxx1234\nGD: +50,000 VND\nLoại giao dịch: Ghi có"),
        )
        assertThat(result.type).isEqualTo(TransactionType.INCOME)
        assertThat(result.hasExplicitDirection).isTrue()
    }

    @Test
    fun `parseMomoMerchantNoteUsesTransactionNotePolicy`() {
        val merchant = "A".repeat(Transaction.MAX_NOTE_LENGTH + 20)
        val result = NotificationParser.parse(
            "Momo",
            "Momo: Bạn đã thanh toán 45,000đ cho $merchant.",
        )

        assertThat(result).isNotNull()
        assertThat(result!!.note).hasLength(Transaction.MAX_NOTE_LENGTH)
        assertThat(result.note).endsWith("...")
    }

    @Test
    fun `parseInvalidNotificationReturnsNull`() {
        val result = NotificationParser.parse("Momo", "Momo: Chúc bạn một ngày mới vui vẻ!")
        assertThat(result).isNull()
    }

    @Test
    fun `amount overflow is rejected while largest safe cents boundary succeeds`() {
        val largestSafe = Long.MAX_VALUE / 100L
        val safeResult = NotificationParser.parse("VCB", "VCB: GD +$largestSafe VND")
        assertThat(safeResult).isNotNull()
        assertThat(safeResult!!.amount.amountInCents).isEqualTo(largestSafe * 100L)

        val tooLarge = largestSafe + 1L
        assertThat(NotificationParser.parse("VCB", "VCB: GD +$tooLarge VND")).isNull()
    }
}
