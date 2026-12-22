package jp.espresso3389.methings.service

import jp.espresso3389.methings.update.OtaProgressState
import jp.espresso3389.methings.update.PeerApkInfo
import jp.espresso3389.methings.update.PeerAppUpdate
import jp.espresso3389.methings.update.PeerBuildTrust
import jp.espresso3389.methings.update.UpdateManifest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

/** Another device's proposal to update this one. Nothing is downloaded until the user accepts it here. */
data class IncomingUpdateOffer(
    val id: String,
    val peerId: String,
    val peerName: String,
    val info: PeerApkInfo,
    val createdAtMs: Long,
    val status: String = "pending", // pending | accepted | declined | cancelled | expired
    val trust: PeerBuildTrust? = null, // null while the published release is being checked
    val official: UpdateManifest? = null,
)

/** A transfer held back until the destination has been updated. */
data class OutgoingUpdateSend(
    val id: String,
    val peerId: String,
    val peerName: String,
    val title: String,
    val phase: String = "offering", // offering | waiting_approval | updating | restarting | sending | done | error | cancelled
    val percent: Int = 0,
    val error: String = "",
    val result: JSONObject? = null,
) {
    val busy: Boolean get() = phase !in setOf("done", "error", "cancelled")

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("peer_id", peerId)
        put("peer_name", peerName)
        put("title", title)
        put("phase", phase)
        put("busy", busy)
        put("percent", percent)
        put("error", error)
        if (result != null) put("result", result)
    }
}

/**
 * Brings the older of two paired devices up to date before a transfer.
 *
 * The sending device proposes its version. The receiving device asks its user, updates itself and
 * restarts, and the sending device then delivers the held transfer.
 */
class PeerUpdateCoordinator(
    private val localVersionCode: Int,
    private val scope: CoroutineScope,
    /** Returns the HTTP status and JSON body, or null when the peer cannot be reached. */
    private val callPeer: (peerId: String, method: String, path: String, query: String, body: JSONObject?) -> Pair<Int, JSONObject>?,
    private val localApk: () -> PeerApkInfo?,
    private val fetchOfficial: suspend () -> UpdateManifest?,
    private val updateState: () -> OtaProgressState,
    private val startUpdate: (peerId: String, info: PeerApkInfo, trust: PeerBuildTrust, official: UpdateManifest?) -> Unit,
    private val transfer: (body: String) -> Pair<Int, String>,
    private val onOfferReceived: (IncomingUpdateOffer) -> Unit = {},
    private val onOfferClosed: () -> Unit = {},
    private val onSendFinished: (OutgoingUpdateSend) -> Unit = {},
    private val pollMs: Long = 2_000L,
    private val agentReadyTimeoutMs: Long = 90_000L,
    private val now: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val OFFER_TTL_MS = 10L * 60L * 1000L
        private const val UPDATE_TIMEOUT_MS = 20L * 60L * 1000L
        private const val MAX_LOST_POLLS = 5
    }

    private val lock = Any()
    private var incoming: IncomingUpdateOffer? = null
    private var outgoing: OutgoingUpdateSend? = null
    private var outgoingOfferId = ""
    private var outgoingJob: Job? = null

    // ---- Receiving device ----

    fun receiveOffer(peerId: String, peerName: String, body: JSONObject): Pair<Int, JSONObject> {
        val cancelId = body.optString("cancel", "")
        if (cancelId.isNotEmpty()) {
            closeOffer(cancelId, "cancelled", peerId)
            return 200 to JSONObject().put("ok", true)
        }
        val info = PeerApkInfo.fromJson(body) ?: return fail(400, "invalid_offer")
        if (info.versionCode <= localVersionCode) return fail(409, "already_up_to_date")
        if (updateState().isBusy()) return fail(409, "update_in_progress")
        val offer = synchronized(lock) {
            val cur = currentOfferLocked()
            if (cur != null && cur.status == "pending" && cur.peerId != peerId) return fail(409, "offer_pending")
            IncomingUpdateOffer(UUID.randomUUID().toString(), peerId, peerName, info, now()).also { incoming = it }
        }
        scope.launch {
            val official = fetchOfficial()
            synchronized(lock) {
                val cur = incoming
                if (cur?.id == offer.id) {
                    incoming = cur.copy(
                        trust = PeerAppUpdate.assessTrust(info, official),
                        official = official,
                    )
                }
            }
        }
        onOfferReceived(offer)
        return 200 to JSONObject().put("ok", true).put("id", offer.id)
    }

    fun offerStatus(peerId: String, id: String): Pair<Int, JSONObject> {
        val offer = synchronized(lock) { currentOfferLocked() }
        if (offer == null || offer.id != id || offer.peerId != peerId) return fail(404, "unknown_offer")
        val out = JSONObject().put("ok", true).put("status", offer.status)
        if (offer.status == "accepted") {
            val st = updateState()
            when (st.phase) {
                "error" -> out.put("status", "error").put("error", st.error)
                "idle" -> out.put("status", "cancelled")
                else -> out.put("phase", st.phase).put("percent", st.percent)
            }
        }
        return 200 to out
    }

    fun acceptOffer(id: String, allowUnverified: Boolean): Pair<Int, JSONObject> {
        val offer = synchronized(lock) {
            val cur = currentOfferLocked()
            if (cur == null || cur.id != id || cur.status != "pending") return fail(409, "offer_expired")
            val trust = cur.trust ?: return fail(409, "verification_pending")
            if (trust.needsConfirmation && !allowUnverified) return fail(409, "confirmation_required")
            if (updateState().isBusy()) return fail(409, "update_in_progress")
            startUpdate(cur.peerId, cur.info, trust, cur.official)
            cur.copy(status = "accepted").also { incoming = it }
        }
        onOfferClosed()
        return 200 to JSONObject().put("ok", true).put("id", offer.id)
    }

    fun declineOffer(id: String): Pair<Int, JSONObject> {
        closeOffer(id, "declined", null)
        return 200 to JSONObject().put("ok", true)
    }

    private fun closeOffer(id: String, status: String, peerId: String?) {
        synchronized(lock) {
            val cur = currentOfferLocked()
            if (cur == null || cur.id != id || cur.status != "pending") return
            if (peerId != null && cur.peerId != peerId) return
            incoming = cur.copy(status = status)
        }
        onOfferClosed()
    }

    private fun currentOfferLocked(): IncomingUpdateOffer? {
        val cur = incoming ?: return null
        if (cur.status == "pending" && now() - cur.createdAtMs > OFFER_TTL_MS) {
            incoming = cur.copy(status = "expired")
        }
        return incoming
    }

    // ---- Sending device ----

    /** Starts the held transfer, or returns the one already in progress. */
    fun startSend(peerId: String, peerName: String, title: String, transferBody: JSONObject): Pair<Int, JSONObject> {
        val send = synchronized(lock) {
            outgoing?.takeIf { it.busy }?.let {
                return 200 to JSONObject().put("ok", true).put("already_running", true).put("send", it.toJson())
            }
            outgoingOfferId = ""
            OutgoingUpdateSend(UUID.randomUUID().toString(), peerId, peerName, title).also {
                outgoing = it
                outgoingJob = scope.launch { runSend(it, transferBody) }
            }
        }
        return 200 to JSONObject().put("ok", true).put("send", send.toJson())
    }

    fun cancelSend(id: String): Pair<Int, JSONObject> {
        val (peerId, offerId) = synchronized(lock) {
            val cur = outgoing
            if (cur == null || cur.id != id || !cur.busy) return fail(409, "not_running")
            if (cur.phase == "sending") return fail(409, "already_sending")
            outgoingJob?.cancel()
            outgoing = cur.copy(phase = "cancelled")
            cur.peerId to outgoingOfferId
        }
        if (offerId.isNotEmpty()) {
            scope.launch { callPeer(peerId, "POST", "/peers/app_update/offer", "", JSONObject().put("cancel", offerId)) }
        }
        return 200 to JSONObject().put("ok", true)
    }

    private class SendFailed(message: String) : Exception(message)

    private suspend fun runSend(send: OutgoingUpdateSend, transferBody: JSONObject) {
        val finished = try {
            bringPeerUpToDate(send)
            // Fails when the user cancelled in the meantime.
            if (!advance(send.id) { it.copy(phase = "sending", percent = 0) }) return
            awaitPeerAgent(send.peerId)
            val (code, text) = transfer(transferBody.toString())
            val json = runCatching { JSONObject(text) }.getOrNull() ?: JSONObject()
            if (code !in 200..299 || !json.optBoolean("ok", false)) {
                throw SendFailed(json.optString("error", "").ifBlank { "transfer_failed" })
            }
            advance(send.id) { it.copy(phase = "done", percent = 100, result = json) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            advance(send.id) { it.copy(phase = "error", error = e.message ?: e.javaClass.simpleName) }
        }
        if (finished) synchronized(lock) { outgoing }?.let(onSendFinished)
    }

    private suspend fun bringPeerUpToDate(send: OutgoingUpdateSend) {
        val info = localApk() ?: throw SendFailed("apk_unavailable")
        val (code, offer) = callPeer(send.peerId, "POST", "/peers/app_update/offer", "", info.toJson())
            ?: throw SendFailed("peer_unreachable")
        if (code !in 200..299) {
            val error = offer.optString("error", "")
            if (error == "already_up_to_date") return
            throw SendFailed(error.ifBlank { "offer_failed" })
        }
        val offerId = offer.optString("id", "")
        synchronized(lock) { outgoingOfferId = offerId }
        if (!advance(send.id) { it.copy(phase = "waiting_approval") }) {
            // Cancelled before the peer had answered.
            callPeer(send.peerId, "POST", "/peers/app_update/offer", "", JSONObject().put("cancel", offerId))
            return
        }

        var accepted = false
        var lostPolls = 0
        var deadline = now() + OFFER_TTL_MS + 30_000L
        while (now() < deadline) {
            delay(pollMs)
            val status = callPeer(send.peerId, "GET", "/peers/app_update/offer_status", "id=$offerId", null)
            if (status != null && status.first in 200..299) {
                lostPolls = 0
                val json = status.second
                when (val s = json.optString("status", "")) {
                    "pending" -> Unit
                    "accepted" -> {
                        if (!accepted) deadline = now() + UPDATE_TIMEOUT_MS
                        accepted = true
                        advance(send.id) { it.copy(phase = "updating", percent = json.optInt("percent", 0)) }
                    }
                    "error" -> throw SendFailed(json.optString("error", "").ifBlank { "peer_update_failed" })
                    else -> throw SendFailed("offer_$s")
                }
                continue
            }
            // The peer forgets the offer when it restarts, so its version tells whether the update went in.
            val ping = callPeer(send.peerId, "GET", "/peers/ping", "", null)
            if (ping == null || ping.first !in 200..299) {
                if (accepted) advance(send.id) { it.copy(phase = "restarting") }
                continue
            }
            if (ping.second.optInt("app_version_code", 0) >= info.versionCode) return
            if (status != null && ++lostPolls >= MAX_LOST_POLLS) {
                throw SendFailed(if (accepted) "peer_update_failed" else "offer_expired")
            }
        }
        throw SendFailed(if (accepted) "peer_update_timeout" else "offer_expired")
    }

    /** Linux starts after the app does. Sending earlier would still work, but the agent could not begin. */
    private suspend fun awaitPeerAgent(peerId: String) {
        val deadline = now() + agentReadyTimeoutMs
        while (now() < deadline) {
            val ping = callPeer(peerId, "GET", "/peers/ping", "", null)
            if (ping != null && ping.second.optBoolean("agent_ready", false)) return
            delay(pollMs)
        }
    }

    private fun advance(id: String, change: (OutgoingUpdateSend) -> OutgoingUpdateSend): Boolean = synchronized(lock) {
        val cur = outgoing?.takeIf { it.id == id && it.busy } ?: return false
        outgoing = change(cur)
        true
    }

    fun toStateJson(): JSONObject = synchronized(lock) {
        val offer = currentOfferLocked()?.takeIf { it.status == "pending" }
        JSONObject()
            .put(
                "incoming",
                if (offer == null) JSONObject.NULL else JSONObject().apply {
                    put("id", offer.id)
                    put("peer_name", offer.peerName)
                    put("version_name", offer.info.versionName)
                    put("size_bytes", offer.info.sizeBytes)
                    put("trust", offer.trust?.id ?: "checking")
                    put("official_version", offer.official?.versionName ?: "")
                },
            )
            .put("outgoing", outgoing?.toJson() ?: JSONObject.NULL)
    }

    private fun fail(status: Int, error: String) = status to JSONObject().put("ok", false).put("error", error)
}
