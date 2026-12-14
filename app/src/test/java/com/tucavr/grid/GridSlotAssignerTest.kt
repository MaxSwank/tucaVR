package com.tucavr.grid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class GridSlotAssignerTest {
    @Test
    fun `config normalizes rows cols and delay bounds`() {
        val clampedLow = GridConfig(rows = 0, cols = -3, swapDelaySec = 99).normalized()
        assertEquals(1, clampedLow.rows)
        assertEquals(1, clampedLow.cols)
        assertEquals(GridConfig.DEFAULT_SWAP_DELAY_SEC, clampedLow.swapDelaySec)

        val clampedHigh = GridConfig(rows = 6, cols = 5, swapDelaySec = 10).normalized()
        assertEquals(4, clampedHigh.rows)
        assertEquals(4, clampedHigh.cols)
        assertEquals(10, clampedHigh.swapDelaySec)
    }

    @Test
    fun `assignInitialSlots returns distinct videos when folder has enough items`() {
        val slots = GridSlotAssigner.assignInitialSlots(totalVideos = 20, slotCount = 9, rng = Random(42))
        assertEquals(9, slots.size)
        assertEquals(9, slots.toSet().size)
        assertTrue(slots.all { it in 0 until 20 })
    }

    @Test
    fun `assignInitialSlots cycles cleanly when folder has fewer videos than slots`() {
        val slots = GridSlotAssigner.assignInitialSlots(totalVideos = 3, slotCount = 9, rng = Random(7))
        assertEquals(9, slots.size)
        assertEquals(setOf(0, 1, 2), slots.toSet())
    }

    @Test
    fun `pickSwapTarget prefers unused video and avoids repeating last swapped slot`() {
        val current = listOf(0, 1, 2, 3)
        val pick =
            GridSlotAssigner.pickSwapTarget(
                slotCount = 4,
                currentSlotVideoIndices = current,
                totalVideos = 10,
                lastSwappedSlot = 2,
                rng = Random(123),
            )
        assertNotNull(pick)
        val (slot, nextVideo) = pick!!
        assertNotEquals(2, slot)
        assertTrue(nextVideo !in current)
    }

    @Test
    fun `pickSwapTarget works in 1x1 mode when at least 2 videos exist`() {
        val pick =
            GridSlotAssigner.pickSwapTarget(
                slotCount = 1,
                currentSlotVideoIndices = listOf(0),
                totalVideos = 2,
                lastSwappedSlot = 0,
                rng = Random(1),
            )
        assertEquals(0 to 1, pick)
    }

    @Test
    fun `pickSwapTarget returns null when only 1 video exists`() {
        assertNull(
            GridSlotAssigner.pickSwapTarget(
                slotCount = 4,
                currentSlotVideoIndices = listOf(0, 0, 0, 0),
                totalVideos = 1,
            ),
        )
    }

    @Test
    fun `computeRandomStartMs stays within 10 to 75 percent of duration`() {
        val start = GridSlotAssigner.computeRandomStartMs(100_000L, Random(99))
        assertTrue(start in 10_000L until 75_000L)
        assertEquals(0L, GridSlotAssigner.computeRandomStartMs(3_000L, Random(99)))
    }

    @Test
    fun `slot deck exhausts all slots before repeating any slot`() {
        val deck = GridSlotDeck(Random(42))
        val round1 = List(4) { deck.nextSlot(4) }
        assertEquals(setOf(0, 1, 2, 3), round1.toSet())
        val round2 = List(4) { deck.nextSlot(4) }
        assertEquals(setOf(0, 1, 2, 3), round2.toSet())
        // First slot of round 2 must not repeat the last slot of round 1.
        assertNotEquals(round1.last(), round2.first())
    }
}
