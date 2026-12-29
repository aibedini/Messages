package com.autonomousone.messages.companion.ui

import android.content.Context
import androidx.core.content.edit
import com.autonomousone.messages.companion.CompanionGate
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.CompanionUnlinker
import com.autonomousone.messages.companion.LinkBlocker
import com.autonomousone.messages.companion.pairing.TabletPairing
import com.autonomousone.messages.gateway.GatewayPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.autonomousone.messages.utils.BatteryExemption
import org.json.JSONObject

/** [LinkActions] over the real link, on IO wherever preferences or the Keystore are read. */
class AndroidLinkActions(context: Context) : LinkActions {
    private val app = context.applicationContext
    private val linkState = CompanionState.get(app)

    override val status = linkState.status

    override fun pair(serverUrl: String) = TabletPairing.create(app).start(serverUrl)

    override suspend fun blocker(): LinkBlocker? = io { CompanionGate.linkBlocker(app) }

    override suspend fun knownServer(): String = io {
        linkState.serverOrigin
            ?: screenPrefs().getString(SERVER, null)
            ?: GatewayPreferences(app).gmwebServerOrigin
    }

    override fun rememberServer(url: String) = screenPrefs().edit { putString(SERVER, url) }

    private fun screenPrefs() = app.getSharedPreferences("link_screen", Context.MODE_PRIVATE)

    override suspend fun linkInfo(): LinkInfo = io {
        val issuedAt = linkState.certificate
            ?.let { runCatching { JSONObject(it).optLong("issuedAt") }.getOrNull() }
        LinkInfo(linkState.serverOrigin, issuedAt?.takeIf { it > 0 }, !BatteryExemption.isGranted(app))
    }

    override suspend fun unlink() = io { CompanionUnlinker.get(app).unlink(linkState.deviceId) }

    override suspend fun resumeUnlink() = io { CompanionUnlinker.get(app).resume() }

    override suspend fun turnGatewayOff() = io { CompanionGate.turnGatewayOff(app) }

    private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }

    private companion object {
        const val SERVER = "server"
    }
}
