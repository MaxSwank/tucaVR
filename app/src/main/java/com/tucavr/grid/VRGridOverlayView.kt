package com.tucavr.grid

import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.util.Log
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.tucavr.VRActivity
import com.tucavr.download.toDownloadInternalUri
import com.tucavr.filebrowser.UsbOtgManager
import com.tucavr.navigation.PlaybackSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Full-bleed 1920x1080 overlay inside [com.tucavr.VRPresentation] that renders a 1x1..3x3 grid of
 * simultaneous muted videos with staggered startup, double-click tile swap, hovered-tile seek, and
 * preloaded random-swap support.
 */
class VRGridOverlayView(
    context: Context,
    private val activity: VRActivity,
) : FrameLayout(context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val gridContainer =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }

    private var sources: List<PlaybackSource> = emptyList()
    private var config: GridConfig = GridConfig()
    private var tiles: MutableList<GridTileView> = mutableListOf()
    private var slotVideoIndices: MutableList<Int> = mutableListOf()
    private var slotRetryCounts: MutableList<Int> = mutableListOf()
    private val swapSlotDeck = GridSlotDeck()
    private var hoveredSlotIndex: Int = -1
    private var startupJob: Job? = null
    private var swapJob: Job? = null
    private var swapInFlight: Boolean = false

    init {
        // Transparent outer canvas so non-square grids (e.g. 2x3 or 3x2) shrink the visible
        // grid frame tightly around the 16:9 tiles without floating black bars in VR space.
        setBackgroundColor(Color.TRANSPARENT)
        isClickable = false
        isFocusable = false
        addView(
            gridContainer,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply {
                gravity = Gravity.CENTER
            },
        )
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyAspectFittedGridBounds()
        }
    }

    fun startGrid(
        folderSources: List<PlaybackSource>,
        initialConfig: GridConfig,
    ) {
        stopGrid()
        sources = folderSources
        config = initialConfig.normalized()
        if (sources.isEmpty()) {
            Log.w(TAG, "startGrid called with empty sources")
            return
        }
        rebuildGridLayoutAndLaunch()
        restartRandomSwapLoop()
    }

    fun updateConfig(newConfig: GridConfig) {
        val normalized = newConfig.normalized()
        val dimensionsChanged = normalized.rows != config.rows || normalized.cols != config.cols
        val swapChanged =
            normalized.randomSwapEnabled != config.randomSwapEnabled ||
                normalized.swapDelaySec != config.swapDelaySec
        config = normalized

        if (dimensionsChanged && sources.isNotEmpty()) {
            rebuildGridLayoutAndLaunch()
        }
        if (swapChanged || dimensionsChanged) {
            restartRandomSwapLoop()
        }
    }

    fun stopGrid() {
        startupJob?.cancel()
        startupJob = null
        swapJob?.cancel()
        swapJob = null
        swapInFlight = false
        swapSlotDeck.reset(0)
        hoveredSlotIndex = -1

        tiles.forEach { it.release() }
        tiles.clear()
        slotVideoIndices.clear()
        slotRetryCounts.clear()
        gridContainer.removeAllViews()

        // Drop all Rust loopback proxy streams immediately so remote SMB/FTP/SFTP handles close.
        scope.launch(Dispatchers.IO) {
            activity.nativeGridProxyClearAll()
        }
    }

    /**
     * Seeks the currently hovered video tile forward or backward by [deltaMs].
     */
    fun seekHoveredTileBy(deltaMs: Long) {
        val idx = hoveredSlotIndex
        if (idx !in tiles.indices) return
        tiles[idx].seekBy(deltaMs)
    }

    /**
     * Immediately preloads and swaps a new random video into [slotIndex] (triggered by double-click).
     */
    fun swapTileNow(slotIndex: Int) {
        if (slotIndex !in tiles.indices || sources.size < 2) return
        val currentVideo = slotVideoIndices.getOrNull(slotIndex) ?: -1
        val activeSet = slotVideoIndices.toSet()
        val unused = (sources.indices).filter { it !in activeSet }
        val pool =
            if (unused.isNotEmpty()) {
                unused
            } else {
                (sources.indices).filter { it != currentVideo }
            }
        if (pool.isEmpty()) return
        val nextVideoIdx = pool.random()
        val tile = tiles[slotIndex]
        val nextSource = sources[nextVideoIdx]

        scope.launch {
            val resolved = resolvePlayableUri(nextSource) ?: return@launch
            if (!isActive || slotIndex !in tiles.indices || tiles[slotIndex] !== tile) {
                resolved.second?.let { proxy ->
                    withContext(Dispatchers.IO) { activity.nativeGridProxyUnregister(proxy) }
                }
                return@launch
            }
            tile.prepareAndSwap(
                resolved.first,
                resolved.second,
                randomStart = config.randomStartEnabled,
                preferSoftwareDecoder = slotIndex >= HARDWARE_DECODER_TILE_LIMIT,
            ) { succeeded ->
                if (succeeded && slotIndex in slotVideoIndices.indices) {
                    slotVideoIndices[slotIndex] = nextVideoIdx
                }
            }
        }
    }

    private fun applyAspectFittedGridBounds() {
        val parentW = width
        val parentH = height
        if (parentW <= 0 || parentH <= 0) return

        // Fit `(cols * 16) : (rows * 9)` cleanly inside the 1920x1080 canvas so every tile
        // keeps a true 16:9 frame (e.g. 2x3 reduces height to 1920x720; 3x2 reduces width to 1280x1080).
        val targetAspect = (config.cols * 16f) / (config.rows * 9f)
        val parentAspect = parentW.toFloat() / parentH.toFloat()
        val targetW: Int
        val targetH: Int
        if (targetAspect > parentAspect) {
            targetW = parentW
            targetH = (parentW / targetAspect).toInt().coerceAtLeast(1)
        } else {
            targetH = parentH
            targetW = (parentH * targetAspect).toInt().coerceAtLeast(1)
        }
        val lp = gridContainer.layoutParams as? LayoutParams ?: return
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            lp.gravity = Gravity.CENTER
            gridContainer.layoutParams = lp
        }
    }

    private fun rebuildGridLayoutAndLaunch() {
        startupJob?.cancel()
        startupJob = null

        tiles.forEach { it.release() }
        tiles.clear()
        gridContainer.removeAllViews()
        applyAspectFittedGridBounds()

        val slotCount = config.slotCount
        val assigned = GridSlotAssigner.assignInitialSlots(sources.size, slotCount)
        slotVideoIndices = assigned.toMutableList()
        slotRetryCounts = MutableList(slotCount) { 0 }
        swapSlotDeck.reset(slotCount)

        val gutterPx = (4 * resources.displayMetrics.density).toInt().coerceAtLeast(2)

        var tileIdx = 0
        for (r in 0 until config.rows) {
            val rowLayout =
                LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setBackgroundColor(Color.BLACK)
                }
            val rowLp =
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
                    if (r > 0) topMargin = gutterPx
                }
            for (c in 0 until config.cols) {
                val mySlotIndex = tileIdx
                val tile =
                    GridTileView(
                        context = context,
                        onReleaseProxyUrl = { proxyUrl ->
                            scope.launch(Dispatchers.IO) {
                                activity.nativeGridProxyUnregister(proxyUrl)
                            }
                        },
                        onTileHovered = {
                            hoveredSlotIndex = mySlotIndex
                        },
                        onTileDoubleClick = {
                            swapTileNow(mySlotIndex)
                        },
                        onTileFailed = {
                            scheduleTileRetry(mySlotIndex)
                        },
                    )
                val cellLp =
                    LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                        if (c > 0) marginStart = gutterPx
                    }
                rowLayout.addView(tile, cellLp)
                tiles.add(tile)
                tileIdx++
            }
            gridContainer.addView(rowLayout, rowLp)
        }

        // Staggered launch (2 tiles every 150ms) so MediaCodec decoders don't contend on startup.
        startupJob =
            scope.launch {
                for (slotIndex in 0 until tiles.size) {
                    if (!isActive) break
                    val videoIdx = slotVideoIndices.getOrNull(slotIndex) ?: continue
                    val source = sources.getOrNull(videoIdx) ?: continue
                    val tile = tiles.getOrNull(slotIndex) ?: continue

                    val resolved = resolvePlayableUri(source)
                    if (!isActive) {
                        resolved?.second?.let { proxy ->
                            withContext(Dispatchers.IO) { activity.nativeGridProxyUnregister(proxy) }
                        }
                        break
                    }
                    if (resolved != null) {
                        tile.prepareAndSwap(
                            resolved.first,
                            resolved.second,
                            randomStart = config.randomStartEnabled,
                            preferSoftwareDecoder = slotIndex >= HARDWARE_DECODER_TILE_LIMIT,
                        )
                    }
                    if (slotIndex % 2 == 1 && slotIndex + 1 < tiles.size) {
                        delay(STAGGER_DELAY_MS)
                    }
                }
            }
    }

    /**
     * Automatically retries a tile that hit a transient IO or decoder error after a short backoff,
     * up to [MAX_TILE_RETRIES] attempts (picking a fresh video if multiple videos exist).
     */
    private fun scheduleTileRetry(slotIndex: Int) {
        if (slotIndex !in tiles.indices || slotIndex !in slotRetryCounts.indices) return
        val attempt = slotRetryCounts[slotIndex]
        if (attempt >= MAX_TILE_RETRIES) return
        slotRetryCounts[slotIndex] = attempt + 1
        val tile = tiles[slotIndex]
        val backoffMs = RETRY_BASE_DELAY_MS * (attempt + 1)

        scope.launch {
            delay(backoffMs)
            if (!isActive || slotIndex !in tiles.indices || tiles[slotIndex] !== tile) return@launch
            val nextVideoIdx =
                GridSlotAssigner.pickVideoForSlot(
                    slotIndex = slotIndex,
                    currentSlotVideoIndices = slotVideoIndices,
                    totalVideos = sources.size,
                ) ?: slotVideoIndices.getOrNull(slotIndex) ?: return@launch
            val nextSource = sources.getOrNull(nextVideoIdx) ?: return@launch
            val resolved = resolvePlayableUri(nextSource) ?: return@launch
            if (!isActive || slotIndex !in tiles.indices || tiles[slotIndex] !== tile) {
                resolved.second?.let { proxy ->
                    withContext(Dispatchers.IO) { activity.nativeGridProxyUnregister(proxy) }
                }
                return@launch
            }
            Log.i(TAG, "Retrying grid tile $slotIndex (attempt ${attempt + 1}/$MAX_TILE_RETRIES)")
            tile.prepareAndSwap(
                resolved.first,
                resolved.second,
                randomStart = config.randomStartEnabled,
                preferSoftwareDecoder = slotIndex >= HARDWARE_DECODER_TILE_LIMIT,
            ) { succeeded ->
                if (succeeded && slotIndex in slotVideoIndices.indices) {
                    slotVideoIndices[slotIndex] = nextVideoIdx
                    if (slotIndex in slotRetryCounts.indices) {
                        slotRetryCounts[slotIndex] = 0
                    }
                }
            }
        }
    }

    private fun restartRandomSwapLoop() {
        swapJob?.cancel()
        swapJob = null
        if (!config.randomSwapEnabled || sources.size < 2) return

        swapJob =
            scope.launch {
                while (isActive && config.randomSwapEnabled) {
                    delay(config.swapDelaySec * 1_000L)
                    if (!isActive || !config.randomSwapEnabled) break
                    if (swapInFlight || tiles.isEmpty() || sources.size < 2) continue

                    val pick =
                        GridSlotAssigner.pickSwapTarget(
                            slotCount = tiles.size,
                            currentSlotVideoIndices = slotVideoIndices,
                            totalVideos = sources.size,
                            deck = swapSlotDeck,
                        ) ?: continue

                    val (slotIdx, nextVideoIdx) = pick
                    val tile = tiles.getOrNull(slotIdx) ?: continue
                    val nextSource = sources.getOrNull(nextVideoIdx) ?: continue

                    swapInFlight = true
                    val resolved = resolvePlayableUri(nextSource)
                    if (!isActive) {
                        resolved?.second?.let { proxy ->
                            withContext(Dispatchers.IO) { activity.nativeGridProxyUnregister(proxy) }
                        }
                        swapInFlight = false
                        break
                    }
                    if (resolved == null) {
                        swapInFlight = false
                        continue
                    }

                    tile.prepareAndSwap(
                        resolved.first,
                        resolved.second,
                        randomStart = config.randomStartEnabled,
                        preferSoftwareDecoder = slotIdx >= HARDWARE_DECODER_TILE_LIMIT,
                    ) { succeeded ->
                        if (succeeded && slotIdx in slotVideoIndices.indices) {
                            slotVideoIndices[slotIdx] = nextVideoIdx
                        }
                        swapInFlight = false
                    }
                }
            }
    }

    private suspend fun resolvePlayableUri(source: PlaybackSource): Pair<Uri, String?>? =
        withContext(Dispatchers.IO) {
            try {
                when (source) {
                    is PlaybackSource.LocalFile -> {
                        if (UsbOtgManager.isUsbPath(source.path)) {
                            val streamUrl = UsbOtgManager.openStreamUrl(context, source.path) ?: return@withContext null
                            Uri.parse(streamUrl) to null
                        } else {
                            Uri.fromFile(File(source.path)) to null
                        }
                    }
                    is PlaybackSource.Http -> Uri.parse(source.url) to null
                    is PlaybackSource.Dlna -> Uri.parse(source.url) to null
                    is PlaybackSource.Smb,
                    is PlaybackSource.Ftp,
                    is PlaybackSource.Sftp,
                    is PlaybackSource.Nfs,
                    is PlaybackSource.Webdav,
                    -> {
                        val internalUri = source.toDownloadInternalUri(context)
                        val proxyUrl =
                            activity.nativeGridProxyRegister(internalUri.toByteArray(Charsets.UTF_8))
                                ?: return@withContext null
                        Uri.parse(proxyUrl) to proxyUrl
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to resolve grid source $source: ${t.message}")
                null
            }
        }

    companion object {
        private const val TAG = "VRGridOverlayView"
        private const val STAGGER_DELAY_MS = 200L
        private const val HARDWARE_DECODER_TILE_LIMIT = 6
        private const val MAX_TILE_RETRIES = 3
        private const val RETRY_BASE_DELAY_MS = 1_500L
    }
}
