package com.lunarlog

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.lunarlog.ui.navigation.LunarLogNavGraph
import com.lunarlog.ui.theme.LunarLogTheme
import dagger.hilt.android.AndroidEntryPoint
import com.lunarlog.workers.NotificationWorkScheduler
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.unit.dp

import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarDuration
import androidx.compose.runtime.remember
import com.lunarlog.update.ApkUpdateManager
import com.lunarlog.ui.update.UpdateBottomSheet
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    private val viewModel: MainViewModel by viewModels()
    private val apkUpdateManager = ApkUpdateManager()
    private val pendingDeepLink = MutableStateFlow<String?>(null)

    /**
     * Set when [authenticateUser] cannot start a prompt. Surfaced through the shared
     * [SnackbarHostState] rather than a Toast so the lock screen offers a way out.
     */
    private val authUnavailableMessage = MutableStateFlow<String?>(null)

    val hidePreviews: Boolean
        get() = getSharedPreferences("display_privacy", MODE_PRIVATE).getBoolean("hide_previews", false)

    fun setPreviewProtection(enabled: Boolean) {
        getSharedPreferences("display_privacy", MODE_PRIVATE).edit().putBoolean("hide_previews", enabled).apply()
        applyPreviewProtection(enabled)
    }

    private fun applyPreviewProtection(enabled: Boolean) {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            setRecentsScreenshotEnabled(!enabled)
        } else {
            val flag = android.view.WindowManager.LayoutParams.FLAG_SECURE
            if (enabled) window.addFlags(flag) else window.clearFlags(flag)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        applyPreviewProtection(hidePreviews)
        pendingDeepLink.value = if (savedInstanceState?.containsKey(PENDING_LINK_STATE) == true) {
            savedInstanceState.getString(PENDING_LINK_STATE)
        } else intent.lunarLogDeepLinkOrNull()

        if (BuildConfig.ENABLE_GITHUB_UPDATES) {
            // Silent update check for sideloaded GitHub builds.
            viewModel.checkForUpdates()
        }

        // Keep splash screen until data is loaded
        splashScreen.setKeepOnScreenCondition {
            viewModel.uiState.value.isLoading || !viewModel.isLockStateReady.value
        }

        scheduleNotificationWorker()

        setContent {
            val uiState by viewModel.uiState.collectAsState()
            val isLocked by viewModel.isLocked.collectAsState()
            val isLockStateReady by viewModel.isLockStateReady.collectAsState()
            val deepLink by pendingDeepLink.collectAsState()
            val authError by authUnavailableMessage.collectAsState()
            val snackbarHostState = remember { SnackbarHostState() }
            val scope = rememberCoroutineScope()
            val updateSheetInfo = remember { androidx.compose.runtime.mutableStateOf<com.lunarlog.update.UpdateInfo?>(null) }
            val promptedDownloaded = remember { androidx.compose.runtime.mutableStateOf(false) }

            // Handle Install Trigger (opens the guided in-app updater UI).
            LaunchedEffect(Unit) {
                viewModel.installUpdateTrigger.collect { info ->
                    updateSheetInfo.value = info
                }
            }

            // If an update was downloaded previously, offer install without surprise navigation.
            LaunchedEffect(Unit) {
                if (!BuildConfig.ENABLE_GITHUB_UPDATES) return@LaunchedEffect
                if (promptedDownloaded.value) return@LaunchedEffect
                if (!apkUpdateManager.hasPendingDownloadedUpdate(this@MainActivity, BuildConfig.VERSION_NAME)) {
                    return@LaunchedEffect
                }
                promptedDownloaded.value = true

                val needsPerm = apkUpdateManager.needsUnknownSourcesPermission(this@MainActivity)
                val result = snackbarHostState.showSnackbar(
                    message = if (needsPerm) "Update downloaded. Enable installs to finish." else "Update downloaded. Ready to install.",
                    actionLabel = if (needsPerm) "Enable" else "Install",
                    duration = SnackbarDuration.Long
                )
                if (result == SnackbarResult.ActionPerformed) {
                    if (needsPerm) {
                        startActivity(apkUpdateManager.buildUnknownSourcesSettingsIntent(this@MainActivity))
                    } else {
                        apkUpdateManager.buildInstallIntentFromDownloadedApk(this@MainActivity)
                            ?.let { startActivity(it) }
                    }
                }
            }

            LaunchedEffect(Unit) {
                viewModel.updateMessage.collect { message ->
                    if (message != null) { snackbarHostState.showSnackbar(message); viewModel.updateMessage.value = null }
                }
            }
            // Show Snackbar on Update
            LaunchedEffect(uiState.isUpdateAvailable) {
                if (!BuildConfig.ENABLE_GITHUB_UPDATES) return@LaunchedEffect
                if (uiState.isUpdateAvailable) {
                    val result = snackbarHostState.showSnackbar(
                        message = "New update available",
                        actionLabel = "Install",
                        duration = SnackbarDuration.Long
                    )
                    if (result == SnackbarResult.ActionPerformed) {
                        viewModel.triggerInstallUpdate()
                    }
                }
            }

            // App lock with no usable authenticator used to be an unrecoverable dead end behind a
            // Toast. The snackbar hands the user a route to device security settings.
            LaunchedEffect(authError) {
                val message = authError ?: return@LaunchedEffect
                val result = snackbarHostState.showSnackbar(
                    message = message,
                    actionLabel = "Settings",
                    duration = SnackbarDuration.Long
                )
                authUnavailableMessage.value = null
                if (result == SnackbarResult.ActionPerformed) {
                    runCatching { startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
                }
            }

            val unlockedState = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            LaunchedEffect(uiState.startDestination) {
                if (uiState.startDestination == "onboarding") unlockedState.removeState("unlocked")
            }
            LunarLogTheme(
                seedColor = uiState.themeSeedColor
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    if (!uiState.isLoading && isLockStateReady) {
                        val showLockScreen = uiState.isAppLockEnabled && isLocked
                        Crossfade(
                            targetState = showLockScreen,
                            modifier = Modifier.fillMaxSize(),
                            // Fades on unlock; snaps on lock. A crossfade composes and draws BOTH
                            // branches at once, and the re-lock decision is made in onResume() —
                            // after the window is already showing content — so fading into the lock
                            // screen would leave the user's cycle data legible underneath it for
                            // the length of the animation. This is about what is on the display, not
                            // the separate recent-app preview setting. Locking is
                            // the direction where the guarantee matters, so it is instant.
                            animationSpec = if (showLockScreen) snap() else tween(280),
                            label = "lockState"
                        ) { locked ->
                            if (locked) {
                                Box(modifier = Modifier.fillMaxSize()) {
                                    LockScreenContent(
                                        onUnlock = { authenticateUser() }
                                    )
                                    // The nav graph's Scaffold is not composed while locked, so the
                                    // lock screen hosts the shared snackbar itself — inset-aware
                                    // rather than offset by a hardcoded guess.
                                    SnackbarHost(
                                        hostState = snackbarHostState,
                                        modifier = Modifier
                                            .align(Alignment.BottomCenter)
                                            .windowInsetsPadding(WindowInsets.safeDrawing)
                                    )
                                }
                                // Auto-trigger auth on first show
                                LaunchedEffect(Unit) {
                                    authenticateUser()
                                }
                            } else {
                                unlockedState.SaveableStateProvider(if (uiState.startDestination == "onboarding") "onboarding" else "unlocked") {
                                LunarLogNavGraph(
                                    startDestination = uiState.startDestination,
                                    isUpdateAvailable = uiState.isUpdateAvailable,
                                    onCheckUpdates = { viewModel.checkForUpdates(manual = true) },
                                    pendingDeepLink = deepLink,
                                    onDeepLinkHandled = { handled ->
                                        pendingDeepLink.value = null
                                        if (!handled) {
                                            scope.launch {
                                                snackbarHostState.showSnackbar(
                                                    message = "Unable to open that LunarLog link.",
                                                    duration = SnackbarDuration.Long
                                                )
                                            }
                                        }
                                    },
                                    onInstallUpdate = {
                                        if (BuildConfig.ENABLE_GITHUB_UPDATES) {
                                            viewModel.triggerInstallUpdate()
                                        }
                                    },
                                    // The graph's Scaffold positions the snackbar above the bottom
                                    // nav bar and the system inset automatically.
                                    snackbarHostState = snackbarHostState
                                )
                                }
                            }
                        }
                    } else {
                         // Fallback, though splash screen should cover this
                         Box(Modifier.fillMaxSize())
                    }

                    val info = updateSheetInfo.value
                    if (BuildConfig.ENABLE_GITHUB_UPDATES && info != null) {
                        UpdateBottomSheet(
                            info = info,
                            apkUpdateManager = apkUpdateManager,
                            onDismiss = { updateSheetInfo.value = null }
                        )
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // Save null as well: a consumed launch link must not be replayed on recreation.
        // A link still waiting behind App Lock/onboarding must remain pending.
        outState.putString(PENDING_LINK_STATE, pendingDeepLink.value)
        super.onSaveInstanceState(outState)
    }

    private companion object {
        const val PENDING_LINK_STATE = "pending_notification_link"
    }

    override fun onResume() {
        super.onResume()
        viewModel.onAppResumed()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingDeepLink.value = intent.lunarLogDeepLinkOrNull()
    }

    override fun onPause() {
        viewModel.onAppBackgrounded()
        super.onPause()
    }

    private fun authenticateUser() {
        val biometricManager = BiometricManager.from(this)
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL
        if (biometricManager.canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS) {
            val executor = ContextCompat.getMainExecutor(this)
            val biometricPrompt = BiometricPrompt(this, executor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        super.onAuthenticationSucceeded(result)
                        viewModel.unlock()
                    }
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        super.onAuthenticationError(errorCode, errString)
                         // Allow retry via button if cancelled or error
                    }
                })

            val promptInfo = BiometricPrompt.PromptInfo.Builder()
                .setTitle("Unlock LunarLog")
                .setSubtitle("Confirm your identity to access your health data")
                .setAllowedAuthenticators(authenticators)
                .build()

            biometricPrompt.authenticate(promptInfo)
        } else {
            authUnavailableMessage.value =
                "App Lock is enabled, but no device authentication is available."
        }
    }

    private fun scheduleNotificationWorker() {
        NotificationWorkScheduler.enqueueCycleNotificationReschedule(applicationContext)
        NotificationWorkScheduler.enqueuePeriodLogReminderReschedule(applicationContext)
    }
}

private fun Intent.lunarLogDeepLinkOrNull(): String? =
    dataString?.takeIf {
        action == Intent.ACTION_VIEW && data?.scheme.equals("lunarlog", ignoreCase = true)
    }

@androidx.compose.runtime.Composable
fun LockScreenContent(onUnlock: () -> Unit) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
             Icon(
                 imageVector = Icons.Filled.Lock,
                 contentDescription = "Locked",
                 modifier = Modifier.size(64.dp),
                 tint = MaterialTheme.colorScheme.primary
             )
             Spacer(modifier = Modifier.height(16.dp))
             Text("LunarLog is Locked", style = MaterialTheme.typography.headlineMedium)
             Spacer(modifier = Modifier.height(32.dp))
             Button(onClick = onUnlock) {
                 Text("Unlock")
             }
        }
    }
}
