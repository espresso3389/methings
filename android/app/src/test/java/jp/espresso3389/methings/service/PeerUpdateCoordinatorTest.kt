package jp.espresso3389.methings.service

import jp.espresso3389.methings.update.OtaProgressState
import jp.espresso3389.methings.update.PeerApkInfo
import jp.espresso3389.methings.update.PeerBuildTrust
import jp.espresso3389.methings.update.UpdateManifest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

class PeerUpdateCoordinatorTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val apk = PeerApkInfo(286, "2.0.0-alpha286", 95_000_000L, "ab".repeat(32))
    private val official = UpdateManifest(286, "2.0.0-alpha286", "https://example.com/a.apk", apk.sha256, 1L, "", "")

    @After fun tearDown() = scope.cancel()

    /** A device whose app is replaced by [restart], which forgets everything held in memory. */
    private inner class Device(var version: Int, var published: UpdateManifest? = official) {
        @Volatile var ota = OtaProgressState()
        @Volatile var reachable = true
        @Volatile var agentReady = true
        val installs = CopyOnWriteArrayList<PeerBuildTrust>()
        val transfers = CopyOnWriteArrayList<String>()
        val finished = CopyOnWriteArrayList<OutgoingUpdateSend>()
        val clock = AtomicLong(System.currentTimeMillis())
        lateinit var peer: Device
        @Volatile var updates = boot()

        fun boot() = PeerUpdateCoordinator(
            localVersionCode = version,
            scope = scope,
            callPeer = { _, method, path, query, body -> peer.serve(method, path, query, body) },
            localApk = { apk },
            fetchOfficial = { published },
            updateState = { ota },
            startUpdate = { _, _, trust, _ -> installs.add(trust); ota = OtaProgressState(phase = "downloading", percent = 40) },
            transfer = { body -> transfers.add(body); 200 to """{"ok":true,"mode":"handoff","session_title":"App (from @a)"}""" },
            onSendFinished = { finished.add(it) },
            pollMs = 5L,
            agentReadyTimeoutMs = 2_000L,
            now = { clock.get() },
        )

        fun restart(newVersion: Int) {
            version = newVersion
            ota = OtaProgressState()
            updates = boot()
            reachable = true
        }

        fun serve(method: String, path: String, query: String, body: JSONObject?): Pair<Int, JSONObject>? = when {
            !reachable -> null
            path == "/peers/ping" -> 200 to JSONObject().put("ok", true).put("app_version_code", version).put("agent_ready", agentReady)
            method == "POST" -> updates.receiveOffer("a", "Pixel", body!!)
            else -> updates.offerStatus("a", query.removePrefix("id="))
        }

        fun incoming(): JSONObject? = updates.toStateJson().optJSONObject("incoming")
        fun outgoing(): JSONObject = updates.toStateJson().getJSONObject("outgoing")
    }

    private fun pair(receiverVersion: Int = 285, published: UpdateManifest? = official): Pair<Device, Device> {
        val sender = Device(286)
        val receiver = Device(receiverVersion, published)
        sender.peer = receiver
        receiver.peer = sender
        return sender to receiver
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000L
        while (!condition()) {
            assertTrue("timed out waiting for $what", System.nanoTime() < end)
            Thread.sleep(3)
        }
    }

    private fun Device.send(): String =
        updates.startSend("b", "Fold", "App", JSONObject().put("id", "app")).second.getJSONObject("send").getString("id")

    private fun Device.awaitCheckedOffer(): String {
        waitFor("offer") { incoming()?.optString("trust").orEmpty().let { it.isNotEmpty() && it != "checking" } }
        return incoming()!!.getString("id")
    }

    @Test
    fun updatesTheReceiverAfterApprovalThenSendsOnceItsAgentIsReady() {
        val (sender, receiver) = pair()
        sender.send()
        val offerId = receiver.awaitCheckedOffer()
        assertEquals("official", receiver.incoming()!!.getString("trust"))
        assertTrue("nothing may be installed before approval", receiver.installs.isEmpty())

        assertEquals(200, receiver.updates.acceptOffer(offerId, allowUnverified = false).first)
        assertEquals(listOf(PeerBuildTrust.OFFICIAL), receiver.installs)
        waitFor("progress") { sender.outgoing().let { it.getString("phase") == "updating" && it.getInt("percent") == 40 } }

        receiver.reachable = false
        waitFor("restart") { sender.outgoing().getString("phase") == "restarting" }
        receiver.agentReady = false
        receiver.restart(286)
        waitFor("sending") { sender.outgoing().getString("phase") == "sending" }
        Thread.sleep(30)
        assertTrue("must wait for the agent", sender.transfers.isEmpty())
        receiver.agentReady = true
        waitFor("done") { sender.finished.isNotEmpty() }
        assertEquals("done", sender.finished.single().phase)
        assertEquals(1, sender.transfers.size)
        assertEquals("App (from @a)", sender.outgoing().getJSONObject("result").getString("session_title"))
    }

    @Test
    fun declinedOrFailedUpdatesSendNothing() {
        val (sender, receiver) = pair()
        sender.send()
        receiver.updates.declineOffer(receiver.awaitCheckedOffer())
        waitFor("declined") { sender.finished.size == 1 }
        assertEquals("offer_declined", sender.finished.last().error)

        sender.send()
        receiver.updates.acceptOffer(receiver.awaitCheckedOffer(), false)
        receiver.ota = OtaProgressState(phase = "error", error = "INSTALL_FAILED")
        waitFor("failed") { sender.finished.size == 2 }
        assertEquals("INSTALL_FAILED", sender.finished.last().error)

        // Restarted without having installed anything
        sender.send()
        receiver.ota = OtaProgressState()
        waitFor("offer") { receiver.incoming() != null || sender.finished.size == 3 }
        if (sender.finished.size == 2) receiver.restart(285)
        waitFor("lost") { sender.finished.size == 3 }
        assertEquals("error", sender.finished.last().phase)
        assertTrue(sender.transfers.isEmpty())
    }

    @Test
    fun unverifiedBuildsNeedExplicitConfirmation() {
        val (sender, receiver) = pair(published = null)
        sender.send()
        val id = receiver.awaitCheckedOffer()
        assertEquals("offline", receiver.incoming()!!.getString("trust"))
        assertEquals("confirmation_required", receiver.updates.acceptOffer(id, false).second.getString("error"))
        assertTrue(receiver.installs.isEmpty())
        assertEquals(200, receiver.updates.acceptOffer(id, true).first)
        assertEquals("offer_expired", receiver.updates.acceptOffer(id, true).second.getString("error"))
        assertEquals(1, receiver.installs.size)
    }

    @Test
    fun cancellingWithdrawsTheOffer() {
        val (sender, receiver) = pair()
        val id = sender.send()
        val offerId = receiver.awaitCheckedOffer()
        waitFor("waiting") { sender.outgoing().getString("phase") == "waiting_approval" }
        assertTrue(sender.updates.startSend("b", "Fold", "Other", JSONObject()).second.getBoolean("already_running"))
        assertEquals(200, sender.updates.cancelSend(id).first)
        waitFor("withdrawn") { receiver.incoming() == null }
        assertEquals("offer_expired", receiver.updates.acceptOffer(offerId, true).second.getString("error"))
        assertEquals("cancelled", sender.outgoing().getString("phase"))
        assertTrue(sender.transfers.isEmpty())
        assertTrue(sender.finished.isEmpty())
    }

    @Test
    fun offersAreValidatedExpireAndStayPrivateToTheirSender() {
        val (_, receiver) = pair()
        fun offer(peer: String, json: JSONObject = apk.toJson()) = receiver.updates.receiveOffer(peer, peer, json)
        assertEquals(400, offer("a", JSONObject()).first)
        assertEquals("already_up_to_date", offer("a", apk.copy(versionCode = 285).toJson()).second.getString("error"))

        val id = offer("a").second.getString("id")
        assertEquals("offer_pending", offer("c").second.getString("error"))
        assertEquals(404, receiver.updates.offerStatus("c", id).first)
        offer("c", JSONObject().put("cancel", id))
        assertEquals("another peer cannot withdraw it", "pending", receiver.updates.offerStatus("a", id).second.getString("status"))

        receiver.awaitCheckedOffer()
        receiver.clock.addAndGet(PeerUpdateCoordinator.OFFER_TTL_MS + 1)
        assertEquals("offer_expired", receiver.updates.acceptOffer(id, true).second.getString("error"))
        assertEquals("expired", receiver.updates.offerStatus("a", id).second.getString("status"))

        receiver.ota = OtaProgressState(phase = "installing")
        assertEquals("update_in_progress", offer("a").second.getString("error"))
        assertTrue(receiver.installs.isEmpty())
    }

    @Test
    fun sendsRightAwayWhenThePeerIsAlreadyCurrent() {
        val (sender, receiver) = pair(receiverVersion = 286)
        sender.send()
        waitFor("done") { sender.finished.isNotEmpty() }
        assertEquals("done", sender.finished.single().phase)
        assertEquals(null, receiver.incoming())
        assertFalse(sender.outgoing().getBoolean("busy"))
    }
}
