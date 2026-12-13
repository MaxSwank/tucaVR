package com.tucavr.playlist

import kotlin.random.Random

/**
 * Exhaustive, non-repeating random index picker for folder/queue video skipping.
 *
 * Guarantees that every video in `[0, totalCount)` is visited once before any video repeats.
 * When all videos have been exhausted, the pool refills automatically while excluding
 * [currentIndex] so the start of the new round never immediately repeats the current video.
 */
class RandomSkipDeck(
    private val random: Random = Random.Default,
) {
    private var poolSize: Int = 0
    private val remaining = mutableListOf<Int>()

    /**
     * Resets the deck for a newly selected folder/queue of [totalCount] items, marking
     * [currentIndex] as already played in the current round.
     */
    fun reset(
        totalCount: Int,
        currentIndex: Int,
    ) {
        poolSize = totalCount.coerceAtLeast(0)
        remaining.clear()
        if (poolSize <= 1) return
        for (i in 0 until poolSize) {
            if (i != currentIndex) {
                remaining.add(i)
            }
        }
    }

    /**
     * Draws the next unplayed random index for a list of [totalCount] videos.
     * Never repeats any index until all [totalCount] videos have been played.
     */
    fun nextIndex(
        currentIndex: Int,
        totalCount: Int,
    ): Int {
        if (totalCount <= 1) return 0
        if (poolSize != totalCount) {
            reset(totalCount, currentIndex)
        } else {
            remaining.remove(currentIndex)
        }
        if (remaining.isEmpty()) {
            for (i in 0 until totalCount) {
                if (i != currentIndex) {
                    remaining.add(i)
                }
            }
        }
        if (remaining.isEmpty()) return currentIndex.coerceIn(0, totalCount - 1)
        val pickPos = random.nextInt(remaining.size)
        return remaining.removeAt(pickPos)
    }
}
