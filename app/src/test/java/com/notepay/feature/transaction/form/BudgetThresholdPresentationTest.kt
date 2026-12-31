package com.notepay.feature.transaction.form

import android.content.res.Configuration
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BudgetThresholdPresentationTest {
    @Test
    fun `large exact percentage formats in English and Vietnamese Android resources`() {
        val application = RuntimeEnvironment.getApplication()
        val expected = "922337203685477580700%"
        for (locale in listOf(Locale.ENGLISH, Locale.forLanguageTag("vi"))) {
            val configuration = Configuration(application.resources.configuration).apply { setLocale(locale) }
            val context = application.createConfigurationContext(configuration)
            val feedback = BudgetThresholdAlertChecker.evaluatePercentage(context, "QA", Long.MAX_VALUE, 1L)
            assertThat(feedback?.message).contains(expected)
            assertThat(feedback?.message).contains("QA")
            assertThat(feedback?.message).doesNotContain("-100%")
        }
    }
}
