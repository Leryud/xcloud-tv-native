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
}
