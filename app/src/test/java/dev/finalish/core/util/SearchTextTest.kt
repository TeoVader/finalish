package dev.finalish.core.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchTextTest {

    @Test fun `normalize strips diacritics and lowercases`() {
        assertEquals("cafe revision prufung revisao", SearchText.normalize("  Café   Révision  Prüfung   Revisão  ").replace(Regex("\\s+"), " "))
        assertEquals("eclair", SearchText.normalize("Éclair"))
        assertEquals("", SearchText.normalize("   "))
    }

    @Test fun `matches supports multi-token AND across delimiters and metadata`() {
        assertTrue(SearchText.matches("A004 int v2", "A004_C012_Int_Cucina_V2.mov"))
        assertTrue(SearchText.matches("a004 cucina prores", "A004_C012_Int_Cucina_V2.mov", "Apple ProRes 422"))
        assertTrue(SearchText.matches("revision cafe", "Café_Shot_01.mov", "En révision"))
        assertFalse(SearchText.matches("A004 ext v2", "A004_C012_Int_Cucina_V2.mov"))
        assertTrue(SearchText.matches("   ", "Anything.mov"))
    }

    @Test fun `rank orders exact, prefix, boundary, substring and metadata matches`() {
        val exact = SearchText.rank("hero", "hero")!!
        val prefix = SearchText.rank("hero", "hero_cut_v1.mov")!!
        val boundary = SearchText.rank("hero", "A001_hero_cut.mov")!!
        val substring = SearchText.rank("hero", "superheroic.mov")!!
        val metadata = SearchText.rank("hero", "A001_cut.mov", "Hero shot approved")!!

        assertEquals(0, exact)
        assertEquals(1, prefix)
        assertEquals(2, boundary)
        assertEquals(3, substring)
        assertEquals(4, metadata)
        assertTrue(exact < prefix && prefix < boundary && boundary < substring && substring < metadata)
        assertNull(SearchText.rank("missing", "A001_cut.mov", "Hero shot"))
    }

    @Test fun `rank gives boundary score to multi-token delimiter matches`() {
        assertEquals(2, SearchText.rank("A004 int v2", "A004_C012_Int_Cucina_V2.mov"))
        assertEquals(3, SearchText.rank("004 ucina", "A004_C012_Int_Cucina_V2.mov"))
    }
}
