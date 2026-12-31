package com.notepay.data.remote

import android.content.Context
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CurrencyRateRepositoryConcurrencyTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun clearSyntheticCache() {
        context.getSharedPreferences("currency_rate_cache", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun staleSuccessfulResponseReturnsNewerSnapshotAndCannotOverwriteCache() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val repo = CurrencyRateRepository(context) { url ->
            when (calls.incrementAndGet()) {
                1 -> response(url, 20_000, "synthetic-old", entered, release)
                2 -> response(url, 25_000, "synthetic-new")
                else -> error("Unexpected HTTP request; valid cache must be reused")
            }
        }
        val old = async(Dispatchers.Default) { repo.getVndRates(forceRefresh = true) }
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue()
            val fresh = repo.getVndRates(forceRefresh = true)
            assertThat(fresh.lastUpdatedUtc).isEqualTo("synthetic-new")
            assertThat(repo.readCachedSnapshot()).isEqualTo(fresh)
            release.countDown()
            assertThat(old.await()).isEqualTo(fresh)
            assertThat(repo.readCachedSnapshot()).isEqualTo(fresh)
            assertThat(repo.getVndRates()).isEqualTo(fresh)
            assertThat(calls.get()).isEqualTo(2)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun cancelledBlockingHttpCannotCommitOrReplaceNewerCache() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val repo = CurrencyRateRepository(context) { url ->
            when (calls.incrementAndGet()) {
                1 -> response(url, 20_000, "synthetic-old", entered, release)
                2 -> response(url, 25_000, "synthetic-new")
                else -> error("Unexpected HTTP request")
            }
        }
        val old = async(Dispatchers.Default) { repo.getVndRates(forceRefresh = true) }
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue()
            old.cancel()
            val newer = repo.getVndRates(forceRefresh = true)
            release.countDown()
            old.join() // Wait for the noncooperative HTTP body to really finish.
            assertFailsWith<CancellationException> { old.await() }
            assertThat(repo.readCachedSnapshot()).isEqualTo(newer)
            assertThat(calls.get()).isEqualTo(2)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun cancelledSuccessfulBlockingHttpCannotPopulateEmptyCacheWithoutSuccessor() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val repo = CurrencyRateRepository(context) { url ->
            check(calls.incrementAndGet() == 1)
            response(url, 20_000, "synthetic-cancelled", entered, release)
        }
        val request = async(Dispatchers.Default) { repo.getVndRates(forceRefresh = true) }
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue()
            request.cancel()
            release.countDown()
            request.join()
            assertFailsWith<CancellationException> { request.await() }
            assertThat(repo.readCachedSnapshot()).isNull()
            assertThat(calls.get()).isEqualTo(1)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun failedNewerRefreshDoesNotDiscardAnEarlierValidResponse() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val repo = CurrencyRateRepository(context) { url ->
            when (calls.incrementAndGet()) {
                1 -> response(url, 20_000, "synthetic-valid", entered, release)
                2, 3 -> response(url, 0, "synthetic-error", status = 503)
                else -> error("Unexpected HTTP request")
            }
        }
        val older = async(Dispatchers.Default) { repo.getVndRates(forceRefresh = true) }
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue()
            assertFailsWith<IllegalStateException> { repo.getVndRates(forceRefresh = true) }
            release.countDown()
            val valid = older.await()
            assertThat(valid.lastUpdatedUtc).isEqualTo("synthetic-valid")
            assertThat(repo.readCachedSnapshot()).isEqualTo(valid)
            assertThat(calls.get()).isEqualTo(3)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun cancelledFailingPrimaryDoesNotStartFallbackOrWriteCache() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val repo = CurrencyRateRepository(context) { url ->
            check(calls.incrementAndGet() == 1) { "Cancelled request must not start fallback" }
            response(url, 0, "synthetic-error", entered, release, status = 503)
        }
        val old = async(Dispatchers.Default) { repo.getVndRates(forceRefresh = true) }
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue()
            old.cancel()
            release.countDown()
            old.join() // Wait for the noncooperative HTTP body to really finish.
            assertFailsWith<CancellationException> { old.await() }
            assertThat(repo.readCachedSnapshot()).isNull()
            assertThat(calls.get()).isEqualTo(1)
        } finally {
            release.countDown()
        }
    }

    private fun response(
        url: URL,
        vndPerUsd: Int,
        label: String,
        entered: CountDownLatch? = null,
        release: CountDownLatch? = null,
        status: Int = 200,
    ): HttpURLConnection = object : HttpURLConnection(url) {
        override fun getResponseCode(): Int {
            entered?.countDown()
            check(release?.await(5, TimeUnit.SECONDS) != false) { "Controlled HTTP gate timed out" }
            return status
        }

        override fun getInputStream() = ByteArrayInputStream(
            """
            {"result":"success","base_code":"USD",
            "rates":{"USD":1,"VND":$vndPerUsd,"EUR":0.9,"JPY":100,"GBP":0.8,"KRW":1000,"SGD":1.2,"THB":30},
            "time_last_update_utc":"$label","time_next_update_unix":4102444800}
            """.trimIndent().toByteArray(),
        )

        override fun getErrorStream() = ByteArrayInputStream("{}".toByteArray())
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun connect() = Unit
    }
}
