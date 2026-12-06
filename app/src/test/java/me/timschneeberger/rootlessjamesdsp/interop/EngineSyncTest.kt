package me.timschneeberger.rootlessjamesdsp.interop

import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.TimeUnit

/**
 * Drives the real sync (the base engine, the preference cache and the
 * coalescer) against an engine that only writes down what it is told.
 */
class EngineSyncTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var ctx: CountingPrefsContext
    private val engines = ArrayList<FakeEngine>()

    @Before
    fun setUp() {
        ctx = CountingPrefsContext(tmp.root)
    }

    @After
    fun tearDown() {
        engines.forEach { it.close() }
    }

    private fun engine() = FakeEngine(ctx).also { engines += it }

    private fun FakeEngine.awaitIdle() {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!syncIdle) {
            check(System.nanoTime() < end) { "sync did not finish" }
            Thread.sleep(1)
        }
    }

    private fun FakeEngine.syncAndWait(force: Array<String>? = null) {
        syncWithPreferences(force)
        awaitIdle()
    }

    @Test
    fun aFirstSyncAppliesEveryCard() {
        val e = engine()
        e.syncAndWait()
        val applied = e.calls.map { it.substringBefore('(') }.toSet()
        // Every card with a setter shows up. The ones left out need more than
        // preferences: chain order and the custom crossfeed have their own
        // paths, smooth volume needs its controller, the head set for the
        // binaural card has to be prepared first, and the loudness card posts
        // to the main looper, which a JVM test has not got.
        val expected = setOf(
            "setOutputControl", "setBassBoost", "setBassExciter", "setVDynBass",
            "setDiffSurround", "setViperClarity", "setFieldSurround", "setAgc", "setHpSurround",
            "setFetComp", "setCure", "setViperBass", "setVReverb", "setSpeakerOpt", "setPitchShift",
            "setMaximizer", "setTape", "setBalance", "setLufsNormalizer",
            "setSpectralShaper", "setVinyl", "setExciter", "setLowEnd", "setSubHarmonic",
            "setTransient", "setImaging", "setDynamicEq", "setMultibandDist", "setEchoDelay",
            "setSpectrumExtension", "setReverb", "setStereoEnhancement", "setCrossfeed",
            "setVacuumTube", "setMultiEqualizerInternal", "setCompanderInternal", "setVdcInternal",
            "setLiveprogInternal", "setLiveprogSlotInternal", "setGraphicEqInternal", "setEqPhaseMode",
            "setConvolverInternal",
        )
        val missing = expected - applied
        assertTrue("never applied: $missing (applied: $applied)", missing.isEmpty())
    }

    @Test
    fun aBurstOfSliderWritesEndsInTheSameStateAsOneFullSync() {
        val e = engine()
        e.syncAndWait()
        e.clearRecords()
        val before = e.syncRuns

        // The first sync is held while the rest of the drag is written, so the
        // count does not depend on how fast this thread is.
        val release = java.util.concurrent.CountDownLatch(1)
        val held = java.util.concurrent.atomic.AtomicBoolean(false)
        e.onCall = { name ->
            if (name == "setBassBoost" && held.compareAndSet(false, true)) {
                check(release.await(10, TimeUnit.SECONDS))
            }
        }
        // A drag on the bass boost slider, as many writes as a finger makes.
        for (i in 1..200) {
            ctx.put(Constants.PREF_BASS, R.string.key_bass_max_gain, i.toFloat() / 10f)
            e.syncWithPreferences()
            if (i == 1) {
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (!held.get()) { check(System.nanoTime() < end); Thread.sleep(1) }
            }
        }
        release.countDown()
        e.awaitIdle()

        // The one that was held, and one for everything written meanwhile.
        assertEquals(2, e.syncRuns - before)

        // The same preferences, applied by an engine that never saw the drag.
        val fresh = engine()
        fresh.syncAndWait()
        assertEquals(fresh.lastArgs["setBassBoost"], e.lastArgs["setBassBoost"])
        assertEquals("setBassBoost(false,20.0)", e.lastArgs["setBassBoost"])
    }

    @Test
    fun aWriteDuringARunningSyncIsStillApplied() {
        val e = engine()
        e.syncAndWait()
        e.clearRecords()

        ctx.put(Constants.PREF_BASS, R.string.key_bass_max_gain, 6f)
        var interrupted = false
        e.onCall = { name ->
            // The user moves the slider again while the first change is being
            // sent, after the preferences were already read.
            if (name == "setBassBoost" && !interrupted) {
                interrupted = true
                ctx.put(Constants.PREF_BASS, R.string.key_bass_max_gain, 9f)
                e.syncWithPreferences()
            }
        }
        e.syncWithPreferences()
        e.awaitIdle()

        assertTrue(interrupted)
        assertEquals(2, e.count("setBassBoost"))
        assertEquals("setBassBoost(false,9.0)", e.lastArgs["setBassBoost"])
    }

    @Test
    fun forcedNamespacesFromSeveralRequestsAllArrive() {
        val e = engine()
        e.syncAndWait()
        e.clearRecords()
        var gate = true
        e.onCall = { if (gate) { gate = false; Thread.sleep(50) } }
        e.syncWithPreferences(arrayOf(Constants.PREF_REVERB))
        e.syncWithPreferences(arrayOf(Constants.PREF_TUBE))
        e.syncWithPreferences(arrayOf(Constants.PREF_CROSSFEED))
        e.awaitIdle()
        assertEquals(1, e.count("setReverb"))
        assertEquals(1, e.count("setVacuumTube"))
        assertEquals(1, e.count("setCrossfeed"))
    }

    @Test
    fun anUnchangedSyncSendsNothing() {
        val e = engine()
        e.syncAndWait()
        e.clearRecords()
        e.syncAndWait()
        // The processing order is sent with every sync, changed or not.
        assertEquals(emptyList<String>(), e.calls.toList().filter { !it.startsWith("setChainOrder") })
        assertNotEquals(0, e.syncRuns)
    }

    @Test
    fun aFullSyncFetchesPreferencesOncePerCardNotOncePerKey() {
        val e = engine()
        ctx.prefsFetches.set(0)
        e.syncAndWait()
        val fetches = ctx.prefsFetches.get()
        // 48 cards, plus the few the engine reads for itself (the app
        // preferences for V4A mode). It used to be one fetch per key, 317.
        println("preference files fetched in one full sync: $fetches")
        assertTrue("fetched $fetches times", fetches in 40..60)
    }

    @Test
    fun clearingTheCacheMakesTheNextSyncSendEveryCardAgain() {
        val e = engine()
        e.syncAndWait()
        e.clearRecords()
        e.clearCache()
        e.syncAndWait()
        assertEquals(1, e.count("setReverb"))
        assertEquals(1, e.count("setBassBoost"))
        assertEquals(1, e.count("setOutputControl"))
    }

    @Test
    fun aClearLandingBetweenTwoCardsReadsStillResendsEveryCard() {
        val e = engine()
        e.syncAndWait()
        e.clearRecords()

        ctx.put(Constants.PREF_BASS, R.string.key_bass_max_gain, 7f)
        var done = false
        ctx.onFetch = { ns ->
            // A sample rate change arrives half way through the reads: output,
            // compander and bass are read already, the shaper is next and
            // the reverb and everything after it still to come.
            if (ns == Constants.PREF_SHAPER && !done) {
                done = true
                e.clearCache()
                e.syncWithPreferences()
            }
        }
        e.syncWithPreferences()
        e.awaitIdle()
        ctx.onFetch = null

        assertTrue(done)
        // The first run sent only the bass boost. The second started from an
        // empty cache, so every card goes out, on both sides of the clear.
        assertEquals(2, e.count("setBassBoost"))
        assertEquals(1, e.count("setOutputControl"))
        assertEquals(1, e.count("setSpectralShaper"))
        assertEquals(1, e.count("setReverb"))
        assertEquals(1, e.count("setCrossfeed"))
        assertEquals(1, e.count("setVacuumTube"))
    }

    @Test
    fun theCombinedEqIsDesignedOnceWhenBothEqCardsChanged() {
        val e = engine()
        e.syncAndWait()
        e.clearRecords()
        ctx.put(Constants.PREF_GEQ, R.string.key_geq_enable, true)
        ctx.put(Constants.PREF_PEQ, R.string.key_peq_enable, true)
        e.syncAndWait()
        // One design, and the phase mode in front of it, as before.
        assertEquals(1, e.count("setEqPhaseMode"))
        assertEquals(1, e.count("setGraphicEqInternal"))
        assertEquals(listOf("setEqPhaseMode", "setGraphicEqInternal"),
            e.calls.map { it.substringBefore('(') }.filter { it.startsWith("setEq") || it.startsWith("setGraphicEq") })
    }

    @Test
    fun aCardThatIsBothChangedAndForcedIsSentOnce() {
        val e = engine()
        e.syncAndWait()
        e.clearRecords()
        ctx.put(Constants.PREF_REVERB, R.string.key_reverb_preset, "3")
        e.syncAndWait(arrayOf(Constants.PREF_REVERB, Constants.PREF_REVERB))
        assertEquals(1, e.count("setReverb"))
        assertEquals("setReverb(false,3)", e.lastArgs["setReverb"])
    }

    private fun script(): String {
        tmp.root.resolve("lp.eel").writeText("desc:test\n@sample\nspl0=spl0;\n")
        return "lp.eel"
    }

    @Test
    fun aSwitchedOffLiveprogIsNotCompiledByAnOrdinarySync() {
        ctx.put(Constants.PREF_LIVEPROG, R.string.key_liveprog_file, script())
        val e = engine()
        e.syncAndWait()
        assertEquals(1, e.count("setLiveprogInternal"))
        assertEquals("setLiveprogInternal(false,,)", e.lastArgs["setLiveprogInternal"])

        // A rate change sends everything again; still nothing to compile.
        e.clearRecords()
        e.clearCache()
        e.syncAndWait()
        assertEquals("setLiveprogInternal(false,,)", e.lastArgs["setLiveprogInternal"])
    }

    @Test
    fun aSwitchedOffLiveprogIsCompiledWhenTheEditorAsks() {
        ctx.put(Constants.PREF_LIVEPROG, R.string.key_liveprog_file, script())
        val e = engine()
        e.syncAndWait()
        e.clearRecords()
        e.reloadLiveprog(tmp.root.resolve("lp.eel").absolutePath)
        e.awaitIdle()
        assertEquals("setLiveprogInternal(false,lp.eel,desc:test\n@sample\nspl0=spl0;\n)", e.lastArgs["setLiveprogInternal"])
    }

    @Test
    fun aSwitchedOffLiveprogIsNotCompiledForInstalledAssets() {
        ctx.put(Constants.PREF_LIVEPROG, R.string.key_liveprog_file, script())
        val e = engine()
        e.syncAndWait()
        e.clearRecords()
        e.syncAndWait(Constants.LIBRARY_NAMESPACES)
        assertEquals("setLiveprogInternal(false,,)", e.lastArgs["setLiveprogInternal"])
    }

    @Test
    fun aSwitchedOffLiveprogIsNotCompiledForAnUnnamedReloadOrAnotherFile() {
        ctx.put(Constants.PREF_LIVEPROG, R.string.key_liveprog_file, script())
        val e = engine()
        e.syncAndWait()

        // A preset's notice names no file
        e.clearRecords()
        e.reloadLiveprog(null)
        e.awaitIdle()
        assertEquals("setLiveprogInternal(false,,)", e.lastArgs["setLiveprogInternal"])

        // Nor does a file that no slot runs
        e.clearRecords()
        e.reloadLiveprog(tmp.root.resolve("other.eel").absolutePath)
        e.awaitIdle()
        assertEquals("setLiveprogInternal(false,,)", e.lastArgs["setLiveprogInternal"])
    }

    @Test
    fun anAssetInstallDoesNotTakeTheEditorsCompileAway() {
        ctx.put(Constants.PREF_LIVEPROG, R.string.key_liveprog_file, script())
        val e = engine()
        e.syncAndWait()
        e.clearRecords()
        // Both wait for the same run
        e.syncAllowed = false
        e.reloadLiveprog(tmp.root.resolve("lp.eel").absolutePath)
        e.syncAndWait(Constants.LIBRARY_NAMESPACES)
        assertEquals(0, e.count("setLiveprogInternal"))
        e.syncAllowed = true
        e.syncAndWait()
        assertEquals("setLiveprogInternal(false,lp.eel,desc:test\n@sample\nspl0=spl0;\n)", e.lastArgs["setLiveprogInternal"])
    }

    @Test
    fun aSwitchedOnLiveprogIsCompiledAsBefore() {
        ctx.put(Constants.PREF_LIVEPROG, R.string.key_liveprog_file, script())
        ctx.put(Constants.PREF_LIVEPROG, R.string.key_liveprog_enable, true)
        val e = engine()
        e.syncAndWait()
        assertEquals("setLiveprogInternal(true,lp.eel,desc:test\n@sample\nspl0=spl0;\n)", e.lastArgs["setLiveprogInternal"])
    }

    @Test
    fun editingOneScriptReloadsOnlyItsSlot() {
        val files = listOf("one.eel", "two.eel", "three.eel", "four.eel")
        val slots = listOf(
            Constants.PREF_LIVEPROG to (R.string.key_liveprog_enable to R.string.key_liveprog_file),
            Constants.PREF_LIVEPROG2 to (R.string.key_liveprog2_enable to R.string.key_liveprog2_file),
            Constants.PREF_LIVEPROG3 to (R.string.key_liveprog3_enable to R.string.key_liveprog3_file),
            Constants.PREF_LIVEPROG4 to (R.string.key_liveprog4_enable to R.string.key_liveprog4_file),
        )
        slots.forEachIndexed { i, (ns, keys) ->
            tmp.root.resolve(files[i]).writeText("desc:$i\n")
            ctx.put(ns, keys.first, true)
            ctx.put(ns, keys.second, files[i])
        }
        val e = engine()
        e.syncAndWait()
        assertEquals(1, e.count("setLiveprogInternal"))
        assertEquals(3, e.count("setLiveprogSlotInternal"))

        e.clearRecords()
        e.reloadLiveprog(tmp.root.resolve("two.eel").absolutePath)
        e.awaitIdle()
        assertEquals(0, e.count("setLiveprogInternal"))
        assertEquals(listOf("setLiveprogSlotInternal(1,true,two.eel,desc:1\n)"), e.calls.filter { !it.startsWith("setChainOrder") })

        // No file named: all four, as before.
        e.clearRecords()
        e.reloadLiveprog(null)
        e.awaitIdle()
        assertEquals(1, e.count("setLiveprogInternal"))
        assertEquals(3, e.count("setLiveprogSlotInternal"))
    }

    @Test
    fun aDragNeverSendsAnOlderValueAfterANewerOneAndTheLastValueLands() {
        val e = engine()
        e.syncAndWait()
        e.clearRecords()
        val before = e.syncRuns

        // 180 slider ticks with a little room between them. No timing is
        // asserted, only what must hold however loaded the machine is.
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        e.onCall = { name -> if (name == "setBassBoost") sent += e.lastArgs.getValue(name) }
        for (i in 1..180) {
            ctx.put(Constants.PREF_BASS, R.string.key_bass_max_gain, 5f + i / 10f)
            e.syncWithPreferences()
            if (i % 10 == 0) Thread.sleep(1)
        }
        e.awaitIdle()

        val runs = e.syncRuns - before
        println("180 slider writes: $runs syncs, ${sent.size} sent")
        // Never more syncs than writes, and the engine got the last value.
        assertTrue("$runs syncs for 180 writes", runs in 1..180)
        assertEquals("setBassBoost(false,23.0)", e.lastArgs["setBassBoost"])
        // Values only ever move forward: a stale one is never sent late.
        val gains = sent.map { it.substringAfter(",").removeSuffix(")").toFloat() }
        assertEquals(gains.sorted(), gains)
    }

    @Test
    fun reportFullSyncTime() {
        val e = engine()
        val t0 = System.nanoTime()
        e.syncAndWait()
        val cold = (System.nanoTime() - t0) / 1e6
        e.clearCache()
        val t1 = System.nanoTime()
        e.syncAndWait()
        val warm = (System.nanoTime() - t1) / 1e6
        println("full sync, first %.1f ms, second %.1f ms (JVM, in-memory prefs, fake engine)".format(cold, warm))
    }

    @Test
    fun beforeSyncRunsOncePerCoalescedRunAndBeforeAnyRead() {
        val e = engine()
        e.syncAndWait()
        val calls = e.beforeSyncCalls.get()
        val runs = e.syncRuns

        // B: the hook ran, F: preferences were read. Every run must be B then F's.
        val events = java.util.concurrent.CopyOnWriteArrayList<Char>()
        e.onBeforeSync = { events += 'B' }
        ctx.onFetch = { events += 'F' }
        for (i in 1..50) {
            ctx.put(Constants.PREF_BASS, R.string.key_bass_max_gain, i.toFloat())
            e.syncWithPreferences()
        }
        e.awaitIdle()
        ctx.onFetch = null

        assertEquals(e.syncRuns - runs, e.beforeSyncCalls.get() - calls)
        val collapsed = events.joinToString("").replace(Regex("F+"), "F")
        assertEquals("BF".repeat(e.syncRuns - runs), collapsed)
    }

    @Test
    fun aSkippedRunSendsNothingAndKeepsItsForcedCardsForTheNextOne() {
        val e = engine()
        e.syncAndWait()
        e.clearRecords()

        e.syncAllowed = false
        e.syncAndWait(arrayOf(Constants.PREF_REVERB))
        assertEquals(emptyList<String>(), e.calls.toList())

        // The engine is back: the card asked for during the skipped run goes out now.
        e.syncAllowed = true
        e.syncAndWait()
        assertEquals(1, e.count("setReverb"))

        // And a request after a skipped run is not lost either.
        e.clearRecords()
        e.syncAllowed = false
        e.syncAndWait()
        e.syncAllowed = true
        ctx.put(Constants.PREF_BASS, R.string.key_bass_max_gain, 9f)
        e.syncAndWait()
        assertEquals("setBassBoost(false,9.0)", e.lastArgs["setBassBoost"])
    }
}
