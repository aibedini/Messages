package com.autonomousone.messages.ui.screens

import com.autonomousone.messages.onboarding.DeviceSms
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.heightIn
import android.content.Intent
import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.GppBad
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import androidx.core.content.FileProvider
import com.autonomousone.messages.BuildConfig
import com.autonomousone.messages.R
import com.autonomousone.messages.gateway.GatewayPreferences
import com.autonomousone.messages.messaging.AiLiveSyncStatus
import com.autonomousone.messages.messaging.AiLiveWebhookProvisioner
import com.autonomousone.messages.messaging.AiProbeResult
import com.autonomousone.messages.messaging.HistorySyncOutcome
import com.autonomousone.messages.messaging.HistorySyncPreferences
import com.autonomousone.messages.messaging.HistorySyncProgress
import com.autonomousone.messages.messaging.HistorySyncProtocol
import com.autonomousone.messages.messaging.HistorySyncResult
import com.autonomousone.messages.messaging.HistorySyncState
import com.autonomousone.messages.messaging.HistoryUploader
import com.autonomousone.messages.messaging.AiSuggestionsClient
import com.autonomousone.messages.messaging.AiSuggestionsPreferences
import com.autonomousone.messages.messaging.AiSuggestionsProtocol
import com.autonomousone.messages.gateway.wake.WakeCertificatePins
import com.autonomousone.messages.gateway.wake.WakeMode
import com.autonomousone.messages.navigation.Screen
import com.autonomousone.messages.repository.DataTransferOperation
import com.autonomousone.messages.repository.DataTransferPhase
import com.autonomousone.messages.viewmodel.DataToolsState
import com.autonomousone.messages.viewmodel.DataToolsViewModel
import com.autonomousone.messages.viewmodel.DataTransferProgress
import com.autonomousone.messages.viewmodel.PendingExport
import com.autonomousone.messages.diagnostics.DiagnosticsPreferences
import com.autonomousone.messages.diagnostics.MainThreadStallWatchdog
import com.autonomousone.messages.utils.DiagnosticLog
import java.text.NumberFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    hasPermission: Boolean,
    isDefaultSmsApp: Boolean,
    onRequestPermissions: () -> Unit,
    onRequestDefaultApp: () -> Unit,
    navController: NavController
) {
    val context = LocalContext.current
    // Rows about this device's own SMS are left out where it cannot do SMS.
    val smsCapable = remember(context) { DeviceSms.isCapable(context) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "Settings",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back"
                        )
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
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (smsCapable) SectionCard(title = stringResource(R.string.settings_section_sms)) {
                StatusRow(
                    label = "Default SMS app",
                    isOk = isDefaultSmsApp,
                    okText = "Yes",
                    notOkText = "Not set"
                )
                if (!isDefaultSmsApp) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = onRequestDefaultApp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Set as Default SMS App")
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                StatusRow(
                    label = "SMS & contacts permissions",
                    isOk = hasPermission,
                    okText = "Granted",
                    notOkText = "Missing"
                )
                if (!hasPermission) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = onRequestPermissions,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Grant Permissions")
                    }
                }
            }

            SectionCard(title = stringResource(R.string.settings_section_messaging)) {
                // Under "Linked devices" on a phone: that is the list a phone owner looks for.
                if (smsCapable) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { navController.navigate(Screen.LinkedDevices.route) },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("Linked devices", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "Pair a browser or tablet by scanning its QR code",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text("›", style = MaterialTheme.typography.titleLarge)
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clickable(role = Role.Button) { navController.navigate(Screen.LinkToPhone.route) },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.link_title),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.link_settings_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = ">",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (smsCapable) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { navController.navigate(Screen.MessagingSettings.route) },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Delivery reports, SIM line, SMSC…",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Delivery check · SIM slots · SMSC · iPhone reactions · Group messaging",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = ">",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { navController.navigate(Screen.SpamSettings.route) },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.settings_spam_title),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = stringResource(R.string.settings_spam_subtitle),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = ">",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            SectionCard(title = stringResource(R.string.settings_section_appearance)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { navController.navigate(Screen.AppearanceSettings.route) },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Theme color, dark mode, calendar",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Color presets · Light/Dark/System · Gregorian/Persian",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = ">",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (smsCapable) SectionCard(title = stringResource(R.string.settings_section_quick_replies)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { navController.navigate(Screen.QuickReplies.route) },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_quick_replies_subtitle),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.settings_quick_replies_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = ">",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Scheduled messages management
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { navController.navigate(Screen.ScheduledMessages.route) },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.sched_screen_title),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.sched_screen_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = ">",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // ── v0.45: GOD AI reply suggestions ───────────────────────────────
            // Additive to the /cN quick replies. The section is the ONLY place the
            // feature is configured; the conversation row appears only when this says
            // "ready". v0.45 owner feedback: no prefilled server address, an explicit
            // masked saved-token state with a «change token» action, and one dedicated
            // probe status banner instead of an ambiguous line of text.
            SectionCard(title = stringResource(R.string.ai_suggestions_section_title)) {
                GodAiSettingsSection()
            }

            SectionCard(title = stringResource(R.string.settings_section_data_tools)) {
                val context = LocalContext.current
                val diagnosticsExportTitle = stringResource(R.string.diagnostics_export)
                val dataExportTitle = stringResource(R.string.data_export_all)
                val dataTools: DataToolsViewModel = viewModel()
                val dataToolsState by dataTools.state.collectAsState()
                var showDeleteDialog by remember { mutableStateOf(false) }
                var expectingExport by remember { mutableStateOf(false) }
                val transferRunning = dataToolsState.progress != null

                // Share a finished export immediately when this screen is still
                // open. If the user left Settings while it ran (the operation is
                // process-scoped), the result row offers an explicit
                // "Share export" action instead of popping a chooser later.
                LaunchedEffect(dataToolsState.pendingExport?.uri) {
                    val pending = dataToolsState.pendingExport ?: return@LaunchedEffect
                    if (expectingExport) {
                        expectingExport = false
                        shareExportedChats(context, pending, dataExportTitle)
                        dataTools.consumePendingExport()
                    }
                }

                if (smsCapable) {
                // v3.4.0 FEATURE 8: Recently Deleted (Trash). Additive entry point
                // for the durable tombstone list — restore, delete forever, or empty.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { navController.navigate(Screen.Trash.route) },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_trash_title),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.settings_trash_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = ">",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))
                }

                // Privacy-aware rotating diagnostic log. The export contains
                // state transitions/result codes, never SMS bodies or full
                // phone numbers.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            val file = DiagnosticLog.createExportFile(context)
                            if (file == null) {
                                Toast.makeText(context, R.string.diagnostics_export_failed, Toast.LENGTH_SHORT).show()
                            } else {
                                val uri = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.provider",
                                    file
                                )
                                val share = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(
                                    Intent.createChooser(share, diagnosticsExportTitle)
                                )
                            }
                        },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.diagnostics_export),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.diagnostics_export_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = ">",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                if (smsCapable) {
                // Export row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !transferRunning) {
                            expectingExport = true
                            dataTools.export()
                        },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.data_export_all),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.data_export_all_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = ">",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                DataTransferStatusBlock(
                    operation = DataTransferOperation.EXPORT,
                    state = dataToolsState,
                    onCancel = dataTools::cancel,
                    onShareExport = { pending ->
                        shareExportedChats(context, pending, dataExportTitle)
                        dataTools.consumePendingExport()
                    }
                )

                Spacer(modifier = Modifier.height(14.dp))

                // Backup to XML (SAF — no storage permission needed)
                val backupLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
                    androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/xml")
                ) { uri ->
                    if (uri != null) dataTools.backup(uri)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !transferRunning) {
                            backupLauncher.launch("messages-backup.xml")
                        },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.data_backup),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.data_backup_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = ">",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                DataTransferStatusBlock(
                    operation = DataTransferOperation.BACKUP,
                    state = dataToolsState,
                    onCancel = dataTools::cancel
                )

                Spacer(modifier = Modifier.height(14.dp))

                // Restore from a backup file (SAF)
                var confirmRestore by remember { mutableStateOf<android.net.Uri?>(null) }
                val restoreLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
                    androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) confirmRestore = uri
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !transferRunning) {
                            restoreLauncher.launch(arrayOf("application/xml", "text/xml", "text/plain", "*/*"))
                        },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.data_restore),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.data_restore_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = ">",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (confirmRestore != null) {
                    androidx.compose.material3.AlertDialog(
                        onDismissRequest = { confirmRestore = null },
                        title = { Text(stringResource(R.string.data_restore_confirm_title)) },
                        text = { Text(stringResource(R.string.data_restore_confirm_body)) },
                        confirmButton = {
                            TextButton(onClick = {
                                val uri = confirmRestore
                                confirmRestore = null
                                if (uri != null) dataTools.restore(uri)
                            }) { Text(stringResource(R.string.action_restore)) }
                        },
                        dismissButton = {
                            TextButton(onClick = { confirmRestore = null }) { Text(stringResource(R.string.action_cancel)) }
                        }
                    )
                }
                DataTransferStatusBlock(
                    operation = DataTransferOperation.RESTORE,
                    state = dataToolsState,
                    onCancel = dataTools::cancel
                )

                Spacer(modifier = Modifier.height(14.dp))

                // Delete-by-period row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !transferRunning) { showDeleteDialog = true },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.data_delete_by_period),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.error
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.data_delete_by_period_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = ">",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                DataTransferStatusBlock(
                    operation = DataTransferOperation.DELETE,
                    state = dataToolsState,
                    onCancel = dataTools::cancel
                )

                if (showDeleteDialog) {
                    DeleteByPeriodDialog(
                        onDismiss = { showDeleteDialog = false },
                        onConfirm = { cutoffMillis, before ->
                            showDeleteDialog = false
                            dataTools.deleteByRange(cutoffMillis, before)
                        }
                    )
                }
                }
            }

            SectionCard(title = stringResource(R.string.settings_section_security)) {
                val context = LocalContext.current
                var lockEnabled by remember {
                    mutableStateOf(com.autonomousone.messages.utils.AppLockPreferences(context).isEnabled)
                }
                val biometricOk = remember {
                    com.autonomousone.messages.utils.isBiometricAvailable(context)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.security_app_lock),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = if (biometricOk) stringResource(R.string.security_app_lock_on)
                            else stringResource(R.string.security_app_lock_unavailable),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = lockEnabled && biometricOk,
                        enabled = biometricOk,
                        onCheckedChange = { checked ->
                            com.autonomousone.messages.utils.AppLockPreferences(context).isEnabled = checked
                            lockEnabled = checked
                        }
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Quiet hours: silence notifications during a daily window.
                val quietPrefs = remember {
                    com.autonomousone.messages.utils.QuietHoursPreferences(context)
                }
                var quietEnabled by remember { mutableStateOf(quietPrefs.enabled) }
                var quietStart by remember { mutableStateOf(quietPrefs.startHour) }
                var quietEnd by remember { mutableStateOf(quietPrefs.endHour) }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.quiet_hours_title),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = if (quietEnabled)
                                stringResource(R.string.quiet_hours_on_fmt, quietStart, quietEnd)
                            else
                                stringResource(R.string.quiet_hours_off),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = quietEnabled,
                        onCheckedChange = { checked ->
                            quietPrefs.enabled = checked
                            quietEnabled = checked
                        }
                    )
                }
                if (quietEnabled) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.quiet_hours_start),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        androidx.compose.material3.OutlinedTextField(
                            value = quietStart.toString(),
                            onValueChange = { v ->
                                v.toIntOrNull()?.let {
                                    quietStart = it
                                    quietPrefs.startHour = it
                                }
                            },
                            singleLine = true,
                            modifier = Modifier.width(70.dp)
                        )
                        Text(text = stringResource(R.string.quiet_hours_end), style = MaterialTheme.typography.bodyMedium)
                        androidx.compose.material3.OutlinedTextField(
                            value = quietEnd.toString(),
                            onValueChange = { v ->
                                v.toIntOrNull()?.let {
                                    quietEnd = it
                                    quietPrefs.endHour = it
                                }
                            },
                            singleLine = true,
                            modifier = Modifier.width(70.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Blocked numbers management
                var showBlocked by remember { mutableStateOf(false) }
                var blockedNumbers by remember {
                    mutableStateOf(setOf<String>())
                }
                val blocklistRepo = remember {
                    com.autonomousone.messages.repository.BlocklistRepository(context)
                }
                LaunchedEffect(showBlocked) {
                    if (showBlocked) blockedNumbers = blocklistRepo.getBlocked()
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.security_blocked_numbers),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.security_blocked_numbers_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = { showBlocked = true }) {
                        Text("Manage")
                    }
                }

                if (showBlocked) {
                    androidx.compose.material3.AlertDialog(
                        onDismissRequest = { showBlocked = false },
                        title = { Text(stringResource(R.string.blocked_title)) },
                        text = {
                            Column {
                                if (blockedNumbers.isEmpty()) {
                                    Text(stringResource(R.string.blocked_none_yet))
                                } else {
                                    blockedNumbers.sorted().forEach { number ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(number, style = MaterialTheme.typography.bodyMedium)
                                            TextButton(onClick = {
                                                blocklistRepo.unblock(number)
                                                blockedNumbers = blocklistRepo.getBlocked()
                                            }) { Text(stringResource(R.string.action_unblock)) }
                                        }
                                    }
                                }
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { showBlocked = false }) { Text(stringResource(R.string.action_done)) }
                        }
                    )
                }
            }

            SectionCard(title = stringResource(R.string.settings_section_app)) {
                InfoRow(label = stringResource(R.string.settings_version), value = BuildConfig.VERSION_NAME)
                Spacer(modifier = Modifier.height(8.dp))
                InfoRow(label = stringResource(R.string.settings_version_code), value = BuildConfig.VERSION_CODE.toString())
                Spacer(modifier = Modifier.height(8.dp))
                InfoRow(label = stringResource(R.string.settings_package), value = BuildConfig.APPLICATION_ID)
            }

            if (smsCapable) SectionCard(title = "Gateway") {
                // v3.4.6: the server is USER CONFIGURATION, not a build constant. This used to
                // print BuildConfig.GATEWAY_BACKEND_URL, i.e. a domain compiled into the APK —
                // which is exactly the value that could disagree with the one in use. It now
                // reports the single configured origin, or says it is not configured.
                val gatewayContext = LocalContext.current
                val gatewayPrefs = GatewayPreferences(gatewayContext)
                val origin = gatewayPrefs.gmwebServerOrigin
                InfoRow(
                    label = "GMweb server",
                    value = origin.ifBlank { "Not configured" }
                )

                // ADR-008 / STAGE-4: the same preference that was already resolved at gateway
                // start is exposed here. AUTO stays on polling until GMweb deploys /gateway/wake;
                // an explicit SOCKET choice tries the socket and falls back, with the reason shown
                // on the diagnostics card. The choice is read when the gateway service starts.
                var wakeMode by remember { mutableStateOf(gatewayPrefs.wakeMode) }
                var pinCurrent by remember { mutableStateOf(gatewayPrefs.wakePinCurrent) }
                var pinNext by remember { mutableStateOf(gatewayPrefs.wakePinNext) }
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "Wake source",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "How GMweb tells this phone that work is waiting.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(WakeMode.AUTO, WakeMode.POLLING, WakeMode.SOCKET).forEach { mode ->
                        FilterChip(
                            selected = wakeMode == mode,
                            onClick = {
                                wakeMode = mode
                                gatewayPrefs.wakeMode = mode
                                Toast.makeText(
                                    gatewayContext,
                                    "Wake mode: ${mode.name} — applies when the gateway restarts",
                                    Toast.LENGTH_SHORT
                                ).show()
                            },
                            label = { Text(mode.name) }
                        )
                    }
                }
                Text(
                    text = "AUTO (default) uses polling. SOCKET is for a GMweb server that has " +
                        "deployed /gateway/wake; until then it falls back to polling and says why.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                )

                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "Certificate pins (optional)",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Two sha256/… pins so certificate rotation cannot brick the bridge. " +
                        "Empty means unpinned, which the diagnostics card reports.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                val pinsValid = !WakeCertificatePins(pinCurrent, pinNext).invalidInput
                OutlinedTextField(
                    value = pinCurrent,
                    onValueChange = { pinCurrent = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Current pin") },
                    placeholder = { Text("sha256/…") },
                    isError = !pinsValid,
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = pinNext,
                    onValueChange = { pinNext = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Next pin") },
                    placeholder = { Text("sha256/…") },
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        gatewayPrefs.wakePinCurrent = pinCurrent
                        gatewayPrefs.wakePinNext = pinNext
                        Toast.makeText(
                            gatewayContext,
                            "Pins saved — applies when the gateway restarts",
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    enabled = pinsValid
                ) {
                    Text("Save pins")
                }

                // Stage 1.3: the main-thread stall watchdog is a developer diagnostic, not something
                // every release build should pay for. It stays available here, and the switch applies
                // at once — installing or stopping the probe thread needs no restart.
                var stallWatchdog by remember {
                    mutableStateOf(DiagnosticsPreferences(gatewayContext).stallWatchdogEnabled)
                }
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Main-thread stall watchdog",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Diagnostics, increases battery use",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = stallWatchdog,
                        onCheckedChange = { enabled ->
                            stallWatchdog = enabled
                            DiagnosticsPreferences(gatewayContext).stallWatchdogEnabled = enabled
                            if (enabled) {
                                MainThreadStallWatchdog.install()
                            } else {
                                MainThreadStallWatchdog.stop()
                            }
                        }
                    )
                }
            }
        }
    }
}

// ── v0.45 GOD AI settings (owner feedback) ────────────────────────────────────
//
// Three problems the owner reported with screenshots:
//  1. the server address was prefilled — now it is user-typed only (blank stays
//     blank, see AiSuggestionsProtocol.normalizeBaseUrl);
//  2. after saving, the token field looked empty — a stored token now renders as a
//     locked read-only masked field with explicit Change/Remove actions, and the
//     real token is never painted;
//  3. the test result was a confusing sentence under the buttons — now it is a
//     single status card with an icon and colour, fed by POST /api/v1/app/probe.
//
// No Persian text is hardcoded: every label comes from res/values(-fa).

private val AiSuccessColor = Color(0xFF2E7D32)
private val AiErrorColor = Color(0xFFC62828)
private val AiWarningColor = Color(0xFF9A6700)
private val AiNeutralColor = Color(0xFF546E7A)

private enum class AiProbeTone { SUCCESS, ERROR, WARNING, NEUTRAL }

private enum class AiUrlError { NONE, REQUIRED, INVALID }

private enum class AiSavedLine { NONE, TOKEN, SETTINGS }

@Composable
private fun GodAiSettingsSection() {
    val context = LocalContext.current
    val prefs = remember { AiSuggestionsPreferences(context) }
    val scope = rememberCoroutineScope()

    var enabled by remember { mutableStateOf(prefs.enabled) }
    var baseUrl by remember { mutableStateOf(prefs.baseUrl) }
    var hasToken by remember { mutableStateOf(prefs.hasToken) }
    // Write-only: this is only ever the NEW token the user is typing. The stored
    // token is never read into the UI and never shown.
    var tokenInput by remember { mutableStateOf("") }
    var tokenEditing by remember { mutableStateOf(false) }
    var urlError by remember { mutableStateOf(AiUrlError.NONE) }
    var tokenMissing by remember { mutableStateOf(false) }
    var savedLine by remember { mutableStateOf(AiSavedLine.NONE) }
    var probe by remember { mutableStateOf<AiProbeResult?>(null) }
    var probing by remember { mutableStateOf(false) }

    // ── v0.49: automatic live-inbound provisioning ──────────────────────────
    // The owner gets GOD AI suggestions but has never typed the Gateway webhook URL/secret,
    // so live inbound (and hide-from-web events) never reach GOD AI. After the GOD AI
    // settings are usable, ONE debounced background GET /api/v1/app/live-config fetches the
    // URL+secret and stores them through GatewayPreferences (secret Keystore-encrypted).
    // User consent and gateway enablement are NEVER changed here: when they are off the
    // banner says so instead. The secret is never rendered.
    var liveSync by remember { mutableStateOf<AiLiveSyncStatus?>(null) }
    var liveSyncing by remember { mutableStateOf(false) }
    var liveSyncTick by remember { mutableIntStateOf(0) }

    // The section opening while already configured is itself a provisioning trigger.
    LaunchedEffect(Unit) {
        if (prefs.isConfigured) liveSyncTick++
    }
    // ONE coalesced attempt per burst: open + Save + a successful Test can land together;
    // the 600 ms quiet window cancels the previous coroutine, so there is never a request storm.
    LaunchedEffect(liveSyncTick) {
        if (liveSyncTick == 0) return@LaunchedEffect
        delay(600)
        liveSyncing = true
        liveSync = AiLiveWebhookProvisioner.ensureProvisioned(context)
        liveSyncing = false
    }

    // ── v0.50: complete history sync ─────────────────────────────────────────
    // One foreground-only, resumable pass over the local SMS store. Leaving this
    // screen cancels the coroutine; the durable cursor resumes on the next run.
    // Local-only (OTP/bank) and hidden-from-web messages are filtered BEFORE any
    // upload (see HistoryUploader); nothing here renders a body or a phone.
    val historyPrefs = remember { HistorySyncPreferences(context) }
    val gatewayPrefs = remember { GatewayPreferences(context) }
    var historyState by remember { mutableStateOf(historyPrefs.state()) }
    var historyReadiness by remember {
        mutableStateOf<HistorySyncProtocol.Readiness?>(null)
    }
    var historyProgress by remember { mutableStateOf<HistorySyncProgress?>(null) }
    var historyRunning by remember { mutableStateOf(false) }
    var historyResult by remember { mutableStateOf<HistorySyncResult?>(null) }

    val startHistorySync: () -> Unit = {
        if (!historyRunning) {
            historyRunning = true
            historyResult = null
            scope.launch {
                val result = HistoryUploader.run(context) { progress ->
                    withContext(Dispatchers.Main) { historyProgress = progress }
                }
                historyState = historyPrefs.state()
                historyProgress = result.progress
                historyRunning = false
                historyResult = result
            }
        }
    }

    // Readiness and the one-time post-provisioning attempt. The webhook secret is
    // Keystore-encrypted, so both are evaluated off the main thread; the attempt
    // flag is consumed BEFORE the run so a failure can never loop automatically.
    LaunchedEffect(liveSync, liveSyncing) {
        if (liveSyncing) return@LaunchedEffect
        val readiness = withContext(Dispatchers.IO) {
            HistorySyncProtocol.uploadReadiness(
                hasConsent = gatewayPrefs.hasGatewayConsent,
                webhookUrl = gatewayPrefs.webhookUrl,
                webhookSecret = gatewayPrefs.webhookSecret,
            )
        }
        historyReadiness = readiness
        val status = liveSync ?: return@LaunchedEffect
        if (readiness != HistorySyncProtocol.Readiness.READY) return@LaunchedEffect
        if (historyState.autoAttempted) return@LaunchedEffect
        if (status != AiLiveSyncStatus.SYNCED && status != AiLiveSyncStatus.MANUAL_KEPT) {
            return@LaunchedEffect
        }
        historyState = historyPrefs.markAutoAttempted()
        startHistorySync()
    }

    val intro = stringResource(R.string.ai_suggestions_settings_intro)
    val toggleTitle = stringResource(R.string.ai_suggestions_settings_enable)
    val toggleHint = stringResource(R.string.ai_suggestions_settings_enable_hint)
    val urlLabel = stringResource(R.string.ai_suggestions_settings_base_url)
    val urlHint = stringResource(R.string.ai_suggestions_settings_base_url_hint)
    val urlPlaceholder = stringResource(R.string.ai_suggestions_settings_base_url_placeholder)
    val urlRequiredText = stringResource(R.string.ai_suggestions_settings_base_url_required)
    val urlInvalidText = stringResource(R.string.ai_suggestions_settings_invalid_url)
    val tokenLabel = stringResource(R.string.ai_suggestions_settings_token)
    val tokenHint = stringResource(R.string.ai_suggestions_settings_token_hint)
    val tokenMasked = stringResource(R.string.ai_suggestions_settings_token_masked)
    val tokenSavedText = stringResource(R.string.ai_suggestions_settings_token_saved)
    val tokenNewHint = stringResource(R.string.ai_suggestions_settings_token_new_hint)
    val tokenRequiredText = stringResource(R.string.ai_suggestions_settings_token_required)
    val tokenChange = stringResource(R.string.ai_suggestions_settings_token_change)
    val tokenRemove = stringResource(R.string.ai_suggestions_settings_token_remove)
    val tokenCancel = stringResource(R.string.ai_suggestions_settings_token_cancel)
    val saveLabel = stringResource(R.string.ai_suggestions_settings_save)
    val testLabel = stringResource(R.string.ai_suggestions_settings_test)
    val savedTokenText = stringResource(R.string.ai_suggestions_settings_token_saved_ack)
    val savedSettingsText = stringResource(R.string.ai_suggestions_settings_saved_ack)
    val testNote = stringResource(R.string.ai_suggestions_settings_test_note)

    val urlValid = AiSuggestionsProtocol.isHttpsBaseUrl(baseUrl)
    val tokenUnlocked = !hasToken || tokenEditing
    val configuredNow = enabled && hasToken && urlValid

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End
    ) {
        AiConfiguredStatusChip(ready = configuredNow)
    }
    Spacer(modifier = Modifier.height(10.dp))

    Text(
        text = intro,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(modifier = Modifier.height(12.dp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = toggleTitle,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = toggleHint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = enabled,
            onCheckedChange = { checked ->
                enabled = checked
                prefs.enabled = checked
                urlError = AiUrlError.NONE
                tokenMissing = false
                savedLine = AiSavedLine.NONE
                probe = null
            }
        )
    }

    Spacer(modifier = Modifier.height(12.dp))
    OutlinedTextField(
        value = baseUrl,
        onValueChange = {
            baseUrl = it
            urlError = AiUrlError.NONE
            savedLine = AiSavedLine.NONE
            probe = null
        },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        label = { Text(urlLabel) },
        placeholder = { Text(urlPlaceholder) },
        supportingText = {
            Text(
                when (urlError) {
                    AiUrlError.REQUIRED -> urlRequiredText
                    AiUrlError.INVALID -> urlInvalidText
                    AiUrlError.NONE -> urlHint
                }
            )
        },
        isError = urlError != AiUrlError.NONE
    )

    Spacer(modifier = Modifier.height(8.dp))
    if (hasToken && !tokenEditing) {
        // Saved state: a locked, read-only, fixed mask. The stored token is not even
        // read into composition (only prefs.hasToken, which does not decrypt).
        OutlinedTextField(
            value = tokenMasked,
            onValueChange = {},
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            readOnly = true,
            label = { Text(tokenLabel) },
            supportingText = { Text(tokenSavedText) },
            trailingIcon = {
                Icon(
                    imageVector = Icons.Filled.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        )
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = {
                tokenEditing = true
                tokenInput = ""
                tokenMissing = false
                savedLine = AiSavedLine.NONE
                probe = null
            }) { Text(tokenChange) }
            TextButton(onClick = {
                prefs.clearToken()
                hasToken = false
                tokenEditing = false
                tokenInput = ""
                tokenMissing = false
                savedLine = AiSavedLine.NONE
                probe = null
            }) { Text(tokenRemove) }
        }
    } else {
        OutlinedTextField(
            value = tokenInput,
            onValueChange = {
                tokenInput = it
                tokenMissing = false
                savedLine = AiSavedLine.NONE
                probe = null
            },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text(tokenLabel) },
            supportingText = {
                Text(
                    when {
                        tokenMissing -> tokenRequiredText
                        hasToken -> tokenNewHint
                        else -> tokenHint
                    }
                )
            },
            visualTransformation = PasswordVisualTransformation(),
            isError = tokenMissing
        )
        if (hasToken) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = {
                    tokenEditing = false
                    tokenInput = ""
                    tokenMissing = false
                }) { Text(tokenCancel) }
            }
        }
    }

    Spacer(modifier = Modifier.height(8.dp))
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Button(onClick = {
            val newToken = tokenInput.trim()
            // v0.45: a missing/invalid address never blocks saving the token or the
            // switch — Configured simply stays false and the inline hint says why.
            prefs.enabled = enabled
            prefs.baseUrl = baseUrl
            var tokenSavedNow = false
            if (tokenUnlocked && newToken.isNotEmpty()) {
                prefs.token = newToken
                hasToken = true
                tokenSavedNow = true
                tokenInput = ""
                tokenEditing = false
            } else if (tokenEditing) {
                // Empty new token = keep the stored token; back to the masked state.
                tokenEditing = false
                tokenInput = ""
            }
            urlError = when {
                baseUrl.isBlank() && enabled -> AiUrlError.REQUIRED
                baseUrl.isNotBlank() && !urlValid -> AiUrlError.INVALID
                else -> AiUrlError.NONE
            }
            tokenMissing = enabled && !hasToken && !tokenSavedNow
            savedLine = when {
                urlError != AiUrlError.NONE || tokenMissing -> AiSavedLine.NONE
                tokenSavedNow -> AiSavedLine.TOKEN
                else -> AiSavedLine.SETTINGS
            }
            probe = null
            // v0.49: a SUCCESSFUL save is one trigger of the debounced live-webhook sync.
            if (savedLine != AiSavedLine.NONE) liveSyncTick++
        }) {
            Text(saveLabel)
        }
        OutlinedButton(onClick = {
            savedLine = AiSavedLine.NONE
            urlError = AiUrlError.NONE
            tokenMissing = false
            val newToken = tokenInput.trim()
            // Persist first: the probe deliberately reads the STORED config on an IO
            // thread, never the compose state.
            prefs.enabled = enabled
            prefs.baseUrl = baseUrl
            if (tokenUnlocked && newToken.isNotEmpty()) {
                prefs.token = newToken
                hasToken = true
                tokenInput = ""
                tokenEditing = false
            }
            if (!urlValid || (!hasToken && newToken.isEmpty())) {
                probe = AiProbeResult.NotConfigured
            } else {
                probe = null
                probing = true
                scope.launch {
                    val result = AiSuggestionsClient.probe(context)
                    probing = false
                    probe = result
                    // v0.49: a working server + token also re-attempts the live-webhook sync.
                    if (result == AiProbeResult.Ok) liveSyncTick++
                }
            }
        }) {
            Text(testLabel)
        }
    }

    if (savedLine != AiSavedLine.NONE && urlError == AiUrlError.NONE && !tokenMissing) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Filled.CheckCircle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = if (savedLine == AiSavedLine.TOKEN) savedTokenText else savedSettingsText,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }

    AiProbeStatusBanner(result = probe, probing = probing)

    AiLiveSyncBanner(status = liveSync, syncing = liveSyncing)

    AiHistorySyncCard(
        readiness = historyReadiness,
        running = historyRunning,
        progress = historyProgress,
        result = historyResult,
        saved = historyState,
        onStart = startHistorySync,
    )

    Spacer(modifier = Modifier.height(6.dp))
    Text(
        text = testNote,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
    )
}

@Composable
private fun AiConfiguredStatusChip(ready: Boolean) {
    val text = stringResource(
        if (ready) R.string.ai_suggestions_settings_configured
        else R.string.ai_suggestions_settings_not_configured
    )
    Surface(
        shape = RoundedCornerShape(50),
        color = if (ready) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surfaceVariant
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = if (ready) Icons.Filled.CheckCircle else Icons.Filled.Info,
                contentDescription = null,
                tint = if (ready) MaterialTheme.colorScheme.onPrimaryContainer
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(14.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (ready) MaterialTheme.colorScheme.onPrimaryContainer
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun AiProbeStatusBanner(result: AiProbeResult?, probing: Boolean) {
    if (probing) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                strokeWidth = 2.dp
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.ai_suggestions_settings_test_running),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        return
    }
    if (result == null) return

    val tone: AiProbeTone
    val icon: ImageVector
    val label: String
    when (result) {
        AiProbeResult.Ok -> {
            tone = AiProbeTone.SUCCESS
            icon = Icons.Filled.CheckCircle
            label = stringResource(R.string.ai_suggestions_settings_test_ok)
        }
        AiProbeResult.Unauthorized -> {
            tone = AiProbeTone.ERROR
            icon = Icons.Filled.GppBad
            label = stringResource(R.string.ai_suggestions_settings_test_unauthorized)
        }
        AiProbeResult.NetworkError -> {
            tone = AiProbeTone.WARNING
            icon = Icons.Filled.CloudOff
            label = stringResource(R.string.ai_suggestions_settings_test_network)
        }
        AiProbeResult.ServerNotConfigured -> {
            tone = AiProbeTone.NEUTRAL
            icon = Icons.Filled.Info
            label = stringResource(R.string.ai_suggestions_settings_test_server_not_configured)
        }
        AiProbeResult.NotConfigured -> {
            tone = AiProbeTone.NEUTRAL
            icon = Icons.Filled.Info
            label = stringResource(R.string.ai_suggestions_settings_test_not_configured)
        }
        is AiProbeResult.Unexpected -> {
            tone = AiProbeTone.NEUTRAL
            icon = Icons.Filled.Info
            label = stringResource(
                R.string.ai_suggestions_settings_test_unexpected,
                result.status
            )
        }
    }

    AiStatusCard(tone = tone, icon = icon, label = label)
}

/**
 * v0.49 live-sync status line, mapped from one [AiLiveSyncStatus]:
 *  - SYNCED -> green «همگام‌سازی زنده فعال شد»;
 *  - GATEWAY_INACTIVE -> amber «برای همگام‌سازی زنده، Gateway را فعال کنید» (consent/enable is
 *    the user's decision; this screen never turns it on);
 *  - MANUAL_KEPT -> neutral: a hand-set webhook was left untouched;
 *  - UNAVAILABLE -> neutral: the server does not offer the route / unreachable, manual setup
 *    still works;
 *  - NOT_CONFIGURED -> no line (nothing was attempted).
 * Only a boolean is ever needed for the running state; no URL or secret is rendered.
 */
@Composable
private fun AiLiveSyncBanner(status: AiLiveSyncStatus?, syncing: Boolean) {
    if (syncing) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.ai_suggestions_live_sync_running),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        return
    }
    val current = status ?: return
    if (current == AiLiveSyncStatus.NOT_CONFIGURED) return

    val tone: AiProbeTone
    val icon: ImageVector
    val label: String
    when (current) {
        AiLiveSyncStatus.SYNCED -> {
            tone = AiProbeTone.SUCCESS
            icon = Icons.Filled.CheckCircle
            label = stringResource(R.string.ai_suggestions_live_sync_ok)
        }
        AiLiveSyncStatus.GATEWAY_INACTIVE -> {
            tone = AiProbeTone.WARNING
            icon = Icons.Filled.CloudOff
            label = stringResource(R.string.ai_suggestions_live_sync_gateway_off)
        }
        AiLiveSyncStatus.MANUAL_KEPT -> {
            tone = AiProbeTone.NEUTRAL
            icon = Icons.Filled.Info
            label = stringResource(R.string.ai_suggestions_live_sync_manual)
        }
        AiLiveSyncStatus.UNAVAILABLE -> {
            tone = AiProbeTone.NEUTRAL
            icon = Icons.Filled.Info
            label = stringResource(R.string.ai_suggestions_live_sync_unavailable)
        }
        AiLiveSyncStatus.NOT_CONFIGURED -> return
    }
    AiStatusCard(tone = tone, icon = icon, label = label)
}

/**
 * v0.50 complete-history sync card. ONE honest state at a time:
 *  - not ready -> actionable setup line (consent / webhook), and an upload can
 *    never start (the uploader re-checks fail-closed);
 *  - running -> indeterminate or percent progress plus counts;
 *  - finished -> counts (stored / duplicates / skipped) or a resumable message;
 *  - idle with durable progress -> the last saved state.
 *
 * Only counts are rendered: no message body, phone number or secret ever reaches
 * this UI, and nothing uploads in the background.
 */
@Composable
private fun AiHistorySyncCard(
    readiness: HistorySyncProtocol.Readiness?,
    running: Boolean,
    progress: HistorySyncProgress?,
    result: HistorySyncResult?,
    saved: HistorySyncState,
    onStart: () -> Unit,
) {
    Spacer(modifier = Modifier.height(14.dp))
    Text(
        text = stringResource(R.string.ai_history_sync_title),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface
    )
    Spacer(modifier = Modifier.height(4.dp))
    Text(
        text = stringResource(R.string.ai_history_sync_description),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    if (readiness != null && readiness != HistorySyncProtocol.Readiness.READY) {
        val label = when (readiness) {
            HistorySyncProtocol.Readiness.NO_CONSENT -> stringResource(R.string.ai_history_sync_no_consent)
            HistorySyncProtocol.Readiness.NO_WEBHOOK -> stringResource(R.string.ai_history_sync_no_webhook)
            HistorySyncProtocol.Readiness.INVALID_URL -> stringResource(R.string.ai_history_sync_invalid_url)
            HistorySyncProtocol.Readiness.READY -> ""
        }
        AiStatusCard(tone = AiProbeTone.WARNING, icon = Icons.Filled.CloudOff, label = label)
    }

    Spacer(modifier = Modifier.height(8.dp))
    OutlinedButton(onClick = onStart, enabled = !running) {
        Text(stringResource(R.string.ai_history_sync_button))
    }

    if (running) {
        val current = progress ?: HistorySyncProgress(
            processed = saved.processed,
            stored = saved.stored,
            duplicates = saved.duplicates,
            skipped = saved.skipped,
            invalid = saved.invalid,
            batches = saved.batches,
        )
        val percent = current.percent
        Spacer(modifier = Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.ai_history_sync_running),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (percent == null) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
        } else {
            LinearProgressIndicator(
                progress = { percent / 100f },
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
            )
        }
        if (current.total > 0L) {
            Text(
                text = stringResource(R.string.ai_history_sync_progress, current.processed, current.total),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
        Text(
            text = stringResource(
                R.string.ai_history_sync_counts,
                current.stored,
                current.duplicates,
                current.skipped
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp)
        )
        return
    }

    val finished = result
    if (finished != null) {
        when (finished.outcome) {
            HistorySyncOutcome.COMPLETED -> AiStatusCard(
                tone = AiProbeTone.SUCCESS,
                icon = Icons.Filled.CheckCircle,
                label = stringResource(
                    R.string.ai_history_sync_complete,
                    finished.progress.stored,
                    finished.progress.duplicates,
                    finished.progress.skipped
                )
            )
            HistorySyncOutcome.RESUME_LATER -> AiStatusCard(
                tone = AiProbeTone.WARNING,
                icon = Icons.Filled.CloudOff,
                label = stringResource(R.string.ai_history_sync_resume, finished.progress.processed)
            )
            HistorySyncOutcome.PROVIDER_UNAVAILABLE -> AiStatusCard(
                tone = AiProbeTone.ERROR,
                icon = Icons.Filled.Info,
                label = stringResource(R.string.ai_history_sync_provider)
            )
            HistorySyncOutcome.SERVER_REJECTED -> AiStatusCard(
                tone = AiProbeTone.ERROR,
                icon = Icons.Filled.GppBad,
                label = stringResource(R.string.ai_history_sync_server_rejected, finished.errorCode)
            )
            HistorySyncOutcome.NOT_READY -> AiStatusCard(
                tone = AiProbeTone.WARNING,
                icon = Icons.Filled.CloudOff,
                label = stringResource(R.string.ai_history_sync_no_webhook)
            )
        }
    } else if (saved.complete) {
        AiStatusCard(
            tone = AiProbeTone.SUCCESS,
            icon = Icons.Filled.CheckCircle,
            label = stringResource(
                R.string.ai_history_sync_complete,
                saved.stored,
                saved.duplicates,
                saved.skipped
            )
        )
    } else if (saved.processed > 0L) {
        AiStatusCard(
            tone = AiProbeTone.NEUTRAL,
            icon = Icons.Filled.Info,
            label = stringResource(R.string.ai_history_sync_resume, saved.processed)
        )
    }

    Spacer(modifier = Modifier.height(4.dp))
    Text(
        text = stringResource(R.string.ai_history_sync_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
    )
}

/** Shared one-line status card for the GOD AI settings section (probe result + live sync). */
@Composable
private fun AiStatusCard(tone: AiProbeTone, icon: ImageVector, label: String) {
    val accent = when (tone) {
        AiProbeTone.SUCCESS -> AiSuccessColor
        AiProbeTone.ERROR -> AiErrorColor
        AiProbeTone.WARNING -> AiWarningColor
        AiProbeTone.NEUTRAL -> AiNeutralColor
    }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
        shape = RoundedCornerShape(12.dp),
        color = accent.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(12.dp))
            content()
        }
    }
}

@Composable
private fun StatusRow(
    label: String,
    isOk: Boolean,
    okText: String,
    notOkText: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Surface(
            shape = MaterialTheme.shapes.small,
            color = if (isOk) Color(0xFF2E7D32) else Color(0xFFC62828)
        ) {
            Text(
                text = if (isOk) okText else notOkText,
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
            )
        }
    }
}

@Composable
private fun InfoRow(
    label: String,
    value: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/**
 * Bulk-delete picker: choose a date + time and whether to delete everything
 * BEFORE or AFTER that instant. Deletion covers SMS and MMS.
 */
@Composable
private fun DeleteByPeriodDialog(
    onDismiss: () -> Unit,
    onConfirm: (cutoffMillis: Long, before: Boolean) -> Unit
) {
    val context = LocalContext.current
    val calendar = remember { java.util.Calendar.getInstance() }

    var before by remember { mutableStateOf(true) }
    var pickedDate by remember { mutableStateOf<Long?>(null) }
    var pickedHour by remember { mutableIntStateOf(0) }
    var pickedMinute by remember { mutableIntStateOf(0) }

    val cutoffMillis: Long? = pickedDate?.let { date ->
        java.util.Calendar.getInstance().apply {
            timeInMillis = date
            set(java.util.Calendar.HOUR_OF_DAY, pickedHour)
            set(java.util.Calendar.MINUTE, pickedMinute)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    val dateLabel = pickedDate?.let {
        com.autonomousone.messages.utils.formatDate(it, "yyyy/MM/dd")
    } ?: "Pick date"

    val timeLabel = "%02d:%02d".format(pickedHour, pickedMinute)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete messages by period") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // Direction toggle
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = { before = true },
                        colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
                            containerColor = if (before) MaterialTheme.colorScheme.errorContainer
                            else Color.Transparent
                        )
                    ) { Text("Before", color = MaterialTheme.colorScheme.error) }

                    OutlinedButton(
                        onClick = { before = false },
                        colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
                            containerColor = if (!before) MaterialTheme.colorScheme.errorContainer
                            else Color.Transparent
                        )
                    ) { Text("After", color = MaterialTheme.colorScheme.error) }
                }

                Text(
                    text = if (before) "Deletes messages sent up to and including the chosen moment."
                    else "Deletes messages sent from the chosen moment onwards.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                // Date & time pickers (platform dialogs — locale aware)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = {
                        android.app.DatePickerDialog(
                            context,
                            { _, y, m, d ->
                                calendar.set(y, m, d)
                                pickedDate = calendar.timeInMillis
                            },
                            calendar.get(java.util.Calendar.YEAR),
                            calendar.get(java.util.Calendar.MONTH),
                            calendar.get(java.util.Calendar.DAY_OF_MONTH)
                        ).show()
                    }) { Text(dateLabel) }

                    OutlinedButton(onClick = {
                        android.app.TimePickerDialog(
                            context,
                            { _, h, min ->
                                pickedHour = h
                                pickedMinute = min
                            },
                            pickedHour, pickedMinute, true
                        ).show()
                    }) { Text(timeLabel) }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = cutoffMillis != null,
                onClick = { cutoffMillis?.let { onConfirm(it, before) } }
            ) { Text("Delete", color = MaterialTheme.colorScheme.onError) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}


/**
 * Live progress / result / share affordance for one Data-tools operation.
 *
 * The progress numbers are the whole point of this block: the user asked to see
 * that a 50k-message backup is actually moving (rows written, bytes copied),
 * not just a static "Working…" label.
 */
@Composable
private fun DataTransferStatusBlock(
    operation: DataTransferOperation,
    state: DataToolsState,
    onCancel: () -> Unit,
    onShareExport: ((PendingExport) -> Unit)? = null
) {
    val progress = state.progress?.takeIf { it.operation == operation }
    val result = state.lastResult?.takeIf { it.operation == operation }
    val pendingExport = state.pendingExport?.takeIf { operation == DataTransferOperation.EXPORT }
    if (progress == null && result == null && pendingExport == null) return

    Column(modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
        if (progress != null) {
            Text(
                text = stringResource(progressLabelRes(progress)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(4.dp))
            val fraction = progressFraction(progress)
            if (fraction == null) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth()
                )
            }
            val detail = progressDetailText(progress)
            if (detail != null) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (operation != DataTransferOperation.DELETE) {
                TextButton(onClick = onCancel, contentPadding = PaddingValues(0.dp)) {
                    Text(stringResource(R.string.data_cancel))
                }
            }
        }
        if (result != null) {
            Text(
                text = result.message,
                style = MaterialTheme.typography.bodySmall,
                color = if (result.isError) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.primary
                }
            )
        }
        if (pendingExport != null && onShareExport != null) {
            TextButton(
                onClick = { onShareExport(pendingExport) },
                contentPadding = PaddingValues(0.dp)
            ) {
                Text(stringResource(R.string.data_share_export))
            }
        }
    }
}

@Composable
private fun progressDetailText(progress: DataTransferProgress): String? {
    val context = LocalContext.current
    return when {
        progress.phase == DataTransferPhase.SAVING && progress.bytesTotal > 0L -> stringResource(
            R.string.data_progress_bytes_fmt,
            Formatter.formatFileSize(context, progress.bytesDone).toString(),
            Formatter.formatFileSize(context, progress.bytesTotal).toString()
        )

        progress.total > 0 -> {
            val percent = ((progress.done.toLong() * 100L) / progress.total.toLong())
                .toInt()
                .coerceIn(0, 100)
            stringResource(
                R.string.data_progress_count_fmt,
                formatCount(progress.done),
                formatCount(progress.total),
                percent
            )
        }

        progress.done > 0 -> formatCount(progress.done)

        else -> null
    }
}

private fun progressLabelRes(progress: DataTransferProgress): Int =
    when (progress.operation) {
        DataTransferOperation.BACKUP -> when (progress.phase) {
            DataTransferPhase.COUNTING -> R.string.data_progress_counting
            DataTransferPhase.WRITING -> R.string.data_progress_backup_writing
            DataTransferPhase.SAVING -> R.string.data_progress_saving
            else -> R.string.settings_working
        }

        DataTransferOperation.EXPORT -> when (progress.phase) {
            DataTransferPhase.COUNTING -> R.string.data_progress_counting
            DataTransferPhase.WRITING -> R.string.data_progress_export_writing
            DataTransferPhase.SAVING -> R.string.data_progress_saving
            else -> R.string.settings_working
        }

        DataTransferOperation.RESTORE -> R.string.data_progress_restoring
        DataTransferOperation.DELETE -> R.string.data_progress_deleting
    }

private fun progressFraction(progress: DataTransferProgress): Float? {
    val fraction = when {
        progress.phase == DataTransferPhase.SAVING && progress.bytesTotal > 0L ->
            progress.bytesDone.toDouble() / progress.bytesTotal.toDouble()

        progress.total > 0 ->
            progress.done.toDouble() / progress.total.toDouble()

        else -> return null
    }
    return fraction.toFloat().coerceIn(0f, 1f)
}

private fun formatCount(value: Int): String =
    NumberFormat.getIntegerInstance().format(value.toLong())

private fun shareExportedChats(
    context: android.content.Context,
    pending: PendingExport,
    title: String
) {
    val share = Intent(Intent.ACTION_SEND).apply {
        type = "application/json"
        putExtra(Intent.EXTRA_STREAM, pending.uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        context.startActivity(Intent.createChooser(share, title))
    } catch (e: Exception) {
        Toast.makeText(context, R.string.data_export_share_failed, Toast.LENGTH_SHORT).show()
    }
}
