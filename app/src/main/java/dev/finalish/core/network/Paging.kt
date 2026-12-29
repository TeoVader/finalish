package dev.finalish.core.network

import dev.finalish.core.model.PageEnvelope
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Fetches every page of a cursor-paginated listing (up to [limit] items), calling [partial] with
 * the accumulated list before each further page. A cursor that repeats ends the listing, so a
 * misbehaving server can't keep it going forever. An empty page with a new cursor doesn't: more
 * items can follow it, and stopping there would leave files out of a folder download. Still, one
 * pass reads at most [maxPages] pages: a server handing out ever-new cursors (with empty pages)
 * can't keep it calling forever. With [failAtPageCap], reaching that cap with more pages left
 * throws [PageCapException] instead of returning a short list, for callers that must not leave
 * items out silently (a folder download).
 */
/** Items fetched by [allPagesCapped] along with whether a cap stopped pagination with more pages remaining. */
data class PagedResult<T>(val items: List<T>, val truncated: Boolean)

suspend fun <T> allPages(
    first: suspend () -> PageEnvelope<T>,
    next: suspend (after: String) -> PageEnvelope<T>,
    partial: suspend (List<T>) -> Unit = {},
    limit: Int = 2_000,
    maxPages: Int = MAX_PAGES,
    failAtPageCap: Boolean = false,
): List<T> = allPagesCapped(first, next, partial, limit, maxPages, failAtPageCap).items

suspend fun <T> allPagesCapped(
    first: suspend () -> PageEnvelope<T>,
    next: suspend (after: String) -> PageEnvelope<T>,
    partial: suspend (List<T>) -> Unit = {},
    limit: Int = 2_000,
    maxPages: Int = MAX_PAGES,
    failAtPageCap: Boolean = false,
): PagedResult<T> {
    var page = first()
    val items = page.data.toMutableList()
    val cursors = mutableSetOf<String>()
    var pages = 1
    var truncated = false
    while (true) {
        val after = page.links?.next?.let(::afterCursor) ?: break
        if (!cursors.add(after)) break
        if (items.size >= limit) {
            truncated = true
            break
        }
        if (pages >= maxPages) {
            if (failAtPageCap) throw PageCapException(maxPages, items.size)
            truncated = true
            break
        }
        pages++
        partial(items.toList())
        page = next(after)
        items += page.data
    }
    return PagedResult(items, truncated)
}

/** A listing stopped at [pages] pages ([items] items read) with more left on the server. */
class PageCapException(val pages: Int, val items: Int) :
    IllegalStateException("Listing stopped after $pages pages ($items items): more items were left")

/** Pages one [allPages] pass reads at most (60-100 items each, so well above its item limits). */
const val MAX_PAGES = 100

/** The `after` cursor of a `links.next` value, which Frame.io gives as a path or a full URL. */
fun afterCursor(next: String): String? =
    (if (next.startsWith("http")) next else "https://x$next").toHttpUrlOrNull()?.queryParameter("after")
