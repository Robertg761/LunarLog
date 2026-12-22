package com.lunarlog.logic

import com.lunarlog.data.Medication
import com.lunarlog.data.MedicationLog
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MedicationCatchUpTest {
    private val day = LocalDate.of(2026, 3, 8).toEpochDay()
    private val med = Medication(id = 1, name = "A", startDate = day, reminderTime = 480)
    private val before = Instant.parse("2026-03-08T07:59:00Z")
    private val now = Instant.parse("2026-03-08T08:10:00Z")
    private val ny = ZoneId.of("America/New_York")

    private fun due(
        meds: List<Medication>,
        start: Instant = before,
        end: Instant = now,
        zone: ZoneId = ZoneOffset.UTC,
        previous: List<Medication> = meds
    ) = MedicationScheduler.dueReminders(meds, MedicationScheduler.activeSlots(previous), start, end, zone)

    @Test fun delayedWakeIncludesAllDueSlotsOnlyOnce() {
        val meds = listOf(
            med.copy(dosesPerDay = 2, reminderTimes = listOf(480, 485)),
            med.copy(id = 2, reminderTime = 485),
            med.copy(id = 3, reminderTime = 495)
        )
        assertEquals(listOf("1:480", "1:485", "2:485"), due(meds).map { it.slotKey })
        assertTrue(due(meds, now, now.plusSeconds(1)).isEmpty())
        assertTrue(due(meds, previous = emptyList()).isEmpty())
        assertEquals(listOf("1:480"), due(meds, previous = listOf(med)).map { it.slotKey })
    }

    @Test fun onlyTakenDosesThroughNowCount() {
        val reminders = due(listOf(med))
        val future = MedicationLog(date = day, medicationId = 1, timestamp = now.toEpochMilli() + 1)
        val taken = future.copy(timestamp = now.toEpochMilli())
        val ignored = listOf(future, taken.copy(taken = false), taken.copy(medicationId = 2))
        assertEquals(1, MedicationScheduler.pendingReminders(reminders, ignored, now).size)
        assertTrue(MedicationScheduler.pendingReminders(reminders, listOf(taken), now).isEmpty())
    }

    @Test fun delayedFinalDoseOpensTheOriginalDayAndIgnoresTodaysLogs() {
        val after = Instant.parse("2026-03-09T00:05:00Z")
        val reminders = due(listOf(med.copy(reminderTime = 1425, endDate = day)), before, after)
        val today = MedicationLog(date = day + 1, medicationId = 1, timestamp = after.toEpochMilli())
        val pending = MedicationScheduler.pendingReminders(reminders, listOf(today), after)
        assertEquals("details/$day", pending.single().destination)
        assertTrue(MedicationScheduler.pendingReminders(reminders, listOf(today.copy(date = day)), after).isEmpty())
    }

    @Test fun sixHourCutoffIsExact() {
        val six = Instant.parse("2026-03-08T14:00:00Z")
        assertEquals(1, due(listOf(med), before, six).size)
        assertTrue(due(listOf(med), before, six.plusMillis(1)).isEmpty())
    }

    @Test fun springGapPreservesConfiguredSlotsAndOrdersByInstant() {
        val meds = listOf(med.copy(dosesPerDay = 3, reminderTimes = listOf(150, 195, 210)))
        val start = Instant.parse("2026-03-08T06:59:00Z")
        val end = Instant.parse("2026-03-08T07:30:00Z")
        val next = MedicationScheduler.getNextReminderTime(meds.single(), start, ny)
        assertEquals(Instant.parse("2026-03-08T07:15:00Z").toEpochMilli(), next)
        val reminders = due(meds, start, end, ny)
        assertEquals(listOf(195L, 150L, 210L), reminders.map { it.minutes })
        assertEquals(3, MedicationScheduler.pendingReminders(reminders, emptyList(), end).size)
    }

    @Test fun repeatedAutumnHourFiresOnlyOnce() {
        val start = Instant.parse("2026-11-01T05:00:00Z")
        val end = Instant.parse("2026-11-01T06:45:00Z")
        val meds = listOf(med.copy(reminderTime = 90))
        assertEquals(Instant.parse("2026-11-01T05:30:00Z"), due(meds, start, end, ny).single().instant)
        assertTrue(due(meds, start.plusSeconds(3600), end, ny).isEmpty())
    }
}
