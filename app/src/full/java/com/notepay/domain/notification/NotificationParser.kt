package com.notepay.domain.notification

import com.notepay.core.common.util.StringUtils
import com.notepay.data.datastore.KnownBankApps
import com.notepay.domain.money.Money
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.TransactionNotePolicy

internal const val NOTIFICATION_HORIZONTAL_SPACE = """[ \t\u00A0\u202F]"""
internal val optionalBankSenderPrefix = (KnownBankApps.displayApps.map { it.label } + listOf("VCB", "TCB", "MB"))
    .joinToString(
        separator = "|",
        prefix = "(?:(?:",
        postfix = ")$NOTIFICATION_HORIZONTAL_SPACE*:$NOTIFICATION_HORIZONTAL_SPACE*)?",
        transform = { Regex.escape(it) },
    )

enum class NotificationAmountSource {
    BANK_POSTED_TRANSACTION,
    WALLET_PAYMENT,
    UNKNOWN,
}

data class ParsedNotification(
    val amount: Money,
    val type: TransactionType,
    val note: String,
    /** Package name của app g\u1eedi th\u00f4ng b\u00e1o (ng\u00e2n h\u00e0ng/v\u00ed). D\u00f9ng \u0111\u1ec3 nh\u1eadn bi\u1ebft ngu\u1ed3n chuy\u1ec3n kho\u1ea3n n\u1ed9i b\u1ed9. */
    val sourcePackage: String = "",
    val amountSource: NotificationAmountSource = NotificationAmountSource.UNKNOWN,
    val hasExplicitDirection: Boolean = false,
    val hasTransactionContext: Boolean = false,
)

object NotificationParser {

    private const val POSTED_AMOUNT_LABEL =
        """(?:Số$NOTIFICATION_HORIZONTAL_SPACE+tiền$NOTIFICATION_HORIZONTAL_SPACE*(?:GD|giao$NOTIFICATION_HORIZONTAL_SPACE+dịch)|Giao$NOTIFICATION_HORIZONTAL_SPACE+dịch|GD|PS)"""
    // Chỉ nhận số tiền sau trường giao dịch. Không nhận số sau SD/Số dư/Phí.
    private val BANK_TRANSACTION_FIELD = Regex(
        """(?:^|[\r\n|])$NOTIFICATION_HORIZONTAL_SPACE*$optionalBankSenderPrefix$POSTED_AMOUNT_LABEL$NOTIFICATION_HORIZONTAL_SPACE*(?::$NOTIFICATION_HORIZONTAL_SPACE*|(?=[+-]?$NOTIFICATION_HORIZONTAL_SPACE*[0-9]))""",
        RegexOption.IGNORE_CASE,
    )
    private val BANK_TRANSACTION_VALUE = Regex(
        """([+-])?$NOTIFICATION_HORIZONTAL_SPACE*([0-9](?:(?:[0-9.,]|$NOTIFICATION_HORIZONTAL_SPACE)*[0-9])?)$NOTIFICATION_HORIZONTAL_SPACE*(?:VND|đ)(?=$|$NOTIFICATION_HORIZONTAL_SPACE|[\r\n|.,;:])""",
        RegexOption.IGNORE_CASE
    )
    private val BANK_AMOUNT_FORMAT = Regex(
        """[0-9]+|[0-9]{1,3}(?:$NOTIFICATION_HORIZONTAL_SPACE+[0-9]{3})+|[0-9]{1,3}([.,])[0-9]{3}(?:\1[0-9]{3})*""",
    )
    private val AMOUNT_SEPARATORS = Regex("""[\s.,]|$NOTIFICATION_HORIZONTAL_SPACE""")
    private const val INCOME_VALUE = """(?:ghi$NOTIFICATION_HORIZONTAL_SPACE+co|tien$NOTIFICATION_HORIZONTAL_SPACE+vao|nhan|credit(?:ed)?)"""
    private const val EXPENSE_VALUE =
        """(?:ghi$NOTIFICATION_HORIZONTAL_SPACE+no|tien$NOTIFICATION_HORIZONTAL_SPACE+ra|chuyen$NOTIFICATION_HORIZONTAL_SPACE+khoan|thanh$NOTIFICATION_HORIZONTAL_SPACE+toan|debit(?:ed)?)"""
    private val BANK_DIRECTION_FIELD = Regex(
        """(?:^|[\r\n|])$NOTIFICATION_HORIZONTAL_SPACE*(?:loai$NOTIFICATION_HORIZONTAL_SPACE+(?:giao$NOTIFICATION_HORIZONTAL_SPACE+dich|gd)|transaction$NOTIFICATION_HORIZONTAL_SPACE+type|direction)$NOTIFICATION_HORIZONTAL_SPACE*:$NOTIFICATION_HORIZONTAL_SPACE*(?:($INCOME_VALUE)|$EXPENSE_VALUE)\b""",
        RegexOption.IGNORE_CASE,
    )

    // Regex Momo thanh toán / chuyển tiền / nhận tiền
    private val MOMO_PAY_REGEX = Regex(
        """(?:thanh toán|chuyển)\s*([0-9.,\s]+)\s*(?:đ|VND)""",
        RegexOption.IGNORE_CASE
    )
    private val MOMO_RECEIVE_REGEX = Regex(
        """nhận\s*([0-9.,\s]+)\s*(?:đ|VND)""",
        RegexOption.IGNORE_CASE
    )

    // Regex trích xuất nội dung giao dịch (nằm sau ND: hoặc lời nhắn)
    private val NOTE_REGEX = Regex(
        """(?:ND|nội dung(?:\s+GD)?|lời nhắn|cho|từ)\s*:\s*(.*)""",
        RegexOption.IGNORE_CASE
    )

    fun parse(title: String?, body: String?): ParsedNotification? {
        if (body.isNullOrBlank()) return null

        val normalizedBody = body.trim()

        // 1. Phân tích thông báo ngân hàng dạng chung (GD +100.000 VND hoặc GD -50.000 đ)
        val bankField = BANK_TRANSACTION_FIELD.find(normalizedBody)
        if (bankField != null) {
            val amountStart = bankField.range.last + 1
            if (BANK_TRANSACTION_FIELD.find(normalizedBody, amountStart) != null) return null
            val bankMatch = BANK_TRANSACTION_VALUE.matchAt(normalizedBody, amountStart) ?: return null
            val sign = bankMatch.groupValues[1].takeIf { it.isNotBlank() }
            val amountStr = bankMatch.groupValues[2]
            if (!BANK_AMOUNT_FORMAT.matches(amountStr)) return null
            val amount = parseAmount(amountStr) ?: return null
            val directions = postedDirections(normalizedBody)
            val signedType = sign?.let { if (it == "+") TransactionType.INCOME else TransactionType.EXPENSE }
            if (signedType != null && directions.any { it != signedType }) return null
            val type = signedType ?: directions.singleOrNull() ?: return null
            val note = extractNote(normalizedBody) ?: title ?: "Giao dịch ngân hàng"
            return ParsedNotification(
                amount = amount,
                type = type,
                note = note,
                amountSource = NotificationAmountSource.BANK_POSTED_TRANSACTION,
                hasExplicitDirection = sign != null,
                hasTransactionContext = hasTransactionContext(title, normalizedBody),
            )
        }

        // 2. Phân tích thông báo Momo chi tiêu / thanh toán
        val momoPayMatch = MOMO_PAY_REGEX.find(normalizedBody)
        if (momoPayMatch != null) {
            val amountStr = momoPayMatch.groupValues[1]
            val amount = parseAmount(amountStr) ?: return null
            val note = extractNote(normalizedBody) ?: "Momo thanh toán"
            return ParsedNotification(
                amount = amount,
                type = TransactionType.EXPENSE,
                note = note,
                amountSource = NotificationAmountSource.WALLET_PAYMENT,
                hasExplicitDirection = true,
                hasTransactionContext = true,
            )
        }

        // 3. Phân tích thông báo Momo nhận tiền
        val momoReceiveMatch = MOMO_RECEIVE_REGEX.find(normalizedBody)
        if (momoReceiveMatch != null) {
            val amountStr = momoReceiveMatch.groupValues[1]
            val amount = parseAmount(amountStr) ?: return null
            val note = extractNote(normalizedBody) ?: "Momo nhận tiền"
            return ParsedNotification(
                amount = amount,
                type = TransactionType.INCOME,
                note = note,
                amountSource = NotificationAmountSource.WALLET_PAYMENT,
                hasExplicitDirection = true,
                hasTransactionContext = true,
            )
        }

        return null
    }

    private fun parseAmount(text: String): Money? {
        // Loại bỏ khoảng trắng, dấu chấm, dấu phẩy phân cách hàng nghìn
        val cleanText = text.replace(AMOUNT_SEPARATORS, "")
        val majorUnits = cleanText.toLongOrNull() ?: return null
        // Chặn trên trước khi nhân 100, nếu không phép nhân sẽ wrap sang số âm. Dùng cùng
        // ngưỡng với đường nhập tay ở AmountParser để hai đường vào không lệch validation.
        if (majorUnits <= 0 || majorUnits > Money.MAX_MAJOR_UNITS) return null
        return Money.fromMajorUnit(majorUnits)
    }

    private fun extractNote(body: String): String? {
        // Tìm nội dung sau ND:, Lời nhắn: v.v.
        val match = NOTE_REGEX.find(body)
        if (match != null) {
            val note = match.groupValues[1].trim()
            return TransactionNotePolicy.truncate(note)
        }
        
        // Nếu không có ND: cụ thể, tìm xem Momo thanh toán "cho [Cửa hàng]"
        val forMatch = Regex("""cho\s+([^.]+)(?:\.|\z)""", RegexOption.IGNORE_CASE).find(body)
        if (forMatch != null) {
            return TransactionNotePolicy.truncate("Thanh toán cho " + forMatch.groupValues[1].trim())
        }

        val fromMatch = Regex("""từ\s+([^.]+)(?:\.|\z)""", RegexOption.IGNORE_CASE).find(body)
        if (fromMatch != null) {
            return TransactionNotePolicy.truncate("Nhận tiền từ " + fromMatch.groupValues[1].trim())
        }

        return null
    }

    private fun postedDirections(body: String): Set<TransactionType> =
        BANK_DIRECTION_FIELD.findAll(StringUtils.removeVietnameseAccents(body))
            .map { if (it.groupValues[1].isNotEmpty()) TransactionType.INCOME else TransactionType.EXPENSE }
            .toSet()

    private fun hasTransactionContext(title: String?, body: String): Boolean {
        val source = listOfNotNull(title, body).joinToString(" ")
        return Regex(
            """(?i)(TKTT|TK|tài khoản|tai khoan|ngày|ngay|thời gian|thoi gian|nội dung|noi dung|ND|số dư|so du|SD|mã GD|ma GD|SO GD)""",
        ).containsMatchIn(source)
    }
}

