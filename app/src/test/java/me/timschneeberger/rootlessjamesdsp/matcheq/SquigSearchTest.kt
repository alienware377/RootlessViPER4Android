package me.timschneeberger.rootlessjamesdsp.matcheq

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Random

/** The search must give the same list, in the same order, as the plain "score everything, sort, take" version. */
class SquigSearchTest {

    /** The search as it was written before it kept only the best hits. */
    private fun reference(books: List<Pair<SquigDb, List<SquigPhone>>>, query: String, limit: Int): List<SquigHit> {
        val words = Squig.normalize(query).split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val q = words.joinToString(" ")
        val qCompact = words.joinToString("")
        val scored = ArrayList<Pair<Int, SquigHit>>()
        for ((db, phones) in books) {
            for (p in phones) {
                if (!words.all { p.searchText.contains(it) }) continue
                val full = p.searchName
                val fullCompact = full.replace(" ", "")
                val score = when {
                    full == q || fullCompact == qCompact -> 0
                    full.startsWith(q) || fullCompact.startsWith(qCompact) -> 1
                    words.all { w -> full.split(' ').any { it.startsWith(w) } } -> 2
                    else -> 3
                }
                scored.add(score to SquigHit(db, p))
            }
        }
        return scored.sortedWith(compareBy({ it.first }, { it.second.phone.fullName.lowercase() }, { it.second.db.site.lowercase() }))
            .take(limit).map { it.second }
    }

    private val brands = listOf("Acme", "Moondrop", "Sennheiser", "7Hz", "Final", "Tin HiFi", "Etymotic", "KZ", "")
    private val models = listOf("One", "HD 600", "HD600", "Blessing 2", "Aria", "Zero Red", "ER2XR", "T2 Plus", "Pro X", "Edge")
    private val tips = listOf("", "foam", "silicone", "Sample A", "Sample B")

    private fun phones(rnd: Random, n: Int) = List(n) {
        val brand = brands[rnd.nextInt(brands.size)]
        val name = models[rnd.nextInt(models.size)] + if (rnd.nextInt(4) == 0) " " + (1 + rnd.nextInt(3)) else ""
        val variants = List(1 + rnd.nextInt(2)) { SquigVariant(tips[rnd.nextInt(tips.size)], "$brand $name $it") }
        SquigPhone(brand, name, variants)
    }

    private fun books(seed: Long, dbs: Int, per: Int): List<Pair<SquigDb, List<SquigPhone>>> {
        val rnd = Random(seed)
        // Site names that differ only in case, so the site tie-break is exercised too.
        val sites = listOf("Alpha", "alpha", "Beta", "gamma", "Delta")
        return List(dbs) { SquigDb(sites[it % sites.size], "IEMs", "https://s$it.example/") to phones(rnd, per) }
    }

    @Test
    fun sameListAsThePlainVersionForManyQueries() {
        val b = books(1, 5, 400)
        val queries = listOf(
            "a", "e", "hd", "hd 600", "hd600", "HD  600", "acme", "acme one", "one", "blessing", "blessing2",
            "7hz", "tin", "zero red", "er2", "pro", "x", "foam", "sample b", "zzz", "kz edge", " ", "",
            "final one", "t2 plus", "moondrop aria",
        )
        for (limit in listOf(1, 7, 50, 300, 100000))
            for (q in queries)
                assertEquals("'$q' limit $limit", reference(b, q, limit).map { it.db to it.phone }, Squig.search(b, q, limit).map { it.db to it.phone })
    }

    @Test
    fun duplicateNamesKeepTheirScanOrder() {
        val p = { SquigPhone("Acme", "One", listOf(SquigVariant("", "f"))) }
        val b = listOf(
            SquigDb("S", "IEMs", "https://a.example/") to List(5) { p() },
            SquigDb("S", "IEMs", "https://b.example/") to List(5) { p() },
        )
        val got = Squig.search(b, "acme one", 7)
        assertEquals(reference(b, "acme one", 7).map { it.db to System.identityHashCode(it.phone) },
            got.map { it.db to System.identityHashCode(it.phone) })
    }

    @Test
    fun aSupersededSearchStopsWhenAskedTo() {
        val b = books(2, 5, 2000)
        var calls = 0
        try {
            Squig.search(b, "a", 300) { calls++; if (calls == 3) throw IllegalStateException("cancelled") }
            fail("should have been stopped")
        } catch (e: IllegalStateException) {
            assertEquals(3, calls)
        }
        // Checked every few hundred phones, not on every one.
        assertTrue(calls < 100)
    }

    @Test
    fun theCheckIsNotCalledForAnEmptyQuery() {
        val b = books(3, 1, 100)
        assertEquals(emptyList<SquigHit>(), Squig.search(b, " ") { fail() })
    }
}
