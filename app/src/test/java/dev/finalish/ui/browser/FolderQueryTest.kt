package dev.finalish.ui.browser

import dev.finalish.core.model.Asset
import dev.finalish.core.model.MetadataField
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

class FolderQueryTest {
    private fun status(name: String) = MetadataField(
        fieldType = "select", name = "Status",
        value = buildJsonArray { add(buildJsonObject { put("id", name); put("display_name", name) }) },
    )
    private fun file(name: String, bitrate: Double?, status: String? = null) = Asset(
        id = name, type = "file", name = name,
        metadata = listOfNotNull(
            bitrate?.let { MetadataField(fieldType = "number", name = "Bit Rate", value = JsonPrimitive(it)) },
            status?.let(::status),
        ),
    )

    private val a = file("a.mp4", 30_000_000.0, "Approved")
    private val b = file("b.mp4", 5_000_000.0, "Needs Review")
    private val c = file("c.mp4", null)

    @Test fun numberFilters() {
        val f = FieldFilter("Bit Rate", FilterOp.Greater, "10000000")
        assertEquals(listOf(a), listOf(a, b, c).filter { f.matches(it) })
        assertEquals(listOf(c), listOf(a, b, c).filter { FieldFilter("Bit Rate", FilterOp.Empty).matches(it) })
    }

    @Test fun choiceFilters() {
        assertEquals(listOf(a), listOf(a, b, c).filter { FieldFilter("Status", FilterOp.Is, "approved").matches(it) })
        assertEquals(listOf(b, c), listOf(a, b, c).filter { FieldFilter("Status", FilterOp.IsNot, "Approved").matches(it) })
        assertEquals(listOf(b), listOf(a, b, c).filter { FieldFilter(NAME_FIELD, FilterOp.Contains, "B.MP").matches(it) })
    }

    @Test fun sortByFieldKeepsEmptiesLast() {
        assertEquals(listOf(b, a, c), listOf(c, a, b).sortedWith(fieldComparator("Bit Rate", descending = false)))
        assertEquals(listOf(a, b, c), listOf(c, b, a).sortedWith(fieldComparator("Bit Rate", descending = true)))
    }

    @Test fun fieldsListed() {
        val fields = fieldsIn(listOf(a, b, c))
        assertEquals(listOf(NAME_FIELD, "Bit Rate", "Status"), fields.map { it.name })
        assertEquals(listOf("Approved", "Needs Review"), fields.first { it.name == "Status" }.options)
    }

    @Test fun versionStackHeadMetadataParticipatesInFieldsFiltersAndSorting() {
        val stack = Asset(
            id = "stack1", type = "version_stack", name = "Hero Cut",
            headVersion = file("Hero_v3.mov", 25_000_000.0, "Approved"),
        )
        val fields = fieldsIn(listOf(stack))
        assertEquals(listOf(NAME_FIELD, "Bit Rate", "Status"), fields.map { it.name })
        assertEquals("Approved", stack.fieldText("Status"))
        assertEquals(listOf(stack), listOf(stack, b).filter { FieldFilter("Status", FilterOp.Is, "Approved").matches(it) })
        assertEquals(listOf(stack, b), listOf(b, stack).sortedWith(fieldComparator("Bit Rate", descending = true)))
    }

    @Test fun userFieldPopulatesOptionsAndMatchesByUserId() {
        val alice = dev.finalish.core.model.User(id = "u-alice", name = "Alice Rossi")
        val bob = dev.finalish.core.model.User(id = "u-bob", name = "Bob Chen")
        fun assignee(vararg ids: String) = MetadataField(
            fieldType = "user_multi", name = "Assignee",
            value = buildJsonArray { ids.forEach { id -> add(buildJsonObject { put("id", id) }) } },
        )
        val f1 = Asset(id = "1", name = "a.mov", metadata = listOf(assignee("u-alice")))
        val f2 = Asset(id = "2", name = "b.mov", metadata = listOf(assignee("u-bob")))
        val f3 = Asset(id = "3", name = "c.mov", metadata = listOf(assignee()))

        val fields = fieldsIn(listOf(f1, f2, f3), people = listOf(alice, bob))
        val assigneeInfo = fields.first { it.name == "Assignee" }
        assertEquals(listOf(FieldOption("u-alice", "Alice Rossi"), FieldOption("u-bob", "Bob Chen")), assigneeInfo.valueOptions)

        assertEquals(listOf(f1), listOf(f1, f2, f3).filter { FieldFilter("Assignee", FilterOp.Is, "u-alice").matches(it) })
        assertEquals(listOf(f2, f3), listOf(f1, f2, f3).filter { FieldFilter("Assignee", FilterOp.IsNot, "u-alice").matches(it) })
        assertEquals(listOf(f3), listOf(f1, f2, f3).filter { FieldFilter("Assignee", FilterOp.Empty).matches(it) })
    }

    @Test fun dateFieldSupportsBeforeAfterAndChronologicalSort() {
        fun dated(id: String, iso: String?) = Asset(
            id = id, name = "$id.mov",
            metadata = listOfNotNull(iso?.let { MetadataField(fieldType = "date", name = "Shoot Date", value = JsonPrimitive(it)) }),
        )
        val jan = dated("jan", "2026-01-15T10:00:00Z")
        val apr = dated("apr", "2026-04-02T00:00:00Z")
        val dec = dated("dec", "2025-12-20")
        val none = dated("none", null)

        // Chronological order: Dec 2025 -> Jan 2026 -> Apr 2026 -> empty last (not alphabetical Apr -> Dec -> Jan).
        assertEquals(listOf(dec, jan, apr, none), listOf(apr, none, jan, dec).sortedWith(fieldComparator("Shoot Date", descending = false)))
        assertEquals(listOf(apr, jan, dec, none), listOf(dec, none, jan, apr).sortedWith(fieldComparator("Shoot Date", descending = true)))

        assertEquals(listOf(dec), listOf(jan, apr, dec, none).filter { FieldFilter("Shoot Date", FilterOp.Less, "2026-01-01", fieldType = "date").matches(it) })
        assertEquals(listOf(apr), listOf(jan, apr, dec, none).filter { FieldFilter("Shoot Date", FilterOp.Greater, "2026-02-01", fieldType = "date").matches(it) })
        assertEquals(listOf(jan), listOf(jan, apr, dec, none).filter { FieldFilter("Shoot Date", FilterOp.Is, "2026-01-15", fieldType = "date").matches(it) })
    }

    @Test fun dateFieldHandlesIsoOffsetDateTimesChronologically() {
        fun dated(id: String, iso: String) = Asset(
            id = id, name = "$id.mov",
            metadata = listOf(MetadataField(fieldType = "date", name = "Shoot Date", value = JsonPrimitive(iso))),
        )
        // 2026-05-01T23:30:00-05:00 == 2026-05-02T04:30:00Z, which is AFTER 2026-05-02T01:00:00Z.
        val utcEarly = dated("utc", "2026-05-02T01:00:00Z")
        val nyLate = dated("ny", "2026-05-01T23:30:00-05:00")
        val tokyoEarlier = dated("tokyo", "2026-05-02T08:00:00+09:00") // 2026-05-01T23:00:00Z

        assertEquals(
            listOf(tokyoEarlier, utcEarly, nyLate),
            listOf(nyLate, utcEarly, tokyoEarlier).sortedWith(fieldComparator("Shoot Date", descending = false)),
        )
        assertEquals(
            listOf(nyLate),
            listOf(tokyoEarlier, utcEarly, nyLate).filter {
                FieldFilter("Shoot Date", FilterOp.Greater, "2026-05-02T02:00:00Z", fieldType = "date").matches(it)
            },
        )
    }

    @Test fun fieldComparatorIsStrictlyTransitiveOnMixedValidAndInvalidValues() {
        // >= 32 elements exercises TimSort run merging, which throws IllegalArgumentException if non-transitive.
        val mixed = buildList {
            for (i in 0 until 48) {
                val field = when (i % 4) {
                    0 -> MetadataField(fieldType = "date", name = "Custom", value = JsonPrimitive("2026-01-${(i % 28 + 1).toString().padStart(2, '0')}T12:00:00Z"))
                    1 -> MetadataField(fieldType = "date", name = "Custom", value = JsonPrimitive("not-a-date-$i"))
                    2 -> MetadataField(fieldType = "number", name = "Custom", value = JsonPrimitive(i.toDouble()))
                    else -> null
                }
                add(Asset(id = "a$i", name = "a$i.mov", metadata = listOfNotNull(field)))
            }
        }
        val asc = mixed.sortedWith(fieldComparator("Custom", descending = false))
        val desc = mixed.sortedWith(fieldComparator("Custom", descending = true))
        assertEquals(48, asc.size)
        assertEquals(48, desc.size)
        // Empties always stay at the end in both directions.
        assertEquals(12, asc.takeLast(12).count { it.metadata.isEmpty() })
        assertEquals(12, desc.takeLast(12).count { it.metadata.isEmpty() })
    }

    @Test fun humanUnitsParsedTolerantlyWithoutCorruptingPureNumbersOrCustomSizeFields() {
        // Explicit units scale; pure unitless numbers stay untouched.
        assertEquals(15.0, parseNumericFilterValue("Bit Rate", "15")!!, 1e-3)
        assertEquals(15_000_000.0, parseNumericFilterValue("Bit Rate", "15 mbps")!!, 1e-3)
        assertEquals(500_000.0, parseNumericFilterValue("Bit Rate", "500 kbps")!!, 1e-3)
        assertEquals(10_000_000.0, parseNumericFilterValue("Bit Rate", "10000000")!!, 1e-3)

        assertEquals(90.0, parseNumericFilterValue("Duration", "1:30")!!, 1e-3)
        assertEquals(3723.0, parseNumericFilterValue("Duration", "1:02:03")!!, 1e-3)
        assertEquals(90.0, parseNumericFilterValue("Duration", "90s")!!, 1e-3)
        assertEquals(120.0, parseNumericFilterValue("Duration", "2m")!!, 1e-3)
        assertEquals(90.0, parseNumericFilterValue("Duration", "90")!!, 1e-3)

        assertEquals(500_000_000.0, parseNumericFilterValue("File Size", "500 MB")!!, 1e-3)
        assertEquals(1_500_000_000.0, parseNumericFilterValue("File Size", "1.5 GB")!!, 1e-3)
        assertEquals(500.0, parseNumericFilterValue("File Size", "500")!!, 1e-3)

        // Custom numeric field named "Size" (e.g. lens/clothing/print size) is never scaled as file bytes.
        assertEquals(42.0, parseNumericFilterValue("Size", "42")!!, 1e-3)
        org.junit.Assert.assertNull(parseNumericFilterValue("Size", "500 MB"))

        // End-to-end Bit Rate filter using human unit "15 mbps".
        assertEquals(listOf(a), listOf(a, b, c).filter { FieldFilter("Bit Rate", FilterOp.Greater, "15 mbps").matches(it) })
    }

    @Test fun multilingualReviewKindMatchesAcrossLocalesAndExcludesApproved() {
        val statuses = listOf(
            "Needs Review", "Awaiting Approval", "Pending",
            "In revisione", "In attesa di approvazione",
            "Zur Prüfung", "Prüfstatus",
            "En revisión", "En espera de aprobación",
            "En révision", "En attente d'approbation",
            "Em revisão", "Aguardando aprovação",
        )
        statuses.forEach { st ->
            val asset = file("clip.mp4", null, st)
            org.junit.Assert.assertTrue("Expected KindFilter.Review to match '$st'", KindFilter.Review.matches(asset))
        }
        listOf("In Progress", "Approved", "Approvato", "Approuvé").forEach { st ->
            val asset = file("clip.mp4", null, st)
            org.junit.Assert.assertFalse("Expected KindFilter.Review NOT to match '$st'", KindFilter.Review.matches(asset))
        }
    }
}
