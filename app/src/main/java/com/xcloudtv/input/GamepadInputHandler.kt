package com.xcloudtv.input

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Translates Android KeyEvent & MotionEvent from one or more UHID/Bluetooth/USB controllers
 * into per-player atomic GamepadFrame slots (0 = Player 1, 1 = Player 2, up to 4 players).
 *
 * - In 1P mode (localCoopEnabled = false): all connected gamepads control Player 1 (slot 0).
 * - In Local Co-op mode (localCoopEnabled = true): each distinct Android InputDevice.id
 *   automatically binds to its own player slot (0, 1, 2, 3), allowing a second controller
 *   (such as an iPhone via Ekipad Host + Mac UHID relay) to play as Player 2.
 */
class GamepadInputHandler(
    private val stickDeadzone: Float = 0.06f,
    localCoopEnabled: Boolean = false,
    private val onMenuChord: () -> Unit,
) {
    companion object {
        const val MAX_PLAYERS = 4
    }

    private val slotStates = Array(MAX_PLAYERS) { idx ->
        AtomicReference(GamepadFrame(gamepadIndex = idx))
    }
    private val deviceToSlot = ConcurrentHashMap<Int, Int>()
    private val slotLock = Any()

    @Volatile
    private var coopEnabled: Boolean = localCoopEnabled

    @Volatile
    private var chordTriggered = false

    @Volatile
    private var onStateChanged: ((slot: Int, frame: GamepadFrame, immediate: Boolean) -> Unit)? = null

    @Volatile
    private var onPlayerJoined: ((slot: Int) -> Unit)? = null

    fun setStateChangeListener(listener: ((slot: Int, frame: GamepadFrame, immediate: Boolean) -> Unit)?) {
        onStateChanged = listener
    }

    fun setPlayerJoinedListener(listener: ((slot: Int) -> Unit)?) {
        onPlayerJoined = listener
    }

    fun isLocalCoopEnabled(): Boolean = coopEnabled

    fun setLocalCoopEnabled(enabled: Boolean) {
        synchronized(slotLock) {
            coopEnabled = enabled
            deviceToSlot.clear()
            for (i in 0 until MAX_PLAYERS) {
                slotStates[i].set(GamepadFrame(gamepadIndex = i))
            }
        }
    }

    fun connectedSlotCount(): Int = if (!coopEnabled) 1 else maxOf(2, deviceToSlot.size.coerceAtMost(MAX_PLAYERS))

    fun snapshot(slot: Int = 0): GamepadFrame = slotStates[slot.coerceIn(0, MAX_PLAYERS - 1)].get()

    fun snapshots(count: Int): List<GamepadFrame> {
        val n = count.coerceIn(1, MAX_PLAYERS)
        return List(n) { idx -> slotStates[idx].get() }
    }

    fun isGamepadSource(source: Int): Boolean {
        return (source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
    }

    fun onKeyEvent(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) return false

        val mapper: ((GamepadFrame) -> GamepadFrame) = when (event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> { cur -> cur.copy(a = down) }
            KeyEvent.KEYCODE_BUTTON_B -> { cur -> cur.copy(b = down) }
            KeyEvent.KEYCODE_BUTTON_X -> { cur -> cur.copy(x = down) }
            KeyEvent.KEYCODE_BUTTON_Y -> { cur -> cur.copy(y = down) }
            KeyEvent.KEYCODE_BUTTON_L1 -> { cur -> cur.copy(leftShoulder = down) }
            KeyEvent.KEYCODE_BUTTON_R1 -> { cur -> cur.copy(rightShoulder = down) }
            KeyEvent.KEYCODE_BUTTON_THUMBL -> { cur -> cur.copy(leftThumb = down) }
            KeyEvent.KEYCODE_BUTTON_THUMBR -> { cur -> cur.copy(rightThumb = down) }
            KeyEvent.KEYCODE_BUTTON_START -> { cur -> cur.copy(menu = down) }
            KeyEvent.KEYCODE_BUTTON_SELECT -> { cur -> cur.copy(view = down) }
            KeyEvent.KEYCODE_BUTTON_MODE -> { cur -> cur.copy(nexus = down) }
            KeyEvent.KEYCODE_DPAD_UP -> { cur -> cur.copy(dpadUp = down) }
            KeyEvent.KEYCODE_DPAD_DOWN -> { cur -> cur.copy(dpadDown = down) }
            KeyEvent.KEYCODE_DPAD_LEFT -> { cur -> cur.copy(dpadLeft = down) }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { cur -> cur.copy(dpadRight = down) }
            KeyEvent.KEYCODE_BUTTON_L2 -> { cur -> cur.copy(leftTrigger = if (down) 1f else 0f) }
            KeyEvent.KEYCODE_BUTTON_R2 -> { cur -> cur.copy(rightTrigger = if (down) 1f else 0f) }
            else -> return false
        }

        val slot = resolveSlot(event.deviceId)
        val changed = updateState(slot, mapper)
        val current = slotStates[slot].get()
        if (changed) {
            onStateChanged?.invoke(slot, current, true)
        }
        if (current.view && current.menu) {
            if (!chordTriggered) {
                chordTriggered = true
                onMenuChord()
            }
        } else if (slotStates.none { it.get().let { f -> f.view && f.menu } }) {
            chordTriggered = false
        }
        // Always consume recognized gamepad keycodes (including Android key repeats)
        // so held buttons never leak to Android TV's window/focus dispatcher.
        return true
    }

    fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action != MotionEvent.ACTION_MOVE) return false
        val isJoystick = (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        val isGamepad = (event.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
        if (!isJoystick && !isGamepad) {
            return false
        }
        // Ignore TV remotes that declare SOURCE_JOYSTICK alongside Consumer Control without gamepad keys
        val dev = event.device
        if (dev != null && !isGamepad && (dev.sources and InputDevice.SOURCE_GAMEPAD) != InputDevice.SOURCE_GAMEPAD) {
            return false
        }

        val lx = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_X))
        val ly = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Y))
        val rx = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Z))
        val ry = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_RZ))

        val lt = maxOf(
            event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_BRAKE),
        ).coerceIn(0f, 1f)
        val rt = maxOf(
            event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_GAS),
        ).coerceIn(0f, 1f)

        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)

        val slot = resolveSlot(event.deviceId)
        val changed = updateState(slot) { cur ->
            cur.copy(
                leftThumbX = lx,
                leftThumbY = ly,
                rightThumbX = rx,
                rightThumbY = ry,
                leftTrigger = lt,
                rightTrigger = rt,
                dpadLeft = hatX < -0.5f,
                dpadRight = hatX > 0.5f,
                dpadUp = hatY < -0.5f,
                dpadDown = hatY > 0.5f,
            )
        }
        if (changed) {
            onStateChanged?.invoke(slot, slotStates[slot].get(), false)
        }
        return true
    }

    fun uptimeMs(): Double = SystemClock.elapsedRealtimeNanos() / 1_000_000.0

    private fun resolveSlot(deviceId: Int): Int {
        if (!coopEnabled) return 0
        deviceToSlot[deviceId]?.let { return it }
        synchronized(slotLock) {
            deviceToSlot[deviceId]?.let { return it }
            val nextSlot = (0 until MAX_PLAYERS).firstOrNull { it !in deviceToSlot.values } ?: 0
            deviceToSlot[deviceId] = nextSlot
            if (nextSlot > 0) {
                onPlayerJoined?.invoke(nextSlot)
            }
            return nextSlot
        }
    }

    private fun applyDeadzone(v: Float): Float = if (abs(v) < stickDeadzone) 0f else v

    private inline fun updateState(slot: Int, transform: (GamepadFrame) -> GamepadFrame): Boolean {
        val ref = slotStates[slot]
        while (true) {
            val prev = ref.get()
            val next = transform(prev).copy(gamepadIndex = slot)
            if (prev == next) return false
            if (ref.compareAndSet(prev, next)) return true
        }
    }
}
