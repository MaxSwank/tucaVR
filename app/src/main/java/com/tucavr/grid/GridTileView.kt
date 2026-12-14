package com.tucavr.grid

import android.content.Context
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultAllocator
import com.tucavr.R

/**
 * Single tile in Grid Mode with double-buffered [TextureView]s so incoming videos are completely
 * preloaded and first-frame-rendered in the background before swapping into view.
 */
@OptIn(UnstableApi::class)
class GridTileView(
    context: Context,
    private val onReleaseProxyUrl: (String) -> Unit,
    private val onTileHovered: () -> Unit = {},
    private val onTileDoubleClick: () -> Unit = {},
    private val onTileFailed: () -> Unit = {},
) : FrameLayout(context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastTapDownMs = 0L

    private val surfaceA = TextureView(context)
    private val surfaceB = TextureView(context)
    private val statusBadge =
        TextView(context).apply {
            setTextColor(Color.parseColor("#CCFFFFFF"))
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setPadding(16, 8, 16, 8)
            setBackgroundColor(Color.parseColor("#88000000"))
            visibility = View.GONE
        }

    private var activeSlot: SlotState? = null
    private var standbySlot: SlotState? = null
    private var activeIsA = true
    private var generation = 0L

    private data class SlotState(
        val generation: Long,
        val textureView: TextureView,
        val player: ExoPlayer,
        val proxyUrl: String?,
        val randomStart: Boolean,
        var videoWidth: Int = 0,
        var videoHeight: Int = 0,
        var randomSeekDone: Boolean = false,
        var pendingSeekTargetMs: Long = 0L,
        var firstFrameRendered: Boolean = false,
        var swappedIn: Boolean = false,
        var timeoutRunnable: Runnable? = null,
    )

    init {
        setBackgroundColor(Color.parseColor("#0A0A0D"))
        isClickable = true
        isFocusable = false

        val match = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        surfaceA.alpha = 0f
        surfaceB.alpha = 0f
        addView(surfaceA, match)
        addView(surfaceB, match)

        val badgeLp =
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER
            }
        addView(statusBadge, badgeLp)

        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            activeSlot?.let { applyCenterCrop(it) }
            standbySlot?.let { applyCenterCrop(it) }
        }
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_HOVER_ENTER ||
            event.actionMasked == MotionEvent.ACTION_HOVER_MOVE
        ) {
            onTileHovered()
        }
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            onTileHovered()
            val now = SystemClock.uptimeMillis()
            if (now - lastTapDownMs in DOUBLE_TAP_MIN_MS..DOUBLE_TAP_MAX_MS) {
                lastTapDownMs = 0L
                onTileDoubleClick()
            } else {
                lastTapDownMs = now
            }
            return true
        }
        return super.onTouchEvent(event)
    }

    /**
     * Seeks the currently playing video in this tile by [deltaMs] (clamped to `[0, duration]`).
     */
    fun seekBy(deltaMs: Long) {
        val player = activeSlot?.player ?: return
        val dur = player.duration
        val target =
            if (dur != C.TIME_UNSET && dur > 0L) {
                (player.currentPosition + deltaMs).coerceIn(0L, dur)
            } else {
                (player.currentPosition + deltaMs).coerceAtLeast(0L)
            }
        player.seekTo(target)
    }

    /**
     * Loads [mediaUri] into a hidden standby [ExoPlayer] + [TextureView], seeks to a random start
     * offset once metadata is ready, and only swaps it into view after the first video frame is
     * rendered (so swaps never flash black).
     */
    fun prepareAndSwap(
        mediaUri: Uri,
        proxyUrl: String?,
        randomStart: Boolean = true,
        preferSoftwareDecoder: Boolean = false,
        onSwapComplete: (Boolean) -> Unit = {},
    ) {
        cancelStandby()

        val gen = ++generation
        val targetSurface = if (activeSlot == null) surfaceA else if (activeIsA) surfaceB else surfaceA
        val targetIsA = (targetSurface === surfaceA)

        if (activeSlot == null) {
            statusBadge.text = context.getString(R.string.grid_tile_loading)
            statusBadge.visibility = View.VISIBLE
            statusBadge.bringToFront()
        }

        // Strict 2.5 MB per-tile buffer cap so up to 16 simultaneous tiles (4x4) + 1 standby swap
        // use ~42 MB total instead of exhausting the Android Java heap (OOM).
        val loadControl =
            DefaultLoadControl.Builder()
                .setAllocator(DefaultAllocator(true, 32 * 1024))
                .setBufferDurationsMs(
                    /* minBufferMs = */ 1000,
                    /* maxBufferMs = */ 2500,
                    /* bufferForPlaybackMs = */ 300,
                    /* bufferForPlaybackAfterRebufferMs = */ 600,
                )
                .setTargetBufferBytes(2_560 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
                .build()

        // Disable audio and subtitle tracks completely — grid tiles are always muted, so this
        // avoids allocating 9 unnecessary audio decoders and audio sample buffers.
        val trackSelector =
            DefaultTrackSelector(context).apply {
                setParameters(
                    buildUponParameters()
                        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true),
                )
            }

        // Prefer low-latency hardware decoders (e.g. c2.qti.av1.decoder.low_latency) which allocate
        // fewer DMA output buffers per stream than the standard 23-buffer decoder; for tiles 7..16
        // also prefer software decoders when the OS provides one (e.g. H.264/HEVC).
        val renderersFactory =
            DefaultRenderersFactory(context)
                .setEnableDecoderFallback(true)
                .apply {
                    setMediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                        val all =
                            MediaCodecSelector.DEFAULT.getDecoderInfos(
                                mimeType,
                                requiresSecureDecoder,
                                requiresTunnelingDecoder,
                            )
                        val lowLatency = all.filter { it.name.contains("low_latency", ignoreCase = true) }
                        val sw = all.filter { it.softwareOnly }
                        val rest = all.filter { it !in lowLatency && it !in sw }
                        if (preferSoftwareDecoder && sw.isNotEmpty()) {
                            sw + lowLatency + rest
                        } else if (lowLatency.isNotEmpty()) {
                            lowLatency + sw + rest
                        } else {
                            all
                        }
                    }
                }

        val player =
            try {
                ExoPlayer.Builder(context, renderersFactory)
                    .setLoadControl(loadControl)
                    .setTrackSelector(trackSelector)
                    .build()
            } catch (t: Throwable) {
                Log.w(TAG, "ExoPlayer creation failed: ${t.message}")
                if (proxyUrl != null) onReleaseProxyUrl(proxyUrl)
                if (activeSlot == null) showErrorBadge()
                onSwapComplete(false)
                return
            }

        player.volume = 0f
        player.repeatMode = Player.REPEAT_MODE_ONE
        player.videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT
        // Keyframe-aligned seeking makes random-start jumps instant (~50ms) even on 4K/AV1 streams.
        player.setSeekParameters(SeekParameters.PREVIOUS_SYNC)
        player.setVideoTextureView(targetSurface)

        val slot =
            SlotState(
                generation = gen,
                textureView = targetSurface,
                player = player,
                proxyUrl = proxyUrl,
                randomStart = randomStart,
            )
        standbySlot = slot

        // Safety timeout so a stalled/unplayable stream never leaves a standby decoder leaked.
        val timeoutRunnable =
            Runnable {
                if (standbySlot === slot && !slot.swappedIn) {
                    if (player.playbackState == Player.STATE_READY) {
                        commitStandbySwap(slot, targetIsA, onSwapComplete)
                    } else {
                        Log.w(TAG, "Standby preload timed out for $mediaUri")
                        cancelStandby()
                        if (activeSlot == null) showErrorBadge()
                        onSwapComplete(false)
                    }
                }
            }
        slot.timeoutRunnable = timeoutRunnable
        mainHandler.postDelayed(timeoutRunnable, PRELOAD_TIMEOUT_MS)

        player.addListener(
            object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (slot.generation != generation && activeSlot !== slot) return
                    slot.videoWidth = videoSize.width
                    slot.videoHeight = videoSize.height
                    applyCenterCrop(slot)
                }

                private fun tryApplyRandomStart() {
                    if (standbySlot !== slot || slot.swappedIn || slot.randomSeekDone) return
                    if (!slot.randomStart) {
                        slot.randomSeekDone = true
                        return
                    }
                    val durationMs = player.duration
                    if (durationMs != C.TIME_UNSET && durationMs >= 5_000L) {
                        slot.randomSeekDone = true
                        val startMs = GridSlotAssigner.computeRandomStartMs(durationMs)
                        if (startMs > 0L) {
                            slot.pendingSeekTargetMs = startMs
                            Log.i(TAG, "Grid random start: duration=${durationMs}ms -> seeking to ${startMs}ms")
                            player.seekTo(startMs)
                        }
                    }
                }

                override fun onTimelineChanged(
                    timeline: Timeline,
                    reason: Int,
                ) {
                    tryApplyRandomStart()
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (standbySlot !== slot || slot.swappedIn) return
                    if (playbackState == Player.STATE_READY) {
                        tryApplyRandomStart()
                        val seekDoneOrNone =
                            slot.pendingSeekTargetMs == 0L ||
                                player.currentPosition >= (slot.pendingSeekTargetMs - 3_000L).coerceAtLeast(1_000L)
                        if (slot.firstFrameRendered && seekDoneOrNone) {
                            commitStandbySwap(slot, targetIsA, onSwapComplete)
                        }
                    }
                }

                override fun onRenderedFirstFrame() {
                    if (standbySlot !== slot || slot.swappedIn) return
                    slot.firstFrameRendered = true
                    tryApplyRandomStart()
                    val seekDoneOrNone =
                        slot.pendingSeekTargetMs == 0L ||
                            player.currentPosition >= (slot.pendingSeekTargetMs - 3_000L).coerceAtLeast(1_000L)
                    if (seekDoneOrNone && player.playbackState == Player.STATE_READY) {
                        commitStandbySwap(slot, targetIsA, onSwapComplete)
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    Log.w(TAG, "Tile player error (${error.errorCodeName}): ${error.message}")
                    if (standbySlot === slot) {
                        cancelStandby()
                        if (activeSlot == null) {
                            showErrorBadge(error.errorCodeName)
                            onTileFailed()
                        }
                        onSwapComplete(false)
                    } else if (activeSlot === slot) {
                        activeSlot = null
                        releaseSlot(slot)
                        showErrorBadge(error.errorCodeName)
                        onTileFailed()
                    }
                }
            },
        )

        targetSurface.alpha = 0f
        player.setMediaItem(MediaItem.fromUri(mediaUri))
        player.playWhenReady = true
        player.prepare()
    }

    private fun commitStandbySwap(
        slot: SlotState,
        targetIsA: Boolean,
        onSwapComplete: (Boolean) -> Unit,
    ) {
        if (slot.swappedIn) return
        slot.swappedIn = true
        slot.timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        slot.timeoutRunnable = null

        val previous = activeSlot
        activeSlot = slot
        standbySlot = null
        activeIsA = targetIsA

        applyCenterCrop(slot)
        slot.textureView.alpha = 1f
        slot.textureView.bringToFront()
        statusBadge.visibility = View.GONE

        if (previous != null) {
            previous.textureView.alpha = 0f
            releaseSlot(previous)
        }
        onSwapComplete(true)
    }

    private fun showErrorBadge(codeName: String? = null) {
        val isDecoderErr = codeName == null || codeName.contains("DECODER") || codeName.contains("DECODING")
        statusBadge.text =
            if (isDecoderErr) {
                context.getString(R.string.grid_tile_decoder_limit)
            } else {
                codeName.removePrefix("ERROR_CODE_")
            }
        statusBadge.visibility = View.VISIBLE
        statusBadge.bringToFront()
    }

    private fun cancelStandby() {
        val standby = standbySlot ?: return
        standbySlot = null
        releaseSlot(standby)
    }

    private fun releaseSlot(slot: SlotState) {
        slot.timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        slot.timeoutRunnable = null
        try {
            slot.player.clearVideoTextureView(slot.textureView)
            slot.player.stop()
            slot.player.release()
        } catch (t: Throwable) {
            Log.w(TAG, "Error releasing tile ExoPlayer: ${t.message}")
        }
        if (slot.proxyUrl != null) {
            onReleaseProxyUrl(slot.proxyUrl)
        }
    }

    private fun applyCenterCrop(slot: SlotState) {
        // Fit-inside (aspect-preserving, never stretches or crops) so every video maintains its
        // exact native aspect ratio regardless of tile dimensions or video orientation.
        val viewW = width.toFloat()
        val viewH = height.toFloat()
        val vidW = slot.videoWidth.toFloat()
        val vidH = slot.videoHeight.toFloat()
        if (viewW <= 0f || viewH <= 0f || vidW <= 0f || vidH <= 0f) return

        val viewAspect = viewW / viewH
        val vidAspect = vidW / vidH
        val scaleX: Float
        val scaleY: Float
        if (vidAspect > viewAspect) {
            // Video is wider than tile: fit width, shrink height to preserve aspect ratio.
            scaleX = 1f
            scaleY = viewAspect / vidAspect
        } else {
            // Video is taller than tile: fit height, shrink width to preserve aspect ratio.
            scaleX = vidAspect / viewAspect
            scaleY = 1f
        }
        val matrix = Matrix()
        matrix.setScale(scaleX, scaleY, viewW / 2f, viewH / 2f)
        slot.textureView.setTransform(matrix)
    }

    fun release() {
        generation++
        cancelStandby()
        activeSlot?.let {
            activeSlot = null
            releaseSlot(it)
        }
        surfaceA.alpha = 0f
        surfaceB.alpha = 0f
        statusBadge.visibility = View.GONE
    }

    companion object {
        private const val TAG = "GridTileView"
        private const val PRELOAD_TIMEOUT_MS = 10_000L
        private const val DOUBLE_TAP_MIN_MS = 40L
        private const val DOUBLE_TAP_MAX_MS = 650L
    }
}
