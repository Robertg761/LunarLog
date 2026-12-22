package com.lunarlog.ui.settings

import android.util.AtomicFile
import com.google.gson.Gson
import com.lunarlog.data.backup.BackupPayloadV2
import com.lunarlog.data.backup.BackupPreferencesDto
import com.lunarlog.data.backup.BackupStreams
import java.io.File

/** A crash on either side of the Room commit leaves the recovery copy protected.
 * Only idempotent post-commit steps are eligible for automatic replay on user retry. */
internal class RestoreJournal(directory: File) {
    private val marker = AtomicFile(File(directory, "restore-stage.json"))
    val recovery = File(directory, "pre-restore.json")
    private val gson = Gson()

    enum class Step { RECORDS, SETTINGS, REMINDERS }
    data class Pending(val step: Step, val settings: BackupPreferencesDto? = null)

    fun read(): Pending? {
        if (!marker.baseFile.exists()) return null
        return try {
            requireNotNull(gson.fromJson(marker.readFully().decodeToString(), Pending::class.java))
        } catch (_: Exception) {
            Pending(Step.RECORDS)
        }
    }

    fun mark(pending: Pending) {
        val bytes = gson.toJson(pending).toByteArray()
        atomicWrite(marker) { it.write(bytes) }
        check(marker.readFully().contentEquals(bytes)) { "Cannot persist restore status" }
    }

    fun preserve(payload: BackupPayloadV2) {
        check(read() == null) { "Resolve the previous restore first" }
        val file = AtomicFile(recovery)
        atomicWrite(file) { BackupStreams.write(payload, it) }
        check(BackupStreams.read(recovery) == payload) { "Cannot verify recovery backup" }
    }

    fun finish() {
        marker.delete()
        check(!marker.baseFile.exists()) { "Cannot clear restore status" }
    }

    fun reset() {
        AtomicFile(recovery).delete()
        finish()
    }

    private fun atomicWrite(file: AtomicFile, block: (java.io.OutputStream) -> Unit) {
        val stream = file.startWrite()
        try {
            block(stream)
            stream.fd.sync()
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }
}
