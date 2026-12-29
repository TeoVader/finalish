package dev.finalish.core.util

import java.text.Normalizer
import java.util.Locale

/**
 * Shared smart text normalization, multi-token AND matching and relevance ranking.
 * Diacritic-insensitive (`Normalizer.Form.NFD` + strip combining marks) and case-insensitive.
 */
object SearchText {
    private val COMBINING_MARKS = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val WHITESPACE = Regex("\\s+")
    private val DELIMITERS = setOf('_', '-', '.', ' ', '/', '\\', '(', ')', '[', ']')

    /** Strips diacritics, lowercases in [Locale.ROOT] and trims outer whitespace. */
    fun normalize(text: String): String {
        if (text.isEmpty()) return ""
        val decomposed = Normalizer.normalize(text, Normalizer.Form.NFD)
        return COMBINING_MARKS.replace(decomposed, "").lowercase(Locale.ROOT).trim()
    }

    /** Normalized non-blank whitespace-separated tokens of [query]. */
    fun tokens(query: String): List<String> {
        val norm = normalize(query)
        if (norm.isEmpty()) return emptyList()
        return norm.split(WHITESPACE).filter { it.isNotEmpty() }
    }

    /** True when every token of [query] matches at least one of [fields] (multi-token AND). */
    fun matches(query: String, vararg fields: String?): Boolean {
        val toks = tokens(query)
        if (toks.isEmpty()) return true
        val normFields = fields.mapNotNull { it?.takeIf(String::isNotBlank)?.let(::normalize) }
        if (normFields.isEmpty()) return false
        return toks.all { tok -> normFields.any { tok in it } }
    }

    /** True when [a] and [b] are equal after diacritic/case normalization. */
    fun equalsNormalized(a: String?, b: String?): Boolean {
        if (a == null || b == null) return false
        return normalize(a) == normalize(b)
    }

    /**
     * Relevance rank for [query] against [primary] (e.g. file name) and [secondary] metadata fields.
     * Returns `null` when not all tokens match, or a lower-is-better rank:
     * - `0`: exact match on [primary]
     * - `1`: prefix match on [primary]
     * - `2`: word / delimiter boundary match on [primary] (every token starts at index 0 or after `_`, `-`, `.`, space, `/`)
     * - `3`: substring match on [primary] (all tokens inside [primary])
     * - `4`: match using [secondary] metadata / author / status / codec fields
     */
    fun rank(query: String, primary: String, vararg secondary: String?): Int? {
        val qNorm = normalize(query)
        if (qNorm.isEmpty()) return 0
        val toks = qNorm.split(WHITESPACE).filter { it.isNotEmpty() }
        if (toks.isEmpty()) return 0
        val pNorm = normalize(primary)
        val allInPrimary = toks.all { it in pNorm }
        if (allInPrimary) {
            return when {
                pNorm == qNorm -> 0
                pNorm.startsWith(qNorm) -> 1
                toks.all { startsAtBoundary(pNorm, it) } -> 2
                else -> 3
            }
        }
        val sNorms = secondary.mapNotNull { it?.takeIf(String::isNotBlank)?.let(::normalize) }
        if (sNorms.isEmpty()) return null
        val matchedAll = toks.all { tok -> tok in pNorm || sNorms.any { tok in it } }
        return if (matchedAll) 4 else null
    }

    /** True when [token] occurs in [normalized] at index 0 or immediately after a delimiter. */
    internal fun startsAtBoundary(normalized: String, token: String): Boolean {
        if (token.isEmpty()) return true
        var idx = normalized.indexOf(token)
        while (idx >= 0) {
            if (idx == 0 || normalized[idx - 1] in DELIMITERS) return true
            idx = normalized.indexOf(token, idx + 1)
        }
        return false
    }
}
