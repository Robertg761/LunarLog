package com.lunarlog.ui.settings

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lunarlog.data.backup.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RestoreJournalTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun restartedRestoreProtectsOriginalAtEveryInterruptionPoint() {
        val original = BackupPayloadV2(exportedAtMillis = 1, data = BackupDataV2(
            dailyLogs = listOf(DailyLogDto(dateEpochDay = 20_000, notes = "before"))
        ))
        val next = BackupPayloadV2(exportedAtMillis = 2, data = BackupDataV2())
        val writer = RestoreJournal(folder.root)
        writer.preserve(original)
        for (step in RestoreJournal.Step.entries) {
            val pending = RestoreJournal.Pending(step, BackupPreferencesDto(themeSeedColor = 42L))
            writer.mark(pending)
            val restarted = RestoreJournal(folder.root)
            assertEquals(pending, restarted.read())
            try {
                restarted.preserve(next)
                fail("Retry replaced the recovery file")
            } catch (_: IllegalStateException) { }
            assertEquals(original, BackupStreams.read(restarted.recovery))
        }
        writer.finish()
        assertNull(writer.read())
        writer.preserve(next)
        assertEquals(next, BackupStreams.read(writer.recovery))
    }
}
