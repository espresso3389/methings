package jp.espresso3389.methings

import android.app.Application
import jp.espresso3389.methings.agent.AgentRunner
import jp.espresso3389.methings.agent.LlmClient
import jp.espresso3389.methings.agent.MemoryStore
import jp.espresso3389.methings.agent.SessionStore
import jp.espresso3389.methings.agent.SettingsStore
import jp.espresso3389.methings.agent.ToolRegistry
import jp.espresso3389.methings.backup.DataBackup
import jp.espresso3389.methings.body.BootstrapLink
import jp.espresso3389.methings.body.BuildAnswer
import jp.espresso3389.methings.device.CameraController
import jp.espresso3389.methings.device.GitHubIssueWatcher
import jp.espresso3389.methings.device.OgpPreviewFetcher
import jp.espresso3389.methings.device.PeerMeshController
import jp.espresso3389.methings.device.RemoteRelayController
import jp.espresso3389.methings.device.SensorController
import jp.espresso3389.methings.device.StorageHealthManager
import jp.espresso3389.methings.move.Inherit
import jp.espresso3389.methings.move.Move
import jp.espresso3389.methings.service.TermuxBootstrapManager
import jp.espresso3389.methings.service.TriggerEngine
import jp.espresso3389.methings.update.AppUpdater
import jp.espresso3389.methings.usb.MicroPythonClient
import jp.espresso3389.methings.usb.UsbSerialManager
import jp.espresso3389.methings.util.SharedFiles

class MethingsApp : Application() {

    lateinit var settingsStore: SettingsStore
        private set
    lateinit var memoryStore: MemoryStore
        private set
    lateinit var sessionStore: SessionStore
        private set
    lateinit var llmClient: LlmClient
        private set
    lateinit var usbSerial: UsbSerialManager
        private set
    lateinit var microPython: MicroPythonClient
        private set
    lateinit var cameraController: CameraController
        private set
    lateinit var sensorController: SensorController
        private set
    lateinit var toolRegistry: ToolRegistry
        private set
    lateinit var agentRunner: AgentRunner
        private set
    lateinit var appUpdater: AppUpdater
        private set
    lateinit var termuxBootstrap: TermuxBootstrapManager
        private set
    lateinit var remoteRelayController: RemoteRelayController
        private set
    lateinit var peerMeshController: PeerMeshController
        private set
    lateinit var triggerEngine: TriggerEngine
        private set
    lateinit var githubIssueWatcher: GitHubIssueWatcher
        private set
    lateinit var ogpPreviewFetcher: OgpPreviewFetcher
        private set
    lateinit var storageHealthManager: StorageHealthManager
        private set

    override fun onCreate() {
        super.onCreate()
        BootstrapLink.reportStartupErrors(this)
        val backup = DataBackup(dataDir)
        backup.finishPending() // Before anything below reads the data.
        BootstrapLink.prepare(this, dataDir)
        if (!Move.start(this)) {
            // Another me.things acts as this device. Nothing below may run; the entry points check Move.asleep.
            BootstrapLink.reportAsleep()
            return
        }
        settingsStore = SettingsStore(this)
        memoryStore = MemoryStore(this)
        sessionStore = SessionStore(this)
        llmClient = LlmClient()
        usbSerial = UsbSerialManager(this)
        microPython = MicroPythonClient(usbSerial)
        cameraController = CameraController(this)
        sensorController = SensorController(this)
        toolRegistry = ToolRegistry(
            this,
            usbSerial,
            microPython,
            cameraController,
            sensorController,
            memoryStore,
            settingsStore,
            llmClient,
        )
        termuxBootstrap = TermuxBootstrapManager(this).also {
            it.localAdbController = toolRegistry.localAdbController
        }
        remoteRelayController = RemoteRelayController(this)
        peerMeshController = PeerMeshController(
            context = this,
            relay = remoteRelayController,
            localNameProvider = {
                val p = getSharedPreferences("methings_ui_prefs", MODE_PRIVATE)
                p.getString("device_name", "")?.trim().orEmpty().ifEmpty { android.os.Build.MODEL ?: "Android" }
            },
        )
        toolRegistry.peerMeshController = peerMeshController
        toolRegistry.fastVisionFallback = { prompt, imgB64 ->
            termuxBootstrap.runFastVisionCheck(prompt, imgB64) ?: ""
        }
        agentRunner = AgentRunner(settingsStore, llmClient, toolRegistry, sessionStore, memoryStore, termuxBootstrap)
        toolRegistry.voice.runner = agentRunner
        kotlin.concurrent.thread(name = "session-image-migration", priority = Thread.MIN_PRIORITY) {
            SharedFiles(this).leaveCache()
            sessionStore.externalizeInlineImages()
            backup.cleanUp()
        }
        appUpdater = AppUpdater(this)
        triggerEngine = TriggerEngine(
            context = this,
            onFirePrompt = { prompt, ruleName ->
                agentRunner.sendUserMessage(prompt = prompt, sender = "@trigger:$ruleName")
            },
            onFireNotify = { title, body ->
                toolRegistry.deviceControlController.notifyUser(title = title, body = body, silent = true)
            },
            onDue = ::runScheduled,
        ).also {
            toolRegistry.triggerEngine = it
            it.start()
        }
        githubIssueWatcher = GitHubIssueWatcher(
            context = this,
            myGitHubUsernameProvider = { termuxBootstrap.status.value.github.username },
            localHandleProvider = { peerMeshController.getLocalHandle() },
            autoReactEnabledProvider = { termuxBootstrap.status.value.github.autoReactOwner },
            onNotification = { ev ->
                val resolvedSid = agentRunner.appendGitHubNotificationCard(ev)
                if (resolvedSid.isNotBlank() && resolvedSid != ev.sessionId) {
                    githubIssueWatcher.updateTrackedSessionId(ev.repo, ev.number, resolvedSid)
                }
            },
        ).also { watcher ->
            remoteRelayController.onGitHubWakeup = { repo, issueNum ->
                watcher.onPushWakeup(repo, issueNum)
            }
            watcher.startPeriodicPolling()
        }
        ogpPreviewFetcher = OgpPreviewFetcher()
        storageHealthManager = StorageHealthManager(
            context = this,
            activeSessionIdsProvider = {
                sessionStore.listSummaries().map { it.id }.toSet() + setOf(agentRunner.activeSessionId.value).filter { it.isNotBlank() }
            },
            linuxHealthFetcher = { keepSessions, maxAgeDays ->
                val qs = buildList {
                    if (keepSessions.isNotEmpty()) {
                        add("keep_sessions=${java.net.URLEncoder.encode(keepSessions.joinToString(","), "UTF-8")}")
                    }
                    add("max_age_days=$maxAgeDays")
                }.joinToString("&")
                val (code, body) = termuxBootstrap.avfTermRequest("GET", "/health/storage?$qs", null)
                if (code in 200..299) runCatching { org.json.JSONObject(body) }.getOrNull() else null
            },
            linuxCleanExecutor = { mode, categories, keepSessions, maxAgeDays, runFstrim ->
                val payload = org.json.JSONObject().apply {
                    put("mode", mode)
                    put("categories", org.json.JSONArray(categories))
                    put("keep_sessions", org.json.JSONArray(keepSessions.toList()))
                    put("max_age_days", maxAgeDays)
                    put("run_fstrim", runFstrim)
                }.toString()
                val (code, body) = termuxBootstrap.avfTermRequest("POST", "/health/storage/clean", payload)
                if (code in 200..299) runCatching { org.json.JSONObject(body) }.getOrNull() else null
            },
        ).also { shm ->
            val exec = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "methings-storage-health").apply { isDaemon = true }
            }
            var lastAlertNotifMs = 0L
            exec.scheduleWithFixedDelay(
                {
                    runCatching {
                        if (lastAlertNotifMs == 0L) {
                            shm.runStartupHygiene()
                        }
                        val rep = shm.inspect()
                        val st = rep.optString("status", "healthy")
                        val now = System.currentTimeMillis()
                        if (st == "critical" && (now - lastAlertNotifMs) >= 3_600_000L) {
                            lastAlertNotifMs = now
                            val firstDetail = rep.optJSONArray("alerts")?.optJSONObject(0)?.optString("detail", "")
                                .orEmpty().ifBlank { "Storage or disk write activity needs attention." }
                            toolRegistry.deviceControlController.notifyUser(
                                title = "me.things Storage Health Alert",
                                body = firstDetail,
                                silent = true,
                            )
                        }
                    }
                },
                10L,
                900L,
                java.util.concurrent.TimeUnit.SECONDS,
            )
        }
        val adb = toolRegistry.localAdbController
        BootstrapLink.pairing = adb::pairedIdentity
        adb.onPaired = BootstrapLink::sharePairing
        BootstrapLink.start(::passOn)
        Inherit.start(this, adb) { termuxBootstrap.refreshStatus() }
    }

    /**
     * Waits for a busy agent as long as it takes, and ten minutes for one that is not ready. Returns once the prompt is
     * in the chat, not after the work: a restart in the middle of the work must not send it again.
     */
    private fun runScheduled(due: TriggerEngine.Due) {
        val lock = getSystemService(android.os.PowerManager::class.java)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "methings:schedule").apply { setReferenceCounted(false) }
        lock.acquire(30 * 60_000L)
        try {
            val patience = android.os.SystemClock.elapsedRealtime() + 10 * 60_000
            while (due.wanted()) {
                val late = (System.currentTimeMillis() - due.dueMs) / 60_000
                val time = java.time.Instant.ofEpochMilli(due.dueMs).atZone(java.time.ZoneId.systemDefault()).toLocalDateTime().withNano(0)
                val text = "[Schedule: ${due.name}, due $time${if (late >= 5) ", $late minutes late" else ""}]\n${due.prompt}"
                val giveUp = android.os.SystemClock.elapsedRealtime() > patience
                when (agentRunner.deliver(due.sessionId, "@schedule", text)) {
                    AgentRunner.Delivery.DONE -> {
                        val session = agentRunner.deliveryTarget(due.sessionId)
                        val work = getSystemService(android.os.PowerManager::class.java)
                            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "methings:scheduled-work")
                        work.acquire(30 * 60_000L)
                        kotlin.concurrent.thread(name = "scheduled-work") {
                            do Thread.sleep(5000) while (work.isHeld && agentRunner.isSessionRunning(session))
                            if (work.isHeld) work.release()
                        }
                        return
                    }
                    AgentRunner.Delivery.BUSY -> Unit
                    AgentRunner.Delivery.NO_AGENT -> if (giveUp) {
                        agentRunner.deliver(due.sessionId, "@schedule", text, wake = false)
                        toolRegistry.deviceControlController.notifyUser(title = due.name, body = due.prompt, silent = false, openSessionId = due.sessionId)
                        return
                    }
                }
                Thread.sleep(5000)
            }
        } finally {
            if (lock.isHeld) lock.release()
        }
    }

    /** Tells the agent what became of its build. Waits while it is busy, and up to a minute for an agent that is not ready. */
    private fun passOn(answer: BuildAnswer) {
        val lang = getSharedPreferences("methings_ui_prefs", MODE_PRIVATE).getString("lang", "auto").orEmpty()
        val text = answer.message(japanese = (if (lang == "ja" || lang == "en") lang else java.util.Locale.getDefault().language) == "ja")
        val patience = android.os.SystemClock.elapsedRealtime() + 60_000
        while (true) {
            when (agentRunner.deliver(answer.sessionId, "@bootstrap", text)) {
                AgentRunner.Delivery.DONE -> return
                AgentRunner.Delivery.BUSY -> Unit
                AgentRunner.Delivery.NO_AGENT -> if (android.os.SystemClock.elapsedRealtime() > patience) {
                    agentRunner.deliver(answer.sessionId, "@bootstrap", text, wake = false)
                    return
                }
            }
            Thread.sleep(2000)
        }
    }
}
