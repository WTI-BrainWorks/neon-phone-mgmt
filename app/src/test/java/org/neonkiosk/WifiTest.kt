package org.neonkiosk

import android.net.wifi.WifiInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WifiTest {
    @Test
    fun scanSecurityTypesGiveTheSecurityToAdd() {
        assertEquals("open", userWifiSecurity(setOf(WifiInfo.SECURITY_TYPE_OPEN)))
        assertEquals("open", userWifiSecurity(setOf(WifiInfo.SECURITY_TYPE_OPEN, WifiInfo.SECURITY_TYPE_OWE)))
        assertEquals("psk", userWifiSecurity(setOf(WifiInfo.SECURITY_TYPE_PSK)))
        assertEquals("sae", userWifiSecurity(setOf(WifiInfo.SECURITY_TYPE_SAE)))
        // Transition mode: PSK, so that the network also works with WPA2 access points of the same name.
        assertEquals("psk", userWifiSecurity(setOf(WifiInfo.SECURITY_TYPE_SAE, WifiInfo.SECURITY_TYPE_PSK)))
        assertNull(userWifiSecurity(setOf(WifiInfo.SECURITY_TYPE_EAP)))
        assertNull(userWifiSecurity(setOf(WifiInfo.SECURITY_TYPE_WEP)))
        assertNull(userWifiSecurity(setOf(WifiInfo.SECURITY_TYPE_OWE)))
        assertNull(userWifiSecurity(setOf(WifiInfo.SECURITY_TYPE_WAPI_PSK)))
        assertNull(userWifiSecurity(emptySet()))
    }

    @Test
    fun userNetworkRecordKeepsAnSsidWithAColon() {
        for ((ssid, security) in listOf("Home" to "psk", "a:b:c" to "open", ":" to "sae", "psk:x" to "psk")) {
            assertEquals(ssid to security, WifiProvisioner.decodeUserNetwork(WifiProvisioner.encodeUserNetwork(ssid, security)))
        }
    }

    @Test
    fun unquoteAcceptsOnlyQuotedNames() {
        assertEquals("Home", WifiProvisioner.unquote(WifiProvisioner.quote("Home")))
        assertEquals("a\"b", WifiProvisioner.unquote("\"a\"b\""))
        // Hex digits: a name that is not text.
        assertNull(WifiProvisioner.unquote("486f6d65"))
        assertNull(WifiProvisioner.unquote("<unknown ssid>"))
        assertNull(WifiProvisioner.unquote("\"\""))
        assertNull(WifiProvisioner.unquote(null))
    }
}
