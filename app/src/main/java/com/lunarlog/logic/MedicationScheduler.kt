package com.lunarlog.logic

import com.lunarlog.data.Medication
import com.lunarlog.data.MedicationLog
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

object MedicationScheduler {

    fun isMedicationDueToday(medication: Medication, date: LocalDate): Boolean {
        if (medication.isArchived) return false
        val startDate = LocalDate.ofEpochDay(medication.startDate)
        val endDate = medication.endDate?.let { LocalDate.ofEpochDay(it) }

        if (date.isBefore(startDate)) return false
        if (endDate != null && date.isAfter(endDate)) return false

        return when (medication.frequency) {
            "daily" -> true
            "weekly" -> date.dayOfWeek == startDate.dayOfWeek
            "as_needed" -> false // Only manual logging
            else -> true
        }
    }

    fun reminderTimes(medication: Medication): List<Long> =
        medication.reminderTimes.ifEmpty { listOfNotNull(medication.reminderTime) }
            .filter { it in 0L..1439L }.distinct().sorted()

    fun needsReminder(medication: Medication, takenDoses: Int, scheduledMinutes: Long): Boolean {
        val index = reminderTimes(medication).indexOf(scheduledMinutes)
        return index >= 0 && takenDoses <= index
    }

    internal data class Reminder(
        val medication: Medication,
        val date: LocalDate,
        val minutes: Long,
        val instant: Instant
    ) {
        // Keep the configured wall-clock slot, even if DST shifts its delivery time.
        val slotKey get() = "${medication.id}:$minutes"
        val destination get() = "details/${date.toEpochDay()}"
    }

    private fun remindersOn(medication: Medication, date: LocalDate, zoneId: ZoneId): List<Reminder> {
        if (!isMedicationDueToday(medication, date)) return emptyList()
        return reminderTimes(medication).map { minutes ->
            val time = LocalTime.MIDNIGHT.plusMinutes(minutes)
            Reminder(medication, date, minutes, ZonedDateTime.of(date, time, zoneId).toInstant())
        }
    }

    internal fun activeSlots(medications: List<Medication>): Set<String> =
        medications.filterNot { it.isArchived || it.frequency == "as_needed" }
            .flatMap { med -> reminderTimes(med).map { "${med.id}:$it" } }.toSet()

    /** Scan (lastCheck, now] so a late wake-up also picks up intervening reminders. */
    internal fun dueReminders(
        medications: List<Medication>,
        previousSlots: Set<String>,
        lastCheck: Instant,
        now: Instant,
        zoneId: ZoneId
    ): List<Reminder> {
        if (lastCheck >= now || previousSlots.isEmpty()) return emptyList()
        val cutoff = now.minus(Duration.ofHours(6))
        val dates = listOf(cutoff.atZone(zoneId).toLocalDate(), now.atZone(zoneId).toLocalDate()).distinct()
        return dates.flatMap { date -> medications.flatMap { remindersOn(it, date, zoneId) } }
            .filter { it.slotKey in previousSlots && it.instant > lastCheck && it.instant in cutoff..now }
            .sortedBy { it.instant }
    }

    internal fun pendingReminders(
        reminders: List<Reminder>,
        logs: List<MedicationLog>,
        now: Instant
    ): List<Reminder> {
        val counts = logs.filter { it.taken && it.timestamp <= now.toEpochMilli() }
            .groupingBy { it.date to it.medicationId }.eachCount()
        return reminders.filter {
            val taken = counts[it.date.toEpochDay() to it.medication.id] ?: 0
            needsReminder(it.medication, taken, it.minutes)
        }
    }

    fun getNextReminderTime(
        medication: Medication,
        now: Instant = Instant.now(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Long? {
        if (reminderTimes(medication).isEmpty() || medication.isArchived || medication.frequency == "as_needed") return null
        var date = maxOf(now.atZone(zoneId).toLocalDate(), LocalDate.ofEpochDay(medication.startDate))
        // Today plus one full week covers both supported repeating frequencies.
        repeat(8) {
            if (medication.endDate != null && date.toEpochDay() > medication.endDate) return null
            // A spring gap can move 02:30 *after* 03:15. Compare instants, not wall times.
            val next = remindersOn(medication, date, zoneId).map { it.instant }
                .filter { it > now }.minOrNull()
            if (next != null) return next.toEpochMilli()
            date = date.plusDays(1)
        }
        return null
    }
}
