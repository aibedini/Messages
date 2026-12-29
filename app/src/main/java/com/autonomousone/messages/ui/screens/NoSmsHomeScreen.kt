package com.autonomousone.messages.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Tablet
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.navigation.NavController
import com.autonomousone.messages.R
import com.autonomousone.messages.companion.ui.rememberIsCompanion
import com.autonomousone.messages.navigation.Screen
import com.autonomousone.messages.ui.components.EmptyView
import com.autonomousone.messages.ui.components.MessagesBottomNav

/** Home on a device without SMS: there are no messages of its own to list. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NoSmsHomeScreen(navController: NavController) {
    val linked = rememberIsCompanion()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name), fontWeight = FontWeight.Bold) },
                actions = {
                    IconButton(onClick = { navController.navigate(Screen.Settings.route) }) {
                        Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.settings_title))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    titleContentColor = MaterialTheme.colorScheme.onBackground
                )
            )
        },
        bottomBar = { MessagesBottomNav(navController = navController) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())) {
            EmptyView(
                title = stringResource(if (linked) R.string.link_linked_title else R.string.link_no_sms_title),
                subtitle = stringResource(if (linked) R.string.link_no_sms_linked else R.string.link_no_sms_body),
                icon = Icons.Default.Tablet,
                buttonText = stringResource(if (linked) R.string.link_open else R.string.link_title),
                onButtonClick = { navController.navigate(Screen.LinkToPhone.route) },
            )
        }
    }
}
