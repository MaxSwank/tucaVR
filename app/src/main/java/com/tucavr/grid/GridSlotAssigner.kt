package com.tucavr.grid

import kotlin.random.Random

/**
 * Configuration for simultaneous multi-video Grid Mode.
 */
data class GridConfig(
    val rows: Int = DEFAULT_ROWS,
    val cols: Int = DEFAULT_COLS,
    val randomStartEnabled: Boolean = true,
    val randomSwapEnabled: Boolean = false,
    val swapDelaySec: Int = DEFAULT_SWAP_DELAY_SEC,
    val gridScale: Float = DEFAULT_GRID_SCALE,
) {
    val slotCount: Int get() = rows * cols

    fun normalized(): GridConfig =
        copy(
            rows = rows.coerceIn(MIN_DIM, MAX_DIM),
            cols = cols.coerceIn(MIN_DIM, MAX_DIM),
            swapDelaySec = if (swapDelaySec in ALLOWED_SWAP_DELAYS) swapDelaySec else DEFAULT_SWAP_DELAY_SEC,
            gridScale = gridScale.coerceIn(MIN_GRID_SCALE, MAX_GRID_SCALE),
        )

    companion object {
        const val MIN_DIM = 1
        const val MAX_DIM = 3
        const val DEFAULT_ROWS = 2
        const val DEFAULT_COLS = 2
        const val DEFAULT_SWAP_DELAY_SEC = 5
        const val MIN_GRID_SCALE = 0.35f
        const val MAX_GRID_SCALE = 1.0f
        const val DEFAULT_GRID_SCALE = 0.72f
        val ALLOWED_SWAP_DELAYS = listOf(2, 5, 10)
    }
}

/**
 * Shuffled slot deck that guarantees no grid slot is swapped twice before every other slot has
 * been swapped once, and avoids back-to-back repeats across deck refills when `slotCount > 1`.
 */
class GridSlotDeck(
    private val rng: Random = Random.Default,
) {
    private var slotCount: Int = 0
    private val remaining = ArrayDeque<Int>()
    private var lastPickedSlot: Int = -1

    fun reset(count: Int) {
        slotCount = count.coerceAtLeast(0)
        remaining.clear()
        lastPickedSlot = -1
    }

    fun nextSlot(count: Int): Int {
        if (count <= 0) return -1
        if (count != slotCount) {
            reset(count)
        }
        if (count == 1) {
            lastPickedSlot = 0
            return 0
        }
        if (remaining.isEmpty()) {
            val fresh = (0 until count).toMutableList().apply { shuffle(rng) }
            // Avoid repeating the exact same slot back-to-back across a deck refill.
            if (fresh.first() == lastPickedSlot) {
                val swapIdx = rng.nextInt(1, fresh.size)
                val tmp = fresh[0]
                fresh[0] = fresh[swapIdx]
                fresh[swapIdx] = tmp
            }
            remaining.addAll(fresh)
        }
        val picked = remaining.removeFirst()
        lastPickedSlot = picked
        return picked
    }
}

/**
 * Pure-Kotlin slot assignment and random-swap selection logic (JVM unit-testable).
 */
object GridSlotAssigner {
    /**
     * Assigns initial video indices to [slotCount] grid tiles from a folder of [totalVideos].
     * Uses distinct videos when `totalVideos >= slotCount`, and cycles cleanly when fewer videos exist.
     */
    fun assignInitialSlots(
        totalVideos: Int,
        slotCount: Int,
        rng: Random = Random.Default,
    ): List<Int> {
        if (totalVideos <= 0 || slotCount <= 0) return emptyList()
        val shuffled = (0 until totalVideos).toMutableList().apply { shuffle(rng) }
        return List(slotCount) { idx -> shuffled[idx % shuffled.size] }
    }

    /**
     * Picks a new video index for [slotIndex], preferring videos not currently shown in any tile
     * and falling back to any video different from that tile's current video if `totalVideos <= slotCount`.
     */
    fun pickVideoForSlot(
        slotIndex: Int,
        currentSlotVideoIndices: List<Int>,
        totalVideos: Int,
        rng: Random = Random.Default,
    ): Int? {
        if (totalVideos < 2 || slotIndex !in currentSlotVideoIndices.indices) return null
        val currentVideo = currentSlotVideoIndices[slotIndex]
        val activeSet = currentSlotVideoIndices.toSet()
        val unusedVideos = (0 until totalVideos).filter { it !in activeSet }
        val pool =
            if (unusedVideos.isNotEmpty()) {
                unusedVideos
            } else {
                (0 until totalVideos).filter { it != currentVideo }
            }
        if (pool.isEmpty()) return null
        return pool[rng.nextInt(pool.size)]
    }

    /**
     * Picks `(slotIndex, newVideoIndex)` for a random swap using [deck] so no slot repeats before
     * every other slot has been swapped.
     */
    fun pickSwapTarget(
        slotCount: Int,
        currentSlotVideoIndices: List<Int>,
        totalVideos: Int,
        lastSwappedSlot: Int = -1,
        rng: Random = Random.Default,
        deck: GridSlotDeck? = null,
    ): Pair<Int, Int>? {
        if (slotCount <= 0 || totalVideos < 2 || currentSlotVideoIndices.isEmpty()) return null
        val validSlotCount = minOf(slotCount, currentSlotVideoIndices.size)

        val chosenSlot =
            if (deck != null) {
                deck.nextSlot(validSlotCount)
            } else {
                val candidateSlots =
                    if (validSlotCount > 1 && lastSwappedSlot in 0 until validSlotCount) {
                        (0 until validSlotCount).filter { it != lastSwappedSlot }
                    } else {
                        (0 until validSlotCount).toList()
                    }
                candidateSlots[rng.nextInt(candidateSlots.size)]
            }
        if (chosenSlot < 0) return null

        val nextVideo =
            pickVideoForSlot(
                slotIndex = chosenSlot,
                currentSlotVideoIndices = currentSlotVideoIndices.take(validSlotCount),
                totalVideos = totalVideos,
                rng = rng,
            ) ?: return null
        return chosenSlot to nextVideo
    }

    /**
     * Computes a random start offset between 10% and 75% of [durationMs] so simultaneous grid
     * tiles do not all start on black intros at 00:00.
     */
    fun computeRandomStartMs(
        durationMs: Long,
        rng: Random = Random.Default,
    ): Long {
        if (durationMs < 5_000L) return 0L
        val minMs = (durationMs * 0.10).toLong()
        val maxMs = (durationMs * 0.75).toLong().coerceAtLeast(minMs + 1L)
        return rng.nextLong(minMs, maxMs)
    }
}
