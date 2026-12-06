package me.timschneeberger.rootlessjamesdsp.globalfx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class PlanMemoTest {
    @Test
    fun theSameInputsDoNotFitAgain() {
        val memo = PlanMemo<EqInputs, Any>()
        val a = memo.get(EqInputs()) { Any() }
        val b = memo.get(EqInputs()) { Any() }
        assertSame(a, b)
        assertEquals(1, memo.builds)
    }

    @Test
    fun aChangedInputFitsAgain() {
        val memo = PlanMemo<EqInputs, Any>()
        val a = memo.get(EqInputs()) { Any() }
        val b = memo.get(EqInputs(geqEnabled = true)) { Any() }
        assertNotSame(a, b)
        // And back: only the last result is kept.
        memo.get(EqInputs()) { Any() }
        assertEquals(3, memo.builds)
    }

    @Test
    fun clearForgetsTheResult() {
        val memo = PlanMemo<Int, Any>()
        memo.get(1) { Any() }
        memo.clear()
        memo.get(1) { Any() }
        assertEquals(2, memo.builds)
    }

    @Test
    fun theMemoReturnsWhatTheRealFitMakes() {
        // The plan global mode builds, once through the memo and once
        // directly, for settings that change nothing it uses.
        val fs = 48000
        val frame = 40f
        val n = DpEqFitter.blockSize(frame, fs)
        val eq = EqInputs(geqEnabled = true, geqNodes = "GraphicEQ: 100 3.0; 1000 -2.0; 8000 4.0")
        val dyn = DynamicsInputs()
        fun direct() = DpPlanMapper.map(
            EqTargetBuilder.build(eq, DpEqFitter.binFrequencies(n, fs), fs.toDouble()), dyn, fs, frame, autoPreamp = true)

        repeat(5) { direct() } // warm up
        val t0 = System.nanoTime()
        repeat(20) { direct() }
        println("one global mode plan build: %.1f ms (JVM on this PC)".format((System.nanoTime() - t0) / 20 / 1e6))

        val memo = PlanMemo<Pair<EqInputs, DynamicsInputs>, DpPlan>()
        val first = memo.get(eq to dyn) { direct() }
        val again = memo.get(eq to dyn) { direct() }
        assertSame(first, again)
        assertEquals(direct(), first)
        assertEquals(1, memo.builds)
    }
}
