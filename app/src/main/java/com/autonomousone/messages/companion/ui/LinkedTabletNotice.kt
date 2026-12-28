package com.autonomousone.messages.companion.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.autonomousone.messages.R
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.LinkStatus

/** Whether this install is a linked tablet (also while unlinking), kept current for a screen. */
@Composable
fun rememberIsCompanion(): Boolean {
    val context = LocalContext.current
    val status by remember(context) { CompanionState.get(context).status }.collectAsState()
    return status != LinkStatus.NONE
}

/** Why the gateway's controls are off on a linked tablet, and where to change that. */
@Composable
fun LinkedTabletNotice(onOpenLink: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.link_gateway_off_reason), style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = onOpenLink) { Text(stringResource(R.string.link_open)) }
        }
    }
}
