package com.xcloudtv.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioRouteProtocolTest {

    @Test
    fun parsesAndTogglesRoutesCleanly() {
        assertEquals(AudioRoute.PROJECTOR, AudioRoute.fromId(null))
        assertEquals(AudioRoute.PROJECTOR, AudioRoute.fromId("unknown"))
        assertEquals(AudioRoute.MAC, AudioRoute.fromId("mac"))
        assertEquals(AudioRoute.MAC, AudioRoute.fromId(" MAC "))
        assertEquals(AudioRoute.MAC, AudioRoute.PROJECTOR.toggled())
        assertEquals(AudioRoute.PROJECTOR, AudioRoute.MAC.toggled())
    }

    @Test
    fun formatsAndParsesDaemonProtocol() {
        assertEquals("SET mac\n", AudioRouteProtocol.formatSetCommand(AudioRoute.MAC))
        assertEquals("SET projector\n", AudioRouteProtocol.formatSetCommand(AudioRoute.PROJECTOR))

        val okMac = AudioRouteProtocol.parseReply(AudioRoute.MAC, "OK mac")
        assertTrue(okMac.macRelayReachable)
        assertEquals(AudioRoute.MAC, okMac.route)

        val err = AudioRouteProtocol.parseReply(AudioRoute.MAC, "ERR invalid_route")
        assertFalse(err.macRelayReachable)
    }

    @Test
    fun parsesSupervisorStatusJsonSafely() {
        val raw = """{"route":"mac","tvOnline":true,"vmRunning":true,"usbPresent":true,"usbHealthy":true,"p2RelayRunning":true}"""
        val st = AudioRouteProtocol.parseStatusJson(raw)
        assertTrue(st.reachable)
        assertEquals(AudioRoute.MAC, st.route)
        assertTrue(st.vmRunning)
        assertTrue(st.usbPresent)
        assertTrue(st.usbHealthy)
        assertEquals("Mac: Ready", st.shortBadge())

        val offline = AudioRouteProtocol.parseStatusJson(null)
        assertFalse(offline.reachable)
        assertEquals("Mac: Offline", offline.shortBadge())
    }
}
