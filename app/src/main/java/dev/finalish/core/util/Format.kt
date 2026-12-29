package dev.finalish.core.util

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToLong

private val HEX_CHARS = "0123456789abcdef".toCharArray()

/** Lowercase hex encoding using a direct char-array lookup table (no String.format overhead). */
internal fun ByteArray.toHex(limit: Int = size): String {
    val n = limit.coerceAtMost(size)
    val out = CharArray(n * 2)
    for (i in 0 until n) {
        val v = this[i].toInt() and 0xFF
        out[i * 2] = HEX_CHARS[v ushr 4]
        out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
    }
    return String(out)
}

object Format {

    private val dateFormatters = ConcurrentHashMap<Pair<Locale, ZoneId>, DateTimeFormatter>()
    private val dateTimeFormatters = ConcurrentHashMap<Pair<Locale, ZoneId>, DateTimeFormatter>()
    private val timeFormatters = ConcurrentHashMap<Pair<Locale, ZoneId>, DateTimeFormatter>()
    private val dayPatternFormatters = ConcurrentHashMap<Pair<String, Locale>, DateTimeFormatter>()

    private fun dateFormatter(): DateTimeFormatter {
        val key = Locale.getDefault() to ZoneId.systemDefault()
        return dateFormatters.computeIfAbsent(key) { (loc, zone) ->
            DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(loc).withZone(zone)
        }
    }

    private fun dateTimeFormatter(): DateTimeFormatter {
        val key = Locale.getDefault() to ZoneId.systemDefault()
        return dateTimeFormatters.computeIfAbsent(key) { (loc, zone) ->
            DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(loc).withZone(zone)
        }
    }

    private fun timeFormatter(): DateTimeFormatter {
        val key = Locale.getDefault() to ZoneId.systemDefault()
        return timeFormatters.computeIfAbsent(key) { (loc, zone) ->
            DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(loc).withZone(zone)
        }
    }

    /**
     * Decimal units (1 GB = 1000³ bytes), like Frame.io and Android: a Free plan reads "2.0 GB".
     * A negative size (an unknown length, -1) reads "0 B".
     */
    fun bytes(size: Long, locale: Locale = Locale.getDefault()): String {
        if (size < 0) return "0 B"
        if (size < 1000) return "$size B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        val exp = (ln(size.toDouble()) / ln(1000.0)).toInt().coerceIn(1, units.size)
        val v = size / 1000.0.pow(exp)
        return String.format(locale, if (v >= 100) "%.0f %s" else "%.1f %s", v, units[exp - 1])
    }

    /**
     * Time left until [iso], rounded up: a link made "for 7 days" reads "7d" (or the localized
     * equivalent, e.g. "7 g", "7 T.", "7 j"), not "6d", a few seconds later. Null once it has passed.
     */
    fun remaining(iso: String?, now: Instant = Instant.now()): String? =
        remaining(AppLocale.appContext?.resources, iso, now)

    /** Localized [remaining] using [context]'s resources. */
    fun remaining(context: android.content.Context, iso: String?, now: Instant = Instant.now()): String? =
        remaining(context.resources, iso, now)

    /** Localized [remaining] using [res] (falls back to English when [res] is null in plain unit tests). */
    fun remaining(res: android.content.res.Resources?, iso: String?, now: Instant = Instant.now()): String? {
        val end = parseInstant(iso) ?: return null
        val mins = java.time.Duration.between(now, end).toMinutes()
        if (mins < 0) return null
        return when {
            mins < 60 -> {
                val n = mins.coerceAtLeast(1).toInt()
                res?.getString(dev.finalish.R.string.core_time_minutes_short, n) ?: "${n}m"
            }
            mins < 24 * 60 -> {
                val n = ((mins + 59) / 60).toInt()
                res?.getString(dev.finalish.R.string.core_time_hours_short, n) ?: "${n}h"
            }
            else -> {
                val n = ((mins + 24 * 60 - 1) / (24 * 60)).toInt()
                res?.getString(dev.finalish.R.string.core_time_days_short, n) ?: "${n}d"
            }
        }
    }

    /**
     * Whether a link with expiry [iso] has expired, with the same rule the share cards use: an expiry is set and
     * [remaining] has nothing left to show. No expiry means it never expires; an unparsable one counts as expired,
     * as the cards already show it.
     */
    fun expired(iso: String?, now: Instant = Instant.now()): Boolean = iso != null && remaining(iso, now) == null

    /** Whole days left until [iso], rounded up (null if unset or passed). */
    fun daysLeft(iso: String?, now: Instant = Instant.now()): Long? {
        val end = parseInstant(iso) ?: return null
        val mins = java.time.Duration.between(now, end).toMinutes()
        return if (mins < 0) null else (mins + 24 * 60 - 1) / (24 * 60)
    }

    fun parseInstant(iso: String?): Instant? = iso?.let { runCatching { Instant.parse(it) }.getOrNull() }

    fun relative(iso: String?, now: Instant = Instant.now()): String {
        val t = parseInstant(iso) ?: return ""
        val d = Duration.between(t, now)
        val s = abs(d.seconds)
        // In the app's language when the app is running; English in plain unit tests.
        val res = AppLocale.appContext?.resources
        fun ago(id: Int, n: Long, english: String) = res?.getString(id, n.toInt()) ?: english
        return when {
            s < 45 -> res?.getString(dev.finalish.R.string.core_time_just_now) ?: "just now"
            s < 3_600 -> (s / 60).coerceAtLeast(1).let { ago(dev.finalish.R.string.core_time_minutes_ago, it, "${it}m ago") }
            s < 86_400 -> (s / 3_600).let { ago(dev.finalish.R.string.core_time_hours_ago, it, "${it}h ago") }
            s < 7 * 86_400 -> (s / 86_400).let { ago(dev.finalish.R.string.core_time_days_ago, it, "${it}d ago") }
            else -> dateFormatter().format(t)
        }
    }

    fun dateTime(iso: String?): String {
        val t = parseInstant(iso) ?: return "—"
        return dateTimeFormatter().format(t)
    }

    fun timeOfDay(iso: String): String? =
        parseInstant(iso)?.let { runCatching { timeFormatter().format(it) }.getOrNull() }

    fun dayHeader(day: LocalDate, sameYear: Boolean, locale: Locale = Locale.getDefault()): String {
        val pattern = if (sameYear) "EEE d MMM" else "d MMM yyyy"
        val fmt = dayPatternFormatters.computeIfAbsent(pattern to locale) { (p, loc) ->
            DateTimeFormatter.ofPattern(p, loc)
        }
        return day.format(fmt)
    }

    /** mm:ss or h:mm:ss */
    fun clock(ms: Long): String {
        val total = (ms.coerceAtLeast(0) / 1000)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }

    /** True for standard NTSC SMPTE drop-frame rates: 29.97 (30000/1001) and 59.94 (60000/1001). */
    fun isDropFrameFps(fps: Double): Boolean =
        abs(fps - 30_000.0 / 1001.0) <= 0.01 || abs(fps - 60_000.0 / 1001.0) <= 0.02

    /**
     * SMPTE timecode from a 0-based [frame] count. Uses `;` and SMPTE drop-frame numbering
     * (dropping 2 frames/min at 29.97 and 4 frames/min at 59.94, except every 10th minute)
     * when [dropFrame] is true; otherwise `:` non-drop-frame.
     */
    fun frameToTimecode(frame: Long, fps: Double, dropFrame: Boolean = isDropFrameFps(fps)): String {
        val f = fps.coerceAtLeast(1.0)
        val nominalFps = f.roundToLong().coerceAtLeast(1L)
        val nonNeg = frame.coerceAtLeast(0L)
        if (dropFrame && (nominalFps == 30L || nominalFps == 60L)) {
            val dropFrames = nominalFps / 15L // 2 for 29.97, 4 for 59.94
            val framesPerMin = nominalFps * 60L - dropFrames
            val framesPer10Min = nominalFps * 600L - dropFrames * 9L
            val d = nonNeg / framesPer10Min
            val m = nonNeg % framesPer10Min
            val adjusted = nonNeg + dropFrames * 9L * d +
                if (m >= dropFrames) dropFrames * ((m - dropFrames) / framesPerMin) else 0L
            val ff = adjusted % nominalFps
            val totalSec = adjusted / nominalFps
            return String.format(
                Locale.US, "%02d:%02d:%02d;%02d",
                totalSec / 3600, (totalSec % 3600) / 60, totalSec % 60, ff,
            )
        }
        val ff = nonNeg % nominalFps
        val totalSec = nonNeg / nominalFps
        return String.format(
            Locale.US, "%02d:%02d:%02d:%02d",
            totalSec / 3600, (totalSec % 3600) / 60, totalSec % 60, ff,
        )
    }

    /**
     * SMPTE HH:MM:SS:FF (or HH:MM:SS;FF for drop-frame rates), optionally offset by [startFrame].
     * When [dropFrame] is non-null (e.g. preserved from a source start timecode), it overrides
     * the default FPS-based drop-frame detection.
     */
    fun timecode(ms: Long, fps: Double, startFrame: Long = 0L, dropFrame: Boolean? = null): String {
        val f = fps.coerceAtLeast(1.0)
        val frames = (ms.coerceAtLeast(0L) / 1000.0 * f).roundToLong() + startFrame
        return frameToTimecode(frames.coerceAtLeast(0L), f, dropFrame = dropFrame ?: isDropFrameFps(f))
    }

    fun framesToMs(frame: Int, fps: Double): Long = (frame / fps.coerceAtLeast(1.0) * 1000).roundToLong()
    fun msToFrame(ms: Long, fps: Double): Int = (ms / 1000.0 * fps.coerceAtLeast(1.0)).roundToLong().toInt()

    /**
     * Parses HH:MM:SS:FF (NDF) or HH:MM:SS;FF (SMPTE DF at 29.97 / 59.94) into a 0-based frame number.
     * Validates component ranges (`mm < 60`, `ss < 60`, `ff < nominalFps`), ensures `;` is the
     * frames separator, and rejects non-existent dropped frames in drop-frame mode.
     */
    fun timecodeToFrame(tc: String, fps: Double): Int? {
        val trimmed = tc.trim()
        val semiCount = trimmed.count { it == ';' }
        if (semiCount > 1 || (semiCount == 1 && trimmed.lastIndexOf(';') <= trimmed.lastIndexOf(':'))) return null
        val parts = trimmed.split(':', ';').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4 || parts.any { it < 0 }) return null
        val nominalFps = fps.roundToLong().coerceAtLeast(1L).toInt()
        val hh = parts[0].toLong()
        val mm = parts[1].toLong()
        val ss = parts[2].toLong()
        val ff = parts[3].toLong()
        if (mm >= 60L || ss >= 60L || ff >= nominalFps) return null
        val base = ((hh * 3600L + mm * 60L + ss) * nominalFps) + ff
        val dropFrame = semiCount == 1 && isDropFrameFps(fps) && (nominalFps == 30 || nominalFps == 60)
        if (dropFrame) {
            val dropFrames = nominalFps / 15L
            if (mm % 10L != 0L && ss == 0L && ff < dropFrames) return null
            val totalMinutes = hh * 60L + mm
            val dropped = dropFrames * (totalMinutes - totalMinutes / 10L)
            return (base - dropped).toInt()
        }
        return base.toInt()
    }

    fun initials(name: String): String =
        name.split(' ', '.', '_', '@', '-').filter { it.firstOrNull()?.isLetterOrDigit() == true }.take(2)
            .joinToString("") { it.first().uppercase() }.ifBlank { "?" }

    /**
     * A server-supplied name made safe as a single file name on the phone: no path separators,
     * no control, bidi-override or reserved characters, not "." or "..", at most 120 characters (extension kept),
     * [fallback] when nothing usable is left.
     */
    fun safeFileName(name: String?, fallback: String = "download"): String {
        val cleaned = name.orEmpty()
            .map { c -> if (c.isISOControl() || Character.getType(c) == Character.FORMAT.toInt() || c in "/\\:*?\"<>|") '_' else c }
            .joinToString("")
            .trim().trim('.').trim()
        if (cleaned.isEmpty() || cleaned.all { it == '_' }) return fallback
        val max = 120
        if (cleaned.length <= max) return cleaned
        val dot = cleaned.lastIndexOf('.')
        val ext = if (dot > 0 && cleaned.length - dot <= 16) cleaned.substring(dot) else ""
        return cleaned.take(max - ext.length).trimEnd('.', ' ') + ext
    }
}
