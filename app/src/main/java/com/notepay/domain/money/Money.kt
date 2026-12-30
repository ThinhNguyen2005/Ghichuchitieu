package com.notepay.domain.money

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Immutable value class representing monetary amount in minor units (cents / xu).
 * 1 Major Unit (VND) = 100 Minor Units (cents).
 *
 * ## Policy khi vượt giới hạn
 *
 * Mọi phép tính dùng arithmetic exact và **ném [ArithmeticException]** khi tràn, thay vì để
 * `Long` wrap âm thầm. Số tiền thật không bao giờ tới gần giới hạn `Long` (hơn 92 triệu tỉ
 * đồng), nên tràn luôn có nghĩa là dữ liệu hỏng — ví dụ file sao lưu bị sửa tay. Với dữ liệu
 * hỏng, dừng lại và báo lỗi an toàn hơn nhiều so với hiển thị số dư sai.
 *
 * Đường nhập dữ liệu đã bọc try/catch (BackupRestoreViewModel) nên exception hiện thành
 * thông báo lỗi, không làm crash app.
 */
@JvmInline
@Suppress("unused")
value class Money(val amountInCents: Long) : Comparable<Money> {

    operator fun plus(other: Money): Money = Money(Math.addExact(amountInCents, other.amountInCents))
    operator fun minus(other: Money): Money = Money(Math.subtractExact(amountInCents, other.amountInCents))
    operator fun unaryMinus(): Money = Money(Math.negateExact(amountInCents))
    operator fun times(multiplier: Long): Money = Money(Math.multiplyExact(amountInCents, multiplier))

    operator fun times(multiplier: Double): Money {
        require(multiplier.isFinite()) { "Multiplier must be finite, got $multiplier" }
        val exact = BigDecimal.valueOf(amountInCents).multiply(BigDecimal(multiplier))
        return Money(exactToCheckedCents(exact, "$amountInCents * $multiplier"))
    }

    /**
     * Chú ý: Phép chia này dùng integer division (cắt phần dư về 0).
     * Tuyệt đối KHÔNG DÙNG hàm này để chia hoá đơn (tránh mất tiền lẻ).
     * Dùng [splitEvenly] nếu cần chia tiền và bảo toàn tổng số tiền.
     */
    operator fun div(divisor: Long): Money {
        // Long.MIN_VALUE / -1 tràn; các trường hợp chia 0 để Long tự ném ArithmeticException.
        if (amountInCents == Long.MIN_VALUE && divisor == -1L) {
            throw ArithmeticException("Money overflow: $amountInCents / $divisor")
        }
        return Money(amountInCents / divisor)
    }

    /**
     * Chia tiền thành [parts] phần bằng nhau một cách an toàn.
     * Phần dư (vài cents lẻ) sẽ được cộng vào các phần đầu tiên để đảm bảo
     * tổng các phần chính xác bằng tổng số tiền ban đầu.
     * 
     * @throws IllegalArgumentException nếu [parts] <= 0
     */
    fun splitEvenly(parts: Int): List<Money> {
        require(parts > 0) { "Cannot split into $parts parts" }
        val baseAmount = amountInCents / parts
        val remainder = (amountInCents % parts).toInt()
        val absRemainder = kotlin.math.abs(remainder)
        val sign = if (amountInCents < 0) -1 else 1
        
        return List(parts) { index ->
            if (index < absRemainder) {
                Money(baseAmount + sign)
            } else {
                Money(baseAmount)
            }
        }
    }

    /** abs(Long.MIN_VALUE) vẫn âm nếu dùng kotlin.math.abs, nên chặn riêng trường hợp đó. */
    fun abs(): Money {
        if (amountInCents == Long.MIN_VALUE) {
            throw ArithmeticException("Money overflow: abs($amountInCents)")
        }
        return Money(kotlin.math.abs(amountInCents))
    }

    fun isPositive(): Boolean = amountInCents > 0
    fun isNegative(): Boolean = amountInCents < 0
    fun isZero(): Boolean = amountInCents == 0L

    fun toMajorUnitDouble(): Double = amountInCents / 100.0
    fun toMajorUnitLong(): Long = amountInCents / 100L

    override fun compareTo(other: Money): Int = amountInCents.compareTo(other.amountInCents)

    companion object {
        val ZERO = Money(0L)
        const val MAX_MAJOR_UNITS: Long = Long.MAX_VALUE / 100L

        private val LONG_MIN_DECIMAL = BigDecimal.valueOf(Long.MIN_VALUE)
        private val LONG_MAX_DECIMAL = BigDecimal.valueOf(Long.MAX_VALUE)
        private val HALF_DECIMAL = BigDecimal("0.5")
        private val HUNDRED_DECIMAL = BigDecimal.valueOf(100L)

        fun fromMajorUnit(major: Double): Money {
            require(major.isFinite()) { "Amount must be finite, got $major" }
            val exactCents = BigDecimal(major).multiply(HUNDRED_DECIMAL)
            return Money(exactToCheckedCents(exactCents, "$major major units"))
        }

        fun fromMajorUnit(major: Long): Money = Money(Math.multiplyExact(major, 100L))
        fun fromMinorUnit(cents: Long): Money = Money(cents)

        private fun exactToCheckedCents(value: BigDecimal, expression: String): Long {
            if (value < LONG_MIN_DECIMAL || value > LONG_MAX_DECIMAL) {
                throw ArithmeticException("Money overflow: $expression")
            }
            // Match Kotlin/Java Math.round half-toward-+infinity semantics with exact Long bounds.
            val rounded = value.add(HALF_DECIMAL).setScale(0, RoundingMode.FLOOR)
            if (rounded < LONG_MIN_DECIMAL || rounded > LONG_MAX_DECIMAL) {
                throw ArithmeticException("Money overflow: $expression")
            }
            return rounded.longValueExact()
        }
    }
}
