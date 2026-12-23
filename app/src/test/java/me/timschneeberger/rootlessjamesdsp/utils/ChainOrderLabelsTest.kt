package me.timschneeberger.rootlessjamesdsp.utils

import me.timschneeberger.rootlessjamesdsp.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ChainOrderLabelsTest {

    @Test
    fun `the arbitrary response equalizer row also names the parametric equalizer`() {
        assertEquals(
            listOf(R.string.geq_enable, R.string.peq_enable),
            ChainOrderLabels.titles[ChainOrderLabels.ARBITRARY_EQ]
        )
    }

    @Test
    fun `a shared row joins its names and a plain row shows one`() {
        val names = mapOf(
            R.string.geq_enable to "Arbitrary response equalizer",
            R.string.peq_enable to "Parametric equalizer",
            R.string.v4a_eq_title to "FIR equalizer",
        )
        assertEquals(
            "Arbitrary response equalizer + Parametric equalizer",
            ChainOrderLabels.label(ChainOrderLabels.ARBITRARY_EQ) { names.getValue(it) }
        )
        assertEquals("FIR equalizer", ChainOrderLabels.label(9) { names.getValue(it) })
    }

    @Test
    fun `every stage in the default chain has a name`() {
        ChainOrder.DEFAULT.forEach { id ->
            assertTrue("stage $id has no name", ChainOrderLabels.titles[id].orEmpty().isNotEmpty())
        }
    }

    @Test
    fun `every engine stage is listed once and nothing else is`() {
        assertEquals((0 until engineEffectCount()).toList(), ChainOrderLabels.titles.keys.toList())
    }

    @Test
    fun `no effect name is used by two rows`() {
        val all = ChainOrderLabels.titles.values.flatten()
        assertEquals(all.size, all.toSet().size)
    }

    /** JDSP_EFX_COUNT, counted from enum JdspEffectId in the C header. */
    private fun engineEffectCount(): Int {
        val header = File("src/main/cpp/libjamesdsp/Main/libjamesdsp/jni/jamesdsp/jdsp/jdsp_header.h").readText()
        val body = Regex("""enum JdspEffectId\s*\{(.*?)\};""", RegexOption.DOT_MATCHES_ALL)
            .find(header)!!.groupValues[1]
        var next = 0
        for (raw in body.lines()) {
            val line = raw.substringBefore("//").trim().trimEnd(',')
            if (!line.startsWith("JDSP_EFX_")) continue
            val name = line.substringBefore("=").trim()
            val value = line.substringAfter("=", "").trim().toIntOrNull() ?: next
            if (name == "JDSP_EFX_COUNT") return value
            next = value + 1
        }
        error("JDSP_EFX_COUNT not found")
    }
}
