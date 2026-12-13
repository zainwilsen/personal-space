package app.personalspace.vault.presentation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import app.personalspace.vault.R
import kotlinx.coroutines.delay
import android.graphics.Color
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.hilt.navigation.compose.hiltViewModel
import app.personalspace.vault.core.designsystem.PersonalSpaceTheme
import app.personalspace.vault.core.security.RecoveryGate
import app.personalspace.vault.core.security.VaultSessionManager
import app.personalspace.vault.core.setup.InitialSetupManager
import app.personalspace.vault.core.setup.InitialSetupState
import app.personalspace.vault.data.backup.RestoreRecoveryCoordinator
import app.personalspace.vault.data.local.preferences.UserPreferencesDataSource
import app.personalspace.vault.domain.model.UserSettings
import app.personalspace.vault.domain.repository.PersonalSpaceRepository
import app.personalspace.vault.presentation.navigation.PersonalSpaceNavHost
import app.personalspace.vault.presentation.recovery.RecoveryBlockedScreen
import app.personalspace.vault.presentation.settings.RestoreBackupScreen
import app.personalspace.vault.presentation.settings.SettingsViewModel
import app.personalspace.vault.presentation.setup.InitialSetupScreen
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Single-Activity Jetpack Compose entry point.
 *
 * A fresh install first asks whether to create a new space or restore an existing one.
 * Existing installations with a local vault continue directly to the Dashboard.
 */
@AndroidEntryPoint
class MainActivity : FragmentActivity() {

    @Inject lateinit var sessionManager: VaultSessionManager
    @Inject lateinit var preferences: UserPreferencesDataSource
    @Inject lateinit var repository: PersonalSpaceRepository
    @Inject lateinit var restoreRecovery: RestoreRecoveryCoordinator
    @Inject lateinit var initialSetupManager: InitialSetupManager

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(
                scrim = Color.TRANSPARENT,
                darkScrim = Color.TRANSPARENT
            ),
            navigationBarStyle = SystemBarStyle.light(
                scrim = Color.TRANSPARENT,
                darkScrim = Color.TRANSPARENT
            )
        )
        super.onCreate(savedInstanceState)
        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)

        // Startup recovery has already run in PersonalSpaceApp, before this Activity was created.
        val gateState = RecoveryGate.state()
        val initialState = initialSetupManager.getLaunchState()

        // Do not provision a vault on a fresh install before the user chooses New or Existing.
        // A pending restore is resumed after process death by opening its temporary destination vault.
        val sessionReadyAtLaunch = if (
            !gateState.blocksAccess && initialState != InitialSetupState.CHOOSE
        ) {
            sessionManager.tryEnsureAutoUnlocked()
        } else {
            false
        }

        // Returning users keep the existing direct-to-dashboard startup behavior.
        if (sessionReadyAtLaunch && initialState == InitialSetupState.COMPLETE) {
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching { repository.preloadStartupData() }
            }
        }

        setContent {
            val settings by preferences.settingsFlow.collectAsStateWithLifecycle(
                initialValue = UserSettings()
            )

            var setupState by remember { mutableStateOf(initialState) }
            var sessionReady by remember { mutableStateOf(sessionReadyAtLaunch) }
            var preparing by remember { mutableStateOf(false) }
            var setupError by remember {
                mutableStateOf(
                    if (
                        !gateState.blocksAccess &&
                        initialState != InitialSetupState.CHOOSE &&
                        !sessionReadyAtLaunch
                    ) {
                        "Existing local data was found, but its vault could not be opened. No data has been reset."
                    } else {
                        null
                    }
                )
            }

            BackHandler(
                enabled = !gateState.blocksAccess && setupState == InitialSetupState.RESTORE_PENDING
            ) {
                initialSetupManager.markChoiceRequired()
                setupState = InitialSetupState.CHOOSE
                setupError = null
            }

            PersonalSpaceTheme(preferReducedMotion = settings.reducedMotion) {
                var showSplash by remember { mutableStateOf(savedInstanceState == null && !gateState.blocksAccess && !settings.reducedMotion) }
                val zoom = remember { Animatable(0.15f) }
                val fade = remember { Animatable(1f) }
                LaunchedEffect(showSplash, settings.reducedMotion) {
                    if (settings.reducedMotion) {
                        showSplash = false
                    } else if (showSplash) {
                        zoom.animateTo(1f, tween(500, easing = CubicBezierEasing(0.16f, 1f, 0.3f, 1f)))
                        delay(100)
                        fade.animateTo(0f, tween(200))
                        showSplash = false
                    }
                }
                Box(Modifier.fillMaxSize()) {
                when {
                    gateState.blocksAccess -> {
                        // An unresolved restore rollback is still a hard gate. The setup page must
                        // never bypass or hide the recovery screen.
                        RecoveryBlockedScreen(
                            coordinator = restoreRecovery,
                            state = gateState,
                            onRecovered = { recreate() }
                        )
                    }

                    setupState == InitialSetupState.CHOOSE -> {
                        InitialSetupScreen(
                            isBusy = preparing,
                            errorMessage = setupError,
                            actionsEnabled = true,
                            onCreateNewSpace = {
                                if (!preparing) {
                                    preparing = true
                                    setupError = null
                                    lifecycleScope.launch {
                                        val result = withContext(Dispatchers.IO) {
                                            runCatching {
                                                check(!initialSetupManager.hasDatabaseWithoutKey()) {
                                                    "An encrypted local database exists but its key is missing. Personal Space will not overwrite it."
                                                }
                                                sessionManager.ensureAutoUnlocked()
                                                repository.preloadStartupData()
                                            }
                                        }
                                        if (result.isSuccess) {
                                            sessionReady = true
                                            initialSetupManager.markCompleted()
                                            setupState = InitialSetupState.COMPLETE
                                        } else {
                                            setupError = result.exceptionOrNull()?.message
                                                ?: "A new space could not be created."
                                        }
                                        preparing = false
                                    }
                                }
                            },
                            onRestoreExistingSpace = {
                                if (!preparing) {
                                    preparing = true
                                    setupError = null
                                    // Persist this before creating the temporary local destination.
                                    // If Android kills the process, the app resumes at Restore.
                                    initialSetupManager.markRestorePending()
                                    lifecycleScope.launch {
                                        val result = withContext(Dispatchers.IO) {
                                            runCatching {
                                                check(!initialSetupManager.hasDatabaseWithoutKey()) {
                                                    "An encrypted local database exists but its key is missing. It cannot safely be replaced."
                                                }
                                                sessionManager.ensureAutoUnlocked()
                                            }
                                        }
                                        if (result.isSuccess) {
                                            sessionReady = true
                                            setupState = InitialSetupState.RESTORE_PENDING
                                        } else {
                                            initialSetupManager.markChoiceRequired()
                                            setupError = result.exceptionOrNull()?.message
                                                ?: "Restore setup could not be prepared."
                                        }
                                        preparing = false
                                    }
                                }
                            }
                        )
                    }

                    setupState == InitialSetupState.RESTORE_PENDING && sessionReady -> {
                        RestoreBackupScreen(
                            viewModel = hiltViewModel<SettingsViewModel>(),
                            onBack = {
                                initialSetupManager.markChoiceRequired()
                                setupState = InitialSetupState.CHOOSE
                                setupError = null
                            },
                            onRestored = {
                                initialSetupManager.markCompleted()
                                setupState = InitialSetupState.COMPLETE
                                setupError = null
                            }
                        )
                    }

                    setupState == InitialSetupState.COMPLETE && sessionReady -> {
                        PersonalSpaceNavHost(
                            sessionManager = sessionManager,
                            repository = repository
                        )
                    }

                    else -> {
                        // A missing or unreadable local key must not silently create a replacement
                        // vault over an existing encrypted database.
                        InitialSetupScreen(
                            isBusy = false,
                            errorMessage = setupError
                                ?: "The existing local space could not be opened. Its files have been left untouched.",
                            actionsEnabled = false,
                            onCreateNewSpace = {},
                            onRestoreExistingSpace = {}
                        )
                    }
                }
                if (showSplash) {
                    Box(Modifier.fillMaxSize().graphicsLayer { alpha = fade.value }
                        .background(androidx.compose.ui.graphics.Color(0xFFFDF6EC))
                        .pointerInput(Unit) { awaitPointerEventScope { while (true) { awaitPointerEvent().changes.forEach { it.consume() } } } }, contentAlignment = Alignment.Center) {
                        Image(painterResource(R.drawable.notex_paper_stack), "Notex",
                            Modifier.size(155.dp).graphicsLayer {
                                scaleX = zoom.value
                                scaleY = zoom.value
                                alpha = ((zoom.value - 0.15f) / 0.85f).coerceIn(0f, 1f)
                            })
                    }
                }
                }
            }
        }
    }
}
