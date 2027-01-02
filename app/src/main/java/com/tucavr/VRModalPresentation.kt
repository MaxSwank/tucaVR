package com.tucavr

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.tucavr.designsystem.CompactDebugStatsView
import com.tucavr.designsystem.ConfirmDeleteModal
import com.tucavr.designsystem.DebugStatsModal
import com.tucavr.designsystem.PassthroughSettingsModal
import com.tucavr.designsystem.ResumePromptModal
import com.tucavr.history.PlaybackHistory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Apresentação dedicada para o 3º Quad 3D no OpenXR (painel modal frontal flutuante).
 *
 * Desacoplada do painel esquerdo (`VRPresentation`) e do painel inferior (`VRControlsPresentation`).
 * Permite exibir qualquer diálogo ou modal frontal (ex.: seleção de formato de tela 3D ou Estatísticas Técnicas)
 * flutuando diretamente na linha de visão do usuário com transparência completa externa.
 */
class VRModalPresentation(
    private val activity: VRActivity,
    display: Display,
) : Presentation(activity, display) {
    private val uiContext: Context = activity.languageStore.createPresentationUiContext(super.getContext())

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var rootContainer: FrameLayout
    private var currentModalView: View? = null
    private var currentDebugStatsModal: DebugStatsModal? = null
    private var currentCompactStatsView: CompactDebugStatsView? = null
    private var currentSpeedBadgeView: View? = null
    private var speedBadgeHideJob: kotlinx.coroutines.Job? = null
    private var lastStatsWire: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        rootContainer =
            FrameLayout(uiContext).apply {
                layoutParams =
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                setBackgroundColor(Color.TRANSPARENT)
            }

        setContentView(rootContainer)
        window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
    }

    /**
     * Returns true when a modal view is currently mounted inside [rootContainer].
     * Unlike [isShowing], this reflects actual modal visibility because the Presentation
     * stays shown for the lifetime of its VirtualDisplay.
     */
    fun hasActiveModal(): Boolean {
        return currentModalView != null || (::rootContainer.isInitialized && rootContainer.childCount > 0)
    }

    /**
     * Exibe uma view modal genérica no container frontal.
     */
    fun showModal(view: View) {
        if (view !== currentDebugStatsModal) {
            currentDebugStatsModal = null
        }
        if (view !== currentCompactStatsView) {
            currentCompactStatsView = null
        }
        rootContainer.removeAllViews()
        rootContainer.addView(
            view,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            ),
        )
        currentModalView = view
        rootContainer.visibility = View.VISIBLE
        rootContainer.requestLayout()
        rootContainer.invalidate()
        activity.nativeShowModalPanel()
    }

    /**
     * Fecha o modal ativo e limpa a superfície.
     */
    fun dismissModal() {
        speedBadgeHideJob?.cancel()
        speedBadgeHideJob = null
        currentSpeedBadgeView = null
        if (!hasActiveModal()) return
        if (::rootContainer.isInitialized) {
            rootContainer.removeAllViews()
            rootContainer.setBackgroundColor(Color.TRANSPARENT)
        }
        currentModalView = null
        currentDebugStatsModal = null
        currentCompactStatsView = null
        activity.nativeHideModalPanel()
    }

    /**
     * Displays a brief floating speed badge (speed icon + e.g. "1.25x") over the video for 1.5s
     * when playback speed changes via controller gesture or menu, then auto-hides.
     */
    fun showSpeedBadge(speed: Float) {
        if (!::rootContainer.isInitialized) return
        // Do not clobber an active interactive modal (like Delete Confirm or Debug Stats).
        if (hasActiveModal() && currentModalView !== currentSpeedBadgeView) return

        speedBadgeHideJob?.cancel()

        val pill =
            android.widget.LinearLayout(uiContext).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val padH = com.tucavr.designsystem.VoidTheme.dpToPx(uiContext, 32f)
                val padV = com.tucavr.designsystem.VoidTheme.dpToPx(uiContext, 18f)
                setPadding(padH, padV, padH, padV)
                background =
                    android.graphics.drawable.GradientDrawable().apply {
                        setColor(Color.argb(225, 22, 22, 24))
                        cornerRadius = com.tucavr.designsystem.VoidTheme.dp(uiContext, 36f)
                        setStroke(
                            com.tucavr.designsystem.VoidTheme.dpToPx(uiContext, 2.5f),
                            com.tucavr.designsystem.VoidTheme.colorAccent,
                        )
                    }
                layoutParams =
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER,
                    )
            }

        val icon =
            android.widget.ImageView(uiContext).apply {
                setImageResource(R.drawable.speed)
                setColorFilter(com.tucavr.designsystem.VoidTheme.colorAccent)
                val sz = com.tucavr.designsystem.VoidTheme.dpToPx(uiContext, 40f)
                layoutParams =
                    android.widget.LinearLayout.LayoutParams(sz, sz).apply {
                        rightMargin = com.tucavr.designsystem.VoidTheme.dpToPx(uiContext, 16f)
                    }
            }
        pill.addView(icon)

        val formatted =
            if (speed == speed.toInt().toFloat()) {
                "${speed.toInt()}.0x"
            } else {
                "${speed}x"
            }
        val label =
            android.widget.TextView(uiContext).apply {
                text = formatted
                typeface = com.tucavr.designsystem.VoidTheme.typefaceMono
                textSize = 36f
                setTextColor(Color.WHITE)
            }
        pill.addView(label)

        val wrapper =
            FrameLayout(uiContext).apply {
                setBackgroundColor(Color.TRANSPARENT)
                addView(pill)
            }

        currentSpeedBadgeView = wrapper
        showModal(wrapper)

        speedBadgeHideJob =
            scope.launch {
                delay(1500L)
                if (currentModalView === wrapper) {
                    dismissModal()
                }
            }
    }

    /**
     * Prepara e exibe o card de estatísticas técnicas compacto acoplado ([CompactDebugStatsView]).
     */
    fun showCompactDebugStats() {
        val view =
            CompactDebugStatsView(
                context = uiContext,
                onDismiss = {
                    dismissModal()
                    activity.onCompactStatsDismissed()
                },
            )
        currentCompactStatsView = view
        showModal(view)

        lastStatsWire?.let { wire ->
            view.updateStats(
                text = wire,
                meta = activity.currentMediaMetadata,
                source = activity.currentPlaybackSource,
                isCharging = activity.isBatteryCharging(),
                batteryPercent = activity.getBatteryPercent(),
                isDebuggable = activity.isDebuggable,
            )
        }
    }

    /**
     * Prepara e exibe o modal de estatísticas técnicas ([DebugStatsModal]).
     */
    fun showDebugStatsModal() {
        val modal =
            DebugStatsModal(
                context = uiContext,
                onDismiss = { dismissModal() },
            )
        currentDebugStatsModal = modal
        showModal(modal)

        lastStatsWire?.let { wire ->
            modal.updateStats(
                text = wire,
                meta = activity.currentMediaMetadata,
                source = activity.currentPlaybackSource,
                isCharging = activity.isBatteryCharging(),
                batteryPercent = activity.getBatteryPercent(),
                isDebuggable = activity.isDebuggable,
            )
        }
    }

    /**
     * Atualiza as estatísticas no modal se estiver ativo.
     */
    fun updateDebugStats(text: String) {
        lastStatsWire = text
        val batteryPct = activity.getBatteryPercent()
        val isCharging = activity.isBatteryCharging()

        currentDebugStatsModal?.updateStats(
            text = text,
            meta = activity.currentMediaMetadata,
            source = activity.currentPlaybackSource,
            isCharging = isCharging,
            batteryPercent = batteryPct,
            isDebuggable = activity.isDebuggable,
        )

        currentCompactStatsView?.updateStats(
            text = text,
            meta = activity.currentMediaMetadata,
            source = activity.currentPlaybackSource,
            isCharging = isCharging,
            batteryPercent = batteryPct,
            isDebuggable = activity.isDebuggable,
        )
    }

    /**
     * Prepara e exibe o modal de prompt de retomada ([ResumePromptModal]).
     */
    fun showResumePromptModal(
        entry: PlaybackHistory,
        onResume: () -> Unit,
        onRestart: () -> Unit,
    ) {
        val modal =
            ResumePromptModal(
                context = uiContext,
                entry = entry,
                onResume = {
                    dismissModal()
                    onResume()
                },
                onRestart = {
                    dismissModal()
                    onRestart()
                },
                onDismiss = { dismissModal() },
            )
        showModal(modal)
    }

    /**
     * Prepara e exibe o modal de confirmação de exclusão ([ConfirmDeleteModal]).
     */
    fun showConfirmDeleteModal(
        title: String,
        message: String,
        confirmText: String = uiContext.getString(R.string.network_delete_server_confirm),
        cancelText: String = uiContext.getString(R.string.network_delete_server_cancel),
        onCancel: () -> Unit = {},
        onConfirm: () -> Unit,
    ) {
        val modal =
            ConfirmDeleteModal(
                context = uiContext,
                title = title,
                message = message,
                confirmText = confirmText,
                cancelText = cancelText,
                onConfirm = {
                    dismissModal()
                    onConfirm()
                },
                onDismiss = {
                    dismissModal()
                    onCancel()
                },
            )
        showModal(modal)
    }

    /**
     * Displays the Color & Picture picker modal centered on the modal quad so the user can
     * configure their global Default Color setting (used for videos without a saved color profile).
     */
    fun showDefaultColorModal() {
        val current = FeatureFlags.getDefaultColorSettings(uiContext)
        val modal =
            com.tucavr.designsystem.ColorAdjustModal(
                context = uiContext,
                initialBrightness = current.brightness,
                initialContrast = current.contrast,
                initialSaturation = current.saturation,
                initialShadows = current.shadows,
                initialTintHue = current.tintHue,
                initialTintStrength = current.tintStrength,
                onChanged = { b, c, s, sh, h, t ->
                    FeatureFlags.setDefaultColorSettings(uiContext, b, c, s, sh, h, t)
                    activity.onDefaultColorSettingsChanged(b, c, s, sh, h, t)
                },
                onReset = {
                    FeatureFlags.setDefaultColorSettings(uiContext, 0.0f, 1.0f, 1.0f, 0.0f, 0.0f, 0.0f)
                    activity.onDefaultColorSettingsChanged(0.0f, 1.0f, 1.0f, 0.0f, 0.0f, 0.0f)
                },
                onToggleOriginal = { showOriginal ->
                    activity.previewOriginalColors(showOriginal)
                },
                onDismiss = {
                    activity.hideNativeKeyboard()
                    dismissModal()
                },
                initialPresets = activity.colorPresetStore.list(),
                onSavePreset = { preset -> activity.colorPresetStore.save(preset) },
                onDeletePreset = { name -> activity.colorPresetStore.delete(name) },
                onShowKeyboard = { binding -> activity.showNativeKeyboardFor(binding) },
                onHideKeyboard = { activity.hideNativeKeyboard() },
                centerPanel = true,
            )
        showModal(modal)
    }

    /**
     * Prepara e exibe o modal de configurações e estilo do Passthrough ([PassthroughSettingsModal]).
     */
    fun showPassthroughSettingsModal() {
        val isEnabled = activity.isEffectivePassthroughEnabled()
        val opacity = FeatureFlags.getPassthroughOpacity(uiContext)
        val isEdgeEnabled = FeatureFlags.getPassthroughEdgeRendering(uiContext)
        val isChromaEnabled = FeatureFlags.isEnabled(uiContext, FeatureFlags.Flag.CHROMA_KEY)
        val chromaColor = activity.getEffectiveChromaKeyColor()
        val chromaSimilarity = activity.getEffectiveChromaKeySimilarity()
        val chromaSmoothness = activity.getEffectiveChromaKeySmoothness()
        val chromaMinSaturation = activity.getEffectiveChromaKeyMinSaturation()
        val chromaLumaWeight = activity.getEffectiveChromaKeyLumaWeight()
        val chromaDespill = activity.getEffectiveChromaKeyDespill()

        val currentMaskMode = activity.nativeGetChromaKeyMode()
        val isDetectedAlpha = activity.isCurrentVideoPackedAlpha()
        val packedAlphaOpacity = FeatureFlags.getPackedAlphaOpacityMultiplier(uiContext)
        val packedAlphaCutoff = FeatureFlags.getPackedAlphaCutoff(uiContext)
        val packedAlphaChoke = FeatureFlags.getPackedAlphaChoke(uiContext)
        val packedAlphaFalloff = FeatureFlags.getPackedAlphaFalloff(uiContext)

        val modal =
            PassthroughSettingsModal(
                context = uiContext,
                isPassthroughEnabled = isEnabled,
                currentOpacity = opacity,
                isEdgeRenderingEnabled = isEdgeEnabled,
                currentMaskMode = currentMaskMode,
                isDetectedPackedAlpha = isDetectedAlpha,
                isChromaKeyEnabled = isChromaEnabled,
                currentChromaColor = chromaColor,
                currentChromaSimilarity = chromaSimilarity,
                currentChromaSmoothness = chromaSmoothness,
                currentChromaMinSaturation = chromaMinSaturation,
                currentChromaLumaWeight = chromaLumaWeight,
                currentChromaDespill = chromaDespill,
                currentPackedAlphaOpacityMultiplier = packedAlphaOpacity,
                currentPackedAlphaCutoff = packedAlphaCutoff,
                currentPackedAlphaChoke = packedAlphaChoke,
                currentPackedAlphaFalloff = packedAlphaFalloff,
                onTogglePassthrough = { enabled ->
                    activity.setPassthroughEnabled(enabled)
                },
                onOpacityChanged = { newOpacity ->
                    FeatureFlags.setPassthroughOpacity(uiContext, newOpacity)
                    activity.nativeSetPassthroughStyle(newOpacity, FeatureFlags.getPassthroughEdgeRendering(uiContext))
                },
                onEdgeRenderingChanged = { edgeEnabled ->
                    FeatureFlags.setPassthroughEdgeRendering(uiContext, edgeEnabled)
                    activity.nativeSetPassthroughStyle(FeatureFlags.getPassthroughOpacity(uiContext), edgeEnabled)
                },
                onMaskModeChanged = { mode ->
                    FeatureFlags.setPassthroughMaskMode(uiContext, mode)
                    activity.onVideoPassthroughMaskModeChanged(mode)
                },
                onToggleChromaKey = { enabled ->
                    FeatureFlags.setEnabled(uiContext, FeatureFlags.Flag.CHROMA_KEY, enabled)
                    activity.nativeSetChromaKeyEnabled(enabled)
                },
                onChromaColorChanged = { color ->
                    activity.onVideoChromaColorChanged(color)
                },
                onChromaSimilarityChanged = { sim ->
                    activity.onVideoChromaSimilarityChanged(sim)
                },
                onChromaSmoothnessChanged = { smooth ->
                    activity.onVideoChromaSmoothnessChanged(smooth)
                },
                onChromaMinSaturationChanged = { minSat ->
                    activity.onVideoChromaMinSaturationChanged(minSat)
                },
                onChromaLumaWeightChanged = { lumaWeight ->
                    activity.onVideoChromaLumaWeightChanged(lumaWeight)
                },
                onChromaDespillChanged = { despill ->
                    activity.onVideoChromaDespillChanged(despill)
                },
                onPackedAlphaOpacityChanged = { mult ->
                    FeatureFlags.setPackedAlphaOpacityMultiplier(uiContext, mult)
                    if (activity.nativeGetChromaKeyMode() == 2) {
                        activity.nativeSetChromaKeySimilarity(mult)
                    }
                },
                onPackedAlphaCutoffChanged = { cutoff ->
                    FeatureFlags.setPackedAlphaCutoff(uiContext, cutoff)
                    if (activity.nativeGetChromaKeyMode() == 2) {
                        activity.nativeSetChromaKeySmoothness(cutoff)
                    }
                },
                onPackedAlphaChokeChanged = { choke ->
                    FeatureFlags.setPackedAlphaChoke(uiContext, choke)
                    if (activity.nativeGetChromaKeyMode() == 2) {
                        activity.nativeSetChromaKeyColor(choke)
                    }
                },
                onPackedAlphaFalloffChanged = { falloff ->
                    FeatureFlags.setPackedAlphaFalloff(uiContext, falloff)
                    activity.nativeSetPackedAlphaFalloff(falloff)
                },
                onAutoDetectChroma = { callback ->
                    activity.detectCurrentVideoChromaKey(callback)
                },
                onResetScreenPosition = {
                    activity.resetScreenPosition()
                },
                onDismiss = { dismissModal() },
            )
        showModal(modal)
    }

    /**
     * Prepara e exibe o modal de fila de reprodução e playlists ([PlaylistModal]).
     */
    fun showPlaylistModal(
        queueManager: com.tucavr.playlist.PlaylistQueueManager,
        onPlayIndex: (Int) -> Unit,
    ) {
        val modal =
            com.tucavr.designsystem.PlaylistModal(
                context = uiContext,
                queueManager = queueManager,
                onPlayIndex = onPlayIndex,
                onDismiss = { dismissModal() },
            )
        showModal(modal)
    }

    /**
     * Prepara e exibe o modal de seleção de Ambientes Virtuais 3D ([com.tucavr.designsystem.EnvironmentSelectorModal]).
     */
    fun showEnvironmentSelectorModal() {
        val activeEnv = activity.environmentStore.getActiveEnvironment()
        val modal =
            com.tucavr.designsystem.EnvironmentSelectorModal(
                context = uiContext,
                activeEnvironmentId = activeEnv,
                onEnvironmentSelected = { envId ->
                    activity.setVirtualEnvironment(envId)
                },
                onResetAnchor = {
                    activity.resetScreenPosition()
                },
                onImportEnvironment = {
                    VRActivity.openEnvironmentFilePicker(activity)
                },
                onDismiss = { dismissModal() },
            )
        showModal(modal)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        scope.cancel()
    }

    /**
     * Rola a View rolável ativa dentro do modal frontal.
     */
    fun dispatchScroll(
        x: Float,
        y: Float,
        scrollDeltaY: Float,
    ) {
        if (!::rootContainer.isInitialized) return
        val pixelX = x * VRActivity.MODAL_DISPLAY_WIDTH
        val pixelY = y * VRActivity.MODAL_DISPLAY_HEIGHT
        val target = findScrollableViewAt(rootContainer, pixelX, pixelY) ?: findAnyScrollableView(rootContainer)
        target?.scrollBy(0, scrollDeltaY.toInt())
    }

    private fun findScrollableViewAt(
        parent: View,
        x: Float,
        y: Float,
    ): View? {
        if (!parent.isShown) return null
        val location = IntArray(2)
        parent.getLocationOnScreen(location)
        val left = location[0].toFloat()
        val top = location[1].toFloat()
        val right = left + parent.width
        val bottom = top + parent.height

        if (x !in left..right || y !in top..bottom) {
            return null
        }

        if (parent is ViewGroup) {
            for (i in parent.childCount - 1 downTo 0) {
                val child = parent.getChildAt(i)
                val scrollable = findScrollableViewAt(child, x, y)
                if (scrollable != null) return scrollable
            }
        }

        val isScrollableType =
            parent is android.widget.ScrollView ||
                parent is androidx.recyclerview.widget.RecyclerView
        if (isScrollableType || parent.canScrollVertically(1) || parent.canScrollVertically(-1)) {
            return parent
        }
        return null
    }

    private fun findAnyScrollableView(parent: View): View? {
        if (!parent.isShown) return null
        if (parent is android.widget.ScrollView || parent is androidx.recyclerview.widget.RecyclerView) {
            return parent
        }
        if (parent is ViewGroup) {
            for (i in 0 until parent.childCount) {
                val found = findAnyScrollableView(parent.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }
}
