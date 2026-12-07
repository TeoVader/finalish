package dev.finalish.core.network

import dev.finalish.core.model.Links
import dev.finalish.core.model.PageEnvelope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class PagingTest {
    /** Three pages of two items each, chained by `links.next` the way Frame.io returns them. */
    private val pages = mapOf(
        null to PageEnvelope(listOf(1, 2), Links("/v4/accounts/a/folders/f/children?page_size=2&after=c1")),
        "c1" to PageEnvelope(listOf(3, 4), Links("https://api.frame.io/v4/accounts/a/folders/f/children?after=c2&page_size=2")),
        "c2" to PageEnvelope(listOf(5, 6), Links(null)),
    )

    @Test
    fun `reads every page in order`() = runBlocking {
        val asked = mutableListOf<String>()
        val partials = mutableListOf<List<Int>>()
        val all = allPages(
            first = { pages.getValue(null) },
            next = { asked += it; pages.getValue(it) },
            partial = { partials += it },
        )
        assertEquals(listOf(1, 2, 3, 4, 5, 6), all)
        assertEquals(listOf("c1", "c2"), asked)
        assertEquals(listOf(listOf(1, 2), listOf(1, 2, 3, 4)), partials)
    }

    @Test
    fun `a single page makes one call`() = runBlocking {
        var calls = 0
        val all = allPages<Int>(first = { PageEnvelope(listOf(7)) }, next = { calls++; PageEnvelope() })
        assertEquals(listOf(7), all)
        assertEquals(0, calls)
    }

    @Test
    fun `stops once the limit is reached`() = runBlocking {
        val all = allPages(first = { pages.getValue(null) }, next = { pages.getValue(it) }, limit = 3)
        assertEquals(listOf(1, 2, 3, 4), all)
    }

    @Test
    fun `stops when a page repeats its own cursor`() = runBlocking {
        val asked = mutableListOf<String>()
        val all = allPages(
            first = { PageEnvelope(listOf(1), Links("/x?after=c1")) },
            next = { asked += it; PageEnvelope(listOf(2), Links("/x?after=c1")) },
        )
        assertEquals(listOf(1, 2), all)
        assertEquals(listOf("c1"), asked)
    }

    @Test
    fun `stops when cursors go round in a cycle`() = runBlocking {
        val asked = mutableListOf<String>()
        val cycle = mapOf(
            "c1" to PageEnvelope(listOf(2), Links("/x?after=c2")),
            "c2" to PageEnvelope(listOf(3), Links("/x?after=c1")),
        )
        val all = allPages(
            first = { PageEnvelope(listOf(1), Links("/x?after=c1")) },
            next = { asked += it; cycle.getValue(it) },
        )
        assertEquals(listOf(1, 2, 3), all)
        assertEquals(listOf("c1", "c2"), asked)
    }

    @Test
    fun `reads on past an empty page with a new cursor`() = runBlocking {
        val asked = mutableListOf<String>()
        val rest = mapOf(
            "c1" to PageEnvelope(emptyList(), Links("/x?after=c2")),
            "c2" to PageEnvelope(listOf(2), Links(null)),
        )
        val all = allPages(
            first = { PageEnvelope(listOf(1), Links("/x?after=c1")) },
            next = { asked += it; rest.getValue(it) },
        )
        assertEquals(listOf(1, 2), all)
        assertEquals(listOf("c1", "c2"), asked)
    }

    @Test
    fun `reads on past an empty first page with a next link`() = runBlocking {
        val all = allPages(
            first = { PageEnvelope(emptyList(), Links("/x?after=c1")) },
            next = { PageEnvelope(listOf(1), Links(null)) },
        )
        assertEquals(listOf(1), all)
    }

    @Test
    fun `stops at empty pages that repeat their cursor`() = runBlocking {
        val asked = mutableListOf<String>()
        val all = allPages<Int>(
            first = { PageEnvelope(emptyList(), Links("/x?after=c1")) },
            next = { asked += it; PageEnvelope(emptyList(), Links("/x?after=c1")) },
        )
        assertEquals(emptyList<Int>(), all)
        assertEquals(listOf("c1"), asked)
    }

    @Test
    fun `cursor comes from a path or a full URL`() {
        assertEquals("abc", afterCursor("/v4/accounts/a/shares?after=abc&page_size=100"))
        assertEquals("x y", afterCursor("https://api.frame.io/v4/x?after=x%20y"))
        assertNull(afterCursor("/v4/accounts/a/shares?page_size=100"))
    }

    @Test
    fun `stops after the page cap when cursors keep changing`() = runBlocking {
        var calls = 0
        val all = allPages(
            first = { PageEnvelope(listOf(0), Links("/x?after=c0")) },
            next = { calls++; PageEnvelope(emptyList<Int>(), Links("/x?after=c$calls")) },
            maxPages = 5,
        )
        assertEquals(listOf(0), all)
        assertEquals(4, calls)
    }

    @Test
    fun `fails at the page cap when asked to, rather than returning a short list`() = runBlocking {
        var calls = 0
        val e = assertThrows(PageCapException::class.java) {
            runBlocking {
                allPages(
                    first = { PageEnvelope(listOf(0), Links("/x?after=c0")) },
                    next = { calls++; PageEnvelope(listOf(calls), Links("/x?after=c$calls")) },
                    limit = Int.MAX_VALUE,
                    maxPages = 3,
                    failAtPageCap = true,
                )
            }
        }
        assertEquals(3, e.pages)
        assertEquals(3, e.items)
    }

    @Test
    fun `a listing that ends exactly at the page cap does not fail`() = runBlocking {
        val all = allPages(
            first = { pages.getValue(null) },
            next = { pages.getValue(it) },
            maxPages = 3,
            failAtPageCap = true,
        )
        assertEquals(listOf(1, 2, 3, 4, 5, 6), all)
    }
}
