package me.timschneeberger.rootlessjamesdsp.matcheq

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The inputs below copy the shapes real squig.link files have, including the
 * hand-written quirks: suffix spelled "sufix", names given as lists, entries
 * whose files sit under "variants", and commented-out targets.
 */
class SquigTest {

    private val sites = """
        [
          { "username": "achoreviews", "name": "Acho Reviews", "urlType": "subdomain",
            "dbs": [ { "type": "IEMs", "folder": "/" } ] },
          { "username": "aden", "name": "aden", "urlType": "subdomain",
            "dbs": [ { "type": "IEMs", "folder": "/" }, { "type": "Headphones", "folder": "/headphones/" } ] },
          { "username": "aquaphobic", "name": "Aquaphobic", "urlType": "labFolder",
            "dbs": [ { "type": "IEMs", "folder": "/", "deltaReady": "true" } ] },
          { "username": "superreview", "name": "Super* Review", "urlType": "root",
            "dbs": [ { "type": "Earbuds", "folder": "/earbuds/" }, { "type": "IEMs", "folder": "/", "deltaReady": true } ] },
          { "username": "crinacle", "name": "Hangout.Audio", "urlType": "altDomain",
            "altDomain": "https://graph.hangout.audio",
            "dbs": [ { "type": "IEMs", "folder": "/iem/711/" } ] },
          { "username": "bad/../name", "name": "Broken", "urlType": "subdomain",
            "dbs": [ { "type": "IEMs", "folder": "/" } ] }
        ]
    """.trimIndent()

    @Test
    fun `every url type gets its page address`() {
        // Some sites save the list with a byte order mark.
        val dbs = Squig.parseSites(0xFEFF.toChar() + sites)
        val urls = dbs.map { it.baseUrl }
        assertEquals(
            listOf(
                "https://achoreviews.squig.link/",
                "https://aden.squig.link/",
                "https://aden.squig.link/headphones/",
                "https://squig.link/lab/aquaphobic/",
                "https://squig.link/earbuds/",
                "https://squig.link/",
            ), urls)
        assertEquals("Headphones", dbs[2].type)
        assertEquals("Super* Review", dbs[5].site)
    }

    @Test
    fun `sites that refuse downloads and odd user names are left out`() {
        val dbs = Squig.parseSites(sites)
        assertTrue(dbs.none { it.baseUrl.contains("hangout") })
        assertTrue(dbs.none { it.site == "Broken" })
        assertEquals("https://x.example/iem/", Squig.baseUrl("altDomain", "x", "https://x.example/", "iem"))
        assertNull(Squig.baseUrl("altDomain", "x", "http://x.example", "/"))
        assertNull(Squig.baseUrl("somethingNew", "x", null, "/"))
    }

    @Test
    fun `broken json gives nothing instead of failing`() {
        assertTrue(Squig.parseSites("<html>blocked</html>").isEmpty())
        assertTrue(Squig.parsePhoneBook("{ not json").isEmpty())
    }

    private val book = """
        [
          { "name": "7Hz", "phones": [
              {"name":"Aero","file":"7Hz Aero"},
              {"name":"Salnotes Zero","file":"7Hz Zero"} ] },
          { "name": "64 Audio", "phones": [
              { "name": "Aspire 1", "file": ["64 Audio Aspire 1", "64 Audio Aspire 1 shallow"],
                "suffix": ["", "(insert: shallow)"] } ] },
          { "name": "freeryder", "phones": [
              { "name": "Viento B CIEM", "file": ["Viento B", "Viento B Refit"], "sufix": ["Original", "Refit"] } ] },
          { "name": "COZOY", "phones": [
              { "name": ["D1"], "file": ["COZOY D1", "COZOY D1 Stock Tips"], "Sufix": ["D1", "D1 Stock kit tips"] } ] },
          { "name": "ND", "phones": [
              { "name": "DD3", "file": ["ND DD3 100", "ND DD3 010"], "suffix": ["100", "010", "extra"] } ] },
          { "name": "CrinEar", "phones": [
              { "name": "Nightfall", "variants": [
                  { "suffix": "Black Tip", "samples": { "files": ["Nightfall Black Shallow", "Nightfall Black"],
                    "labels": ["Shallow Fit", "Medium Fit"] } } ] },
              { "name": "Nothing to load" } ] }
        ]
    """.trimIndent()

    @Test
    fun `phone book shapes are all read`() {
        val phones = Squig.parsePhoneBook(book)
        assertEquals(listOf("Aero", "Salnotes Zero", "Aspire 1", "Viento B CIEM", "D1", "DD3", "Nightfall"), phones.map { it.name })
        val aero = phones[0]
        assertEquals("7Hz Aero", aero.fullName)
        assertEquals(listOf(SquigVariant("", "7Hz Aero")), aero.variants)

        // An empty suffix is the plain version, named after its file.
        assertEquals(listOf("64 Audio Aspire 1", "(insert: shallow)"), phones[2].variants.map { it.label })
        assertEquals(listOf("Original", "Refit"), phones[3].variants.map { it.label })
        assertEquals("COZOY D1", phones[4].fullName)
        assertEquals(listOf("D1", "D1 Stock kit tips"), phones[4].variants.map { it.label })
        // A suffix list of the wrong length is not trusted.
        assertEquals(listOf("ND DD3 100", "ND DD3 010"), phones[5].variants.map { it.label })
        assertEquals(
            listOf(SquigVariant("Black Tip, Shallow Fit", "Nightfall Black Shallow"),
                SquigVariant("Black Tip, Medium Fit", "Nightfall Black")),
            phones[6].variants)
    }

    @Test
    fun `brand is not repeated when the name already has it`() {
        assertEquals("Moondrop Aria", SquigPhone("Moondrop", "Moondrop Aria", emptyList()).fullName)
        assertEquals("Aria", SquigPhone("", "Aria", emptyList()).fullName)
    }

    @Test
    fun `config script is found and made absolute`() {
        val base = "https://aden.squig.link/headphones/"
        assertEquals("https://aden.squig.link/assets/js/config_hp.js",
            Squig.configScriptUrl("""<script src="../assets/js/config_hp.js"></script>""", base))
        assertEquals("https://graph.hangout.audio/iem/711/config_premium.js",
            Squig.configScriptUrl("""<script type="text/javascript" src='config_premium.js?v=3'></script>""",
                "https://graph.hangout.audio/iem/711/"))
        assertNull(Squig.configScriptUrl("""<script src="graphtool.js"></script>""", base))
    }

    @Test
    fun `targets come from the config, without the commented ones`() {
        val js = """
            const init_phones = ["Super 22 Target"], // not a target list
                  DIR = "../data/";                 // where graphs live
            const targets = [
                { type:"Δ" , files: [ "∆ 5128DF",
            //        "∆ Harman MoA 2025",
                    "∆ JM-1 - 10dB Tilt" ] },
            /*  { type:"Old", files:["Gone"] }, */
                { type:"Reviewer", files:["Acho Reviews","Super \"Quoted\" Review"] },
                { type:'Preference', files:['Harman', "Rtings"] }
            ];
            const other = ["not", "this"];
        """.trimIndent()
        val t = Squig.parseTargets(js, "https://timmyv.squig.link/iems/")!!
        assertEquals("https://timmyv.squig.link/data/", t.dataUrl)
        assertEquals(listOf("Δ", "Reviewer", "Preference"), t.groups.map { it.first })
        assertEquals(listOf("∆ 5128DF", "∆ JM-1 - 10dB Tilt"), t.groups[0].second)
        assertEquals(listOf("Acho Reviews", "Super \"Quoted\" Review"), t.groups[1].second)
        assertEquals(listOf("Harman", "Rtings"), t.groups[2].second)
        assertEquals("https://timmyv.squig.link/data/Harman%20Target.txt", Squig.targetUrl(t, "Harman"))
    }

    @Test
    fun `data folder defaults to data next to the page`() {
        val t = Squig.parseTargets("""const targets = [ { type:"A", files:["X"] } ];""", "https://squig.link/lab/aquaphobic/")!!
        assertEquals("https://squig.link/lab/aquaphobic/data/", t.dataUrl)
        assertNull(Squig.parseTargets("const targets = [];", "https://squig.link/"))
        assertNull(Squig.parseTargets("no targets here", "https://squig.link/"))
    }

    @Test
    fun `measurement urls encode the file name`() {
        val db = SquigDb("Super* Review", "IEMs", "https://squig.link/")
        assertEquals(
            listOf(
                "https://squig.link/data/64%20Audio%20Aspire%201%20L.txt",
                "https://squig.link/data/64%20Audio%20Aspire%201%20R.txt",
                "https://squig.link/data/64%20Audio%20Aspire%201.txt",
            ),
            Squig.measurementUrls(db, "64 Audio Aspire 1"))
    }

    @Test
    fun `channels are averaged in dB on the grid`() {
        val f = doubleArrayOf(20.0, 100.0, 1000.0, 10000.0, 20000.0)
        val left = FrequencyCurve(f, DoubleArray(5) { 80.0 })
        val right = FrequencyCurve(f, DoubleArray(5) { 90.0 })
        val avg = Squig.average(listOf(left, right))
        assertEquals(Curves.grid.size, avg.size)
        avg.gain.forEach { assertEquals(85.0, it, 1e-9) }
        assertTrue(Squig.average(listOf(left)) === left)
    }

    @Test
    fun `search needs every word and puts the closest names first`() {
        val a = SquigDb("A", "IEMs", "https://a.squig.link/")
        val b = SquigDb("B", "Headphones", "https://b.squig.link/headphones/")
        val v = listOf(SquigVariant("", "f"))
        val books = listOf(
            a to listOf(SquigPhone("Moondrop", "Aria 2", v), SquigPhone("Moondrop", "Blessing 2", v),
                SquigPhone("Moondrop", "Aria Snow Edition", v)),
            b to listOf(SquigPhone("Sennheiser", "HD 600", v), SquigPhone("Moondrop", "Para", v)),
        )
        assertEquals(listOf("Moondrop Aria 2", "Moondrop Aria Snow Edition"),
            Squig.search(books, "moondrop aria").map { it.phone.fullName })
        assertEquals(listOf("Moondrop Aria 2"), Squig.search(books, "ARIA-2").map { it.phone.fullName })
        assertEquals("B", Squig.search(books, "hd 600 ").single().db.site)
        // Spacing aside, both ways round.
        assertEquals("Sennheiser HD 600", Squig.search(books, "HD600").single().phone.fullName)
        assertEquals(listOf("Moondrop Aria 2"), Squig.search(books, "aria2").map { it.phone.fullName })
        assertTrue(Squig.search(books, "   ").isEmpty())
        assertEquals(1, Squig.search(books, "moondrop", limit = 1).size)
    }

    @Test
    fun `rigs map to targets AutoEq recommends`() {
        assertEquals("AutoEq in-ear", AutoEqTargets.recommended(Squig.rigFor("IEMs"))?.label)
        assertEquals("Harman over-ear 2018", AutoEqTargets.recommended(Squig.rigFor("Headphones"))?.label)
        assertEquals("JM-1 with Harman filters", AutoEqTargets.recommended(Squig.rigFor("5128"))?.label)
        assertNull(Squig.rigFor("Speakers"))
    }
}
