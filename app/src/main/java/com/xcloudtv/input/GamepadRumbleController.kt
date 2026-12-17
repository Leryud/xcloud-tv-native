package com.xcloudtv.input

import android.os.Build
import android.os.CombinedVibration
import android.os.VibrationEffect
import android.util.Log
import android.view.InputDevice
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors

/**
 * Drives gamepad rumble from xCloud VibrationFrame packets:
 * 1. Native Android 12+ InputDevice.getVibratorManager() for Bluetooth/USB controllers directly on Android TV.
 * 2. Optional localhost TCP bridge (127.0.0.1:27190 via `adb reverse`) for controllers relayed through
 *    `scrcpy --gamepad=uhid` (which currently lacks UHID force-feedback forwarding).
 */
class GamepadRumbleController {
    companion object {
        private const val TAG = "XCloudRumble"
        private const val BRIDGE_PORT = 27190
    }

    private val executor = Executors.newSingleThreadExecutor()
    private var bridgeSocket: Socket? = null
    private var bridgeOut: OutputStream? = null
    private var lastConnectAttemptMs = 0L

    fun handleVibration(frame: VibrationFrame) {
        executor.execute {
            val handledNatively = tryNativeAndroidRumble(frame)
            if (!handledNatively) {
                tryBridgeRumble(frame)
            }
        }
    }

    fun close() {
        executor.execute {
            closeBridgeQuietly()
            cancelNativeRumble()
        }
        executor.shutdown()
    }

    private fun tryNativeAndroidRumble(frame: VibrationFrame): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val deviceIds = InputDevice.getDeviceIds()
        for (id in deviceIds) {
            val dev = InputDevice.getDevice(id) ?: continue
            val isPad = (dev.sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (dev.sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
            if (!isPad) continue
            val vm = dev.vibratorManager
            val motorIds = vm.vibratorIds
            if (motorIds.isEmpty()) continue

            val duration = frame.durationMs.toLong().coerceIn(0L, 5000L)
            val leftAmp = ((frame.leftMotorPercent * 255) / 100).coerceIn(0, 255)
            val rightAmp = ((frame.rightMotorPercent * 255) / 100).coerceIn(0, 255)

            if (duration == 0L || (leftAmp == 0 && rightAmp == 0)) {
                vm.cancel()
                return true
            }

            val builder = CombinedVibration.startParallel()
            if (motorIds.size >= 2) {
                if (leftAmp > 0) builder.addVibrator(motorIds[0], VibrationEffect.createOneShot(duration, leftAmp))
                if (rightAmp > 0) builder.addVibrator(motorIds[1], VibrationEffect.createOneShot(duration, rightAmp))
            } else {
                val amp = maxOf(leftAmp, rightAmp)
                builder.addVibrator(motorIds[0], VibrationEffect.createOneShot(duration, amp))
            }
            vm.vibrate(builder.combine())
            return true
        }
        return false
    }

    private fun cancelNativeRumble() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        for (id in InputDevice.getDeviceIds()) {
            val dev = InputDevice.getDevice(id) ?: continue
            val vm = dev.vibratorManager
            if (vm.vibratorIds.isNotEmpty()) runCatching { vm.cancel() }
        }
    }

    private fun tryBridgeRumble(frame: VibrationFrame) {
        val out = ensureBridgeOutput() ?: return
        // 8-byte compact wire frame: [left%, right%, leftTrig%, rightTrig%, durationMs(u16 LE), delayMs(u16 LE)]
        val pkt = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .put(frame.leftMotorPercent.toByte())
            .put(frame.rightMotorPercent.toByte())
            .put(frame.leftTriggerMotorPercent.toByte())
            .put(frame.rightTriggerMotorPercent.toByte())
            .putShort(frame.durationMs.toShort())
            .putShort(frame.delayMs.toShort())
            .array()
        try {
            out.write(pkt)
            out.flush()
        } catch (t: Throwable) {
            Log.d(TAG, "Rumble bridge write failed: ${t.message}")
            closeBridgeQuietly()
        }
    }

    private fun ensureBridgeOutput(): OutputStream? {
        val existing = bridgeOut
        if (existing != null && bridgeSocket?.isConnected == true && bridgeSocket?.isClosed == false) {
            return existing
        }
        val now = System.currentTimeMillis()
        if (now - lastConnectAttemptMs < 3000L) return null
        lastConnectAttemptMs = now

        return try {
            val s = Socket()
            s.tcpNoDelay = true
            s.connect(InetSocketAddress("127.0.0.1", BRIDGE_PORT), 150)
            bridgeSocket = s
            bridgeOut = s.getOutputStream()
            Log.i(TAG, "Connected to localhost ADB-reverse rumble bridge on port $BRIDGE_PORT")
            bridgeOut
        } catch (_: Throwable) {
            closeBridgeQuietly()
            null
        }
    }

    private fun closeBridgeQuietly() {
        runCatching { bridgeOut?.close() }
        runCatching { bridgeSocket?.close() }
        bridgeOut = null
        bridgeSocket = null
    }
}
