package me.timschneeberger.rootlessjamesdsp.liveprog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EelParserTest {
    private val script = """
        desc:Test script
        gain:0<-12,12,0.5>Gain (dB)
        mode:1<0,2,1{Off,Soft,Hard}>Mode
        noise = 3;
        @init
        gain = 2.5;
        mode = 2;
    """.trimIndent()

    private fun parse(text: String) = EelParser().apply {
        contents = text
        parse()
    }

    @Test
    fun `range and list properties are found in script order`() {
        val props = parse(script).properties
        assertEquals(listOf("gain", "mode"), props.map { it.key })
        assertTrue(props[0] is EelNumberRangeProperty<*> && props[0] !is EelListProperty)
        assertTrue(props[1] is EelListProperty)
    }

    @Test
    fun `list property keeps its options and current value`() {
        val list = parse(script).properties.filterIsInstance<EelListProperty>().single()
        assertEquals(listOf("Off", "Soft", "Hard"), list.options)
        assertEquals(2, list.value)
        assertEquals("Mode", list.description)
    }

    @Test
    fun `range property reads the value assigned in the script`() {
        val range = parse(script).properties.first() as EelNumberRangeProperty<*>
        assertEquals("2.50", range.valueAsString())
        assertEquals(-12f, range.minimum.toFloat(), 0f)
        assertEquals(12f, range.maximum.toFloat(), 0f)
    }

    @Test
    fun `lines that define no property give none`() {
        assertTrue(parse("desc:Nothing\nx = 1;\n").properties.isEmpty())
    }
}
