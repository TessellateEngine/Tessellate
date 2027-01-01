package com.nitrous.tessellate.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.nitrous.tessellate.core.TessellateEngine
import com.nitrous.tessellate.settings.ColorPickerConfig
import com.nitrous.tessellate.settings.ColorPickerSubtype
import com.nitrous.tessellate.settings.InputDeviceKind
import com.nitrous.tessellate.settings.ui.ColorPickerMath
import com.nitrous.tessellate.settings.ui.GradientStop
import com.nitrous.tessellate.settings.ui.GradientVarianceState
import com.nitrous.tessellate.settings.ui.HsvColor
import com.nitrous.tessellate.settings.ui.RgbaColor
import com.nitrous.tessellate.settings.ui.SettingsTheme
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Pure Charcoal Android input dialogs for [SettingsInputRequest] (TDD-034.5 §2):
 * - Slider / Variance numeric keyboard entry
 * - Mod-only free text field entry
 * - Keybind capture (hardware KeyEvent + pasted keycode / controller aliases)
 * - Color picker (HSV triangle/square/circle, hex, swatches, gradient variance, optional alpha)
 */
object SettingsInputDialogs {

    fun show(
        context: Context,
        engine: TessellateEngine,
        request: SettingsInputRequest,
        theme: SettingsTheme,
        onDismissed: (() -> Unit)? = null
    ) {
        when (request) {
            is SettingsInputRequest.NumericValue -> showNumericDialog(context, engine, request, theme, onDismissed)
            is SettingsInputRequest.TextValue -> showTextDialog(context, engine, request, theme, onDismissed)
            is SettingsInputRequest.KeybindCapture -> showKeybindDialog(context, engine, request, theme, onDismissed)
            is SettingsInputRequest.ColorPicker -> showColorPickerDialog(context, engine, request, theme, onDismissed)
        }
    }

    private fun Int.dp(ctx: Context): Int = (this * ctx.resources.displayMetrics.density + 0.5f).toInt()

    private fun SettingsTheme.toArgb(c: com.nitrous.tessellate.settings.ui.ThemeColor): Int =
        Color.argb(
            (c.a.coerceIn(0f, 1f) * 255f).roundToInt(),
            (c.r.coerceIn(0f, 1f) * 255f).roundToInt(),
            (c.g.coerceIn(0f, 1f) * 255f).roundToInt(),
            (c.b.coerceIn(0f, 1f) * 255f).roundToInt()
        )

    private fun createCharcoalContainer(ctx: Context, theme: SettingsTheme): LinearLayout {
        val pad = 16.dp(ctx)
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                setColor(theme.toArgb(theme.popoverBackground))
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
                setStroke(1.dp(ctx), theme.toArgb(theme.border))
            }
        }
    }

    private fun createStyledLabel(
        ctx: Context,
        text: String,
        theme: SettingsTheme,
        secondary: Boolean = false,
        bold: Boolean = false,
        sizeSp: Float = 14f
    ): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(theme.toArgb(if (secondary) theme.textSecondary else theme.textPrimary))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun createStyledEditText(
        ctx: Context,
        initial: String,
        hintText: String,
        theme: SettingsTheme,
        inputTypeFlags: Int
    ): EditText = EditText(ctx).apply {
        setText(initial)
        hint = hintText
        setTextColor(theme.toArgb(theme.textPrimary))
        setHintTextColor(theme.toArgb(theme.textDisabled))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        isSingleLine = true
        inputType = inputTypeFlags
        minHeight = 48.dp(ctx)
        setPadding(12.dp(ctx), 10.dp(ctx), 12.dp(ctx), 10.dp(ctx))
        background = GradientDrawable().apply {
            setColor(theme.toArgb(theme.rowBackground))
            cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
            setStroke(1.dp(ctx), theme.toArgb(theme.border))
        }
        setSelection(text?.length ?: 0)
    }

    private fun buildCharcoalDialog(
        ctx: Context,
        title: String,
        contentView: View,
        theme: SettingsTheme,
        onDismissed: (() -> Unit)?
    ): AlertDialog {
        val outer = createCharcoalContainer(ctx, theme)
        val titleView = createStyledLabel(ctx, title, theme, bold = true, sizeSp = 17f).apply {
            setPadding(0, 0, 0, 10.dp(ctx))
        }
        outer.addView(titleView)
        val scroll = ScrollView(ctx).apply {
            isFillViewport = true
        }
        scroll.addView(contentView)
        outer.addView(
            scroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val dialog = AlertDialog.Builder(ctx)
            .setView(outer)
            .create()
        dialog.setOnDismissListener { onDismissed?.invoke() }
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(
                GradientDrawable().apply {
                    setColor(theme.toArgb(theme.popoverBackground))
                    cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
                    setStroke(1.dp(ctx), theme.toArgb(theme.border))
                }
            )
        }
        return dialog
    }

    private fun createButtonRow(
        ctx: Context,
        theme: SettingsTheme,
        actions: List<Triple<String, Boolean, () -> Unit>>
    ): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, 14.dp(ctx), 0, 0)
        }
        for ((idx, item) in actions.withIndex()) {
            val (label, isAccent, onClick) = item
            val btn = Button(ctx).apply {
                text = label
                contentDescription = label
                isAllCaps = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(theme.toArgb(theme.textPrimary))
                minHeight = 48.dp(ctx)
                minWidth = 72.dp(ctx)
                setPadding(14.dp(ctx), 8.dp(ctx), 14.dp(ctx), 8.dp(ctx))
                background = GradientDrawable().apply {
                    setColor(theme.toArgb(if (isAccent) theme.accent else theme.rowHoverBackground))
                    cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
                    setStroke(1.dp(ctx), theme.toArgb(if (isAccent) theme.accent else theme.border))
                }
                setOnClickListener { onClick() }
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                if (idx > 0) marginStart = 8.dp(ctx)
            }
            row.addView(btn, lp)
        }
        return row
    }

    private fun showNumericDialog(
        ctx: Context,
        engine: TessellateEngine,
        req: SettingsInputRequest.NumericValue,
        theme: SettingsTheme,
        onDismissed: (() -> Unit)?
    ) {
        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val rangeHint = "Allowed range: ${formatNumericBound(req.min, req.precision)} to ${formatNumericBound(req.max, req.precision)}"
        body.addView(createStyledLabel(ctx, rangeHint, theme, secondary = true, sizeSp = 13f))

        val input = createStyledEditText(
            ctx = ctx,
            initial = req.currentText,
            hintText = req.currentText,
            theme = theme,
            inputTypeFlags = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
        ).apply {
            tag = "settings_numeric_input"
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.topMargin = 10.dp(ctx)
            layoutParams = lp
        }
        body.addView(input)

        val errorLabel = createStyledLabel(ctx, "", theme, sizeSp = 12f).apply {
            setTextColor(theme.toArgb(theme.warning))
            visibility = View.GONE
            setPadding(0, 6.dp(ctx), 0, 0)
        }
        body.addView(errorLabel)

        lateinit var dialog: AlertDialog
        val btnRow = createButtonRow(
            ctx,
            theme,
            listOf(
                Triple("Cancel", false) { dialog.dismiss() },
                Triple("Apply", true) {
                    val committed = engine.uiRenderer.settingsScreen.applyNumericTextCommit(
                        req,
                        input.text?.toString().orEmpty()
                    )
                    if (committed) {
                        dialog.dismiss()
                    } else {
                        errorLabel.text = "Enter a valid number ($rangeHint)"
                        errorLabel.visibility = View.VISIBLE
                    }
                }
            )
        )
        body.addView(btnRow)

        dialog = buildCharcoalDialog(ctx, req.label, body, theme, onDismissed)
        dialog.show()
    }

    private fun showTextDialog(
        ctx: Context,
        engine: TessellateEngine,
        req: SettingsInputRequest.TextValue,
        theme: SettingsTheme,
        onDismissed: (() -> Unit)?
    ) {
        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val def = engine.settingsRegistry.getSetting(req.settingId)
        val notice = def?.modInputNotice ?: "Mod input field (enter text value)"
        body.addView(createStyledLabel(ctx, notice, theme, secondary = true, sizeSp = 13f))

        val input = createStyledEditText(
            ctx = ctx,
            initial = req.currentText,
            hintText = "Enter value",
            theme = theme,
            inputTypeFlags = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        ).apply {
            tag = "settings_text_input"
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.topMargin = 10.dp(ctx)
            layoutParams = lp
        }
        body.addView(input)

        lateinit var dialog: AlertDialog
        val btnRow = createButtonRow(
            ctx,
            theme,
            listOf(
                Triple("Cancel", false) { dialog.dismiss() },
                Triple("Save", true) {
                    engine.settingsRegistry.setValue(req.settingId, input.text?.toString().orEmpty(), persist = true)
                    engine.uiRenderer.settingsScreen.refreshDynamicState()
                    dialog.dismiss()
                }
            )
        )
        body.addView(btnRow)

        dialog = buildCharcoalDialog(ctx, req.label, body, theme, onDismissed)
        dialog.show()
    }

    private fun showKeybindDialog(
        ctx: Context,
        engine: TessellateEngine,
        req: SettingsInputRequest.KeybindCapture,
        theme: SettingsTheme,
        onDismissed: (() -> Unit)?
    ) {
        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        if (!req.hardwarePresent) {
            val devName = req.deviceKind?.displayName ?: "input hardware"
            body.addView(
                createStyledLabel(
                    ctx,
                    "No $devName detected — type or paste an identifier/keycode.",
                    theme,
                    sizeSp = 13f
                ).apply {
                    setTextColor(theme.toArgb(theme.warning))
                    setPadding(0, 0, 0, 8.dp(ctx))
                }
            )
        }

        val hintCopy = when (req.deviceKind) {
            InputDeviceKind.CONTROLLER -> "Type/paste L2, L1, R1, R2, A, B, X, Y, ←↑↓→, or keycode (or press button)."
            InputDeviceKind.MOUSE -> "Type/paste LEFT, RIGHT, MIDDLE (or MOUSE_LEFT / etc.)."
            else -> "Type a key (e.g. w), paste a keycode number (e.g. 59 for Left Shift), or press a hardware key."
        }
        body.addView(createStyledLabel(ctx, hintCopy, theme, secondary = true, sizeSp = 13f))

        val input = createStyledEditText(
            ctx = ctx,
            initial = req.currentBinding,
            hintText = "e.g. w, 59, L2, ←",
            theme = theme,
            inputTypeFlags = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        ).apply {
            tag = "settings_keybind_input"
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.topMargin = 10.dp(ctx)
            layoutParams = lp
        }
        body.addView(input)

        val errorLabel = createStyledLabel(ctx, "", theme, sizeSp = 12f).apply {
            setTextColor(theme.toArgb(theme.warning))
            visibility = View.GONE
            setPadding(0, 6.dp(ctx), 0, 0)
        }
        body.addView(errorLabel)

        lateinit var dialog: AlertDialog
        val btnRow = createButtonRow(
            ctx,
            theme,
            listOf(
                Triple("Unbind", false) {
                    engine.uiRenderer.settingsScreen.applyKeybindTextCommit(req.settingId, "", req.deviceKind)
                    dialog.dismiss()
                },
                Triple("Cancel", false) { dialog.dismiss() },
                Triple("Bind", true) {
                    val ok = engine.uiRenderer.settingsScreen.applyKeybindTextCommit(
                        req.settingId,
                        input.text?.toString(),
                        req.deviceKind
                    )
                    if (ok) {
                        dialog.dismiss()
                    } else {
                        errorLabel.text = "Unrecognized binding or duplicate conflict."
                        errorLabel.visibility = View.VISIBLE
                    }
                }
            )
        )
        body.addView(btnRow)

        dialog = buildCharcoalDialog(ctx, "Bind: ${req.label}", body, theme, onDismissed)
        // Allow physical hardware keypress / controller button press (including modifiers, F-keys, D-pad, gamepad) to populate cleanly
        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN ||
                keyCode == KeyEvent.KEYCODE_BACK ||
                keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
                keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
            ) {
                return@setOnKeyListener false
            }
            val isGamepad = KeyEvent.isGamepadButton(keyCode)
            val isDpad = keyCode == KeyEvent.KEYCODE_DPAD_UP ||
                keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                keyCode == KeyEvent.KEYCODE_DPAD_CENTER
            val isModifierOrFn = keyCode == KeyEvent.KEYCODE_SHIFT_LEFT ||
                keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT ||
                keyCode == KeyEvent.KEYCODE_CTRL_LEFT ||
                keyCode == KeyEvent.KEYCODE_CTRL_RIGHT ||
                keyCode == KeyEvent.KEYCODE_ALT_LEFT ||
                keyCode == KeyEvent.KEYCODE_ALT_RIGHT ||
                keyCode == KeyEvent.KEYCODE_META_LEFT ||
                keyCode == KeyEvent.KEYCODE_META_RIGHT ||
                keyCode == KeyEvent.KEYCODE_TAB ||
                keyCode == KeyEvent.KEYCODE_ESCAPE ||
                keyCode in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12
            val isEditingKey = keyCode == KeyEvent.KEYCODE_DEL ||
                keyCode == KeyEvent.KEYCODE_FORWARD_DEL ||
                keyCode == KeyEvent.KEYCODE_ENTER ||
                keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            val isNonVirtualDevice = event.deviceId >= 0 && event.device?.isVirtual != true
            val shouldCapture = when {
                isGamepad || isDpad || isModifierOrFn -> true
                !input.isFocused -> true
                req.deviceKind == InputDeviceKind.CONTROLLER && isNonVirtualDevice && !isEditingKey -> true
                else -> false
            }
            if (shouldCapture) {
                val isControllerBinding = req.deviceKind == InputDeviceKind.CONTROLLER
                val capturedText = when (keyCode) {
                    KeyEvent.KEYCODE_BUTTON_L2 -> "PAD_L2"
                    KeyEvent.KEYCODE_BUTTON_R2 -> "PAD_R2"
                    KeyEvent.KEYCODE_BUTTON_L1 -> "PAD_L1"
                    KeyEvent.KEYCODE_BUTTON_R1 -> "PAD_R1"
                    KeyEvent.KEYCODE_BUTTON_A -> "PAD_A"
                    KeyEvent.KEYCODE_BUTTON_B -> "PAD_B"
                    KeyEvent.KEYCODE_BUTTON_X -> "PAD_X"
                    KeyEvent.KEYCODE_BUTTON_Y -> "PAD_Y"
                    KeyEvent.KEYCODE_DPAD_UP -> if (isControllerBinding) "PAD_DPAD_UP" else "KEY_UP"
                    KeyEvent.KEYCODE_DPAD_DOWN -> if (isControllerBinding) "PAD_DPAD_DOWN" else "KEY_DOWN"
                    KeyEvent.KEYCODE_DPAD_LEFT -> if (isControllerBinding) "PAD_DPAD_LEFT" else "KEY_LEFT"
                    KeyEvent.KEYCODE_DPAD_RIGHT -> if (isControllerBinding) "PAD_DPAD_RIGHT" else "KEY_RIGHT"
                    else -> keyCode.toString()
                }
                input.setText(capturedText)
                input.setSelection(input.text?.length ?: 0)
                true
            } else {
                false
            }
        }
        val triggerMotionListener = View.OnGenericMotionListener { _, event ->
            val src = event.source
            val isControllerSource = (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
                (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
            if (!isControllerSource) return@OnGenericMotionListener false
            val lTrigger = maxOf(
                event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
                event.getAxisValue(MotionEvent.AXIS_GAS)
            )
            val rTrigger = maxOf(
                event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
                event.getAxisValue(MotionEvent.AXIS_BRAKE)
            )
            when {
                lTrigger >= 0.5f -> {
                    input.setText("PAD_L2")
                    input.setSelection(input.text?.length ?: 0)
                    true
                }
                rTrigger >= 0.5f -> {
                    input.setText("PAD_R2")
                    input.setSelection(input.text?.length ?: 0)
                    true
                }
                else -> false
            }
        }
        input.setOnGenericMotionListener(triggerMotionListener)
        dialog.show()
        dialog.window?.decorView?.setOnGenericMotionListener(triggerMotionListener)
    }

    private fun showColorPickerDialog(
        ctx: Context,
        engine: TessellateEngine,
        req: SettingsInputRequest.ColorPicker,
        theme: SettingsTheme,
        onDismissed: (() -> Unit)?
    ) {
        val hasAlpha = req.config.hasAlpha
        val subtype = req.config.subtype

        if (subtype == ColorPickerSubtype.GRADIENT_VARIANCE) {
            showGradientVarianceDialog(ctx, engine, req, theme, onDismissed)
            return
        }

        val initialRgb = RgbaColor.fromHex(req.currentValue, hasAlpha = true) ?: RgbaColor(1f, 1f, 1f, 1f)
        var currentHsv = ColorPickerMath.rgbToHsv(initialRgb)
        var isSyncingText = false

        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        val previewSwatch = View(ctx).apply {
            background = GradientDrawable().apply {
                setColor(ColorPickerMath.hsvToRgb(currentHsv).toArgbInt())
                cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
                setStroke(1.dp(ctx), theme.toArgb(theme.border))
            }
        }
        val hexInput = createStyledEditText(
            ctx = ctx,
            initial = ColorPickerMath.hsvToRgb(currentHsv).toHexString(hasAlpha),
            hintText = if (hasAlpha) "#AARRGGBB" else "#RRGGBB",
            theme = theme,
            inputTypeFlags = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        ).apply {
            tag = "settings_color_hex_input"
        }

        val previewRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 10.dp(ctx))
        }
        previewRow.addView(
            previewSwatch,
            LinearLayout.LayoutParams(48.dp(ctx), 48.dp(ctx)).apply { marginEnd = 10.dp(ctx) }
        )
        previewRow.addView(
            hexInput,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        body.addView(previewRow)

        var shapeView: HsvShapeView? = null
        var hueBar: SeekBar? = null
        var satBar: SeekBar? = null
        var valBar: SeekBar? = null
        var alphaBar: SeekBar? = null

        fun refreshAllControls(updateHexField: Boolean) {
            val rgb = ColorPickerMath.hsvToRgb(currentHsv)
            (previewSwatch.background as? GradientDrawable)?.setColor(rgb.toArgbInt())
            shapeView?.setHsv(currentHsv)
            hueBar?.progress = currentHsv.h.roundToInt().coerceIn(0, 360)
            satBar?.progress = (currentHsv.s * 100f).roundToInt().coerceIn(0, 100)
            valBar?.progress = (currentHsv.v * 100f).roundToInt().coerceIn(0, 100)
            alphaBar?.progress = (currentHsv.a * 100f).roundToInt().coerceIn(0, 100)
            if (updateHexField) {
                isSyncingText = true
                hexInput.setText(rgb.toHexString(hasAlpha))
                hexInput.setSelection(hexInput.text?.length ?: 0)
                isSyncingText = false
            }
        }

        hexInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (isSyncingText) return
                val parsed = RgbaColor.fromHex(s?.toString(), hasAlpha = hasAlpha) ?: return
                currentHsv = ColorPickerMath.rgbToHsv(parsed)
                refreshAllControls(updateHexField = false)
            }
        })

        // Floating shape area for HSV triangle / square / circle
        if (subtype == ColorPickerSubtype.HSV_TRIANGLE ||
            subtype == ColorPickerSubtype.HSV_SQUARE ||
            subtype == ColorPickerSubtype.HSV_CIRCLE
        ) {
            shapeView = HsvShapeView(ctx, subtype, currentHsv) { newHsv ->
                currentHsv = newHsv.copy(a = currentHsv.a)
                refreshAllControls(updateHexField = true)
            }.apply {
                val size = 180.dp(ctx)
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = 10.dp(ctx)
                }
            }
            body.addView(shapeView)
        }

        if (subtype == ColorPickerSubtype.SWATCHES) {
            val swatches = req.config.swatches.ifEmpty { ColorPickerConfig.DEFAULT_SWATCHES }
            val grid = GridLayout(ctx).apply {
                columnCount = 4
                setPadding(0, 4.dp(ctx), 0, 8.dp(ctx))
            }
            for (argb in swatches) {
                val cell = View(ctx).apply {
                    contentDescription = "Swatch #${Integer.toHexString(argb)}"
                    background = GradientDrawable().apply {
                        setColor(argb)
                        cornerRadius = 0f // Zero rounded corners (TDD-036 §7)
                        setStroke(1.dp(ctx), theme.toArgb(theme.border))
                    }
                    setOnClickListener {
                        val rgba = RgbaColor.fromArgbInt(argb)
                        currentHsv = ColorPickerMath.rgbToHsv(rgba.copy(a = if (hasAlpha) currentHsv.a else 1f))
                        refreshAllControls(updateHexField = true)
                    }
                }
                val lp = GridLayout.LayoutParams().apply {
                    width = 48.dp(ctx)
                    height = 48.dp(ctx)
                    setMargins(4.dp(ctx), 4.dp(ctx), 4.dp(ctx), 4.dp(ctx))
                }
                grid.addView(cell, lp)
            }
            body.addView(grid)
        }

        fun addSlider(label: String, maxVal: Int, initialProgress: Int, onChange: (Int) -> Unit): SeekBar {
            body.addView(createStyledLabel(ctx, label, theme, secondary = true, sizeSp = 12f))
            val sb = SeekBar(ctx).apply {
                max = maxVal
                progress = initialProgress.coerceIn(0, maxVal)
                minHeight = 48.dp(ctx)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (fromUser) onChange(progress)
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                    override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
                })
            }
            body.addView(sb)
            return sb
        }

        if (subtype == ColorPickerSubtype.HSV_TRIANGLE ||
            subtype == ColorPickerSubtype.HSV_SQUARE ||
            subtype == ColorPickerSubtype.HSV_CIRCLE
        ) {
            hueBar = addSlider("Hue", 360, currentHsv.h.roundToInt()) { p ->
                currentHsv = currentHsv.copy(h = p.toFloat()).normalized()
                refreshAllControls(updateHexField = true)
            }
            satBar = addSlider("Saturation", 100, (currentHsv.s * 100f).roundToInt()) { p ->
                currentHsv = currentHsv.copy(s = p / 100f).normalized()
                refreshAllControls(updateHexField = true)
            }
            valBar = addSlider("Value", 100, (currentHsv.v * 100f).roundToInt()) { p ->
                currentHsv = currentHsv.copy(v = p / 100f).normalized()
                refreshAllControls(updateHexField = true)
            }
        }

        if (hasAlpha) {
            alphaBar = addSlider("Alpha", 100, (currentHsv.a * 100f).roundToInt()) { p ->
                currentHsv = currentHsv.copy(a = p / 100f).normalized()
                refreshAllControls(updateHexField = true)
            }
        }

        lateinit var dialog: AlertDialog
        val btnRow = createButtonRow(
            ctx,
            theme,
            listOf(
                Triple("Cancel", false) { dialog.dismiss() },
                Triple("Apply", true) {
                    val outHex = ColorPickerMath.hsvToRgb(currentHsv).toHexString(hasAlpha)
                    engine.settingsRegistry.setValue(req.settingId, outHex, persist = true)
                    engine.uiRenderer.settingsScreen.refreshDynamicState()
                    dialog.dismiss()
                }
            )
        )
        body.addView(btnRow)

        dialog = buildCharcoalDialog(ctx, req.label, body, theme, onDismissed)
        dialog.show()
    }

    private fun showGradientVarianceDialog(
        ctx: Context,
        engine: TessellateEngine,
        req: SettingsInputRequest.ColorPicker,
        theme: SettingsTheme,
        onDismissed: (() -> Unit)?
    ) {
        val hasAlpha = req.config.hasAlpha
        var gradState = parseGradientState(req.currentValue)

        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        body.addView(createStyledLabel(ctx, "Gradient Variance (sRGB linear blend)", theme, secondary = true, sizeSp = 12f))

        val barView = object : View(ctx) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val w = width.toFloat().coerceAtLeast(1f)
                val h = height.toFloat().coerceAtLeast(1f)
                val steps = 36
                val stepW = w / steps
                for (i in 0 until steps) {
                    val t = (i + 0.5f) / steps
                    paint.color = gradState.sampleSrgb(t).toArgbInt()
                    canvas.drawRect(i * stepW, 0f, (i + 1) * stepW + 1f, h, paint)
                }
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2f
                paint.color = Color.WHITE
                val x0 = gradState.minStop.position * w
                val x1 = gradState.maxStop.position * w
                canvas.drawLine(x0, 0f, x0, h, paint)
                canvas.drawLine(x1, 0f, x1, h, paint)
                paint.style = Paint.Style.FILL
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 40.dp(ctx)).apply {
                topMargin = 8.dp(ctx)
                bottomMargin = 10.dp(ctx)
            }
        }
        body.addView(barView)

        val minHex = createStyledEditText(
            ctx,
            gradState.minStop.color.toHexString(hasAlpha),
            "#RRGGBB",
            theme,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        )
        val maxHex = createStyledEditText(
            ctx,
            gradState.maxStop.color.toHexString(hasAlpha),
            "#RRGGBB",
            theme,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        )
        body.addView(createStyledLabel(ctx, "Start Stop Hex", theme, secondary = true, sizeSp = 12f))
        body.addView(minHex)
        body.addView(createStyledLabel(ctx, "End Stop Hex", theme, secondary = true, sizeSp = 12f).apply {
            setPadding(0, 8.dp(ctx), 0, 0)
        })
        body.addView(maxHex)

        minHex.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val c = RgbaColor.fromHex(s?.toString(), hasAlpha = hasAlpha) ?: return
                gradState = gradState.copy(minStop = gradState.minStop.copy(color = c))
                barView.invalidate()
            }
        })
        maxHex.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val c = RgbaColor.fromHex(s?.toString(), hasAlpha = hasAlpha) ?: return
                gradState = gradState.copy(maxStop = gradState.maxStop.copy(color = c))
                barView.invalidate()
            }
        })

        lateinit var minPosSeek: SeekBar
        lateinit var maxPosSeek: SeekBar

        body.addView(createStyledLabel(ctx, "Start Position", theme, secondary = true, sizeSp = 12f).apply {
            setPadding(0, 8.dp(ctx), 0, 0)
        })
        minPosSeek = SeekBar(ctx).apply {
            max = 100
            progress = (gradState.minStop.position * 100f).roundToInt()
            minHeight = 48.dp(ctx)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    gradState = gradState.withMinPosition(progress / 100f)
                    if (progress != (gradState.minStop.position * 100f).roundToInt()) {
                        sb?.progress = (gradState.minStop.position * 100f).roundToInt()
                    }
                    barView.invalidate()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: SeekBar?) = Unit
            })
        }
        body.addView(minPosSeek)

        body.addView(createStyledLabel(ctx, "End Position", theme, secondary = true, sizeSp = 12f))
        maxPosSeek = SeekBar(ctx).apply {
            max = 100
            progress = (gradState.maxStop.position * 100f).roundToInt()
            minHeight = 48.dp(ctx)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    gradState = gradState.withMaxPosition(progress / 100f)
                    if (progress != (gradState.maxStop.position * 100f).roundToInt()) {
                        sb?.progress = (gradState.maxStop.position * 100f).roundToInt()
                    }
                    barView.invalidate()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: SeekBar?) = Unit
            })
        }
        body.addView(maxPosSeek)

        lateinit var dialog: AlertDialog
        val btnRow = createButtonRow(
            ctx,
            theme,
            listOf(
                Triple("Cancel", false) { dialog.dismiss() },
                Triple("Apply", true) {
                    val serialized = "${gradState.minStop.color.toHexString(hasAlpha)}@${"%.2f".format(gradState.minStop.position)}" +
                        "..${gradState.maxStop.color.toHexString(hasAlpha)}@${"%.2f".format(gradState.maxStop.position)}"
                    engine.settingsRegistry.setValue(req.settingId, serialized, persist = true)
                    engine.uiRenderer.settingsScreen.refreshDynamicState()
                    dialog.dismiss()
                }
            )
        )
        body.addView(btnRow)

        dialog = buildCharcoalDialog(ctx, req.label, body, theme, onDismissed)
        dialog.show()
    }

    private fun parseGradientState(raw: String): GradientVarianceState {
        val parts = raw.split("..")
        fun parseStop(token: String?, fallbackColor: RgbaColor, fallbackPos: Float): GradientStop {
            if (token.isNullOrBlank()) return GradientStop(fallbackColor, fallbackPos)
            val pieces = token.split("@")
            val c = RgbaColor.fromHex(pieces[0], hasAlpha = true) ?: fallbackColor
            val pos = pieces.getOrNull(1)?.toFloatOrNull()?.coerceIn(0f, 1f) ?: fallbackPos
            return GradientStop(c, pos)
        }
        val minStop = parseStop(parts.getOrNull(0), RgbaColor(1f, 1f, 1f, 1f), 0f)
        val maxStop = parseStop(parts.getOrNull(1), RgbaColor(0.23f, 0.51f, 0.96f, 1f), 1f)
        return GradientVarianceState(
            minStop = minStop,
            maxStop = if (maxStop.position < minStop.position) maxStop.copy(position = minStop.position) else maxStop
        )
    }

    private fun formatNumericBound(value: Double, precision: Int): String {
        val p = precision.coerceIn(0, 4)
        return if (p == 0) value.roundToInt().toString() else "%.${p}f".format(value)
    }

    /**
     * Custom Android View drawing floating Triangle / Square / Circle HSV surfaces backed by [ColorPickerMath].
     */
    private class HsvShapeView(
        context: Context,
        private val subtype: ColorPickerSubtype,
        initialHsv: HsvColor,
        private val onHsvChanged: (HsvColor) -> Unit
    ) : View(context) {
        private var hsv: HsvColor = initialHsv.normalized()
        private var cachedBitmap: Bitmap? = null
        private var cachedHue: Float = -1f
        private var cachedValue: Float = -1f
        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = Color.WHITE
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        fun setHsv(newHsv: HsvColor) {
            val norm = newHsv.normalized()
            if (norm != hsv) {
                hsv = norm
                if ((subtype == ColorPickerSubtype.HSV_SQUARE && cachedHue != norm.h) ||
                    (subtype == ColorPickerSubtype.HSV_CIRCLE && cachedValue != norm.v)
                ) {
                    rebuildBitmap()
                }
                invalidate()
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            rebuildBitmap()
        }

        private fun rebuildBitmap() {
            val res = 64
            val bmp = Bitmap.createBitmap(res, res, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(res * res)
            cachedHue = hsv.h
            cachedValue = hsv.v
            for (py in 0 until res) {
                val ny = py / (res - 1f)
                for (px in 0 until res) {
                    val nx = px / (res - 1f)
                    val colorInt = when (subtype) {
                        ColorPickerSubtype.HSV_TRIANGLE -> {
                            // Inside triangle check (barycentric >= 0)
                            val dx = nx - 0.5f
                            val y = ny
                            val halfWidthAtY = y * 0.5f
                            if (kotlin.math.abs(dx) <= halfWidthAtY + 0.01f) {
                                ColorPickerMath.hsvToRgb(ColorPickerMath.triangleCoordToHsv(nx, ny, 1f)).toArgbInt()
                            } else {
                                Color.TRANSPARENT
                            }
                        }
                        ColorPickerSubtype.HSV_SQUARE -> {
                            ColorPickerMath.hsvToRgb(ColorPickerMath.squareCoordToHsv(nx, ny, hsv.h, 1f)).toArgbInt()
                        }
                        ColorPickerSubtype.HSV_CIRCLE -> {
                            val r = hypot((nx - 0.5f) * 2f, (ny - 0.5f) * 2f)
                            if (r <= 1.02f) {
                                ColorPickerMath.hsvToRgb(ColorPickerMath.circleCoordToHsv(nx, ny, hsv.v, 1f)).toArgbInt()
                            } else {
                                Color.TRANSPARENT
                            }
                        }
                        else -> Color.TRANSPARENT
                    }
                    pixels[py * res + px] = colorInt
                }
            }
            bmp.setPixels(pixels, 0, res, 0, 0, res, res)
            cachedBitmap?.recycle()
            cachedBitmap = bmp
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            cachedBitmap?.recycle()
            cachedBitmap = null
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val bmp = cachedBitmap ?: return
            val dst = RectF(0f, 0f, width.toFloat(), height.toFloat())
            canvas.drawBitmap(bmp, null, dst, bitmapPaint)

            if (subtype == ColorPickerSubtype.HSV_TRIANGLE) {
                val path = Path().apply {
                    moveTo(width * 0.5f, 0f)
                    lineTo(width.toFloat(), height.toFloat())
                    lineTo(0f, height.toFloat())
                    close()
                }
                strokePaint.color = Color.argb(180, 220, 225, 235)
                strokePaint.strokeWidth = 2f
                canvas.drawPath(path, strokePaint)
                val (hx, hy) = ColorPickerMath.hsvToTriangleCoord(hsv)
                drawHandle(canvas, hx * width, hy * height)
            } else if (subtype == ColorPickerSubtype.HSV_CIRCLE) {
                val (hx, hy) = ColorPickerMath.hsvToCircleCoord(hsv)
                drawHandle(canvas, hx * width, hy * height)
            } else if (subtype == ColorPickerSubtype.HSV_SQUARE) {
                val (hx, hy) = ColorPickerMath.hsvToSquareCoord(hsv)
                drawHandle(canvas, hx * width, hy * height)
            }
        }

        private fun drawHandle(canvas: Canvas, cx: Float, cy: Float) {
            fillPaint.color = ColorPickerMath.hsvToRgb(hsv.copy(a = 1f)).toArgbInt()
            canvas.drawCircle(cx, cy, 10f, fillPaint)
            strokePaint.color = Color.WHITE
            strokePaint.strokeWidth = 3f
            canvas.drawCircle(cx, cy, 10f, strokePaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (width <= 0 || height <= 0) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    val nx = (event.x / width).coerceIn(0f, 1f)
                    val ny = (event.y / height).coerceIn(0f, 1f)
                    val next = when (subtype) {
                        ColorPickerSubtype.HSV_TRIANGLE -> ColorPickerMath.triangleCoordToHsv(nx, ny, hsv.a)
                        ColorPickerSubtype.HSV_SQUARE -> ColorPickerMath.squareCoordToHsv(nx, ny, hsv.h, hsv.a)
                        ColorPickerSubtype.HSV_CIRCLE -> ColorPickerMath.circleCoordToHsv(nx, ny, hsv.v, hsv.a)
                        else -> hsv
                    }
                    hsv = next
                    invalidate()
                    onHsvChanged(next)
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}
