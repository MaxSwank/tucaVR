package com.tucavr.designsystem

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.tucavr.R
import com.tucavr.grid.GridConfig

/**
 * Right-aligned Grid Mode configuration modal (Rows/Cols 1..3 + Random Start + Random Swap &
 * Delay 2/5/10s), positioned to the right of center so the live video grid remains visible.
 */
class GridSettingsModal(
    context: Context,
    initialConfig: GridConfig,
    private val onConfigChanged: (GridConfig) -> Unit,
    private val onExitGrid: () -> Unit,
    private val onDismiss: () -> Unit,
) : FrameLayout(context) {
    private var config = initialConfig.normalized()

    private val rowsValueText: TextView
    private val colsValueText: TextView
    private val randomStartCheckBox: TextView
    private val swapCheckBox: TextView
    private val delayLabel: TextView
    private val delayButton: TextView

    init {
        isClickable = true
        setOnClickListener { onDismiss() }

        val card =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(20), dp(24), dp(20))
                background =
                    GradientDrawable().apply {
                        setColor(Color.parseColor("#E6141418"))
                        cornerRadius = dp(20).toFloat()
                        setStroke(dp(1), Color.parseColor("#33FFFFFF"))
                    }
                isClickable = true
            }

        // Header
        val header =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        val title =
            TextView(context).apply {
                text = context.getString(R.string.grid_modal_title)
                setTextColor(Color.WHITE)
                textSize = 20f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            }
        header.addView(title, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        val closeBtn = createSmallButton("✕") { onDismiss() }
        header.addView(closeBtn)
        card.addView(header)

        // Section 1: Rows & Columns (1..3)
        val dimContainer =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background =
                    GradientDrawable().apply {
                        setColor(Color.parseColor("#FF1D1D24"))
                        cornerRadius = dp(12).toFloat()
                        setStroke(dp(1), Color.parseColor("#26FFFFFF"))
                    }
            }
        val dimLp =
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(16)
            }

        dimContainer.addView(createLabel(context.getString(R.string.grid_rows_label)))
        rowsValueText = createValueBox(config.rows.toString())
        dimContainer.addView(rowsValueText)
        dimContainer.addView(
            createStepperButton("▲") {
                if (config.rows < GridConfig.MAX_DIM) {
                    applyConfig(config.copy(rows = config.rows + 1))
                }
            },
        )
        dimContainer.addView(
            createStepperButton("▼") {
                if (config.rows > GridConfig.MIN_DIM) {
                    applyConfig(config.copy(rows = config.rows - 1))
                }
            },
        )

        val spacer = View(context)
        dimContainer.addView(spacer, LinearLayout.LayoutParams(dp(20), dp(1)))

        dimContainer.addView(createLabel(context.getString(R.string.grid_cols_label)))
        colsValueText = createValueBox(config.cols.toString())
        dimContainer.addView(colsValueText)
        dimContainer.addView(
            createStepperButton("▲") {
                if (config.cols < GridConfig.MAX_DIM) {
                    applyConfig(config.copy(cols = config.cols + 1))
                }
            },
        )
        dimContainer.addView(
            createStepperButton("▼") {
                if (config.cols > GridConfig.MIN_DIM) {
                    applyConfig(config.copy(cols = config.cols - 1))
                }
            },
        )
        card.addView(dimContainer, dimLp)

        // Section 2: Random Start + Random Swap + Delay (2, 5, 10)
        val randContainer =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background =
                    GradientDrawable().apply {
                        setColor(Color.parseColor("#FF1D1D24"))
                        cornerRadius = dp(12).toFloat()
                        setStroke(dp(1), Color.parseColor("#26FFFFFF"))
                    }
            }
        val randLp =
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }

        // Row 2A: [✓] Random Start
        val startRow =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        randomStartCheckBox =
            TextView(context).apply {
                gravity = Gravity.CENTER
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setOnClickListener {
                    applyConfig(config.copy(randomStartEnabled = !config.randomStartEnabled))
                }
            }
        startRow.addView(
            randomStartCheckBox,
            LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                marginEnd = dp(10)
            },
        )
        val startLabel =
            TextView(context).apply {
                text = context.getString(R.string.grid_random_start_label)
                setTextColor(Color.WHITE)
                textSize = 15f
                setOnClickListener {
                    applyConfig(config.copy(randomStartEnabled = !config.randomStartEnabled))
                }
            }
        startRow.addView(startLabel)
        randContainer.addView(startRow)

        // Row 2B: [✓] Random Swap   Delay: [5s ▾]
        val swapRow =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        val swapRowLp =
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }

        swapCheckBox =
            TextView(context).apply {
                gravity = Gravity.CENTER
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setOnClickListener {
                    applyConfig(config.copy(randomSwapEnabled = !config.randomSwapEnabled))
                }
            }
        swapRow.addView(
            swapCheckBox,
            LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                marginEnd = dp(10)
            },
        )

        val swapLabel =
            TextView(context).apply {
                text = context.getString(R.string.grid_random_swap_label)
                setTextColor(Color.WHITE)
                textSize = 15f
                setOnClickListener {
                    applyConfig(config.copy(randomSwapEnabled = !config.randomSwapEnabled))
                }
            }
        swapRow.addView(
            swapLabel,
            LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
            },
        )

        delayLabel = createLabel(context.getString(R.string.grid_delay_label))
        swapRow.addView(delayLabel)

        delayButton =
            TextView(context).apply {
                textSize = 15f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setOnClickListener {
                    if (!config.randomSwapEnabled) return@setOnClickListener
                    val delays = GridConfig.ALLOWED_SWAP_DELAYS
                    val nextIdx = (delays.indexOf(config.swapDelaySec) + 1) % delays.size
                    applyConfig(config.copy(swapDelaySec = delays[nextIdx]))
                }
            }
        swapRow.addView(
            delayButton,
            LinearLayout.LayoutParams(dp(84), LayoutParams.WRAP_CONTENT),
        )
        randContainer.addView(swapRow, swapRowLp)
        card.addView(randContainer, randLp)

        // Footer: Exit Grid button
        val exitBtn =
            TextView(context).apply {
                text = context.getString(R.string.grid_exit_button)
                setTextColor(Color.WHITE)
                textSize = 15f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(12), dp(16), dp(12))
                background =
                    GradientDrawable().apply {
                        setColor(Color.parseColor("#FFB91C1C"))
                        cornerRadius = dp(12).toFloat()
                    }
                setOnClickListener { onExitGrid() }
            }
        val exitLp =
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(18)
            }
        card.addView(exitBtn, exitLp)

        val cardLp =
            LayoutParams(dp(580), LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                marginEnd = dp(40)
            }
        addView(card, cardLp)

        syncUi()
    }

    private fun applyConfig(updated: GridConfig) {
        config = updated.normalized()
        syncUi()
        onConfigChanged(config)
    }

    private fun styleCheckBox(
        box: TextView,
        checked: Boolean,
    ) {
        box.text = if (checked) "✓" else ""
        box.setTextColor(Color.WHITE)
        box.background =
            GradientDrawable().apply {
                setColor(
                    if (checked) {
                        Color.parseColor("#FF2563EB")
                    } else {
                        Color.parseColor("#FF2B2B34")
                    },
                )
                cornerRadius = dp(7).toFloat()
                setStroke(dp(1), Color.parseColor("#55FFFFFF"))
            }
    }

    private fun syncUi() {
        rowsValueText.text = config.rows.toString()
        colsValueText.text = config.cols.toString()

        styleCheckBox(randomStartCheckBox, config.randomStartEnabled)
        styleCheckBox(swapCheckBox, config.randomSwapEnabled)

        val swapOn = config.randomSwapEnabled
        delayLabel.alpha = if (swapOn) 1.0f else 0.38f
        delayButton.text = "${config.swapDelaySec}s ▾"
        delayButton.isEnabled = swapOn
        delayButton.isClickable = swapOn
        delayButton.alpha = if (swapOn) 1.0f else 0.38f
        delayButton.setTextColor(if (swapOn) Color.WHITE else Color.parseColor("#88FFFFFF"))
        delayButton.background =
            GradientDrawable().apply {
                setColor(if (swapOn) Color.parseColor("#FF0E0E12") else Color.parseColor("#FF16161B"))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor(if (swapOn) "#55FFFFFF" else "#26FFFFFF"))
            }
    }

    private fun createLabel(labelText: String): TextView =
        TextView(context).apply {
            text = labelText
            setTextColor(Color.parseColor("#E0FFFFFF"))
            textSize = 15f
            layoutParams =
                LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(8)
                }
        }

    private fun createValueBox(initial: String): TextView =
        TextView(context).apply {
            text = initial
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            background =
                GradientDrawable().apply {
                    setColor(Color.parseColor("#FF0E0E12"))
                    cornerRadius = dp(6).toFloat()
                    setStroke(dp(1), Color.parseColor("#66FFFFFF"))
                }
            layoutParams =
                LinearLayout.LayoutParams(dp(40), dp(38)).apply {
                    marginEnd = dp(4)
                }
        }

    private fun createStepperButton(
        symbol: String,
        onClick: () -> Unit,
    ): TextView =
        TextView(context).apply {
            text = symbol
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            background =
                GradientDrawable().apply {
                    setColor(Color.parseColor("#FF121218"))
                    cornerRadius = dp(6).toFloat()
                    setStroke(dp(1), Color.parseColor("#44FFFFFF"))
                }
            setOnClickListener { onClick() }
            layoutParams =
                LinearLayout.LayoutParams(dp(40), dp(38)).apply {
                    marginEnd = dp(4)
                }
        }

    private fun createSmallButton(
        label: String,
        onClick: () -> Unit,
    ): TextView =
        TextView(context).apply {
            text = label
            setTextColor(Color.parseColor("#CCFFFFFF"))
            textSize = 16f
            gravity = Gravity.CENTER
            background =
                GradientDrawable().apply {
                    setColor(Color.parseColor("#26FFFFFF"))
                    cornerRadius = dp(10).toFloat()
                }
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
