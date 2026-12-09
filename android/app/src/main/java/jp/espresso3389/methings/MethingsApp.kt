package jp.espresso3389.methings

import android.app.Application
import jp.espresso3389.methings.agent.AgentRunner
import jp.espresso3389.methings.agent.LlmClient
import jp.espresso3389.methings.agent.SettingsStore
import jp.espresso3389.methings.agent.ToolRegistry
import jp.espresso3389.methings.device.CameraController
import jp.espresso3389.methings.device.SensorController
import jp.espresso3389.methings.program.ProgramEngine
import jp.espresso3389.methings.update.AppUpdater
import jp.espresso3389.methings.usb.MicroPythonClient
import jp.espresso3389.methings.usb.UsbSerialManager

class MethingsApp : Application() {

    lateinit var settingsStore: SettingsStore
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

    override fun onCreate() {
        super.onCreate()
        settingsStore = SettingsStore(this)
        llmClient = LlmClient()
        usbSerial = UsbSerialManager(this)
        microPython = MicroPythonClient(usbSerial)
        cameraController = CameraController(this)
        sensorController = SensorController(this)
        toolRegistry = ToolRegistry(this, usbSerial, microPython, cameraController, sensorController)
        agentRunner = AgentRunner(settingsStore, llmClient, toolRegistry)
        programEngine = ProgramEngine(this, settingsStore, llmClient, toolRegistry)
        appUpdater = AppUpdater(this)
    }
}
