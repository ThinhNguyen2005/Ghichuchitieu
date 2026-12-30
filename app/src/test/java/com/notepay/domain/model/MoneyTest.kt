package com.notepay.domain.model

import com.google.common.truth.Truth.assertThat
import com.notepay.domain.money.Money
import org.junit.Assert.assertThrows
import org.junit.Test

class MoneyTest {

    @Test
    fun `arithmetic sign and comparison operators produce exact cents`() {
        assertThat(Money.ZERO.isPositive()).isFalse()
        assertThat(Money.ZERO.isNegative()).isFalse()
        assertThat(Money.ZERO.isZero()).isTrue()

        val a = Money(10_00)
        val b = Money(3_50)
        assertThat(a + b).isEqualTo(Money(13_50))
        assertThat(a - b).isEqualTo(Money(6_50))
        assertThat(-Money(5_00)).isEqualTo(Money(-5_00))
        assertThat(Money(-7_00).abs()).isEqualTo(Money(7_00))
        assertThat(Money(5_00) > Money(4_99)).isTrue()
        assertThat(Money(5_00) < Money(5_01)).isTrue()
    }

    @Test
    fun `fromMajorUnit scales double and Long boundary accurately`() {
        assertThat(Money.fromMajorUnit(50_000.0).amountInCents).isEqualTo(5_000_000L)
        val largestSafe = Long.MAX_VALUE / 100L
        assertThat(Money.fromMajorUnit(largestSafe).amountInCents).isEqualTo(largestSafe * 100L)
    }

    @Test
    fun `arithmetic operations beyond Long bounds throw ArithmeticException`() {
        val huge = Money(Long.MAX_VALUE / 2L)
        val overflowOperations: List<() -> Any> = listOf(
            { Money(Long.MAX_VALUE) + Money(1L) },
            { Money(Long.MIN_VALUE) - Money(1L) },
            { Money(Long.MAX_VALUE / 2L) * 3L },
            { Money(Long.MAX_VALUE) * 2.0 },
            { Money(1L shl 62) * 2.0 },
            { Money((1L shl 62) + 1L) * -2.0 },
            { Money(Long.MIN_VALUE) * -1.0 },
            { Money(-(1L shl 62)) * 2.1 },
            { Money.fromMajorUnit((1L shl 62).toDouble() / 50.0) },
            { Money.fromMajorUnit(Long.MAX_VALUE.toDouble() / 100.0) },
            { -Money(Long.MIN_VALUE) },
            { Money(Long.MIN_VALUE).abs() },
            { Money(Long.MIN_VALUE) / -1L },
            { Money.fromMajorUnit(Long.MAX_VALUE / 100L + 1L) },
            { Money.fromMajorUnit(Long.MIN_VALUE / 100L - 1L) },
            { listOf(huge, huge, huge).reduce { acc, m -> acc + m } },
        )

        overflowOperations.forEach { op ->
            assertThrows(ArithmeticException::class.java) { op() }
        }
    }

    @Test
    fun `double boundary allows exact Long MIN_VALUE and MAX_VALUE without precision loss`() {
        val exactMin = Money(1L shl 62) * -2.0
        assertThat(exactMin.amountInCents).isEqualTo(Long.MIN_VALUE)

        val exactMax = Money(Long.MAX_VALUE) * 1.0
        assertThat(exactMax.amountInCents).isEqualTo(Long.MAX_VALUE)

        // In binary64, Long.MIN_VALUE.toDouble() / 100.0 is exactly -92233720368547760.0;
        // multiplying by exact 100 yields Long.MIN_VALUE - 192, so it must overflow.
        val minDiv100 = Long.MIN_VALUE.toDouble() / 100.0
        assertThrows(ArithmeticException::class.java) {
            Money.fromMajorUnit(minDiv100)
        }
        val nextUpMinDiv100 = Math.nextUp(minDiv100)
        assertThat(Money.fromMajorUnit(nextUpMinDiv100).amountInCents).isEqualTo(-9_223_372_036_854_774_400L)

        val justBelowMaxDouble = Math.nextDown(Long.MAX_VALUE.toDouble())
        assertThat((Money(1L) * justBelowMaxDouble).amountInCents).isEqualTo(justBelowMaxDouble.toLong())

        assertThrows(ArithmeticException::class.java) {
            Money(1L) * Long.MAX_VALUE.toDouble()
        }
    }

    @Test
    fun `non finite double inputs throw IllegalArgumentException`() {
        listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { Money(100_00) * invalid }
            assertThrows(IllegalArgumentException::class.java) { Money.fromMajorUnit(invalid) }
        }
    }

    @Test
    fun `exchange rate multiplication rounds nearest half up toward positive infinity`() {
        assertThat((Money(100_00) * 1.00005).amountInCents).isEqualTo(10_001L)
        assertThat((Money(1_00) * 25_456.784).amountInCents).isEqualTo(2_545_678L)
        assertThat((Money(1_00) * 25_456.786).amountInCents).isEqualTo(2_545_679L)
        assertThat((Money(-1_00) * 1.236).amountInCents).isEqualTo(-124L)
        assertThat((Money(10_00) * 0.0).amountInCents).isEqualTo(0L)
        assertThat((Money(10_00) * -0.5).amountInCents).isEqualTo(-5_00L)
    }

    @Test
    fun `splitEvenly preserves exact Long sum for positive and negative remainders`() {
        val positiveParts = Money(10_00).splitEvenly(3)
        assertThat(positiveParts.map { it.amountInCents }).containsExactly(334L, 333L, 333L).inOrder()
        assertThat(positiveParts.reduce { acc, m -> acc + m }).isEqualTo(Money(10_00))

        val negativeParts = Money(-10_00).splitEvenly(3)
        assertThat(negativeParts.map { it.amountInCents }).containsExactly(-334L, -333L, -333L).inOrder()
        assertThat(negativeParts.reduce { acc, m -> acc + m }).isEqualTo(Money(-10_00))

        val singleRemainder = Money(1L).splitEvenly(4)
        assertThat(singleRemainder.map { it.amountInCents }).containsExactly(1L, 0L, 0L, 0L).inOrder()
        assertThat(singleRemainder.reduce { acc, m -> acc + m }).isEqualTo(Money(1L))
    }
}
