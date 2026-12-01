package app.notex.vault

import android.app.Application
import android.content.Context
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import app.notex.vault.core.security.RecoveryGate
import app.notex.vault.data.backup.RestoreRecovery
import app.notex.vault.data.backup.RestoreRecoveryCoordinator
import app.notex.vault.data.reminder.ReminderNotificationHelper
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

/**
 * Application entry point wiring:
 * - Hilt dependency injection + HiltWorkerFactory for WorkManager jobs
 * - Notification channel creation on app start
 * - P3.1: restore crash recovery **before** any auto-unlock, then the gate decides everything
 * - Vault initialization is deferred until the user chooses how to start in MainActivity
 */
@HiltAndroidApp
class NotexApp : Application(), Configuration.Provider {

    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var notificationHelper: ReminderNotificationHelper
    @Inject lateinit var restoreRecovery: RestoreRecoveryCoordinator

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ): ListenableWorker? {
                    // WorkManager persists the class name of jobs scheduled before the rename.
                    val currentName = workerClassName.replaceFirst(
                        "app.personalspace.vault.data.sync.",
                        "app.notex.vault.data.sync."
                    )
                    return workerFactory.createWorker(appContext, currentName, workerParameters)
                }
            })
            .build()

    override fun onCreate() {
        super.onCreate()
        notificationHelper.ensureChannelCreated()

        // P3.1 (requirement 2): recovery is evaluated here, in Application.onCreate, because this
        // runs BEFORE MainActivity — which is precisely where the P3 block was measured to be
        // bypassed (b1_bypass_requiresubkeys.txt). Nothing below touches the vault until the gate
        // has been decided.
        val outcome = restoreRecovery.runStartupRecovery()

        when (outcome) {
            is RestoreRecovery.Outcome.Blocked -> {
                // Gate is already BLOCKED by the coordinator. Do not unlock, do not throw: the app
                // must reach a screen that explains the situation instead of crashing.
                RecoveryGate.markBlocked(
                    reason = outcome.reason,
                    preservedFiles = outcome.preservedFiles,
                    retryableDirName = outcome.preservedFiles.firstOrNull()
                )
            }

            is RestoreRecovery.Outcome.Recovered,
            is RestoreRecovery.Outcome.Retried,
            is RestoreRecovery.Outcome.CommittedCleanup,
            is RestoreRecovery.Outcome.Clean -> {
                // Recovery completed and was hash-verified (Recovered), or there was nothing to do.
                if (!RecoveryGate.isBlocked()) {
                    RecoveryGate.markRecovered()
                }
            }
        }
    }
}
