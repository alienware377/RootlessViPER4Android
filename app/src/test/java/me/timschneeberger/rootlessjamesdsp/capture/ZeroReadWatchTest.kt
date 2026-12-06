package me.timschneeberger.rootlessjamesdsp.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import me.timschneeberger.rootlessjamesdsp.capture.ZeroReadWatch.Verdict as v

class ZeroReadWatchTest {
    private var now = 0L
    private val watch = ZeroReadWatch { now }

    @Test
    fun `the first few empty reads are simply tried again`() {
        repeat(ZeroReadWatch.QUICK_RETRIES) { assertTrue(watch.onZero() === v.Retry) }
    }

    @Test
    fun `after the quick retries it sleeps instead of spinning`() {
        repeat(ZeroReadWatch.QUICK_RETRIES) { watch.onZero() }
        val verdict = watch.onZero()
        assertTrue(verdict is v.Sleep)
        assertEquals(ZeroReadWatch.SLEEP_MS, (verdict as v.Sleep).ms)
    }

    @Test
    fun `a stopped recorder is given up on after a second`() {
        // Reads that return at once: thousands of them within the first millisecond
        repeat(5000) { assertTrue(watch.onZero() !== v.GiveUp) }
        now = ZeroReadWatch.GIVE_UP_MS - 1
        assertTrue(watch.onZero() !== v.GiveUp)
        now = ZeroReadWatch.GIVE_UP_MS
        assertTrue(watch.onZero() === v.GiveUp)
    }

    @Test
    fun `a sleeping loop reaches the end in about a second`() {
        var verdict: ZeroReadWatch.Verdict
        var reads = 0
        do {
            verdict = watch.onZero()
            reads++
            if (verdict is v.Sleep) now += verdict.ms
        } while (verdict !== v.GiveUp)
        // 20 quick ones, then one every 5 ms until a second has passed
        assertEquals(ZeroReadWatch.GIVE_UP_MS, now)
        assertTrue("reads $reads", reads < 250)
    }

    @Test
    fun `real audio clears the count`() {
        repeat(30) { watch.onZero() }
        now = 900
        watch.onData()
        // The clock restarts with the next empty read, and the quick retries come back
        assertTrue(watch.onZero() === v.Retry)
        now = 1500
        assertTrue(watch.onZero() === v.Retry)
    }

    @Test
    fun `scattered empty reads never add up to a give up`() {
        repeat(100) {
            watch.onZero()
            now += 400
            watch.onData()
        }
        assertTrue(watch.onZero() === v.Retry)
    }
}
