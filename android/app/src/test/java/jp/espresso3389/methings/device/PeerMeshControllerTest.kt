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
                val body = String(Base64.getDecoder().decode(plainReq.optString("body_b64", "")), StandardCharsets.UTF_8)
                val handshakeRes = deviceA.handleIncomingHandshake(kid, JSONObject(body))
                handshakeRes.fold(
                    onSuccess = { PeerRpcResponse(200, JSONObject(), it.toString().toByteArray(StandardCharsets.UTF_8)) },
                    onFailure = { PeerRpcResponse(403, JSONObject(), JSONObject().put("ok", false).put("error", it.message).toString().toByteArray()) },
                )
            },
        )

        val invite = deviceA.createInvite()
        assertTrue(standbyA)
        assertTrue(invite.uri.startsWith("https://methings.org/m/pair#v=1&"))
        assertNotNull(deviceA.resolveIncomingKey(invite.kid))
        // Both #fragment (stock camera QR) and ?query (Chrome intent:// handoff) parse cleanly; legacy custom scheme rejected
        val handoffUri = invite.uri.replace("https://methings.org/m/pair#", "https://methings.org/m/pair?")
        assertEquals(invite.kid, PeerMeshController.parsePairInviteUri(handoffUri).getOrThrow().kid)
        assertTrue(PeerMeshController.parsePairInviteUri("methings://pair?v=1&sid=abc").isFailure)

        // Device B scans A's QR URI and completes bidirectional handshake
        val pairedAOnB = deviceB.pairFromUri(invite.uri).getOrThrow()
        assertEquals("Pixel 11 Pro", pairedAOnB.name)
        assertEquals(PeerMeshController.SCOPE_FULL, pairedAOnB.scope)
        assertTrue(standbyB)

        // One-time invite is consumed immediately and cannot be replayed
        assertNull(deviceA.resolveIncomingKey(invite.kid))
        assertTrue(deviceB.pairFromUri(invite.uri).isFailure)

        // Both devices now have each other with independent keys
        val peerBOnA = deviceA.resolvePeer("fold8").getOrThrow()
        assertEquals("espressoZ Fold8", peerBOnA.name)
        assertNotNull(deviceA.resolveIncomingKey(peerBOnA.incomingKid))
        assertNotNull(deviceB.resolveIncomingKey(pairedAOnB.incomingKid))
        assertFalse(peerBOnA.incomingKeyB64 == peerBOnA.outgoingKeyB64)

        // Renaming and deleting work by name/ID and revoke keys cleanly
        val renamed = deviceA.renamePeer(peerBOnA.id, "Kitchen Camera").getOrThrow()
        assertEquals("Kitchen Camera", renamed.name)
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
        assertEquals("Kitchen Camera", reopenedA.resolvePeer("kitchen").getOrThrow().name)

        // Removing revokes incoming key and disables standby when 0 peers remain
        reopenedA.removePeer("Kitchen Camera", notifyRemote = false).getOrThrow()
        assertNull(reopenedA.resolveIncomingKey(peerBOnA.incomingKid))
        assertTrue(reopenedA.listPeers().isEmpty())
        assertFalse(standbyA)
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
