package com.autonomousone.messages.ui.screens

import com.autonomousone.messages.companion.ui.LinkedTabletNotice
import com.autonomousone.messages.companion.ui.rememberIsCompanion
import android.Manifest
import android.content.pm.PackageManager
import android.view.ViewGroup
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.widget.FrameLayout
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.autonomousone.messages.R
import com.autonomousone.messages.data.MessagesDatabase
import com.autonomousone.messages.data.TrustedDeviceEntity
import com.autonomousone.messages.navigation.Screen
import com.autonomousone.messages.security.AiDeviceApprovalState
import com.autonomousone.messages.security.ConversationGrantWiring
import com.autonomousone.messages.security.GrantTarget
import com.autonomousone.messages.security.MessageCrypto
import com.autonomousone.messages.security.PairingCapabilityContract
import com.autonomousone.messages.security.PairingClient
import com.autonomousone.messages.security.SingleDeviceUnlinkScope
import com.autonomousone.messages.security.TrustedDeviceRegistry
import com.autonomousone.messages.security.PairingEndpointResolver
import com.autonomousone.messages.gateway.TrustStatementPublisher
import com.autonomousone.messages.gateway.RegistrationManager
import com.autonomousone.messages.gateway.ConnectionDiagnostics
import com.autonomousone.messages.utils.DiagnosticLog
import com.autonomousone.messages.utils.showBiometricPrompt
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

/**
 * ADR-007 §3 — Linked devices screen: list + [Link new device] + QR scanner
 * + explicit confirmation + BiometricPrompt. NO silent approval.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LinkedDevicesScreen(navController: androidx.navigation.NavController) {
    val context = LocalContext.current
    val activity = context as? android.app.Activity

    val linkedTablet = rememberIsCompanion()
    var setupMode by remember { mutableStateOf(false) }
    var setupClaim by remember { mutableStateOf<org.json.JSONObject?>(null) }
    var manualSetupCode by remember { mutableStateOf("") }
    var manualPairingCode by remember { mutableStateOf("") }
    var step by remember { mutableStateOf("LIST") }
    // LINKED DEVICE CONTROL: the local Trust Registry is the source of truth
    // for the list — durable, survives restart, includes revocation state.
    var devices by remember { mutableStateOf<List<TrustedDeviceEntity>>(emptyList()) }
    var revokeTarget by remember { mutableStateOf<TrustedDeviceEntity?>(null) }
    var manageTarget by remember { mutableStateOf<TrustedDeviceEntity?>(null) }
    var editedCapabilities by remember { mutableStateOf(setOf<String>()) }
    val uiScope = rememberCoroutineScope()
    var scanned by remember { mutableStateOf<PairingClient.SessionInfo?>(null) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    var qrStage by remember { mutableStateOf("Camera ready · Searching for QR…") }
    var cameraGeneration by remember { mutableIntStateOf(0) }
    var result by remember { mutableStateOf<String?>(null) }
    var diagnosticToken by remember { mutableStateOf("") }
    var diagnosticReport by remember { mutableStateOf<ConnectionDiagnostics.Report?>(null) }
    var diagnosticRunning by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val trustHealth by TrustStatementPublisher.health.collectAsState()
    var primaryStatus by remember { mutableStateOf<RegistrationManager.PrimaryStatus?>(null) }
    var primaryChecking by remember { mutableStateOf(false) }
    // FIX 1: primary-device unlink confirmation dialog.
    var primaryRevokeDialog by remember { mutableStateOf(false) }
    suspend fun verifyPrimary() {
        primaryChecking = true
        val prefs = com.autonomousone.messages.gateway.GatewayPreferences(context)
        primaryStatus = RegistrationManager(
            context, prefs, com.autonomousone.messages.gateway.BackendClient(prefs),
        ).verifyPrimaryStatus()
        primaryChecking = false
    }
    suspend fun refreshDevices() {
        devices = MessagesDatabase.get(context).trustedDeviceDao().all()
    }
    LaunchedEffect(step, result) { refreshDevices() }
    LaunchedEffect(Unit) {
        verifyPrimary()
        while (true) {
            refreshDevices()
            delay(2_000)
        }
    }
    var historyFull by remember { mutableStateOf(true) }
    // ADR-006 Amendment: per-device sensitive grants (privacy-first OFF).
    var grantContacts by remember { mutableStateOf(true) }
    var grantOtp by remember { mutableStateOf(false) }
    var grantBank by remember { mutableStateOf(false) }
    var grantReset by remember { mutableStateOf(false) }
    var grantAuth by remember { mutableStateOf(false) }
    var grantFinancial by remember { mutableStateOf(false) }
    // XR-GA-008 / LDV-003: an AI device requires an explicit acknowledgement in
    // addition to the "Link device" tap and the biometric prompt.
    var aiAcknowledged by remember { mutableStateOf(false) }
    LaunchedEffect(scanned?.pairingSessionId) { aiAcknowledged = false }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) step = "SCANNING"
        else result = "Camera permission is required to scan the QR"
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Linked devices") },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    titleContentColor = MaterialTheme.colorScheme.onBackground
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            when (step) {
                "LIST" -> {
                    if (linkedTablet) {
                        LinkedTabletNotice { navController.navigate(Screen.LinkToPhone.route) }
                    }
                    Text(
                        "Browsers and tablets linked to this phone. " +
                            "New devices are paired by scanning their QR code — trust " +
                            "always comes from THIS phone.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Primary device", fontWeight = FontWeight.Bold)
                            when (primaryStatus?.state) {
                                RegistrationManager.PrimaryStatus.State.VERIFIED -> {
                                    Text("✓ This phone is Primary · GMweb verified")
                                    Text(
                                        "Device ${primaryStatus?.deviceId?.take(8)}… · trust root ${primaryStatus?.trustRootFingerprint?.take(12)}…",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                RegistrationManager.PrimaryStatus.State.MISMATCH -> Text("GMweb has another Primary identity or trust key", color = MaterialTheme.colorScheme.error)
                                RegistrationManager.PrimaryStatus.State.NOT_ENROLLED -> Text("This phone has not been enrolled as Primary")
                                RegistrationManager.PrimaryStatus.State.OFFLINE -> Text("Local identity could not be verified with GMweb")
                                null -> Text(if (primaryChecking) "Checking GMweb…" else "Primary status unavailable")
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { uiScope.launch { verifyPrimary() } }, enabled = !primaryChecking) {
                                    Text("Re-check")
                                }
                                if (primaryStatus?.state == RegistrationManager.PrimaryStatus.State.VERIFIED) {
                                    OutlinedButton(
                                        onClick = { primaryRevokeDialog = true },
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                                    ) { Text("Unlink this primary…") }
                                }
                                if (primaryStatus?.state != RegistrationManager.PrimaryStatus.State.VERIFIED) {
                                    Button(enabled = !linkedTablet, onClick = {
                                        setupMode = true
                                        permissionLauncher.launch(Manifest.permission.CAMERA)
                                    }) { Text(if (primaryStatus?.state == RegistrationManager.PrimaryStatus.State.MISMATCH) "Repair / Replace Primary" else "Set up Primary") }
                                    TextButton(
                                        enabled = !linkedTablet,
                                        onClick = { manualSetupCode = ""; step = "ENTER_SETUP_CODE" },
                                    ) {
                                        Text("Enter setup code")
                                    }
                                }
                            }
                        }
                    }
                    if (primaryStatus?.state == RegistrationManager.PrimaryStatus.State.VERIFIED && primaryRevokeDialog) {
                        AlertDialog(
                            onDismissRequest = { primaryRevokeDialog = false },
                            title = { Text("Unlink this primary device?") },
                            text = {
                                Text(
                                    "Revoke this device as Primary?\n\n" +
                                        "This will:\n" +
                                        "· Remove the device from the trust registry\n" +
                                        "· Unlink all linked devices\n" +
                                        "· Require a new Primary enrollment to restore sync\n\n" +
                                        "Messages already downloaded on linked devices cannot be erased remotely."
                                )
                            },
                            confirmButton = {
                                TextButton(onClick = {
                                    primaryRevokeDialog = false
                                    val act = context as? androidx.appcompat.app.AppCompatActivity
                                    if (act == null) {
                                        result = "Activity unavailable"
                                        return@TextButton
                                    }
                                    showBiometricPrompt(
                                        act,
                                        title = "Unlink primary device",
                                        subtitle = "Authenticate to revoke this phone as Primary",
                                        onSuccess = {
                                            uiScope.launch {
                                                try {
                                                    val prefs = com.autonomousone.messages.gateway.GatewayPreferences(context)
                                                    val deviceId = primaryStatus?.deviceId
                                                        ?: prefs.stableDeviceId(context)
                                                    com.autonomousone.messages.security.PrimaryDeviceController
                                                        .unlinkPrimary(context, deviceId)
                                                    android.util.Log.i(
                                                        "PRIMARY_REVOKE",
                                                        "primary_device_revoked deviceId=$deviceId"
                                                    )
                                                    primaryStatus = null
                                                    result = "🛡 Primary device unlinked — re-enroll to restore sync"
                                                    refreshDevices()
                                                    verifyPrimary()
                                                } catch (e: Exception) {
                                                    android.util.Log.e("PRIMARY_REVOKE", "primary_revoke_failed", e)
                                                    result = "Could not unlink primary device: ${e.message}"
                                                }
                                            }
                                        },
                                        onError = { result = "Unlink cancelled" }
                                    )
                                }) { Text("Unlink primary") }
                            },
                            dismissButton = {
                                TextButton(onClick = { primaryRevokeDialog = false }) { Text("Cancel") }
                            }
                        )
                    }
                    Button(
                        onClick = {
                            setupMode = false
                            val granted = ContextCompat.checkSelfPermission(
                                context, Manifest.permission.CAMERA
                            ) == PackageManager.PERMISSION_GRANTED
                            if (granted) step = "SCANNING"
                            else permissionLauncher.launch(Manifest.permission.CAMERA)
                        },
                        enabled = !linkedTablet,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("+ Link new device") }
                    OutlinedButton(
                        onClick = { manualPairingCode = ""; step = "ENTER_PAIRING_CODE" },
                        enabled = !linkedTablet,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Enter pairing code") }
                    result?.let {
                        Text(it, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    }
                    if (trustHealth.pendingCount > 0 || trustHealth.lastFailureReason != null) {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("Trust changes waiting for GMweb", fontWeight = FontWeight.SemiBold)
                                Text(
                                    "${trustHealth.pendingCount} pending" +
                                        (trustHealth.oldestPendingSequence?.let { " · oldest sequence $it" } ?: ""),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                trustHealth.lastAttemptAt?.let {
                                    Text("Last attempt: ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it))}")
                                }
                                trustHealth.lastFailureReason?.let { reason ->
                                    Text(
                                        "${trustHealth.lastHttpStatus?.let { "HTTP $it · " } ?: ""}$reason",
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                                OutlinedButton(onClick = { TrustStatementPublisher.nudge() }) { Text("Retry now") }
                            }
                        }
                    }
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Connection diagnostics", fontWeight = FontWeight.SemiBold)
                            Text(
                                "Paste the short-lived diagnostic-only token from the GMweb dashboard. The token stays in memory and is discarded when the test starts.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            OutlinedTextField(
                                value = diagnosticToken,
                                onValueChange = { diagnosticToken = it.trim() },
                                label = { Text("gmwd_…") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Button(
                                enabled = diagnosticToken.startsWith("gmwd_") && !diagnosticRunning,
                                onClick = {
                                    val oneUseInput = diagnosticToken
                                    diagnosticToken = ""
                                    diagnosticRunning = true
                                    diagnosticReport = null
                                    uiScope.launch {
                                        diagnosticReport = ConnectionDiagnostics.run(context, oneUseInput)
                                        diagnosticRunning = false
                                    }
                                },
                            ) { Text(if (diagnosticRunning) "Running…" else "Run full test") }
                            diagnosticReport?.let { report ->
                                Text(report.asText(), style = MaterialTheme.typography.bodySmall)
                                OutlinedButton(onClick = {
                                    clipboard.setText(AnnotatedString(report.asText()))
                                }) { Text("Copy diagnostic report") }
                            }
                        }
                    }
                    // ── Linked device registry (durable, from Room) ──────────
                    revokeTarget?.let { target ->
                        AlertDialog(
                            onDismissRequest = { revokeTarget = null },
                            title = { Text("Unlink device?") },
                            text = {
                                Text(
                                    "Access will end when this phone publishes the revocation. " +
                                        "Publication retries while offline. Messages already downloaded " +
                                        "or decrypted on that device cannot be erased remotely."
                                )
                            },
                            confirmButton = {
                                TextButton(onClick = {
                                    val t = target
                                    revokeTarget = null
                                    showBiometricPrompt(
                                        context as androidx.appcompat.app.AppCompatActivity,
                                        title = "Unlink device",
                                        subtitle = "Authenticate to revoke ${t.displayName}",
                                        onSuccess = {
                                            uiScope.launch {
                                              try {
                                                  android.util.Log.i(
                                                      "Revocation",
                                                      "revoke_initiated deviceId=${t.deviceId} display=${t.displayName}"
                                                  )
                                                  // LDV-004 PR-E slice 2d: for an AI device, withdraw its
                                                  // conversation scope BEFORE the trust-registry revocation is
                                                  // recorded, then forget its scope rows afterwards. Both steps
                                                  // are best-effort and logged without key material; a pause
                                                  // failure never aborts the unlink, and
                                                  // TrustedDeviceRegistry.recordRevocation remains the
                                                  // authoritative device-level kill switch. WEB_PWA devices
                                                  // take the old path untouched (the helper makes no scope call).
                                                  val unlink = withContext(Dispatchers.IO) {
                                                      val publicKey = runCatching {
                                                          MessageCrypto.unb64(t.encryptionPublicKey)
                                                      }.getOrDefault(ByteArray(0))
                                                      ConversationGrantWiring.createSingleDeviceUnlink(
                                                          context = context,
                                                          onWarning = { message, error ->
                                                              DiagnosticLog.event("CONV_SCOPE", message, error)
                                                          },
                                                      ).run(
                                                          device = GrantTarget(
                                                              deviceId = t.deviceId,
                                                              encryptionPublicKey = publicKey,
                                                          ),
                                                          isAiDevice = t.deviceType ==
                                                              PairingCapabilityContract.DEVICE_TYPE_AI_AGENT,
                                                          revoke = {
                                                              TrustedDeviceRegistry
                                                                  .recordRevocation(context, t.deviceId)
                                                                  ?.toLong()
                                                          },
                                                      )
                                                  }
                                                  android.util.Log.i(
                                                      "Revocation",
                                                      "revoke_committed deviceId=${t.deviceId} sequence=${unlink.revocationSequence ?: "pending"} " +
                                                          "isAi=${unlink.isAiDevice} scopePause=${unlink.pauseOutcome} " +
                                                          "scopeRowsCleared=${unlink.scopeRowsCleared} — awaiting DEVICE_REVOKED publication"
                                                  )
                                                  refreshDevices()
                                                  result = if (unlink.isAiDevice &&
                                                      unlink.pauseOutcome ==
                                                      SingleDeviceUnlinkScope.PauseOutcome.FAILED
                                                  ) {
                                                      "🛡 ${t.displayName} revoked — AI conversation scope was not paused; DEVICE_REVOKED still revokes the device"
                                                  } else {
                                                      "🛡 ${t.displayName} revoked — publishing DEVICE_REVOKED"
                                                  }
                                              } catch (e: Exception) {
                                                  android.util.Log.e("Revocation", "revoke_failed deviceId=${t.deviceId}", e)
                                                  result = "Could not save revocation: ${e.message}"
                                              }
                                            }
                                        },
                                        onError = { result = "Revocation cancelled" }
                                    )
                                }) { Text("Unlink") }
                            },
                            dismissButton = {
                                TextButton(onClick = { revokeTarget = null }) { Text("Cancel") }
                            }
                        )
                    }
                    manageTarget?.let { target ->
                        AlertDialog(
                            onDismissRequest = { manageTarget = null },
                            title = { Text(target.displayName) },
                            text = {
                                Column(Modifier.verticalScroll(rememberScrollState())) {
                                    Text(target.origin)
                                    Text("Updated: " + java.text.DateFormat.getDateTimeInstance().format(java.util.Date(target.updatedAt)))
                                    Text("Message access", fontWeight = FontWeight.SemiBold)
                                    deviceCapabilityLabels.forEach { (capability, label) ->
                                        SensitiveGrantRow(label, capability in editedCapabilities) { enabled ->
                                            editedCapabilities = if (enabled) editedCapabilities + capability else editedCapabilities - capability
                                        }
                                    }
                                    Text("Sensitive access also requires permission in this phone's privacy settings. Previously downloaded messages cannot be erased remotely.")
                                }
                            },
                            confirmButton = {
                                TextButton(onClick = {
                                    val caps = editedCapabilities.toList()
                                    showBiometricPrompt(
                                        context as androidx.appcompat.app.AppCompatActivity,
                                        title = "Change device access", subtitle = target.displayName,
                                        onSuccess = {
                                            uiScope.launch {
                                                try {
                                                    TrustedDeviceRegistry.recordCapabilityChange(context, target.deviceId, caps)
                                                    result = "Access change saved; awaiting server publication"
                                                    manageTarget = null
                                                    refreshDevices()
                                                } catch (e: Exception) { result = "Access change failed: ${e.message}" }
                                            }
                                        }, onError = { result = "Access change cancelled" }
                                    )
                                }) { Text("Save access") }
                            },
                            dismissButton = { TextButton(onClick = { manageTarget = null }) { Text("Cancel") } }
                        )
                    }
                    if (devices.isNotEmpty()) {
                        Text(
                            "Linked devices",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(top = 16.dp)
                        )
                        devices.forEach { d ->
                            val statusLabel = when (d.status) {
                                TrustedDeviceEntity.STATUS_ACTIVE -> "Trusted"
                                TrustedDeviceEntity.STATUS_PENDING_SERVER_APPROVAL -> "Waiting for server approval"
                                TrustedDeviceEntity.STATUS_PENDING_PUBLICATION -> "Trusted · syncing"
                                TrustedDeviceEntity.STATUS_REVOKE_PENDING -> "Revoking…"
                                TrustedDeviceEntity.STATUS_REVOKED -> "Revoked"
                                TrustedDeviceEntity.STATUS_FAILED -> "Link failed · scan a new QR/code"
                                else -> "Expired"
                            }
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                            ) {
                                Column(Modifier.padding(12.dp)) {
                                    Text(d.displayName, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "$statusLabel · ${d.origin.removePrefix("https://").take(28)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    if (d.deviceType == PairingCapabilityContract.DEVICE_TYPE_AI_AGENT) {
                                        Text(
                                            "AI device · read + suggest only · send messages never granted",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    Text(
                                        deviceCapabilities(d.capabilitiesJson).joinToString(" · ") { capabilityLabel[it] ?: it.replace('_', ' ').lowercase().replaceFirstChar(Char::uppercase) },
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                    Text(
                                        "History requested: " + if (d.historyGrant == "FULL_HISTORY") "Full history" else "From now on",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                    if (d.status != TrustedDeviceEntity.STATUS_REVOKED &&
                                        d.status != TrustedDeviceEntity.STATUS_REVOKE_PENDING
                                    ) {
                                        if (d.status == TrustedDeviceEntity.STATUS_ACTIVE &&
                                            d.deviceType != PairingCapabilityContract.DEVICE_TYPE_AI_AGENT) {
                                            OutlinedButton(onClick = {
                                                editedCapabilities = deviceCapabilities(d.capabilitiesJson)
                                                manageTarget = d
                                            }) { Text("Manage") }
                                        }
                                        // LDV-004 / XR-GA-008 (PR-E slice 2b): an AI device gets a
                                        // per-conversation scope screen. The WEB_PWA branch above is
                                        // deliberately untouched — a browser grant is still
                                        // account-wide by design and has no scope screen.
                                        if (d.deviceType == PairingCapabilityContract.DEVICE_TYPE_AI_AGENT &&
                                            (d.status == TrustedDeviceEntity.STATUS_ACTIVE ||
                                                d.status == TrustedDeviceEntity.STATUS_PENDING_PUBLICATION)
                                        ) {
                                            OutlinedButton(
                                                onClick = {
                                                    navController.navigate(
                                                        Screen.ConversationScope.createRoute(d.deviceId)
                                                    )
                                                },
                                                modifier = Modifier.padding(top = 8.dp),
                                            ) { Text("مدیریت دامنهٔ مکالمات") }
                                        }
                                        OutlinedButton(
                                            onClick = { revokeTarget = d },
                                            modifier = Modifier.padding(top = 8.dp)
                                        ) { Text("Unlink device") }
                                    }
                                }
                            }
                        }
                    }
                }

                "SETUP_CONFIRM" -> {
                    Text("Enroll this phone as the primary device for ${setupClaim?.optString("apiOrigin")}? Existing device links will be signed out.")
                    Button(onClick = { step = "ENROLLING_PRIMARY" }) { Text("Enroll this phone as Primary") }
                    OutlinedButton(onClick = { setupClaim = null; step = "LIST" }) { Text("Cancel") }
                }
                "ENTER_SETUP_CODE" -> {
                    Text("Enter Primary setup code", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text("Paste the one-use setup value shown by the GMweb dashboard. It is not saved on this phone.")
                    OutlinedTextField(
                        value = manualSetupCode,
                        onValueChange = { manualSetupCode = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Setup code") },
                        minLines = 3,
                    )
                    Button(onClick = {
                        val claim = runCatching { org.json.JSONObject(manualSetupCode.trim()) }.getOrNull()
                        val valid = claim != null && claim.optString("kind") == "PRIMARY_SETUP" &&
                            claim.optString("protocol") == com.autonomousone.messages.security.PairingProtocol.PROTOCOL &&
                            claim.optLong("expiresAt") > System.currentTimeMillis() &&
                            PairingEndpointResolver.originMatches(context, claim.optString("apiOrigin"))
                        if (valid) {
                            setupClaim = claim
                            manualSetupCode = ""
                            step = "SETUP_CONFIRM"
                        } else {
                            manualSetupCode = ""
                            result = "Setup code is invalid, expired, or belongs to another GMweb origin."
                            step = "LIST"
                        }
                    }, enabled = manualSetupCode.isNotBlank()) { Text("Continue") }
                    OutlinedButton(onClick = { manualSetupCode = ""; step = "LIST" }) { Text("Cancel") }
                }
                "ENTER_PAIRING_CODE" -> {
                    Text("Enter pairing code", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text("This resolves the same pairing session; confirmation, biometric approval and certificate checks still apply.")
                    OutlinedTextField(
                        value = manualPairingCode,
                        onValueChange = { manualPairingCode = it.filter(Char::isLetterOrDigit).uppercase().take(10) },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("XXXXX XXXXX") },
                        singleLine = true,
                    )
                    Button(onClick = { step = "RESOLVING_PAIRING_CODE" }, enabled = manualPairingCode.length == 10) { Text("Continue") }
                    OutlinedButton(onClick = { manualPairingCode = ""; step = "LIST" }) { Text("Cancel") }
                }
                "RESOLVING_PAIRING_CODE" -> {
                    Text("Resolving pairing code…")
                    LaunchedEffect(manualPairingCode) {
                        val (info, error) = PairingClient.resolvePairingCode(context, manualPairingCode)
                        manualPairingCode = ""
                        if (info == null) {
                            result = error ?: "Pairing code could not be resolved"
                            step = "LIST"
                        } else {
                            scanned = info
                            step = "CONFIRM"
                        }
                    }
                }
                "ENROLLING_PRIMARY" -> {
                    Text("Enrolling this phone...")
                    LaunchedEffect(Unit) {
                        val ok = runCatching {
                            val prefs = com.autonomousone.messages.gateway.GatewayPreferences(context)
                            com.autonomousone.messages.gateway.RegistrationManager(context, prefs,
                                com.autonomousone.messages.gateway.BackendClient(prefs)).enrollPrimary(checkNotNull(setupClaim))
                        }.getOrDefault(false)
                        setupClaim = null
                        if (ok) verifyPrimary()
                        result = if (ok) "Primary enrollment complete — GMweb verified." else "Enrollment failed or server identity did not match. Create a new setup claim and retry."
                        step = "LIST"
                    }
                }

                "SCANNING" -> {
                    Text(if (setupMode) "Scan the phone setup QR from the dashboard" else "Scan the pairing QR")
                    Text(qrStage, style = MaterialTheme.typography.labelLarge)
                    Box(modifier = Modifier.fillMaxWidth().height(360.dp)) {
                        // REVIEW FIX: onQr returns Boolean — true = accepted
                        // (scanner stops via clearAnalyzer), false = keep
                        // scanning. No latch needed at the call site.
                        key(cameraGeneration) { QrCameraView(
                            onQr = { raw ->
                                qrStage = "QR detected · Validating…"
                                // Never log the QR: authenticated sessions contain a
                                // short-lived identity bootstrap capability.
                                android.util.Log.i("QR_SCAN", "pairing payload received")
                                if (setupMode) {
                                    val claim = runCatching { org.json.JSONObject(raw) }.getOrNull()
                                    if (claim == null || claim.optString("kind") != "PRIMARY_SETUP" ||
                                        claim.optString("protocol") != com.autonomousone.messages.security.PairingProtocol.PROTOCOL ||
                                        claim.optLong("expiresAt") <= System.currentTimeMillis() ||
                                        !PairingEndpointResolver.originMatches(context, claim.optString("apiOrigin"))) {
                                        cameraError = "Scan a current phone setup QR from your GMweb dashboard"
                                        qrStage = "Invalid or expired setup QR"
                                        return@QrCameraView false
                                    }
                                    setupClaim = claim
                                    step = "SETUP_CONFIRM"
                                    qrStage = "Valid GMweb setup QR"
                                    return@QrCameraView true
                                }
                                val compactCode = PairingClient.parsePairingCodeQr(raw)
                                if (compactCode != null) {
                                    manualPairingCode = compactCode
                                    step = "RESOLVING_PAIRING_CODE"
                                    qrStage = "Valid GMweb pairing QR · Resolving secure transcript"
                                    return@QrCameraView true
                                }
                                // Backward compatibility for QR codes generated
                                // by older GMweb builds with the full transcript.
                                val info = PairingClient.parseQrPayload(raw)
                                if (info == null) {
                                    android.util.Log.w("QR_SCAN", "payload did not parse — scanner stays live")
                                    cameraError = "Not a Messages pairing QR"
                                    qrStage = "QR detected, but it is not a Messages/GMweb pairing QR"
                                    return@QrCameraView false
                                }
                                // PairingEndpointResolver: user setting wins,
                                // else the build's production URL. Pairing
                                // never requires manual Gateway setup first.
                                val trusted = PairingEndpointResolver.trustedServerUrl(context)
                                if (!PairingEndpointResolver.originMatches(context, info.apiOrigin)) {
                                    android.util.Log.w("QR_SCAN", "origin mismatch: ${info.apiOrigin} vs $trusted")
                                    cameraError = "This QR uses API ${info.apiOrigin}, but this app trusts $trusted"
                                    qrStage = "QR detected · Origin mismatch"
                                    return@QrCameraView false
                                }
                                cameraError = null
                                android.util.Log.i("QR_SCAN", "origin verified → FETCHING_METADATA (session=${info.pairingSessionId.take(8)})")
                                scanned = info
                                step = "FETCHING_METADATA"
                                qrStage = "Valid GMweb pairing QR · Fetching device information"
                                true
                            },
                            onError = {
                                android.util.Log.e("QR_SCAN", "camera error: $it")
                                cameraError = it
                            }
                        ) }
                    }
                    // Errors overlay ABOVE the camera area — clearly visible.
                    cameraError?.let {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer
                            )
                        ) {
                            Text(
                                it,
                                modifier = Modifier.padding(12.dp),
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                cameraError = null
                                qrStage = "Camera ready · Searching for QR…"
                                cameraGeneration++
                            }) { Text("Retry camera") }
                            OutlinedButton(onClick = { step = "LIST"; cameraError = null }) { Text("Back") }
                        }
                    }
                }

                "FETCHING_METADATA" -> {
                    Text("Fetching pairing metadata…")
                    val info = scanned
                    LaunchedEffect(info?.pairingSessionId) {
                        if (info == null) {
                            step = "LIST"
                            return@LaunchedEffect
                        }
                        val (meta, err) = PairingClient.fetchSessionMetadata(context, info)
                        if (err != null || meta == null) {
                            result = "Metadata fetch failed: ${err ?: "invalid response"}"
                            step = "LIST"
                        } else {
                            scanned = meta
                            step = "CONFIRM"
                        }
                    }
                }

                "CONFIRM" -> {
                    val info = scanned
                    if (info == null) {
                        step = "LIST"
                        return@Column
                    }
                    // XR-GA-008 / LDV-003: AI devices get a dedicated approval
                    // variant. The WEB_PWA variant below is deliberately unchanged.
                    val isAiDevice = info.deviceType == PairingCapabilityContract.DEVICE_TYPE_AI_AGENT
                    val aiApproval = AiDeviceApprovalState(acknowledged = aiAcknowledged)
                    val isTablet = info.deviceType == PairingCapabilityContract.DEVICE_TYPE_ANDROID_TABLET
                    val tabletName = stringResource(R.string.linked_tablet_name)
                    val tabletLinked = stringResource(R.string.linked_tablet_done)
                    cameraError?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    Text(
                        when {
                            isAiDevice -> "Link AI device?"
                            isTablet -> stringResource(R.string.linked_tablet_title)
                            else -> "Link new device?"
                        },
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    val display = info.origin.removePrefix("https://").removePrefix("http://")
                    Text(
                        "$display",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text("Requested access", style = MaterialTheme.typography.labelLarge)
                    if (isAiDevice) {
                        Text("✓ Read messages\n✓ Suggest replies (AI_SUGGEST)", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "✗ Send messages — never granted",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error
                        )
                        Text(
                            "This AI device also never gets mark-read, device management, " +
                                "notifications or sensitive categories.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else if (isTablet) {
                        Text(stringResource(R.string.linked_tablet_access), style = MaterialTheme.typography.bodyMedium)
                    } else {
                        Text("✓ Read messages\n✓ Send messages\n✓ Receive notifications", style = MaterialTheme.typography.bodyMedium)
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text("Requested history access", style = MaterialTheme.typography.labelLarge)
                    if (isAiDevice) {
                        Text(
                            "From now on. AI devices cannot request full history.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Text("This choice controls encrypted history access. Sensitive categories below remain private unless you explicitly enable them.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = historyFull, onClick = { historyFull = true })
                            Text("Full history")
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = !historyFull, onClick = { historyFull = false })
                            Text("From now on")
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    if (!isAiDevice) {
                        // ADR-006 Amendment: sensitive access is USER-SELECTABLE
                        // per linked device (privacy-first defaults = OFF). Each
                        // grant becomes a signed capability in the certificate.
                        Text("Sensitive messages", style = MaterialTheme.typography.labelLarge)
                        Text(
                            "Choose what this device may see. Everything stays on " +
                                "this phone unless you enable it here.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        SensitiveGrantRow("Contacts", grantContacts) { grantContacts = it }
                        SensitiveGrantRow("OTP & login codes", grantOtp) { grantOtp = it }
                        SensitiveGrantRow("Bank security codes", grantBank) { grantBank = it }
                        SensitiveGrantRow("Password reset codes", grantReset) { grantReset = it }
                        SensitiveGrantRow("Authentication / 2FA codes", grantAuth) { grantAuth = it }
                        SensitiveGrantRow("Bank transaction notifications", grantFinancial) { grantFinancial = it }
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = aiAcknowledged,
                                onCheckedChange = { aiAcknowledged = it }
                            )
                            Text(
                                AiDeviceApprovalState.ACKNOWLEDGEMENT,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = { step = "LIST" }, modifier = Modifier.weight(1f)) {
                            Text("Cancel")
                        }
                        Button(
                            // An AI device needs an explicit acknowledgement before
                            // the biometric prompt is even offered.
                            enabled = !isAiDevice || aiApproval.isReadyToConfirm,
                            onClick = {
                                val act = context as? androidx.appcompat.app.AppCompatActivity
                                if (act == null) {
                                    cameraError = "Activity unavailable"
                                    return@Button
                                }
                                // §3: user presence is on Android — biometric
                                // BEFORE the certificate is signed.
                                showBiometricPrompt(
                                    act,
                                    title = "Link this device",
                                    subtitle = "Confirm to link $display",
                                    onSuccess = {
                                        val info0 = scanned
                                        if (info0 != null) {
                                            // XR-GA-008: capability construction is now
                                            // contract-driven for BOTH device types. AI_AGENT is
                                            // always exactly READ_MESSAGES + AI_SUGGEST and
                                            // ignores every sensitive toggle; WEB_PWA keeps the
                                            // base set plus the operator's sensitive grants.
                                            val caps = PairingCapabilityContract.capabilitiesFor(
                                                info0.deviceType,
                                                PairingCapabilityContract.SENSITIVE_CAPABILITIES.filterIndexed { index, _ ->
                                                    arrayOf(grantContacts, grantOtp, grantBank, grantReset, grantAuth, grantFinancial)[index]
                                                },
                                            )
                                            val grant = PairingCapabilityContract.historyGrantFor(info0.deviceType, historyFull)
                                            // FIX 1: network must leave the UI thread —
                                            // the callback only launches a coroutine.
                                            CoroutineScope(Dispatchers.Main).launch {
                                                try {
                                                    // P0-5 ORDER: durable local trust FIRST
                                                    // (registry allocates the authoritative
                                                    // trustSequence) → network approve carries
                                                    // that SAME sequence → attach certificate →
                                                    // statement outbox. Network failure leaves
                                                    // PENDING_PUBLICATION — never an orphan.
                                                    val meta0 = info0.rawMetadata ?: org.json.JSONObject()
                                                    val approved = com.autonomousone.messages.security
                                                        .TrustedDeviceRegistry.ApprovedDevice(
                                                            deviceId = info0.webDeviceId,
                                                            displayName = if (info0.deviceType == PairingCapabilityContract.DEVICE_TYPE_AI_AGENT) {
                                                                "AI · ${info0.origin.removePrefix("https://").take(32)}"
                                                            } else if (info0.deviceType == PairingCapabilityContract.DEVICE_TYPE_ANDROID_TABLET) {
                                                                tabletName
                                                            } else {
                                                                "Web · ${info0.origin.removePrefix("https://").take(32)}"
                                                            },
                                                            origin = info0.origin,
                                                            signingPublicKey = meta0.optString("webSigningPublicKey", ""),
                                                            encryptionPublicKey = meta0.optString("webEncryptionPublicKey", ""),
                                                            capabilities = caps,
                                                            historyGrant = grant,
                                                            certificateJson = "",
                                                            certificateSignature = "",
                                                            deviceType = info0.deviceType,
                                                            expiresAt = System.currentTimeMillis() + 180L * 24 * 60 * 60 * 1000
                                                        )
                                                    step = "APPROVING_ON_SERVER"
                                                    val seq = com.autonomousone.messages.security.TrustedDeviceRegistry
                                                        .nextTrustSequence(context)
                                                    val res = PairingClient.approve(context, info0, caps, grant, seq, persistApproval = { certJson ->
                                                        TrustedDeviceRegistry.recordApproval(
                                                            context,
                                                            approved.copy(
                                                                certificateJson = certJson.toString(),
                                                                certificateSignature = certJson.optString("rootSignature", "")
                                                            ),
                                                            trustSequence = seq
                                                        )
                                                        com.autonomousone.messages.security
                                                            .SensitiveGrantStore.savePairingGrants(context, info0.webDeviceId, caps)
                                                    }, activateApproval = {
                                                        TrustedDeviceRegistry.activateApproval(context, info0.webDeviceId, seq)
                                                    }, failApproval = {
                                                        TrustedDeviceRegistry.failApproval(context, info0.webDeviceId, seq)
                                                    })
                                                    if (res.isSuccess) {
                                                        com.autonomousone.messages.data.TelephonySyncCoordinator.get(context).requestSync()
                                                        // FIX 2: a REAL approve happened — auto-backfill the encrypted
                                                            // cloud history and emit one v3 history key for this device
                                                        // instead of waiting for the uploader's own drain cycle.
                                                        // XR-GA-008: an AI device is FROM_NOW_ON only, so it must
                                                        // never receive a full-history backfill key grant.
                                                        if (info0.deviceType != PairingCapabilityContract.DEVICE_TYPE_AI_AGENT) {
                                                            com.autonomousone.messages.data.TelephonySyncCoordinator.get(context)
                                                                .requestCloudBackfillForLinkedDevice(info0.webDeviceId)
                                                        }
                                                        result = if (info0.deviceType == PairingCapabilityContract.DEVICE_TYPE_ANDROID_TABLET) {
                                                            "✅ $tabletLinked"
                                                        } else {
                                                            "✅ Device linked — continue in the browser"
                                                        }
                                                        step = "LINKED"
                                                    } else {
                                                        result = "❌ Link failed: ${res.exceptionOrNull()?.message}"
                                                        step = "LIST"
                                                    }
                                                } catch (t: Throwable) {
                                                    // P0-7: the UI must never die on post-approval
                                                    // errors; root causes are fixed upstream, this is
                                                    // the safety net. No keys/secrets logged.
                                                    android.util.Log.e("PAIRING", "post approval failed", t)
                                                    result = "Link failed: local trust registration failed"
                                                    step = "LIST"
                                                }
                                            }
                                        }
                                    },
                                    onError = { cameraError = "Authentication required to link a device" }
                                )
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text(if (isAiDevice) "Confirm AI device" else "Link device") }
                    }
                }

                "APPROVING_ON_SERVER" -> Text("Approving on server…")

                "LINKED" -> {
                    Text(
                        when (scanned?.deviceType) {
                            PairingCapabilityContract.DEVICE_TYPE_AI_AGENT -> "AI device linked — read + suggest only"
                            PairingCapabilityContract.DEVICE_TYPE_ANDROID_TABLET ->
                                stringResource(R.string.linked_tablet_done)
                            else -> "Device linked — continue in the browser"
                        }
                    )
                    Button(onClick = { step = "LIST" }) { Text("Done") }
                }

                "DONE" -> Unit
            }
        }
    }
}

/** CameraX preview + ML Kit QR detection (on-device).
 *  [onQr] returns TRUE when the payload is accepted — the analyzer is then
 *  cleared so no further frames fire. FALSE/invalid keeps scanning.
 *  Camera, scanner and executor are cleaned up on dispose. */
@androidx.annotation.OptIn(
    markerClass = [
        androidx.camera.core.ExperimentalGetImage::class,
        androidx.camera.view.TransformExperimental::class,
    ],
)
@Composable
private fun QrCameraView(onQr: (String) -> Boolean, onError: (String) -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    val scannerRef = remember { java.util.concurrent.atomic.AtomicReference<com.google.mlkit.vision.barcode.BarcodeScanner?>(null) }
    val providerRef = remember { java.util.concurrent.atomic.AtomicReference<ProcessCameraProvider?>(null) }
    var camera by remember { mutableStateOf<androidx.camera.core.Camera?>(null) }
    var torchOn by remember { mutableStateOf(false) }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            try { scannerRef.get()?.close() } catch (_: Exception) {}
            try { providerRef.get()?.unbindAll() } catch (_: Exception) {}
            executor.shutdown()
        }
    }

    Box(Modifier.fillMaxSize()) {
      AndroidView(
        factory = { ctx ->
            val previewView = PreviewView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                )
                setOnTouchListener { _, event ->
                    if (event.action == android.view.MotionEvent.ACTION_UP) {
                        val point = meteringPointFactory.createPoint(event.x, event.y)
                        val action = androidx.camera.core.FocusMeteringAction.Builder(
                            point,
                            androidx.camera.core.FocusMeteringAction.FLAG_AF or
                                androidx.camera.core.FocusMeteringAction.FLAG_AE,
                        ).setAutoCancelDuration(3, java.util.concurrent.TimeUnit.SECONDS).build()
                        camera?.cameraControl?.startFocusAndMetering(action)
                        performClick()
                    }
                    true
                }
            }
            val overlay = QrBoundsView(ctx)
            val container = FrameLayout(ctx).apply {
                addView(previewView, FrameLayout.LayoutParams(-1, -1))
                addView(overlay, FrameLayout.LayoutParams(-1, -1))
            }
            val scanner = BarcodeScanning.getClient(
                BarcodeScannerOptions.Builder()
                    .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                    .build()
            ).also { scannerRef.set(it) }
            val providerFuture = ProcessCameraProvider.getInstance(ctx)
            providerFuture.addListener({
                try {
                    val provider = providerFuture.get().also { providerRef.set(it) }
                    val preview = Preview.Builder().build().also {
                        it.setSurfaceProvider(previewView.surfaceProvider)
                    }
                    val analysis = androidx.camera.core.ImageAnalysis.Builder()
                        .setBackpressureStrategy(androidx.camera.core.ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    analysis.setAnalyzer(executor) { imageProxy ->
                        val media = imageProxy.image
                        if (media == null) {
                            imageProxy.close()
                            return@setAnalyzer
                        }
                        val input = InputImage.fromMediaImage(
                            media,
                            imageProxy.imageInfo.rotationDegrees
                        )
                        scanner.process(input)
                            .addOnSuccessListener { codes ->
                                val detected = codes.firstOrNull { it.rawValue != null }
                                if (detected != null) {
                                    detected.boundingBox?.let { box ->
                                        val source = androidx.camera.view.transform.ImageProxyTransformFactory().apply {
                                            isUsingCropRect = true
                                            isUsingRotationDegrees = true
                                        }.getOutputTransform(imageProxy)
                                        val target = previewView.outputTransform
                                        if (target != null) {
                                            val mapped = RectF(box)
                                            androidx.camera.view.transform.CoordinateTransform(source, target).mapRect(mapped)
                                            overlay.show(mapped)
                                        }
                                    }
                                    previewView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    for (code in codes) {
                                        val raw = code.rawValue ?: continue
                                        if (onQr(raw)) {
                                            analysis.clearAnalyzer()
                                            break
                                        }
                                    }
                                }
                            }
                            .addOnCompleteListener { imageProxy.close() }
                    }
                    provider.unbindAll()
                    camera = provider.bindToLifecycle(
                        lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis
                    )
                } catch (e: Exception) {
                    onError(e.message ?: "camera failed")
                }
            }, ContextCompat.getMainExecutor(ctx))
            container
        },
        modifier = Modifier.fillMaxSize()
      )
      if (camera?.cameraInfo?.hasFlashUnit() == true) {
          FilledTonalButton(
              onClick = {
                  torchOn = !torchOn
                  camera?.cameraControl?.enableTorch(torchOn)
              },
              modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp),
          ) { Text(if (torchOn) "Torch off" else "Torch on") }
      }
    }
}

private class QrBoundsView(context: android.content.Context) : android.view.View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(55, 220, 145)
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 3f
    }
    private var bounds: RectF? = null

    fun show(value: RectF) {
        bounds = RectF(value)
        invalidate()
        postDelayed({ bounds = null; invalidate() }, 1_200)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        bounds?.let { canvas.drawRoundRect(it, 12f, 12f, paint) }
    }
}

internal val capabilityLabel: Map<String, String> = mapOf(
    "READ_MESSAGES" to "Read messages", "SEND_MESSAGES" to "Send messages",
    "MARK_READ" to "Mark messages read", "RECEIVE_NOTIFICATIONS" to "Notifications",
    "CONTACTS_READ" to "Contacts", "AI_SUGGEST" to "Suggest replies",
    "READ_OTP" to "OTP and login codes", "READ_BANK_SECURITY" to "Bank security codes",
    "READ_PASSWORD_RESET" to "Password reset codes", "READ_AUTH_CODES" to "Authentication codes",
    "READ_FINANCIAL_NOTIFICATIONS" to "Bank transaction notifications"
)


/** Membership and display order follow the shared capability contract. */
internal val deviceCapabilityLabels: Map<String, String> = linkedMapOf<String, String>().apply {
    for (capability in PairingCapabilityContract.ALLOWLISTED_BY_ANDROID) {
        put(capability, capabilityLabel[capability] ?: capability)
    }
}

private fun deviceCapabilities(json: String): Set<String> = runCatching {
    val values = org.json.JSONArray(json)
    (0 until values.length()).map { values.getString(it) }.toSet()
}.getOrDefault(emptySet())

/** ADR-006 Amendment: one per-device sensitive grant switch. */
@Composable
private fun SensitiveGrantRow(
    title: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
