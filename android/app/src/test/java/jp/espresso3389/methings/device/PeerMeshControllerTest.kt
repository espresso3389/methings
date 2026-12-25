package jp.espresso3389.methings.device

import org.json.JSONArray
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
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "POST", "/tool", "open_url"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "POST", "/tool", "browser_device_auth"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "POST", "/tool", "app_bring_to_front"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "DELETE", "/sessions"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "POST", "/ui/relay/start"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "POST", "/ui/peers/invite"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "GET", "/peer/other/sessions"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "GET", "/peer/device_settings"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "GET", "/ui/slam_map.json"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "POST", "/ui/app_update/check"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "POST", "/ui/app_update/install"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "POST", "/ui/app_update/auto"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "POST", "/ui/app_update/reopen_installer"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "POST", "/peer/invoke"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "GET", "/peer/invoke"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "GET", "/peer/invoke/status"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "POST", "/peer/invoke/status"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "GET", "/ui/brain"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "POST", "/ui/brain/prompt"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "POST", "/ui/brain/memory"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "DELETE", "/ui/brain/memory"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_FULL, "POST", "/ui/brain/memory/clear"))

        for (scope in listOf(PeerMeshController.SCOPE_CHAT_ONLY, PeerMeshController.SCOPE_SAFE, PeerMeshController.SCOPE_FULL)) {
            assertTrue(PeerMeshController.isPeerRequestAllowed(scope, "POST", "/ui/apps/receive_handoff"))
        }
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/ui/apps/import"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/tool", "camera_capture"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/tool", "sensor_read"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/tool", "session_read"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "GET", "/peer/chat_state"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "GET", "/ui/slam_map.json"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "GET", "/peer/device_settings"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/ui/app_update/check"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/ui/app_update/install"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/ui/app_update/auto"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/peer/invoke"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "GET", "/peer/invoke/status"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "GET", "/ui/brain"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/ui/brain/prompt"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/ui/brain/memory"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "GET", "/sessions"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/sessions/new"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/sessions/switch"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/cancel"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "DELETE", "/sessions"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "GET", "/ui/state"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "GET", "/peer/other/sessions"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/tool", "adb_exec"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/tool", "run_script"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/tool", "open_url"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/tool", "browser_device_auth"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_SAFE, "POST", "/tool", "app_bring_to_front"))

        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_CHAT_ONLY, "POST", "/chat"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_CHAT_ONLY, "POST", "/peer/invoke"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_CHAT_ONLY, "GET", "/peer/invoke/status"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_CHAT_ONLY, "GET", "/ui/brain"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_CHAT_ONLY, "POST", "/ui/brain/prompt"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_CHAT_ONLY, "GET", "/peer/chat_state"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_CHAT_ONLY, "POST", "/ui/cli/select"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_CHAT_ONLY, "POST", "/ui/cli/refresh_models"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_CHAT_ONLY, "GET", "/peer/device_settings"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_CHAT_ONLY, "GET", "/ui/slam_map.json"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_CHAT_ONLY, "GET", "/sessions"))
        assertTrue(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_CHAT_ONLY, "POST", "/peers/profile"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_CHAT_ONLY, "DELETE", "/sessions"))
        assertFalse(PeerMeshController.isPeerRequestAllowed(PeerMeshController.SCOPE_CHAT_ONLY, "POST", "/tool", "camera_capture"))
    }

    @Test
    fun profileUpdatesSyncToPeersAvoidCollisionsAndRespectLocalOverrides() {
        var nameB = "Pixel 9a"
        lateinit var deviceA: PeerMeshController
        deviceA = PeerMeshController(
            storeFile = File(temp.root, "prof_a.json"),
            localModel = "Pixel 11 Pro",
            localNameProvider = { "Pixel 11 Pro" },
            ensureRelaySid = { "sid_prof_a_0001" },
            onStandbyChanged = {},
            isMeshConnectedProvider = { true },
            meshErrorProvider = { "" },
        )
        val deviceB = PeerMeshController(
            storeFile = File(temp.root, "prof_b.json"),
            localModel = "Pixel 9a",
            localNameProvider = { nameB },
            ensureRelaySid = { "sid_prof_b_0002" },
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
                    "/peers/profile" -> {
                        val j = JSONObject(body)
                        val updated = deviceA.handleRemoteProfileUpdate(
                            peerId = auth.peerId,
                            nameRaw = j.optString("name", ""),
                            handleRaw = j.optString("handle", ""),
                            modelRaw = j.optString("model", ""),
                        )
                        if (updated != null) Result.success(JSONObject().put("ok", true))
                        else Result.failure(IllegalStateException("unknown_peer"))
                    }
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
        val approved = deviceA.approvePendingPairing(init.requestId).getOrThrow()
        assertTrue(init.completionLatch!!.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(init.completionResult!!.get()!!.isSuccess)
        assertEquals("pixel9a", approved.effectiveHandle)

        // Device B changes its own display name + @handle and broadcasts -> Device A reflects both
        nameB = "Living Room Cam"
        deviceB.setLocalHandle("living_cam").getOrThrow()
        deviceB.broadcastLocalProfileToPeers(minIntervalMs = 0L, async = false)
        val afterSync = deviceA.resolvePeer(approved.id).getOrThrow()
        assertEquals("Living Room Cam", afterSync.name)
        assertEquals("living_cam", afterSync.effectiveHandle)

        // Collision with Device A's own local @handle ("pixel11pro") -> disambiguated to pixel11pro2
        deviceB.setLocalHandle("pixel11pro").getOrThrow()
        deviceB.broadcastLocalProfileToPeers(minIntervalMs = 0L, async = false)
        val afterCollision = deviceA.resolvePeer(approved.id).getOrThrow()
        assertEquals("pixel11pro2", afterCollision.effectiveHandle)

        // Once Device A explicitly overrides Device B's local nickname & @handle, remote updates do not clobber it
        deviceA.renamePeer(approved.id, "Custom Desk", "desk_cam").getOrThrow()
        nameB = "Bedroom Cam"
        deviceB.setLocalHandle("bed_cam").getOrThrow()
        deviceB.broadcastLocalProfileToPeers(minIntervalMs = 0L, async = false)
        val afterOverride = deviceA.resolvePeer(approved.id).getOrThrow()
        assertEquals("Custom Desk", afterOverride.name)
        assertEquals("desk_cam", afterOverride.effectiveHandle)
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

    @Test
    fun lanDirectPrefersSameLanAndFallsBackToRelay() {
        val rng = SecureRandom()
        val peerSid = "sid_lan_peer_0001"
        val outKid = "p_out_lan01"
        val outKey = ByteArray(32).also { rng.nextBytes(it) }
        val outKeyB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(outKey)
        val inKeyB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also { rng.nextBytes(it) })

        assertEquals(16, PeerLanTransport.sidHash(peerSid).length)
        assertEquals(PeerLanTransport.sidHash(peerSid), PeerLanTransport.sidHash(peerSid))

        var lanHits = 0
        var relayHits = 0
        fun makeE2eeHandler(onHit: () -> Unit): (String, String, String, String) -> E2eeEnvelopeResult =
            { sid, kid, ivB64, ctB64 ->
                if (sid != peerSid || kid != outKid) {
                    E2eeEnvelopeResult(ok = false, httpStatus = 403, error = "unknown_peer_key")
                } else {
                    val plainReq = PeerMeshController.decryptEnvelope(sid, outKey, ivB64, ctB64)
                    assertEquals("/peers/ping", plainReq.optString("path"))
                    onHit()
                    val pingBody = JSONObject().put("ok", true).put("battery_pct", 88).put("app_version", "2.0.0").toString()
                    val plainRes = JSONObject()
                        .put("status", 200)
                        .put("headers", JSONObject().put("content-type", "application/json"))
                        .put("body_b64", Base64.getEncoder().encodeToString(pingBody.toByteArray(StandardCharsets.UTF_8)))
                    val (resIv, resCt) = PeerMeshController.encryptEnvelope(rng, sid, outKey, plainRes)
                    E2eeEnvelopeResult(ok = true, httpStatus = 200, ivB64 = resIv, ctB64 = resCt)
                }
            }

        val lanServer = PeerLanTransport({ peerSid }, makeE2eeHandler { lanHits++ })
        val mockRelayServer = PeerLanTransport({ peerSid }, makeE2eeHandler { relayHits++ })
        lanServer.syncState(serve = true, discover = false)
        mockRelayServer.syncState(serve = true, discover = false)

        try {
            assertTrue(lanServer.getBoundPort() > 0)
            assertTrue(mockRelayServer.getBoundPort() > 0)

            // Non-E2EE paths on the LAN listener are strictly rejected (404)
            val nonE2eeConn = java.net.URL("http://127.0.0.1:${lanServer.getBoundPort()}/status").openConnection() as java.net.HttpURLConnection
            assertEquals(404, nonE2eeConn.responseCode)
            nonE2eeConn.disconnect()

            val storeFile = File(temp.root, "peers_lan.json")
            storeFile.writeText(
                JSONObject()
                    .put("schema", "methings.peers.v1")
                    .put("localDeviceId", "d_local_01")
                    .put("localHandle", "localdev")
                    .put("standbyEnabled", true)
                    .put("lanDirectEnabled", true)
                    .put(
                        "peers",
                        org.json.JSONArray().put(
                            JSONObject()
                                .put("id", "d_peer_01")
                                .put("name", "Pixel 9a")
                                .put("handle", "pixel9a")
                                .put("model", "Pixel 9a")
                                .put("relaySid", peerSid)
                                .put("outgoingKid", outKid)
                                .put("outgoingKeyB64", outKeyB64)
                                .put("incomingKid", "p_in_lan01")
                                .put("incomingKeyB64", inKeyB64)
                                .put("scope", PeerMeshController.SCOPE_SAFE)
                        )
                    )
                    .toString(),
                StandardCharsets.UTF_8,
            )

            var lanFailedCount = 0
            var currentLanPort: Int? = lanServer.getBoundPort()
            val controller = PeerMeshController(
                storeFile = storeFile,
                localModel = "Pixel 11 Pro",
                localNameProvider = { "Pixel 11 Pro" },
                ensureRelaySid = { "sid_local_0001" },
                onStandbyChanged = {},
                isMeshConnectedProvider = { true },
                meshErrorProvider = { "" },
                relayBaseUrl = "http://127.0.0.1:${mockRelayServer.getBoundPort()}",
                lanEndpointResolverInit = { sid ->
                    val p = currentLanPort
                    if (sid == peerSid && p != null) "127.0.0.1" to p else null
                },
                onLanEndpointFailedInit = { lanFailedCount++ },
            )

            // 1) Same-LAN direct succeeds without touching relay
            val ping1 = controller.pingPeer("@pixel9a").getOrThrow()
            assertEquals("lan", ping1.getString("via"))
            assertEquals(88, ping1.getInt("battery_pct"))
            assertEquals(1, lanHits)
            assertEquals(0, relayHits)
            assertEquals(0, lanFailedCount)

            // 2) LAN listener disappears -> marks failed and falls back transparently to relay
            lanServer.stopAll()
            val ping2 = controller.pingPeer("@pixel9a").getOrThrow()
            assertEquals("relay", ping2.getString("via"))
            assertEquals(1, lanHits)
            assertEquals(1, relayHits)
            assertEquals(1, lanFailedCount)

            // 3) Disabling LAN direct skips LAN even if a server is available, and persists to disk
            val lanServer2 = PeerLanTransport({ peerSid }, makeE2eeHandler { lanHits++ })
            lanServer2.syncState(serve = true, discover = false)
            try {
                currentLanPort = lanServer2.getBoundPort()
                val stOff = controller.setLanDirectEnabled(false)
                assertFalse(stOff.getBoolean("lan_direct_enabled"))
                val ping3 = controller.pingPeer("@pixel9a").getOrThrow()
                assertEquals("relay", ping3.getString("via"))
                assertEquals(1, lanHits)
                assertEquals(2, relayHits)

                val reopened = PeerMeshController(
                    storeFile = storeFile,
                    localModel = "Pixel 11 Pro",
                    localNameProvider = { "Pixel 11 Pro" },
                    ensureRelaySid = { "sid_local_0001" },
                    onStandbyChanged = {},
                    isMeshConnectedProvider = { true },
                    meshErrorProvider = { "" },
                )
                assertFalse(reopened.isLanDirectEnabled())
            } finally {
                lanServer2.stopAll()
            }
        } finally {
            lanServer.stopAll()
            mockRelayServer.stopAll()
        }
    }

    @Test
    fun lanServerDropsAConnectionAcceptedWhileStopping() {
        // A pending accept() can still return a connection after close(). Keep the listener open to force that.
        val accepting = java.util.concurrent.CountDownLatch(1)
        val listener = object : java.net.ServerSocket() {
            override fun accept(): java.net.Socket {
                accepting.countDown()
                return super.accept()
            }
            override fun close() = Unit
            fun reallyClose() = super.close()
        }
        val hits = java.util.concurrent.atomic.AtomicInteger()
        val server = PeerLanTransport(
            context = null,
            ensureRelaySid = { "sid_lan_peer_0001" },
            onE2eeEnvelope = { _, _, _, _ ->
                hits.incrementAndGet()
                E2eeEnvelopeResult(ok = true, httpStatus = 200, ivB64 = "iv", ctB64 = "ct")
            },
            newServerSocket = { listener },
        )
        try {
            server.syncState(serve = true, discover = false)
            val port = server.getBoundPort()
            assertTrue(accepting.await(5, java.util.concurrent.TimeUnit.SECONDS))
            server.stopAll()
            val body = """{"kid":"k","iv":"i","ct":"c"}"""
            val reply = java.net.Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 5_000
                try {
                    s.getOutputStream().write(
                        "POST /r/sid_lan_peer_0001/e2ee HTTP/1.1\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray()
                    )
                    s.getInputStream().readBytes().decodeToString()
                } catch (_: java.net.SocketException) {
                    "" // The server reset the connection.
                }
            }
            assertEquals("", reply)
            assertEquals(0, hits.get())
        } finally {
            listener.reallyClose()
        }
    }

    @Test
    fun invokePeerChatPollsAsyncJobToCompletion() {
        val storeFile = File(temp.root, "async_invoke.json")
        val keyBytes = ByteArray(32) { (it + 19).toByte() }
        val keyB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(keyBytes)
        storeFile.writeText(
            JSONObject()
                .put("localDeviceId", "d_local")
                .put("localHandle", "pixel11pro")
                .put(
                    "peers",
                    JSONArray().put(
                        JSONObject()
                            .put("id", "d_a001t")
                            .put("name", "A001T")
                            .put("handle", "a001t")
                            .put("relaySid", "sid_a001t_1234")
                            .put("outgoingKid", "p_out_a001t")
                            .put("outgoingKeyB64", keyB64)
                            .put("incomingKid", "p_in_a001t")
                            .put("incomingKeyB64", keyB64)
                            .put("scope", PeerMeshController.SCOPE_FULL)
                    )
                )
                .toString(),
            StandardCharsets.UTF_8,
        )

        var pollCount = 0
        val controller = PeerMeshController(
            storeFile = storeFile,
            localModel = "Pixel 11 Pro",
            localNameProvider = { "Pixel 11 Pro" },
            ensureRelaySid = { "sid_local_0001" },
            onStandbyChanged = {},
            isMeshConnectedProvider = { true },
            meshErrorProvider = { "" },
            e2eeTransport = { _, _, _, plainReq, _ ->
                val method = plainReq.optString("method")
                val path = plainReq.optString("path")
                val query = plainReq.optString("query")
                when {
                    method == "POST" && path == "/peer/invoke" -> {
                        val resp = JSONObject()
                            .put("ok", true)
                            .put("completed", false)
                            .put("pending", true)
                            .put("job_id", "inv_test_42")
                        PeerRpcResponse(200, JSONObject(), resp.toString().toByteArray(StandardCharsets.UTF_8), via = "lan")
                    }
                    method == "GET" && path == "/peer/invoke/status" -> {
                        assertTrue(query.contains("job_id=inv_test_42"))
                        pollCount++
                        val resp = if (pollCount < 2) {
                            JSONObject().put("ok", true).put("completed", false).put("pending", true).put("job_id", "inv_test_42")
                        } else {
                            JSONObject().put("ok", true).put("completed", true).put("reply", "Cameras: 50MP + 8MP").put("job_id", "inv_test_42")
                        }
                        PeerRpcResponse(200, JSONObject(), resp.toString().toByteArray(StandardCharsets.UTF_8), via = "lan")
                    }
                    else -> PeerRpcResponse(404, JSONObject(), """{"ok":false}""".toByteArray(StandardCharsets.UTF_8))
                }
            },
        )

        val res = controller.invokePeerChat("@a001t", "check cameras", timeoutSec = 30).getOrThrow()
        assertEquals(2, pollCount)
        assertTrue(res.getBoolean("completed"))
        assertEquals("Cameras: 50MP + 8MP", res.getString("reply"))
        assertEquals("a001t", res.getString("peer_handle"))
    }

    @Test
    fun peerUpdateRoutesNeverLetAPeerApproveAnUpdate() {
        fun allowed(scope: String, method: String, path: String) = PeerMeshController.isPeerRequestAllowed(scope, method, path)
        for (scope in PeerMeshController.VALID_SCOPES) {
            assertTrue(allowed(scope, "POST", "/peers/app_update/offer"))
            assertTrue(allowed(scope, "GET", "/peers/app_update/offer_status"))
            assertFalse(allowed(scope, "POST", PeerMeshController.APK_CHUNK_PATH))
            for (path in listOf(
                "/ui/app_update/peer_offer/accept", "/ui/app_update/peer_offer/decline", "/ui/app_update/from_peer",
                "/ui/peers/version_check", "/ui/peers/update_send", "/ui/peers/update_send/cancel",
            )) {
                assertFalse("$scope $path", allowed(scope, "POST", path))
            }
        }
        for (path in listOf("/peers/app_update/info", PeerMeshController.APK_CHUNK_PATH)) {
            assertTrue(allowed(PeerMeshController.SCOPE_SAFE, "GET", path))
            assertTrue(allowed(PeerMeshController.SCOPE_FULL, "GET", path))
            assertFalse(allowed(PeerMeshController.SCOPE_CHAT_ONLY, "GET", path))
        }
    }

    @Test
    fun apkChunksShareOneAuditEntry() {
        val mesh = PeerMeshController(
            storeFile = File(temp.root, "peers_audit.json"),
            localModel = "Pixel",
            localNameProvider = { "Pixel" },
            ensureRelaySid = { "sid_device_a_0001" },
            onStandbyChanged = {},
            isMeshConnectedProvider = { true },
            meshErrorProvider = { "" },
        )
        mesh.recordAudit("p1", "Fold", "GET", "/peers/ping", 200)
        repeat(60) { mesh.recordAudit("p1", "Fold", "GET", PeerMeshController.APK_CHUNK_PATH, 200) }
        mesh.recordAudit("p1", "Fold", "GET", PeerMeshController.APK_CHUNK_PATH, 409)
        assertEquals(3, mesh.getAuditJson().length())
    }
}
