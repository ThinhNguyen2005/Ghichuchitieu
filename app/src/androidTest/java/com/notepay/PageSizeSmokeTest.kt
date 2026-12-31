package com.notepay

import android.system.Os
import android.system.OsConstants
import androidx.lifecycle.Lifecycle
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.entity.WalletEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PageSizeSmokeTest {
    @Test
    fun appLaunchesOnExpectedPageSize() {
        val pageSize = Os.sysconf(OsConstants._SC_PAGESIZE)
        assertTrue(pageSize > 0)
        InstrumentationRegistry.getArguments().getString("expectedPageSize")?.let {
            assertEquals(it.toLong(), pageSize)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
        }
    }

    @Test
    fun roomPersistsAndReadsSyntheticWallet() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, NotePayDatabase::class.java).build()
        try {
            runBlocking {
                val wallets = db.walletDao()
                val wallet = WalletEntity(
                    name = "CI page-size fixture",
                    initialBalanceCents = 123L,
                    iconKey = "cash",
                    colorKey = "green",
                    createdAt = 1L,
                )
                val id = wallets.upsert(wallet)
                assertEquals(wallet.copy(id = id), wallets.getById(id))
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun mlKitTextRecognitionClientInitializes() {
        // This does not assert OCR inference: the unbundled model is provisioned by Play Services.
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).close()
    }
}
