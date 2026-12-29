package com.autonomousone.messages

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.provider.Telephony
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.sync.PhoneLink
import com.autonomousone.messages.companion.sync.PhoneLinkCoordinator
import com.autonomousone.messages.event.SmsEventBus
import com.autonomousone.messages.navigation.AppLaunchIntent
import com.autonomousone.messages.navigation.AppLaunchTarget
import com.autonomousone.messages.navigation.AppNavigation
import com.autonomousone.messages.onboarding.DeviceSms
import com.autonomousone.messages.onboarding.OnboardingPolicy
import com.autonomousone.messages.onboarding.OnboardingPreferences
import com.autonomousone.messages.onboarding.OnboardingState
import com.autonomousone.messages.onboarding.OnboardingStep
import com.autonomousone.messages.repository.ContactRepository
import com.autonomousone.messages.ui.screens.LockScreen
import com.autonomousone.messages.ui.screens.OnboardingScreen
import com.autonomousone.messages.ui.theme.MessagesTheme
import com.autonomousone.messages.ui.theme.ThemeController
import com.autonomousone.messages.utils.AppLockPreferences
import com.autonomousone.messages.utils.AppLockState
import com.autonomousone.messages.utils.IncomingShareParser
import com.autonomousone.messages.utils.NotificationHelper
import com.autonomousone.messages.utils.isBiometricAvailable
import com.autonomousone.messages.utils.showBiometricPrompt

class MainActivity : AppCompatActivity() {
    private val isDefaultAppState = mutableStateOf(false)
    private val hasSmsPermissionsState = mutableStateOf(false)
    private val hasContactsPermissionState = mutableStateOf(false)
    private val hasNotificationsPermissionState = mutableStateOf(false)
    private val disclosureAcceptedState = mutableStateOf(false)
    private val optionalStepCompletedState = mutableStateOf(false)
    private val smsCapable by lazy { DeviceSms.isCapable(this) }
    private lateinit var onboardingPreferences: OnboardingPreferences
    private lateinit var appLockPreferences: AppLockPreferences

    /**
     * Pending external share/send payload, observed by the nav layer.
     * Null once consumed. Cold start: parsed in onCreate; warm: onNewIntent.
     */
    private val pendingShareState = mutableStateOf<SharePayload?>(null)

    /**
     * v2.6.9: pending notification deep-link target. The old code set
     * extra_thread_id on the tap intent but parsed nothing, so tapping a
     * notification only opened the app. Now AppLaunchIntent.parse handles it
     * and AppNavigation consumes the target once Home is actually mounted
     * (never on top of splash), surviving the app-lock gate.
     */
    private val pendingNavigationState = mutableStateOf<AppLaunchTarget?>(null)

    /** Immutable result of parsing a share/send intent. */
    data class SharePayload(val phone: String, val text: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        // Defensive guard: AppCompatActivity requires an AppCompat theme.
        // If a future manifest/theme edit reintroduces the mismatch, fail
        // gracefully (fall back to the platform activity behavior) instead of
        // crashing at launch. The real fix is Theme.AppCompat in themes.xml.
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        NotificationHelper.createNotificationChannel(this)
        onboardingPreferences = OnboardingPreferences(this)
        appLockPreferences = AppLockPreferences(this)
        ThemeController.init(this)
        refreshSystemState()

        // Cold-start share/send: parse the launching intent before first frame.
        if (savedInstanceState == null) {
            handleInboundIntent(intent)
        }

        // App lock gate: lock whenever we come back from the background while
        // enabled. Onboarding still wins (nothing to protect yet).
        if (appLockPreferences.isEnabled && isBiometricAvailable(this)) {
            AppLockState.locked = true
        } else {
            AppLockState.locked = false
        }

        setContent {
            MessagesTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    val isDefaultApp by isDefaultAppState
                    val hasSmsPermissions by hasSmsPermissionsState
                    val hasContactsPermission by hasContactsPermissionState
                    val hasNotificationsPermission by hasNotificationsPermissionState
                    val disclosureAccepted by disclosureAcceptedState
                    val optionalStepCompleted by optionalStepCompletedState
                    val isLocked = AppLockState.locked

                    val defaultAppLauncher = rememberLauncherForActivityResult(
                        ActivityResultContracts.StartActivityForResult()
                    ) { refreshSystemState() }
                    val smsPermissionLauncher = rememberLauncherForActivityResult(
                        ActivityResultContracts.RequestMultiplePermissions()
                    ) { refreshSystemState() }
                    val contactsPermissionLauncher = rememberLauncherForActivityResult(
                        ActivityResultContracts.RequestPermission()
                    ) {
                        ContactRepository.clearCache()
                        refreshSystemState()
                    }
                    val notificationsPermissionLauncher = rememberLauncherForActivityResult(
                        ActivityResultContracts.RequestPermission()
                    ) { refreshSystemState() }

                    val step = OnboardingPolicy.resolveStep(
                        disclosureAccepted,
                        isDefaultApp,
                        hasSmsPermissions,
                        optionalStepCompleted,
                        smsCapable,
                    )

                    if (isLocked) {
                        LockScreen(
                            onUnlock = { AppLockState.locked = false },
                            onDisableLock = {
                                requestUnlock(
                                    onUnlocked = {
                                        appLockPreferences.isEnabled = false
                                        AppLockState.locked = false
                                    }
                                )
                            }
                        )
                    } else if (step != OnboardingStep.COMPLETE) {
                        OnboardingScreen(
                            state = OnboardingState(
                                step = step,
                                smsPermissionPermanentlyDenied = onboardingPreferences.smsPermissionRequested &&
                                    SMS_PERMISSIONS.any { !hasPermission(it) && !ActivityCompat.shouldShowRequestPermissionRationale(this, it) },
                                contactsPermissionPermanentlyDenied = onboardingPreferences.contactsPermissionRequested &&
                                    !hasContactsPermission &&
                                    !ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.READ_CONTACTS),
                                notificationsPermissionPermanentlyDenied = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                    onboardingPreferences.notificationsPermissionRequested && !hasNotificationsPermission &&
                                    !ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.POST_NOTIFICATIONS),
                            ),
                            hasContactsPermission = hasContactsPermission,
                            hasNotificationsPermission = hasNotificationsPermission,
                            onAcceptDisclosure = {
                                onboardingPreferences.disclosureAccepted = true
                                disclosureAcceptedState.value = true
                            },
                            onRequestDefaultRole = { requestDefaultSmsApp(defaultAppLauncher) },
                            onRequestSmsPermissions = {
                                if (isDefaultSmsApp()) {
                                    onboardingPreferences.smsPermissionRequested = true
                                    smsPermissionLauncher.launch(SMS_PERMISSIONS)
                                }
                            },
                            onRequestContactsPermission = {
                                onboardingPreferences.contactsPermissionRequested = true
                                contactsPermissionLauncher.launch(Manifest.permission.READ_CONTACTS)
                            },
                            onRequestNotificationsPermission = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    onboardingPreferences.notificationsPermissionRequested = true
                                    notificationsPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            },
                            onCompleteOptionalStep = {
                                onboardingPreferences.optionalStepCompleted = true
                                optionalStepCompletedState.value = true
                            },
                            onOpenSettings = ::openAppSettings,
                            onOpenPrivacyPolicy = ::openPrivacyPolicy,
                        )
                    } else {
                        AppNavigation(
                            hasPermission = hasSmsPermissions,
                            isDefaultSmsApp = isDefaultApp,
                            pendingShare = pendingShareState.value,
                            onShareConsumed = { pendingShareState.value = null },
                            pendingNavigation = pendingNavigationState.value,
                            onNavigationConsumed = { pendingNavigationState.value = null },
                            onRequestDefaultApp = { requestDefaultSmsApp(defaultAppLauncher) },
                            onRequestPermissions = {
                                when {
                                    !isDefaultApp -> requestDefaultSmsApp(defaultAppLauncher)
                                    !hasSmsPermissions -> {
                                        onboardingPreferences.smsPermissionRequested = true
                                        smsPermissionLauncher.launch(SMS_PERMISSIONS)
                                    }
                                    !hasContactsPermission -> {
                                        onboardingPreferences.contactsPermissionRequested = true
                                        contactsPermissionLauncher.launch(Manifest.permission.READ_CONTACTS)
                                    }
                                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationsPermission -> {
                                        onboardingPreferences.notificationsPermissionRequested = true
                                        notificationsPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        SmsEventBus.isAppInForeground = true
        if (::onboardingPreferences.isInitialized) refreshSystemState()
        SmsEventBus.notifyResume()
        // A linked tablet catches up on every return, whichever screen is shown.
        if (CompanionState.get(this).isLinked) {
            PhoneLink.start(this)
            // Not the activity's scope: leaving must not cut a run off part way.
            PhoneLinkCoordinator.get(this).runInBackground("resume")
        }
    }

    /** Warm delivery: share sheet targeting the already-running activity. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // v2.6.9: setIntent so a later recomposition/process-death still sees
        // the newest inbound intent, not the original launcher one.
        setIntent(intent)
        handleInboundIntent(intent)
    }

    /**
     * v2.6.9: single entry point for every externally-launched intent —
     * notification deep-links (OPEN_CONVERSATION) and share/send payloads
     * parse here; whichever yields non-null becomes a pending state the
     * navigation layer consumes once Home is mounted.
     */
    private fun handleInboundIntent(intent: Intent?) {
        pendingNavigationState.value = AppLaunchIntent.parse(intent)
        pendingShareState.value = parseShareIntent(intent)
    }

    /**
     * ACTION_SEND (shared text) / ACTION_SENDTO (sms: links) / ACTION_VIEW
     * (the same sms: links when a browser delivers them). Returns null for
     * anything that carries no usable payload (launcher intent, empty share,
     * or a URI scheme this app does not advertise).
     */
    private fun parseShareIntent(intent: Intent?): MainActivity.SharePayload? {
        if (intent == null) return null
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
                if (text.isBlank()) null else SharePayload("", text)
            }
            // ACTION_SENDTO is the canonical SMS-compose action (dialer,
            // contacts, native senders); ACTION_VIEW is what browsers emit for
            // a sms:/smsto:/mms:/mmsto: link. Both funnel into the same parser.
            Intent.ACTION_SENDTO, Intent.ACTION_VIEW -> smsPayload(intent)
            else -> null
        }
    }

    /**
     * Shared SMS/MMS payload extraction. The URI is accepted only when its
     * scheme is one of the four advertised ones, so an explicit Intent aimed
     * at this activity cannot turn an http(s)/tel:/content: URI into a compose
     * recipient. A missing URI is still fine: ACTION_SENDTO may carry the
     * draft in sms_body / EXTRA_TEXT alone.
     */
    private fun smsPayload(intent: Intent): MainActivity.SharePayload? {
        val dataUri = intent.data?.toString()
        if (!dataUri.isNullOrBlank() && !IncomingShareParser.isSupportedSmsUri(dataUri)) {
            return null
        }
        val r = IncomingShareParser.fromSendTo(
            dataUri = dataUri,
            smsBody = intent.getStringExtra("sms_body"),
            extraText = intent.getStringExtra(Intent.EXTRA_TEXT)
        )
        return if (r.phone.isBlank() && r.text.isBlank()) null else SharePayload(r.phone, r.text)
    }

    private var wasPausedForLock = false

    override fun onPause() {
        super.onPause()
        SmsEventBus.isAppInForeground = false
        // Remember that we left the foreground so the next onStart re-locks.
        wasPausedForLock = true
    }

    override fun onStart() {
        super.onStart()
        // Re-lock on every return to the foreground while the lock is enabled
        // (rotation recreates the activity without a prior onPause → no nag).
        if (wasPausedForLock &&
            ::appLockPreferences.isInitialized &&
            appLockPreferences.isEnabled &&
            isBiometricAvailable(this)
        ) {
            AppLockState.locked = true
            wasPausedForLock = false
        }
    }

    private fun refreshSystemState() {
        isDefaultAppState.value = isDefaultSmsApp()
        hasSmsPermissionsState.value = hasSmsPermissions()
        hasContactsPermissionState.value = hasPermission(Manifest.permission.READ_CONTACTS)
        hasNotificationsPermissionState.value = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        if (::onboardingPreferences.isInitialized) {
            disclosureAcceptedState.value = onboardingPreferences.disclosureAccepted
            optionalStepCompletedState.value = onboardingPreferences.optionalStepCompleted
        }
    }

    private fun hasPermission(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun hasSmsPermissions() = SMS_PERMISSIONS.all(::hasPermission)

    private fun isDefaultSmsApp(): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_SMS)
        } else Telephony.Sms.getDefaultSmsPackage(this) == packageName
    } catch (_: Exception) { false }

    private fun requestDefaultSmsApp(launcher: androidx.activity.result.ActivityResultLauncher<Intent>) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val roleManager = getSystemService(RoleManager::class.java)
                if (roleManager.isRoleAvailable(RoleManager.ROLE_SMS)) {
                    launcher.launch(roleManager.createRequestRoleIntent(RoleManager.ROLE_SMS))
                }
            } else {
                @Suppress("DEPRECATION")
                launcher.launch(Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT).apply {
                    putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, packageName)
                })
            }
        } catch (_: Exception) { openAppSettings() }
    }

    private fun openAppSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }

    private fun openPrivacyPolicy() {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY_POLICY_URL)))
    }

    /** Fires the system biometric prompt; [onUnlocked] runs on success. */
    fun requestUnlock(onUnlocked: () -> Unit, onFailed: () -> Unit = {}) {
        showBiometricPrompt(
            this,
            onSuccess = onUnlocked,
            onError = onFailed
        )
    }

    companion object {
        private val SMS_PERMISSIONS = arrayOf(
            Manifest.permission.READ_SMS,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.SEND_SMS,
        )
        private const val PRIVACY_POLICY_URL = "https://github.com/aibedini/Messages/blob/main/PRIVACY.md"
    }
}
