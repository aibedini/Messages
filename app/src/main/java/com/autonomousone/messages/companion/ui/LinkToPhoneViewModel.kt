package com.autonomousone.messages.companion.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.autonomousone.messages.companion.LinkBlocker
import com.autonomousone.messages.companion.LinkStatus
import com.autonomousone.messages.companion.pairing.PairingFailure
import com.autonomousone.messages.companion.pairing.PairingStage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** What the link screen says about an existing link. Null where storage cannot be read. */
data class LinkInfo(val server: String?, val since: Long?, val batteryRestricted: Boolean = false)

/** What the screen needs from the rest of the app. Every suspend member is safe on the main thread. */
interface LinkActions {
    val status: StateFlow<LinkStatus>
    fun pair(serverUrl: String): Flow<PairingStage>
    suspend fun blocker(): LinkBlocker?
    suspend fun knownServer(): String
    /** Keeps the typed address for the next visit. Does not block. */
    fun rememberServer(url: String)
    suspend fun linkInfo(): LinkInfo
    suspend fun unlink()
    suspend fun resumeUnlink()
    suspend fun turnGatewayOff()
}

sealed interface LinkUiState {
    data object Loading : LinkUiState

    /** Not linked. [failure] is why the last attempt ended. */
    data class Setup(val failure: PairingFailure? = null) : LinkUiState

    data class Blocked(
        val reason: LinkBlocker,
        val turningOff: Boolean = false,
        val turnOffFailed: Boolean = false,
    ) : LinkUiState

    data class Working(val verifying: Boolean) : LinkUiState
    data class Code(val qrText: String, val code: String, val expiresAt: Long) : LinkUiState
    data class Linked(
        val server: String?,
        val since: Long?,
        val unlinkFailed: Boolean = false,
        /** Without the battery exemption, messages may arrive late. */
        val batteryRestricted: Boolean = false,
    ) : LinkUiState
    data class Unlinking(val failed: Boolean = false) : LinkUiState
}

/** Minutes and seconds left, rounded up so 0:00 means expired. */
fun countdown(expiresAt: Long, now: Long): String {
    val seconds = (maxOf(0L, expiresAt - now) + 999) / 1000
    return "%d:%02d".format(seconds / 60, seconds % 60)
}

/** Holds the pairing collection, so rotating the tablet does not restart it. */
class LinkToPhoneViewModel(private val actions: LinkActions) : ViewModel() {

    var address by mutableStateOf("")
        private set

    private val mutable = MutableStateFlow<LinkUiState>(LinkUiState.Loading)
    val state: StateFlow<LinkUiState> = mutable.asStateFlow()

    private var pairing: Job? = null
    private var shown = true
    private var unlinkRunning = false
    private var resumed = false
    private var addressEdited = false

    init {
        viewModelScope.launch {
            val known = actions.knownServer()
            if (address.isBlank()) address = known
        }
        viewModelScope.launch {
            actions.status.collect { status ->
                when (status) {
                    LinkStatus.LINKED -> {
                        resumed = false
                        if (!unlinkRunning) showLinked()
                    }
                    LinkStatus.UNLINKING -> {
                        pairing?.cancel()
                        if (mutable.value !is LinkUiState.Unlinking) mutable.value = LinkUiState.Unlinking()
                        // Left unfinished by an earlier run: nothing here would ever finish it. One
                        // that is running elsewhere makes this wait for it.
                        if (!unlinkRunning && !resumed) {
                            resumed = true
                            retryUnlink()
                        }
                    }
                    LinkStatus.NONE -> {
                        resumed = false
                        if (pairing?.isActive != true) showIdle()
                    }
                }
            }
        }
    }

    fun onAddressChange(value: String) {
        address = value
        addressEdited = true
    }

    /** Also "new code": the old collection is cancelled before another one starts. */
    fun start() {
        val url = address.trim()
        if (url.isEmpty() || actions.status.value != LinkStatus.NONE) return
        pairing?.cancel()
        rememberTyped()
        mutable.value = LinkUiState.Working(verifying = false)
        pairing = viewModelScope.launch {
            actions.pair(url).collect { stage ->
                mutable.value = when (stage) {
                    PairingStage.Preparing -> LinkUiState.Working(verifying = false)
                    is PairingStage.ShowCode -> LinkUiState.Code(stage.qrText, stage.code, stage.expiresAt)
                    PairingStage.Verifying -> LinkUiState.Working(verifying = true)
                    // The link status carries this one.
                    PairingStage.Linked -> return@collect
                    is PairingStage.Failed -> when (stage.reason) {
                        PairingFailure.GATEWAY_ON -> LinkUiState.Blocked(LinkBlocker.GATEWAY_ON)
                        PairingFailure.PRIMARY_ENROLLED -> LinkUiState.Blocked(LinkBlocker.PRIMARY_ENROLLED)
                        PairingFailure.ALREADY_LINKED -> return@collect
                        else -> LinkUiState.Setup(stage.reason)
                    }
                }
            }
        }
    }

    fun onShown() {
        shown = true
    }

    /** The screen is gone (not merely rotated). */
    fun onLeft() {
        shown = false
        rememberTyped()
        cancel()
    }

    /** An address that was only shown is not written back over the stored one. */
    private fun rememberTyped() {
        if (addressEdited) address.trim().takeIf { it.isNotEmpty() }?.let(actions::rememberServer)
    }

    /** Gives up on an attempt in progress; does nothing otherwise. */
    fun cancel() {
        if (pairing?.isActive != true || actions.status.value != LinkStatus.NONE) return
        pairing?.cancel()
        mutable.value = LinkUiState.Setup()
    }

    /** The blocker may have been removed on another screen, or the exemption given. */
    fun refresh() {
        val current = mutable.value
        if (current is LinkUiState.Linked) {
            viewModelScope.launch { showLinked(current.unlinkFailed) }
            return
        }
        if (current !is LinkUiState.Setup && current !is LinkUiState.Blocked) return
        viewModelScope.launch { showIdle((current as? LinkUiState.Setup)?.failure) }
    }

    fun turnGatewayOff() {
        val current = mutable.value as? LinkUiState.Blocked ?: return
        if (current.turningOff || current.reason != LinkBlocker.GATEWAY_ON) return
        mutable.value = LinkUiState.Blocked(LinkBlocker.GATEWAY_ON, turningOff = true)
        viewModelScope.launch {
            attempt { actions.turnGatewayOff() }
            when (val blocker = actions.blocker()) {
                null -> {
                    mutable.value = LinkUiState.Setup()
                    if (shown) start()
                }
                else -> mutable.value = LinkUiState.Blocked(blocker, turnOffFailed = true)
            }
        }
    }

    fun unlink() = end { actions.unlink() }

    fun retryUnlink() = end { actions.resumeUnlink() }

    /** Whatever the attempt did, the link status says where it left the tablet. */
    private fun end(block: suspend () -> Unit) {
        if (unlinkRunning) return
        unlinkRunning = true
        // One attempt is enough: a failed one is retried by the user, not by the status collector.
        resumed = true
        viewModelScope.launch {
            when (val current = mutable.value) {
                is LinkUiState.Linked -> mutable.value = current.copy(unlinkFailed = false)
                is LinkUiState.Unlinking -> mutable.value = LinkUiState.Unlinking()
                else -> Unit
            }
            try {
                attempt(block)
            } finally {
                unlinkRunning = false
            }
            when (actions.status.value) {
                LinkStatus.UNLINKING -> mutable.value = LinkUiState.Unlinking(failed = true)
                LinkStatus.LINKED -> {
                    // Still linked: an unlink that begins elsewhere later has to be finished too.
                    resumed = false
                    showLinked(unlinkFailed = true)
                }
                LinkStatus.NONE -> showIdle()
            }
        }
    }

    private suspend fun showLinked(unlinkFailed: Boolean = false) {
        val info = actions.linkInfo()
        if (actions.status.value == LinkStatus.LINKED) {
            mutable.value = LinkUiState.Linked(info.server, info.since, unlinkFailed, info.batteryRestricted)
        }
    }

    private suspend fun attempt(block: suspend () -> Unit): Boolean = try {
        block()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    private suspend fun showIdle(failure: PairingFailure? = null) {
        val blocker = actions.blocker()
        if (actions.status.value != LinkStatus.NONE || pairing?.isActive == true) return
        if ((mutable.value as? LinkUiState.Blocked)?.turningOff == true) return
        mutable.value = if (blocker != null) LinkUiState.Blocked(blocker) else LinkUiState.Setup(failure)
    }
}
