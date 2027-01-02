package com.tucavr.designsystem

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.tucavr.R

/**
 * Compact floating right-side modal for Passthrough, Packed Alpha, and HSV Chroma Key controls.
 * Designed to fit all primary sliders (Color Tolerance, Falloff, Min Saturation, Brightness
 * Protection, Color Spill Removal, Environment Opacity) above the fold inside the 540dp player
 * popup container with no scrolling required.
 */
class PassthroughSettingsModal(
    context: Context,
    private var isPassthroughEnabled: Boolean,
    private var currentOpacity: Float,
    private var isEdgeRenderingEnabled: Boolean,
    private var currentMaskMode: Int = 0,
    private val isDetectedPackedAlpha: Boolean = false,
    private var isChromaKeyEnabled: Boolean = (currentMaskMode == 1),
    private var currentChromaColor: Int = 0x00FF00,
    private var currentChromaSimilarity: Float = 0.20f,
    private var currentChromaSmoothness: Float = 0.10f,
    private var currentChromaMinSaturation: Float = 0.15f,
    private var currentChromaLumaWeight: Float = 0.15f,
    private var currentChromaDespill: Float = 0.75f,
    private var currentPackedAlphaOpacityMultiplier: Float = 1.5f,
    private var currentPackedAlphaCutoff: Float = 0.06f,
    private var currentPackedAlphaChoke: Int = 65,
    private var currentPackedAlphaFalloff: Float = 0.30f,
    private val onTogglePassthrough: (enabled: Boolean) -> Unit,
    private val onOpacityChanged: (opacity: Float) -> Unit,
    private val onEdgeRenderingChanged: (enabled: Boolean) -> Unit,
    private val onMaskModeChanged: (mode: Int) -> Unit = {},
    private val onToggleChromaKey: (enabled: Boolean) -> Unit = {},
    private val onChromaColorChanged: (color: Int) -> Unit = {},
    private val onChromaSimilarityChanged: (similarity: Float) -> Unit = {},
    private val onChromaSmoothnessChanged: (smoothness: Float) -> Unit = {},
    private val onChromaMinSaturationChanged: (minSaturation: Float) -> Unit = {},
    private val onChromaLumaWeightChanged: (lumaWeight: Float) -> Unit = {},
    private val onChromaDespillChanged: (despill: Float) -> Unit = {},
    private val onPackedAlphaOpacityChanged: (multiplier: Float) -> Unit = {},
    private val onPackedAlphaCutoffChanged: (cutoff: Float) -> Unit = {},
    private val onPackedAlphaChokeChanged: (choke: Int) -> Unit = {},
    private val onPackedAlphaFalloffChanged: (falloff: Float) -> Unit = {},
    private val onAutoDetectChroma: ((callback: (com.tucavr.chroma.ChromaDetectionResult?) -> Unit) -> Unit)? = null,
    private val onResetScreenPosition: () -> Unit,
    private val onDismiss: () -> Unit,
) : FrameLayout(context) {
    private val opacityValueText: TextView
    private val btnTogglePassthrough: VoidButton
    private val btnToggleEdge: VoidButton

    init {
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        setBackgroundColor(Color.TRANSPARENT)
        isClickable = true
        setOnClickListener { onDismiss() }

        val panelWidth = VoidTheme.dpToPx(context, 760f)
        val panel =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams =
                    LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                background =
                    GradientDrawable().apply {
                        setColor(VoidTheme.colorSurface)
                        cornerRadius = VoidTheme.dp(context, 16f)
                        setStroke(VoidTheme.dpToPx(context, VoidTheme.borderWidthDp), VoidTheme.colorBorder)
                    }
                val padH = VoidTheme.dpToPx(context, 20f)
                val padV = VoidTheme.dpToPx(context, 16f)
                setPadding(padH, padV, padH, padV)
                isClickable = true
                setOnClickListener { /* Consume click inside modal */ }
            }

        // --- Row 1: Compact Header (Title + Passthrough Toggle + Edge Toggle + Reset + Close) ---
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

        val title =
            TextView(context).apply {
                text = context.getString(R.string.passthrough_modal_title)
                typeface = VoidTheme.typefaceTitle
                textSize = 18f
                setTextColor(VoidTheme.colorText)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
        header.addView(title)

        btnTogglePassthrough =
            VoidButton(
                context,
                if (isPassthroughEnabled) VoidButtonStyle.ACTIVE else VoidButtonStyle.SECONDARY,
                isCompact = true,
            ).apply {
                text =
                    if (isPassthroughEnabled) {
                        context.getString(R.string.passthrough_state_on)
                    } else {
                        context.getString(R.string.passthrough_state_off)
                    }
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        VoidTheme.dpToPx(context, 36f),
                    ).apply {
                        marginEnd = VoidTheme.dpToPx(context, 8f)
                    }
                setOnClickListener {
                    isPassthroughEnabled = !isPassthroughEnabled
                    style = if (isPassthroughEnabled) VoidButtonStyle.ACTIVE else VoidButtonStyle.SECONDARY
                    text =
                        if (isPassthroughEnabled) {
                            context.getString(R.string.passthrough_state_on)
                        } else {
                            context.getString(R.string.passthrough_state_off)
                        }
                    onTogglePassthrough(isPassthroughEnabled)
                }
            }
        header.addView(btnTogglePassthrough)

        btnToggleEdge =
            VoidButton(
                context,
                if (isEdgeRenderingEnabled) VoidButtonStyle.ACTIVE else VoidButtonStyle.SECONDARY,
                isCompact = true,
            ).apply {
                text = context.getString(R.string.passthrough_edge_rendering_label)
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        VoidTheme.dpToPx(context, 36f),
                    ).apply {
                        marginEnd = VoidTheme.dpToPx(context, 8f)
                    }
                setOnClickListener {
                    isEdgeRenderingEnabled = !isEdgeRenderingEnabled
                    style = if (isEdgeRenderingEnabled) VoidButtonStyle.ACTIVE else VoidButtonStyle.SECONDARY
                    onEdgeRenderingChanged(isEdgeRenderingEnabled)
                }
            }
        header.addView(btnToggleEdge)

        val btnResetScreen =
            VoidButton(context, VoidButtonStyle.SECONDARY, isCompact = true).apply {
                text = context.getString(R.string.passthrough_reset_screen_button)
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        VoidTheme.dpToPx(context, 36f),
                    ).apply {
                        marginEnd = VoidTheme.dpToPx(context, 8f)
                    }
                setOnClickListener {
                    onResetScreenPosition()
                    style = VoidButtonStyle.ACTIVE
                    postDelayed({ style = VoidButtonStyle.SECONDARY }, 300)
                }
            }
        header.addView(btnResetScreen)

        val closeBtn =
            VoidIconButton(
                context,
                R.drawable.icon_x,
                VoidButtonStyle.SECONDARY,
                isCircular = true,
                isTransparent = true,
            ).apply {
                val s = VoidTheme.dpToPx(context, 38f)
                layoutParams = LinearLayout.LayoutParams(s, s)
                setOnClickListener { onDismiss() }
            }
        header.addView(closeBtn)
        panel.addView(header)

        // --- Row 2: Mask Mode Selector (Off | Packed Alpha | Chroma Key) ---
        val modeSelectorRow =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        bottomMargin = VoidTheme.dpToPx(context, 10f)
                    }
            }

        val btnModeOff =
            VoidButton(
                context,
                if (currentMaskMode == 0) VoidButtonStyle.ACTIVE else VoidButtonStyle.SECONDARY,
                isCompact = true,
            ).apply {
                text = context.getString(R.string.mask_mode_off)
                layoutParams =
                    LinearLayout.LayoutParams(0, VoidTheme.dpToPx(context, 38f), 1f).apply {
                        marginEnd = VoidTheme.dpToPx(context, 8f)
                    }
            }

        val btnModePackedAlpha =
            VoidButton(
                context,
                if (currentMaskMode == 2) VoidButtonStyle.ACTIVE else VoidButtonStyle.SECONDARY,
                isCompact = true,
            ).apply {
                text = context.getString(R.string.mask_mode_packed_alpha)
                layoutParams =
                    LinearLayout.LayoutParams(0, VoidTheme.dpToPx(context, 38f), 1f).apply {
                        marginEnd = VoidTheme.dpToPx(context, 8f)
                    }
            }

        val btnModeChroma =
            VoidButton(
                context,
                if (currentMaskMode == 1) VoidButtonStyle.ACTIVE else VoidButtonStyle.SECONDARY,
                isCompact = true,
            ).apply {
                text = context.getString(R.string.mask_mode_chroma_key)
                layoutParams = LinearLayout.LayoutParams(0, VoidTheme.dpToPx(context, 38f), 1f)
            }

        modeSelectorRow.addView(btnModeOff)
        modeSelectorRow.addView(btnModePackedAlpha)
        modeSelectorRow.addView(btnModeChroma)
        panel.addView(modeSelectorRow)

        // --- Row 3: Environment Opacity (compact single row) ---
        val opacityRow =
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
        opacityRow.addView(
            VoidText.body(context, context.getString(R.string.passthrough_opacity_label), sizeSp = 14f).apply {
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        marginEnd = VoidTheme.dpToPx(context, 10f)
                    }
            },
        )
        val initialPercent = (currentOpacity * 100f).toInt().coerceIn(0, 100)
        val opacitySeekBar =
            SeekBar(context).apply {
                max = 100
                progress = initialPercent
                layoutParams = LinearLayout.LayoutParams(0, VoidTheme.dpToPx(context, 34f), 1f)
                progressTintList = ColorStateList.valueOf(VoidTheme.colorAccent)
                thumbTintList = ColorStateList.valueOf(VoidTheme.colorAccent)
            }
        opacityValueText =
            VoidText.mono(
                context,
                context.getString(R.string.passthrough_opacity_percent, initialPercent),
                sizeSp = 14f,
            ).apply {
                setTextColor(VoidTheme.colorAccent)
                minWidth = VoidTheme.dpToPx(context, 48f)
                gravity = Gravity.END
            }
        opacitySeekBar.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar?,
                    progress: Int,
                    fromUser: Boolean,
                ) {
                    val opacity = progress / 100f
                    currentOpacity = opacity
                    opacityValueText.text = context.getString(R.string.passthrough_opacity_percent, progress)
                    if (fromUser) {
                        onOpacityChanged(opacity)
                    }
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}

                override fun onStopTrackingTouch(sb: SeekBar?) {}
            },
        )
        opacityRow.addView(opacitySeekBar)
        opacityRow.addView(opacityValueText)
        panel.addView(opacityRow)

        panel.addView(createDivider())

        // Helper for compact labeled sliders inside 2-column grids
        fun addCompactSlider(
            parent: LinearLayout,
            label: String,
            maxProgress: Int,
            initialProgress: Int,
            formatValue: (Int) -> String,
            onChanged: (Int) -> Unit,
        ): Pair<SeekBar, TextView> {
            val rowHeader =
                LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams =
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            topMargin = VoidTheme.dpToPx(context, 6f)
                            bottomMargin = VoidTheme.dpToPx(context, 2f)
                        }
                }
            rowHeader.addView(
                VoidText.body(context, label, sizeSp = 14f).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                },
            )
            val valText =
                VoidText.mono(context, formatValue(initialProgress), sizeSp = 14f).apply {
                    setTextColor(VoidTheme.colorAccent)
                }
            rowHeader.addView(valText)
            parent.addView(rowHeader)

            val bar =
                SeekBar(context).apply {
                    max = maxProgress
                    progress = initialProgress.coerceIn(0, maxProgress)
                    layoutParams =
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            VoidTheme.dpToPx(context, 34f),
                        ).apply {
                            bottomMargin = VoidTheme.dpToPx(context, 4f)
                        }
                    progressTintList = ColorStateList.valueOf(VoidTheme.colorAccent)
                    thumbTintList = ColorStateList.valueOf(VoidTheme.colorAccent)
                    setOnSeekBarChangeListener(
                        object : SeekBar.OnSeekBarChangeListener {
                            override fun onProgressChanged(
                                seekBar: SeekBar?,
                                progress: Int,
                                fromUser: Boolean,
                            ) {
                                valText.text = formatValue(progress)
                                if (fromUser) {
                                    onChanged(progress)
                                }
                            }

                            override fun onStartTrackingTouch(sb: SeekBar?) {}

                            override fun onStopTrackingTouch(sb: SeekBar?) {}
                        },
                    )
                }
            parent.addView(bar)
            return Pair(bar, valText)
        }

        // --- Packed Alpha Section (2-column, zero scrolling) ---
        val packedAlphaDetailsContainer =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                visibility = if (currentMaskMode == 2) View.VISIBLE else View.GONE
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        topMargin = VoidTheme.dpToPx(context, 10f)
                    }
            }

        val alphaGrid =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    )
            }
        val alphaLeftCol =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams =
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = VoidTheme.dpToPx(context, 14f)
                    }
            }
        val alphaRightCol =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

        addCompactSlider(
            parent = alphaLeftCol,
            label = context.getString(R.string.packed_alpha_opacity_multiplier_label),
            maxProgress = 15,
            initialProgress = ((currentPackedAlphaOpacityMultiplier - 1.0f) * 10f).toInt().coerceIn(0, 15),
            formatValue = { p -> context.getString(R.string.packed_alpha_opacity_multiplier_value, 1.0f + p * 0.1f) },
        ) { p ->
            val mult = 1.0f + p * 0.1f
            currentPackedAlphaOpacityMultiplier = mult
            onPackedAlphaOpacityChanged(mult)
        }

        addCompactSlider(
            parent = alphaLeftCol,
            label = context.getString(R.string.packed_alpha_black_cutoff_label),
            maxProgress = 20,
            initialProgress = (currentPackedAlphaCutoff * 100f).toInt().coerceIn(1, 20),
            formatValue = { p -> context.getString(R.string.packed_alpha_black_cutoff_percent, p.coerceAtLeast(1)) },
        ) { p ->
            val cutoff = p.coerceAtLeast(1) / 100f
            currentPackedAlphaCutoff = cutoff
            onPackedAlphaCutoffChanged(cutoff)
        }

        addCompactSlider(
            parent = alphaRightCol,
            label = context.getString(R.string.packed_alpha_choke_label),
            maxProgress = 100,
            initialProgress = currentPackedAlphaChoke.coerceIn(0, 100),
            formatValue = { p -> context.getString(R.string.packed_alpha_choke_percent, p) },
        ) { p ->
            currentPackedAlphaChoke = p
            onPackedAlphaChokeChanged(p)
        }

        addCompactSlider(
            parent = alphaRightCol,
            label = context.getString(R.string.chroma_key_smoothness_label),
            maxProgress = 100,
            initialProgress = (currentPackedAlphaFalloff * 100f).toInt().coerceIn(0, 100),
            formatValue = { p -> context.getString(R.string.chroma_key_percent_value, p) },
        ) { p ->
            val falloff = p / 100f
            currentPackedAlphaFalloff = falloff
            onPackedAlphaFalloffChanged(falloff)
        }

        alphaGrid.addView(alphaLeftCol)
        alphaGrid.addView(alphaRightCol)
        packedAlphaDetailsContainer.addView(alphaGrid)
        panel.addView(packedAlphaDetailsContainer)

        // --- Chroma Key Section (2-column, ALL controls visible above the fold!) ---
        val chromaDetailsContainer =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                visibility = if (currentMaskMode == 1) View.VISIBLE else View.GONE
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        topMargin = VoidTheme.dpToPx(context, 10f)
                    }
            }

        // Color Presets + Auto Detect + Hex Preview + Collapsible RGB toggle on ONE compact row
        val colorBar =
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

        val btnAutoDetect =
            VoidButton(context, VoidButtonStyle.SECONDARY, isCompact = true).apply {
                text = context.getString(R.string.chroma_key_auto_detect_button)
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        VoidTheme.dpToPx(context, 36f),
                    ).apply {
                        marginEnd = VoidTheme.dpToPx(context, 8f)
                    }
            }
        colorBar.addView(btnAutoDetect)

        val colorPreviewSwatch =
            View(context).apply {
                val sz = VoidTheme.dpToPx(context, 28f)
                layoutParams =
                    LinearLayout.LayoutParams(sz, sz).apply {
                        marginEnd = VoidTheme.dpToPx(context, 6f)
                    }
            }
        colorBar.addView(colorPreviewSwatch)

        val colorHexText =
            VoidText.mono(context, String.format("#%06X", currentChromaColor and 0x00FFFFFF), sizeSp = 13f).apply {
                setTextColor(VoidTheme.colorAccent)
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        marginEnd = VoidTheme.dpToPx(context, 10f)
                    }
            }
        colorBar.addView(colorHexText)

        val presetColors =
            listOf(
                0x00FF00,
                0x2C5793,
                0x0000FF,
                0xFF0000,
                0x808080,
                0x000000,
                0xFFFFFF,
            )
        val swatchViews = mutableListOf<Pair<View, Int>>()
        val rgbContainer =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        topMargin = VoidTheme.dpToPx(context, 4f)
                        bottomMargin = VoidTheme.dpToPx(context, 4f)
                    }
            }

        var isInternalRgbUpdate = false
        var seekR: SeekBar? = null
        var seekG: SeekBar? = null
        var seekB: SeekBar? = null
        var textR: TextView? = null
        var textG: TextView? = null
        var textB: TextView? = null

        fun updateColorUi(
            rgb: Int,
            notify: Boolean,
        ) {
            val masked = rgb and 0x00FFFFFF
            currentChromaColor = masked
            val r = (masked shr 16) and 0xFF
            val g = (masked shr 8) and 0xFF
            val b = masked and 0xFF

            colorPreviewSwatch.background =
                GradientDrawable().apply {
                    setColor(Color.rgb(r, g, b))
                    cornerRadius = VoidTheme.dp(context, 6f)
                    setStroke(VoidTheme.dpToPx(context, 1.5f), VoidTheme.colorBorder)
                }
            colorHexText.text = String.format("#%06X", masked)

            for ((sv, presetRgb) in swatchViews) {
                val selected = (presetRgb == masked)
                sv.background =
                    GradientDrawable().apply {
                        setColor(0xFF000000.toInt() or presetRgb)
                        cornerRadius = VoidTheme.dp(context, 14f)
                        setStroke(
                            VoidTheme.dpToPx(context, if (selected) 2.5f else 1f),
                            if (selected) VoidTheme.colorAccent else VoidTheme.colorBorder,
                        )
                    }
            }

            isInternalRgbUpdate = true
            seekR?.progress = r
            seekG?.progress = g
            seekB?.progress = b
            textR?.text = context.getString(R.string.chroma_key_channel_r, r)
            textG?.text = context.getString(R.string.chroma_key_channel_g, g)
            textB?.text = context.getString(R.string.chroma_key_channel_b, b)
            isInternalRgbUpdate = false

            if (notify) {
                onChromaColorChanged(masked)
            }
        }

        for (presetRgb in presetColors) {
            val swatch =
                View(context).apply {
                    val sz = VoidTheme.dpToPx(context, 28f)
                    layoutParams =
                        LinearLayout.LayoutParams(sz, sz).apply {
                            marginEnd = VoidTheme.dpToPx(context, 6f)
                        }
                    isClickable = true
                    setOnClickListener { updateColorUi(presetRgb, notify = true) }
                }
            swatchViews.add(Pair(swatch, presetRgb))
            colorBar.addView(swatch)
        }

        val btnToggleRgb =
            VoidButton(context, VoidButtonStyle.SECONDARY, isCompact = true).apply {
                text = "RGB"
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        VoidTheme.dpToPx(context, 34f),
                    )
                setOnClickListener {
                    val show = rgbContainer.visibility != View.VISIBLE
                    rgbContainer.visibility = if (show) View.VISIBLE else View.GONE
                    style = if (show) VoidButtonStyle.ACTIVE else VoidButtonStyle.SECONDARY
                }
            }
        colorBar.addView(btnToggleRgb)
        chromaDetailsContainer.addView(colorBar)

        // 2-Column Chroma Sliders Grid (ALL 5 sliders visible immediately!)
        val chromaGrid =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    )
            }
        val chromaLeftCol =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams =
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = VoidTheme.dpToPx(context, 14f)
                    }
            }
        val chromaRightCol =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

        val (simSeekBar, simValueText) =
            addCompactSlider(
                parent = chromaLeftCol,
                label = context.getString(R.string.chroma_key_similarity_label),
                maxProgress = 100,
                initialProgress = (currentChromaSimilarity * 100f).toInt().coerceIn(1, 100),
                formatValue = { p -> context.getString(R.string.chroma_key_similarity_percent, p.coerceAtLeast(1)) },
            ) { p ->
                val sim = p.coerceAtLeast(1) / 100f
                currentChromaSimilarity = sim
                onChromaSimilarityChanged(sim)
            }

        // Falloff slider: 0..100% mapped to 0.005..0.500 (smooth edge feathering)
        addCompactSlider(
            parent = chromaLeftCol,
            label = context.getString(R.string.chroma_key_smoothness_label),
            maxProgress = 100,
            initialProgress = ((currentChromaSmoothness / 0.50f) * 100f).toInt().coerceIn(0, 100),
            formatValue = { p -> context.getString(R.string.chroma_key_percent_value, p) },
        ) { p ->
            val smooth = (p / 100f) * 0.50f
            currentChromaSmoothness = smooth.coerceAtLeast(0.005f)
            onChromaSmoothnessChanged(currentChromaSmoothness)
        }

        addCompactSlider(
            parent = chromaLeftCol,
            label = context.getString(R.string.chroma_key_min_saturation_label),
            maxProgress = 100,
            initialProgress = (currentChromaMinSaturation * 100f).toInt().coerceIn(0, 100),
            formatValue = { p -> context.getString(R.string.chroma_key_percent_value, p) },
        ) { p ->
            val v = p / 100f
            currentChromaMinSaturation = v
            onChromaMinSaturationChanged(v)
        }

        addCompactSlider(
            parent = chromaRightCol,
            label = context.getString(R.string.chroma_key_luma_weight_label),
            maxProgress = 100,
            initialProgress = (currentChromaLumaWeight * 100f).toInt().coerceIn(0, 100),
            formatValue = { p -> context.getString(R.string.chroma_key_percent_value, p) },
        ) { p ->
            val v = p / 100f
            currentChromaLumaWeight = v
            onChromaLumaWeightChanged(v)
        }

        addCompactSlider(
            parent = chromaRightCol,
            label = context.getString(R.string.chroma_key_despill_label),
            maxProgress = 100,
            initialProgress = (currentChromaDespill * 100f).toInt().coerceIn(0, 100),
            formatValue = { p -> context.getString(R.string.chroma_key_percent_value, p) },
        ) { p ->
            val v = p / 100f
            currentChromaDespill = v
            onChromaDespillChanged(v)
        }

        chromaGrid.addView(chromaLeftCol)
        chromaGrid.addView(chromaRightCol)
        chromaDetailsContainer.addView(chromaGrid)

        // Optional expandable RGB sliders
        fun createRgbRow(
            labelRes: Int,
            initVal: Int,
            onChannel: (Int) -> Unit,
        ): Pair<SeekBar, TextView> {
            val row =
                LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams =
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        )
                }
            val txt =
                VoidText.mono(context, context.getString(labelRes, initVal), sizeSp = 13f).apply {
                    layoutParams = LinearLayout.LayoutParams(VoidTheme.dpToPx(context, 64f), LinearLayout.LayoutParams.WRAP_CONTENT)
                }
            val bar =
                SeekBar(context).apply {
                    max = 255
                    progress = initVal
                    layoutParams = LinearLayout.LayoutParams(0, VoidTheme.dpToPx(context, 30f), 1f)
                    progressTintList = ColorStateList.valueOf(VoidTheme.colorAccent)
                    thumbTintList = ColorStateList.valueOf(VoidTheme.colorAccent)
                    setOnSeekBarChangeListener(
                        object : SeekBar.OnSeekBarChangeListener {
                            override fun onProgressChanged(
                                sb: SeekBar?,
                                progress: Int,
                                fromUser: Boolean,
                            ) {
                                txt.text = context.getString(labelRes, progress)
                                if (fromUser && !isInternalRgbUpdate) {
                                    onChannel(progress)
                                }
                            }

                            override fun onStartTrackingTouch(sb: SeekBar?) {}

                            override fun onStopTrackingTouch(sb: SeekBar?) {}
                        },
                    )
                }
            row.addView(txt)
            row.addView(bar)
            rgbContainer.addView(row)
            return Pair(bar, txt)
        }

        val initR = (currentChromaColor shr 16) and 0xFF
        val initG = (currentChromaColor shr 8) and 0xFF
        val initB = currentChromaColor and 0xFF
        val pR = createRgbRow(R.string.chroma_key_channel_r, initR) { r ->
            updateColorUi((r shl 16) or ((seekG?.progress ?: 0) shl 8) or (seekB?.progress ?: 0), notify = true)
        }
        seekR = pR.first
        textR = pR.second
        val pG = createRgbRow(R.string.chroma_key_channel_g, initG) { g ->
            updateColorUi(((seekR?.progress ?: 0) shl 16) or (g shl 8) or (seekB?.progress ?: 0), notify = true)
        }
        seekG = pG.first
        textG = pG.second
        val pB = createRgbRow(R.string.chroma_key_channel_b, initB) { b ->
            updateColorUi(((seekR?.progress ?: 0) shl 16) or ((seekG?.progress ?: 0) shl 8) or b, notify = true)
        }
        seekB = pB.first
        textB = pB.second
        chromaDetailsContainer.addView(rgbContainer)

        updateColorUi(currentChromaColor, notify = false)

        btnAutoDetect.setOnClickListener {
            btnAutoDetect.isEnabled = false
            colorHexText.text = "…"
            onAutoDetectChroma?.invoke { result ->
                post {
                    btnAutoDetect.isEnabled = true
                    if (result != null) {
                        updateColorUi(result.colorRgb, notify = true)
                        currentChromaSimilarity = result.suggestedSimilarity
                        val simPct = (result.suggestedSimilarity * 100f).toInt().coerceIn(1, 100)
                        simSeekBar.progress = simPct
                        simValueText.text = context.getString(R.string.chroma_key_similarity_percent, simPct)
                        onChromaSimilarityChanged(result.suggestedSimilarity)
                    } else {
                        colorHexText.text = String.format("#%06X", currentChromaColor and 0x00FFFFFF)
                    }
                }
            }
        }

        panel.addView(chromaDetailsContainer)

        val updateModeButtons = {
            btnModeOff.style = if (currentMaskMode == 0) VoidButtonStyle.ACTIVE else VoidButtonStyle.SECONDARY
            btnModePackedAlpha.style = if (currentMaskMode == 2) VoidButtonStyle.ACTIVE else VoidButtonStyle.SECONDARY
            btnModeChroma.style = if (currentMaskMode == 1) VoidButtonStyle.ACTIVE else VoidButtonStyle.SECONDARY
            packedAlphaDetailsContainer.visibility = if (currentMaskMode == 2) View.VISIBLE else View.GONE
            chromaDetailsContainer.visibility = if (currentMaskMode == 1) View.VISIBLE else View.GONE
        }

        btnModeOff.setOnClickListener {
            currentMaskMode = 0
            isChromaKeyEnabled = false
            updateModeButtons()
            onMaskModeChanged(0)
            onToggleChromaKey(false)
        }
        btnModePackedAlpha.setOnClickListener {
            currentMaskMode = 2
            isChromaKeyEnabled = false
            updateModeButtons()
            onMaskModeChanged(2)
        }
        btnModeChroma.setOnClickListener {
            currentMaskMode = 1
            isChromaKeyEnabled = true
            updateModeButtons()
            onMaskModeChanged(1)
            onToggleChromaKey(true)
        }

        val scrollWrapper =
            ScrollView(context).apply {
                isVerticalScrollBarEnabled = true
                layoutParams =
                    LayoutParams(panelWidth, LayoutParams.WRAP_CONTENT).apply {
                        gravity = Gravity.END or Gravity.CENTER_VERTICAL
                        rightMargin = 0
                    }
                addView(panel)
            }
        addView(scrollWrapper)
    }

    private fun createDivider(): View =
        View(context).apply {
            layoutParams =
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    VoidTheme.dpToPx(context, 1f),
                )
            setBackgroundColor(VoidTheme.colorBorder)
            alpha = 0.45f
        }
}
