package com.notepay.feature.assets.export

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ExportReportCachePruningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun pruneExportCache_deletesFilesOlderThan24Hours() {
        val dir = tempFolder.newFolder("exported_reports")
        val nowMs = 1_750_000_000_000L
        val oneHourMs = 60L * 60L * 1_000L
        val oneDayMs = 24L * oneHourMs

        val stale25h = createDatedFile(dir, "stale_25h.xlsx", nowMs - 25L * oneHourMs)
        val staleJustOver = createDatedFile(dir, "stale_over.csv", nowMs - oneDayMs - 1_000L)
        val freshBoundary = createDatedFile(dir, "fresh_boundary.xlsx", nowMs - oneDayMs)
        val freshRecent = createDatedFile(dir, "fresh_recent.xlsx", nowMs - oneHourMs)

        pruneExportCache(dir = dir, nowMs = nowMs, maxAgeMs = oneDayMs, maxFilesToKeep = 3)

        assertThat(stale25h.exists()).isFalse()
        assertThat(staleJustOver.exists()).isFalse()
        assertThat(freshBoundary.exists()).isTrue()
        assertThat(freshRecent.exists()).isTrue()
    }

    @Test
    fun pruneExportCache_capsRemainingFilesSoWriteLeavesAtMostThreeNewest() {
        val dir = tempFolder.newFolder("exported_reports_cap")
        val nowMs = 1_750_000_000_000L
        val minuteMs = 60L * 1_000L

        val f1 = createDatedFile(dir, "report_1.xlsx", nowMs - 5L * minuteMs)
        val f2 = createDatedFile(dir, "report_2.xlsx", nowMs - 4L * minuteMs)
        val f3 = createDatedFile(dir, "report_3.xlsx", nowMs - 3L * minuteMs)
        val f4 = createDatedFile(dir, "report_4.xlsx", nowMs - 2L * minuteMs)
        val f5 = createDatedFile(dir, "report_5.xlsx", nowMs - 1L * minuteMs)

        pruneExportCache(dir = dir, nowMs = nowMs, maxFilesToKeep = 3)

        assertThat(f1.exists()).isFalse()
        assertThat(f2.exists()).isFalse()
        assertThat(f3.exists()).isFalse()
        assertThat(f4.exists()).isTrue()
        assertThat(f5.exists()).isTrue()

        val newlyWritten = createDatedFile(dir, "report_6.xlsx", nowMs)
        val remaining = dir.listFiles()?.map { it.name }?.toSet().orEmpty()
        assertThat(remaining).containsExactly(f4.name, f5.name, newlyWritten.name)
        assertThat(remaining.size).isAtMost(3)
    }

    @Test
    fun pruneExportCache_combinesAgeAndCountPruning() {
        val dir = tempFolder.newFolder("exported_reports_combined")
        val nowMs = 1_750_000_000_000L
        val hourMs = 60L * 60L * 1_000L

        val old1 = createDatedFile(dir, "old_1.csv", nowMs - 48L * hourMs)
        val old2 = createDatedFile(dir, "old_2.csv", nowMs - 30L * hourMs)
        val fresh1 = createDatedFile(dir, "fresh_1.csv", nowMs - 10L * hourMs)
        val fresh2 = createDatedFile(dir, "fresh_2.csv", nowMs - 5L * hourMs)
        val fresh3 = createDatedFile(dir, "fresh_3.csv", nowMs - 2L * hourMs)
        val fresh4 = createDatedFile(dir, "fresh_4.csv", nowMs - 1L * hourMs)

        pruneExportCache(dir = dir, nowMs = nowMs, maxFilesToKeep = 3)

        assertThat(old1.exists()).isFalse()
        assertThat(old2.exists()).isFalse()
        assertThat(fresh1.exists()).isFalse()
        assertThat(fresh2.exists()).isFalse()
        assertThat(fresh3.exists()).isTrue()
        assertThat(fresh4.exists()).isTrue()
    }

    @Test
    fun pruneExportCache_emptyOrMissingDirectory_doesNotThrow() {
        val emptyDir = tempFolder.newFolder("exported_reports_empty")
        val missingDir = File(tempFolder.root, "does_not_exist")

        pruneExportCache(dir = emptyDir)
        pruneExportCache(dir = missingDir)

        assertThat(emptyDir.listFiles()).isEmpty()
    }

    private fun createDatedFile(dir: File, name: String, lastModifiedMs: Long): File {
        val file = File(dir, name)
        file.writeText("report")
        assertThat(file.setLastModified(lastModifiedMs)).isTrue()
        return file
    }
}
