package com.deepak.photovault.backup

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.deepak.photovault.core.backup.BackupRun
import com.deepak.photovault.core.backup.BackupSettings
import com.deepak.photovault.ui.shell.BackupPlatform
import com.deepak.photovault.ui.shell.BackupState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * One backup state for the whole app process, shared by the screens and the background worker, so progress
 * shows live on the Backup screen.
 */
class BackupGraph private constructor(context: Context) {
    private val app = context.applicationContext
    val settings: BackupSettingsStore = BackupSettingsStore(app)
    private val history = BackupHistoryStore(app)
    private val index = FileBackupIndex(app)
    private val drive = com.deepak.photovault.AndroidDrivePlatform(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val platform: BackupPlatform = object : BackupPlatform {
        override fun loadSettings(): BackupSettings = settings.load()

        override fun saveSettings(settings: BackupSettings) {
            val before = this@BackupGraph.settings.load()
            this@BackupGraph.settings.save(settings)
            scope.launch { runCatching { BackupScheduler.reschedule(app, settings) } }
            // Google Drive has its own schedule (Phase 10): moved only when its own time or conditions change (14 Nov),
            // so changing something else doesn't push back a Google backup that is waiting for Wi-Fi.
            val was = before.forGoogle()
            val now = settings.forGoogle()
            val moved = before.destination != settings.destination || was.schedule != now.schedule ||
                was.chargingOnly != now.chargingOnly || was.mobileData != now.mobileData
            runCatching {
                if (moved) com.deepak.photovault.google.GoogleBackup.schedule(app) else com.deepak.photovault.google.GoogleBackup.ensure(app)
            }
        }

        override fun loadHistory(): List<BackupRun> = history.load()

        // Nothing counts while this phone isn't in a family: there is no folder of theirs to count in (VER-001).
        override suspend fun backedUpKeys(): Set<String> = drive.rememberedUserId()?.let { index.keys(it) }.orEmpty()

        override fun backUpNow() = BackupScheduler.backUpNow(app, settings.load())

        override fun stop() = runner.stop()

        override fun restoreMissing() = BackupScheduler.restore(app)

        override fun restoreSelected(drivePaths: List<String>) {
            RestoreSelection.save(app, drivePaths)
            BackupScheduler.restore(app, selected = true)
        }

        override suspend fun forgetBackedUp(keys: Set<String>) = index.remove(keys)

        override suspend fun checkFreeUp(days: Int, onProgress: (Int, Int) -> Unit) = runner.freeUpCheck(days, onProgress)

        override fun onMobileData(): Boolean = runner.onMobileData()

        // Also false when notifications are switched off for the app in Android's settings (8 Nov).
        override fun notificationsAllowed(): Boolean = (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            androidx.core.app.NotificationManagerCompat.from(app).areNotificationsEnabled()

        override fun batteryRestricted(): Boolean =
            app.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(app.packageName) == false

        override fun now(): Long = System.currentTimeMillis()
    }

    val state: BackupState = BackupState(platform)
    val runner: BackupRunner = BackupRunner(app, state, settings, history, index)

    /** At app start: notification channels, and a scheduled backup waiting if the schedule is on. */
    fun start() {
        BackupNotifications.createChannels(app)
        scope.launch { runCatching { BackupScheduler.ensureScheduled(app, settings.load()) } }
        runCatching { FeedbackCheck.schedule(app) }
        runCatching { com.deepak.photovault.MemoriesNotice.schedule(app) }
        runCatching { com.deepak.photovault.living.LivingPrepWorker.schedule(app) }
        runCatching { com.deepak.photovault.duplicates.DuplicatePrepWorker.schedule(app) }
        runCatching { com.deepak.photovault.google.GoogleBackup.ensure(app) }
    }

    companion object {
        @Volatile private var instance: BackupGraph? = null

        fun get(context: Context): BackupGraph = instance ?: synchronized(this) {
            instance ?: BackupGraph(context).also { instance = it }
        }
    }
}
