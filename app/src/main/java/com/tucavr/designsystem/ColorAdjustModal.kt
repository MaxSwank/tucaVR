package com.tucavr.designsystem

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.tucavr.R
import com.tucavr.history.ColorPreset
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 4XVR-style Picture & Color Adjustment modal with Brightness, Contrast, Saturation sliders,
 * an interactive circular HSV Color Wheel (white-balance/tint), and a Reset button.
 *
 * All values are normalized to match `native/include/color_grading.h`:
 * - [brightness]: -0.5..+0.5 (default 0.0, UI -50..+50)
 * - [contrast]: 0.5..1.5 (default 1.0, UI -50..+50)
 * - [saturation]: 0.0..2.0 (default 1.0, UI -100..+100)
 * - [tintHue]: 0..360 degrees (default 0.0)
 * - [tintStrength]: 0.0..1.0 (default 0.0, 0 = neutral center)
 */
class ColorAdjustModal(
    context: Context,
    initialBrightness: Float,
    initialContrast: Float,
    initialSaturation: Float,
    initialShadows: Float,
    initialTintHue: Float,
    initialTintStrength: Float,
    private val onChanged: (
        brightness: Float,
        contrast: Float,
        saturation: Float,
        shadows: Float,
        tintHue: Float,
        tintStrength: Float,
    ) -> Unit,
    private val onReset: () -> Unit,
    private val onToggleOriginal: (showOriginal: Boolean) -> Unit,
    private val onDismiss: () -> Unit,
    initialPresets: List<ColorPreset> = emptyList(),
    private val onSavePreset: (ColorPreset) -> List<ColorPreset> = { emptyList() },
    private val onDeletePreset: (String) -> List<ColorPreset> = { emptyList() },
    private val onShowKeyboard: (KeyboardBinding) -> Unit = {},
    private val onHideKeyboard: () -> Unit = {},
    private val centerPanel: Boolean = false,
) : FrameLayout(context) {
    private var brightness: Float = initialBrightness.coerceIn(-0.5f, 0.5f)
    private var contrast: Float = initialContrast.coerceIn(0.5f, 1.5f)
    private var saturation: Float = initialSaturation.coerceIn(0.0f, 2.0f)
    private var shadows: Float = initialShadows.coerceIn(-0.5f, 0.5f)
    private var tintHue: Float = ((initialTintHue % 360f) + 360f) % 360f
    private var tintStrength: Float = initialTintStrength.coerceIn(0.0f, 1.0f)
    private var showingOriginal: Boolean = false

    private lateinit var brightnessSeek: SeekBar
    private lateinit var brightnessValue: TextView
    private lateinit var contrastSeek: SeekBar
    private lateinit var contrastValue: TextView
    private lateinit var saturationSeek: SeekBar
    private lateinit var saturationValue: TextView
    private lateinit var shadowsSeek: SeekBar
    private lateinit var shadowsValue: TextView
    private lateinit var originalBtn: VoidButton
    private lateinit var colorWheel: ColorWheelView
    private lateinit var colorSwatch: View
    private lateinit var wheelReadout: TextView
    private lateinit var presetsChipsRow: LinearLayout
    private lateinit var savePresetRow: LinearLayout
    private lateinit var presetNameInput: EditText
    private lateinit var deletePresetHeaderBtn: TextView
    private var presets: List<ColorPreset> = initialPresets
    private var selectedPresetName: String? = null

    private var suppressCallbacks = false

    init {
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        setBackgroundColor(Color.TRANSPARENT)
        isClickable = true
        setOnClickListener { dismissRestoringAdjusted() }

        // Positioned flush against the right edge with generous width so sliders are smooth and
        // less sensitive while keeping the center of the video open.
        val panelWidth = VoidTheme.dpToPx(context, 700f)
        val panel =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams =
                    LayoutParams(panelWidth, LayoutParams.WRAP_CONTENT).apply {
                        gravity = if (centerPanel) Gravity.CENTER else (Gravity.END or Gravity.CENTER_VERTICAL)
                        rightMargin = 0
                    }
                background =
                    GradientDrawable().apply {
                        setColor(VoidTheme.colorSurface)
                        cornerRadius = VoidTheme.dp(context, 16f)
                        setStroke(VoidTheme.dpToPx(context, VoidTheme.borderWidthDp), VoidTheme.colorBorder)
                    }
                val pad = VoidTheme.dpToPx(context, 20f)
                setPadding(pad, pad, pad, pad)
                isClickable = true
                setOnClickListener { /* Consume click inside card */ }
            }

        // --- Header: Palette Icon + Title + Reset Button + Close Button ---
        val header =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        bottomMargin = VoidTheme.dpToPx(context, 10f)
                    }
            }

        val icon =
            ImageView(context).apply {
                setImageResource(R.drawable.icon_palette)
                setColorFilter(VoidTheme.colorText)
                val iconSize = VoidTheme.dpToPx(context, 28f)
                layoutParams =
                    LinearLayout.LayoutParams(iconSize, iconSize).apply {
                        rightMargin = VoidTheme.dpToPx(context, 12f)
                    }
            }
        header.addView(icon)

        val title =
            TextView(context).apply {
                text = context.getString(R.string.color_modal_title)
                typeface = VoidTheme.typefaceTitle
                textSize = 24f
                setTextColor(VoidTheme.colorText)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        header.addView(title)

        originalBtn =
            VoidButton(
                context,
                VoidButtonStyle.SECONDARY,
                isCompact = true,
            ).apply {
                text = context.getString(R.string.color_modal_original)
                textSize = 16f
                minimumWidth = VoidTheme.dpToPx(context, 110f)
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        VoidTheme.dpToPx(context, 44f),
                    ).apply {
                        rightMargin = VoidTheme.dpToPx(context, 10f)
                    }
                setOnClickListener { toggleOriginalPreview() }
            }
        header.addView(originalBtn)

        val resetBtn =
            VoidButton(
                context,
                VoidButtonStyle.PRIMARY,
                isCompact = true,
            ).apply {
                text = context.getString(R.string.color_modal_reset)
                textSize = 16f
                minimumWidth = VoidTheme.dpToPx(context, 96f)
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        VoidTheme.dpToPx(context, 44f),
                    ).apply {
                        rightMargin = VoidTheme.dpToPx(context, 10f)
                    }
                setOnClickListener { resetAll() }
            }
        header.addView(resetBtn)

        val closeSize = VoidTheme.dpToPx(context, 44f)
        val closeBtn =
            VoidIconButton(
                context,
                R.drawable.icon_x,
                VoidButtonStyle.SECONDARY,
                isCircular = true,
                isTransparent = true,
            ).apply {
                layoutParams = LinearLayout.LayoutParams(closeSize, closeSize)
                setOnClickListener { dismissRestoringAdjusted() }
            }
        header.addView(closeBtn)
        panel.addView(header)

        // --- Body: Two-Column Layout (Sliders Left, Color Wheel Right) ---
        val body =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    )
            }

        val slidersCol =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams =
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f).apply {
                        rightMargin = VoidTheme.dpToPx(context, 22f)
                    }
            }

        val (bSeek, bVal) =
            createSliderRow(
                label = context.getString(R.string.color_label_brightness),
                max = 100,
                initialProgress = ((brightness + 0.5f) * 100f).roundToInt().coerceIn(0, 100),
                formatValue = { p -> formatSignedInt(p - 50) },
                onProgressChanged = { p ->
                    brightness = (p - 50) / 100f
                    emitChange()
                },
            )
        brightnessSeek = bSeek
        brightnessValue = bVal
        slidersCol.addView(bSeek.parent as View)

        val (cSeek, cVal) =
            createSliderRow(
                label = context.getString(R.string.color_label_contrast),
                max = 100,
                initialProgress = ((contrast - 0.5f) * 100f).roundToInt().coerceIn(0, 100),
                formatValue = { p -> formatSignedInt(p - 50) },
                onProgressChanged = { p ->
                    contrast = 0.5f + (p / 100f)
                    emitChange()
                },
            )
        contrastSeek = cSeek
        contrastValue = cVal
        slidersCol.addView(cSeek.parent as View)

        val (sSeek, sVal) =
            createSliderRow(
                label = context.getString(R.string.color_label_saturation),
                max = 200,
                initialProgress = (saturation * 100f).roundToInt().coerceIn(0, 200),
                formatValue = { p -> formatSignedInt(p - 100) },
                onProgressChanged = { p ->
                    saturation = p / 100f
                    emitChange()
                },
            )
        saturationSeek = sSeek
        saturationValue = sVal
        slidersCol.addView(sSeek.parent as View)

        val (shSeek, shVal) =
            createSliderRow(
                label = context.getString(R.string.color_label_shadows),
                max = 100,
                initialProgress = ((shadows + 0.5f) * 100f).roundToInt().coerceIn(0, 100),
                formatValue = { p -> formatSignedInt(p - 50) },
                onProgressChanged = { p ->
                    shadows = (p - 50) / 100f
                    emitChange()
                },
            )
        shadowsSeek = shSeek
        shadowsValue = shVal
        slidersCol.addView(shSeek.parent as View)

        body.addView(slidersCol)

        // --- Right Column: Color Picker Wheel ---
        val wheelCol =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.72f)
            }

        val wheelHeader =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        bottomMargin = VoidTheme.dpToPx(context, 10f)
                    }
            }

        val wheelLabel =
            TextView(context).apply {
                text = context.getString(R.string.color_label_wheel)
                typeface = VoidTheme.typefaceBody
                textSize = 18f
                setTextColor(VoidTheme.colorText)
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        rightMargin = VoidTheme.dpToPx(context, 10f)
                    }
            }
        wheelHeader.addView(wheelLabel)

        val swatchSize = VoidTheme.dpToPx(context, 22f)
        colorSwatch =
            View(context).apply {
                layoutParams =
                    LinearLayout.LayoutParams(swatchSize, swatchSize).apply {
                        rightMargin = VoidTheme.dpToPx(context, 8f)
                    }
            }
        wheelHeader.addView(colorSwatch)

        wheelReadout =
            TextView(context).apply {
                typeface = VoidTheme.typefaceMono
                textSize = 15f
                setTextColor(VoidTheme.colorTextSecondary)
            }
        wheelHeader.addView(wheelReadout)
        wheelCol.addView(wheelHeader)

        val wheelSize = VoidTheme.dpToPx(context, 164f)
        colorWheel =
            ColorWheelView(context).apply {
                layoutParams = LinearLayout.LayoutParams(wheelSize, wheelSize)
                setHueAndStrength(tintHue, tintStrength)
                onColorSelected = { h, s ->
                    tintHue = h
                    tintStrength = s
                    updateWheelReadout()
                    emitChange()
                }
            }
        wheelCol.addView(colorWheel)

        body.addView(wheelCol)
        panel.addView(body)

        // ---- Color Presets Section ----
        val presetsDivider =
            View(context).apply {
                setBackgroundColor(VoidTheme.colorBorder)
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        VoidTheme.dpToPx(context, 1f),
                    ).apply {
                        topMargin = VoidTheme.dpToPx(context, 12f)
                        bottomMargin = VoidTheme.dpToPx(context, 10f)
                    }
            }
        panel.addView(presetsDivider)

        val presetsHeader =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        bottomMargin = VoidTheme.dpToPx(context, 8f)
                    }
            }
        val presetsTitle =
            TextView(context).apply {
                text = context.getString(R.string.color_presets_title)
                typeface = VoidTheme.typefaceBody
                textSize = 16f
                setTextColor(VoidTheme.colorTextSecondary)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        presetsHeader.addView(presetsTitle)

        val addPresetBtn =
            TextView(context).apply {
                text = context.getString(R.string.color_presets_add)
                typeface = VoidTheme.typefaceBody
                textSize = 15f
                setTextColor(VoidTheme.colorAccent)
                setPadding(
                    VoidTheme.dpToPx(context, 14f),
                    VoidTheme.dpToPx(context, 6f),
                    VoidTheme.dpToPx(context, 14f),
                    VoidTheme.dpToPx(context, 6f),
                )
                background =
                    GradientDrawable().apply {
                        setColor(Color.parseColor("#2238BDF8"))
                        cornerRadius = VoidTheme.dp(context, 8f)
                        setStroke(VoidTheme.dpToPx(context, 1f), VoidTheme.colorAccent)
                    }
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        rightMargin = VoidTheme.dpToPx(context, 8f)
                    }
                setOnClickListener { openSavePresetRow() }
            }
        presetsHeader.addView(addPresetBtn)

        deletePresetHeaderBtn =
            TextView(context).apply {
                text = context.getString(R.string.player_delete_confirm_action)
                typeface = VoidTheme.typefaceBody
                textSize = 14f
                setTextColor(Color.parseColor("#FFEF5350"))
                setPadding(
                    VoidTheme.dpToPx(context, 12f),
                    VoidTheme.dpToPx(context, 6f),
                    VoidTheme.dpToPx(context, 12f),
                    VoidTheme.dpToPx(context, 6f),
                )
                background =
                    GradientDrawable().apply {
                        setColor(Color.parseColor("#22EF5350"))
                        cornerRadius = VoidTheme.dp(context, 8f)
                        setStroke(VoidTheme.dpToPx(context, 1f), Color.parseColor("#88EF5350"))
                    }
                setOnClickListener {
                    val target = selectedPresetName ?: return@setOnClickListener
                    presets = onDeletePreset(target)
                    selectedPresetName = null
                    renderPresetChips()
                }
            }
        presetsHeader.addView(deletePresetHeaderBtn)
        panel.addView(presetsHeader)

        // Inline name input row (shown when "+ Save" is clicked)
        savePresetRow =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                visibility = View.GONE
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        bottomMargin = VoidTheme.dpToPx(context, 10f)
                    }
            }

        presetNameInput =
            EditText(context).apply {
                hint = context.getString(R.string.color_presets_name_hint)
                setHintTextColor(VoidTheme.colorTextSecondary)
                setTextColor(VoidTheme.colorText)
                textSize = 15f
                isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
                imeOptions = EditorInfo.IME_ACTION_DONE
                setPadding(
                    VoidTheme.dpToPx(context, 12f),
                    VoidTheme.dpToPx(context, 8f),
                    VoidTheme.dpToPx(context, 12f),
                    VoidTheme.dpToPx(context, 8f),
                )
                background =
                    GradientDrawable().apply {
                        setColor(Color.parseColor("#FF101016"))
                        cornerRadius = VoidTheme.dp(context, 8f)
                        setStroke(VoidTheme.dpToPx(context, 1f), VoidTheme.colorAccent)
                    }
                layoutParams =
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        rightMargin = VoidTheme.dpToPx(context, 8f)
                    }
                setOnClickListener { onShowKeyboard(presetNameBinding) }
            }
        savePresetRow.addView(presetNameInput)

        val confirmSaveBtn =
            TextView(context).apply {
                text = context.getString(R.string.color_presets_save_confirm)
                typeface = VoidTheme.typefaceBody
                textSize = 15f
                setTextColor(Color.WHITE)
                setPadding(
                    VoidTheme.dpToPx(context, 14f),
                    VoidTheme.dpToPx(context, 8f),
                    VoidTheme.dpToPx(context, 14f),
                    VoidTheme.dpToPx(context, 8f),
                )
                background =
                    GradientDrawable().apply {
                        setColor(Color.parseColor("#FF2563EB"))
                        cornerRadius = VoidTheme.dp(context, 8f)
                    }
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        rightMargin = VoidTheme.dpToPx(context, 6f)
                    }
                setOnClickListener { commitSavePreset() }
            }
        savePresetRow.addView(confirmSaveBtn)

        val cancelSaveBtn =
            TextView(context).apply {
                text = "✕"
                textSize = 15f
                setTextColor(VoidTheme.colorTextSecondary)
                gravity = Gravity.CENTER
                setPadding(
                    VoidTheme.dpToPx(context, 10f),
                    VoidTheme.dpToPx(context, 8f),
                    VoidTheme.dpToPx(context, 10f),
                    VoidTheme.dpToPx(context, 8f),
                )
                background =
                    GradientDrawable().apply {
                        setColor(Color.parseColor("#26FFFFFF"))
                        cornerRadius = VoidTheme.dp(context, 8f)
                    }
                setOnClickListener { closeSavePresetRow() }
            }
        savePresetRow.addView(cancelSaveBtn)
        panel.addView(savePresetRow)

        val presetsScroll =
            HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    )
            }
        presetsChipsRow =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        presetsScroll.addView(presetsChipsRow)
        panel.addView(presetsScroll)

        renderPresetChips()

        addView(panel)

        updateWheelReadout()
    }

    private val presetNameBinding =
        object : KeyboardBinding {
            override val inputType: Int = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            override val imeOptions: Int = EditorInfo.IME_ACTION_DONE

            override fun currentText(): CharSequence = presetNameInput.text ?: ""

            override fun onKeyboardText(
                text: CharSequence,
                selection: Int,
            ) {
                presetNameInput.setText(text)
                val safeSel = selection.coerceIn(0, text.length)
                presetNameInput.setSelection(safeSel)
            }

            override fun onImeAction(actionId: Int) {
                if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_NULL) {
                    commitSavePreset()
                }
            }
        }

    private fun openSavePresetRow() {
        presetNameInput.setText("")
        savePresetRow.visibility = View.VISIBLE
        onShowKeyboard(presetNameBinding)
    }

    private fun closeSavePresetRow() {
        savePresetRow.visibility = View.GONE
        onHideKeyboard()
    }

    private fun commitSavePreset() {
        val rawName = presetNameInput.text?.toString()?.trim().orEmpty()
        val finalName = if (rawName.isNotEmpty()) rawName else "Preset ${presets.size + 1}"
        val preset =
            ColorPreset(
                name = finalName,
                brightness = brightness,
                contrast = contrast,
                saturation = saturation,
                shadows = shadows,
                tintHue = tintHue,
                tintStrength = tintStrength,
            )
        presets = onSavePreset(preset)
        selectedPresetName = preset.name
        closeSavePresetRow()
        renderPresetChips()
    }

    private fun applyPreset(preset: ColorPreset) {
        selectedPresetName = preset.name
        if (showingOriginal) {
            showingOriginal = false
            originalBtn.style = VoidButtonStyle.SECONDARY
            onToggleOriginal(false)
        }
        syncValues(
            newBrightness = preset.brightness,
            newContrast = preset.contrast,
            newSaturation = preset.saturation,
            newShadows = preset.shadows,
            newTintHue = preset.tintHue,
            newTintStrength = preset.tintStrength,
        )
        emitChange()
        renderPresetChips()
    }

    private fun renderPresetChips() {
        presetsChipsRow.removeAllViews()
        val hasSelected = selectedPresetName != null && presets.any { it.name.equals(selectedPresetName, ignoreCase = true) }
        if (::deletePresetHeaderBtn.isInitialized) {
            deletePresetHeaderBtn.alpha = if (hasSelected) 1.0f else 0.35f
            deletePresetHeaderBtn.isEnabled = hasSelected
            deletePresetHeaderBtn.isClickable = hasSelected
        }

        if (presets.isEmpty()) {
            val emptyView =
                TextView(context).apply {
                    text = context.getString(R.string.color_presets_empty)
                    typeface = VoidTheme.typefaceBody
                    textSize = 14f
                    setTextColor(Color.parseColor("#66FFFFFF"))
                    setPadding(0, VoidTheme.dpToPx(context, 6f), 0, VoidTheme.dpToPx(context, 6f))
                }
            presetsChipsRow.addView(emptyView)
            return
        }

        for (preset in presets) {
            val isSelected = selectedPresetName != null && preset.name.equals(selectedPresetName, ignoreCase = true)
            val pill =
                TextView(context).apply {
                    text = preset.name
                    typeface = VoidTheme.typefaceBody
                    textSize = 16f
                    gravity = Gravity.CENTER
                    minHeight = VoidTheme.dpToPx(context, 42f)
                    setTextColor(if (isSelected) Color.WHITE else VoidTheme.colorText)
                    setPadding(
                        VoidTheme.dpToPx(context, 18f),
                        VoidTheme.dpToPx(context, 8f),
                        VoidTheme.dpToPx(context, 18f),
                        VoidTheme.dpToPx(context, 8f),
                    )
                    background =
                        GradientDrawable().apply {
                            setColor(if (isSelected) Color.parseColor("#FF2563EB") else Color.parseColor("#FF20202A"))
                            cornerRadius = VoidTheme.dp(context, 10f)
                            setStroke(
                                VoidTheme.dpToPx(context, if (isSelected) 2f else 1f),
                                if (isSelected) VoidTheme.colorAccent else VoidTheme.colorBorder,
                            )
                        }
                    layoutParams =
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            rightMargin = VoidTheme.dpToPx(context, 10f)
                        }
                    setOnClickListener { applyPreset(preset) }
                }
            presetsChipsRow.addView(pill)
        }
    }

    private fun createSliderRow(
        label: String,
        max: Int,
        initialProgress: Int,
        formatValue: (Int) -> String,
        onProgressChanged: (Int) -> Unit,
    ): Pair<SeekBar, TextView> {
        val row =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        bottomMargin = VoidTheme.dpToPx(context, 10f)
                    }
            }

        val labelRow =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        bottomMargin = VoidTheme.dpToPx(context, 6f)
                    }
            }

        val labelView =
            TextView(context).apply {
                text = label
                typeface = VoidTheme.typefaceBody
                textSize = 18f
                setTextColor(VoidTheme.colorText)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        labelRow.addView(labelView)

        val valueView =
            TextView(context).apply {
                text = formatValue(initialProgress)
                typeface = VoidTheme.typefaceMono
                textSize = 18f
                setTextColor(VoidTheme.colorAccent)
            }
        labelRow.addView(valueView)
        row.addView(labelRow)

        val seekBar =
            SeekBar(context).apply {
                this.max = max
                this.progress = initialProgress
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        VoidTheme.dpToPx(context, 38f),
                    )
                setOnSeekBarChangeListener(
                    object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(
                            bar: SeekBar?,
                            progress: Int,
                            fromUser: Boolean,
                        ) {
                            valueView.text = formatValue(progress)
                            if (!suppressCallbacks) {
                                onProgressChanged(progress)
                            }
                        }

                        override fun onStartTrackingTouch(bar: SeekBar?) {}

                        override fun onStopTrackingTouch(bar: SeekBar?) {}
                    },
                )
            }
        row.addView(seekBar)
        return Pair(seekBar, valueView)
    }

    private fun formatSignedInt(value: Int): String = if (value > 0) "+$value" else "$value"

    private fun updateWheelReadout() {
        val colorInt = Color.HSVToColor(floatArrayOf(tintHue, tintStrength, 1.0f))
        colorSwatch.background =
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(colorInt)
                setStroke(VoidTheme.dpToPx(context, 1.5f), VoidTheme.colorBorder)
            }
        wheelReadout.text =
            if (tintStrength < 0.01f) {
                "0%"
            } else {
                "${tintHue.roundToInt()}° · ${(tintStrength * 100f).roundToInt()}%"
            }
    }

    private fun toggleOriginalPreview() {
        showingOriginal = !showingOriginal
        originalBtn.style = if (showingOriginal) VoidButtonStyle.ACTIVE else VoidButtonStyle.SECONDARY
        onToggleOriginal(showingOriginal)
    }

    private fun dismissRestoringAdjusted() {
        if (showingOriginal) {
            showingOriginal = false
            originalBtn.style = VoidButtonStyle.SECONDARY
            onToggleOriginal(false)
        }
        onDismiss()
    }

    private fun emitChange() {
        if (showingOriginal) {
            showingOriginal = false
            originalBtn.style = VoidButtonStyle.SECONDARY
        }
        onChanged(brightness, contrast, saturation, shadows, tintHue, tintStrength)
    }

    /**
     * Synchronizes all sliders and the color wheel to a newly loaded video profile
     * without emitting [onChanged] (prevents leaking the previous video's settings
     * into the new video's profile when skipping while the modal is open).
     */
    fun syncValues(
        newBrightness: Float,
        newContrast: Float,
        newSaturation: Float,
        newShadows: Float,
        newTintHue: Float,
        newTintStrength: Float,
    ) {
        suppressCallbacks = true
        brightness = if (newBrightness.isFinite()) newBrightness.coerceIn(-0.5f, 0.5f) else 0.0f
        contrast = if (newContrast.isFinite()) newContrast.coerceIn(0.5f, 1.5f) else 1.0f
        saturation = if (newSaturation.isFinite()) newSaturation.coerceIn(0.0f, 2.0f) else 1.0f
        shadows = if (newShadows.isFinite()) newShadows.coerceIn(-0.5f, 0.5f) else 0.0f
        tintHue = if (newTintHue.isFinite()) ((newTintHue % 360f) + 360f) % 360f else 0.0f
        tintStrength = if (newTintStrength.isFinite()) newTintStrength.coerceIn(0.0f, 1.0f) else 0.0f

        val bProgress = ((brightness + 0.5f) * 100f).roundToInt().coerceIn(0, 100)
        val cProgress = ((contrast - 0.5f) * 100f).roundToInt().coerceIn(0, 100)
        val sProgress = (saturation * 100f).roundToInt().coerceIn(0, 200)
        val shProgress = ((shadows + 0.5f) * 100f).roundToInt().coerceIn(0, 100)
        brightnessSeek.progress = bProgress
        brightnessValue.text = formatSignedInt(bProgress - 50)
        contrastSeek.progress = cProgress
        contrastValue.text = formatSignedInt(cProgress - 50)
        saturationSeek.progress = sProgress
        saturationValue.text = formatSignedInt(sProgress - 100)
        shadowsSeek.progress = shProgress
        shadowsValue.text = formatSignedInt(shProgress - 50)
        colorWheel.setHueAndStrength(tintHue, tintStrength)
        updateWheelReadout()
        suppressCallbacks = false
    }

    private fun resetAll() {
        if (showingOriginal) {
            showingOriginal = false
            originalBtn.style = VoidButtonStyle.SECONDARY
        }
        syncValues(0.0f, 1.0f, 1.0f, 0.0f, 0.0f, 0.0f)
        onReset()
    }

    /**
     * Interactive circular HSV color wheel matching 4XVR's color-balance wheel.
     * Center = neutral white (strength = 0), outer edge = full hue tint (strength = 1).
     */
    private class ColorWheelView(context: Context) : View(context) {
        var onColorSelected: ((hue: Float, strength: Float) -> Unit)? = null

        private var hue: Float = 0f
        private var strength: Float = 0f

        private val huePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val satPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ringPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2f
                color = Color.argb(90, 255, 255, 255)
            }
        private val borderPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 4f
                color = VoidTheme.colorBorder
            }
        private val thumbFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val thumbStrokePaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 4f
                color = Color.WHITE
            }
        private val thumbOuterPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2f
                color = Color.BLACK
            }

        private var centerX = 0f
        private var centerY = 0f
        private var radius = 0f

        fun setHueAndStrength(
            newHue: Float,
            newStrength: Float,
        ) {
            hue = ((newHue % 360f) + 360f) % 360f
            strength = newStrength.coerceIn(0f, 1f)
            invalidate()
        }

        override fun onSizeChanged(
            w: Int,
            h: Int,
            oldw: Int,
            oldh: Int,
        ) {
            super.onSizeChanged(w, h, oldw, oldh)
            centerX = w / 2f
            centerY = h / 2f
            radius = (min(w, h) / 2f) - 14f
            if (radius > 0f) {
                val rainbow =
                    intArrayOf(
                        Color.RED,
                        Color.YELLOW,
                        Color.GREEN,
                        Color.CYAN,
                        Color.BLUE,
                        Color.MAGENTA,
                        Color.RED,
                    )
                huePaint.shader = SweepGradient(centerX, centerY, rainbow, null)
                satPaint.shader =
                    RadialGradient(
                        centerX,
                        centerY,
                        radius,
                        Color.WHITE,
                        Color.TRANSPARENT,
                        Shader.TileMode.CLAMP,
                    )
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (radius <= 0f) return
            canvas.drawCircle(centerX, centerY, radius, huePaint)
            canvas.drawCircle(centerX, centerY, radius, satPaint)
            canvas.drawCircle(centerX, centerY, radius * 0.5f, ringPaint)
            canvas.drawCircle(centerX, centerY, radius, borderPaint)

            val rad = Math.toRadians(hue.toDouble())
            val tx = centerX + (cos(rad) * radius * strength).toFloat()
            val ty = centerY + (sin(rad) * radius * strength).toFloat()
            thumbFillPaint.color = Color.HSVToColor(floatArrayOf(hue, strength, 1.0f))
            canvas.drawCircle(tx, ty, 13f, thumbFillPaint)
            canvas.drawCircle(tx, ty, 13f, thumbStrokePaint)
            canvas.drawCircle(tx, ty, 15f, thumbOuterPaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_MOVE,
                MotionEvent.ACTION_UP,
                -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    updateFromTouch(event.x, event.y)
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun updateFromTouch(
            x: Float,
            y: Float,
        ) {
            if (radius <= 0f) return
            val dx = x - centerX
            val dy = y - centerY
            val dist = hypot(dx, dy)
            val normDist = (dist / radius).coerceIn(0f, 1f)
            if (normDist < 0.08f) {
                // Center deadzone snaps cleanly to neutral white
                strength = 0f
            } else {
                var angleDeg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
                if (angleDeg < 0f) angleDeg += 360f
                hue = angleDeg
                strength = normDist
            }
            invalidate()
            onColorSelected?.invoke(hue, strength)
        }
    }
}
