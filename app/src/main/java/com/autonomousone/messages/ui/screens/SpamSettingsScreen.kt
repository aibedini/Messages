package com.autonomousone.messages.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.autonomousone.messages.R
import com.autonomousone.messages.classification.ClassificationBackfillWorker
import com.autonomousone.messages.messaging.SpamFilterLevel
import com.autonomousone.messages.messaging.SpamFilterSettings
import com.autonomousone.messages.messaging.SpamLearningStore
import com.autonomousone.messages.messaging.SpamRuleType
import com.autonomousone.messages.messaging.needsValue
import com.autonomousone.messages.repository.ClassificationRepository
import kotlinx.coroutines.launch

/**
 * Local spam controls, inspired by BlackSMS's four-stage model but adapted to this app:
 * level → custom manual rules → learned senders → reversible Spam folder. It never deletes.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpamSettingsScreen(navController: NavController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = remember { SpamFilterSettings(context) }
    val snackbar = remember { SnackbarHostState() }

    var level by remember { mutableStateOf(settings.level()) }
    var rules by remember { mutableStateOf(settings.rules()) }
    var learnedCount by remember {
        mutableStateOf(SpamLearningStore(context).senders().size)
    }
    var showAddRule by remember { mutableStateOf(false) }
    var showRescan by remember { mutableStateOf(false) }
    val learningClearedMessage = stringResource(R.string.spam_learning_cleared)
    val rescanStartedMessage = stringResource(R.string.spam_rescan_started)
    val rescanFailedMessage = stringResource(R.string.spam_rescan_failed)

    val levelDescription = when (level) {
        SpamFilterLevel.OFF -> stringResource(R.string.spam_level_off_desc)
        SpamFilterLevel.NORMAL -> stringResource(R.string.spam_level_normal_desc)
        SpamFilterLevel.STRICT -> stringResource(R.string.spam_level_strict_desc)
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.spam_settings_title)) },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back")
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
            Text(
                text = stringResource(R.string.spam_settings_intro),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            SpamSection(title = stringResource(R.string.spam_level_title)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SpamFilterLevel.entries.forEach { candidate ->
                        FilterChip(
                            selected = level == candidate,
                            onClick = {
                                level = candidate
                                settings.setLevel(candidate)
                            },
                            label = { Text(candidate.label()) },
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = levelDescription,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            SpamSection(title = stringResource(R.string.spam_rules_title)) {
                if (rules.isEmpty()) {
                    Text(
                        text = stringResource(R.string.spam_rules_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    rules.forEach { rule ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = rule.type.label(),
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.SemiBold
                                )
                                if (rule.value.isNotBlank()) {
                                    Text(
                                        text = rule.value,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            IconButton(
                                onClick = {
                                    settings.deleteRule(rule.id)
                                    rules = settings.rules()
                                }
                            ) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = stringResource(R.string.spam_rule_delete),
                                    tint = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Button(onClick = { showAddRule = true }) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.size(6.dp))
                    Text(stringResource(R.string.spam_rule_add))
                }
            }

            SpamSection(title = stringResource(R.string.spam_learning_title)) {
                Text(
                    text = stringResource(R.string.spam_learning_count, learnedCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        SpamLearningStore(context).clear()
                        learnedCount = 0
                        scope.launch {
                            snackbar.showSnackbar(learningClearedMessage)
                        }
                    }
                ) {
                    Text(stringResource(R.string.spam_learning_clear))
                }
            }

            SpamSection(title = stringResource(R.string.spam_rescan_title)) {
                Text(
                    text = stringResource(R.string.spam_rescan_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = { showRescan = true }) {
                    Text(stringResource(R.string.spam_rescan_title))
                }
            }

            Text(
                text = stringResource(R.string.spam_settings_footer),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(16.dp))
        }
    }

    if (showAddRule) {
        AddSpamRuleDialog(
            onDismiss = { showAddRule = false },
            onSave = { type, value ->
                val added = settings.addRule(type, value)
                if (added != null) {
                    rules = settings.rules()
                    showAddRule = false
                }
            }
        )
    }

    if (showRescan) {
        AlertDialog(
            onDismissRequest = { showRescan = false },
            title = { Text(stringResource(R.string.spam_rescan_title)) },
            text = { Text(stringResource(R.string.spam_rescan_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRescan = false
                        scope.launch {
                            val ok = ClassificationRepository(context).clearClassificationsForRescan()
                            if (ok) {
                                ClassificationBackfillWorker.reindex(context)
                                snackbar.showSnackbar(rescanStartedMessage)
                            } else {
                                snackbar.showSnackbar(rescanFailedMessage)
                            }
                        }
                    }
                ) { Text(stringResource(R.string.spam_rescan_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { showRescan = false }) {
                    Text(stringResource(R.string.spam_rule_cancel))
                }
            }
        )
    }
}

@Composable
private fun SpamSection(
    title: String,
    content: @Composable () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        )
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(8.dp))
            content()
        }
    }
}

@Composable
private fun AddSpamRuleDialog(
    onDismiss: () -> Unit,
    onSave: (SpamRuleType, String) -> Unit,
) {
    var type by remember { mutableStateOf(SpamRuleType.KEYWORD) }
    var value by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    val needsValue = type.needsValue
    val invalid = needsValue && value.isBlank()
    val requiredMessage = stringResource(R.string.spam_rule_needs_value)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.spam_rule_add)) },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.spam_rule_type),
                    style = MaterialTheme.typography.labelLarge
                )
                Spacer(Modifier.height(4.dp))
                OutlinedButton(onClick = { menuOpen = true }) {
                    Text(type.label())
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    SpamRuleType.entries.forEach { candidate ->
                        DropdownMenuItem(
                            text = { Text(candidate.label()) },
                            onClick = {
                                type = candidate
                                error = null
                                menuOpen = false
                            }
                        )
                    }
                }
                if (needsValue) {
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = value,
                        onValueChange = {
                            value = it.take(200)
                            error = null
                        },
                        label = { Text(stringResource(R.string.spam_rule_value)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (error != null) {
                    Spacer(Modifier.height(6.dp))
                    Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (invalid) {
                        error = requiredMessage
                    } else {
                        onSave(type, value)
                    }
                }
            ) { Text(stringResource(R.string.spam_rule_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.spam_rule_cancel))
            }
        }
    )
}

@Composable
private fun SpamFilterLevel.label(): String = stringResource(
    when (this) {
        SpamFilterLevel.OFF -> R.string.spam_level_off
        SpamFilterLevel.NORMAL -> R.string.spam_level_normal
        SpamFilterLevel.STRICT -> R.string.spam_level_strict
    }
)

@Composable
private fun SpamRuleType.label(): String = stringResource(
    when (this) {
        SpamRuleType.SENDER_CONTAINS -> R.string.spam_rule_sender_contains
        SpamRuleType.SHORT_CODE -> R.string.spam_rule_short_code
        SpamRuleType.KEYWORD -> R.string.spam_rule_keyword
        SpamRuleType.PHRASE -> R.string.spam_rule_phrase
        SpamRuleType.HAS_LINK -> R.string.spam_rule_has_link
        SpamRuleType.REGEX -> R.string.spam_rule_regex
    }
)
