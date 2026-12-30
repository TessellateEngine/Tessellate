package com.nitrous.tessellate.input

import android.content.Context
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.view.InputDevice

/**
 * Android [InputCapabilities] backend (TDD-034.5 §3.2 & TDD-034.5.1 §4).
 *
 * Uses `InputManager.getInputDeviceIds()` + `InputDevice.SOURCE_KEYBOARD` / `SOURCE_MOUSE` /
 * `SOURCE_GAMEPAD`. Touch is always reported present on mobile. Registers an
 * [InputManager.InputDeviceListener] for event-driven hotplug refreshes.
 */
class AndroidInputCapabilities(
    context: Context,
    private val touchAlwaysPresent: Boolean = true
) : InputCapabilities {

    private val inputManager: InputManager? =
        context.applicationContext.getSystemService(Context.INPUT_SERVICE) as? InputManager

    @Volatile
    private var changeListener: ((InputDevicePresence) -> Unit)? = null

    private var registered = false

    private val deviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) {
            changeListener?.invoke(queryPresence())
        }

        override fun onInputDeviceRemoved(deviceId: Int) {
            changeListener?.invoke(queryPresence())
        }

        override fun onInputDeviceChanged(deviceId: Int) {
            changeListener?.invoke(queryPresence())
        }
    }

    override val supportsEventRefresh: Boolean
        get() = inputManager != null

    override fun queryPresence(): InputDevicePresence {
        val mgr = inputManager ?: return InputDevicePresence(touchPresent = touchAlwaysPresent)
        var hasKeyboard = false
        var hasMouse = false
        var hasGamepad = false

        for (deviceId in mgr.inputDeviceIds) {
            val device = mgr.getInputDevice(deviceId) ?: continue
            if (device.isVirtual) continue
            val sources = device.sources
            if ((sources and InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD &&
                device.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
            ) {
                hasKeyboard = true
            }
            if ((sources and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE) {
                hasMouse = true
            }
            if ((sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
            ) {
                hasGamepad = true
            }
            if (hasKeyboard && hasMouse && hasGamepad) break
        }

        return InputDevicePresence(
            keyboardPresent = hasKeyboard,
            mousePresent = hasMouse,
            touchPresent = touchAlwaysPresent,
            controllerPresent = hasGamepad
        )
    }

    override fun setDeviceChangeListener(listener: ((InputDevicePresence) -> Unit)?) {
        changeListener = listener
        val mgr = inputManager ?: return
        if (listener != null && !registered) {
            val handler = Looper.getMainLooper()?.let { Handler(it) }
            mgr.registerInputDeviceListener(deviceListener, handler)
            registered = true
        } else if (listener == null && registered) {
            mgr.unregisterInputDeviceListener(deviceListener)
            registered = false
        }
    }

    override fun release() {
        setDeviceChangeListener(null)
    }
}
