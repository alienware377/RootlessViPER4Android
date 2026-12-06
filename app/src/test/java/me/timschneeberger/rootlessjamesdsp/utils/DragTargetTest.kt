package me.timschneeberger.rootlessjamesdsp.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class DragTargetTest {
    // Cards of height 100 stacked from 0, the way a vertical list lays out
    private val count = 30
    private fun top(i: Int) = i * 100
    private fun bottom(i: Int) = i * 100 + 100

    @Test
    fun `finds the card under the finger`() {
        val i = DragTarget.indexUnder(1250f, count, ::top, ::bottom, { true }, { true })
        assertEquals(12, i)
    }

    @Test
    fun `nothing under the finger gives minus one`() {
        assertEquals(-1, DragTarget.indexUnder(-5f, count, ::top, ::bottom, { true }, { true }))
        assertEquals(-1, DragTarget.indexUnder(3100f, count, ::top, ::bottom, { true }, { true }))
    }

    @Test
    fun `hidden and refused cards are passed over`() {
        // Hidden cards keep a stale span that overlaps the next card
        val tops = intArrayOf(0, 0, 100)
        val bottoms = intArrayOf(100, 100, 200)
        val hidden = booleanArrayOf(false, true, false)
        val refused = booleanArrayOf(true, false, false)
        val i = DragTarget.indexUnder(50f, 3, { tops[it] }, { bottoms[it] }, { !hidden[it] }, { !refused[it] })
        assertEquals(-1, i)
        val j = DragTarget.indexUnder(150f, 3, { tops[it] }, { bottoms[it] }, { !hidden[it] }, { !refused[it] })
        assertEquals(2, j)
    }

    @Test
    fun `the costly check runs for the child under the finger only`() {
        var asked = 0
        DragTarget.indexUnder(1250f, count, ::top, ::bottom, { true }, { asked++; true })
        assertEquals(1, asked)
    }
}
