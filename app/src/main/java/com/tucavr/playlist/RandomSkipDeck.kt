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
    private val playedKeys = LinkedHashSet<String>()

    /**
     * Marks a canonical video key (e.g. normalized filename) as already played in the current round.
     */
    fun markPlayed(key: String) {
        if (key.isNotBlank()) {
            playedKeys.add(key)
        }
    }

    fun importPlayedKeys(keys: Collection<String>) {
        playedKeys.clear()
        keys.forEach { if (it.isNotBlank()) playedKeys.add(it) }
    }

    fun exportPlayedKeys(): Set<String> = LinkedHashSet(playedKeys)

    /**
     * Picks a random unplayed index from [keys] (normalized video identifiers) without repeating
     * any video until every video in [keys] has been played. When all videos in [keys] are
     * exhausted, clears those keys from the played set (keeping [currentIndex] marked as played
     * so the new round never immediately repeats the current video).
     */
    fun nextIndexForKeys(
        keys: List<String>,
        currentIndex: Int,
    ): Int {
        val totalCount = keys.size
        if (totalCount <= 1) return 0
        val currentKey = keys.getOrNull(currentIndex)
        if (!currentKey.isNullOrBlank()) {
            playedKeys.add(currentKey)
        }
        var unplayed =
            keys.indices.filter { idx ->
                idx != currentIndex && keys[idx] !in playedKeys
            }
        if (unplayed.isEmpty()) {
            // Every video in this folder has been played: start a fresh round for this folder.
            playedKeys.removeAll(keys.toSet())
            if (!currentKey.isNullOrBlank()) {
                playedKeys.add(currentKey)
            }
            unplayed = keys.indices.filter { it != currentIndex }
        }
        if (unplayed.isEmpty()) return currentIndex.coerceIn(0, totalCount - 1)
        val picked = unplayed[random.nextInt(unplayed.size)]
        val pickedKey = keys[picked]
        if (pickedKey.isNotBlank()) {
            playedKeys.add(pickedKey)
        }
        return picked
    }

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
