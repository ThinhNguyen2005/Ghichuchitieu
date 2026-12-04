package com.notepay.core.navigation

import androidx.core.net.toUri
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class RouteEncodingTest {

    @Test
    fun billSplit_withCreateAndTransactionId_encodesAndParsesRoundTrip() {
        val route = Route.BillSplit.withCreate(42L)

        assertThat(route).isEqualTo("bill-split?showCreate=true&transactionId=42")
        val uri = "android-app://androidx.navigation/$route".toUri()
        assertThat(uri.getQueryParameter(Route.BillSplit.ARG_SHOW_CREATE)).isEqualTo("true")
        assertThat(uri.getQueryParameter(Route.BillSplit.ARG_TRANSACTION_ID)?.toLong()).isEqualTo(42L)
    }

    @Test
    fun billSplit_withCreateWithoutTransactionId_omitsTransactionId() {
        assertThat(Route.BillSplit.withCreate()).isEqualTo("bill-split?showCreate=true")
        assertThat(Route.BillSplit.withCreate(null)).isEqualTo("bill-split?showCreate=true")
        assertThat(Route.BillSplit.withCreate(0L)).isEqualTo("bill-split?showCreate=true")
        assertThat(Route.BillSplit.withCreate(-1L)).isEqualTo("bill-split?showCreate=true")

        val uri = "android-app://androidx.navigation/${Route.BillSplit.withCreate()}".toUri()
        assertThat(uri.getQueryParameter(Route.BillSplit.ARG_SHOW_CREATE)).isEqualTo("true")
        assertThat(uri.getQueryParameter(Route.BillSplit.ARG_TRANSACTION_ID)).isNull()
    }

    @Test
    fun subscription_withCreateSpecialCharactersAndVietnamese_roundTripsCleanly() {
        val rawName = "Cà phê 50% / sáng"
        val amountCents = 45_000_00L
        val route = Route.Subscription.withCreate(rawName, amountCents)

        val uri = "android-app://androidx.navigation/$route".toUri()
        assertThat(uri.getQueryParameter(Route.Subscription.ARG_SHOW_CREATE)).isEqualTo("true")
        assertThat(uri.getQueryParameter(Route.Subscription.ARG_PREFILL_NAME)).isEqualTo(rawName)
        assertThat(uri.getQueryParameter(Route.Subscription.ARG_PREFILL_AMOUNT_CENTS)?.toLong())
            .isEqualTo(amountCents)
    }

    @Test
    fun subscription_withCreateQueryDelimiters_roundTripsWithoutSplittingParams() {
        val rawName = "Netflix & Spotify = 100% + VAT? #home"
        val amountCents = 120_000_00L
        val route = Route.Subscription.withCreate(rawName, amountCents)

        val uri = "android-app://androidx.navigation/$route".toUri()
        assertThat(uri.getQueryParameter(Route.Subscription.ARG_SHOW_CREATE)).isEqualTo("true")
        assertThat(uri.getQueryParameter(Route.Subscription.ARG_PREFILL_NAME)).isEqualTo(rawName)
        assertThat(uri.getQueryParameter(Route.Subscription.ARG_PREFILL_AMOUNT_CENTS)?.toLong())
            .isEqualTo(amountCents)
    }

    @Test
    fun subscription_withCreateWithoutPrefill_omitsOptionalParams() {
        val route = Route.Subscription.withCreate()

        assertThat(route).isEqualTo("subscription?showCreate=true")
        val uri = "android-app://androidx.navigation/$route".toUri()
        assertThat(uri.getQueryParameter(Route.Subscription.ARG_SHOW_CREATE)).isEqualTo("true")
        assertThat(uri.getQueryParameter(Route.Subscription.ARG_PREFILL_NAME)).isNull()
        assertThat(uri.getQueryParameter(Route.Subscription.ARG_PREFILL_AMOUNT_CENTS)).isNull()
    }
}
