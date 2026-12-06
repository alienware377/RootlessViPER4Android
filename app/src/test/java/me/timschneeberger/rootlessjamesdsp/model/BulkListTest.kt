package me.timschneeberger.rootlessjamesdsp.model

import androidx.databinding.ObservableArrayList
import androidx.databinding.ObservableList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The EQ screens save on every list change. A load has to reach them once,
 * with the whole curve, and never with an empty list on the way.
 */
class BulkListTest {
    private class Recorder<L : ObservableArrayList<*>>(private val list: L) :
        ObservableList.OnListChangedCallback<L>() {
        var changed = 0
        var other = 0
        var sawEmpty = false
        val sizes = ArrayList<Int>()

        private fun note() {
            if (list.isEmpty()) sawEmpty = true
            sizes.add(list.size)
        }

        override fun onChanged(sender: L) { changed++; note() }
        override fun onItemRangeChanged(sender: L, positionStart: Int, itemCount: Int) { other++; note() }
        override fun onItemRangeInserted(sender: L, positionStart: Int, itemCount: Int) { other++; note() }
        override fun onItemRangeMoved(sender: L, fromPosition: Int, toPosition: Int, itemCount: Int) { other++; note() }
        override fun onItemRangeRemoved(sender: L, positionStart: Int, itemCount: Int) { other++; note() }
    }

    private fun autoEq(n: Int): String {
        val sb = StringBuilder("GraphicEQ: ")
        for (i in 0 until n) sb.append(20 + i * 10).append(' ').append((i % 7) - 3).append("; ")
        return sb.toString()
    }

    @Test
    fun graphicLoadIsOneNotification() {
        val nodes = GraphicEqNodeList()
        nodes.deserialize(autoEq(5))
        val rec = Recorder(nodes)
        nodes.addOnListChangedCallback(rec)

        nodes.deserialize(autoEq(127))

        assertEquals(1, rec.changed)
        assertEquals(0, rec.other)
        assertFalse(rec.sawEmpty)
        assertEquals(listOf(127), rec.sizes)
        assertEquals(127, nodes.size)
    }

    @Test
    fun parametricLoadIsOneNotification() {
        val bands = ParametricEqBandList()
        bands.deserialize("PEQ: 100 3 1 0; 1000 -2 2 0; ")
        val rec = Recorder(bands)
        bands.addOnListChangedCallback(rec)

        bands.deserialize("PEQ: 50 1 1 0; 200 2 1 0; 800 -3 1 0; 4000 4 2 0; ")
        assertEquals(1, rec.changed)
        assertEquals(0, rec.other)
        assertFalse(rec.sawEmpty)
        assertEquals(4, bands.size)

        val apo = bands.toApoString(0.0)
        bands.fromApoString(apo)
        assertEquals(2, rec.changed)
        assertEquals(0, rec.other)
        assertFalse(rec.sawEmpty)
        assertEquals(4, bands.size)
    }

    @Test
    fun contentIsTheSameAsBefore() {
        val text = autoEq(30)
        val nodes = GraphicEqNodeList()
        nodes.deserialize(text)
        assertEquals(30, nodes.size)
        assertEquals(text, nodes.serialize())

        // Entries that do not parse are skipped, as they always were.
        nodes.deserialize("GraphicEQ: 20 1; bad 2; 40; 80 -4; ")
        assertEquals("GraphicEQ: 20 1; 80 -4; ", nodes.serialize())
    }

    @Test
    fun replacingEmptyWithEmptyTellsNobody() {
        val bands = ParametricEqBandList()
        val rec = Recorder(bands)
        bands.addOnListChangedCallback(rec)
        bands.deserialize("PEQ: ")
        bands.replaceWith(emptyList())
        assertEquals(0, rec.changed + rec.other)
    }

    @Test
    fun clearingANonEmptyListStillTellsListeners() {
        val nodes = GraphicEqNodeList()
        nodes.deserialize(autoEq(3))
        val rec = Recorder(nodes)
        nodes.addOnListChangedCallback(rec)
        nodes.deserialize("")
        assertEquals(1, rec.changed)
        assertTrue(nodes.isEmpty())
    }

    @Test
    fun removedListenersStayRemovedAndNormalEditsStillNotify() {
        val nodes = GraphicEqNodeList()
        val kept = Recorder(nodes)
        val gone = Recorder(nodes)
        nodes.addOnListChangedCallback(kept)
        nodes.addOnListChangedCallback(gone)
        nodes.removeOnListChangedCallback(gone)

        nodes.deserialize(autoEq(4))
        nodes.add(GraphicEqNode(1000.0, 2.0))
        nodes.removeAt(0)

        assertEquals(1, kept.changed)
        assertEquals(2, kept.other)
        assertEquals(0, gone.changed + gone.other)

        // The listener is back in place after a bulk load, not duplicated.
        nodes.deserialize(autoEq(2))
        assertEquals(2, kept.changed)
    }
}
