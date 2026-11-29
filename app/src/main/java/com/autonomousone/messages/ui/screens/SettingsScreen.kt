package com.autonomousone.messages.ui.screens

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
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    hasPermission: Boolean,
    isDefaultSmsApp: Boolean,
    onRequestPermissions: () -> Unit,
    onRequestDefaultApp: () -> Unit,
    navController: NavController
) {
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
            SectionCard(title = stringResource(R.string.settings_section_sms)) {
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
                            "Pair the web app by scanning its QR code",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text("›", style = MaterialTheme.typography.titleLarge)
                }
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

            SectionCard(title = stringResource(R.string.settings_section_quick_replies)) {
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

            // ── v0.44: GOD AI reply suggestions ───────────────────────────────
            // Additive to the /cN quick replies. This is the ONLY place the feature
            // is configured; the conversation row appears only when this says
            // "configured". The token is write-only in the UI (never re-displayed),
            // stored encrypted by AiSuggestionsPreferences and never logged.
            SectionCard(title = stringResource(R.string.ai_suggestions_section_title)) {
                val aiContext = LocalContext.current
                val aiPrefs = remember { AiSuggestionsPreferences(aiContext) }
                val aiScope = rememberCoroutineScope()

                var aiEnabled by remember { mutableStateOf(aiPrefs.enabled) }
                var aiBaseUrl by remember { mutableStateOf(aiPrefs.baseUrl) }
                // Write-only field: an existing stored token is never shown back.
                var aiToken by remember { mutableStateOf("") }
                var aiHasToken by remember { mutableStateOf(aiPrefs.hasToken) }
                var aiStatus by remember { mutableStateOf("") }

                val aiIntro = stringResource(R.string.ai_suggestions_settings_intro)
                val aiToggleTitle = stringResource(R.string.ai_suggestions_settings_enable)
                val aiToggleHint = stringResource(R.string.ai_suggestions_settings_enable_hint)
                val aiUrlLabel = stringResource(R.string.ai_suggestions_settings_base_url)
                val aiUrlHint = stringResource(R.string.ai_suggestions_settings_base_url_hint)
                val aiTokenLabel = stringResource(R.string.ai_suggestions_settings_token)
                val aiTokenHint = stringResource(R.string.ai_suggestions_settings_token_hint)
                val aiTokenSaved = stringResource(R.string.ai_suggestions_settings_token_saved)
                val aiSaveLabel = stringResource(R.string.ai_suggestions_settings_save)
                val aiTestLabel = stringResource(R.string.ai_suggestions_settings_test)
                val aiInvalidUrl = stringResource(R.string.ai_suggestions_settings_invalid_url)
                val aiSaved = stringResource(R.string.ai_suggestions_settings_saved)
                val aiConfiguredText = stringResource(R.string.ai_suggestions_settings_configured)
                val aiNotConfiguredText = stringResource(R.string.ai_suggestions_settings_not_configured)
                val aiTestRunning = stringResource(R.string.ai_suggestions_settings_test_running)
                val aiTestOk = stringResource(R.string.ai_suggestions_settings_test_ok)
                val aiTestUnauthorized = stringResource(R.string.ai_suggestions_settings_test_unauthorized)
                val aiTestNotConfigured = stringResource(R.string.ai_suggestions_settings_test_not_configured)
                val aiTestNetwork = stringResource(R.string.ai_suggestions_settings_test_network)
                val aiTestUnexpectedFmt = stringResource(R.string.ai_suggestions_settings_test_unexpected)
                val aiTestNote = stringResource(R.string.ai_suggestions_settings_test_note)

                Text(
                    text = aiIntro,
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
                            text = aiToggleTitle,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = aiToggleHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = aiEnabled,
                        onCheckedChange = { checked ->
                            aiEnabled = checked
                            aiPrefs.enabled = checked
                            aiStatus = ""
                        }
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))
                OutlinedTextField(
                    value = aiBaseUrl,
                    onValueChange = { aiBaseUrl = it; aiStatus = "" },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(aiUrlLabel) },
                    supportingText = { Text(aiUrlHint) },
                    isError = aiBaseUrl.isNotBlank() &&
                        !AiSuggestionsProtocol.isHttpsBaseUrl(aiBaseUrl)
                )

                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = aiToken,
                    onValueChange = { aiToken = it; aiStatus = "" },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(aiTokenLabel) },
                    supportingText = { Text(if (aiHasToken) aiTokenSaved else aiTokenHint) },
                    visualTransformation = PasswordVisualTransformation()
                )

                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(onClick = {
                        if (!AiSuggestionsProtocol.isHttpsBaseUrl(aiBaseUrl)) {
                            aiStatus = aiInvalidUrl
                        } else {
                            aiPrefs.enabled = aiEnabled
                            aiPrefs.baseUrl = aiBaseUrl
                            if (aiToken.isNotBlank()) {
                                aiPrefs.token = aiToken
                                aiToken = ""
                                aiHasToken = true
                            }
                            aiStatus = ""
                            Toast.makeText(aiContext, aiSaved, Toast.LENGTH_SHORT).show()
                        }
                    }) {
                        Text(aiSaveLabel)
                    }
                    OutlinedButton(onClick = {
                        val tokenPresent = aiHasToken || aiToken.isNotBlank()
                        if (!AiSuggestionsProtocol.isHttpsBaseUrl(aiBaseUrl) || !tokenPresent) {
                            aiStatus = aiTestNotConfigured
                        } else {
                            // Persist first: the probe deliberately reads the STORED
                            // config on an IO thread (never the UI state).
                            aiPrefs.enabled = aiEnabled
                            aiPrefs.baseUrl = aiBaseUrl
                            if (aiToken.isNotBlank()) {
                                aiPrefs.token = aiToken
                                aiToken = ""
                                aiHasToken = true
                            }
                            aiStatus = aiTestRunning
                            aiScope.launch {
                                aiStatus = when (val probe = AiSuggestionsClient.probe(aiContext)) {
                                    AiSuggestionsClient.ProbeResult.Ok -> aiTestOk
                                    AiSuggestionsClient.ProbeResult.Unauthorized -> aiTestUnauthorized
                                    AiSuggestionsClient.ProbeResult.NotConfigured -> aiTestNotConfigured
                                    AiSuggestionsClient.ProbeResult.NetworkError -> aiTestNetwork
                                    is AiSuggestionsClient.ProbeResult.Unexpected ->
                                        aiTestUnexpectedFmt.format(probe.status)
                                }
                            }
                        }
                    }) {
                        Text(aiTestLabel)
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
                // Reflects the local edits immediately; a device reload re-reads prefs.
                val configuredNow = aiEnabled &&
                    (aiHasToken || aiToken.isNotBlank()) &&
                    AiSuggestionsProtocol.isHttpsBaseUrl(aiBaseUrl)
                Text(
                    text = if (configuredNow) aiConfiguredText else aiNotConfiguredText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (configuredNow) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (aiStatus.isNotBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = aiStatus,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = aiTestNote,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                )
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

            SectionCard(title = "Gateway") {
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
