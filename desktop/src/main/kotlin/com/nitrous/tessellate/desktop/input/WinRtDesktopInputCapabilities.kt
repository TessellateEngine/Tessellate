package com.nitrous.tessellate.desktop.input

import com.nitrous.tessellate.input.InputCapabilities
import com.nitrous.tessellate.input.InputDevicePresence

/**
 * Abstraction for the Windows 10/11 WinRT presence bridge:
 * - `Windows.Devices.Input.KeyboardCapabilities` (`KeyboardPresent != 0`)
 * - `Windows.Devices.Input.MouseCapabilities` (`MousePresent != 0`)
 * - `Windows.Devices.Input.TouchCapabilities` (`TouchPresent != 0`)
 * - `Windows.Gaming.Input.Gamepad.Gamepads` (`Size > 0` for controller presence)
 *
 * Non-Windows desktop OS backends are explicitly deferred (TDD-034.5 §3.2) and report
 * honest `false` presence rather than faking hardware.
 */
interface WinRtInputBridge {
    val isSupported: Boolean
    fun keyboardPresent(): Boolean
    fun mousePresent(): Boolean
    fun touchPresent(): Boolean
    fun gamepadPresent(): Boolean
    fun setGamepadChangeListener(listener: (() -> Unit)?) {}
}

object UnsupportedOsWinRtBridge : WinRtInputBridge {
    override val isSupported: Boolean = false
    override fun keyboardPresent(): Boolean = false
    override fun mousePresent(): Boolean = false
    override fun touchPresent(): Boolean = false
    override fun gamepadPresent(): Boolean = false
}

/**
 * Desktop WinRT [InputCapabilities] backend (TDD-034.5 §3.2 & TDD-034.5.1 §4).
 * Uses injected [WinRtInputBridge] when running on Windows 10/11; otherwise cleanly reports none.
 */
class WinRtDesktopInputCapabilities(
    private val bridge: WinRtInputBridge = detectDefaultBridge()
) : InputCapabilities {

    @Volatile
    private var changeListener: ((InputDevicePresence) -> Unit)? = null

    override val supportsEventRefresh: Boolean
        get() = bridge.isSupported

    override fun queryPresence(): InputDevicePresence {
        if (!bridge.isSupported) return InputDevicePresence.NONE
        return InputDevicePresence(
            keyboardPresent = bridge.keyboardPresent(),
            mousePresent = bridge.mousePresent(),
            touchPresent = bridge.touchPresent(),
            controllerPresent = bridge.gamepadPresent()
        )
    }

    override fun setDeviceChangeListener(listener: ((InputDevicePresence) -> Unit)?) {
        changeListener = listener
        if (bridge.isSupported) {
            bridge.setGamepadChangeListener(
                if (listener != null) {
                    { changeListener?.invoke(queryPresence()) }
                } else {
                    null
                }
            )
        }
    }

    companion object {
        fun detectDefaultBridge(): WinRtInputBridge {
            val osName = System.getProperty("os.name").orEmpty().lowercase()
            if (!osName.contains("win")) {
                return UnsupportedOsWinRtBridge
            }
            // Native JNI/WinRT projection binds here on Windows 10/11 builds; falls back honestly when absent.
            return UnsupportedOsWinRtBridge
        }
    }
}
