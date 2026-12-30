package com.nitrous.tessellate.input

/**
 * Snapshot of physical input device presence (booleans, never device counts — TDD-034.5 §3).
 */
data class InputDevicePresence(
    val keyboardPresent: Boolean = false,
    val mousePresent: Boolean = false,
    val touchPresent: Boolean = false,
    val controllerPresent: Boolean = false
) {
    fun isPresent(kind: com.nitrous.tessellate.settings.InputDeviceKind): Boolean = when (kind) {
        com.nitrous.tessellate.settings.InputDeviceKind.TOUCH -> touchPresent
        com.nitrous.tessellate.settings.InputDeviceKind.KEYBOARD -> keyboardPresent
        com.nitrous.tessellate.settings.InputDeviceKind.MOUSE -> mousePresent
        com.nitrous.tessellate.settings.InputDeviceKind.CONTROLLER -> controllerPresent
    }

    companion object {
        val NONE = InputDevicePresence()
    }
}

/**
 * Platform-agnostic input device presence query (TDD-034.5 §3.1 & TDD-034.5.1 §4).
 */
interface InputCapabilities {
    /** Queries live presence of input devices (not connection counts). */
    fun queryPresence(): InputDevicePresence

    val supportsEventRefresh: Boolean
        get() = false

    fun setDeviceChangeListener(listener: ((InputDevicePresence) -> Unit)?) {
        // Optional for platforms that expose hotplug device events.
    }

    fun release() {
        setDeviceChangeListener(null)
    }
}

/**
 * Dedicated server backend: reports no input hardware present.
 */
object ServerInputCapabilities : InputCapabilities {
    override fun queryPresence(): InputDevicePresence = InputDevicePresence.NONE
}

/**
 * Configurable test stub for [InputCapabilities].
 */
class StubInputCapabilities(
    initialPresence: InputDevicePresence = InputDevicePresence.NONE,
    override val supportsEventRefresh: Boolean = true
) : InputCapabilities {
    @Volatile
    private var presence: InputDevicePresence = initialPresence

    @Volatile
    private var listener: ((InputDevicePresence) -> Unit)? = null

    @Volatile
    var queryCount: Int = 0
        private set

    override fun queryPresence(): InputDevicePresence {
        queryCount++
        return presence
    }

    fun updatePresence(newPresence: InputDevicePresence, fireEvent: Boolean = true) {
        presence = newPresence
        if (fireEvent && supportsEventRefresh) {
            listener?.invoke(newPresence)
        }
    }

    override fun setDeviceChangeListener(listener: ((InputDevicePresence) -> Unit)?) {
        this.listener = listener
    }
}
