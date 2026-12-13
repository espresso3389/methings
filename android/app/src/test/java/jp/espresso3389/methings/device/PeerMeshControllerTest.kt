package jp.espresso3389.methings.device

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64

class PeerMeshControllerTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun mutualQrPairingExchangesIndependentKeysAndConsumesInvite() {
        var standbyA = false
        var standbyB = false
        lateinit var deviceA: PeerMeshController

        deviceA = PeerMeshController(
            storeFile = File(temp.root, "peers_a.json"),
            localModel = "Pixel 11 Pro",
            localNameProvider = { "Pixel 11 Pro" },
            ensureRelaySid = { "sid_device_a_0001" },
            onStandbyChanged = { standbyA = it },
            isMeshConnectedProvider = { true },
            meshErrorProvider = { "" },
        )

        val deviceB = PeerMeshController(
            storeFile = File(temp.root, "peers_b.json"),
            localModel = "Galaxy Z Fold8",
            localNameProvider = { "espressoZ Fold8" },
            ensureRelaySid = { "sid_device_b_0002" },
            onStandbyChanged = { standbyB = it },
            isMeshConnectedProvider = { true },
            meshErrorProvider = { "" },
            e2eeTransport = { relaySid, kid, keyBytes, plainReq, _ ->
                assertEquals("sid_device_a_0001", relaySid)
                val auth = deviceA.resolveIncomingKey(kid)
                    ?: return@PeerMeshController PeerRpcResponse(403, JSONObject(), """{"ok":false,"error":"unknown_peer_key"}""".toByteArray())
                assertTrue(auth.isInvite)
                assertTrue(auth.keyBytes.contentEquals(keyBytes))
                val path = plainReq.optString("path", "")
                val body = String(Base64.getDecoder().decode(plainReq.optString("body_b64", "")), StandardCharsets.UTF_8)
                val res = when (path) {
                    "/peers/handshake" -> deviceA.handleIncomingHandshake(kid, JSONObject(body))
                    "/peers/handshake_status" -> deviceA.handleIncomingHandshakeStatus(kid, JSONObject(body))
                    else -> Result.failure(IllegalStateException("forbidden_path"))
                }
                res.fold(
                    onSuccess = { PeerRpcResponse(200, JSONObject(), it.toString().toByteArray(StandardCharsets.UTF_8)) },
                    onFailure = { PeerRpcResponse(403, JSONObject(), JSONObject().put("ok", false).put("error", it.message).toString().toByteArray()) },
                )
            },
            pairingPollIntervalMs = 10L,
        )

        val invite = deviceA.createInvite()
        assertTrue(standbyA)
        assertTrue(invite.uri.startsWith("https://methings.org/m/pair#v=1&"))
        assertNotNull(deviceA.resolveIncomingKey(invite.kid))
        // Both #fragment (stock camera QR) and ?query (Chrome intent:// handoff) parse cleanly; legacy custom scheme rejected
        val handoffUri = invite.uri.replace("https://methings.org/m/pair#", "https://methings.org/m/pair?")
        assertEquals(invite.kid, PeerMeshController.parsePairInviteUri(handoffUri).getOrThrow().kid)
        assertTrue(PeerMeshController.parsePairInviteUri("methings://pair?v=1&sid=abc").isFailure)

        // Device B scans A's QR URI -> enters pending approval with matching 6-digit SAS code
        val init = deviceB.initiatePairingFromUri(invite.uri).getOrThrow()
        assertTrue(init.pending)
        assertTrue(init.sasCode.matches(Regex("""\d{3}-\d{3}""")))
        val pend = deviceA.getPendingApproval()
        assertNotNull(pend)
        assertEquals(init.sasCode, pend!!.sasCode)
        // Neither device has paired yet, and the QR invite is already consumed against second scans
        assertTrue(deviceA.listPeers().isEmpty())
        assertTrue(deviceB.listPeers().isEmpty())
        assertNull(deviceA.getActiveInvite())

        // Device A approves with default Safe scope -> both devices finalize pairing with independent keys
        val approvedBOnA = deviceA.approvePendingPairing(pend.requestId).getOrThrow()
        assertEquals(PeerMeshController.SCOPE_SAFE, approvedBOnA.scope)
        assertTrue(init.completionLatch!!.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val pairedAOnB = init.completionResult!!.get()!!.getOrThrow()
        assertEquals("Pixel 11 Pro", pairedAOnB.name)
        assertEquals(PeerMeshController.SCOPE_SAFE, pairedAOnB.scope)
        assertTrue(standbyB)

        // One-time invite is fully consumed and cannot be replayed
        assertNull(deviceA.resolveIncomingKey(invite.kid))
        assertTrue(deviceB.initiatePairingFromUri(invite.uri).isFailure)

        // Both devices now have each other with independent keys and exchanged @handles
        assertEquals("pixel11pro", deviceA.getLocalHandle())
        assertEquals("espressozfold8", deviceB.getLocalHandle())
        assertEquals("pixel11pro", pairedAOnB.effectiveHandle)
        val peerBOnA = deviceA.resolvePeer("fold8").getOrThrow()
        assertEquals("espressoZ Fold8", peerBOnA.name)
        assertEquals("espressozfold8", peerBOnA.effectiveHandle)
        assertEquals(peerBOnA.id, deviceA.resolvePeer("@espressozfold8").getOrThrow().id)
        assertNotNull(deviceA.resolveIncomingKey(peerBOnA.incomingKid))
        assertNotNull(deviceB.resolveIncomingKey(pairedAOnB.incomingKid))
        assertFalse(peerBOnA.incomingKeyB64 == peerBOnA.outgoingKeyB64)

        // Direct @mention detection matches paired peer handle at start, ignores reserved/mid-sentence
        val direct = deviceA.findDirectPeerMention("@espressozfold8 写真を撮って")
        assertNotNull(direct)
        assertEquals(peerBOnA.id, direct!!.first.id)
        assertEquals("写真を撮って", direct.second)
        assertNull(deviceA.findDirectPeerMention("あとで @espressozfold8 に聞いて"))
        assertNull(deviceA.findDirectPeerMention("@claude hello"))
        assertNull(deviceA.findDirectPeerMention("@dev hello"))

        // Prompt identity context advertises self handle and paired peer handles
        val ctx = deviceA.formatMeshPromptContext()
        assertTrue(ctx.contains("@pixel11pro"))
        assertTrue(ctx.contains("@espressozfold8"))

        // Local handle editing rejects reserved words and persists custom handles
        assertTrue(deviceA.setLocalHandle("claude").isFailure)
        assertTrue(deviceA.setLocalHandle("dev").isFailure)
        assertEquals("mainphone", deviceA.setLocalHandle("@Main Phone!").getOrThrow())
        assertEquals("main_phone", deviceA.setLocalHandle("@Main_Phone!").getOrThrow())

        // Renaming and editing @handle work and persist cleanly
        val renamed = deviceA.renamePeer(peerBOnA.id, "Kitchen Camera", "kitchen_cam").getOrThrow()
        assertEquals("Kitchen Camera", renamed.name)
        assertEquals("kitchen_cam", renamed.effectiveHandle)
        assertEquals(peerBOnA.id, deviceA.resolvePeer("@kitchen_cam").getOrThrow().id)
        assertEquals(peerBOnA.id, deviceA.resolvePeer("kitchencamera").getOrThrow().id)

        // Persists across restart
        val reopenedA = PeerMeshController(
            storeFile = File(temp.root, "peers_a.json"),
            localModel = "Pixel 11 Pro",
            localNameProvider = { "Pixel 11 Pro" },
            ensureRelaySid = { "sid_device_a_0001" },
            onStandbyChanged = { standbyA = it },
            isMeshConnectedProvider = { true },
            meshErrorProvider = { "" },
        )
        assertEquals("main_phone", reopenedA.getLocalHandle())
        assertEquals("Kitchen Camera", reopenedA.resolvePeer("@kitchen_cam").getOrThrow().name)

        // Removing revokes incoming key and disables standby when 0 peers remain
        reopenedA.removePeer("Kitchen Camera", notifyRemote = false).getOrThrow()
        assertNull(reopenedA.resolveIncomingKey(peerBOnA.incomingKid))
        assertTrue(reopenedA.listPeers().isEmpty())
        assertFalse(standbyA)
    }

    @Test
    fun rejectingPendingApprovalPreventsPairingOnBothDevices() {
        lateinit var deviceA: PeerMeshController
        deviceA = PeerMeshController(
            storeFile = File(temp.root, "rej_a.json"),
            localModel = "Pixel 11 Pro",
            localNameProvider = { "Pixel 11 Pro" },
            ensureRelaySid = { "sid_rej_a_0001" },
            onStandbyChanged = {},
            isMeshConnectedProvider = { true },
            meshErrorProvider = { "" },
        )
        val deviceB = PeerMeshController(
            storeFile = File(temp.root, "rej_b.json"),
            localModel = "Pixel 9a",
            localNameProvider = { "Pixel 9a" },
            ensureRelaySid = { "sid_rej_b_0002" },
            onStandbyChanged = {},
            isMeshConnectedProvider = { true },
            meshErrorProvider = { "" },
            e2eeTransport = { _, kid, _, plainReq, _ ->
                val auth = deviceA.resolveIncomingKey(kid)
                    ?: return@PeerMeshController PeerRpcResponse(403, JSONObject(), """{"ok":false,"error":"unknown_peer_key"}""".toByteArray())
                val path = plainReq.optString("path", "")
                val body = String(Base64.getDecoder().decode(plainReq.optString("body_b64", "")), StandardCharsets.UTF_8)
                val res = when (path) {
                    "/peers/handshake" -> deviceA.handleIncomingHandshake(kid, JSONObject(body))
                    "/peers/handshake_status" -> deviceA.handleIncomingHandshakeStatus(kid, JSONObject(body))
                    else -> Result.failure(IllegalStateException("forbidden"))
                }
                res.fold(
                    onSuccess = { PeerRpcResponse(200, JSONObject(), it.toString().toByteArray(StandardCharsets.UTF_8)) },
                    onFailure = { PeerRpcResponse(403, JSONObject(), JSONObject().put("ok", false).put("error", it.message).toString().toByteArray()) },
                )
            },
            pairingPollIntervalMs = 10L,
        )

        val inv = deviceA.createInvite()
        val init = deviceB.initiatePairingFromUri(inv.uri).getOrThrow()
        assertTrue(init.pending)
        assertTrue(deviceA.rejectPendingPairing(init.requestId))
        assertTrue(init.completionLatch!!.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(init.completionResult!!.get()!!.isFailure)
        assertTrue(deviceA.listPeers().isEmpty())
        assertTrue(deviceB.listPeers().isEmpty())
    }

    @Test
    fun scopeEnforcementRestrictsUnsafeToolsAndAdminPaths() {
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "POST", "/tool", "adb_exec"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "POST", "/ui/relay/start"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "POST", "/ui/peers/invite"))

        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/tool", "camera_capture"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/tool", "sensor_read"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/tool", "adb_exec"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/tool", "run_script"))

        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_CHAT_ONLY, "POST", "/chat"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_CHAT_ONLY, "POST", "/tool", "camera_capture"))
    }

    @Test
    fun aesGcmEnvelopeRoundTripsAndRejectsWrongAad() {
        val rng = SecureRandom()
        val key = ByteArray(32).also { rng.nextBytes(it) }
        val payload = JSONObject().put("hello", "me.me").put("n", 42)
        val (iv, ct) = PeerMeshController.encryptEnvelope(rng, "sid_alpha", key, payload)
        val dec = PeerMeshController.decryptEnvelope("sid_alpha", key, iv, ct)
        assertEquals("me.me", dec.getString("hello"))
        assertEquals(42, dec.getInt("n"))
        assertTrue(runCatching { PeerMeshController.decryptEnvelope("sid_wrong", key, iv, ct) }.isFailure)
    }
}
