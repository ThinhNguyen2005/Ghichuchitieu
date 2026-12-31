package com.notepay.feature.backup

import android.app.Application
import android.net.Uri
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.notepay.MainDispatcherRule
import com.notepay.R
import com.notepay.core.common.AppLogger
import com.notepay.core.common.DiagnosticEvent
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.data.backup.DataExporter
import com.notepay.data.backup.DataImporter
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackupRestorePrivacyTest {

    @get:Rule val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun `backup actions report fixed feedback and diagnostics instead of exception text`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val app = RuntimeEnvironment.getApplication()
            val uri = Uri.parse("content://example.invalid/synthetic-backup")
            val marker = "FAKE_NOTE 76501 FAKE_BALANCE FAKE_NAME FAKE_ACCOUNT FAKE_OCR " +
                "FAKE_NOTIFICATION marker@example.invalid FAKE_TOKEN"
            val exporter = mockk<DataExporter>()
            val importer = mockk<DataImporter>()
            coEvery { exporter.exportToJson() } throws IOException(marker)
            coEvery { importer.readFromFile(uri) } throws IOException(marker)
            val viewModel = BackupRestoreViewModel(exporter, importer, app, mainDispatcherRule.testDispatcher)

            viewModel.feedback.test {
                viewModel.exportToFile(uri)
                val export = awaitItem()
                assertThat(export.message).isEqualTo(app.getString(R.string.backup_export_error))
                assertThat(export.type).isEqualTo(FeedbackType.Error)
                assertThat(viewModel.state.value.isExporting).isFalse()

                viewModel.importFromFile(uri)
                val restore = awaitItem()
                assertThat(restore.message).isEqualTo(app.getString(R.string.backup_import_error))
                assertThat(restore.type).isEqualTo(FeedbackType.Error)
                assertThat(viewModel.state.value.isImporting).isFalse()
            }

            val logs = ShadowLog.getLogsForTag(AppLogger.TAG)
            assertThat(logs.map { it.msg }).containsExactly(
                DiagnosticEvent.BACKUP_EXPORT_FAILED.name,
                DiagnosticEvent.BACKUP_IMPORT_FAILED.name,
            )
            assertThat(logs.all { it.throwable == null }).isTrue()
        }
}
