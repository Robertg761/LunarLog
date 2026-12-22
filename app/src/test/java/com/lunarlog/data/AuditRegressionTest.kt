package com.lunarlog.data

import com.lunarlog.data.backup.*
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDate

class AuditRegressionTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun datesIncludePeriodEndsAndMedicationRanges() {
        val repo = DataManagementRepository(mockk(), mockk(), mockk())
        val date = LocalDate.of(2025, 5, 1).toEpochDay()
        fun preview(data: BackupDataV2) = repo.describeBackup(BackupPayloadV2(exportedAtMillis = 0, data = data))
        assertTrue(preview(BackupDataV2(cycles = listOf(CycleDto(1, date, date + 4))))
            .contains("2025-05-01 to 2025-05-05"))
        assertTrue(preview(BackupDataV2(cycles = listOf(CycleDto(1, date))))
            .contains("ongoing period"))
        val med = MedicationDto(id = 1, name = "A", startDateEpochDay = date, endDateEpochDay = date + 6)
        assertTrue(preview(BackupDataV2(medications = listOf(med))).contains("2025-05-01 to 2025-05-07"))
    }

    @Test fun futureDoseCannotSuppressReminder() = runTest {
        val dao = mockk<MedicationDao>(relaxed = true)
        val repo = MedicationRepository(dao)
        val day = LocalDate.now().toEpochDay()
        try {
            repo.logDose(day, 1, System.currentTimeMillis() + 60_000)
            fail("Future dose accepted")
        } catch (_: IllegalArgumentException) { }
        coVerify(exactly = 0) { dao.logMedication(any()) }
        repo.logDose(day, 1)
        coVerify(exactly = 1) { dao.logMedication(any()) }
    }

    @Test fun largeUnicodeBackupStreamsAndRoundTrips() {
        val note = "日".repeat(2000)
        val entries = List(2000) { LogEntryDto(it + 1L, 20000, 1, "NOTE", note) }
        val data = BackupPayloadV2(exportedAtMillis = 1, data = BackupDataV2(logEntries = entries))
        val file = folder.newFile()
        file.outputStream().use { BackupStreams.write(data, it) }
        assertTrue(file.length() > LogValidation.MAX_BACKUP_BYTES)
        assertEquals(file.length(), BackupStreams.measure(data))
        assertEquals(3, BackupStreams.version(file))
        assertEquals(data, BackupStreams.read(file))
    }

    @Test fun publicRecordLimitIsInclusiveAndCheckedBeforeParsingRows() {
        val file = folder.newFile()
        val prefix = """{"version":3,"data":{"logEntries":["""
        val rows = "0,".repeat(BackupStreams.MAX_RECORDS - 1)
        file.writeText(prefix + rows + "0]}}")
        assertEquals(3, BackupStreams.version(file))
        file.writeText(prefix + rows + "0,0]}}")
        try {
            BackupStreams.version(file)
            fail("Excessive record count accepted")
        } catch (_: IllegalArgumentException) { }
    }
}
