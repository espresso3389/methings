package jp.espresso3389.methings

import android.app.Application
import jp.espresso3389.methings.agent.AgentRunner
import jp.espresso3389.methings.agent.LlmClient
import jp.espresso3389.methings.agent.MemoryStore
import jp.espresso3389.methings.agent.SessionStore
import jp.espresso3389.methings.agent.SettingsStore
import jp.espresso3389.methings.agent.ToolRegistry
import jp.espresso3389.methings.device.CameraController
import jp.espresso3389.methings.device.GitHubIssueWatcher
import jp.espresso3389.methings.device.OgpPreviewFetcher
import jp.espresso3389.methings.device.PeerMeshController
import jp.espresso3389.methings.device.RemoteRelayController
import jp.espresso3389.methings.device.SensorController
import jp.espresso3389.methings.program.ProgramEngine
import jp.espresso3389.methings.service.TermuxBootstrapManager
import jp.espresso3389.methings.service.TriggerEngine
import jp.espresso3389.methings.update.AppUpdater
import jp.espresso3389.methings.usb.MicroPythonClient
import jp.espresso3389.methings.usb.UsbSerialManager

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
    lateinit var programEngine: ProgramEngine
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

    override fun onCreate() {
        super.onCreate()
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
        termuxBootstrap = TermuxBootstrapManager(this)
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
        programEngine = ProgramEngine(this, settingsStore, llmClient, toolRegistry, memoryStore, termuxBootstrap)
        appUpdater = AppUpdater(this)
        triggerEngine = TriggerEngine(
            context = this,
            onFirePrompt = { prompt, ruleName ->
                agentRunner.sendUserMessage(prompt = prompt, sender = "@trigger:$ruleName")
            },
            onFireProgram = { programId ->
                programEngine.runOnce(programId)
            },
            onFireNotify = { title, body ->
                toolRegistry.deviceControlController.notifyUser(title = title, body = body, silent = true)
            },
        ).also {
            toolRegistry.triggerEngine = it
            it.start()
        }
        githubIssueWatcher = GitHubIssueWatcher(
            context = this,
            myGitHubUsernameProvider = { termuxBootstrap.status.value.github.username },
            localHandleProvider = { peerMeshController.getLocalHandle() },
            autoReactEnabledProvider = { termuxBootstrap.status.value.github.autoReactOwner },
            onNotification = { ev -> agentRunner.appendGitHubNotificationCard(ev) },
        ).also { watcher ->
            remoteRelayController.onGitHubWakeup = { repo, issueNum ->
                watcher.onPushWakeup(repo, issueNum)
            }
            watcher.startPeriodicPolling()
        }
        ogpPreviewFetcher = OgpPreviewFetcher()
    }
}
