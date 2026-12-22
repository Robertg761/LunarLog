package com.lunarlog.workers

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

@HiltWorker
class MedicationReminderWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted workerParameters: WorkerParameters
) : CoroutineWorker(context, workerParameters) {

    // Timer only. Startup, schedule changes and a delayed timer all use the same
    // catch-up path, so replacing this timer cannot drop an overdue occurrence.
    override suspend fun doWork(): Result {
        NotificationWorkScheduler.scheduleMedicationReminders(applicationContext)
        return Result.success()
    }
}
