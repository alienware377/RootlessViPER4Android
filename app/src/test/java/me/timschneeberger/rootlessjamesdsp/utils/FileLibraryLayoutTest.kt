package me.timschneeberger.rootlessjamesdsp.utils

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Random

class FileLibraryLayoutTest {
    private fun header(name: String) = FileLibraryLayout.HEADER + name

    // The merge as it was written before, with List.contains in both directions
    private fun reference(tokens: List<String>, existing: List<String>): List<String> {
        val known = tokens.filter { it.startsWith(FileLibraryLayout.HEADER) || existing.contains(it) }
        val unseen = existing.filter { !tokens.contains(it) }
        return unseen + known
    }

    @Test
    fun `new files go to the top and deleted ones drop out`() {
        val tokens = listOf("a", header("Group"), "b", "gone", "c")
        val merged = FileLibraryLayout.mergeTokens(tokens, listOf("a", "b", "c", "new1", "new2"))
        assertEquals(listOf("new1", "new2", "a", header("Group"), "b", "c"), merged)
    }

    @Test
    fun `a header with no files left stays`() {
        val tokens = listOf(header("Empty"), "x")
        assertEquals(listOf(header("Empty")), FileLibraryLayout.mergeTokens(tokens, emptyList()))
    }

    @Test
    fun `an empty layout takes the files in the order given`() {
        assertEquals(listOf("b", "a"), FileLibraryLayout.mergeTokens(emptyList(), listOf("b", "a")))
    }

    @Test
    fun `an unchanged layout comes back as it was`() {
        val tokens = listOf("a", header("G"), "b")
        assertEquals(tokens, FileLibraryLayout.mergeTokens(tokens, listOf("a", "b")))
    }

    @Test
    fun `the merge matches the earlier one on random layouts`() {
        val rnd = Random(7)
        repeat(300) {
            val pool = (0 until 60).map { "file$it" }
            val existing = pool.filter { rnd.nextInt(3) != 0 }.shuffled(rnd)
            val tokens = (pool.filter { rnd.nextInt(3) != 0 }.shuffled(rnd) +
                (0 until rnd.nextInt(4)).map { header("g$it") }).shuffled(rnd)
            assertEquals(reference(tokens, existing), FileLibraryLayout.mergeTokens(tokens, existing))
        }
    }

    @Test
    fun `a pack of a thousand files merges quickly`() {
        val existing = (0 until 1000).map { "ir_$it" }
        val tokens = existing.shuffled(Random(1)) + header("g")
        val t0 = System.nanoTime()
        repeat(100) { FileLibraryLayout.mergeTokens(tokens, existing) }
        val fastMs = (System.nanoTime() - t0) / 1e6 / 100
        val t1 = System.nanoTime()
        repeat(10) { reference(tokens, existing) }
        val slowMs = (System.nanoTime() - t1) / 1e6 / 10
        println("merge of 1000 files: now %.3f ms, before %.3f ms".format(fastMs, slowMs))
        assertEquals(reference(tokens, existing), FileLibraryLayout.mergeTokens(tokens, existing))
    }
}
