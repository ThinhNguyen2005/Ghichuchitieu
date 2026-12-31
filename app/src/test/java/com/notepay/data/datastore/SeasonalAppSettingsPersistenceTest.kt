package com.notepay.data.datastore

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SeasonalAppSettingsPersistenceTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun togglePersistsAcrossDataStoreRecreation() = runTest {
        val file = folder.root.resolve("seasonal.preferences_pb")
        suspend fun withStore(block: suspend (AppSettingsDataStore) -> Unit) {
            val job = SupervisorJob()
            try {
                val store = PreferenceDataStoreFactory.create(
                    scope = CoroutineScope(job + Dispatchers.IO),
                    produceFile = { file },
                )
                block(AppSettingsDataStore(store))
            } finally {
                job.cancelAndJoin()
            }
        }

        withStore {
            assertThat(it.seasonalThemesEnabled.first()).isTrue()
            it.setSeasonalThemesEnabled(false)
        }
        withStore {
            assertThat(it.seasonalThemesEnabled.first()).isFalse()
            it.setSeasonalThemesEnabled(true)
        }
        withStore {
            assertThat(it.seasonalThemesEnabled.first()).isTrue()
        }
    }
}
