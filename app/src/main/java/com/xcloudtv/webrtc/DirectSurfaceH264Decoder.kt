package com.xcloudtv.webrtc

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import org.webrtc.EncodedImage
import org.webrtc.JavaI420Buffer
import org.webrtc.VideoCodecInfo
import org.webrtc.VideoCodecStatus
import org.webrtc.VideoDecoder
import org.webrtc.VideoDecoderFactory
import org.webrtc.VideoFrame
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Tracks a plain Android SurfaceView's Surface lifecycle so DirectSurfaceH264Decoder
 * can render MediaCodec output directly to the Hardware Composer (HWC) display plane —
 * bypassing WebRTC's SurfaceTexture lock, EglThread, Mali-G31 GLES shader blit, and eglSwapBuffers.
 */
class DirectSurfaceProvider(
    private val onVideoSizeChanged: ((Int, Int) -> Unit)? = null,
) : SurfaceHolder.Callback {
    private val lock = Any()

    @Volatile
    private var surface: Surface? = null

    @Volatile
    private var surfaceReadyLatch = CountDownLatch(1)

    @Volatile
    private var onSurfaceLostListener: (() -> Unit)? = null

    fun setOnSurfaceLostListener(listener: (() -> Unit)?) {
        onSurfaceLostListener = listener
    }

    fun getCurrentSurface(): Surface? {
        val s = surface
        return if (s != null && s.isValid) s else null
    }

    fun awaitSurface(timeoutMs: Long = 2500L): Surface? {
        getCurrentSurface()?.let { return it }
        runCatching { surfaceReadyLatch.await(timeoutMs, TimeUnit.MILLISECONDS) }
        return getCurrentSurface()
    }

    fun notifyVideoSize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            onVideoSizeChanged?.invoke(width, height)
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        synchronized(lock) {
            surface = holder.surface
            surfaceReadyLatch.countDown()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        synchronized(lock) {
            surface = holder.surface
            surfaceReadyLatch.countDown()
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        synchronized(lock) {
            surface = null
            surfaceReadyLatch = CountDownLatch(1)
        }
        onSurfaceLostListener?.invoke()
    }
}

/**
 * VideoDecoderFactory that routes H.264 to DirectSurfaceH264Decoder (zero-copy hardware
 * MediaCodec -> SurfaceView HWC) and falls back cleanly for any non-H.264 codec.
 */
class DirectSurfaceVideoDecoderFactory(
    private val surfaceProvider: DirectSurfaceProvider,
    private val fallbackFactory: VideoDecoderFactory,
) : VideoDecoderFactory {

    override fun createDecoder(codecInfo: VideoCodecInfo): VideoDecoder? {
        val name = codecInfo.name.orEmpty()
        if (name.equals("H264", ignoreCase = true)) {
            val hwCodecName = DirectSurfaceH264Decoder.findHardwareAvcDecoderName()
            if (hwCodecName != null) {
                return DirectSurfaceH264Decoder(hwCodecName, surfaceProvider)
            }
        }
        return fallbackFactory.createDecoder(codecInfo)
    }

    override fun getSupportedCodecs(): Array<VideoCodecInfo> {
        val fallback = fallbackFactory.supportedCodecs
        if (fallback.any { it.name.equals("H264", ignoreCase = true) }) {
            return fallback
        }
        val h264Baseline = VideoCodecInfo(
            "H264",
            mapOf(
                "level-asymmetry-allowed" to "1",
                "packetization-mode" to "1",
                "profile-level-id" to "42e01f",
            ),
            emptyList(),
        )
        val h264High = VideoCodecInfo(
            "H264",
            mapOf(
                "level-asymmetry-allowed" to "1",
                "packetization-mode" to "1",
                "profile-level-id" to "640c1f",
            ),
            emptyList(),
        )
        return (listOf(h264High, h264Baseline) + fallback).toTypedArray()
    }
}

/**
 * Zero-copy asynchronous hardware H.264 VideoDecoder that binds MediaCodec directly to a plain
 * SurfaceView's Surface.
 *
 * Why this beats WebRTC's built-in AndroidVideoDecoder on low-end TV sticks (e.g. Amlogic + Mali-G31):
 *   - Eliminates AndroidVideoDecoder's 1-frame SurfaceTexture lock (hasPendingTexture)
 *   - Eliminates decoder-texture thread -> EglThread handoff (both NI=0 in WebRTC SDK)
 *   - Eliminates 1080p Mali-G31 GLES OES-to-RGBA fragment shader blit + eglSwapBuffers
 *   - Uses MediaCodec async Callback on THREAD_PRIORITY_URGENT_DISPLAY so decoded frames are
 *     released straight to SurfaceFlinger HWC (releaseOutputBuffer(index, true)) immediately
 *   - Still reports exact frame dimensions, captureTimeNs, and decodeTimeMs back through
 *     VideoDecoder.Callback so WebRTC getStats() stays 100% accurate.
 */
class DirectSurfaceH264Decoder(
    private val codecName: String,
    private val surfaceProvider: DirectSurfaceProvider,
) : VideoDecoder {

    companion object {
        private const val TAG = "DirectSurfaceH264"
        private const val OPERATING_RATE = 0x7FFF
        private const val INPUT_POLL_TIMEOUT_MS = 180L

        @Volatile
        var activeCodecName: String = ""
            private set

        @Volatile
        var directSurfaceActive: Boolean = false
            private set

        @Volatile
        var lowLatencyInjected: Boolean = false
            private set

        private val renderedFramesCount = AtomicLong(0L)
        private val droppedBackpressureCount = AtomicLong(0L)
        private val totalDirectDecodeMs = AtomicLong(0L)

        fun getRenderedFrames(): Long = renderedFramesCount.get()
        fun getBackpressureDrops(): Long = droppedBackpressureCount.get()
        fun getAvgDirectDecodeMs(): Double {
            val frames = renderedFramesCount.get()
            return if (frames > 0L) totalDirectDecodeMs.get().toDouble() / frames else 0.0
        }

        fun resetTelemetry() {
            activeCodecName = ""
            directSurfaceActive = false
            lowLatencyInjected = false
            renderedFramesCount.set(0L)
            droppedBackpressureCount.set(0L)
            totalDirectDecodeMs.set(0L)
        }

        private val scanLock = Any()

        @Volatile
        private var hwAvcScanned: Boolean = false

        @Volatile
        private var cachedHwAvcDecoderName: String? = null

        fun isHardwareAvcScanned(): Boolean = hwAvcScanned

        fun getCachedHardwareAvcDecoderName(): String? = cachedHwAvcDecoderName

        /**
         * Finds and caches the best hardware AVC decoder on this device, preferring low-latency
         * codecs (such as c2.amlogic.avc.decoder). Cached per-process because MediaCodecList
         * Binder IPC can block for several seconds on low-end TV sticks under flash I/O load.
         */
        fun findHardwareAvcDecoderName(): String? {
            if (hwAvcScanned) return cachedHwAvcDecoderName
            synchronized(scanLock) {
                if (hwAvcScanned) return cachedHwAvcDecoderName
                val found = runCatching {
                    val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                    var bestName: String? = null
                    var bestScore = Int.MIN_VALUE

                    for (info in list.codecInfos) {
                        if (info.isEncoder) continue
                        if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }) {
                            continue
                        }
                        if (isSoftwareCodec(info)) continue

                        val caps = runCatching {
                            info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                        }.getOrNull() ?: continue

                        var score = 10
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                            caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                        ) {
                            score += 100
                        }
                        if (caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_AdaptivePlayback)) {
                            score += 20
                        }
                        val lower = info.name.lowercase(Locale.US)
                        if (lower.startsWith("c2.")) score += 15
                        if (lower.contains(".secure")) score -= 1000 // never pick DRM secure decoder for WebRTC

                        if (score > bestScore && score > 0) {
                            bestScore = score
                            bestName = info.name
                        }
                    }
                    bestName
                }.getOrNull()
                cachedHwAvcDecoderName = found
                hwAvcScanned = true
                Log.i(TAG, "Cached hardware AVC decoder: ${found ?: "none"}")
                return found
            }
        }

        private fun isSoftwareCodec(info: MediaCodecInfo): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                if (info.isSoftwareOnly) return true
            }
            val lower = info.name.lowercase(Locale.US)
            return lower.startsWith("omx.google.") ||
                lower.startsWith("c2.android.") ||
                lower.contains(".sw.") ||
                lower.contains("ffmpeg")
        }
    }

    private data class FrameMeta(
        val decodeStartMs: Long,
        val captureTimeNs: Long,
        val rotation: Int,
        val width: Int,
        val height: Int,
    )

    private val codecLock = Any()
    private val running = AtomicBoolean(false)
    private val codecError = AtomicBoolean(false)

    @Volatile
    private var codec: MediaCodec? = null

    @Volatile
    private var callbackThread: HandlerThread? = null

    @Volatile
    private var decodeCallback: VideoDecoder.Callback? = null

    @Volatile
    private var keyFrameRequired = true

    @Volatile
    private var decodedWidth = 1920

    @Volatile
    private var decodedHeight = 1080

    private val availableInputIndices = ArrayBlockingQueue<Int>(32)
    private val inflightFrames = ConcurrentHashMap<Long, FrameMeta>()

    override fun initDecode(
        settings: VideoDecoder.Settings?,
        decodeCallback: VideoDecoder.Callback?,
    ): VideoCodecStatus {
        this.decodeCallback = decodeCallback
        val initW = (settings?.width ?: 1920).coerceAtLeast(320)
        val initH = (settings?.height ?: 1080).coerceAtLeast(180)
        decodedWidth = initW
        decodedHeight = initH
        resetTelemetry()

        val surface = surfaceProvider.awaitSurface(2500L)
        if (surface == null) {
            Log.e(TAG, "Surface not available during initDecode")
            return VideoCodecStatus.ERROR
        }

        surfaceProvider.setOnSurfaceLostListener {
            Log.i(TAG, "Surface destroyed — releasing direct MediaCodec safely")
            releaseCodecInternal()
        }

        return startCodecInternal(surface, initW, initH)
    }

    override fun decode(frame: EncodedImage?, info: VideoDecoder.DecodeInfo?): VideoCodecStatus {
        if (frame == null || frame.buffer == null) return VideoCodecStatus.ERR_PARAMETER
        val size = frame.buffer.remaining()
        if (size <= 0) return VideoCodecStatus.ERR_PARAMETER

        if (codecError.compareAndSet(true, false)) {
            val s = surfaceProvider.getCurrentSurface() ?: return VideoCodecStatus.NO_OUTPUT
            Log.w(TAG, "Recovering direct MediaCodec after CodecException")
            releaseCodecInternal()
            val status = startCodecInternal(s, decodedWidth, decodedHeight)
            if (status != VideoCodecStatus.OK) return status
        }

        val activeCodec = codec
        if (!running.get() || activeCodec == null) {
            return VideoCodecStatus.UNINITIALIZED
        }

        if (keyFrameRequired) {
            if (frame.frameType != EncodedImage.FrameType.VideoFrameKey) {
                return VideoCodecStatus.NO_OUTPUT
            }
            keyFrameRequired = false
        }

        val inputIndex = try {
            availableInputIndices.poll(INPUT_POLL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return VideoCodecStatus.NO_OUTPUT
        }

        if (inputIndex == null) {
            droppedBackpressureCount.incrementAndGet()
            Log.w(TAG, "No HW input buffer available within ${INPUT_POLL_TIMEOUT_MS}ms; requesting keyframe")
            keyFrameRequired = true
            return VideoCodecStatus.NO_OUTPUT
        }

        return try {
            val inputBuffer = activeCodec.getInputBuffer(inputIndex)
                ?: return VideoCodecStatus.NO_OUTPUT
            if (inputBuffer.capacity() < size) {
                Log.e(TAG, "HW input buffer too small: cap=${inputBuffer.capacity()} < size=$size")
                keyFrameRequired = true
                return VideoCodecStatus.NO_OUTPUT
            }

            inputBuffer.clear()
            inputBuffer.put(frame.buffer)

            val ptsUs = TimeUnit.NANOSECONDS.toMicros(frame.captureTimeNs).coerceAtLeast(0L)
            val w = if (frame.encodedWidth > 0) frame.encodedWidth else decodedWidth
            val h = if (frame.encodedHeight > 0) frame.encodedHeight else decodedHeight

            if (inflightFrames.size > 64) {
                inflightFrames.clear()
            }
            inflightFrames[ptsUs] = FrameMeta(
                decodeStartMs = SystemClock.elapsedRealtime(),
                captureTimeNs = frame.captureTimeNs,
                rotation = frame.rotation,
                width = w,
                height = h,
            )

            val flags = if (frame.frameType == EncodedImage.FrameType.VideoFrameKey) {
                MediaCodec.BUFFER_FLAG_KEY_FRAME
            } else {
                0
            }

            activeCodec.queueInputBuffer(inputIndex, 0, size, ptsUs, flags)
            VideoCodecStatus.OK
        } catch (t: Throwable) {
            Log.e(TAG, "queueInputBuffer failed on $codecName: ${t.message}")
            keyFrameRequired = true
            codecError.set(true)
            VideoCodecStatus.NO_OUTPUT
        }
    }

    override fun release(): VideoCodecStatus {
        surfaceProvider.setOnSurfaceLostListener(null)
        releaseCodecInternal()
        decodeCallback = null
        directSurfaceActive = false
        return VideoCodecStatus.OK
    }

    override fun getImplementationName(): String = "$codecName (direct-surface)"

    private fun startCodecInternal(surface: Surface, width: Int, height: Int): VideoCodecStatus {
        synchronized(codecLock) {
            return try {
                availableInputIndices.clear()
                inflightFrames.clear()
                keyFrameRequired = true
                codecError.set(false)

                val ht = HandlerThread(
                    "xcloud-hw-out",
                    Process.THREAD_PRIORITY_URGENT_DISPLAY,
                ).apply { start() }
                callbackThread = ht
                val handler = Handler(ht.looper)

                val mc = MediaCodec.createByCodecName(codecName)
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
                applyLowLatencyAdaptiveFormat(format, codecName, width, height)

                mc.setCallback(codecCallback, handler)
                mc.configure(format, surface, null, 0)
                mc.start()

                codec = mc
                running.set(true)
                activeCodecName = codecName
                directSurfaceActive = true
                lowLatencyInjected = true
                Log.i(TAG, "Started zero-copy direct-surface decoder $codecName (${width}x${height}) at URGENT_DISPLAY")
                VideoCodecStatus.OK
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to start direct-surface decoder $codecName", t)
                releaseCodecInternal()
                VideoCodecStatus.ERROR
            }
        }
    }

    private fun releaseCodecInternal() {
        synchronized(codecLock) {
            running.set(false)
            availableInputIndices.clear()
            inflightFrames.clear()
            val mc = codec
            codec = null
            if (mc != null) {
                runCatching { mc.stop() }
                runCatching { mc.release() }
            }
            val ht = callbackThread
            callbackThread = null
            if (ht != null) {
                runCatching { ht.quitSafely() }
            }
        }
    }

    private val codecCallback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(mc: MediaCodec, index: Int) {
            if (!running.get() || mc !== codec) return
            if (!availableInputIndices.offer(index)) {
                Log.w(TAG, "Input index queue full; dropping stale index $index")
            }
        }

        override fun onOutputBufferAvailable(
            mc: MediaCodec,
            index: Int,
            info: MediaCodec.BufferInfo,
        ) {
            if (!running.get() || mc !== codec) return

            val render = info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
            try {
                // Release straight to SurfaceFlinger HWC FIRST for minimum photon latency!
                mc.releaseOutputBuffer(index, render)
            } catch (t: Throwable) {
                if (running.get()) {
                    Log.w(TAG, "releaseOutputBuffer($index) failed: ${t.message}")
                    codecError.set(true)
                }
                return
            }

            if (!render) return

            val nowMs = SystemClock.elapsedRealtime()
            val meta = inflightFrames.remove(info.presentationTimeUs)
            val decodeMs = if (meta != null) {
                (nowMs - meta.decodeStartMs).toInt().coerceAtLeast(0)
            } else {
                0
            }
            renderedFramesCount.incrementAndGet()
            totalDirectDecodeMs.addAndGet(decodeMs.toLong())

            val cb = decodeCallback ?: return
            val w = decodedWidth.coerceAtLeast(meta?.width ?: 1920)
            val h = decodedHeight.coerceAtLeast(meta?.height ?: 1080)
            val tsNs = meta?.captureTimeNs ?: (info.presentationTimeUs * 1000L)
            val rot = meta?.rotation ?: 0

            val stubFrame = VideoFrame(DirectRenderedFrameBuffer(w, h), rot, tsNs)
            try {
                cb.onDecodedFrame(stubFrame, decodeMs, null)
            } finally {
                stubFrame.release()
            }
        }

        override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) {
            Log.e(TAG, "MediaCodec async error (recoverable=${e.isRecoverable}): ${e.diagnosticInfo}", e)
            codecError.set(true)
            keyFrameRequired = true
        }

        override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) {
            val cropW = if (format.containsKey("crop-right") && format.containsKey("crop-left")) {
                format.getInteger("crop-right") - format.getInteger("crop-left") + 1
            } else {
                format.getInteger(MediaFormat.KEY_WIDTH)
            }
            val cropH = if (format.containsKey("crop-bottom") && format.containsKey("crop-top")) {
                format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1
            } else {
                format.getInteger(MediaFormat.KEY_HEIGHT)
            }
            if (cropW > 0 && cropH > 0) {
                decodedWidth = cropW
                decodedHeight = cropH
                surfaceProvider.notifyVideoSize(cropW, cropH)
                Log.i(TAG, "Output format changed: ${cropW}x${cropH}")
            }
        }
    }

    private fun applyLowLatencyAdaptiveFormat(format: MediaFormat, name: String, width: Int, height: Int) {
        // Adaptive playback bounds prevent codec teardown on dynamic 720p <-> 1080p <-> 1440p changes
        putIntSafe(format, MediaFormat.KEY_MAX_WIDTH, maxOf(2560, width))
        putIntSafe(format, MediaFormat.KEY_MAX_HEIGHT, maxOf(1440, height))

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            putIntSafe(format, MediaFormat.KEY_LOW_LATENCY, 1)
        } else {
            putIntSafe(format, "low-latency", 1)
        }
        putIntSafe(format, MediaFormat.KEY_PRIORITY, 0)
        putIntSafe(format, MediaFormat.KEY_OPERATING_RATE, OPERATING_RATE)
        putIntSafe(format, "allow-frame-drop", 1)
        putIntSafe(format, "vdec-lowlatency", 1)
        putIntSafe(format, "vendor.low-latency.enable", 1)

        if (name.lowercase(Locale.US).contains("amlogic")) {
            putIntSafe(format, "vendor.amlogic.lowlatency.mode", 1)
            putIntSafe(format, "vendor.amlogic.tunnel.mode", 0)
        }
    }

    private fun putIntSafe(format: MediaFormat, key: String, value: Int) {
        try {
            format.setInteger(key, value)
        } catch (t: Throwable) {
            Log.w(TAG, "Skipping MediaFormat key $key: ${t.message}")
        }
    }
}

/**
 * Zero-allocation placeholder VideoFrame.Buffer passed back to WebRTC after MediaCodec has
 * already rendered the frame directly to the SurfaceView HWC plane. Reports real width/height
 * so PeerConnection.getStats() stays accurate without ever allocating or copying pixel data.
 */
private class DirectRenderedFrameBuffer(
    private val frameWidth: Int,
    private val frameHeight: Int,
) : VideoFrame.Buffer {
    private val refCount = AtomicInteger(1)

    override fun getWidth(): Int = frameWidth
    override fun getHeight(): Int = frameHeight

    override fun toI420(): VideoFrame.I420Buffer = JavaI420Buffer.allocate(2, 2)

    override fun retain() {
        refCount.incrementAndGet()
    }

    override fun release() {
        refCount.decrementAndGet()
    }

    override fun cropAndScale(
        cropX: Int,
        cropY: Int,
        cropWidth: Int,
        cropHeight: Int,
        scaleWidth: Int,
        scaleHeight: Int,
    ): VideoFrame.Buffer = DirectRenderedFrameBuffer(scaleWidth, scaleHeight)
}
