package com.notepay.ui

import androidx.compose.ui.text.AnnotatedString
import com.notepay.core.designsystem.formatter.MoneyFormatter
import com.notepay.core.designsystem.util.VietnamCurrencyVisualTransformation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class VietnamCurrencyVisualTransformationTest {

    private val transformation = VietnamCurrencyVisualTransformation()

    @Before
    fun setUp() {
        MoneyFormatter.resetToDefault()
    }

    @After
    fun tearDown() {
        MoneyFormatter.resetToDefault()
    }

    @Test
    fun `formats digit strings into VND display with dots and suffix`() {
        listOf(
            "" to "",
            "5" to "5 đ",
            "5000" to "5.000 đ",
            "5000000" to "5.000.000 đ",
        ).forEach { (raw, expected) ->
            assertEquals(expected, transformation.filter(AnnotatedString(raw)).text.text)
        }
    }

    @Test
    fun `maps cursor offsets bidirectionally across separators and suffix`() {
        val single = transformation.filter(AnnotatedString("5")).offsetMapping
        assertEquals(0, single.originalToTransformed(0))
        assertEquals(1, single.originalToTransformed(1))
        assertEquals(1, single.transformedToOriginal(2))
        assertEquals(1, single.transformedToOriginal(3))

        val seven = transformation.filter(AnnotatedString("5000000")).offsetMapping
        // "5000000" -> "5.000.000 đ"
        listOf(0 to 0, 1 to 2, 3 to 4, 4 to 6, 7 to 9).forEach { (orig, trans) ->
            assertEquals(trans, seven.originalToTransformed(orig))
        }
        listOf(0 to 0, 1 to 1, 2 to 1, 5 to 4, 9 to 7, 11 to 7).forEach { (trans, orig) ->
            assertEquals(orig, seven.transformedToOriginal(trans))
        }

        val empty = transformation.filter(AnnotatedString("")).offsetMapping
        assertEquals(0, empty.originalToTransformed(0))
        assertEquals(0, empty.transformedToOriginal(0))
    }

    @Test
    fun `formats USD with prefix symbol and comma separators with valid cursor mapping`() {
        MoneyFormatter.updateConfig(
            currencyCode = "USD",
            symbolPosition = "before",
            thousandSeparator = "comma",
        )
        listOf(
            "" to "",
            "5" to "$5",
            "5000" to "$5,000",
            "5000000" to "$5,000,000",
        ).forEach { (raw, expected) ->
            assertEquals(expected, transformation.filter(AnnotatedString(raw)).text.text)
        }

        val seven = transformation.filter(AnnotatedString("5000000")).offsetMapping
        // "5000000" -> "$5,000,000"
        listOf(0 to 1, 1 to 3, 3 to 5, 4 to 7, 7 to 10).forEach { (orig, trans) ->
            assertEquals(trans, seven.originalToTransformed(orig))
        }
        listOf(0 to 0, 1 to 0, 2 to 1, 3 to 1, 6 to 4, 10 to 7).forEach { (trans, orig) ->
            assertEquals(orig, seven.transformedToOriginal(trans))
        }
    }

    @Test
    fun `formats EUR with suffix symbol and dot separator`() {
        MoneyFormatter.updateConfig(
            currencyCode = "EUR",
            symbolPosition = "after",
            thousandSeparator = "dot",
        )
        assertEquals("5.000.000 €", transformation.filter(AnnotatedString("5000000")).text.text)
    }
}
