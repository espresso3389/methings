package jp.espresso3389.methings.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbConfigSelectionTest {

    private fun rndisAndEcmConfigs(): List<UsbConfigSummary> {
        val rndisIfs = listOf(
            UsbInterfaceSummary(id = 0, alternateSetting = 0, interfaceClass = 224, interfaceSubclass = 1, interfaceProtocol = 3, endpointCount = 1, name = "RNDIS"),
            UsbInterfaceSummary(id = 1, alternateSetting = 0, interfaceClass = 10, interfaceSubclass = 0, interfaceProtocol = 0, endpointCount = 2, name = "RNDIS Data"),
        )
        val ecmIfs = listOf(
            UsbInterfaceSummary(id = 0, alternateSetting = 0, interfaceClass = 2, interfaceSubclass = 6, interfaceProtocol = 0, endpointCount = 1, name = "CDC ECM"),
            UsbInterfaceSummary(id = 1, alternateSetting = 0, interfaceClass = 10, interfaceSubclass = 0, interfaceProtocol = 0, endpointCount = 0, name = "CDC Data Idle"),
            UsbInterfaceSummary(id = 1, alternateSetting = 1, interfaceClass = 10, interfaceSubclass = 0, interfaceProtocol = 0, endpointCount = 2, name = "CDC Data Active"),
        )
        return listOf(
            UsbConfigSummary(
                index = 0,
                id = 1,
                name = "RNDIS",
                isCdcEcm = UsbConfigClassifier.isCdcEcm(rndisIfs),
                isCdcNcm = UsbConfigClassifier.isCdcNcm(rndisIfs),
                isRndis = UsbConfigClassifier.isRndis(rndisIfs),
                interfaces = rndisIfs,
            ),
            UsbConfigSummary(
                index = 1,
                id = 2,
                name = "CDC-ECM",
                isCdcEcm = UsbConfigClassifier.isCdcEcm(ecmIfs),
                isCdcNcm = UsbConfigClassifier.isCdcNcm(ecmIfs),
                isRndis = UsbConfigClassifier.isRndis(ecmIfs),
                interfaces = ecmIfs,
            ),
        )
    }

    @Test
    fun classifiesRndisAndCdcEcmCorrectly() {
        val configs = rndisAndEcmConfigs()
        assertTrue(configs[0].isRndis)
        assertFalse(configs[0].isCdcEcm)
        assertTrue(configs[1].isCdcEcm)
        assertFalse(configs[1].isRndis)
    }

    @Test
    fun selectsCdcEcmAutomaticallyWhenPreferred() {
        val configs = rndisAndEcmConfigs()
        val chosen = UsbConfigClassifier.selectConfig(configs, configId = null, preferCdcEcm = true)
        assertEquals(2, chosen?.id)
        assertEquals(1, chosen?.index)
    }

    @Test
    fun selectsExplicitConfigId() {
        val configs = rndisAndEcmConfigs()
        assertEquals(1, UsbConfigClassifier.selectConfig(configs, configId = 1, preferCdcEcm = true)?.id)
        assertNull(UsbConfigClassifier.selectConfig(configs, configId = 99, preferCdcEcm = true))
    }
}
