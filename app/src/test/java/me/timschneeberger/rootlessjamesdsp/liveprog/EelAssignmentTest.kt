package me.timschneeberger.rootlessjamesdsp.liveprog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class EelAssignmentTest {
    private fun number(key: String, value: Float = 3f) =
        EelNumberRangeProperty(key, "Gain", null, value, 0f, 10f, 0.1f)

    @Test
    fun suffixOfAnotherNameIsNotTheKey() {
        val script = "@init\nwetgain = 1;\ngain = 3;\n"
        assertEquals(3f, EelNumberRangeProperty.findVariable("gain", script))
        val changed = number("gain").also { it.value = 5f }.manipulateProperty(script)
        assertEquals("@init\nwetgain = 1;\ngain = 5.00;\n", changed)
    }

    @Test
    fun memberOfAnObjectIsNotTheKey() {
        val script = "this.gain = 1;\nother.gain = 2;\ngain = 3;\n"
        assertEquals(3f, EelNumberRangeProperty.findVariable("gain", script))
    }

    @Test
    fun commentedAssignmentIsSkipped() {
        val script = "// gain = 2;\n/* gain = 4;\n gain = 6; */\nx = 1; // gain = 7;\ngain = 3;\n"
        assertEquals(3f, EelNumberRangeProperty.findVariable("gain", script))
        val changed = number("gain").also { it.value = 9f }.manipulateProperty(script)
        assertEquals(script.replace("gain = 3;", "gain = 9.00;"), changed)
    }

    @Test
    fun assignmentInsideAStringIsSkipped() {
        val script = "printf(\"gain = 2;\");\n// \"\ngain = 3;\n"
        assertEquals(3f, EelNumberRangeProperty.findVariable("gain", script))
    }

    @Test
    fun commentMarkerInsideAStringDoesNotHideTheAssignment() {
        val script = "printf(\"http://x\"); gain = 3;\n"
        assertEquals(3f, EelNumberRangeProperty.findVariable("gain", script))
    }

    @Test
    fun firstRealAssignmentWins() {
        val script = "gain = 1;\ngain = 2;\n"
        assertEquals(1f, EelNumberRangeProperty.findVariable("gain", script))
    }

    @Test
    fun missingOrComputedAssignmentIsNotFound() {
        assertNull(EelNumberRangeProperty.findVariable("gain", "wetgain = 1;\n// gain = 2;\ngain = x + 1;\n"))
        assertNull(EelNumberRangeProperty.replaceVariable("gain", "4", "wetgain = 1;\n"))
    }

    @Test
    fun keyWithRegexCharactersIsTakenLiterally() {
        assertNull(EelNumberRangeProperty.findVariable("g.in", "gain = 3;\n"))
        assertEquals(3f, EelNumberRangeProperty.findVariable("slider1", "slider10 = 7;\nslider1 = 3;\n"))
    }

    @Test
    fun listPropertyUsesTheSameRule() {
        val script = "xmode = 2;\n// mode = 0;\nmode = 1;\n"
        assertEquals("xmode = 2;\n// mode = 0;\nmode = 2;\n", EelListProperty.replaceVariable("mode", "2", script))
    }

    /** The bundled scripts must keep reading the same values as the plain pattern gave. */
    @Test
    fun bundledScriptsReadTheSameValues() {
        val dir = File("src/main/assets/Liveprog")
        val files = dir.listFiles { f -> f.name.endsWith(".eel") }
        assertNotNull(files)
        var checked = 0
        for (f in files!!.sortedBy { it.name }) {
            val contents = f.readText()
            for (line in contents.lines()) {
                val prop = EelPropertyFactory.create(line, contents) ?: continue
                val old = """${prop.key}\s*=\s*(-?\d+\.?\d*)\s*;""".toRegex().find(contents)
                assertNotNull("${f.name}: ${prop.key}", old)
                val oldValue = old!!.groups[1]!!.value.toFloat()
                val newValue = if (prop is EelListProperty) {
                    EelListProperty.findVariable(prop.key, contents)!!.toFloat()
                } else {
                    EelNumberRangeProperty.findVariable(prop.key, contents)!!
                }
                assertEquals("${f.name}: ${prop.key}", oldValue, newValue, 0f)
                checked++
            }
        }
        assertTrue("only $checked properties found", checked > 20)
    }
}
