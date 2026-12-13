package com.tucavr.playlist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import kotlin.random.Random

class RandomSkipDeckTest {
    @Test
    fun `never repeats any video until all videos in the folder are exhausted`() {
        val deck = RandomSkipDeck(Random(42))
        val total = 6
        val startIdx = 2
        deck.reset(totalCount = total, currentIndex = startIdx)

        val round1 = mutableListOf(startIdx)
        var current = startIdx
        repeat(total - 1) {
            current = deck.nextIndex(currentIndex = current, totalCount = total)
            round1.add(current)
        }

        // All 6 unique videos visited in round 1 with zero repeats
        assertEquals(total, round1.size)
        assertEquals((0 until total).toSet(), round1.toSet())

        // First pick of round 2 must not immediately repeat the last video of round 1
        val firstOfRound2 = deck.nextIndex(currentIndex = current, totalCount = total)
        assertNotEquals(current, firstOfRound2)

        // Complete round 2 and verify all 6 videos are visited again without repeats
        val round2 = mutableListOf(current, firstOfRound2)
        current = firstOfRound2
        repeat(total - 2) {
            current = deck.nextIndex(currentIndex = current, totalCount = total)
            round2.add(current)
        }
        assertEquals(total, round2.size)
        assertEquals((0 until total).toSet(), round2.toSet())
    }

    @Test
    fun `handles single-video folder gracefully`() {
        val deck = RandomSkipDeck(Random(1))
        deck.reset(totalCount = 1, currentIndex = 0)
        assertEquals(0, deck.nextIndex(currentIndex = 0, totalCount = 1))
    }
}
