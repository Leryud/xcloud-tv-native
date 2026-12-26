package com.xcloudtv.webrtc

import android.content.Context
import android.media.AudioAttributes
import android.os.Process
import android.util.Log
import com.xcloudtv.api.RemoteIceCandidate
import com.xcloudtv.api.XCloudApiClient
import com.xcloudtv.input.ControlAndMessageChannels
import com.xcloudtv.input.GamepadInputHandler
import com.xcloudtv.telemetry.TelemetryServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsReport
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

data class StreamStats(
    val width: Int = 0,
    val height: Int = 0,
    val fps: Double = 0.0,
    val decodeTimeMs: Double = 0.0,
    val jitterBufMs: Double = 0.0,
    val pingMs: Double = 0.0,
    val jitterMs: Double = 0.0,
    val bitrateMbps: Double = 0.0,
    val framesDropped: Long = 0L,
    val framesDecoded: Long = 0L,
    val rollingDropPct: Double = 0.0,
    val processingDelayMs: Double = 0.0,
    val decoderName: String = "",
    val lowLatencyActive: Boolean = false,
    val directSurface: Boolean = false,
)

class XCloudWebRtcClient(
    private val context: Context,
    private val api: XCloudApiClient,
    private val scope: CoroutineScope,
    private val renderer: SurfaceViewRenderer?,
    private val directSurfaceProvider: DirectSurfaceProvider? = null,
    private val inputHandler: GamepadInputHandler,
    private val width: Int,
    private val height: Int,
    private val maxBitrateKbps: Int,
    private val preferHighProfile: Boolean = false,
    private val isHudEnabled: () -> Boolean,
    private val telemetryServer: TelemetryServer? = null,
    private val onStatus: (String) -> Unit,
    private val onStats: (StreamStats) -> Unit,
    private val onSessionEnded: (String, Boolean) -> Unit,
) {
    companion object {
        private const val TAG = "XCloudWebRTC"
        // Verified compiled into io.github.webrtc-sdk:android:150.7871.10 (libjingle_peerconnection_so.so)
        // max_decode_queue_size:3 absorbs brief ~17ms 1080p frames while keeping jitter buffer ~2-3ms.
        private const val LOW_LATENCY_FIELD_TRIALS =
            "WebRTC-ZeroPlayoutDelay/min_pacing:0ms,max_decode_queue_size:3/" +
                "WebRTC-ForcePlayoutDelay/min_ms:0,max_ms:0/" +
                "WebRTC-Audio-MinimizeResamplingOnMobile/Enabled/"

        private val webrtcInitialized = AtomicBoolean(false)

        fun ensureInitialized(context: Context) {
            if (webrtcInitialized.compareAndSet(false, true)) {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                        .setFieldTrials(LOW_LATENCY_FIELD_TRIALS)
                        .setEnableInternalTracer(false)
                        .createInitializationOptions(),
                )
            }
        }
    }

    private val eglBase: EglBase? = if (directSurfaceProvider == null) EglBase.create() else null
    private val noOpSink = VideoSink { /* direct-surface HWC already rendered frame */ }
    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var channels: ControlAndMessageChannels? = null
    private var audioDeviceModule: JavaAudioDeviceModule? = null
    private var activeVideoTrack: VideoTrack? = null

    private var host: String = ""
    private var gsToken: String = ""
    private var sessionPath: String = ""
    private val iceSent = AtomicBoolean(false)
    private val sdpReady = AtomicBoolean(false)
    private val wasConnected = AtomicBoolean(false)
    private val pendingLocalCandidates = java.util.concurrent.CopyOnWriteArrayList<IceCandidate>()
    private val closed = AtomicBoolean(false)

    // Delta tracking for real-time per-window DT, processing delay, jitter buffer, drops, and bitrate
    private var prevDecodeTimeSec = 0.0
    private var prevProcessingSec = 0.0
    private var prevFramesDecoded = 0L
    private var prevFramesDropped = 0L
    private var prevJitterBufDelaySec = 0.0
    private var prevJitterBufEmitted = 0L
    private var prevBytesReceived = 0L
    private var prevStatsTsMs = 0L

    fun initRenderer() {
        val egl = eglBase ?: return
        renderer?.init(egl.eglBaseContext, null)
        renderer?.setEnableHardwareScaler(true)
        renderer?.setMirror(false)
    }

    suspend fun connect(host: String, gsToken: String, sessionPath: String) {
        this.host = host
        this.gsToken = gsToken
        this.sessionPath = sessionPath

        val pc = withContext(Dispatchers.IO) {
            // Boost thread priority while spawning WebRTC's native threads (network_thread,
            // worker_thread, VideoDecoderQueue) so they inherit realtime NI=-10/-8 priority
            // instead of Dispatchers.IO's default NI=0, keeping joystick TX & video decode snappy.
            val prevPrio = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrDefault(0)
            runCatching { Process.setThreadPriority(-10) }
                .onFailure { runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) } }
            try {
                ensureInitialized(context)

                val audioAttrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()

                val adm = JavaAudioDeviceModule.builder(context.applicationContext)
                    .setAudioAttributes(audioAttrs)
                    .setUseLowLatency(true)
                    .setUseStereoInput(false)
                    .setUseStereoOutput(true)
                    .createAudioDeviceModule()
                audioDeviceModule = adm

                val baseDecoderFactory = AmlogicLowLatencyVideoDecoderFactory(eglBase?.eglBaseContext)
                val decoderFactory = if (directSurfaceProvider != null) {
                    DirectSurfaceVideoDecoderFactory(directSurfaceProvider, baseDecoderFactory)
                } else {
                    baseDecoderFactory
                }
                val encoderFactory = DefaultVideoEncoderFactory(eglBase?.eglBaseContext, eglBase != null, false)

                val pcf = PeerConnectionFactory.builder()
                    .setAudioDeviceModule(adm)
                    .setVideoDecoderFactory(decoderFactory)
                    .setVideoEncoderFactory(encoderFactory)
                    .createPeerConnectionFactory()
                factory = pcf

                val rtcConfig = PeerConnection.RTCConfiguration(emptyList()).apply {
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                    bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                    rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
                    continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
                }

                val createdPc = pcf.createPeerConnection(rtcConfig, peerObserver)
                    ?: throw IllegalStateException("Failed to create PeerConnection")
                peerConnection = createdPc
                createdPc
            } finally {
                runCatching { Process.setThreadPriority(prevPrio) }
            }
        }

        // Unified Plan: declare receive-only video & audio transceivers before offer
        pc.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
        )
        pc.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
        )

        // Create xCloud's 4 DataChannels with their required subprotocols
        val chCoordinator = ControlAndMessageChannels(
            width = width,
            height = height,
            inputHandler = inputHandler,
            analogMinIntervalMs = 4L,
        )
        channels = chCoordinator

        pc.createDataChannel("chat", DataChannel.Init().apply {
            ordered = true
            protocol = "chatV1"
        })
        pc.createDataChannel("control", DataChannel.Init().apply {
            ordered = true
            protocol = "controlV1"
        })?.let { chCoordinator.attachControlChannel(it) }
        pc.createDataChannel("input", DataChannel.Init().apply {
            ordered = true
            protocol = "1.0"
        })?.let { chCoordinator.attachInputChannel(it) }
        pc.createDataChannel("message", DataChannel.Init().apply {
            ordered = true
            protocol = "messageV1"
        })?.let { chCoordinator.attachMessageChannel(it) }

        onStatus("Creating WebRTC offer...")
        val offer = createOfferSuspend(pc)
        val mungedOffer = SdpMunger.preferH264AndSetBitrate(offer.description, maxBitrateKbps, preferHighProfile)
        setLocalDescriptionSuspend(pc, SessionDescription(SessionDescription.Type.OFFER, mungedOffer))

        onStatus("Negotiating SDP with xCloud...")
        val remoteAnswerSdp = api.exchangeSdp(host, gsToken, sessionPath, mungedOffer)
        val decoupledAnswerSdp = SdpMunger.decoupleAvSync(remoteAnswerSdp)
        setRemoteDescriptionSuspend(pc, SessionDescription(SessionDescription.Type.ANSWER, decoupledAnswerSdp))
        sdpReady.set(true)
        onStatus("Connecting ICE media path...")

        // Flush first buffered ICE candidate now that SDP answer is applied
        pendingLocalCandidates.firstOrNull()?.let { sendIceCandidateOnce(it) }

        startStatsLoop()
        startKeepaliveLoop()
    }

    fun requestKeyframe() {
        channels?.requestKeyframe()
    }

    fun sendXboxGuideTap() {
        channels?.sendXboxGuideTap()
    }

    fun setLocalCoopEnabled(enabled: Boolean) {
        channels?.setLocalCoopEnabled(enabled)
    }

    fun sampleStatsNow(onComplete: (() -> Unit)? = null) {
        val pc = peerConnection
        if (pc == null || closed.get()) {
            onComplete?.invoke()
            return
        }
        pc.getStats { report ->
            parseStatsReport(report)
            onComplete?.invoke()
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { channels?.close() }
        runCatching {
            val sink: VideoSink = if (directSurfaceProvider != null) noOpSink else (renderer ?: noOpSink)
            activeVideoTrack?.removeSink(sink)
        }
        runCatching { peerConnection?.close() }
        runCatching { peerConnection?.dispose() }
        runCatching { factory?.dispose() }
        runCatching { audioDeviceModule?.release() }
        runCatching { renderer?.release() }
        runCatching { eglBase?.release() }
    }

    private val peerObserver = object : PeerConnection.Observer {
        override fun onIceCandidate(candidate: IceCandidate) {
            if (closed.get()) return
            pendingLocalCandidates.add(candidate)
            if (sdpReady.get()) {
                sendIceCandidateOnce(candidate)
            }
        }

        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit

        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
            Log.i(TAG, "PeerConnection state: $newState")
            when (newState) {
                PeerConnection.PeerConnectionState.CONNECTED -> {
                    wasConnected.set(true)
                    onStatus("")
                }
                PeerConnection.PeerConnectionState.CLOSED,
                PeerConnection.PeerConnectionState.DISCONNECTED,
                -> if (!closed.get()) {
                    val graceful = wasConnected.get()
                    onSessionEnded(
                        if (graceful) "Game session ended" else "Stream disconnected ($newState)",
                        graceful,
                    )
                }
                PeerConnection.PeerConnectionState.FAILED -> if (!closed.get()) {
                    onSessionEnded("Connection lost ($newState)", false)
                }
                else -> Unit
            }
        }

        override fun onTrack(transceiver: RtpTransceiver?) {
            val track = transceiver?.receiver?.track()
            if (track is VideoTrack) {
                attachVideoTrack(track)
            }
        }

        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
            val track = receiver?.track()
            if (track is VideoTrack && activeVideoTrack == null) {
                attachVideoTrack(track)
            }
        }

        private fun attachVideoTrack(track: VideoTrack) {
            activeVideoTrack = track
            track.setEnabled(true)
            if (directSurfaceProvider != null) {
                Log.i(TAG, "Attached remote VideoTrack with zero-copy DirectSurfaceH264Decoder")
                track.addSink(noOpSink)
            } else if (renderer != null) {
                Log.i(TAG, "Attached remote VideoTrack to hardware SurfaceViewRenderer")
                track.addSink(renderer)
            }
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) = Unit
        override fun onAddStream(stream: MediaStream?) = Unit
        override fun onRemoveStream(stream: MediaStream?) = Unit
        override fun onDataChannel(dc: DataChannel?) = Unit
        override fun onRenegotiationNeeded() = Unit
    }

    private fun sendIceCandidateOnce(candidate: IceCandidate) {
        if (!iceSent.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                val remotes = api.exchangeIce(
                    host = host,
                    gsToken = gsToken,
                    sessionPath = sessionPath,
                    candidate = candidate.sdp,
                    sdpMid = candidate.sdpMid ?: "0",
                    sdpMLineIndex = candidate.sdpMLineIndex,
                )
                addRemoteCandidates(remotes)
            }.onFailure { err ->
                Log.e(TAG, "ICE exchange failed", err)
                onSessionEnded("ICE exchange failed: ${err.message}", false)
            }
        }
    }

    private fun addRemoteCandidates(remotes: List<RemoteIceCandidate>) {
        val pc = peerConnection ?: return
        for (c in remotes) {
            val sdp = c.candidate.removePrefix("a=")
            pc.addIceCandidate(IceCandidate(c.sdpMid, c.sdpMLineIndex, sdp))
        }
        Log.i(TAG, "Added ${remotes.size} remote ICE candidates")
    }

    private fun startStatsLoop() {
        scope.launch(Dispatchers.Default) {
            while (!closed.get()) {
                delay(2000L)
                if (!isHudEnabled()) continue
                val pc = peerConnection ?: break
                pc.getStats { report -> parseStatsReport(report) }
            }
        }
    }

    private fun startKeepaliveLoop() {
        scope.launch(Dispatchers.IO) {
            while (!closed.get()) {
                delay(55_000L)
                if (!closed.get()) {
                    api.sendKeepalive(host, gsToken, sessionPath)
                }
            }
        }
    }

    private fun parseStatsReport(report: RTCStatsReport) {
        var width = 0
        var height = 0
        var fps = 0.0
        var totalDecodeSec = 0.0
        var totalProcessingSec = 0.0
        var totalAssemblySec = 0.0
        var framesAssembled = 0L
        var framesDecoded = 0L
        var framesDropped = 0L
        var keyFramesDecoded = 0L
        var videoPacketsLost = 0L
        var nackCount = 0L
        var pliCount = 0L
        var firCount = 0L
        var jitterBufDelaySec = 0.0
        var jitterBufEmitted = 0L
        var bytesReceived = 0L
        var jitterMs = 0.0
        var pingMs = 0.0
        var availIncomingBps = 0.0
        var decoderImpl = ""
        var audioJbDelaySec = 0.0
        var audioJbEmitted = 0L
        var audioPacketsLost = 0L
        var audioConcealed = 0L
        var audioTotalSamples = 0L

        for (stat in report.statsMap.values) {
            val m = stat.members
            if (stat.type == "inbound-rtp" && m["kind"] == "video") {
                width = (m["frameWidth"] as? Number)?.toInt() ?: 0
                height = (m["frameHeight"] as? Number)?.toInt() ?: 0
                fps = (m["framesPerSecond"] as? Number)?.toDouble() ?: 0.0
                totalDecodeSec = (m["totalDecodeTime"] as? Number)?.toDouble() ?: 0.0
                totalProcessingSec = (m["totalProcessingDelay"] as? Number)?.toDouble() ?: 0.0
                totalAssemblySec = (m["totalAssemblyTime"] as? Number)?.toDouble() ?: 0.0
                framesAssembled = (m["framesAssembledFromMultiplePackets"] as? Number)?.toLong() ?: 0L
                framesDecoded = (m["framesDecoded"] as? Number)?.toLong() ?: 0L
                framesDropped = (m["framesDropped"] as? Number)?.toLong() ?: 0L
                keyFramesDecoded = (m["keyFramesDecoded"] as? Number)?.toLong() ?: 0L
                videoPacketsLost = (m["packetsLost"] as? Number)?.toLong() ?: 0L
                nackCount = (m["nackCount"] as? Number)?.toLong() ?: 0L
                pliCount = (m["pliCount"] as? Number)?.toLong() ?: 0L
                firCount = (m["firCount"] as? Number)?.toLong() ?: 0L
                jitterBufDelaySec = (m["jitterBufferDelay"] as? Number)?.toDouble() ?: 0.0
                jitterBufEmitted = (m["jitterBufferEmittedCount"] as? Number)?.toLong() ?: 0L
                bytesReceived = (m["bytesReceived"] as? Number)?.toLong() ?: 0L
                jitterMs = ((m["jitter"] as? Number)?.toDouble() ?: 0.0) * 1000.0
                decoderImpl = (m["decoderImplementation"] as? String).orEmpty()
            } else if (stat.type == "inbound-rtp" && m["kind"] == "audio") {
                audioJbDelaySec = (m["jitterBufferDelay"] as? Number)?.toDouble() ?: 0.0
                audioJbEmitted = (m["jitterBufferEmittedCount"] as? Number)?.toLong() ?: 0L
                audioPacketsLost = (m["packetsLost"] as? Number)?.toLong() ?: 0L
                audioConcealed = (m["concealedSamples"] as? Number)?.toLong() ?: 0L
                audioTotalSamples = (m["totalSamplesReceived"] as? Number)?.toLong() ?: 0L
            } else if (stat.type == "candidate-pair" && m["nominated"] == true) {
                val rttSec = (m["currentRoundTripTime"] as? Number)?.toDouble() ?: 0.0
                if (rttSec > 0.0) pingMs = rttSec * 1000.0
                availIncomingBps = (m["availableIncomingBitrate"] as? Number)?.toDouble() ?: 0.0
            }
        }

        val now = System.currentTimeMillis()
        val deltaFrames = (framesDecoded - prevFramesDecoded).coerceAtLeast(0L)
        val deltaDropped = (framesDropped - prevFramesDropped).coerceAtLeast(0L)
        val deltaTotal = deltaFrames + deltaDropped
        val rollingDropPct = if (deltaTotal > 0L) (deltaDropped * 100.0 / deltaTotal) else 0.0

        val deltaDecodeSec = (totalDecodeSec - prevDecodeTimeSec).coerceAtLeast(0.0)
        val dtMs = if (deltaFrames > 0) {
            (deltaDecodeSec / deltaFrames) * 1000.0
        } else if (framesDecoded > 0) {
            (totalDecodeSec / framesDecoded) * 1000.0
        } else {
            0.0
        }

        val deltaProcSec = (totalProcessingSec - prevProcessingSec).coerceAtLeast(0.0)
        val procMs = if (deltaFrames > 0) {
            (deltaProcSec / deltaFrames) * 1000.0
        } else if (framesDecoded > 0) {
            (totalProcessingSec / framesDecoded) * 1000.0
        } else {
            0.0
        }

        val deltaJbCount = (jitterBufEmitted - prevJitterBufEmitted).coerceAtLeast(0L)
        val deltaJbSec = (jitterBufDelaySec - prevJitterBufDelaySec).coerceAtLeast(0.0)
        val jbMs = if (deltaJbCount > 0) {
            (deltaJbSec / deltaJbCount) * 1000.0
        } else if (jitterBufEmitted > 0) {
            (jitterBufDelaySec / jitterBufEmitted) * 1000.0
        } else {
            0.0
        }

        val bitrateMbps = if (prevStatsTsMs > 0 && now > prevStatsTsMs) {
            val deltaBytes = (bytesReceived - prevBytesReceived).coerceAtLeast(0L)
            (deltaBytes * 8.0) / ((now - prevStatsTsMs) * 1000.0)
        } else {
            0.0
        }

        prevFramesDecoded = framesDecoded
        prevFramesDropped = framesDropped
        prevDecodeTimeSec = totalDecodeSec
        prevProcessingSec = totalProcessingSec
        prevJitterBufEmitted = jitterBufEmitted
        prevJitterBufDelaySec = jitterBufDelaySec
        prevBytesReceived = bytesReceived
        prevStatsTsMs = now

        val isDirect = DirectSurfaceH264Decoder.directSurfaceActive
        val codecLabel = DirectSurfaceH264Decoder.activeCodecName
            .ifBlank { LowLatencyVideoDecoder.lastCodecName }
            .ifBlank { decoderImpl }
        val llActive = DirectSurfaceH264Decoder.lowLatencyInjected || LowLatencyVideoDecoder.lowLatencyInjected
        val statsObj = StreamStats(
            width = width,
            height = height,
            fps = fps,
            decodeTimeMs = dtMs,
            jitterBufMs = jbMs,
            pingMs = pingMs,
            jitterMs = jitterMs,
            bitrateMbps = bitrateMbps,
            framesDropped = framesDropped,
            framesDecoded = framesDecoded,
            rollingDropPct = rollingDropPct,
            processingDelayMs = procMs,
            decoderName = codecLabel,
            lowLatencyActive = llActive,
            directSurface = isDirect,
        )

        telemetryServer?.let { srv ->
            val avgDtMs = if (framesDecoded > 0) (totalDecodeSec / framesDecoded) * 1000.0 else 0.0
            val avgProcMs = if (framesDecoded > 0) (totalProcessingSec / framesDecoded) * 1000.0 else 0.0
            val avgAsmMs = if (framesAssembled > 0) (totalAssemblySec / framesAssembled) * 1000.0 else 0.0
            val audioJbMs = if (audioJbEmitted > 0) (audioJbDelaySec / audioJbEmitted) * 1000.0 else 0.0
            val inputM = channels?.getInputMetrics()
            srv.updateSnapshot(
                JSONObject().apply {
                    put("video", JSONObject().apply {
                        put("width", width)
                        put("height", height)
                        put("fps", fps)
                        put("decodeTimeMs", dtMs)
                        put("avgDecodeTimeMs", avgDtMs)
                        put("jitterBufferMs", jbMs)
                        put("processingDelayMs", procMs)
                        put("avgProcessingDelayMs", avgProcMs)
                        put("assemblyTimeMs", avgAsmMs)
                        put("bitrateMbps", bitrateMbps)
                        put("framesDecoded", framesDecoded)
                        put("framesDropped", framesDropped)
                        put("rollingDropPct", rollingDropPct)
                        put("keyFramesDecoded", keyFramesDecoded)
                        put("packetsLost", videoPacketsLost)
                        put("nackCount", nackCount)
                        put("pliCount", pliCount)
                        put("firCount", firCount)
                        put("decoder", codecLabel)
                        put("decoderImpl", decoderImpl)
                        put("lowLatencyInjected", llActive)
                        put("directSurface", isDirect)
                        put("directRenderedFrames", DirectSurfaceH264Decoder.getRenderedFrames())
                        put("directAvgDecodeMs", DirectSurfaceH264Decoder.getAvgDirectDecodeMs())
                        put("directBackpressureDrops", DirectSurfaceH264Decoder.getBackpressureDrops())
                    })
                    put("audio", JSONObject().apply {
                        put("jitterBufferMs", audioJbMs)
                        put("packetsLost", audioPacketsLost)
                        put("concealedSamples", audioConcealed)
                        put("totalSamples", audioTotalSamples)
                    })
                    put("network", JSONObject().apply {
                        put("pingMs", pingMs)
                        put("jitterMs", jitterMs)
                        put("availableIncomingMbps", availIncomingBps / 1_000_000.0)
                        put("host", host)
                    })
                    put("input", JSONObject().apply {
                        put("packetsSent", inputM?.packetsSent ?: 0L)
                        put("rumblePacketsReceived", inputM?.rumblePacketsReceived ?: 0L)
                        put("lastDispatchUs", inputM?.lastDispatchUs ?: 0L)
                        put("localCoop", inputHandler.isLocalCoopEnabled())
                        put("activeGamepads", channels?.getActiveSlotCount() ?: 1)
                    })
                },
            )
        }

        onStats(statsObj)
    }

    private suspend fun createOfferSuspend(pc: PeerConnection): SessionDescription =
        suspendCoroutine { cont ->
            val constraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
            }
            pc.createOffer(
                object : SimpleSdpObserver() {
                    override fun onCreateSuccess(sdp: SessionDescription) = cont.resume(sdp)
                    override fun onCreateFailure(err: String?) = cont.resumeWithException(RuntimeException("createOffer: $err"))
                },
                constraints,
            )
        }

    private suspend fun setLocalDescriptionSuspend(pc: PeerConnection, sdp: SessionDescription) =
        suspendCoroutine<Unit> { cont ->
            pc.setLocalDescription(
                object : SimpleSdpObserver() {
                    override fun onSetSuccess() = cont.resume(Unit)
                    override fun onSetFailure(err: String?) = cont.resumeWithException(RuntimeException("setLocalDescription: $err"))
                },
                sdp,
            )
        }

    private suspend fun setRemoteDescriptionSuspend(pc: PeerConnection, sdp: SessionDescription) =
        suspendCoroutine<Unit> { cont ->
            pc.setRemoteDescription(
                object : SimpleSdpObserver() {
                    override fun onSetSuccess() = cont.resume(Unit)
                    override fun onSetFailure(err: String?) = cont.resumeWithException(RuntimeException("setRemoteDescription: $err"))
                },
                sdp,
            )
        }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(err: String?) = Unit
        override fun onSetFailure(err: String?) = Unit
    }
}
