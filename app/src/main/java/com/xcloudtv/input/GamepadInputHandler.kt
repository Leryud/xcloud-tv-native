package com.xcloudtv.input

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Translates Android KeyEvent & MotionEvent from the UHID Xbox controller into an atomic GamepadFrame.
 * Also detects the View + Menu (Select + Start) chord to open the native in-stream menu.
 */
class GamepadInputHandler(
    private val stickDeadzone: Float = 0.06f,
    private val onMenuChord: () -> Unit,
) {
    private val stateRef = AtomicReference(GamepadFrame())
    @Volatile
    private var chordTriggered = false
    @Volatile
    private var onStateChanged: ((GamepadFrame, Boolean) -> Unit)? = null

    fun setStateChangeListener(listener: ((frame: GamepadFrame, immediate: Boolean) -> Unit)?) {
        onStateChanged = listener
    }

    fun snapshot(): GamepadFrame = stateRef.get()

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

        val changed = updateState(mapper)
        val current = stateRef.get()
        if (changed) {
            onStateChanged?.invoke(current, true)
        }
        if (current.view && current.menu) {
            if (!chordTriggered) {
                chordTriggered = true
                onMenuChord()
            }
        } else {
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

        val changed = updateState { cur ->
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
            onStateChanged?.invoke(stateRef.get(), false)
        }
        return true
    }

    fun uptimeMs(): Double = SystemClock.elapsedRealtimeNanos() / 1_000_000.0

    private fun applyDeadzone(v: Float): Float = if (abs(v) < stickDeadzone) 0f else v

    private inline fun updateState(transform: (GamepadFrame) -> GamepadFrame): Boolean {
        while (true) {
            val prev = stateRef.get()
            val next = transform(prev)
            if (prev == next) return false
            if (stateRef.compareAndSet(prev, next)) return true
        }
    }
}
