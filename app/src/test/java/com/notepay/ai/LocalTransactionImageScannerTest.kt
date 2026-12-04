package com.notepay.ai

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class LocalTransactionImageScannerTest {

    @Test
    fun `parseEmvAmount parses whole and decimal tag 54 values accurately`() {
        assertThat(LocalTransactionImageScanner.parseEmvAmount("000201540850000.006304ABCD")).isEqualTo(50_000L)
        assertThat(LocalTransactionImageScanner.parseEmvAmount("0002015405500006304ABCD")).isEqualTo(50_000L)
        assertThat(LocalTransactionImageScanner.parseEmvAmount("000202540850000.506304ABCD")).isEqualTo(50_001L)
    }

    @Test
    fun `parseEmvAmount rejects non-positive, malformed, or truncated payloads`() {
        assertThat(LocalTransactionImageScanner.parseEmvAmount("000201540106304ABCD")).isNull()
        assertThat(LocalTransactionImageScanner.parseEmvAmount("0002015404-1006304ABCD")).isNull()
        assertThat(LocalTransactionImageScanner.parseEmvAmount("000201540712.34.56304ABCD")).isNull()
        assertThat(LocalTransactionImageScanner.parseEmvAmount("999999540550000")).isNull()
        assertThat(LocalTransactionImageScanner.parseEmvAmount("00020154101234")).isNull()
    }
}
