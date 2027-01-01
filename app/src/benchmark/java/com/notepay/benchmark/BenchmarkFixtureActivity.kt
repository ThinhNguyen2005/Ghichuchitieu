package com.notepay.benchmark

import android.os.Bundle
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.room.withTransaction
import com.notepay.BuildConfig
import com.notepay.data.datastore.AppSettingsDataStore
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity
import dagger.hilt.android.AndroidEntryPoint
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shell-only, benchmark source set. Never available in ordinary release/debug APKs. */
@AndroidEntryPoint
class BenchmarkFixtureActivity : ComponentActivity() {
    @Inject lateinit var database: NotePayDatabase
    @Inject lateinit var settings: AppSettingsDataStore

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        check(BuildConfig.BUILD_TYPE == "benchmark" && packageName in labPackages)
        check(BuildConfig.SUPABASE_URL.isBlank() && BuildConfig.SUPABASE_ANON_KEY.isBlank())
        check(BuildConfig.WEB_CLIENT_ID.isBlank())
        val count = intent.getIntExtra("fixture_count", 0)
        require(count in setOf(100, 1_000, 10_000))
        val date = LocalDate.parse(requireNotNull(intent.getStringExtra("fixture_date")))
        require(date == LocalDate.now())
        val preset = requireNotNull(intent.getStringExtra("fixture_preset"))
        require(preset in setOf("warm_silk", "minimal_canvas"))
        val marker = TextView(this)
        setContentView(marker)
        lifecycleScope.launch {
            val anchor = date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            withContext(Dispatchers.IO) {
                seed(count, anchor)
                settings.setHasSeenWelcome(true)
                settings.setAppLanguage("en")
                settings.setThemeMode("light")
                settings.setThemeColor("sand")
                settings.setCurrencyCode("VND")
                settings.setHomeBalanceHidden(false)
                settings.setHomeBackgroundCustomImage(null)
                settings.setHomeBackgroundPreset(preset)
                settings.setHomeBackgroundBlurEnabled(false)
            }
            marker.text = "BENCHMARK_READY:$count:$date:$preset"
        }
    }

    private suspend fun seed(count: Int, anchor: Long) {
        // Destructive reset is explicitly limited to the guarded disposable benchmark package.
        database.clearAllTables()
        database.withTransaction {
            val walletId = database.walletDao().upsert(
                WalletEntity(
                    id = 1L,
                    name = "Benchmark Wallet",
                    initialBalanceCents = 100_000_000_00L,
                    iconKey = "cash",
                    colorKey = "primary",
                    isActive = true,
                    createdAt = anchor,
                ),
            )
            repeat(count) { index ->
                val id = index + 1L
                database.transactionDao().upsert(
                    TransactionEntity(
                        id = id,
                        amountCents = 1_000_000L + id * 100L,
                        type = "EXPENSE",
                        category = "FOOD",
                        note = if (id == count.toLong()) "Benchmark latest" else "Benchmark transaction $id",
                        occurredAt = anchor + id * 1_000L,
                        createdAt = anchor + id * 1_000L,
                        walletId = walletId,
                    ),
                )
            }
            database.billSplitDao().upsert(
                BillSplitEntity(
                    transactionId = count.toLong(),
                    debtorName = "Benchmark debtor",
                    amountCents = 250_000L,
                    memoCode = "BENCHMARK-ONLY",
                    createdAt = anchor,
                ),
            )
            val records = database.transactionDao().getAll()
            check(records.size == count)
            val expected = count * 1_000_000L + 100L * count * (count + 1L) / 2L
            check(records.sumOf { it.amountCents } == expected)
            check(database.billSplitDao().getAll().size == 1)
        }
    }

    companion object {
        private val labPackages = setOf("com.notepay.benchmark", "com.notepay.full.benchmark")
    }
}
