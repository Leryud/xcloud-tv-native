package com.xcloudtv.webrtc

import android.media.MediaFormat
import android.os.Build
import android.util.Log
import org.webrtc.EglBase
import org.webrtc.EncodedImage
import org.webrtc.HardwareVideoDecoderFactory
import org.webrtc.SoftwareVideoDecoderFactory
import org.webrtc.VideoCodecInfo
import org.webrtc.VideoCodecStatus
import org.webrtc.VideoDecoder
import org.webrtc.VideoDecoderFactory
import java.lang.reflect.Field
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Locale

/**
 * Wraps WebRTC's DefaultVideoDecoderFactory and intercepts MediaCodecWrapper.configure()
 * to inject Android 11+ KEY_LOW_LATENCY and Amlogic Codec2 low-latency vendor keys
 * (verified supported by c2.amlogic.avc.decoder on Skyworth HP4609).
 */
class AmlogicLowLatencyVideoDecoderFactory(
    eglContext: EglBase.Context?,
) : VideoDecoderFactory {

    // Use HardwareVideoDecoderFactory directly so createDecoder() returns AndroidVideoDecoder
    // (not wrapped inside VideoDecoderFallback), allowing direct MediaCodecWrapperFactory hooking.
    private val hardwareFactory = HardwareVideoDecoderFactory(eglContext)
    private val softwareFactory = SoftwareVideoDecoderFactory()

    override fun createDecoder(codecInfo: VideoCodecInfo): VideoDecoder? {
        val hw = hardwareFactory.createDecoder(codecInfo)
        if (hw != null) {
            val name = codecInfo.name.orEmpty()
            return if (name.equals("H264", ignoreCase = true) ||
                name.equals("H265", ignoreCase = true) ||
                name.equals("HEVC", ignoreCase = true)
            ) {
                LowLatencyVideoDecoder(hw)
            } else {
                hw
            }
        }
        return softwareFactory.createDecoder(codecInfo)
    }

    override fun getSupportedCodecs(): Array<VideoCodecInfo> {
        val list = LinkedHashMap<String, VideoCodecInfo>()
        for (c in hardwareFactory.supportedCodecs) list[c.name + c.params] = c
        for (c in softwareFactory.supportedCodecs) list.putIfAbsent(c.name + c.params, c)
        return list.values.toTypedArray()
    }
}

internal class LowLatencyVideoDecoder(
    private val delegate: VideoDecoder,
) : VideoDecoder {
    companion object {
        private const val TAG = "AmlogicLowLatency"
        private const val OPERATING_RATE = 0x7FFF

        @Volatile
        var lastCodecName: String = ""
            private set

        @Volatile
        var lowLatencyInjected: Boolean = false
            private set

        private fun applyLowLatencyFormat(format: MediaFormat, codecName: String) {
            lastCodecName = codecName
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

            val lower = codecName.lowercase(Locale.US)
            if (lower.contains("amlogic")) {
                putIntSafe(format, "vendor.amlogic.lowlatency.mode", 1)
                putIntSafe(format, "vendor.amlogic.tunnel.mode", 0)
            }
            lowLatencyInjected = true
            Log.i(TAG, "Injected low-latency MediaFormat flags into $codecName")
        }

        private fun putIntSafe(format: MediaFormat, key: String, value: Int) {
            try {
                format.setInteger(key, value)
            } catch (t: Throwable) {
                Log.w(TAG, "Skipping MediaFormat key $key: ${t.message}")
            }
        }
    }

    private var patched = false

    override fun createNative(nativePeerConnectionFactory: Long): Long =
        delegate.createNative(nativePeerConnectionFactory)

    override fun initDecode(settings: VideoDecoder.Settings?, decodeCallback: VideoDecoder.Callback?): VideoCodecStatus {
        patchMediaCodecWrapperFactory()
        return delegate.initDecode(settings, decodeCallback)
    }

    override fun release(): VideoCodecStatus = delegate.release()

    override fun decode(frame: EncodedImage?, info: VideoDecoder.DecodeInfo?): VideoCodecStatus =
        delegate.decode(frame, info)

    override fun getImplementationName(): String = delegate.implementationName

    private fun patchMediaCodecWrapperFactory() {
        if (patched) return
        patched = true
        try {
            val field = findMediaCodecWrapperFactoryField(delegate.javaClass)
            if (field == null) {
                Log.w(TAG, "MediaCodecWrapperFactory field not found on ${delegate.javaClass.name}")
                return
            }
            field.isAccessible = true
            val originalFactory = field.get(delegate) ?: return
            val factoryInterface = field.type
            val proxyFactory = Proxy.newProxyInstance(
                factoryInterface.classLoader,
                arrayOf(factoryInterface),
                MediaCodecWrapperFactoryHandler(originalFactory),
            )
            field.set(delegate, proxyFactory)
            Log.i(TAG, "Installed low-latency MediaCodec wrapper on ${delegate.javaClass.name}")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to install low-latency MediaCodec wrapper (falling back safely)", t)
        }
    }

    private fun findMediaCodecWrapperFactoryField(clazz: Class<*>): Field? {
        var cur: Class<*>? = clazz
        while (cur != null) {
            for (f in cur.declaredFields) {
                if (f.type.name == "org.webrtc.MediaCodecWrapperFactory" ||
                    f.name.lowercase(Locale.US).contains("mediacodecwrapperfactory")
                ) {
                    return f
                }
            }
            cur = cur.superclass
        }
        return null
    }

    private class MediaCodecWrapperFactoryHandler(
        private val delegateFactory: Any,
    ) : InvocationHandler {
        override fun invoke(proxy: Any?, method: Method, args: Array<out Any?>?): Any? {
            val result = invokeDelegate(delegateFactory, method, args)
            if (method.name != "createByCodecName" || result == null) return result

            val codecName = (args?.firstOrNull() as? String).orEmpty()
            val wrapperIface = findInterface(result.javaClass, "org.webrtc.MediaCodecWrapper") ?: return result
            return Proxy.newProxyInstance(
                wrapperIface.classLoader,
                arrayOf(wrapperIface),
                MediaCodecWrapperHandler(result, codecName),
            )
        }

        private fun findInterface(clazz: Class<*>, targetName: String): Class<*>? {
            var cur: Class<*>? = clazz
            while (cur != null) {
                for (iface in cur.interfaces) {
                    if (iface.name == targetName) return iface
                }
                cur = cur.superclass
            }
            return null
        }
    }

    private class MediaCodecWrapperHandler(
        private val delegateCodec: Any,
        private val codecName: String,
    ) : InvocationHandler {
        override fun invoke(proxy: Any?, method: Method, args: Array<out Any?>?): Any? {
            if (method.name == "configure" && args != null && args.isNotEmpty() && args[0] is MediaFormat) {
                applyLowLatencyFormat(args[0] as MediaFormat, codecName)
            }
            return invokeDelegate(delegateCodec, method, args)
        }
    }
}

private fun invokeDelegate(target: Any, method: Method, args: Array<out Any?>?): Any? {
    return try {
        method.isAccessible = true
        if (args == null) method.invoke(target) else method.invoke(target, *args)
    } catch (e: InvocationTargetException) {
        throw e.cause ?: e
    }
}
