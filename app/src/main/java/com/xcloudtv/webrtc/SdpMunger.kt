package com.xcloudtv.webrtc

/**
 * Pure-Kotlin SDP helper to prioritize H.264 payloads (for Amlogic hardware c2.amlogic.avc.decoder)
 * and inject a clean b=AS:<kbps> bandwidth cap while preserving CRLF line endings.
 */
object SdpMunger {

    fun preferH264AndSetBitrate(
        sdp: String,
        maxBitrateKbps: Int,
        preferHighProfile: Boolean = false,
    ): String {
        val lines = sdp.split("\r\n", "\n").toMutableList()
        val mVideoIdx = lines.indexOfFirst { it.startsWith("m=video ") }
        if (mVideoIdx < 0) return sdp

        val nextMediaIdx = ((mVideoIdx + 1) until lines.size)
            .firstOrNull { lines[it].startsWith("m=") }
            ?: lines.size

        // Find H264 payload types in the video media section and rank by profile preference
        val h264Payloads = mutableListOf<String>()
        val h264Regex = Regex("^a=rtpmap:(\\d+) H264/", RegexOption.IGNORE_CASE)
        val fmtpProfileRegex = Regex("^a=fmtp:(\\d+)\\s+.*profile-level-id=([0-9a-fA-F]{6})", RegexOption.IGNORE_CASE)
        val profileByPayload = mutableMapOf<String, String>()
        for (i in (mVideoIdx + 1) until nextMediaIdx) {
            val line = lines[i]
            h264Regex.find(line)?.let { h264Payloads.add(it.groupValues[1]) }
            fmtpProfileRegex.find(line)?.let {
                profileByPayload[it.groupValues[1]] = it.groupValues[2].lowercase()
            }
        }

        // Reorder m=video payload list:
        // - preferHighProfile=true: High (CABAC) > Main > Baseline (cleaner image)
        // - preferHighProfile=false: Baseline (CAVLC) > Main > High (minimum Amlogic decode latency)
        if (h264Payloads.isNotEmpty()) {
            val parts = lines[mVideoIdx].split(" ")
            if (parts.size > 3) {
                val header = parts.take(3)
                val existing = parts.drop(3)
                val prioritized = h264Payloads
                    .filter { it in existing }
                    .sortedBy { pt -> h264ProfileRank(profileByPayload[pt], preferHighProfile) }
                val rest = existing.filterNot { it in prioritized }
                lines[mVideoIdx] = (header + prioritized + rest).joinToString(" ")
            }
        }

        // Replace or insert b=AS:<maxBitrateKbps> right after c= line (or m=video line)
        if (maxBitrateKbps > 0) {
            val existingB = ((mVideoIdx + 1) until nextMediaIdx).firstOrNull { lines[it].startsWith("b=AS:") }
            if (existingB != null) {
                lines[existingB] = "b=AS:$maxBitrateKbps"
            } else {
                val cLineIdx = ((mVideoIdx + 1) until nextMediaIdx).firstOrNull { lines[it].startsWith("c=") }
                val insertAt = (cLineIdx ?: mVideoIdx) + 1
                lines.add(insertAt, "b=AS:$maxBitrateKbps")
            }
        }

        val joined = lines.filterIndexed { idx, line -> idx < lines.lastIndex || line.isNotEmpty() }
            .joinToString("\r\n")
        return "$joined\r\n"
    }

    /**
     * Decouples WebRTC's A/V lip-sync group by giving the remote video m-section a distinct
     * msid stream ID from audio. Prevents WebRTC's RtpStreamsSynchronizer from holding back
     * low-latency video frames to wait for NetEq's ~60-80ms audio jitter buffer.
     */
    fun decoupleAvSync(sdp: String, videoSyncStreamId: String = "xcloud-video-nosync"): String {
        val lines = sdp.split("\r\n", "\n").toMutableList()
        val mVideoIdx = lines.indexOfFirst { it.startsWith("m=video ") }
        if (mVideoIdx < 0) return sdp

        val nextMediaIdx = ((mVideoIdx + 1) until lines.size)
            .firstOrNull { lines[it].startsWith("m=") }
            ?: lines.size

        for (i in (mVideoIdx + 1) until nextMediaIdx) {
            val line = lines[i]
            when {
                line.startsWith("a=msid:") -> {
                    val body = line.removePrefix("a=msid:").trim()
                    val parts = body.split(" ").filter { it.isNotEmpty() }
                    lines[i] = if (parts.size >= 2) {
                        "a=msid:$videoSyncStreamId ${parts.drop(1).joinToString(" ")}"
                    } else {
                        "a=msid:$videoSyncStreamId"
                    }
                }
                line.startsWith("a=ssrc:") && line.contains(" msid:") -> {
                    val prefix = line.substringBefore(" msid:")
                    val msidBody = line.substringAfter(" msid:").trim()
                    val parts = msidBody.split(" ").filter { it.isNotEmpty() }
                    lines[i] = if (parts.size >= 2) {
                        "$prefix msid:$videoSyncStreamId ${parts.drop(1).joinToString(" ")}"
                    } else {
                        "$prefix msid:$videoSyncStreamId"
                    }
                }
            }
        }

        val joined = lines.filterIndexed { idx, line -> idx < lines.lastIndex || line.isNotEmpty() }
            .joinToString("\r\n")
        return "$joined\r\n"
    }

    private fun h264ProfileRank(profileLevelId: String?, preferHighProfile: Boolean): Int {
        val prefix = profileLevelId?.take(2) ?: return 3
        return if (preferHighProfile) {
            when (prefix) {
                "64" -> 0 // High Profile (CABAC + 8x8 transform -> cleanest image)
                "4d" -> 1 // Main Profile
                "42" -> 2 // Constrained Baseline
                else -> 3
            }
        } else {
            when (prefix) {
                "42" -> 0 // Constrained Baseline (CAVLC -> lowest HW decode latency)
                "4d" -> 1 // Main Profile
                "64" -> 2 // High Profile
                else -> 3
            }
        }
    }
}
