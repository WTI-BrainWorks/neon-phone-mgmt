package org.neonkiosk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetTest {
    private val configUrl = "https://lab.example.edu/kiosk/remote.json"
    private val token = "secret-token"

    private fun tokenFor(url: String) = Net.tokenFor(url, configUrl, token)

    @Test
    fun sameOriginGetsTheToken() {
        assertEquals(token, tokenFor("https://lab.example.edu/apk/neoncomp.apk"))
        assertEquals(token, tokenFor("https://lab.example.edu:443/apk/neoncomp.apk"))
        assertEquals(token, tokenFor("https://LAB.Example.edu/apk/neoncomp.apk"))
    }

    @Test
    fun otherHostGetsNoToken() {
        assertNull(tokenFor("https://github.com/org/repo/releases/download/v1/app.apk"))
        assertNull(tokenFor("https://apk.lab.example.edu/neoncomp.apk"))
        assertNull(tokenFor("https://lab.example.edu.evil.example/neoncomp.apk"))
    }

    // The part before "@" is user info, not the host.
    @Test
    fun userInfoDoesNotCountAsTheHost() {
        assertNull(tokenFor("https://lab.example.edu@evil.example/neoncomp.apk"))
        assertNull(tokenFor("https://lab.example.edu:443@evil.example/neoncomp.apk"))
    }

    @Test
    fun otherPortOrSchemeGetsNoToken() {
        assertNull(tokenFor("https://lab.example.edu:8443/neoncomp.apk"))
        assertNull(tokenFor("http://lab.example.edu/neoncomp.apk"))
        assertNull(tokenFor("http://lab.example.edu:443/neoncomp.apk"))
    }

    @Test
    fun explicitPortInTheConfigUrl() {
        val url = "https://lab.example.edu:8443/kiosk/remote.json"
        assertEquals(token, Net.tokenFor("https://lab.example.edu:8443/neoncomp.apk", url, token))
        assertNull(Net.tokenFor("https://lab.example.edu/neoncomp.apk", url, token))
    }

    @Test
    fun noTokenWithoutConfigUrlOrToken() {
        assertNull(Net.tokenFor("https://lab.example.edu/neoncomp.apk", null, token))
        assertNull(Net.tokenFor("https://lab.example.edu/neoncomp.apk", configUrl, null))
    }

    @Test
    fun badUrlGetsNoToken() {
        assertNull(tokenFor("not a url"))
        assertNull(Net.tokenFor("https://lab.example.edu/neoncomp.apk", "not a url", token))
    }
}
