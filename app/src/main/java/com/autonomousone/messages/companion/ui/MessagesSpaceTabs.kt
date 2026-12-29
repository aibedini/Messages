package com.autonomousone.messages.companion.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Badge
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import com.autonomousone.messages.R
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.LinkStatus
import com.autonomousone.messages.companion.data.PhoneMirrorDatabase
import com.autonomousone.messages.data.MessagesDatabase

import java.text.NumberFormat

/** Linked, and not on the way out: only then is there a phone space. */
@Composable
fun rememberIsLinked(): Boolean {
    val context = LocalContext.current
    val status by remember(context) { CompanionState.get(context).status }.collectAsState()
    return status == LinkStatus.LINKED
}

/** The phone space's unread count; 0, and no database opened, without a link. */
@Composable
fun rememberPhoneUnread(): Int {
    if (!rememberIsLinked()) return 0
    val context = LocalContext.current
    val flow = remember(context) { PhoneMirrorDatabase.get(context).dao().observeUnreadTotal() }
    val unread by flow.collectAsStateWithLifecycle(initialValue = 0)
    return unread
}

/**
 * Home on a linked tablet: "this tablet" is Home as it always is, with the tabs under its top bar;
 * "phone" is the phone space. A device without SMS has only the latter.
 */
@Composable
fun MessagesSpaceHost(
    navController: NavController,
    smsCapable: Boolean,
    tabletHome: @Composable (tabs: @Composable () -> Unit) -> Unit,
) {
    // Home of a device without SMS is the phone space; Home itself reads the SMS provider.
    if (!showsSpaceTabs(linked = true, smsCapable = smsCapable)) {
        PhoneSpaceScreen(navController = navController, tabs = null)
        return
    }
    val context = LocalContext.current
    val store = remember(context) { PhoneSpaceStore.get(context) }
    val space by store.selected.collectAsState()
    val tabletFlow = remember(context) { MessagesDatabase.get(context).conversationDao().observeUnreadTotal() }
    val tabletUnread by tabletFlow.collectAsStateWithLifecycle(initialValue = 0)
    val phoneUnread = rememberPhoneUnread()
    val tabs: @Composable () -> Unit = { SpaceTabRow(space, tabletUnread, phoneUnread, store::select) }
    SpaceContent(space) {
        when (space) {
            Space.TABLET -> tabletHome(tabs)
            Space.PHONE -> PhoneSpaceScreen(navController = navController, tabs = tabs)
        }
    }
}

/** Each space keeps its scroll position and typed search while the other one is shown. */
@Composable
fun SpaceContent(space: Space, content: @Composable () -> Unit) {
    val holder = rememberSaveableStateHolder()
    holder.SaveableStateProvider(space.name, content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpaceTabRow(selected: Space, tabletUnread: Int, phoneUnread: Int, onSelect: (Space) -> Unit) {
    PrimaryTabRow(
        selectedTabIndex = selected.ordinal,
        containerColor = MaterialTheme.colorScheme.background,
    ) {
        Space.entries.forEach { space ->
            val label = stringResource(
                if (space == Space.TABLET) R.string.phone_tab_this else R.string.phone_tab_phone,
            )
            val unread = if (space == Space.TABLET) tabletUnread else phoneUnread
            val description = if (unread > 0) stringResource(R.string.nav_unread_fmt, label, unread) else label
            Tab(
                selected = space == selected,
                onClick = { onSelect(space) },
                selectedContentColor = MaterialTheme.colorScheme.primary,
                unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                text = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clearAndSetSemantics { contentDescription = description },
                    ) {
                        Text(label)
                        if (unread > 0) Badge { Text(badgeText(unread)) }
                    }
                },
            )
        }
    }
}

/** The reader's own digits, and "99+" keeps its order in right-to-left text. */
private fun badgeText(unread: Int): String {
    val count = NumberFormat.getIntegerInstance().format(minOf(unread, MAX_BADGE))
    return if (unread > MAX_BADGE) "\u2066$count+\u2069" else count
}

private const val MAX_BADGE = 99
