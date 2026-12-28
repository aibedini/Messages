package com.autonomousone.messages.companion.send

import android.content.Context
import com.autonomousone.messages.companion.CompanionBarrier
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.CompanionUnlinker
import com.autonomousone.messages.companion.net.ApiResult
import com.autonomousone.messages.companion.net.CompanionApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A send-capable line of the phone. [simRef] null means it cannot be chosen. */
data class PhoneLine(
    val simRef: String?,
    val slotIndex: Int,
    val displayName: String,
    val carrierName: String,
    /** The phone's system default. A send with no SIM chosen may still use the app's own setting there. */
    val isDefaultSms: Boolean,
)

enum class SimDiscovery { OK, NOT_REPORTED, UNAVAILABLE, NO_ACTIVE_SIM }

enum class Freshness { FRESH, STALE, OLD, NEVER_REPORTED }

/** [UNKNOWN]: this tablet has no recent answer about the phone. */
enum class Presence { ONLINE, STALE, OFFLINE, NEVER_SEEN, UNKNOWN }

data class PhoneLinesState(
    val lines: List<PhoneLine> = emptyList(),
    val discovery: SimDiscovery = SimDiscovery.NOT_REPORTED,
    val freshness: Freshness = Freshness.NEVER_REPORTED,
    val presence: Presence = Presence.UNKNOWN,
    /** When the server last had telemetry from the phone. */
    val lastSeenAt: Long? = null,
) {
    val defaultLine: PhoneLine? get() = lines.firstOrNull { it.isDefaultSms }
}

/**
 * The line the user sees for a send. A UI that names a SIM, pinned or picked, passes [Sim] with it,
 * so that a change in between refuses the send instead of moving it to another line.
 */
sealed interface LineChoice {
    /** No SIM named: the conversation's pinned one, else whatever the phone uses by default. */
    data object Default : LineChoice
    data class Sim(val simRef: String) : LineChoice
}

enum class SendRejection {
    NOT_LINKED,
    EMPTY_BODY,
    NO_RECIPIENT,
    /** A branded sender or other address that is not a number. */
    NOT_REPLYABLE,
    SEND_NOT_ALLOWED,
    /** The conversation is pinned to a different SIM than the one chosen. */
    PINNED_TO_OTHER_SIM,
    SIM_UNAVAILABLE,
    NO_ACTIVE_SIM,
    /** Without the phone's thread id the phone would ignore the SIM rules. */
    THREAD_UNAVAILABLE,
    PHONE_NEVER_SEEN,
    STORAGE,
}

/** Port of `resolveSimRouting` and the SIM states of `deriveSendReadiness`. */
object LineRouting {

    sealed interface Route {
        /** [simRef] null: the command names no SIM. [line] is the line to show, when one is known. */
        data class Send(val simRef: String?, val line: PhoneLine?) : Route
        data class Blocked(val reason: SendRejection) : Route
    }

    /** Current news from the phone that does not list this SIM among its usable ones. */
    fun knownInactive(state: PhoneLinesState, simRef: String): Boolean =
        state.freshness == Freshness.FRESH &&
            (state.discovery == SimDiscovery.OK || state.discovery == SimDiscovery.NO_ACTIVE_SIM) &&
            state.lines.none { it.simRef == simRef }

    fun route(state: PhoneLinesState, preferredSimRef: String?, choice: LineChoice): Route {
        val chosen = (choice as? LineChoice.Sim)?.simRef
        val pinned = preferredSimRef?.takeIf { it.isNotBlank() }
        if (pinned != null && chosen != null && chosen != pinned) {
            return Route.Blocked(SendRejection.PINNED_TO_OTHER_SIM)
        }
        val wanted = pinned ?: chosen
        if (wanted == null) {
            val none = state.freshness == Freshness.FRESH && state.discovery == SimDiscovery.NO_ACTIVE_SIM
            return if (none) Route.Blocked(SendRejection.NO_ACTIVE_SIM) else Route.Send(null, state.defaultLine)
        }
        // A named SIM is never replaced by another one. With old news or a phone that is away it
        // waits under that name: the phone checks it before sending and refuses if it is gone.
        val line = state.lines.firstOrNull { it.simRef == wanted }
        if (line == null && knownInactive(state, wanted)) return Route.Blocked(SendRejection.SIM_UNAVAILABLE)
        return Route.Send(wanted, line)
    }
}

interface LinesApi {
    suspend fun telemetry(): ApiResult<JSONObject>
    suspend fun phoneStatus(): ApiResult<JSONObject>
}

class LinesSession(val deviceId: String, val api: LinesApi)

/** The phone's SIM lines and presence, from its telemetry. Held in memory only. */
class PhoneLines(
    private val barrier: CompanionBarrier,
    private val openSession: () -> LinesSession?,
    private val onRevoked: suspend (deviceId: String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** [stale]: the latest request for it failed. */
    private class Telemetry(val json: JSONObject?, val stale: Boolean = false)

    private class Status(val presence: String?, val freshness: String?, val at: Long)

    private class Known(val deviceId: String, val telemetry: Telemetry? = null, val status: Status? = null)

    @Volatile private var known: Known? = null

    /** Refreshes while collected. */
    fun observe(): Flow<PhoneLinesState> = flow {
        while (true) {
            emit(refresh())
            delay(REFRESH_MS)
        }
    }.distinctUntilChanged()

    /** The last answers, aged to now. */
    fun current(): PhoneLinesState {
        val known = known ?: return PhoneLinesState()
        // What a previous link knew is not this phone.
        if (runCatching { openSession()?.deviceId }.getOrNull() != known.deviceId) return PhoneLinesState()
        val now = clock()
        val telemetry = known.telemetry?.json
        val status = known.status?.takeIf { now - it.at <= CURRENT_MS }
        val receivedAt = telemetry?.opt("receivedAt").let { (it as? Number)?.toLong() }?.takeIf { it > 0 }
        val age = receivedAt?.let { (now - it).coerceAtLeast(0) }
        val reported = known.status?.freshness?.let { name -> Freshness.entries.firstOrNull { it.name == name } }
        val verdict = when {
            // The server's verdict ages from when it was given.
            reported == Freshness.FRESH && status == null -> Freshness.STALE
            reported != null -> reported
            age == null -> Freshness.NEVER_REPORTED
            age <= CURRENT_MS -> Freshness.FRESH
            age <= DAY_MS -> Freshness.STALE
            else -> Freshness.OLD
        }
        // Lines this tablet could not read again are never current, whatever the status says.
        val unread = known.telemetry?.stale != false
        val freshness = if (unread && verdict == Freshness.FRESH) Freshness.STALE else verdict
        val presence = when {
            status?.presence != null -> Presence.entries.firstOrNull { it.name == status.presence } ?: Presence.UNKNOWN
            known.status != null || age == null -> Presence.UNKNOWN
            age <= CURRENT_MS -> Presence.ONLINE
            age <= STALE_MS -> Presence.STALE
            else -> Presence.OFFLINE
        }
        val sims = telemetry?.optJSONObject("smsSubscriptions")
        val items = sims?.optJSONArray("items")
        val lines = (0 until (items?.length() ?: 0)).mapNotNull { items?.optJSONObject(it) }
            .filter { it.opt("isActive") == true && it.opt("sendCapable") != false }
            .map {
                PhoneLine(
                    simRef = (it.opt("simRef") as? String)?.takeIf(String::isNotEmpty),
                    slotIndex = it.optInt("slotIndex"),
                    displayName = it.opt("displayName") as? String ?: "",
                    carrierName = it.opt("carrierName") as? String ?: "",
                    isDefaultSms = it.opt("isDefaultSms") == true,
                )
            }
        val discovery = when {
            sims == null -> SimDiscovery.NOT_REPORTED
            sims.opt("available") != true -> SimDiscovery.UNAVAILABLE
            lines.isEmpty() -> SimDiscovery.NO_ACTIVE_SIM
            else -> SimDiscovery.OK
        }
        return PhoneLinesState(lines, discovery, freshness, presence, receivedAt)
    }

    /** Asks the server; what it does not answer keeps its last value. */
    suspend fun refresh(): PhoneLinesState {
        var revoked: String? = null
        try {
            withContext(Dispatchers.IO) {
                val session = openSession()
                if (session == null) {
                    known = null
                    return@withContext
                }
                barrier.cancellable {
                    val (telemetry, status) = coroutineScope {
                        val telemetry = async { session.api.telemetry() }
                        val status = async { session.api.phoneStatus() }
                        telemetry.await() to status.await()
                    }
                    if (telemetry == ApiResult.Revoked || status == ApiResult.Revoked) {
                        revoked = session.deviceId
                        known = null
                    } else {
                        remember(session.deviceId, telemetry, status)
                    }
                }
            }
            revoked?.let { onRevoked(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // An unreadable link or a failed wipe: the lines stay as they were and age.
        }
        return withContext(Dispatchers.IO) { current() }
    }

    private fun remember(deviceId: String, telemetry: ApiResult<JSONObject>, status: ApiResult<JSONObject>) {
        val old = known?.takeIf { it.deviceId == deviceId }
        val now = clock()
        known = Known(
            deviceId,
            if (telemetry is ApiResult.Ok) Telemetry(telemetry.value.optJSONObject("telemetry"))
            else old?.telemetry?.let { Telemetry(it.json, stale = true) },
            if (status is ApiResult.Ok) {
                Status(
                    status.value.optJSONObject("phone")?.opt("state") as? String,
                    status.value.optJSONObject("telemetry")?.opt("state") as? String,
                    now,
                )
            } else old?.status,
        )
    }

    companion object {
        private const val REFRESH_MS = 30_000L
        private const val CURRENT_MS = 90_000L
        private const val STALE_MS = 180_000L
        private const val DAY_MS = 24 * 3_600_000L

        @Volatile private var instance: PhoneLines? = null

        fun get(context: Context): PhoneLines = instance ?: synchronized(this) {
            val app = context.applicationContext
            instance ?: PhoneLines(
                barrier = CompanionBarrier.get(app),
                openSession = { open(CompanionState.get(app)) },
                onRevoked = { CompanionUnlinker.get(app).unlink(it, notifyServer = false) },
            ).also { instance = it }
        }

        private fun open(state: CompanionState): LinesSession? {
            if (!state.isLinked) return null
            val api = CompanionApi(checkNotNull(state.serverOrigin), state::token)
            return LinesSession(
                checkNotNull(state.deviceId),
                object : LinesApi {
                    override suspend fun telemetry() = api.telemetry()
                    override suspend fun phoneStatus() = api.phoneStatus()
                },
            )
        }
    }
}
