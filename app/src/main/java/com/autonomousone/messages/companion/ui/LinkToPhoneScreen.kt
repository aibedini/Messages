package com.autonomousone.messages.companion.ui

import android.app.Activity
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import com.autonomousone.messages.R
import com.autonomousone.messages.companion.LinkBlocker
import com.autonomousone.messages.companion.pairing.PairingFailure
import com.autonomousone.messages.navigation.Screen
import com.autonomousone.messages.ui.screens.StepRow
import com.autonomousone.messages.utils.BatteryExemption
import com.autonomousone.messages.utils.formatDate
import kotlinx.coroutines.delay

/** The tablet's side of linking: show a code to the phone, then the link and how to end it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LinkToPhoneScreen(navController: NavController) {
    val context = LocalContext.current
    val app = context.applicationContext
    val viewModel = viewModel { LinkToPhoneViewModel(AndroidLinkActions(app)) }
    val state by viewModel.state.collectAsState()

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }
    // Leaving the screen gives up the attempt; a rotation keeps it.
    DisposableEffect(viewModel) {
        viewModel.onShown()
        onDispose { if ((context as? Activity)?.isChangingConfigurations != true) viewModel.onLeft() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.link_title)) },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.link_back),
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
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                when (val current = state) {
                    LinkUiState.Loading -> CircularProgressIndicator()
                    is LinkUiState.Setup -> Setup(current, viewModel)
                    is LinkUiState.Blocked -> Blocked(current, viewModel) { route ->
                        navController.navigate(route)
                    }
                    is LinkUiState.Working -> {
                        Progress(if (current.verifying) R.string.link_verifying else R.string.link_preparing)
                        if (!current.verifying) Cancel(viewModel)
                    }
                    is LinkUiState.Code -> PairingCode(current, viewModel)
                    is LinkUiState.Linked -> Linked(current, viewModel)
                    is LinkUiState.Unlinking -> if (current.failed) {
                        ErrorText(stringResource(R.string.link_unlink_failed))
                        Button(onClick = viewModel::retryUnlink, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.action_retry))
                        }
                    } else {
                        Progress(R.string.link_unlinking)
                    }
                }
            }
        }
    }
}

@Composable
private fun Setup(state: LinkUiState.Setup, viewModel: LinkToPhoneViewModel) {
    Text(stringResource(R.string.link_intro), style = MaterialTheme.typography.bodyMedium)
    OutlinedTextField(
        value = viewModel.address,
        onValueChange = viewModel::onAddressChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.link_server_address)) },
        placeholder = { Text("https://example.com") },
        textStyle = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Ltr),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        singleLine = true,
    )
    state.failure?.let { ErrorText(stringResource(failureText(it))) }
    Button(
        onClick = viewModel::start,
        enabled = viewModel.address.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            stringResource(
                if (state.failure == PairingFailure.EXPIRED) R.string.link_new_code else R.string.link_show_code,
            ),
        )
    }
}

@Composable
private fun Blocked(state: LinkUiState.Blocked, viewModel: LinkToPhoneViewModel, onOpen: (String) -> Unit) {
    val gatewayOn = state.reason == LinkBlocker.GATEWAY_ON
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(if (gatewayOn) R.string.link_blocked_gateway else R.string.link_blocked_primary),
                style = MaterialTheme.typography.bodyMedium,
            )
            if (gatewayOn) {
                Text(
                    stringResource(R.string.link_gateway_stops),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (state.turnOffFailed) ErrorText(stringResource(R.string.link_gateway_off_failed))
                Button(
                    onClick = viewModel::turnGatewayOff,
                    enabled = !state.turningOff,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        stringResource(
                            if (state.turningOff) R.string.link_turning_off else R.string.link_gateway_turn_off,
                        ),
                    )
                }
            }
            // The primary is unlinked on the linked devices screen, not on the gateway's.
            FilledTonalButton(
                onClick = { onOpen(if (gatewayOn) Screen.Gateway.route else Screen.LinkedDevices.route) },
                enabled = !state.turningOff,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(if (gatewayOn) R.string.link_open_gateway else R.string.link_open_devices))
            }
        }
    }
}

@Composable
private fun PairingCode(state: LinkUiState.Code, viewModel: LinkToPhoneViewModel) {
    KeepScreenOn()
    val now by produceState(System.currentTimeMillis(), state.expiresAt) {
        while (true) {
            delay(500)
            value = System.currentTimeMillis()
        }
    }
    QrImage(state.qrText)
    val spelled = stringResource(R.string.link_code_description, state.code.toList().joinToString(" "))
    Text(
        text = state.code.chunked(5).joinToString(" "),
        style = MaterialTheme.typography.displaySmall.copy(
            fontFamily = FontFamily.Monospace,
            textDirection = TextDirection.Ltr,
        ),
        textAlign = TextAlign.Center,
        modifier = Modifier.semantics { contentDescription = spelled },
    )
    Text(
        stringResource(R.string.link_expires_in, countdown(state.expiresAt, now)),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(R.string.link_step_open, R.string.link_step_linked_devices, R.string.link_step_scan)
            .forEachIndexed { index, step ->
                StepRow(step = index + 1, text = stringResource(step), number = "%d".format(index + 1))
            }
    }
    FilledTonalButton(onClick = viewModel::start, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.link_new_code))
    }
    Cancel(viewModel)
}

/** Dark on white in every theme, with the four-module quiet zone scanners expect. */
@Composable
private fun QrImage(text: String) {
    val code = remember(text) { QrEncoder.encode(text) }
    val description = stringResource(R.string.link_qr_description)
    Canvas(
        Modifier
            .widthIn(max = 280.dp)
            .fillMaxWidth()
            .aspectRatio(1f)
            .background(Color.White)
            .semantics { contentDescription = description },
    ) {
        // Whole pixels per module, so no seams appear between neighbours.
        val cell = (size.width.toInt() / (code.size + 2 * QUIET_ZONE)).toFloat()
        val origin = (size.width - cell * code.size) / 2
        for (y in 0 until code.size) for (x in 0 until code.size) {
            if (code[x, y]) {
                drawRect(Color.Black, Offset(origin + x * cell, origin + y * cell), Size(cell, cell))
            }
        }
    }
}

private const val QUIET_ZONE = 4

@Composable
private fun KeepScreenOn() {
    val window = LocalActivity.current?.window
    DisposableEffect(window) {
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
}

@Composable
private fun Linked(state: LinkUiState.Linked, viewModel: LinkToPhoneViewModel) {
    var confirm by rememberSaveable { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.link_linked_title), fontWeight = FontWeight.Bold)
            state.server?.let { Labelled(R.string.link_server, it, TextDirection.Ltr) }
            state.since?.let {
                Labelled(R.string.link_since, formatDate(it, "d MMMM yyyy"), TextDirection.Content)
            }
        }
    }
    if (state.batteryRestricted) {
        val context = LocalContext.current
        Text(stringResource(R.string.link_battery_late), style = MaterialTheme.typography.bodyMedium)
        FilledTonalButton(
            // Some systems have no such screen; the line above still says what to expect.
            onClick = { runCatching { context.startActivity(BatteryExemption.requestIntent(context)) } },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.link_battery_allow)) }
    }
    if (state.unlinkFailed) {
        ErrorText(stringResource(R.string.link_unlink_failed))
        Button(onClick = viewModel::unlink, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.action_retry))
        }
    }
    OutlinedButton(
        onClick = { confirm = true },
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(R.string.link_unlink)) }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(R.string.link_unlink_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.link_unlink_message))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    viewModel.unlink()
                }) { Text(stringResource(R.string.link_unlink_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

/** Label above value, so neither is squeezed at large font sizes. */
@Composable
private fun Labelled(label: Int, value: String, direction: TextDirection) {
    Column(Modifier.semantics(mergeDescendants = true) {}) {
        Text(
            stringResource(label),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(value, style = MaterialTheme.typography.bodyLarge.copy(textDirection = direction))
    }
}

@Composable
private fun Progress(label: Int) {
    CircularProgressIndicator()
    Text(
        stringResource(label),
        textAlign = TextAlign.Center,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun Cancel(viewModel: LinkToPhoneViewModel) {
    TextButton(onClick = viewModel::cancel) { Text(stringResource(R.string.action_cancel)) }
}

@Composable
private fun ErrorText(text: String) {
    Text(
        text,
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
    )
}

private fun failureText(failure: PairingFailure): Int = when (failure) {
    PairingFailure.BAD_ADDRESS -> R.string.link_error_address
    PairingFailure.PHONE_NOT_SET_UP -> R.string.link_error_phone
    PairingFailure.EXPIRED -> R.string.link_error_expired
    PairingFailure.NETWORK -> R.string.link_error_network
    PairingFailure.SERVER -> R.string.link_error_server
    PairingFailure.TAMPERED, PairingFailure.CERTIFICATE -> R.string.link_error_security
    PairingFailure.STORAGE -> R.string.link_error_storage
    // Shown as their own states, never as a message here.
    PairingFailure.ALREADY_LINKED, PairingFailure.PRIMARY_ENROLLED, PairingFailure.GATEWAY_ON ->
        R.string.link_error_server
}
