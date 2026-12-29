package com.autonomousone.messages.navigation

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.autonomousone.messages.MainActivity
import com.autonomousone.messages.ui.screens.ConversationInfoScreen
import com.autonomousone.messages.ui.screens.ConversationMediaScreen
import com.autonomousone.messages.ui.screens.ConversationScreen
import com.autonomousone.messages.ui.screens.HomeScreen
import com.autonomousone.messages.ui.screens.NewConversationScreen
import com.autonomousone.messages.ui.screens.RecentlyDeletedScreen
import com.autonomousone.messages.ui.screens.SettingsScreen
import com.autonomousone.messages.ui.screens.SplashScreen
import com.autonomousone.messages.ui.screens.StarredMessagesScreen
import com.autonomousone.messages.onboarding.DeviceSms
import android.content.Context
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.data.PhoneMirrorDatabase
import com.autonomousone.messages.companion.notify.phoneTargetAllowed
import com.autonomousone.messages.companion.ui.PhoneSpaceStore
import com.autonomousone.messages.companion.ui.spaceFor
import com.autonomousone.messages.companion.ui.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun AppNavigation(
    hasPermission: Boolean,
    isDefaultSmsApp: Boolean,
    pendingShare: MainActivity.SharePayload? = null,
    onShareConsumed: () -> Unit = {},
    pendingNavigation: AppLaunchTarget? = null,
    onNavigationConsumed: () -> Unit = {},
    onRequestDefaultApp: () -> Unit,
    onRequestPermissions: () -> Unit
) {
    val navController = rememberNavController()
    val context = LocalContext.current
    val externalComposeResolver = remember(context) { ExternalComposeResolver(context) }
    val smsCapable = remember(context) { DeviceSms.isCapable(context) }

    // External share/send payload: resolve against the Room conversation
    // projection off-main, then route ONCE with the body as a DRAFT.
    pendingShare?.let { share ->
        LaunchedEffect(share) {
            // Nothing can be composed here without SMS.
            if (!smsCapable) return@LaunchedEffect onShareConsumed()

            navController.currentBackStackEntryFlow.first { entry ->
                val route = entry.destination.route
                route == Screen.Home.route || route?.startsWith("conversation/") == true ||
                    route == Screen.PhoneThread.route
            }

            if (isLinked(context)) PhoneSpaceStore.get(context).select(Space.TABLET)
            when (val target = externalComposeResolver.resolve(share.phone, share.text)) {
                is ExternalComposeTarget.ExistingConversation -> {
                    // popUpTo(Home) replaces any currently open chat instead
                    // of stacking another conversation destination. This also
                    // lets a same-thread external launch deliver a fresh draft.
                    navController.navigate(
                        Screen.Conversation.createRoute(
                            threadId = target.threadId,
                            phone = target.phone,
                            name = target.displayName,
                            draft = target.draft
                        )
                    ) {
                        popUpTo(Screen.Home.route) { inclusive = false }
                        launchSingleTop = true
                    }
                }
                is ExternalComposeTarget.NewConversation -> {
                    val route = if (target.phone.isBlank()) {
                        Screen.NewConversation.createDraftRoute("", target.draft)
                    } else {
                        Screen.Conversation.createNewRoute(
                            phone = target.phone,
                            name = target.phone,
                            draft = target.draft
                        )
                    }
                    navController.navigate(route) {
                        popUpTo(Screen.Home.route) { inclusive = false }
                        launchSingleTop = true
                    }
                }
            }
            onShareConsumed()
        }
    }

    // v2.6.9: notification deep-link. The NavHost starts on "splash", so
    // navigating immediately would land the conversation behind (or on top
    // of) splash. Wait until the back stack actually reaches Home or an
    // existing conversation, then consume:
    //  - app closed  -> splash -> Home -> Conversation
    //  - app on Home -> onNewIntent -> Conversation
    //  - app on another conversation -> pop it, open the target thread
    //  - app locked  -> the state survives; consumed after unlock composes
    //    AppNavigation again (pendingNavigation is still set)
    // launchSingleTop + the current-thread guard keep a same-thread
    // notification from stacking a duplicate destination.
    LaunchedEffect(pendingNavigation) {
        val target = pendingNavigation ?: return@LaunchedEffect
        // An SMS conversation cannot be opened without SMS, whoever sent the intent.
        if (!smsCapable && target is AppLaunchTarget.Conversation) {
            return@LaunchedEffect onNavigationConsumed()
        }

        // The link's targets open over any screen; the others wait for one they can return from.
        val ofTheLink = target is AppLaunchTarget.PhoneConversation || target == AppLaunchTarget.PhoneLinkScreen
        navController.currentBackStackEntryFlow.first { entry ->
            val route = entry.destination.route
            if (ofTheLink) route != null && route != "splash"
            else route == Screen.Home.route || route?.startsWith("conversation/") == true ||
                route?.startsWith("evechat") == true || route == Screen.PhoneThread.route
        }

        // Back from the thread lands on the tab it belongs to.
        if (target !is AppLaunchTarget.PhoneConversation) {
            spaceFor(target, isLinked(context))?.let { PhoneSpaceStore.get(context).select(it) }
        }

        if (target is AppLaunchTarget.PhoneConversation && isMirrored(context, target.conversationId)) {
            PhoneSpaceStore.get(context).select(Space.PHONE)
            val current = navController.currentBackStackEntry?.arguments?.getString("conversationId")
            if (current != target.conversationId) {
                navController.navigate(Screen.PhoneThread.createRoute(target.conversationId)) {
                    popUpTo(Screen.Home.route) { inclusive = false }
                    launchSingleTop = true
                }
            }
        }

        if (target == AppLaunchTarget.PhoneLinkScreen) {
            navController.navigate(Screen.LinkToPhone.route) { launchSingleTop = true }
        }

        if (target is AppLaunchTarget.SupportConversation) {
            navController.navigate(Screen.EveChatConversation.createRoute(target.conversationId)) {
                popUpTo(Screen.Home.route) { inclusive = false }
                launchSingleTop = true
            }
        }

        if (target is AppLaunchTarget.Conversation) {
            val currentThread = navController.currentBackStackEntry
                ?.arguments
                ?.getLong("threadId")

            if (currentThread != target.threadId) {
                navController.navigate(
                    Screen.Conversation.createRoute(
                        threadId = target.threadId,
                        phone = target.phone,
                        name = target.name
                    )
                ) {
                    popUpTo(Screen.Home.route) { inclusive = false }
                    launchSingleTop = true
                }
            }
        }

        onNavigationConsumed()
    }

    NavHost(
        navController = navController,
        startDestination = "splash",
        enterTransition = {
            slideIntoContainer(
                towards = AnimatedContentTransitionScope.SlideDirection.Left,
                animationSpec = tween(350)
            ) + fadeIn(animationSpec = tween(350))
        },
        exitTransition = {
            slideOutOfContainer(
                towards = AnimatedContentTransitionScope.SlideDirection.Left,
                animationSpec = tween(350)
            ) + fadeOut(animationSpec = tween(350))
        },
        popEnterTransition = {
            slideIntoContainer(
                towards = AnimatedContentTransitionScope.SlideDirection.Right,
                animationSpec = tween(350)
            ) + fadeIn(animationSpec = tween(350))
        },
        popExitTransition = {
            slideOutOfContainer(
                towards = AnimatedContentTransitionScope.SlideDirection.Right,
                animationSpec = tween(350)
            ) + fadeOut(animationSpec = tween(350))
        }
    ) {
        composable(
            route = "splash",
            enterTransition = { fadeIn(tween(300)) },
            exitTransition = { fadeOut(tween(300)) }
        ) {
            SplashScreen(
                onNavigate = {
                    navController.navigate(Screen.Home.route) {
                        popUpTo("splash") { inclusive = true }
                    }
                }
            )
        }

        composable(Screen.LinkToPhone.route) {
            com.autonomousone.messages.companion.ui.LinkToPhoneScreen(
                navController = navController
            )
        }

        composable(
            Screen.Home.route,
            // v2.6.8 motion polish: leaving Home is just a quick fade — the
            // incoming Conversation carries the (shallow) slide. Two full
            // 350ms slides over each other read cheap.
            exitTransition = { fadeOut(tween(90)) },
            popEnterTransition = { fadeIn(tween(140)) }
        ) {
            if (com.autonomousone.messages.companion.ui.rememberIsLinked()) {
                com.autonomousone.messages.companion.ui.MessagesSpaceHost(
                    navController = navController,
                    smsCapable = smsCapable,
                ) { tabs ->
                    HomeScreen(
                        hasPermission = hasPermission,
                        isDefaultSmsApp = isDefaultSmsApp,
                        onRequestDefaultApp = onRequestDefaultApp,
                        onRequestPermissions = onRequestPermissions,
                        navController = navController,
                        spaceTabs = tabs
                    )
                }
            } else if (smsCapable) {
                HomeScreen(
                    hasPermission = hasPermission,
                    isDefaultSmsApp = isDefaultSmsApp,
                    onRequestDefaultApp = onRequestDefaultApp,
                    onRequestPermissions = onRequestPermissions,
                    navController = navController
                )
            } else {
                // Home reads the SMS provider, which this device may not have.
                com.autonomousone.messages.ui.screens.NoSmsHomeScreen(navController = navController)
            }
        }

        composable(
            route = Screen.PhoneThread.route,
            arguments = listOf(navArgument("conversationId") { type = NavType.StringType })
        ) { backStackEntry ->
            com.autonomousone.messages.companion.ui.PhoneThreadScreen(
                navController = navController,
                conversationId = Screen.cleanArg(backStackEntry.arguments?.getString("conversationId"))
            )
        }

        composable(
            route = Screen.NewConversation.route,
            arguments = listOf(
                navArgument("forward") {
                    type = NavType.StringType
                    defaultValue = ""
                },
                navArgument("draft") {
                    type = NavType.StringType
                    defaultValue = ""
                },
                navArgument("shared_phone") {
                    type = NavType.StringType
                    defaultValue = ""
                }
            )
        ) { backStackEntry ->
            NewConversationScreen(
                navController = navController,
                forwardText = Screen.cleanArg(backStackEntry.arguments?.getString("forward")),
                draftText = Screen.cleanArg(backStackEntry.arguments?.getString("draft")),
                sharedPhone = Screen.cleanArg(backStackEntry.arguments?.getString("shared_phone"))
            )
        }

        composable(Screen.Gateway.route) {
            com.autonomousone.messages.ui.screens.GatewayScreen(
                navController = navController
            )
        }

        composable(Screen.Settings.route) {
            SettingsScreen(
                hasPermission = hasPermission,
                isDefaultSmsApp = isDefaultSmsApp,
                onRequestPermissions = onRequestPermissions,
                onRequestDefaultApp = onRequestDefaultApp,
                navController = navController
            )
        }

        composable(Screen.MessagingSettings.route) {
            com.autonomousone.messages.ui.screens.MessagingSettingsScreen(
                navController = navController
            )
        }

        composable(Screen.SpamSettings.route) {
            com.autonomousone.messages.ui.screens.SpamSettingsScreen(
                navController = navController
            )
        }

        // ADR-007: linked-device pairing (primary trust device screen).
        composable(Screen.LinkedDevices.route) {
            com.autonomousone.messages.ui.screens.LinkedDevicesScreen(
                navController = navController
            )
        }

        // LDV-004 / XR-GA-008 (PR-E slice 2b): per-conversation scope for ONE AI device.
        // The id is the registry id of the AI device the operator tapped; it is decoded through
        // Screen.cleanArg so a leaked route pattern can never be used as a device id.
        composable(
            route = Screen.ConversationScope.route,
            arguments = listOf(
                navArgument("deviceId") {
                    type = NavType.StringType
                    defaultValue = ""
                }
            )
        ) { backStackEntry ->
            com.autonomousone.messages.ui.screens.ConversationScopeScreen(
                navController = navController,
                deviceId = Screen.cleanArg(backStackEntry.arguments?.getString("deviceId")),
            )
        }

        composable(Screen.AppearanceSettings.route) {
            com.autonomousone.messages.ui.screens.AppearanceSettingsScreen(
                navController = navController
            )
        }

        composable(Screen.QuickReplies.route) {
            com.autonomousone.messages.ui.screens.QuickRepliesScreen(
                navController = navController
            )
        }

        composable(Screen.ScheduledMessages.route) {
            com.autonomousone.messages.ui.screens.ScheduledMessagesScreen(
                navController = navController
            )
        }

        // ── v3.4.0 destinations ────────────────────────────────────────────
        //
        // Conversation Info (FEATURE 5). `phone`/`name` are carried from the
        // conversation the user came from so the header paints immediately; they
        // are read through Screen.cleanArg so a leaked route PATTERN can never be
        // rendered as user data.
        composable(
            route = Screen.ConversationInfo.route,
            arguments = listOf(
                navArgument("threadId") { type = NavType.LongType },
                navArgument("phone") {
                    type = NavType.StringType
                    defaultValue = ""
                },
                navArgument("name") {
                    type = NavType.StringType
                    defaultValue = ""
                }
            )
        ) { backStackEntry ->
            ConversationInfoScreen(
                threadId = backStackEntry.arguments?.getLong("threadId") ?: 0L,
                phone = Screen.cleanArg(backStackEntry.arguments?.getString("phone")),
                name = Screen.cleanArg(backStackEntry.arguments?.getString("name")),
                navController = navController
            )
        }

        // Message Details. A REAL destination rather than an inline expansion, so it can be scrolled,
        // survives configuration change, and returns to the same conversation on Back.
        //
        // source + providerId identify the message; the body/recipient/sender the conversation already
        // holds are carried so the screen paints immediately without re-reading the provider. Every text
        // argument is read through Screen.cleanArg, so a leaked route PATTERN can never render as a body.
        composable(
            route = Screen.MessageDetails.route,
            arguments = listOf(
                navArgument("threadId") { type = NavType.LongType },
                navArgument("source") {
                    type = NavType.StringType
                    defaultValue = "sms"
                },
                navArgument("providerId") { type = NavType.LongType },
                navArgument("body") {
                    type = NavType.StringType
                    defaultValue = ""
                },
                navArgument("recipient") {
                    type = NavType.StringType
                    defaultValue = ""
                },
                navArgument("sender") {
                    type = NavType.StringType
                    defaultValue = ""
                }
            )
        ) { backStackEntry ->
            val args = backStackEntry.arguments
            MessageDetailsRoute(
                threadId = args?.getLong("threadId") ?: 0L,
                source = Screen.cleanArg(args?.getString("source")).ifBlank { "sms" },
                providerId = args?.getLong("providerId") ?: 0L,
                body = Screen.cleanArg(args?.getString("body")),
                recipient = Screen.cleanArg(args?.getString("recipient")),
                sender = Screen.cleanArg(args?.getString("sender")),
                onBack = { navController.popBackStack() }
            )
        }

        // Starred inside ONE conversation (FEATURE 7). A separate route from the
        // global list on purpose: a wired argument cannot be optional, so a lost
        // thread id can never silently show every conversation's stars under one
        // conversation's title.
        composable(
            route = Screen.ConversationStarred.route,
            arguments = listOf(navArgument("threadId") { type = NavType.LongType })
        ) { backStackEntry ->
            StarredMessagesScreen(
                threadId = backStackEntry.arguments?.getLong("threadId") ?: 0L,
                navController = navController,
                onOpenMessage = { threadId, source, providerId ->
                    navController.navigate(
                        Screen.Conversation.createHitRoute(threadId, source, providerId)
                    ) {
                        popUpTo(Screen.Home.route) { inclusive = false }
                        launchSingleTop = true
                    }
                }
            )
        }

        // Global Starred browser (FEATURE 7). threadId = null means "every
        // conversation", which is why the thread argument lives on its own route.
        composable(Screen.StarredMessages.route) {
            StarredMessagesScreen(
                threadId = null,
                navController = navController,
                onOpenMessage = { threadId, source, providerId ->
                    navController.navigate(
                        Screen.Conversation.createHitRoute(threadId, source, providerId)
                    ) {
                        popUpTo(Screen.Home.route) { inclusive = false }
                        launchSingleTop = true
                    }
                }
            )
        }

        // Media / Links / Files (FEATURE 6) for one conversation.
        composable(
            route = Screen.ConversationMedia.route,
            arguments = listOf(
                navArgument("threadId") { type = NavType.LongType },
                navArgument("name") {
                    type = NavType.StringType
                    defaultValue = ""
                }
            )
        ) { backStackEntry ->
            ConversationMediaScreen(
                threadId = backStackEntry.arguments?.getLong("threadId") ?: 0L,
                conversationName = Screen.cleanArg(backStackEntry.arguments?.getString("name")),
                navController = navController
            )
        }

        // Recently Deleted / Trash (FEATURE 8).
        composable(Screen.Trash.route) {
            RecentlyDeletedScreen(navController = navController)
        }

        // EveChat support inbox.
        composable(
            Screen.EveChat.route,
            enterTransition = { fadeIn(tween(140)) },
            exitTransition = { fadeOut(tween(90)) },
            popEnterTransition = { fadeIn(tween(140)) },
            popExitTransition = { fadeOut(tween(90)) }
        ) {
            com.autonomousone.messages.evechat.EveChatScreen(
                navController = navController
            )
        }

        // EveChat native conversation (chat screen).
        composable(
            route = Screen.EveChatConversation.route,
            arguments = listOf(
                navArgument("conversationId") { type = NavType.StringType }
            )
        ) { backStackEntry ->
            val conversationId = Screen.cleanArg(backStackEntry.arguments?.getString("conversationId"))
            EveChatConversationRoute(
                conversationId = conversationId,
                onBack = { navController.popBackStack() }
            )
        }

        composable(
            route = Screen.Conversation.route,
            // v2.6.8 motion polish: Home → Conversation opens with a SHALLOW
            // slide — the page moves ~16% of its width, not the whole screen,
            // in 210ms with a FastOutSlowIn curve, over a quick 110ms fade.
            // Back glides the thread ~18% to the right in ~200ms while Home
            // fades underneath. Reads far more premium than two full 350ms
            // slides stacking on top of each other.
            enterTransition = {
                slideIntoContainer(
                    towards = AnimatedContentTransitionScope.SlideDirection.Left,
                    animationSpec = tween(
                        durationMillis = 210,
                        easing = FastOutSlowInEasing
                    ),
                    initialOffset = { (it * 0.16f).toInt() }
                ) + fadeIn(tween(110))
            },
            popExitTransition = {
                slideOutOfContainer(
                    towards = AnimatedContentTransitionScope.SlideDirection.Right,
                    animationSpec = tween(
                        durationMillis = 200,
                        easing = FastOutSlowInEasing
                    ),
                    targetOffset = { (it * 0.18f).toInt() }
                ) + fadeOut(tween(200))
            },
            arguments = listOf(
                navArgument("threadId") {
                    type = NavType.LongType
                },
                navArgument("phone") {
                    type = NavType.StringType
                    defaultValue = ""
                },
                navArgument("name") {
                    type = NavType.StringType
                    defaultValue = ""
                },
                navArgument("forward") {
                    type = NavType.StringType
                    defaultValue = ""
                },
                navArgument("draft") {
                    type = NavType.StringType
                    defaultValue = ""
                },
                // v3.4.0: optional "land on THIS exact message" identity, set by
                // the Starred browsers. Composite (source, providerId) on purpose —
                // SMS 100 and MMS 100 are different messages.
                navArgument("hitSource") {
                    type = NavType.StringType
                    defaultValue = ""
                },
                navArgument("hitProviderId") {
                    type = NavType.LongType
                    defaultValue = 0L
                }
            )
        ) { backStackEntry ->
            val threadId = backStackEntry.arguments?.getLong("threadId") ?: 0L
            // v2.6.18: NavType.StringType percent-decodes args at parse time
            // (Uri.getQueryParameter honours %20, NOT form-style +). The bug
            // was createRoute FORM-encoding names ("hamid dadash" ->
            // "hamid+dadash" survived the decode). encode() now emits %20,
            // so no extra decode call is needed here — and calling one would
            // double-decode message text that legitimately contains %XX.
            val phone = backStackEntry.arguments?.getString("phone") ?: ""
            val name = backStackEntry.arguments?.getString("name") ?: ""
            val forward = Screen.cleanArg(backStackEntry.arguments?.getString("forward"))
            val draft = Screen.cleanArg(backStackEntry.arguments?.getString("draft"))
            val hitSource = Screen.cleanArg(backStackEntry.arguments?.getString("hitSource"))
            val hitProviderId = backStackEntry.arguments?.getLong("hitProviderId") ?: 0L

            ConversationScreen(
                threadId = threadId,
                phone = phone,
                name = name,
                forwardText = forward,
                draftText = draft,
                hitSource = hitSource,
                hitProviderId = hitProviderId,
                navController = navController
            )
        }
    }
}

/** EveChat conversation; state lives in the app-scoped EveChatSession, so this VM is per screen. */
@Composable
private fun EveChatConversationRoute(
    conversationId: String,
    onBack: () -> Unit
) {
    val application = LocalContext.current.applicationContext as android.app.Application
    val viewModel: com.autonomousone.messages.evechat.EveChatConversationViewModel =
        androidx.lifecycle.viewmodel.compose.viewModel(
            key = "evechat_$conversationId",
            factory = com.autonomousone.messages.evechat.EveChatConversationViewModel.Factory(application, conversationId)
        )
    com.autonomousone.messages.evechat.ui.EveChatConversationScreen(
        viewModel = viewModel,
        onBack = onBack
    )
}

/**
 * Message Details, wired to its ViewModel.
 *
 * The ViewModel is created with the composite identity and the already-known text, so the screen reads
 * no provider data and no conversation window: opening Details costs one keyed message lookup plus one
 * keyed ledger lookup.
 */
@Composable
private fun MessageDetailsRoute(
    threadId: Long,
    source: String,
    providerId: Long,
    body: String,
    recipient: String,
    sender: String,
    onBack: () -> Unit
) {
    val application = androidx.compose.ui.platform.LocalContext.current.applicationContext
        as android.app.Application
    val viewModel: com.autonomousone.messages.ui.details.MessageDetailsViewModel =
        androidx.lifecycle.viewmodel.compose.viewModel(
            key = "message_details_${source}_$providerId",
            factory = object : androidx.lifecycle.ViewModelProvider.Factory {
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                    @Suppress("UNCHECKED_CAST")
                    return com.autonomousone.messages.ui.details.MessageDetailsViewModel(
                        application = application,
                        threadId = threadId,
                        source = source,
                        providerId = providerId,
                        body = body,
                        recipient = recipient,
                        sender = sender
                    ) as T
                }
            }
        )
    val state by viewModel.state.collectAsState()
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current

    com.autonomousone.messages.ui.details.MessageDetailsScreen(
        state = state,
        onBack = onBack,
        onCopyTechnicalDetails = {
            scope.launch {
                viewModel.technicalText()?.let { text ->
                    val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    clipboard.setPrimaryClip(
                        android.content.ClipData.newPlainText("technical details", text)
                    )
                }
            }
        }
    )
}

/** Without a link nothing is remembered about tabs, so that a new link opens on the phone's. */
private suspend fun isLinked(context: Context): Boolean =
    withContext(Dispatchers.IO) { CompanionState.get(context).isLinked }

/** The activity is exported, so a conversation is opened only if this tablet's mirror has it. */
private suspend fun isMirrored(context: Context, conversationId: String): Boolean = withContext(Dispatchers.IO) {
    val linked = CompanionState.get(context).isLinked
    // Without a link the mirror is not even opened.
    val row = if (linked) PhoneMirrorDatabase.get(context).dao().conversation(conversationId) else null
    phoneTargetAllowed(linked, row)
}
