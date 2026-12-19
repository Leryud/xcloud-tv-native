package com.xcloudtv.webrtc

import org.junit.Assert.assertTrue
import org.junit.Test

class SdpMungerTest {

    @Test
    fun prioritizesH264AndInjectsBitrateCapWithCrlf() {
        val sample = listOf(
            "v=0",
            "o=- 1 2 IN IP4 127.0.0.1",
            "s=-",
            "m=video 9 UDP/TLS/RTP/SAVPF 96 98 100",
            "c=IN IP4 0.0.0.0",
            "a=rtpmap:96 VP8/90000",
            "a=rtpmap:98 VP9/90000",
            "a=rtpmap:100 H264/90000",
            "m=audio 9 UDP/TLS/RTP/SAVPF 111",
            "a=rtpmap:111 opus/48000/2",
        ).joinToString("\r\n") + "\r\n"

        val out = SdpMunger.preferH264AndSetBitrate(sample, 12000)
        assertTrue(out.contains("m=video 9 UDP/TLS/RTP/SAVPF 100 96 98\r\n"))
        assertTrue(out.contains("c=IN IP4 0.0.0.0\r\nb=AS:12000\r\n"))
        assertTrue(out.endsWith("\r\n"))
    }

    @Test
    fun prioritizesH264HighProfileAheadOfBaseline() {
        val sample = listOf(
            "v=0",
            "o=- 1 2 IN IP4 127.0.0.1",
            "s=-",
            "m=video 9 UDP/TLS/RTP/SAVPF 96 102 104 106",
            "c=IN IP4 0.0.0.0",
            "a=rtpmap:96 VP8/90000",
            "a=rtpmap:102 H264/90000",
            "a=fmtp:102 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f",
            "a=rtpmap:104 H264/90000",
            "a=fmtp:104 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=4d001f",
            "a=rtpmap:106 H264/90000",
            "a=fmtp:106 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=640c1f",
        ).joinToString("\r\n") + "\r\n"

        val outHigh = SdpMunger.preferH264AndSetBitrate(sample, 20000, preferHighProfile = true)
        assertTrue(outHigh.contains("m=video 9 UDP/TLS/RTP/SAVPF 106 104 102 96\r\n"))
        assertTrue(outHigh.contains("b=AS:20000\r\n"))

        val outFast = SdpMunger.preferH264AndSetBitrate(sample, 12000, preferHighProfile = false)
        assertTrue(outFast.contains("m=video 9 UDP/TLS/RTP/SAVPF 102 104 106 96\r\n"))
        assertTrue(outFast.contains("b=AS:12000\r\n"))
    }

    @Test
    fun decouplesVideoSyncStreamIdWithoutTouchingAudioOrCname() {
        val answer = listOf(
            "v=0",
            "o=- 1 2 IN IP4 127.0.0.1",
            "s=-",
            "m=video 9 UDP/TLS/RTP/SAVPF 100",
            "a=msid:shared-stream video-track-1",
            "a=ssrc:1111 cname:xbox-blade",
            "a=ssrc:1111 msid:shared-stream video-track-1",
            "m=audio 9 UDP/TLS/RTP/SAVPF 111",
            "a=msid:shared-stream audio-track-1",
            "a=ssrc:2222 msid:shared-stream audio-track-1",
        ).joinToString("\r\n") + "\r\n"

        val out = SdpMunger.decoupleAvSync(answer)
        assertTrue(out.contains("a=msid:xcloud-video-nosync video-track-1\r\n"))
        assertTrue(out.contains("a=ssrc:1111 cname:xbox-blade\r\n"))
        assertTrue(out.contains("a=ssrc:1111 msid:xcloud-video-nosync video-track-1\r\n"))
        assertTrue(out.contains("a=msid:shared-stream audio-track-1\r\n"))
        assertTrue(out.contains("a=ssrc:2222 msid:shared-stream audio-track-1\r\n"))
        assertTrue(out.endsWith("\r\n"))
    }
}
