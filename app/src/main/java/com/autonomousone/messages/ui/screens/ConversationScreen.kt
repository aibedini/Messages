package com.autonomousone.messages.ui.screens

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.BackHandler
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.togetherWith
import com.autonomousone.messages.navigation.ConversationLaunchStore
import com.autonomousone.messages.messaging.VisibleConversationTracker
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AddCircle
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.TextButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import coil.compose.AsyncImage
import com.autonomousone.messages.R
import com.autonomousone.messages.event.SmsEventBus
import com.autonomousone.messages.messaging.AiSuggestion
import com.autonomousone.messages.messaging.AiSuggestionsClient
import com.autonomousone.messages.messaging.AiSuggestionsPreferences
import com.autonomousone.messages.messaging.AiSuggestionsProtocol
import com.autonomousone.messages.messaging.MessagingPreferences
import com.autonomousone.messages.messaging.SimNumberFormat
import com.autonomousone.messages.model.Sms
import com.autonomousone.messages.navigation.Screen
import com.autonomousone.messages.repository.ContactRepository
import com.autonomousone.messages.repository.ArchiveRepository
import com.autonomousone.messages.repository.BlocklistRepository
import com.autonomousone.messages.repository.ConversationPreferenceRepository
import com.autonomousone.messages.repository.ConversationParticipantActions
import com.autonomousone.messages.repository.ConversationParticipantState
import com.autonomousone.messages.repository.MessageIdentity
import com.autonomousone.messages.repository.ParticipantContactAction
import com.autonomousone.messages.repository.SpamRepository
import com.autonomousone.messages.repository.SuggestionCardsRepository
import com.autonomousone.messages.repository.SuggestionFeedbackPublisher
import com.autonomousone.messages.repository.WebVisibilityRepository
import com.autonomousone.messages.security.ThreadLocalOnlyPolicy
import com.autonomousone.messages.sync.SuggestionFeedback
import com.autonomousone.messages.ui.components.ChatBubble
import com.autonomousone.messages.ui.components.contentAwareTextStyle
import com.autonomousone.messages.ui.components.ConversationTopBar
import com.autonomousone.messages.ui.components.EmptyView
import com.autonomousone.messages.ui.conversation.ChatListItem
import com.autonomousone.messages.ui.conversation.ConversationEmptyContent
import com.autonomousone.messages.ui.conversation.ConversationSearchResults
import com.autonomousone.messages.ui.conversation.ConversationSearchTopBar
import com.autonomousone.messages.ui.conversation.ConversationSelectionTopBar
import com.autonomousone.messages.ui.conversation.MessageEntrance
import com.autonomousone.messages.ui.conversation.MessageList
import com.autonomousone.messages.ui.conversation.SuggestionCardUi
import com.autonomousone.messages.ui.conversation.SuggestionSlotPolicy
import com.autonomousone.messages.ui.conversation.composerDraft
import com.autonomousone.messages.ui.conversation.suggestionAnchorId
import com.autonomousone.messages.ui.conversation.withSuggestionSlot
import com.autonomousone.messages.ui.conversation.buildReverseChatItems
import com.autonomousone.messages.ui.conversation.chatItemKey
import com.autonomousone.messages.ui.conversation.resolveConversationEmptyContent
import com.autonomousone.messages.ui.selection.formatBulkFeedback
import com.autonomousone.messages.utils.formatDateHeader
import com.autonomousone.messages.utils.DiagnosticLog
import com.autonomousone.messages.viewmodel.ConversationScrollCommand
import com.autonomousone.messages.viewmodel.ConversationSearchState
import com.autonomousone.messages.viewmodel.ConversationWindowMode
import com.autonomousone.messages.viewmodel.ConversationViewModel
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ChatListItem + buildReverseChatItems now live in
// com.autonomousone.messages.ui.conversation.ConversationListMapper —
// single owner for the reverse-layout data order (v2.6.7 PART C).

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun ConversationScreen(
    threadId: Long,
    phone: String,
    name: String,
    navController: NavController,
    forwardText: String = "",
    /** External share text: pre-fills the composer as a DRAFT. The user
     *  presses Send — nothing is auto-sent (unlike [forwardText]). */
    draftText: String = "",
    /**
     * v3.4.0: optional "land on THIS exact message" identity, set by the Starred
     * browsers. ALWAYS the composite (source, providerId) — SMS `_id` 100 and MMS
     * `_id` 100 are different messages, so a raw id would open the wrong one.
     * Empty source / 0 id means "normal open, newest message".
     */
    hitSource: String = "",
    hitProviderId: Long = 0L
) {
    val context = LocalContext.current
    val scheduleSuccessToast = stringResource(R.string.sched_success_toast)
    val copiedToast = stringResource(R.string.conv_copied)
    val numberCopiedToast = stringResource(R.string.conv_number_copied)
    val viewModel: ConversationViewModel = viewModel()
    // Process-wide reactive draft store (single-activity app: chat → home
    // never passes through Activity.onResume, so a shared StateFlow is the
    // only reliable way for the list to see drafts instantly).
    val draftRepo = remember { com.autonomousone.messages.repository.DraftRepository.get(context) }
    // Stable draft key: thread when known, otherwise the normalized recipient.
    val draftKey = remember(threadId, phone) {
        com.autonomousone.messages.repository.DraftRepository.keyFor(
            threadId, if (phone.isNotBlank()) phone else ""
        )
    }
    var message by remember { mutableStateOf(draftRepo.get(draftKey)) }
    var attachedImageUri by remember { mutableStateOf<Uri?>(null) }
    var attachedAudioUri by remember { mutableStateOf<Uri?>(null) }
    var showAttachmentSheet by remember { mutableStateOf(false) }
    var isFetchingLocation by remember { mutableStateOf(false) }
    var phoneActionNumber by remember { mutableStateOf<String?>(null) }
    var showParticipantActions by remember { mutableStateOf(false) }
    var participantRefresh by remember { mutableStateOf(0) }
    var participant by remember {
        mutableStateOf(
            ConversationParticipantState(
                phone = phone,
                normalizedPhone = ContactRepository.normalizePhone(phone),
                displayName = name.ifBlank { phone },
                isKnownContact = name.isNotBlank() && name != phone
            )
        )
    }
    var forwardSent by remember { mutableStateOf(false) }

    val contactActionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        ContactRepository.clearCache()
        participantRefresh++
    }

    // ── External share draft: seed the composer ONCE, never auto-send ────────
    LaunchedEffect(draftText) {
        if (draftText.isNotBlank() && message.isBlank()) message = draftText
    }

    // ── Draft persistence ────────────────────────────────────────────────────
    // Saved LIVE on every keystroke (a tiny JSON write) rather than only on
    // dispose: the activity's onResume fires BEFORE the conversation's
    // composition is disposed, so a save-on-dispose alone would land after
    // Home already re-read its drafts. Saving eagerly makes every later read
    // correct regardless of ordering.
    LaunchedEffect(draftKey, message) {
        draftRepo.set(draftKey, message)
    }
    DisposableEffect(draftKey) {
        onDispose {
            // Safety net for the very last keystroke racing disposal.
            draftRepo.set(draftKey, message)
        }
    }

    val listState = rememberLazyListState()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    // ── Camera capture ──────────────────────────────────────────────────────
    val cameraImageUri = remember {
        val photoFile = File(
            context.cacheDir,
            "camera_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())}.jpg"
        )
        FileProvider.getUriForFile(context, "${context.packageName}.provider", photoFile)
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success ->
        if (success) {
            attachedAudioUri = null
            attachedImageUri = cameraImageUri
        }
    }

    // ── Gallery / Image picker ───────────────────────────────────────────────
    val galleryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        if (uri != null) {
            attachedAudioUri = null
            attachedImageUri = uri
        }
    }

    // ── Audio file picker ────────────────────────────────────────────────────
    val audioLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            attachedImageUri = null
            attachedAudioUri = uri
        }
    }

    // ── Location permission ──────────────────────────────────────────────────
    val locationPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val granted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (granted) {
            isFetchingLocation = true
            val fusedClient = LocationServices.getFusedLocationProviderClient(context)
            val cts = CancellationTokenSource()
            fusedClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cts.token)
                .addOnSuccessListener { location: Location? ->
                    isFetchingLocation = false
                    if (location != null) {
                        val lat = "%.6f".format(location.latitude)
                        val lon = "%.6f".format(location.longitude)
                        val mapsLink = "📍 My location: https://maps.google.com/?q=$lat,$lon"
                        message = if (message.isBlank()) mapsLink else "$message\n$mapsLink"
                    }
                }
                .addOnFailureListener {
                    isFetchingLocation = false
                }
        }
    }

    fun shareLocation() {
        val fineGranted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarseGranted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (fineGranted || coarseGranted) {
            isFetchingLocation = true
            val fusedClient = LocationServices.getFusedLocationProviderClient(context)
            val cts = CancellationTokenSource()
            val priority = if (fineGranted) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY
            fusedClient.getCurrentLocation(priority, cts.token)
                .addOnSuccessListener { location: Location? ->
                    isFetchingLocation = false
                    if (location != null) {
                        val lat = "%.6f".format(location.latitude)
                        val lon = "%.6f".format(location.longitude)
                        val mapsLink = "📍 My location: https://maps.google.com/?q=$lat,$lon"
                        message = if (message.isBlank()) mapsLink else "$message\n$mapsLink"
                    }
                }
                .addOnFailureListener { isFetchingLocation = false }
        } else {
            locationPermLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        }
    }

    // ────────────────────────────────────────────────────────────────────────

    LaunchedEffect(threadId, phone) {
        if (threadId != 0L) {
            viewModel.loadConversation(threadId, phone)
        } else {
            viewModel.setPhone(phone)
        }
    }

    // v3.4.0 FEATURE 7 → FEATURE 1: land on the EXACT message a Starred row
    // carries. Runs after the conversation is open (so the jump's bounded window
    // is appended to a loaded conversation rather than racing it) and is keyed on
    // the identity, so re-entering the same hit twice does not re-jump.
    LaunchedEffect(threadId, hitSource, hitProviderId) {
        if (threadId != 0L && hitSource.isNotBlank() && hitProviderId > 0L) {
            viewModel.jumpToMessage(hitSource, hitProviderId)
        }
    }

    // ── Screen lifecycle = conversation visibility (THE read authority) ─────
    //
    // This used to be a composition-scoped effect, and the ViewModel also announced
    // visibility from its load path. Both were wrong in the same way: "the composable
    // exists" and "the data was loaded" are not "the user is looking at this screen".
    // A backgrounded activity keeps its composition alive, and a ViewModel survives
    // navigation, so a Home-visible or background app could still be treated as
    // viewing the last-opened conversation — which marked its incoming SMS read.
    //
    // Visibility now follows ON_RESUME / ON_PAUSE of this screen's lifecycle owner, and
    // the same boundary drives SmsEventBus.activeConversationPhone so the notification
    // layer and the read authority cannot disagree.
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(threadId, lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (threadId == 0L) return@LifecycleEventObserver
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> {
                    VisibleConversationTracker.onScreenResumed(threadId, phone)
                    SmsEventBus.activeConversationPhone = phone
                    // The user is looking at this chat: THIS is the read authority.
                    viewModel.onConversationScreenResumed(threadId)
                }
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE,
                androidx.lifecycle.Lifecycle.Event.ON_STOP,
                androidx.lifecycle.Lifecycle.Event.ON_DESTROY -> {
                    VisibleConversationTracker.onScreenPaused(threadId)
                    SmsEventBus.activeConversationPhone = ""
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        // Navigating to an already-resumed host: ON_RESUME has already fired, so mark now.
        if (threadId != 0L &&
            lifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
        ) {
            VisibleConversationTracker.onScreenResumed(threadId, phone)
            SmsEventBus.activeConversationPhone = phone
            viewModel.onConversationScreenResumed(threadId)
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (threadId != 0L) {
                VisibleConversationTracker.onScreenPaused(threadId)
                SmsEventBus.activeConversationPhone = ""
            }
        }
    }

    // Background jobs that crash-guarded into an error state surface it once
    // as a snackbar instead of killing the process; rows already on screen
    // stay painted either way.
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(viewModel.errorMessage) {
        viewModel.errorMessage?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.consumeError()
        }
    }

    val messages = viewModel.messages

    // ── FEATURE 9/10: message multi-select + bulk actions ───────────────────
    // The selection is keyed by the COMPOSITE identity (source, providerId) and
    // lives in the ViewModel, so a Room tail emission cannot drop it; the screen
    // renders it and routes the actions. Leaving the screen clears it.
    val selectionActive = viewModel.messageSelection.active
    DisposableEffect(Unit) {
        onDispose { viewModel.clearMessageSelection() }
    }
    // BACK exits selection mode FIRST — before navigating up out of the chat.
    BackHandler(enabled = selectionActive) { viewModel.clearMessageSelection() }

    val bulkUpdatedFmt = stringResource(R.string.bulk_updated_fmt)
    val bulkUpdatedPartialFmt = stringResource(R.string.bulk_updated_partial_fmt)
    val bulkFailedFmt = stringResource(R.string.bulk_failed_fmt)

    // ONE snackbar per completed bulk action; a partial result ALWAYS reports how
    // many messages could not be updated.
    val bulkFeedback = viewModel.bulkFeedback
    LaunchedEffect(bulkFeedback) {
        val feedback = bulkFeedback ?: return@LaunchedEffect
        viewModel.consumeBulkFeedback()
        snackbarHostState.showSnackbar(
            message = formatBulkFeedback(
                successTemplate = bulkUpdatedFmt,
                partialTemplate = bulkUpdatedPartialFmt,
                failureTemplate = bulkFailedFmt,
                succeeded = feedback.succeeded,
                failed = feedback.failed
            ),
            duration = SnackbarDuration.Long
        )
    }

    fun copySelectedText() {
        val text = viewModel.selectedText()
        if (text.isBlank()) return
        val clipboard =
            context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("messages", text))
        android.widget.Toast.makeText(context, copiedToast, android.widget.Toast.LENGTH_SHORT).show()
        viewModel.onSelectionCopied(1)
    }

    fun forwardSelectedText() {
        val text = viewModel.selectedSingleText() ?: return
        viewModel.clearMessageSelection()
        navController.navigate(Screen.NewConversation.createForwardRoute(text))
    }

    // ── v3.4.0 FEATURE 1: search inside this conversation ───────────────────
    // The conversation window (`viewModel.messages`) is owned by the ViewModel
    // and is NEVER replaced by search. While the user is parked on a search
    // hit, the list paints a SEPARATE bounded window around that hit; leaving
    // search drops it and the original conversation window is repainted exactly
    // as it was.
    val searchJumpWindow = viewModel.searchJumpWindow
    val searchState = viewModel.searchState
    val conversationRows = searchJumpWindow?.rows ?: messages
    val selectedSearchKey = remember(searchState, viewModel.searchIndex) {
        (searchState as? ConversationSearchState.Content)
            ?.hits
            ?.getOrNull(viewModel.searchIndex)
            ?.let { MessageIdentity.Key(it.source, it.providerId) }
    }

    // FEATURE 9: the ONE explicit reconciliation of the message selection with
    // the durable window. A refresh/merge that still contains the selected rows
    // leaves the selection intact (the effect only re-runs when the window's
    // CONTENT changes), so a Room emission can never silently drop it.
    LaunchedEffect(messages.toList()) {
        viewModel.reconcileMessageSelection(
            messages.map { MessageIdentity.keyOf(it.id) }.toSet()
        )
    }

    // Debounced query pipeline. Keyed on the search revision so a keystroke
    // re-arms it while an unrelated recomposition does not; the coroutine is
    // cancelled the moment the revision changes, which is what makes the 280 ms
    // quiet period a real debounce instead of just a delay. A cancelled run
    // publishes nothing, so a slow query can never overtake a fast one.
    LaunchedEffect(viewModel.searchRevision, threadId) {
        if (!viewModel.isSearchActive) return@LaunchedEffect
        viewModel.runSearchPipeline()
    }

    // ── XR-GA-017: AI suggestion cards ───────────────────────────────────────
    //
    // The cards are DELIVERED, not computed here: a `SUGGESTIONS_READY` command seals one batch into
    // `suggestion_cards`, this flow opens it on IO, and the screen only decides whether it may be
    // shown. Nothing in this block can send a message.
    val suggestionRepository = remember { SuggestionCardsRepository.get(context) }
    val suggestionFeedbackPublisher = remember { SuggestionFeedbackPublisher.get(context) }
    // Privacy is evaluated with the SAME firewall inputs the message path used, so a LOCAL_ONLY
    // conversation can never grow a card simply because the command arrived.
    val suggestionPrivacyPrefs = remember {
        com.autonomousone.messages.messaging.MessagingPreferences(context)
    }
    val suggestionQuickReplies = remember(threadId) {
        com.autonomousone.messages.messaging.QuickRepliesPreferences(context).getAll()
    }
    var suggestionCards by remember(threadId) { mutableStateOf<List<SuggestionCardUi>>(emptyList()) }
    var suggestionNowMs by remember(threadId) { mutableStateOf(System.currentTimeMillis()) }
    // The card the draft came from, so a send can report `edited` (and only when it really was edited).
    var activeSuggestion by remember(threadId) { mutableStateOf<SuggestionCardUi?>(null) }
    var suggestionReportTarget by remember(threadId) { mutableStateOf<SuggestionCardUi?>(null) }
    val suggestionScope = rememberCoroutineScope()

    LaunchedEffect(threadId) {
        // Expired rows can never be shown again; dropping them on open keeps the table bounded even if
        // nothing else ever prunes it.
        runCatching { suggestionRepository.clearExpired() }
        suggestionRepository.observe(threadId).collect { batches ->
            suggestionCards = batches.flatMap { SuggestionCardUi.from(it) }
        }
    }
    // Expiry is time-driven, not event-driven: when the soonest card's `expires_at` passes, the row must
    // disappear without any database write to prompt it.
    LaunchedEffect(suggestionCards) {
        while (true) {
            val now = System.currentTimeMillis()
            suggestionNowMs = now
            val nextExpiry = suggestionCards.minOfOrNull { it.expiresAtMs } ?: break
            if (nextExpiry <= now) break
            delay(nextExpiry - now + 50)
        }
    }

    fun selectSuggestion(card: SuggestionCardUi) {
        // COMPOSER ONLY. There is deliberately no sender, transport gate or send-state call in this
        // function — sending stays the user's separate, explicit action on the send control.
        message = card.composerDraft()
        activeSuggestion = card
        suggestionFeedbackPublisher.publish(
            SuggestionFeedback(
                threadId = threadId,
                suggestionId = card.id,
                action = SuggestionFeedback.Action.SELECTED,
                forMessageRef = card.anchorMessageId,
                conversationGeneration = card.generation
            )
        )
    }

    fun dismissSuggestions() {
        val dismissed = suggestionCards
        dismissed.forEach { card ->
            suggestionFeedbackPublisher.publish(
                SuggestionFeedback(
                    threadId = threadId,
                    suggestionId = card.id,
                    action = SuggestionFeedback.Action.REJECTED,
                    forMessageRef = card.anchorMessageId,
                    conversationGeneration = card.generation
                )
            )
        }
        activeSuggestion = null
        suggestionScope.launch { runCatching { suggestionRepository.dismiss(threadId) } }
    }

    suggestionReportTarget?.let { card ->
        val sourceLabel = when (card.badge) {
            com.autonomousone.messages.ui.conversation.SuggestionBadge.KNOWLEDGE ->
                stringResource(R.string.suggestion_badge_knowledge)
            com.autonomousone.messages.ui.conversation.SuggestionBadge.NEEDS_REVIEW ->
                stringResource(R.string.suggestion_badge_needs_review)
        }
        val timeFormat = remember {
            java.text.DateFormat.getDateTimeInstance(
                java.text.DateFormat.SHORT,
                java.text.DateFormat.SHORT
            )
        }
        // No fabricated confidence: this sheet explains WHERE the text came from and WHEN it arrived,
        // and offers only the one action the contract defines — report it.
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { suggestionReportTarget = null },
            title = { Text(stringResource(R.string.suggestion_why_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(text = card.text, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = stringResource(R.string.suggestion_source_fmt, "GOD AI · $sourceLabel"),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = stringResource(
                            R.string.suggestion_received_fmt,
                            timeFormat.format(Date(card.receivedAtMs))
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = stringResource(
                            R.string.suggestion_expires_fmt,
                            timeFormat.format(Date(card.expiresAtMs))
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        // The sender's own estimate when it gave one; otherwise the device's real
                        // encoding-aware count (UCS-2 for Persian), never a made-up number.
                        text = stringResource(
                            R.string.suggestion_segments_fmt,
                            card.segments
                                ?: com.autonomousone.messages.utils.SmsSegmentCounter.count(card.text).segments
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        suggestionFeedbackPublisher.publish(
                            SuggestionFeedback(
                                threadId = threadId,
                                suggestionId = card.id,
                                action = SuggestionFeedback.Action.REPORTED,
                                forMessageRef = card.anchorMessageId,
                                conversationGeneration = card.generation
                            )
                        )
                        suggestionReportTarget = null
                    }
                ) {
                    Text(stringResource(R.string.suggestion_report_action))
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { suggestionReportTarget = null }) {
                    Text(stringResource(R.string.suggestion_close_action))
                }
            }
        )
    }

    // v2.6.7: the LazyColumn renders reverseLayout, so the DATA order is
    // newest→oldest and the mapper owns the date-separator placement.
    // Canonical ViewModel order (oldest→newest) never changes.
    //
    // XR-GA-017 adds ONE row to that data: the suggestion slot, inserted under the inbound message it
    // answers. It is computed here (not in the mapper) because its content is POLICY — expiry, a newer
    // inbound message, LOCAL_ONLY — while `buildReverseChatItems` stays a pure message-ordering function.
    val chatItems by remember {
        derivedStateOf {
            val rows = searchJumpWindow?.rows ?: messages
            val newestInbound = rows.lastOrNull { it.type == 1 }
            val newestInboundId = newestInbound?.let { suggestionAnchorId(it) }
            val localOnly = newestInbound != null && ThreadLocalOnlyPolicy.isLocalOnly(
                sender = newestInbound.sender,
                body = newestInbound.message,
                prefs = suggestionPrivacyPrefs
            )
            val slot = SuggestionSlotPolicy.resolve(
                cards = suggestionCards,
                newestInboundMessageId = newestInboundId,
                threadLocalOnly = localOnly,
                nowMs = suggestionNowMs,
                quickReplies = suggestionQuickReplies,
                composerEmpty = message.isBlank()
            )
            withSuggestionSlot(
                items = buildReverseChatItems(rows),
                slot = slot,
                anchorMessageId = SuggestionSlotPolicy.anchorOf(slot, newestInboundId)
            )
        }
    }
    // Long-lived scroll collectors must see the latest mapped list without
    // restarting (and potentially missing) a one-shot SharedFlow command.
    val currentChatItems by rememberUpdatedState(chatItems)

    val recipientPhone = remember(phone, messages.size) {
        if (phone.isNotBlank()) phone
        else if (messages.isNotEmpty()) messages.first().sender
        else ""
    }

    LaunchedEffect(recipientPhone, participantRefresh) {
        participant = ContactRepository(context).getParticipantState(recipientPhone)
    }

    fun copyParticipantNumber() {
        if (!participant.hasDialableNumber) return
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(
            android.content.ClipData.newPlainText("phone number", participant.phone)
        )
        android.widget.Toast.makeText(context, numberCopiedToast, android.widget.Toast.LENGTH_SHORT).show()
        DiagnosticLog.event(
            "CONTACT_ACTION",
            "known=${participant.isKnownContact} action=copy " +
                "phone=${DiagnosticLog.phoneToken(participant.phone)}"
        )
    }

    fun callParticipant() {
        if (!participant.hasDialableNumber) return
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_DIAL, Uri.parse("tel:${participant.normalizedPhone}"))
            )
        }
        DiagnosticLog.event("CONTACT_ACTION", "known=${participant.isKnownContact} action=call")
    }

    fun addParticipantToContacts() {
        if (!participant.hasDialableNumber) return
        val intent = Intent(Intent.ACTION_INSERT_OR_EDIT).apply {
            type = android.provider.ContactsContract.Contacts.CONTENT_ITEM_TYPE
            putExtra(
                android.provider.ContactsContract.Intents.Insert.PHONE,
                participant.normalizedPhone
            )
        }
        runCatching { contactActionLauncher.launch(intent) }
        DiagnosticLog.event("CONTACT_ACTION", "known=false action=add")
    }

    fun viewParticipantContact() {
        val lookup = participant.contactLookupUri ?: return
        runCatching {
            contactActionLauncher.launch(Intent(Intent.ACTION_VIEW, Uri.parse(lookup)))
        }
        DiagnosticLog.event("CONTACT_ACTION", "known=true action=view")
    }

    // ── Forwarded message: send once the recipient is known ─────────────────
    LaunchedEffect(forwardText, recipientPhone) {
        if (!forwardSent && forwardText.isNotBlank() && recipientPhone.isNotBlank()) {
            forwardSent = true
            viewModel.sendMessage(threadId, recipientPhone, forwardText)
        }
    }

    // ── v2.6.7 reverseLayout: opening IS being at the newest message ────────
    // Data order is newest→oldest (buildReverseChatItems) and the LazyColumn
    // renders reverseLayout, so list index 0 (the newest message) paints at
    // the visual bottom on FIRST layout. No requestScrollToItem(lastIndex),
    // no anchor flag, no size/newestKey side-effect timing.
    //
    // "at latest" now means firstVisibleItemIndex == 0 (was lastIndex before
    // the flip). Scrolling toward OLDER history INCREASES the index.
    // v2.6.8: tolerant — a bubble is "at latest" as long as the newest row is
    // still visible anywhere on screen, or we are within one row of it. The
    // reverse-layout LazyColumn can transiently nudge firstVisibleItemIndex
    // while it re-anchors around an insertion; a strict index == 0 made the ↓
    // button flash right after every send over a few pixels of drift.
    val atLatest by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val newestVisible = info.visibleItemsInfo.any { it.index == 0 }
            newestVisible || listState.firstVisibleItemIndex <= 1
        }
    }
    // The VM gates auto-follow + badge counting on this flag; the Screen is
    // the only one who sees geometry, so it reports every transition.
    // Landing back on index 0 (user drag or FAB) clears the pending count.
    LaunchedEffect(atLatest) { viewModel.setUserAtLatest(atLatest) }

    // v2.6.8: FAB visibility is debounced. Momentary layout jitter (bubble
    // insertion, re-anchor) must never surface the button — only a real,
    // sustained drift away from the newest edge, ~180ms later. Own-send
    // glides pin it hidden outright via viewModel.ownSendFollowActive.
    var showJumpFab by remember { mutableStateOf(false) }
    LaunchedEffect(atLatest, viewModel.ownSendFollowActive) {
        if (atLatest || viewModel.ownSendFollowActive) {
            showJumpFab = false
        } else {
            delay(180)
            if (!atLatest && !viewModel.ownSendFollowActive) {
                showJumpFab = true
            }
        }
    }
    // For the single Send intent (insert bubble → follow it smoothly).
    val screenScope = rememberCoroutineScope()

    // ── Web visibility ("Hide from web") ────────────────────────────────────
    // The phone is the authority. Hiding removes the conversation/contact from the web replica and
    // keeps new events off-cloud until the user shows it again; local messages are untouched.
    val webVisibility = remember(context) { WebVisibilityRepository.get(context) }
    var webHidden by remember(threadId, recipientPhone) {
        mutableStateOf(webVisibility.isHidden(recipientPhone))
    }
    var confirmHideFromWeb by remember { mutableStateOf(false) }
    var confirmReportSpam by remember { mutableStateOf(false) }
    val hiddenFromWebDone = stringResource(R.string.conv_hide_from_web_done)
    val shownOnWebDone = stringResource(R.string.conv_show_on_web_done)
    val hideFromWebFailed = stringResource(R.string.conv_hide_from_web_failed)
    val spamReportedMessage = stringResource(R.string.spam_reported_snackbar)
    val spamRepository = remember(context) {
        SpamRepository(
            ConversationPreferenceRepository(context)
                .spamBlockPort(BlocklistRepository(context))
        )
    }

    fun applyWebVisibility(hidden: Boolean) {
        screenScope.launch {
            val ok = webVisibility.setHidden(threadId, recipientPhone, hidden)
            if (ok) {
                webHidden = hidden
                snackbarHostState.showSnackbar(
                    if (hidden) hiddenFromWebDone else shownOnWebDone
                )
            } else {
                snackbarHostState.showSnackbar(hideFromWebFailed)
            }
        }
    }
    // Windowed history: pull older pages when the OLDER boundary is crossed.
    var loadingOlder by remember { mutableStateOf(false) }
    var loadingNewer by remember { mutableStateOf(false) }

    // One-shot scroll intents after a window REPLACE (jumpToLatest /
    // jumpToOldest / newer-crawl re-anchor). Ordinary pagination never
    // emits one — see ConversationScrollCommand docs.
    LaunchedEffect(threadId, phone) {
        viewModel.scrollCommands.collect { cmd ->
            when (cmd) {
                is ConversationScrollCommand.Latest -> {
                    // The VM emits immediately after mutating its snapshot
                    // list. On a busy device this collector can run before
                    // LazyColumn has composed/measured the new index 0, making
                    // animateScrollToItem(0) a no-op. Wait until the exact row
                    // is mapped, then until LazyColumn observes that item count.
                    cmd.messageId?.let { targetId ->
                        withTimeoutOrNull(1_000) {
                            snapshotFlow {
                                currentChatItems.any {
                                    it is ChatListItem.MessageItem &&
                                        it.sms.id == targetId
                                }
                            }.first { it }
                            snapshotFlow {
                                listState.layoutInfo.totalItemsCount to currentChatItems.size
                            }.first { (laidOut, expected) ->
                                expected > 0 && laidOut >= expected
                            }
                        }
                    }
                    // v2.6.8: soft landing. If the view is far from the newest
                    // edge, teleport just short of it first so we never
                    // animate through hundreds of rows, then glide the last
                    // stretch. A hard scrollToItem(0) here was a visible jump.
                    if (listState.firstVisibleItemIndex > 12) {
                        listState.scrollToItem(3)
                    }
                    listState.animateScrollToItem(0)
                }
                is ConversationScrollCommand.Oldest -> {
                    // Window REPLACE (Go to first message / newer-crawl
                    // re-anchor): content changed wholesale, so a hard anchor
                    // on the oldest row of the freshly loaded window is right
                    // — the LAST message item (date separators trail their day).
                    val target = chatItems.indexOfLast { it is ChatListItem.MessageItem }
                        .takeIf { it >= 0 } ?: (chatItems.size - 1)
                    listState.scrollToItem(target)
                }
                is ConversationScrollCommand.SearchHit -> {
                    // v3.4.0 FEATURE 1: the bounded window around the hit is
                    // already the painted source (`conversationRows`), so this
                    // only has to land on the row with the SAME COMPOSITE
                    // IDENTITY — SMS 100 and MMS 100 are different rows and
                    // only one of them is the search result.
                    //
                    // The VM publishes the window and the command together, so
                    // wait until the mapper actually carries the row, then
                    // resolve the index from the LATEST mapped list (a stale
                    // index computed before the window swapped would point at
                    // the wrong row).
                    withTimeoutOrNull(1_000) {
                        snapshotFlow {
                            currentChatItems.any { item ->
                                item is ChatListItem.MessageItem &&
                                    MessageIdentity.keyOf(item.sms.id) == cmd.key
                            }
                        }.first { it }
                    }
                    val targetIndex = currentChatItems.indexOfFirst { item ->
                        item is ChatListItem.MessageItem &&
                            MessageIdentity.keyOf(item.sms.id) == cmd.key
                    }
                    // The window is ≤ 40 rows, so a direct scroll is cheap and
                    // never animates through thousands of messages.
                    if (targetIndex >= 0) listState.scrollToItem(targetIndex)
                }
            }
        }
    }

    // OLDER crawl — LATEST mode, real user drag toward the older boundary.
    // canScrollBackward lies for small windows, and "index at boundary"
    // alone fires on initial render; the DRAG is the precondition:
    // firstVisibleItemIndex must INCREASE (older direction post-flip) while
    // a scroll is in progress and arrive at the data tail.
    LaunchedEffect(threadId, phone) {
        loadingOlder = false
        var prevIndex = -1
        snapshotFlow {
            Triple(
                listState.firstVisibleItemIndex,
                listState.isScrollInProgress,
                viewModel.windowMode
            )
        }
            .distinctUntilChanged()
            .collect { (index, scrolling, mode) ->
                prevIndex = if (mode != ConversationWindowMode.LATEST) -1 else prevIndex
                if (mode != ConversationWindowMode.LATEST) return@collect
                val movedOlderWhileDragging =
                    scrolling && prevIndex >= 0 && index > prevIndex
                prevIndex = index
                if (
                    movedOlderWhileDragging &&
                    !loadingOlder && !viewModel.isLoadingOlder &&
                    viewModel.hasMoreOlder() &&
                    listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index
                        ?.let { it >= listState.layoutInfo.totalItemsCount - 2 } == true
                ) {
                    loadingOlder = true
                    viewModel.loadOlderMessages()
                    kotlinx.coroutines.delay(400) // let composition settle before re-arming
                    loadingOlder = false
                }
            }
    }

    // NEWER crawl — OLDEST mode (after "Go to first message"): dragging
    // toward the newest edge (index DECREASING) at the data head pulls the
    // next keyset page forward in time. The VM re-emits an Oldest-anchor
    // command after each merge so the row being read never slides.
    LaunchedEffect(threadId, phone) {
        loadingNewer = false
        var prevIndex = -1
        snapshotFlow {
            listState.firstVisibleItemIndex to listState.isScrollInProgress
        }
            .distinctUntilChanged()
            .collect { (index, scrolling) ->
                if (viewModel.windowMode != ConversationWindowMode.OLDEST) {
                    prevIndex = -1
                    return@collect
                }
                val movedNewerWhileDragging =
                    scrolling && prevIndex >= 0 && index < prevIndex
                prevIndex = index
                if (
                    movedNewerWhileDragging && index == 0 &&
                    !loadingNewer && !viewModel.isLoadingNewer &&
                    viewModel.hasMoreNewer()
                ) {
                    loadingNewer = true
                    viewModel.loadNewerMessages()
                    kotlinx.coroutines.delay(400)
                    loadingNewer = false
                }
            }
    }

    val title = remember(phone, name, recipientPhone, participant) {
        if (participant.isKnownContact && participant.displayName.isNotBlank()) participant.displayName
        else if (name.isNotBlank()) name
        else {
            val cached = ContactRepository(context).getCachedDisplayName(recipientPhone)
            if (cached.isNotBlank()) cached else if (recipientPhone.isNotBlank()) recipientPhone else "Conversation"
        }
    }

    /**
     * The ONE way into Message Details, used by BOTH the selection toolbar's Info action and the
     * bubble's context menu.
     *
     * Two entry points that each built the route would be two contracts to keep in step, and the
     * failure mode of them drifting is opening Details for the wrong message — the exact class of bug
     * the composite identity exists to prevent.
     *
     * Identity comes from [MessageIdentity], never from `sms.id` arithmetic: an SMS and an MMS can share
     * a numeric `_id`, and only the (source, providerId) pair distinguishes them.
     *
     * Selection is deliberately NOT cleared here. The long-press selection is ViewModel state keyed to
     * this conversation and is already released when this screen is disposed, so clearing it on the way
     * out would only throw away the user's selection for a trip they may want to back out of.
     */
    fun openMessageDetails(sms: Sms) {
        val key = MessageIdentity.keyOf(sms.id)
        navController.navigate(
            com.autonomousone.messages.navigation.Screen.MessageDetails.createRoute(
                threadId = threadId,
                source = key.source,
                providerId = key.providerId,
                body = sms.message,
                recipient = recipientPhone,
                sender = sms.sender
            )
        )
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            if (selectionActive) {
                // FEATURE 9/10: `X   3 selected   [actions]` replaces the chat
                // bar while messages are selected. Star/Unstar is driven by the
                // real starred state of the selection; Forward stays a
                // single-message workflow (shown only for exactly one message).
                ConversationSelectionTopBar(
                    selectedCount = viewModel.messageSelection.count,
                    busy = viewModel.bulkInProgress,
                    allSelectedStarred = viewModel.selectionAllStarred,
                    onClose = { viewModel.clearMessageSelection() },
                    onStar = { viewModel.starSelection(true) },
                    onUnstar = { viewModel.starSelection(false) },
                    onCopyText = { copySelectedText() },
                    onForward = { forwardSelectedText() },
                    onTrash = { viewModel.trashSelection() },
                    // ONE long-press, ONE tap: the resolver returns the exact selected message or null,
                    // and a null is simply ignored rather than falling back to a neighbouring row.
                    onDetails = {
                        viewModel.selectedSingleMessage()?.let { openMessageDetails(it) }
                    }
                )
            } else if (viewModel.isSearchActive) {
                // v3.4.0 FEATURE 1: [←] [Search messages…] [3 of 14] [↑] [↓] [X]
                ConversationSearchTopBar(
                    query = viewModel.searchQuery,
                    onQueryChange = { viewModel.onQueryChange(it) },
                    onClearQuery = { viewModel.onQueryChange("") },
                    onClose = { viewModel.closeSearch() },
                    index = viewModel.searchIndex,
                    total = viewModel.searchTotal,
                    onPrevious = { viewModel.previousHit() },
                    onNext = { viewModel.nextHit() }
                )
            } else {
                ConversationTopBar(
                    title = title,
                    phone = recipientPhone,
                    participant = participant,
                    onBackClick = { navController.popBackStack() },
                    onCallClick = ::callParticipant,
                    onParticipantClick = { showParticipantActions = true },
                    onCopyNumber = ::copyParticipantNumber,
                    onAddToContacts = ::addParticipantToContacts,
                    onViewContact = ::viewParticipantContact,
                    onGoToFirstMessage = { viewModel.jumpToOldest() },
                    onSearchClick = { viewModel.openSearch() },
                    webHidden = webHidden,
                    onToggleWebVisibility = {
                        if (webHidden) applyWebVisibility(false) else confirmHideFromWeb = true
                    },
                    onReportSpam = { confirmReportSpam = true }
                )
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
        ) {
            // ── v3.4.0 FEATURE 1: search panel ──────────────────────────────
            // The results take the top half of the body while search mode is
            // on; the conversation stays visible underneath, already scrolled
            // to the selected hit, so "tap a result" is a visible jump rather
            // than a mode switch the user has to guess at.
            if (viewModel.isSearchActive) {
                ConversationSearchResults(
                    query = viewModel.searchQuery,
                    isLoading = viewModel.isSearchLoading,
                    hits = (searchState as? ConversationSearchState.Content)?.hits.orEmpty(),
                    errorMessage = (searchState as? ConversationSearchState.Error)?.message,
                    selectedKey = selectedSearchKey,
                    onHitClick = { hit -> viewModel.jumpToMessage(hit.source, hit.providerId) },
                    onRetry = { viewModel.retrySearch() },
                    onLoadMore = { viewModel.loadMoreSearchResults() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(0.48f)
                )
                androidx.compose.material3.HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant
                )
            }
            // v2.6.12: per-conversation SIM override is hoisted here (was
            // composer-local) so the bubble Resend action reuses the exact
            // SIM selection the composer chip would pick.
            // ── Sticky per-conversation SIM (the AUTHORITY) ──────────────────
            //
            // This used to key the choice by CONTACT NUMBER (`simRules.ruleFor(phone)`) and write the
            // GLOBAL `messagingPrefs.sendSubscriptionId` on every pick. That is a different model from
            // the one the send path enforces, and the two disagreed: a per-conversation choice leaked
            // into every other conversation through the global preference, and the durable per-thread
            // `preferredSimRef` — which the sender actually reads — was never written by this screen at
            // all. So the selector could show one line while the message left on another.
            val simManager = remember { com.autonomousone.messages.messaging.SimManager(context) }
            val messagingPrefs = remember {
                com.autonomousone.messages.messaging.MessagingPreferences(context)
            }
            val conversationPrefs = remember {
                com.autonomousone.messages.repository.ConversationPreferenceRepository(context)
            }
            val simRefProvider = remember { com.autonomousone.messages.messaging.SimRefProvider() }
            // Room Flow: the selector reflects a preference change from ANY source, including the
            // authenticated GMweb command, with no reopen.
            //
            // The `.map` MUST be inside `remember`. Called directly in composition it builds a NEW Flow on
            // every recomposition, which resets `collectAsState` back to its initial value each time —
            // so the selector would flicker to "no preference" while the user is looking at it, and
            // would never hold a value long enough to act on. Keyed on the thread so switching
            // conversations re-subscribes.
            val storedSimRefFlow = remember(threadId, conversationPrefs) {
                conversationPrefs.observe(threadId).map { it?.preferredSimRef }
            }
            val storedSimRef by storedSimRefFlow.collectAsState(initial = null)
            // LIVE inventory: a cached one-shot list would keep offering an ejected card.
            val liveActiveSims by remember(threadId) {
                com.autonomousone.messages.messaging.ActiveSimsFlow.observe(context)
            }.collectAsState(initial = emptyList())
            val inventoryReadable = remember(context) { simManager.hasReadPhoneState() }
            val simState = remember(storedSimRef, liveActiveSims, inventoryReadable) {
                com.autonomousone.messages.ui.conversation.ConversationSimState.of(
                    preferredSimRef = storedSimRef,
                    activeSims = liveActiveSims,
                    inventoryReadable = inventoryReadable,
                    simRefProvider = simRefProvider
                )
            }
            // The composer's only local state: a transient selection made before the thread exists.
            // Once threadId is real, the DURABLE preference is the truth and this stays null.
            var pendingFirstSendSubId by remember(threadId) { mutableStateOf<Int?>(null) }
            val simSelectionScope = rememberCoroutineScope()
            // v2.6.9 first-paint: never "blank → POP". While the first
            // Room page is in flight, the last bubble Home already showed
            // is kept on screen via ConversationLaunchStore; cold/no-snapshot
            // gets a quiet skeleton. When real rows arrive the two states
            // crossfade (100/70ms) — same bottom anchor, so the swap reads
            // as history quietly filling in above, not a re-mount.
            //
            // v3.4.5 P0-H: the launch snapshot is a first-paint BRIDGE, never a
            // way to hide a loader that produced nothing. The body state is now
            // resolved explicitly, and FAILED outranks the snapshot so a failed
            // open is visible and retryable instead of looking loaded forever.
            val launchSnapshot = remember(threadId) {
                ConversationLaunchStore.peek(threadId)
            }
            val emptyContent = resolveConversationEmptyContent(
                hasMessages = chatItems.isNotEmpty(),
                hasLaunchSnapshot = launchSnapshot != null,
                isLoading = viewModel.isLoading,
                initialLoadFailed = viewModel.initialLoadFailed
            )
            AnimatedContent(
                targetState = emptyContent,
                transitionSpec = {
                    fadeIn(tween(100)) togetherWith fadeOut(tween(70))
                },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) { content ->
                when (content) {
                    ConversationEmptyContent.MESSAGES ->
                    // Chat area + floating overlays share one Box so the
                    // Jump-to-latest button can pin itself bottom-end over
                    // the list without consuming layout space.
                MessageList(
                    listState = listState,
                    chatItems = chatItems,
                    isLoadingNewer = viewModel.isLoadingNewer,
                    isLoadingOlder = viewModel.isLoadingOlder,
                    isRefreshing = viewModel.isRefreshing,
                    onRefresh = { if (!viewModel.isRefreshing) viewModel.refresh() },
                    showJumpFab = showJumpFab,
                    pendingNewMessagesCount = viewModel.pendingNewMessagesCount,
                    onJumpToLatest = {
                        viewModel.setUserAtLatest(true)
                        viewModel.jumpToLatest()
                    },
                    shouldAnimateEntry = { id -> viewModel.shouldAnimateEntry(id) },
                    onEntryAnimationFinished = { id -> viewModel.consumeEntryAnimation(id) },
                    onForward = { text -> navController.navigate(Screen.NewConversation.createForwardRoute(text)) },
                    onPhoneClick = { number -> phoneActionNumber = number },
                    // Resend goes out on the conversation's STORED line, resolved by the sender at
                    // execution time — not on the chip's last rendered value. Passing the chip's value
                    // would make a resend an explicit one-shot override and let a stale id win over the
                    // durable preference.
                    onResend = { body -> viewModel.sendMessage(threadId, recipientPhone, body, null) },
                    // Opens the full Message Details destination, carrying the composite identity plus
                    // the text this screen already has, so the details screen paints immediately
                    // without re-reading the provider.
                    onOpenDetails = { tapped -> openMessageDetails(tapped) },
                    // FEATURE 9/10: long-press a bubble → selection mode; taps
                    // toggle; a long-press INSIDE selection mode still opens the
                    // legacy copy/forward/details menu.
                    selectionActive = selectionActive,
                    selectedKeys = viewModel.messageSelection.keys,
                    onEnterSelection = { sms -> viewModel.enterMessageSelection(sms) },
                    onToggleSelection = { sms -> viewModel.toggleMessageSelection(sms) },
                    // XR-GA-017: a tap fills the composer (never sends), a long-press opens the
                    // source/time sheet, and dismissing the batch reports it as rejected.
                    onSuggestionSelected = { card -> selectSuggestion(card) },
                    onSuggestionLongPress = { card -> suggestionReportTarget = card },
                    onSuggestionDismiss = { dismissSuggestions() },
                    onQuickReplySelected = { reply -> message = reply.text }
                )

                    ConversationEmptyContent.FAILED -> ConversationLoadFailure(
                        onRetry = { viewModel.retryInitialLoad() },
                        snapshot = launchSnapshot
                    )

                    ConversationEmptyContent.LAUNCH_PREVIEW ->
                        launchSnapshot?.let { LaunchPreview(snapshot = it) }

                    ConversationEmptyContent.LOADING -> QuietConversationSkeleton()

                    ConversationEmptyContent.EMPTY -> Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        EmptyView(
                            title = stringResource(R.string.conv_start_title),
                            subtitle = stringResource(R.string.conv_start_subtitle, title),
                            buttonText = null,
                            onButtonClick = null
                        )
                    }
                }
            }

            // v3.4.0 FEATURE 1: the composer is hidden while search mode is
            // on. The message list above still shows the conversation (scrolled
            // to the selected hit), so search never blanks the chat out.
            if (!viewModel.isSearchActive) {
            // ── Attachment Preview Card ─────────────────────────────────────
            AnimatedVisibility(
                visible = attachedImageUri != null || attachedAudioUri != null,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    tonalElevation = 2.dp
                ) {
                    Row(
                        modifier = Modifier.padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (attachedImageUri != null) {
                            AsyncImage(
                                model = attachedImageUri,
                                contentDescription = "Preview",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(54.dp)
                                    .clip(RoundedCornerShape(12.dp))
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.conv_photo_attached),
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 14.sp,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                                Text(
                                    text = stringResource(R.string.conv_photo_will_be_mms),
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.7f)
                                )
                            }
                            IconButton(onClick = { attachedImageUri = null }) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = stringResource(R.string.conv_remove_attachment),
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                        } else if (attachedAudioUri != null) {
                            Box(
                                modifier = Modifier
                                    .size(54.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.AudioFile,
                                    contentDescription = "Audio",
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.conv_audio_attached),
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 14.sp,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                                Text(
                                    text = stringResource(R.string.conv_photo_will_be_mms),
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.7f)
                                )
                            }
                            IconButton(onClick = { attachedAudioUri = null }) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = stringResource(R.string.conv_remove_attachment),
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                        }
                    }
                }
            }

            // ── v0.44/v0.45b: GOD AI reply suggestion ──────────────────────
            //
            // Additive to the /cN quick replies below (which are untouched). The
            // preview exists only when ALL of these hold:
            //   * Settings → GOD AI is configured (enabled + token + https URL),
            //   * this conversation has a newest INBOUND message to reply to,
            //   * a suggestion was fetched (or is cached from a previous fetch).
            //
            // Human-in-the-loop: fetching is read-only and only runs while this screen
            // is composed (debounced). Each suggestion is a FULL-WIDTH card whose whole
            // reply text is wrapped and readable (v0.45b: the old one-line chip clipped
            // it, so the operator could not read what would be sent). Exactly two
            // actions: «ارسال» sends the full text through the SAME ViewModel send path
            // as the Send button, «ویرایش» only fills the composer and sends nothing.
            // Nothing is ever sent automatically and nothing polls in the background.
            val aiPrefs = remember { AiSuggestionsPreferences(context) }
            val aiConfigured = remember { aiPrefs.isConfigured }
            // The phone's OWN newest thread context (v0.45b). GOD AI's SMS import can
            // lag the handset, so these two bodies are the authority for the server's
            // intent selection: a bare «بله» after our renewal prompt gets the renewal
            // card reply even while the imported conversation still ends with «ممنون».
            val aiNewestInbound by remember {
                derivedStateOf {
                    messages.lastOrNull { it.type == AiSuggestionsProtocol.SMS_TYPE_INBOX }
                }
            }
            val aiNewestOutbound by remember {
                derivedStateOf {
                    messages.lastOrNull { it.type == AiSuggestionsProtocol.SMS_TYPE_SENT }
                }
            }
            val aiInboundId = aiNewestInbound?.id
            val aiInboundBody = aiNewestInbound?.message
            val aiOutboundBody = aiNewestOutbound?.message
            // ADR-006 firewall: an OTP/bank/user-blacklisted conversation is LOCAL_ONLY and its
            // text must never leave the device. v0.45b now sends the newest bodies as context,
            // so this preview re-uses the SAME policy that hides the in-thread suggestion slot:
            // no fetch, no row, no bodies (fail closed).
            val aiThreadLocalOnly = aiNewestInbound?.let { newest ->
                ThreadLocalOnlyPolicy.isLocalOnly(
                    sender = newest.sender,
                    body = newest.message,
                    prefs = suggestionPrivacyPrefs
                )
            } ?: false
            var aiSuggestions by remember {
                mutableStateOf<List<AiSuggestion>>(emptyList())
            }
            var aiLoading by remember { mutableStateOf(false) }
            var aiRefreshTick by remember { mutableStateOf(0) }
            // Ids already sent this conversation/inbound: a refresh must not offer the
            // same card-bearing reply a second time.
            var aiDismissedIds by remember(aiInboundId) { mutableStateOf(emptySet<String>()) }
            val aiSentMessage = stringResource(R.string.ai_suggestions_sent)

            // Instant paint from the encrypted last-suggestion cache (same conversation +
            // same newest inbound only). IO: the cache is Keystore-encrypted.
            LaunchedEffect(aiConfigured, aiInboundId, aiThreadLocalOnly, recipientPhone) {
                val cached = if (!aiConfigured || aiInboundId == null ||
                    aiThreadLocalOnly || recipientPhone.isBlank()
                ) {
                    emptyList()
                } else {
                    withContext(Dispatchers.IO) { aiPrefs.cachedFor(recipientPhone, aiInboundId) }
                }
                aiSuggestions = cached.filterNot { it.id in aiDismissedIds }
            }

            // Debounced live fetch: keyed on the newest inbound id AND the phone's own
            // newest inbound/outbound bodies, so a new arrival or our own just-sent
            // message re-arms the 800 ms quiet window and cancels the previous fetch.
            // A failure simply leaves the current cards in place — the conversation is
            // never blocked or interrupted.
            LaunchedEffect(
                aiConfigured,
                aiInboundId,
                aiInboundBody,
                aiOutboundBody,
                aiThreadLocalOnly,
                aiRefreshTick,
                recipientPhone
            ) {
                if (!aiConfigured || aiInboundId == null ||
                    aiThreadLocalOnly || recipientPhone.isBlank()
                ) {
                    aiLoading = false
                } else {
                    delay(800)
                    aiLoading = true
                    val result = AiSuggestionsClient.fetch(
                        context = context.applicationContext,
                        phone = recipientPhone,
                        lastMessageId = aiInboundId,
                        lastInbound = aiInboundBody,
                        lastOutbound = aiOutboundBody
                    )
                    aiLoading = false
                    result.onSuccess { fetched ->
                        if (fetched.isNotEmpty()) {
                            aiSuggestions = fetched.filterNot { it.id in aiDismissedIds }
                        }
                    }
                }
            }

            if (aiConfigured && !aiThreadLocalOnly && aiSuggestions.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.ai_suggestions_row_label),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1
                        )
                        if (aiLoading) {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .padding(horizontal = 8.dp)
                                    .size(13.dp),
                                strokeWidth = 1.5.dp,
                                color = MaterialTheme.colorScheme.primary
                            )
                        } else {
                            IconButton(
                                onClick = { aiRefreshTick++ },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = stringResource(R.string.ai_suggestions_row_refresh),
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    // ONE full-width card per suggestion: the COMPLETE reply is wrapped
                    // and readable (no maxLines, no ellipsis, no horizontal scrolling),
                    // so the operator can review it before choosing «ارسال» or «ویرایش».
                    aiSuggestions.forEach { suggestion ->
                        AiSuggestionPreviewCard(
                            suggestion = suggestion,
                            onSend = {
                                val destination =
                                    if (recipientPhone.isNotBlank()) recipientPhone else phone
                                if (destination.isNotBlank()) {
                                    // THE existing send path — no SMS logic is duplicated
                                    // here. The explicit «ارسال» button is the approval.
                                    viewModel.sendMessage(
                                        threadId = threadId,
                                        phone = destination,
                                        message = suggestion.text
                                    )
                                    // Card-rotation feedback AFTER the send; best-effort.
                                    AiSuggestionsClient.feedback(
                                        context = context.applicationContext,
                                        suggestionId = suggestion.id
                                    )
                                    aiDismissedIds = aiDismissedIds + suggestion.id
                                    aiSuggestions =
                                        aiSuggestions.filterNot { it.id == suggestion.id }
                                    screenScope.launch {
                                        runCatching {
                                            withTimeoutOrNull(1_000) {
                                                listState.animateScrollToItem(0)
                                            }
                                        }
                                    }
                                    screenScope.launch {
                                        snackbarHostState.showSnackbar(aiSentMessage)
                                    }
                                }
                            },
                            // «ویرایش»: copy the FULL text into the composer and dismiss
                            // only this card. Nothing is sent here — the operator edits,
                            // re-reads, then uses the normal Send button.
                            onEdit = {
                                message = suggestion.text
                                aiDismissedIds = aiDismissedIds + suggestion.id
                                aiSuggestions = aiSuggestions.filterNot { it.id == suggestion.id }
                            }
                        )
                    }
                }
            }

            // ── Quick reply suggestions (WhatsApp-Business style) ────────────
            if (message.trimStart().startsWith("/")) {
                val quickPrefs = remember { com.autonomousone.messages.messaging.QuickRepliesPreferences(context) }
                val quickMatches = remember(message) {
                    quickPrefs.match(message.trim()).take(6)
                }
                if (quickMatches.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        quickMatches.forEach { qr ->
                            SuggestionChip(
                                onClick = { message = qr.text },
                                label = { Text("${qr.shortcut}  ·  ${qr.text.take(28)}") }
                            )
                        }
                    }
                }
            }

            // ── Sticky SIM selector chip ────────────────────────────────────
            //
            // Shown whenever there is anything to say: two or more active SIMs to choose between, OR a
            // stored preference that cannot currently be resolved. The old `activeSims.size >= 2` gate
            // hid the chip exactly when it mattered most — a saved SIM was removed and the user was
            // never told, because with one SIM left there was no chip at all and the send silently
            // blocked with nothing on screen explaining why.
            val showSimChip = simState.activeSims.size >= 2 || simState.preferenceUnavailable
            if (showSimChip) {
                var simMenuOpen by remember { mutableStateOf(false) }
                val selectedSim = simState.selectedSim
                val defaultSim = simState.activeSims.firstOrNull { it.isSystemDefault }
                Box {
                    androidx.compose.material3.AssistChip(
                        onClick = { simMenuOpen = true },
                        label = {
                            Text(
                                text = when {
                                    // An unresolvable preference says so, and offers no other line.
                                    simState.preferenceUnavailable ->
                                        stringResource(R.string.sim_unavailable_label)
                                    selectedSim != null -> {
                                        val number = simManager.displayNumberFor(
                                            selectedSim,
                                            messagingPrefs.simNumberForSim(selectedSim.subscriptionId)
                                        )
                                        if (number != null) {
                                            // The chip has room for a hint, not the whole number; the
                                            // last four still distinguish two lines on one carrier.
                                            stringResource(
                                                R.string.sim_slot_number_fmt,
                                                selectedSim.slotIndex + 1,
                                                SimNumberFormat.isolate("…" + number.takeLast(4))
                                            )
                                        } else {
                                            stringResource(
                                                R.string.sim_slot_fmt,
                                                selectedSim.slotIndex + 1
                                            )
                                        }
                                    }
                                    else -> stringResource(R.string.sim_default_label)
                                },
                                style = MaterialTheme.typography.labelMedium
                            )
                        },
                        trailingIcon = {
                            Icon(
                                Icons.Default.ChevronRight,
                                contentDescription = stringResource(R.string.sim_switch),
                                modifier = Modifier.size(16.dp)
                            )
                        },
                        modifier = Modifier.padding(start = 12.dp)
                    )
                    DropdownMenu(expanded = simMenuOpen, onDismissRequest = { simMenuOpen = false }) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    if (defaultSim != null) {
                                        stringResource(
                                            R.string.sim_system_default_with_slot_fmt,
                                            defaultSim.slotIndex + 1
                                        )
                                    } else {
                                        stringResource(R.string.sim_system_default)
                                    }
                                )
                            },
                            onClick = {
                                simMenuOpen = false
                                pendingFirstSendSubId = null
                                // Persist the CLEAR through the same authority the sender reads. The
                                // global `sendSubscriptionId` is deliberately NOT touched: a
                                // per-conversation choice must not become every conversation's choice.
                                simSelectionScope.launch {
                                    conversationPrefs.setPreferredSim(
                                        threadId = threadId,
                                        simRef = null,
                                        requestedSubscriptionId = null,
                                        now = System.currentTimeMillis()
                                    )
                                }
                            }
                        )
                        simState.activeSims.forEach { sim ->
                            val manual = messagingPrefs.simNumberForSim(sim.subscriptionId)
                            val label = simManager.labelWithNumberFor(sim, manual)
                            val newline = label.indexOf('\n')
                            DropdownMenuItem(
                                text = {
                                    if (newline < 0) {
                                        Text(label)
                                    } else {
                                        Column {
                                            Text(label.substring(0, newline))
                                            Text(
                                                text = SimNumberFormat.isolate(
                                                    label.substring(newline + 1)
                                                ),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                },
                                onClick = {
                                    simMenuOpen = false
                                    val ref = com.autonomousone.messages.ui.conversation
                                        .ConversationSimState.refForSelection(sim, simRefProvider)
                                    pendingFirstSendSubId = sim.subscriptionId
                                    simSelectionScope.launch {
                                        // Persist FIRST: the durable preference is what the send path
                                        // enforces, and publishing it is part of the same call.
                                        conversationPrefs.setPreferredSim(
                                            threadId = threadId,
                                            simRef = ref,
                                            requestedSubscriptionId = sim.subscriptionId,
                                            now = System.currentTimeMillis()
                                        )
                                    }
                                }
                            )
                        }
                    }
                }
            }

            // ── Message Input Bar ───────────────────────────────────────────
            // Standards-based segment counter. UX:
            //  1 segment  → "142 characters left"
            //  N segments → "2/3 SMS · 24 characters left" (remaining in the
            //               LAST part — that's the number the user actually needs).
            val segmentInfo = remember(message) {
                com.autonomousone.messages.utils.SmsSegmentCounter.count(message)
            }
            androidx.compose.animation.AnimatedVisibility(visible = message.isNotBlank()) {
                Text(
                    text = if (segmentInfo.segments <= 1) {
                        stringResource(R.string.conv_segment_one_left, segmentInfo.charsRemainingInLast)
                    } else {
                        val remaining = segmentInfo.charsRemainingInLast.coerceAtLeast(0)
                        stringResource(R.string.conv_segment_multi_fmt, segmentInfo.segments, remaining)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp)
                )
            }

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    // v2.6.9: sending a multi-line message used to collapse
                    // the composer 110dp→50dp in ONE frame while the bubble
                    // also appeared — two layout shifts stacked. animateContentSize
                    // makes the composer fold away smoothly so the three motions
                    // (collapse + bubble rise + row placement) read as one event.
                    .animateContentSize(
                        animationSpec = tween(
                            durationMillis = 160,
                            easing = FastOutSlowInEasing
                        )
                    ),
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                tonalElevation = 3.dp
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = { showAttachmentSheet = true }) {
                        Icon(
                            imageVector = Icons.Default.AddCircle,
                            contentDescription = "Add attachment",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(26.dp)
                        )
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 4.dp, vertical = 10.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        if (message.isEmpty()) {
                            Text(
                                text = when {
                                    isFetchingLocation -> stringResource(R.string.conv_fetching_location)
                                    attachedImageUri != null || attachedAudioUri != null ->
                                        stringResource(R.string.conv_caption_hint)
                                    else -> stringResource(R.string.conv_input_hint)
                                },
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                fontSize = 16.sp
                            )
                        }
                        BasicTextField(
                            value = message,
                            onValueChange = { message = it },
                            // The FIELD's direction follows what is being typed, so a
                            // Persian draft starts from the right the moment it is
                            // restored or typed and English starts from the left. Only
                            // the paragraph is affected: the field container, the
                            // attachment button and Send keep their order. NEUTRAL
                            // (empty, digits, emoji) falls back to the UI layout.
                            textStyle = contentAwareTextStyle(
                                message,
                                MaterialTheme.typography.bodyLarge.copy(
                                    color = MaterialTheme.colorScheme.onSurface,
                                    fontSize = 16.sp
                                )
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    val canSend = message.isNotBlank() || attachedImageUri != null || attachedAudioUri != null
                    // v2.6.8: ONE touch target with real press feedback. The
                    // old shape stacked combinedClickable on top of an
                    // IconButton (two clickables, a dead outer onClick={}).
                    // Now: pressed → 0.9, ready → 1.0, disabled → 0.86,
                    // spring-eased; press ripple suppressed so the scale is
                    // the feedback.
                    val sendInteractionSource = remember { MutableInteractionSource() }
                    val sendPressed by sendInteractionSource.collectIsPressedAsState()
                    val sendScale by animateFloatAsState(
                        targetValue = when {
                            sendPressed -> 0.9f
                            canSend -> 1f
                            else -> 0.86f
                        },
                        animationSpec = spring(dampingRatio = 0.72f, stiffness = 700f),
                        label = "sendScale"
                    )

                    // ── Schedule send (long-press the send button) ────────────
                    var showScheduleDialog by remember { mutableStateOf(false) }
                    if (showScheduleDialog) {
                        val destination = if (recipientPhone.isNotBlank()) recipientPhone else phone
                        val msgToSend = message
                        ScheduleSendDialog(
                            onDismiss = { showScheduleDialog = false },
                            onConfirm = { triggerAt ->
                                showScheduleDialog = false
                                if (destination.isNotBlank() && msgToSend.isNotBlank()) {
                                    com.autonomousone.messages.sms.ScheduledSms.schedule(
                                        context, destination, msgToSend, triggerAt
                                    )
                                    message = ""
                                    // Scheduled is as good as queued — no draft.
                                    draftRepo.set(draftKey, "")
                                    android.widget.Toast.makeText(
                                        context,
                                        scheduleSuccessToast,
                                        android.widget.Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        )
                    }

                    // ── The Send button (v2.6.8 motion polish) ──────────────
                    // A single touch target (no IconButton + combinedClickable
                    // double-clickable hack). Tap = one Send intent:
                    // beginOwnSend() latches the FAB away FIRST, the
                    // optimistic bubble is inserted immediately, then the
                    // list FOLLOWS the bubble with a short glide —
                    // scrollToItem(3) past long stretches, animate the rest —
                    // and finishOwnSendFollow() un-latches when it settles.
                    Surface(
                        shape = CircleShape,
                        color = Color.Transparent,
                        modifier = Modifier
                            .size(48.dp)
                            .scale(sendScale)
                            .combinedClickable(
                                interactionSource = sendInteractionSource,
                                indication = null,
                                onClick = {
                                    if (!canSend) return@combinedClickable
                                    val destination = if (recipientPhone.isNotBlank()) recipientPhone else phone
                                    val msgToSend = message
                                    val currentImage = attachedImageUri
                                    val currentAudio = attachedAudioUri

                                    message = ""
                                    attachedImageUri = null
                                    attachedAudioUri = null
                                    // Message is leaving as a real send — drop the draft.
                                    draftRepo.set(draftKey, "")

                                    // A single intent: bubble first, the view
                                    // follows it — never jump-then-insert.
                                    val wasFarFromLatest =
                                        listState.firstVisibleItemIndex > 12
                                    val sendingIntoHistory =
                                        viewModel.windowMode == ConversationWindowMode.OLDEST
                                    viewModel.beginOwnSend()

                                    if (currentImage != null) {
                                        viewModel.sendImageMessage(
                                            threadId = threadId,
                                            phone = destination,
                                            imageUri = currentImage,
                                            caption = msgToSend
                                        )
                                    } else if (currentAudio != null) {
                                        viewModel.sendAudioMessage(
                                            threadId = threadId,
                                            phone = destination,
                                            audioUri = currentAudio,
                                            caption = msgToSend
                                        )
                                    } else {
                                        viewModel.sendMessage(
                                            threadId = threadId,
                                            phone = destination,
                                            message = msgToSend,
                                            // Deliberately NOT the chip's value.
                                            //
                                            // Passing the selected line here would make every normal
                                            // send an EXPLICIT one-shot override, which takes precedence
                                            // over the stored preference — so the send path's own
                                            // enforcement would be bypassed on the exact path the user
                                            // types into, and a preference that no longer resolves could
                                            // be silently replaced by a stale id.
                                            //
                                            // The durable preference IS the instruction, and the sender
                                            // reads it by threadId at execution time. This argument is
                                            // only for a first send into a thread that does not exist
                                            // yet, where there is no threadId to store it against.
                                            subscriptionOverride = pendingFirstSendSubId
                                        )
                                    }

                                    // XR-GA-017 feedback: `selected` was reported when the draft was
                                    // inserted; if the user changed it before sending, that edit is
                                    // reported HERE — after the send call, with no influence over it.
                                    // The send path itself (SmsSender / lane / SIM policy) is untouched.
                                    activeSuggestion?.let { card ->
                                        if (msgToSend != card.text) {
                                            suggestionFeedbackPublisher.publish(
                                                SuggestionFeedback(
                                                    threadId = threadId,
                                                    suggestionId = card.id,
                                                    action = SuggestionFeedback.Action.EDITED,
                                                    forMessageRef = card.anchorMessageId,
                                                    editedText = msgToSend,
                                                    conversationGeneration = card.generation
                                                )
                                            )
                                        }
                                        activeSuggestion = null
                                    }

                                    if (sendingIntoHistory) {
                                        // The VM replaces the window with the
                                        // latest one and emits its own Latest
                                        // scroll command; the collector glides
                                        // there. Don't race it — release the
                                        // latch once the window is back in
                                        // LATEST mode (the replace completed).
                                        screenScope.launch {
                                            withTimeoutOrNull(1500) {
                                                while (viewModel.windowMode !=
                                                    ConversationWindowMode.LATEST
                                                ) {
                                                    delay(50)
                                                }
                                            }
                                            viewModel.finishOwnSendFollow()
                                        }
                                    } else {
                                        // LATEST mode: the optimistic bubble is
                                        // already at index 0. Nudge the viewport
                                        // near the edge without animating
                                        // hundreds of rows, then glide onto the
                                        // bubble itself.
                                        screenScope.launch {
                                            if (wasFarFromLatest) {
                                                listState.scrollToItem(3)
                                            }
                                            listState.animateScrollToItem(0)
                                            viewModel.finishOwnSendFollow()
                                        }
                                    }
                                },
                                onLongClick = {
                                    // Long-press send = schedule instead of send now.
                                    if (message.isNotBlank()) showScheduleDialog = true
                                }
                            )
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(4.dp)
                                .clip(CircleShape)
                                .background(
                                    if (canSend) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.2f)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Send,
                                contentDescription = "Send",
                                tint = if (canSend) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .size(20.dp)
                                    .padding(start = 2.dp)
                            )
                        }
                    }
                }
            }
            }
        }

        // ── Attachment Bottom Sheet ──────────────────────────────────────────
        if (showAttachmentSheet) {
            ModalBottomSheet(
                onDismissRequest = { showAttachmentSheet = false },
                sheetState = sheetState,
                containerColor = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 16.dp)
                        .navigationBarsPadding()
                ) {
                    Text(
                        text = stringResource(R.string.conv_share_content),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    Spacer(modifier = Modifier.height(20.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceAround
                    ) {
                        AttachmentOptionItem(
                            icon = Icons.Default.Image,
                            label = stringResource(R.string.conv_attach_gallery),
                            color = Color(0xFF3B82F6),
                            onClick = {
                                showAttachmentSheet = false
                                galleryLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                )
                            }
                        )
                        AttachmentOptionItem(
                            icon = Icons.Default.CameraAlt,
                            label = stringResource(R.string.conv_attach_camera),
                            color = Color(0xFFEC4899),
                            onClick = {
                                showAttachmentSheet = false
                                cameraLauncher.launch(cameraImageUri)
                            }
                        )
                        AttachmentOptionItem(
                            icon = Icons.Default.AudioFile,
                            label = stringResource(R.string.conv_attach_audio),
                            color = Color(0xFF8B5CF6),
                            onClick = {
                                showAttachmentSheet = false
                                audioLauncher.launch("audio/*")
                            }
                        )
                        AttachmentOptionItem(
                            icon = Icons.Default.LocationOn,
                            label = stringResource(R.string.conv_attach_location),
                            color = Color(0xFF10B981),
                            onClick = {
                                showAttachmentSheet = false
                                shareLocation()
                            }
                        )
                    }

                    Spacer(modifier = Modifier.height(20.dp))
                }
            }
        }
    }

    // ── Phone-number action sheet (tap a number inside a message) ───────────
    phoneActionNumber?.let { number ->
        // Dialer/contacts/SM-RIL need ASCII digits; Persian digits break them.
        val asciiNumber = com.autonomousone.messages.utils.DigitNormalizer.toAsciiDigits(number)
        PhoneNumberActionDialog(
            number = number,
            onDismiss = { phoneActionNumber = null },
            onSendSms = {
                phoneActionNumber = null
                navController.navigate(
                    Screen.Conversation.createNewRoute(phone = asciiNumber, name = asciiNumber)
                )
            },
            onCall = {
                phoneActionNumber = null
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$asciiNumber")))
                }
            },
            onAddContact = {
                phoneActionNumber = null
                runCatching {
                    val intent = Intent(android.provider.ContactsContract.Intents.Insert.ACTION).apply {
                        type = android.provider.ContactsContract.RawContacts.CONTENT_TYPE
                        putExtra(android.provider.ContactsContract.Intents.Insert.PHONE, asciiNumber)
                    }
                    context.startActivity(intent)
                }
            },
            onCopy = {
                phoneActionNumber = null
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("number", number))
                android.widget.Toast.makeText(context, copiedToast, android.widget.Toast.LENGTH_SHORT).show()
            }
        )
    }

    if (confirmHideFromWeb) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmHideFromWeb = false },
            title = { Text(stringResource(R.string.conv_hide_from_web_confirm_title)) },
            text = { Text(stringResource(R.string.conv_hide_from_web_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmHideFromWeb = false
                    applyWebVisibility(true)
                }) {
                    Text(stringResource(R.string.conv_hide_from_web))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmHideFromWeb = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (confirmReportSpam) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmReportSpam = false },
            title = { Text(stringResource(R.string.spam_report_title)) },
            text = { Text(stringResource(R.string.spam_report_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmReportSpam = false
                    screenScope.launch {
                        val body = messages.lastOrNull { it.type == 1 }?.message
                        ArchiveRepository(context).unarchiveThread(threadId)
                        spamRepository.reportSpam(threadId, recipientPhone, body)
                        snackbarHostState.showSnackbar(spamReportedMessage)
                        navController.popBackStack()
                    }
                }) {
                    Text(stringResource(R.string.spam_report_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmReportSpam = false }) {
                    Text(stringResource(R.string.spam_report_cancel))
                }
            }
        )
    }

    if (showParticipantActions) {
        ParticipantActionDialog(
            participant = participant,
            onDismiss = { showParticipantActions = false },
            onCall = {
                showParticipantActions = false
                callParticipant()
            },
            onCopy = {
                showParticipantActions = false
                copyParticipantNumber()
            },
            onAddContact = {
                showParticipantActions = false
                addParticipantToContacts()
            },
            onViewContact = {
                showParticipantActions = false
                viewParticipantContact()
            },
            webHidden = webHidden,
            onToggleWebVisibility = {
                showParticipantActions = false
                if (webHidden) applyWebVisibility(false) else confirmHideFromWeb = true
            }
        )
    }
}

@Composable
private fun ParticipantActionDialog(
    participant: ConversationParticipantState,
    onDismiss: () -> Unit,
    onCall: () -> Unit,
    onCopy: () -> Unit,
    onAddContact: () -> Unit,
    onViewContact: () -> Unit,
    webHidden: Boolean,
    onToggleWebVisibility: () -> Unit
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.conv_participant_actions)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(participant.displayName.ifBlank { participant.phone })
                if (participant.phone.isNotBlank() && participant.phone != participant.displayName) {
                    Text(
                        participant.phone,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (participant.hasDialableNumber) {
                    TextButton(onClick = onCopy) { Text(stringResource(R.string.conv_copy_number)) }
                    TextButton(onClick = onCall) { Text(stringResource(R.string.conv_call)) }
                }
                when (ConversationParticipantActions.primaryContactAction(participant)) {
                    ParticipantContactAction.ADD_TO_CONTACTS ->
                        TextButton(onClick = onAddContact) {
                            Text(stringResource(R.string.conv_add_to_contacts))
                        }
                    ParticipantContactAction.VIEW_CONTACT ->
                        TextButton(onClick = onViewContact) {
                            Text(stringResource(R.string.conv_view_contact))
                        }
                    ParticipantContactAction.NONE -> Unit
                }
                TextButton(onClick = onToggleWebVisibility) {
                    Text(
                        stringResource(
                            if (webHidden) R.string.conv_show_on_web
                            else R.string.conv_hide_from_web
                        )
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
        }
    )
}

/**
 * Actions for a phone number detected inside a message body:
 * send SMS, call, add to contacts, copy.
 */
@Composable
private fun PhoneNumberActionDialog(
    number: String,
    onDismiss: () -> Unit,
    onSendSms: () -> Unit,
    onCall: () -> Unit,
    onAddContact: () -> Unit,
    onCopy: () -> Unit
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(number) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                androidx.compose.material3.TextButton(onClick = onSendSms) { Text(stringResource(R.string.conv_send_sms_action)) }
                androidx.compose.material3.TextButton(onClick = onCall) { Text(stringResource(R.string.conv_call)) }
                androidx.compose.material3.TextButton(onClick = onAddContact) { Text(stringResource(R.string.conv_add_to_contacts)) }
                androidx.compose.material3.TextButton(onClick = onCopy) { Text(stringResource(R.string.conv_copy_number)) }
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

@Composable
fun AttachmentOptionItem(
    icon: ImageVector,
    label: String,
    color: Color,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.clickable { onClick() }
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(CircleShape)
                .background(color.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = color,
                modifier = Modifier.size(28.dp)
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}
/**
 * Schedule-send dialog: quick presets + a custom date/time picker.
 * Confirms with the exact epoch-millis trigger time for [ScheduledSms].
 */
@Composable
private fun ScheduleSendDialog(
    onDismiss: () -> Unit,
    onConfirm: (Long) -> Unit
) {
    val context = LocalContext.current
    val inOneHour = stringResource(R.string.sched_in_1_hour)
    val inThreeHours = stringResource(R.string.sched_in_3_hours)
    val tomorrowAtNine = stringResource(R.string.sched_tomorrow_9am)
    val pickDateTime = stringResource(R.string.sched_pick_date_time)
    val changeDateTime = stringResource(R.string.sched_change_date_time)
    var pickedMillis by remember { mutableStateOf<Long?>(null) }

    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sched_dialog_title)) },
        text = {
            Column {
                Text(
                    stringResource(R.string.sched_dialog_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                            inOneHour to 1L,
                            inThreeHours to 3L,
                            tomorrowAtNine to -1L
                        ).forEach { (label, hours) ->
                        androidx.compose.material3.FilterChip(
                            selected = false,
                            onClick = {
                                pickedMillis = when {
                                    hours == -1L -> {
                                        val cal = java.util.Calendar.getInstance().apply {
                                            add(java.util.Calendar.DAY_OF_YEAR, 1)
                                            set(java.util.Calendar.HOUR_OF_DAY, 9)
                                            set(java.util.Calendar.MINUTE, 0)
                                            set(java.util.Calendar.SECOND, 0)
                                        }
                                        cal.timeInMillis
                                    }
                                    else -> System.currentTimeMillis() + hours * 3_600_000L
                                }
                            },
                            label = { Text(label) }
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                TextButton(onClick = {
                    val cal = java.util.Calendar.getInstance()
                    android.app.DatePickerDialog(
                        context,
                        { _, y, m, d ->
                            android.app.TimePickerDialog(
                                context,
                                { _, hh, mm ->
                                    cal.set(y, m, d, hh, mm, 0)
                                    pickedMillis = cal.timeInMillis
                                },
                                cal.get(java.util.Calendar.HOUR_OF_DAY),
                                cal.get(java.util.Calendar.MINUTE),
                                true
                            ).show()
                        },
                        cal.get(java.util.Calendar.YEAR),
                        cal.get(java.util.Calendar.MONTH),
                        cal.get(java.util.Calendar.DAY_OF_MONTH)
                    ).show()
                }) {
                    Text(if (pickedMillis == null) pickDateTime else changeDateTime)
                }
                pickedMillis?.let {
                    Text(
                        text = stringResource(R.string.sched_will_send_fmt, com.autonomousone.messages.utils.formatFullTimestamp(it)),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = pickedMillis != null,
                onClick = { pickedMillis?.let(onConfirm) }
            ) { Text(stringResource(R.string.sched_confirm_button)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

// ── v2.6.9 first-paint helpers ───────────────────────────────────────────

/**
 * v3.4.5 P0-H — the initial load produced nothing.
 *
 * The launch snapshot may stay visible underneath (the bottom-anchored bubble
 * keeps the geometry stable), but the failure and its Retry are on top of it.
 * Before this, that snapshot IS what the user saw, with no way to tell a slow
 * load from a dead one and no way to recover without force-closing the app.
 */
@Composable
private fun ConversationLoadFailure(
    onRetry: () -> Unit,
    snapshot: ConversationLaunchStore.Snapshot?
) {
    Box(modifier = Modifier.fillMaxSize()) {
        if (snapshot != null) {
            LaunchPreview(snapshot = snapshot)
        }
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                tonalElevation = 3.dp,
                modifier = Modifier.padding(horizontal = 28.dp)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = stringResource(R.string.conv_load_error_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.conv_load_error_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    TextButton(onClick = onRetry) {
                        Text(text = stringResource(R.string.action_retry))
                    }
                }
            }
        }
    }
}

/**
 * The handoff frame: Home's latest message, rendered as a real ChatBubble
 * pinned bottom — exactly where the LazyColumn will show it one moment
 * later, so the crossfade is invisible and only history "fills" above.
 */
@Composable
private fun LaunchPreview(snapshot: ConversationLaunchStore.Snapshot) {
    val previewSms = remember(snapshot) {
        Sms(
            id = -1L,
            threadId = snapshot.threadId,
            sender = snapshot.phone,
            message = snapshot.message,
            date = snapshot.date,
            unread = false,
            type = snapshot.type
        )
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 4.dp, vertical = 8.dp),
        contentAlignment = Alignment.BottomCenter
    ) {
        ChatBubble(sms = previewSms)
    }
}

/** Three low-alpha placeholder bubbles. No shimmer — silence, not theater. */
@Composable
private fun QuietConversationSkeleton() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.Bottom,
        horizontalAlignment = Alignment.End
    ) {
        listOf(52, 70, 44).forEach { widthDp ->
            Box(
                modifier = Modifier
                    .padding(vertical = 6.dp)
                    .width(widthDp.dp)
                    .height(34.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
            )
        }
    }
}

/**
 * v0.45b: one FULL-WIDTH GOD AI suggestion preview above the composer.
 *
 * The old one-line `SuggestionChip` showed `text.take(40)` with `maxLines = 1`, so
 * the operator could not read what was about to be sent (clipped text). This card
 * wraps the COMPLETE text (no maxLines, no ellipsis, no horizontal scroll) and offers
 * exactly two explicit actions:
 *  - «ارسال»: send the full text through the existing ViewModel send path;
 *  - «ویرایش»: copy the full text into the composer, send nothing.
 *
 * The text uses the same content-aware RTL/LTR style as the chat bubbles, so a
 * Persian reply starts at the right and reads correctly even in an English UI. The
 * card badge says only that a card is included — the masked digits stay in the data
 * class and are never painted.
 */
@Composable
private fun AiSuggestionPreviewCard(
    suggestion: AiSuggestion,
    onSend: () -> Unit,
    onEdit: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
        tonalElevation = 1.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            if (suggestion.cardMasked != null) {
                Row(
                    modifier = Modifier.padding(bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.CreditCard,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.ai_suggestions_row_card_badge),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            Text(
                text = suggestion.text,
                style = contentAwareTextStyle(
                    suggestion.text,
                    MaterialTheme.typography.bodyLarge
                ),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onEdit) {
                    Text(stringResource(R.string.ai_suggestions_edit_action))
                }
                Button(
                    onClick = onSend,
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp)
                ) {
                    Text(stringResource(R.string.ai_suggestions_send_action))
                }
            }
        }
    }
}

