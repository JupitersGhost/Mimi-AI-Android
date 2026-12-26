package com.chirasu.mimiai.network

import com.chirasu.mimiai.data.MemoryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plain JVM tests — [MemoryRanker] deliberately has no Android dependencies, so `gradlew test`
 * runs these without an emulator.
 */
class MemoryRankerTest {

    private fun mem(id: Long, text: String, createdAt: Long, pinned: Boolean = false) =
        MemoryEntity(id = id, characterId = "c1", text = text, createdAt = createdAt, pinned = pinned)

    private val library = listOf(
        mem(1, "He plays a Fender Telecaster and records guitar parts in Reaper", 100),
        mem(2, "His sister Ana is finishing a nursing degree in Tampa", 200),
        mem(3, "He is allergic to shellfish", 300),
        mem(4, "Runs a llama.cpp server on a GTX 1080 Ti in the basement", 400),
        mem(5, "Prefers short replies without bullet points", 500, pinned = true),
        mem(6, "He drinks his coffee black, no sugar", 600),
        mem(7, "Working on an Android app called Mimi with a Room database", 700),
        mem(8, "His dog Pepper is a rescue beagle who hates thunderstorms", 800),
        mem(9, "He was a bass player before he switched to guitar", 900),
        mem(10, "Bought a used Yamaha keyboard last spring", 1000),
    )

    private fun ids(list: List<MemoryEntity>) = list.map { it.id }

    @Test
    fun `relevant memory outranks newer irrelevant ones`() {
        val picked = MemoryRanker.select(library, listOf("is the llama server on the 1080 ti fast enough?"), 5)
        // #4 is the second-oldest entry; under the old recency-only rule it was the last to survive.
        assertEquals(4L, ids(picked).first { it != 5L })
    }

    @Test
    fun `pinned memories are always kept`() {
        val picked = MemoryRanker.select(library, listOf("pepper is freaking out again"), 2)
        assertEquals(listOf(5L, 8L), ids(picked))
    }

    @Test
    fun `irrelevant memories are dropped instead of filling the window`() {
        val picked = MemoryRanker.select(library, listOf("what amp should I get for my telecaster?"), 20)
        // 1 pinned + 1 lexical hit + RECENCY_FLOOR filler, not all ten.
        assertEquals(2 + MemoryRanker.RECENCY_FLOOR, picked.size)
        assertTrue(1L in ids(picked))
    }

    @Test
    fun `no lexical overlap falls back to pinned then newest`() {
        val picked = MemoryRanker.select(library, listOf("hey"), 20)
        assertEquals(listOf(5L, 10L, 9L, 8L), ids(picked))
    }

    @Test
    fun `empty query reproduces the old pinned-then-recency ordering`() {
        val picked = MemoryRanker.select(library, emptyList(), 20)
        assertEquals(listOf(5L, 10L, 9L, 8L), ids(picked))
    }

    @Test
    fun `earlier turns count for less than the turn being answered`() {
        val onlyOlderTurn = MemoryRanker.select(library, listOf("no idea", "pepper is freaking out"), 20)
        val currentTurn = MemoryRanker.select(library, listOf("pepper is freaking out"), 20)
        // Present in both, but the older turn should not be able to outrank a direct hit.
        assertTrue(8L in ids(onlyOlderTurn))
        assertEquals(8L, ids(currentTurn)[1])
    }

    @Test
    fun `plurals and gerunds match their stems`() {
        assertEquals(MemoryRanker.tokenize("guitar"), MemoryRanker.tokenize("guitars"))
        assertEquals(MemoryRanker.tokenize("record"), MemoryRanker.tokenize("recording"))
        assertEquals(MemoryRanker.tokenize("story"), MemoryRanker.tokenize("stories"))
        // Words that merely end in s are left alone.
        assertEquals(setOf("glass"), MemoryRanker.tokenize("glass"))
    }

    @Test
    fun `stopwords and short tokens carry no signal`() {
        assertTrue(MemoryRanker.tokenize("the and but you what how are").isEmpty())
        assertTrue(MemoryRanker.tokenize("a to of it").isEmpty())
        // "wants" is not itself in the list but stems to "want", which is — both forms are filtered.
        assertTrue(MemoryRanker.tokenize("wants").isEmpty())
    }

    @Test
    fun `a common term across memories loses to a rare one`() {
        val shared = listOf(
            mem(1, "Guitar practice happens on Sunday mornings", 100),
            mem(2, "Guitar strings are replaced monthly", 200),
            mem(3, "Guitar amp is a Fender Blues Junior", 300),
            mem(4, "The cat is named Otis", 400),
        )
        // "guitar" is in three of four memories and says almost nothing; "amp" is in one.
        val picked = MemoryRanker.select(shared, listOf("which guitar amp is it"), 4)
        assertEquals(3L, ids(picked).first())
    }

    @Test
    fun `length normalisation stops a rambling memory from winning on volume`() {
        val pair = listOf(
            mem(1, "Espresso machine is a Gaggia Classic", 100),
            mem(
                2,
                "He once wrote a long note about kitchen renovations, tile choices, cabinet " +
                    "hardware, paint colours, the espresso machine, lighting, and the sink",
                200,
            ),
        )
        val picked = MemoryRanker.select(pair, listOf("is the espresso machine still working"), 2)
        assertEquals(1L, ids(picked).first())
    }

    @Test
    fun `limit is respected and never exceeded`() {
        for (limit in 0..12) {
            assertTrue(MemoryRanker.select(library, listOf("guitar server dog coffee"), limit).size <= limit)
            assertTrue(MemoryRanker.select(library, emptyList(), limit).size <= limit)
        }
    }

    @Test
    fun `empty input is handled`() {
        assertTrue(MemoryRanker.select(emptyList(), listOf("anything"), 20).isEmpty())
        assertTrue(MemoryRanker.select(library, listOf("anything"), 0).isEmpty())
    }
}
