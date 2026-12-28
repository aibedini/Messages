package com.autonomousone.messages.companion.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.autonomousone.messages.R
import com.autonomousone.messages.companion.send.PhoneLine

/** Which SIM of which device sends the reply: the chip says it, the menu changes it. */
@Composable
fun LinePicker(
    options: List<LineOption>,
    selected: LineTarget,
    onPick: (LineTarget) -> Unit,
    modifier: Modifier = Modifier,
) {
    var open by remember { mutableStateOf(false) }
    val label = lineLabel(selected)
    val description = stringResource(R.string.phone_line_picker_cd, label)
    Box(modifier.padding(start = 12.dp)) {
        AssistChip(
            onClick = { open = true },
            label = { Text(label, style = MaterialTheme.typography.labelMedium) },
            trailingIcon = { Icon(Icons.Default.ArrowDropDown, contentDescription = null, Modifier.size(16.dp)) },
            modifier = Modifier.semantics { contentDescription = description },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(lineLabel(option.target))
                            option.disabled?.let {
                                Text(
                                    stringResource(disabledReason(it)),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    },
                    trailingIcon = if (option.target == selected) {
                        { Icon(Icons.Default.Check, contentDescription = null) }
                    } else {
                        null
                    },
                    modifier = Modifier.semantics { this.selected = option.target == selected },
                    enabled = option.disabled == null,
                    onClick = {
                        open = false
                        onPick(option.target)
                    },
                )
            }
        }
    }
}

@Composable
private fun lineLabel(target: LineTarget): String = when (target) {
    is LineTarget.PhoneDefault -> target.line?.let { stringResource(R.string.phone_line_default_named, simName(it)) }
        ?: stringResource(R.string.phone_line_default)
    is LineTarget.PhoneSim -> target.line?.let { stringResource(R.string.phone_line_sim, simName(it)) }
        ?: stringResource(if (target.gone) R.string.phone_line_sim_gone else R.string.phone_line_sim_unknown)
    LineTarget.Tablet -> stringResource(R.string.phone_line_tablet)
}

@Composable
private fun simName(line: PhoneLine): String = listOf(
    stringResource(R.string.sim_slot_fmt, line.slotIndex + 1),
    // A phone that calls the SIM by its slot adds nothing to the slot's own name; its carrier may.
    listOf(line.displayName, line.carrierName)
        .firstOrNull { it.isNotBlank() && !isSlotName(it, line.slotIndex) }.orEmpty(),
).filter { it.isNotBlank() }.joinToString(" · ")

private fun disabledReason(reason: LineDisabled): Int = when (reason) {
    LineDisabled.PINNED_OTHER -> R.string.phone_line_pinned
    LineDisabled.UNAVAILABLE -> R.string.phone_reject_sim_unavailable
    LineDisabled.TABLET_NO_SMS -> R.string.phone_line_tablet_no_sms
    LineDisabled.TABLET_NOT_ALLOWED -> R.string.phone_line_tablet_not_allowed
}
