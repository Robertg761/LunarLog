package com.lunarlog.ui.settings

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lunarlog.data.AppLockMode
import com.lunarlog.data.DataManagementRepository
import com.lunarlog.data.Medication
import com.lunarlog.data.MedicationRepository
import com.lunarlog.data.UserPreferencesRepository
import com.lunarlog.workers.NotificationWorkScheduler
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import com.lunarlog.data.backup.BackupPayloadV2
import com.lunarlog.data.backup.BackupStreams
import java.io.IOException
import java.time.LocalDate
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val userPreferencesRepository: UserPreferencesRepository,
    private val dataManagementRepository: DataManagementRepository,
    private val medicationRepository: MedicationRepository,
    private val symptomRepository: com.lunarlog.data.SymptomRepository,
    @ApplicationContext private val context: Context
) : ViewModel() {

    val redactWidgets = userPreferencesRepository.redactWidgets.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    fun setRedactWidgets(value: Boolean) = launchSafely {
        userPreferencesRepository.setRedactWidgets(value)
        com.lunarlog.ui.widget.WidgetRefresher.updateAll(context)
    }

    val appLockMode = userPreferencesRepository.appLockMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppLockMode.NONE)

    val appLockTimeoutSeconds = userPreferencesRepository.appLockTimeoutSeconds
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)

    val isAppLockEnabled = appLockMode
        .map { it != AppLockMode.NONE }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val cycleNotificationEnabled = userPreferencesRepository.cycleNotificationEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val themeSeedColor = userPreferencesRepository.themeSeedColor
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val periodReminderEnabled = userPreferencesRepository.periodLogReminderEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val periodReminderTimeMinutes = userPreferencesRepository.periodLogReminderTimeMinutes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 20L * 60L)

    val medications = medicationRepository.getAllMedications()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * False until DataStore has answered for every preference the screen renders as a Switch.
     *
     * Each `stateIn` above hands out its default (app lock off, alerts off, 8:00 PM) until the first
     * real read lands, so composing the rows immediately draws them wrong and then animates each
     * Switch across. Combining the *repository* flows — which emit nothing until DataStore reads —
     * gives the screen a real signal to gate on instead of counting frames.
     */
    val isLoaded: StateFlow<Boolean> = combine(
        userPreferencesRepository.appLockMode,
        userPreferencesRepository.appLockTimeoutSeconds,
        userPreferencesRepository.cycleNotificationEnabled,
        userPreferencesRepository.themeSeedColor,
        userPreferencesRepository.periodLogReminderEnabled
    ) { _, _, _, _, _ -> true }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    // restoreFromJson can run for seconds on a large backup with nothing on screen to say so.
    private val _isRestoring = MutableStateFlow(false)
    val isRestoring: StateFlow<Boolean> = _isRestoring.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message = _message

    fun toggleAppLock(enabled: Boolean) {
        launchSafely {
            userPreferencesRepository.setAppLockMode(
                if (enabled) AppLockMode.BIOMETRIC_REQUIRED else AppLockMode.NONE
            )
        }
    }

    fun setAppLockTimeoutSeconds(seconds: Long) {
        launchSafely {
            userPreferencesRepository.setAppLockTimeoutSeconds(seconds)
        }
    }

    fun setThemeSeedColor(color: Long) {
        launchSafely {
            userPreferencesRepository.setThemeSeedColor(color)
        }
    }

    fun setPeriodReminderEnabled(enabled: Boolean) {
        launchSafely {
            userPreferencesRepository.setPeriodLogReminderEnabled(enabled)
            if (enabled) {
                val minutes = try {
                    userPreferencesRepository.getPeriodLogReminderTimeMinutesSync()
                } catch (_: Exception) {
                    20L * 60L
                }
                NotificationWorkScheduler.schedulePeriodLogReminders(context, minutes)
            } else {
                NotificationWorkScheduler.cancelPeriodLogReminders(context)
            }
        }
    }

    fun setCycleNotificationEnabled(enabled: Boolean) {
        launchSafely {
            userPreferencesRepository.setCycleNotificationEnabled(enabled)
            if (enabled) {
                NotificationWorkScheduler.scheduleCycleNotifications(context)
            } else {
                NotificationWorkScheduler.cancelCycleNotifications(context)
            }
        }
    }

    fun setPeriodReminderTimeMinutes(minutes: Long) {
        launchSafely {
            userPreferencesRepository.setPeriodLogReminderTimeMinutes(minutes)
            val enabled = try {
                userPreferencesRepository.getPeriodLogReminderEnabledSync()
            } catch (_: Exception) {
                false
            }
            if (enabled) {
                // Reschedule immediately so changes take effect without requiring app restart.
                NotificationWorkScheduler.schedulePeriodLogReminders(context, minutes)
            }
        }
    }

    val managedSymptoms = symptomRepository.getManagedSymptoms()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    private val _medicationSaving = MutableStateFlow(false)
    val medicationSaving = _medicationSaving.asStateFlow()
    private val _medicationSaved = MutableStateFlow(false)
    val medicationSaved = _medicationSaved.asStateFlow()
    private val _medicationError = MutableStateFlow<String?>(null)
    val medicationError = _medicationError.asStateFlow()
    fun resetMedicationSave() { _medicationSaved.value = false; _medicationError.value = null }

    fun saveMedication(medication: Medication) {
        if (_medicationSaving.value) return
        _medicationSaving.value = true
        _medicationError.value = null
        viewModelScope.launch {
            try {
                medicationRepository.addMedication(medication)
                NotificationWorkScheduler.scheduleMedicationReminders(context)
                _medicationSaved.value = true
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (error: Exception) { _medicationError.value = error.message ?: "Unable to save medication" }
            finally { _medicationSaving.value = false }
        }
    }

    fun setMedicationArchived(medication: Medication, archived: Boolean) = launchSafely {
        medicationRepository.setArchived(medication.id, archived)
        NotificationWorkScheduler.scheduleMedicationReminders(context)
        _message.value = if (archived) "Medication archived. Dose history kept." else "Medication resumed."
    }

    fun deleteMedication(id: Int) = launchSafely {
        medicationRepository.deleteMedication(id)
        NotificationWorkScheduler.scheduleMedicationReminders(context)
        _message.value = "Medication deleted."
    }

    fun renameSymptom(id: Long, label: String) = launchSafely { symptomRepository.renameCustom(id, label) }
    fun archiveSymptom(id: Long, archived: Boolean) = launchSafely { symptomRepository.archiveCustom(id, archived) }

    private fun launchSafely(block: suspend () -> Unit) = viewModelScope.launch {
        try { block() }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (error: Exception) { _message.value = error.message ?: "Unable to save. Please try again." }
    }

    private val journal = RestoreJournal(context.noBackupFilesDir)
    private val recoveryFile get() = journal.recovery
    val hasRecoveryBackup = MutableStateFlow(recoveryFile.exists())
    internal val unfinished = MutableStateFlow(journal.read()?.step)
    val restorePreview = MutableStateFlow<String?>(null)
    private var pendingRestore: BackupPayloadV2? = null
    private var rollingBack = false

    private fun backupOperation(action: suspend () -> String) {
        if (_isRestoring.value) return
        _isRestoring.value = true
        viewModelScope.launch {
            try {
                _message.value = action()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _message.value = error.localizedMessage ?: "Could not complete the operation."
            } finally {
                unfinished.value = journal.read()?.step
                hasRecoveryBackup.value = recoveryFile.exists()
                _isRestoring.value = false
            }
        }
    }

    fun exportData(uri: Uri) = backupOperation {
        withContext(Dispatchers.IO) {
            val payload = dataManagementRepository.snapshot()
            val bytes = BackupStreams.measure(payload)
            require(bytes <= BackupStreams.MAX_BYTES) { "Export exceeds the 32 MiB portable backup limit." }
            val output = context.contentResolver.openOutputStream(uri, "wt")
                ?: throw IOException("The selected destination could not be opened")
            output.use { BackupStreams.write(payload, it) }
            when {
                bytes >= BackupStreams.MAX_BYTES * 9 / 10 -> "Backup saved. Approaching the 32 MiB limit."
                BackupStreams.recordCount(payload) >= BackupStreams.MAX_RECORDS * 9 / 10 ->
                    "Backup saved. Approaching the 250,000 record limit."
                else -> "Backup saved successfully."
            }
        }
    }

    fun cancelRestore() {
        pendingRestore = null
        restorePreview.value = null
        rollingBack = false
    }

    fun importData(uri: Uri) {
        if (unfinished.value != null) return
        preview(false) {
            val file = java.io.File(context.noBackupFilesDir, "import-preview.tmp")
            try {
                val input = context.contentResolver.openInputStream(uri)
                    ?: throw IOException("The selected backup could not be opened")
                input.use { BackupStreams.stage(it, file) }
                dataManagementRepository.readImport(file)
            } finally {
                file.delete()
            }
        }
    }

    fun previewRecovery() = preview(true) { BackupStreams.read(recoveryFile) }

    private fun preview(recovery: Boolean, load: suspend () -> BackupPayloadV2) {
        if (_isRestoring.value) return
        _isRestoring.value = true
        cancelRestore()
        viewModelScope.launch {
            try {
                val (payload, summary) = withContext(Dispatchers.IO) {
                    val data = load()
                    data to dataManagementRepository.describeBackup(data)
                }
                pendingRestore = payload
                rollingBack = recovery
                restorePreview.value = summary + if (recovery)
                    "\nThis rolls back to the private copy. Changes since the restore will be lost."
                else "\nYour current records will replace the private recovery copy."
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _message.value = "Cannot restore: ${error.localizedMessage}"
            } finally {
                _isRestoring.value = false
            }
        }
    }

    fun confirmRestore() {
        if (_isRestoring.value) return
        val payload = pendingRestore ?: return
        val recovery = rollingBack
        cancelRestore()
        backupOperation {
            withContext(Dispatchers.IO) {
                if (!recovery) journal.preserve(dataManagementRepository.snapshot(privateRecovery = true))
                journal.mark(RestoreJournal.Pending(RestoreJournal.Step.RECORDS))
                dataManagementRepository.replaceRecords(payload, privateRecovery = recovery)
                val next = RestoreJournal.Pending(RestoreJournal.Step.SETTINGS, payload.data.preferences)
                journal.mark(next)
                finishRestore(next)
            }
        }
    }

    fun retryRestore() = backupOperation {
        withContext(Dispatchers.IO) { finishRestore(requireNotNull(journal.read())) }
    }

    private suspend fun finishRestore(pending: RestoreJournal.Pending): String {
        check(pending.step != RestoreJournal.Step.RECORDS) { "Review your records before continuing" }
        if (pending.step == RestoreJournal.Step.SETTINGS) {
            pending.settings?.let { userPreferencesRepository.restoreBackupPreferences(it) }
            journal.mark(RestoreJournal.Pending(RestoreJournal.Step.REMINDERS))
        }
        NotificationWorkScheduler.cancelMedicationReminders(context)
        restoreNotificationSchedules()
        journal.finish()
        return "Records restored. Reminder schedules requested."
    }

    fun acceptCurrentRecords() = backupOperation {
        withContext(Dispatchers.IO) {
            journal.finish()
            "Kept current data. The private copy remains available until the next restore or reset."
        }
    }

    fun exportRecovery(uri: Uri) = backupOperation {
        withContext(Dispatchers.IO) {
            dataManagementRepository.readImport(recoveryFile)
            val output = context.contentResolver.openOutputStream(uri, "wt") ?: error("Destination cannot be opened")
            output.use { recoveryFile.inputStream().use { input -> input.copyTo(it) } }
            "Recovery backup saved."
        }
    }

    fun nukeData() {
        if (_isRestoring.value) return
        _isRestoring.value = true
        viewModelScope.launch {
            try {
                dataManagementRepository.nukeData()
                withContext(Dispatchers.IO) {
                    journal.reset()
                    java.io.File(context.noBackupFilesDir, "import-preview.tmp").delete()
                }
                unfinished.value = null
                cancelRestore()
                hasRecoveryBackup.value = false
                userPreferencesRepository.clearAll()
                NotificationWorkScheduler.cancelMedicationReminders(context)
                NotificationWorkScheduler.cancelCycleNotifications(context)
                NotificationWorkScheduler.cancelPeriodLogReminders(context)
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager).cancelAll()
                _message.value = "All data cleared."
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) {
                _message.value = "Failed to clear data: ${e.localizedMessage}"
            } finally { _isRestoring.value = false }
        }
    }

    fun onMessageShown() {
        _message.value = null
    }

    private suspend fun restoreNotificationSchedules() {
        if (userPreferencesRepository.getCycleNotificationEnabledSync()) {
            NotificationWorkScheduler.scheduleCycleNotifications(context)
        } else {
            NotificationWorkScheduler.cancelCycleNotifications(context)
        }

        if (userPreferencesRepository.getPeriodLogReminderEnabledSync()) {
            NotificationWorkScheduler.schedulePeriodLogReminders(
                context,
                userPreferencesRepository.getPeriodLogReminderTimeMinutesSync()
            )
        } else {
            NotificationWorkScheduler.cancelPeriodLogReminders(context)
        }
        NotificationWorkScheduler.scheduleMedicationReminders(context)
    }
}
