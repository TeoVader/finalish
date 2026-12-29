package dev.finalish.ui.browser

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.finalish.R
import dev.finalish.core.model.Asset
import dev.finalish.core.model.MetadataField
import dev.finalish.core.model.User
import dev.finalish.core.util.SearchText
import dev.finalish.ui.viewer.isEmpty
import dev.finalish.ui.viewer.prettyValue
import dev.finalish.ui.viewer.userIds
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Filters and sorting on any field, like the official Filters / Sort by menus. Everything
 * runs on the loaded folder (browse requests already include each file's metadata).
 */
const val NAME_FIELD = "Name"

enum class FilterOp(@StringRes val labelRes: Int, val needsValue: Boolean = true) {
    Contains(R.string.browser_op_contains),
    Is(R.string.browser_op_is),
    IsNot(R.string.browser_op_is_not),
    Greater(R.string.browser_op_greater),
    Less(R.string.browser_op_less),
    Empty(R.string.browser_op_empty, needsValue = false),
    NotEmpty(R.string.browser_op_not_empty, needsValue = false);

    @StringRes
    fun labelResFor(fieldType: String): Int = if (fieldType == "date") {
        when (this) {
            Greater -> R.string.browser_op_after
            Less -> R.string.browser_op_before
            else -> labelRes
        }
    } else labelRes
}

data class FieldFilter(
    val field: String,
    val op: FilterOp,
    val value: String = "",
    /** Human-friendly display value (e.g. a person's name when [value] holds a userId). */
    val displayValue: String? = null,
    val fieldType: String = "",
) {
    /** "Bitrate > 20", "Status is Approved", "Notes is empty". */
    @Composable
    fun label(): String {
        val opLabel = stringResource(op.labelResFor(fieldType))
        val shown = displayValue?.takeIf { it.isNotBlank() } ?: when {
            fieldType == "toggle" && value.equals("Yes", ignoreCase = true) -> stringResource(R.string.viewer_yes)
            fieldType == "toggle" && value.equals("No", ignoreCase = true) -> stringResource(R.string.viewer_no)
            else -> value
        }
        return if (op.needsValue) "$field $opLabel $shown" else "$field $opLabel"
    }
}

/** One selectable option for a filter field ([value] is matched, [label] is shown). */
data class FieldOption(val value: String, val label: String = value)

/** A field as it appears across the folder: its name, type and the options seen. */
data class FieldInfo(
    val name: String,
    val type: String,
    val options: List<String> = emptyList(),
    val valueOptions: List<FieldOption> = options.map { FieldOption(it, it) },
)

private val NUMERIC = setOf("number", "rating")
private val USER_TYPES = setOf("user_single", "user_multi", "users")
private val CHOICE = setOf("select", "select_multi", "toggle") + USER_TYPES

fun opsFor(type: String): List<FilterOp> = when (type) {
    in NUMERIC -> listOf(FilterOp.Greater, FilterOp.Less, FilterOp.Is, FilterOp.Empty, FilterOp.NotEmpty)
    "date" -> listOf(FilterOp.Less, FilterOp.Greater, FilterOp.Is, FilterOp.Empty, FilterOp.NotEmpty)
    in CHOICE -> listOf(FilterOp.Is, FilterOp.IsNot, FilterOp.Empty, FilterOp.NotEmpty)
    else -> listOf(FilterOp.Contains, FilterOp.Is, FilterOp.IsNot, FilterOp.Empty, FilterOp.NotEmpty)
}

/** Metadata of a file or a version stack's head version (falls back to the stack itself if empty). */
internal fun Asset.effectiveMetadata(): List<MetadataField> = media.metadata.ifEmpty { metadata }

/** Users referenced by a user metadata field (extracting id and any embedded name/email). */
internal fun MetadataField.embeddedUsers(): List<User> =
    (value as? JsonArray)?.mapNotNull { el ->
        runCatching {
            val o = el.jsonObject
            val id = o["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
            User(
                id = id,
                name = o["name"]?.jsonPrimitive?.content ?: o["display_name"]?.jsonPrimitive?.content,
                email = o["email"]?.jsonPrimitive?.content,
            )
        }.getOrNull()
    }.orEmpty()

/** Every field present on the files (and version stacks) of a folder, Name first, then alphabetical. */
fun fieldsIn(items: List<Asset>, people: List<User> = emptyList()): List<FieldInfo> {
    val peopleById = linkedMapOf<String, User>()
    people.forEach { u -> u.id?.let { peopleById[it] = u } }
    items.forEach { a ->
        a.creator?.let { u -> u.id?.let { peopleById.putIfAbsent(it, u) } }
        a.media.creator?.let { u -> u.id?.let { peopleById.putIfAbsent(it, u) } }
    }
    val byName = linkedMapOf<String, FieldInfo>()
    items.filterNot { it.isFolder }.forEach { a ->
        a.effectiveMetadata().forEach { f ->
            val old = byName[f.name]
            when (f.fieldType) {
                "select", "select_multi" -> {
                    val opts = f.options.map { it.displayName } + f.selectedOptions.map { it.displayName }
                    val merged = ((old?.options ?: emptyList()) + opts).distinct()
                    byName[f.name] = FieldInfo(f.name, f.fieldType, merged)
                }
                "toggle" -> {
                    byName[f.name] = FieldInfo(f.name, f.fieldType, listOf("Yes", "No"))
                }
                in USER_TYPES -> {
                    val seenUsers = linkedMapOf<String, String>()
                    old?.valueOptions?.forEach { seenUsers[it.value] = it.label }
                    f.embeddedUsers().forEach { u ->
                        val id = u.id ?: return@forEach
                        val resolved = peopleById[id] ?: u
                        val label = resolved.name?.takeIf { it.isNotBlank() } ?: resolved.email?.takeIf { it.isNotBlank() } ?: id
                        seenUsers[id] = label
                    }
                    people.forEach { u ->
                        val id = u.id ?: return@forEach
                        seenUsers[id] = u.displayName
                    }
                    val opts = seenUsers.entries.map { (id, label) -> FieldOption(id, label) }.sortedBy { it.label.lowercase() }
                    byName[f.name] = FieldInfo(f.name, f.fieldType, opts.map { it.label }, opts)
                }
                else -> {
                    byName[f.name] = FieldInfo(f.name, f.fieldType, old?.options ?: emptyList(), old?.valueOptions ?: emptyList())
                }
            }
        }
    }
    return listOf(FieldInfo(NAME_FIELD, "text")) + byName.values.sortedBy { it.name.lowercase() }
}

private fun Asset.field(name: String): MetadataField? = effectiveMetadata().firstOrNull { it.name == name }

/** The value a person reads on the card (Duration as 1:23, toggles as Yes/No). */
fun Asset.fieldText(
    name: String,
    /** "3 people": the UI passes the translated plural; sorting only needs a stable text. */
    people: (Int) -> String = { "$it ${if (it == 1) "person" else "people"}" },
    res: android.content.res.Resources? = null,
): String? =
    if (name == NAME_FIELD) this.name
    else field(name)?.let { f ->
        when {
            f.fieldType in USER_TYPES -> f.userIds().size.takeIf { it > 0 }?.let(people)
            f.isEmpty() -> null
            else -> f.prettyValue(res)
        }
    }

private fun Asset.fieldNumber(name: String): Double? =
    field(name)?.let { it.doubleValue ?: it.intValue?.toDouble() }?.takeIf { it.isFinite() }

private fun Asset.fieldDateInstant(name: String): Instant? =
    field(name)?.takeIf { it.fieldType == "date" }?.textValue?.let(::parseDateInstant)

private fun Asset.isFieldEmpty(name: String): Boolean =
    if (name == NAME_FIELD) this.name.isBlank() else field(name)?.isEmpty() ?: true

/** Parses an ISO-8601 instant, offset datetime or date (`yyyy-MM-dd`, `yyyy/MM/dd`) into a UTC [Instant]. */
internal fun parseDateInstant(raw: String?): Instant? {
    val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    runCatching { OffsetDateTime.parse(s).toInstant() }.getOrNull()?.let { return it }
    runCatching { Instant.parse(s) }.getOrNull()?.let { return it }
    val normalized = s.take(10).replace('/', '-')
    return runCatching { LocalDate.parse(normalized).atStartOfDay().toInstant(ZoneOffset.UTC) }.getOrNull()
}

/** Parses an ISO instant, offset datetime or date into its UTC [LocalDate]. */
internal fun parseLocalDate(raw: String?): LocalDate? {
    val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    runCatching { OffsetDateTime.parse(s).atZoneSameInstant(ZoneOffset.UTC).toLocalDate() }.getOrNull()?.let { return it }
    runCatching { Instant.parse(s).atOffset(ZoneOffset.UTC).toLocalDate() }.getOrNull()?.let { return it }
    val normalized = s.take(10).replace('/', '-')
    return runCatching { LocalDate.parse(normalized) }.getOrNull()
}

/**
 * Tolerant human-unit parser for numeric filter values.
 * Scales values ONLY when the user supplies an explicit unit (or `mm:ss` / `hh:mm:ss` for duration);
 * pure unitless numbers are left untouched so raw numeric fields are never unexpectedly multiplied:
 * - Duration / Start Time / End Time: `"1:30"` (90s), `"01:02:03"` (3723s), `"90s"`, `"2m"`, `"1.5h"`, `"90"` (90)
 * - Bit Rate: `"15 mbps"` (15_000_000 bps), `"500 kbps"` (500_000 bps), `"15000000"` (15_000_000)
 * - File Size: `"500 MB"` (500_000_000 B), `"2.5 GB"` (2_500_000_000 B), `"500 KB"`, `"500"` (500)
 */
fun parseNumericFilterValue(fieldName: String, raw: String): Double? {
    val s = raw.trim().lowercase()
    if (s.isEmpty()) return null
    val fn = fieldName.lowercase()

    if ("duration" in fn || "start time" in fn || "end time" in fn) {
        if (':' in s) {
            val parts = s.split(':').map { it.trim().replace(',', '.').toDoubleOrNull() ?: return null }
            return when (parts.size) {
                2 -> if (parts[0] >= 0 && parts[1] >= 0) parts[0] * 60.0 + parts[1] else null
                3 -> if (parts[0] >= 0 && parts[1] >= 0 && parts[2] >= 0) parts[0] * 3600.0 + parts[1] * 60.0 + parts[2] else null
                else -> null
            }
        }
        val m = NUM_UNIT_REGEX.matchEntire(s) ?: return null
        val n = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        return when (m.groupValues[2].trim()) {
            "", "s", "sec", "secs", "second", "seconds" -> n
            "m", "min", "mins", "minute", "minutes" -> n * 60.0
            "h", "hr", "hrs", "hour", "hours" -> n * 3600.0
            "ms" -> n / 1000.0
            else -> null
        }
    }

    if ("bit rate" in fn || "bitrate" in fn) {
        val m = NUM_UNIT_REGEX.matchEntire(s) ?: return null
        val n = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        return when (m.groupValues[2].trim()) {
            "", "bps", "b/s" -> n
            "k", "kb", "kbps", "kb/s" -> n * 1_000.0
            "m", "mb", "mbps", "mb/s" -> n * 1_000_000.0
            "g", "gb", "gbps", "gb/s" -> n * 1_000_000_000.0
            else -> null
        }
    }

    if ("file size" in fn) {
        val m = NUM_UNIT_REGEX.matchEntire(s) ?: return null
        val n = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        return when (m.groupValues[2].trim()) {
            "", "b", "byte", "bytes" -> n
            "k", "kb", "kib" -> n * 1_000.0
            "m", "mb", "mib" -> n * 1_000_000.0
            "g", "gb", "gib" -> n * 1_000_000_000.0
            "t", "tb", "tib" -> n * 1_000_000_000_000.0
            else -> null
        }
    }

    return s.replace(',', '.').toDoubleOrNull()
}

private val NUM_UNIT_REGEX = Regex("""^([+-]?\d+(?:[.,]\d+)?)\s*([a-z/]*)$""")

fun FieldFilter.matches(a: Asset): Boolean {
    // Folders aren't described by file fields; filters only narrow the files.
    if (a.isFolder) return field == NAME_FIELD && op.testText(a.name, value)
    if (op == FilterOp.Empty) return a.isFieldEmpty(field)
    if (op == FilterOp.NotEmpty) return !a.isFieldEmpty(field)
    if (field == NAME_FIELD) return op.testText(a.name, value)

    val f = a.field(field) ?: return op == FilterOp.IsNot
    return when (f.fieldType) {
        in USER_TYPES -> {
            val ids = f.userIds()
            val v = value.trim()
            val has = ids.any { it.equals(v, ignoreCase = true) } ||
                f.embeddedUsers().any { u ->
                    SearchText.equalsNormalized(u.name, v) || SearchText.equalsNormalized(u.email, v)
                }
            when (op) {
                FilterOp.Is -> has
                FilterOp.IsNot -> !has
                FilterOp.Contains -> has
                else -> false
            }
        }
        "date" -> {
            val assetDate = parseLocalDate(f.textValue)
            val targetDate = parseLocalDate(value)
            val assetInstant = parseDateInstant(f.textValue)
            val targetInstant = parseDateInstant(value)
            when (op) {
                FilterOp.Is -> assetDate != null && targetDate != null && assetDate == targetDate
                FilterOp.IsNot -> assetDate == null || targetDate == null || assetDate != targetDate
                FilterOp.Less -> when {
                    assetDate != null && targetDate != null && !value.contains('T') -> assetDate.isBefore(targetDate)
                    assetInstant != null && targetInstant != null -> assetInstant.isBefore(targetInstant)
                    else -> false
                }
                FilterOp.Greater -> when {
                    assetDate != null && targetDate != null && !value.contains('T') -> assetDate.isAfter(targetDate)
                    assetInstant != null && targetInstant != null -> assetInstant.isAfter(targetInstant)
                    else -> false
                }
                FilterOp.Contains -> f.textValue?.let { SearchText.matches(value, it) } == true
                else -> false
            }
        }
        "select", "select_multi" -> {
            val opts = f.selectedOptions.map { it.displayName }
            val v = value.trim()
            when (op) {
                FilterOp.Contains -> opts.any { SearchText.matches(v, it) }
                FilterOp.Is -> opts.any { SearchText.equalsNormalized(it, v) }
                FilterOp.IsNot -> opts.none { SearchText.equalsNormalized(it, v) }
                else -> false
            }
        }
        "toggle" -> {
            val raw = when (f.boolValue) { true -> "Yes"; false -> "No"; null -> null }
            op.testText(raw, value)
        }
        in NUMERIC -> {
            val number = f.doubleValue ?: f.intValue?.toDouble()
            val target = parseNumericFilterValue(field, value)
            when (op) {
                FilterOp.Is -> number != null && target != null && kotlin.math.abs(number - target) < 1e-6
                FilterOp.IsNot -> !(number != null && target != null && kotlin.math.abs(number - target) < 1e-6)
                FilterOp.Greater -> number != null && target != null && number > target
                FilterOp.Less -> number != null && target != null && number < target
                FilterOp.Contains -> f.textValue?.let { SearchText.matches(value, it) } == true
                else -> false
            }
        }
        else -> op.testText(f.textValue, value)
    }
}

private fun FilterOp.testText(text: String?, value: String): Boolean {
    val v = value.trim()
    val options = text?.split('\n').orEmpty()
    return when (this) {
        FilterOp.Contains -> text != null && SearchText.matches(v, text)
        FilterOp.Is -> options.any { SearchText.equalsNormalized(it, v) }
        FilterOp.IsNot -> options.none { SearchText.equalsNormalized(it, v) }
        FilterOp.Empty -> text.isNullOrBlank()
        FilterOp.NotEmpty -> !text.isNullOrBlank()
        else -> false
    }
}

/**
 * Sort by a field: numbers as numbers, dates chronologically, everything else as text; files without
 * a value go last either way. Orders by type bucket first (number < date < text < empty) so the
 * comparator is strictly transitive for TimSort even on mixed valid/unparseable values.
 */
fun fieldComparator(name: String, descending: Boolean): Comparator<Asset> = Comparator { a, b ->
    val na = a.fieldNumber(name); val nb = b.fieldNumber(name)
    val da = if (na == null) a.fieldDateInstant(name) else null
    val db = if (nb == null) b.fieldDateInstant(name) else null
    val ta = if (na == null && da == null) a.fieldText(name)?.takeIf { it.isNotBlank() } else null
    val tb = if (nb == null && db == null) b.fieldText(name)?.takeIf { it.isNotBlank() } else null
    val bucketA = when {
        na != null -> 0
        da != null -> 1
        ta != null -> 2
        else -> 3
    }
    val bucketB = when {
        nb != null -> 0
        db != null -> 1
        tb != null -> 2
        else -> 3
    }
    if (bucketA != bucketB) return@Comparator bucketA.compareTo(bucketB)
    val c = when (bucketA) {
        0 -> na!!.compareTo(nb!!)
        1 -> da!!.compareTo(db!!)
        2 -> ta!!.compareTo(tb!!, ignoreCase = true)
        else -> 0
    }
    if (descending) -c else c
}
