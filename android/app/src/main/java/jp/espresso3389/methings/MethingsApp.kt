package jp.espresso3389.methings

import android.app.Application
import jp.espresso3389.methings.agent.AgentRunner
import jp.espresso3389.methings.agent.LlmClient
import jp.espresso3389.methings.agent.SettingsStore
import jp.espresso3389.methings.agent.ToolRegistry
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
    lateinit var toolRegistry: ToolRegistry
        private set
    lateinit var agentRunner: AgentRunner
        private set
    lateinit var appUpdater: AppUpdater
        private set

    override fun onCreate() {
        super.onCreate()
        settingsStore = SettingsStore(this)
        llmClient = LlmClient()
        usbSerial = UsbSerialManager(this)
        microPython = MicroPythonClient(usbSerial)
        toolRegistry = ToolRegistry(this, usbSerial, microPython)
        agentRunner = AgentRunner(settingsStore, llmClient, toolRegistry)
        appUpdater = AppUpdater(this)
    }
}
