package io.github.maximiliandelesion.healthbridge.sdkprobe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SdkHintsTest {

    @Test
    fun extractsCodeName() {
        assertEquals("ERR_ACCESS_CONTROL", SdkHints.errorCode("HealthDataException ERR_ACCESS_CONTROL(2003)"))
        assertNull(SdkHints.errorCode("Timeout"))
    }

    @Test
    fun developerModeHintForAccessErrors() {
        for (code in listOf("ERR_ACCESS_CONTROL", "ERR_INVALID_CALLER", "ERR_INVALID_PLATFORM_SIGNATURE")) {
            val hint = SdkHints.forConnection(SdkConnection(SdkConnectionStatus.ERROR, error = "HealthDataException $code(1)"))
            assertTrue(code, hint!!.contains("Developer Mode for Data Read"))
        }
    }

    @Test
    fun connectedWithMissingPermissions() {
        assertTrue(SdkHints.forConnection(SdkConnection(SdkConnectionStatus.CONNECTED, missing = listOf("SLEEP")))!!.contains("Разрешения SDK"))
        assertNull(SdkHints.forConnection(SdkConnection(SdkConnectionStatus.CONNECTED, granted = listOf("SLEEP"))))
        assertNull(SdkHints.forConnection(SdkConnection(SdkConnectionStatus.NOT_INCLUDED)))
    }

    @Test
    fun scanErrorsGiveHint() {
        val scan = SdkScanResult(listOf(SdkTypeEntry("sleep", "Сон", SdkTypeStatus.ERROR, error = "HealthDataException ERR_ACCESS_CONTROL(2003)")))
        assertTrue(SdkHints.forScan(scan)!!.contains("режим разработчика"))
    }
}
