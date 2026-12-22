package com.lunarlog.workers

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.lunarlog.R
import com.lunarlog.data.MedicationRepository
import com.lunarlog.logic.MedicationScheduler
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@HiltWorker
class MedicationReminderRescheduleWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted workerParameters: WorkerParameters,
    private val medicationRepository: MedicationRepository
) : CoroutineWorker(context, workerParameters) {

    override suspend fun doWork(): Result = try {
        // WorkManager REPLACE can start a successor before cancellation finishes.
        dispatchLock.withLock { dispatchAndSchedule() }
        Result.success()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        Result.retry()
    }

    private suspend fun dispatchAndSchedule() {
        val now = Instant.now()
        val zone = ZoneId.systemDefault()
        val medications = medicationRepository.getAllMedicationsSync()
        val checkpoint = applicationContext.getSharedPreferences(
            NotificationWorkScheduler.MEDICATION_CHECKPOINT, Context.MODE_PRIVATE
        )
        // A new schedule or time zone starts now. Never replay slots from before setup.
        val slots = if (checkpoint.getString("zone", null) == zone.id) {
            checkpoint.getStringSet("slots", null).orEmpty()
        } else emptySet()
        val lastCheck = Instant.ofEpochMilli(checkpoint.getLong("through", now.toEpochMilli()))
        val due = MedicationScheduler.dueReminders(medications, slots, lastCheck, now, zone)
        val logs = due.map { it.date }.distinct().flatMap {
            medicationRepository.getLogsForDateSync(it.toEpochDay())
        }
        MedicationScheduler.pendingReminders(due, logs, now).forEach { sendNotification(it) }

        // Save only opaque medication IDs and configured minutes, never names or dose logs.
        check(checkpoint.edit()
            .putLong("through", now.toEpochMilli())
            .putString("zone", zone.id)
            .putStringSet("slots", MedicationScheduler.activeSlots(medications))
            .commit())

        val next = medications.mapNotNull { MedicationScheduler.getNextReminderTime(it, now, zone) }.minOrNull()
        if (next == null) {
            NotificationWorkScheduler.cancelPendingMedicationReminder(applicationContext)
        } else {
            NotificationWorkScheduler.enqueueMedicationReminder(applicationContext, next)
        }
    }

    private fun sendNotification(reminder: MedicationScheduler.Reminder) {
        val medication = reminder.medication
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return

        val notificationManager = applicationContext
            .getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Medication reminders",
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )

        val scheduled = reminder.date.atStartOfDay().plusMinutes(reminder.minutes)
            .format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT))
        val privateText = listOfNotNull(
            medication.name,
            medication.dosage.takeIf { it.isNotBlank() }
        ).joinToString(" • ")
        val publicVersion = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("LunarLog reminder")
            .setContentText("Open LunarLog to view details")
            .build()
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Medication reminder • $scheduled")
            .setWhen(reminder.instant.toEpochMilli())
            .setOnlyAlertOnce(true)
            .setContentIntent(notificationDestination(applicationContext, reminder.destination))
            .setContentText(privateText)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .build()

        notificationManager.notify("medication:${reminder.date}:${reminder.minutes}", medication.id, notification)
    }

    companion object {
        private val dispatchLock = Mutex()
        private const val CHANNEL_ID = "lunar_log_medications"
    }
}
