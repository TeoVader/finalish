package dev.finalish.core.data

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.browser.customtabs.CustomTabColorSchemeParams
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import dev.finalish.core.util.runCatchingCancellable
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import retrofit2.HttpException

/** Where a Frame.io link leads inside the app. */
sealed interface LinkTarget {
    /** [type] is the asset type ("file" or "version_stack"), which the viewer needs to load it. */
    data class File(
        val assetId: String,
        val type: String = "file",
        val commentId: String? = null,
        val timeMs: Long? = null,
    ) : LinkTarget
    data class Folder(val projectId: String, val rootFolderId: String, val folderId: String, val title: String, val projectName: String) : LinkTarget
    data class Project(val projectId: String, val rootFolderId: String, val name: String) : LinkTarget
    data class Shares(val projectId: String, val projectName: String, val shareId: String? = null) : LinkTarget
    /** Not something the user's accounts can open (someone else's share, unknown page): the browser shows it. */
    data class Browser(val url: String) : LinkTarget
    /** [target] lives in another of the user's accounts: switch to [accountId] first. */
    data class InAccount(val accountId: String, val target: LinkTarget) : LinkTarget
    /**
     * [target] was reached through a share link ([shareUrl]) of the user's own accounts: it opens with
     * the member's own access, so the link's expiry, passphrase, download setting and watermark
     * don't apply. The app says so and offers the link in a browser.
     */
    data class FromShare(val shareUrl: String, val target: LinkTarget) : LinkTarget
}

/**
 * Frame.io links opened from other apps:
 * - `next.frame.io/project/{p}/view/{file}[/{comment}]?comment_id=...&t=...#comment-...` → the file
 * - `app.frame.io/...` → same routes
 * - `next.frame.io/project/{p}/shares[/{shareId}]` → the project's share links (or a specific share editor)
 * - `next.frame.io/project/{p}/{folder}` → the folder; `next.frame.io/project/{p}` → the project
 * - `next.frame.io/share/{id}` and `f.io/{code}` (which redirects up to 3 HTTPS hops) → what the link shares,
 *   when the share belongs to one of the user's accounts (the current one first)
 */
object FrameLinks {
    private val APP_HOSTS = setOf("next.frame.io", "app.frame.io")
    val HOSTS = APP_HOSTS + "f.io"

    fun handles(uri: Uri): Boolean = uri.scheme.equals("https", ignoreCase = true) && uri.host in HOSTS

    /** The pieces of a Frame.io web URL, without touching the network. */
    sealed interface Parsed {
        data class View(val assetId: String, val commentId: String? = null, val timeMs: Long? = null) : Parsed
        data class InProject(val projectId: String, val folderId: String?) : Parsed
        data class ProjectShares(val projectId: String, val shareId: String?) : Parsed
        data class ShareLink(val shareId: String) : Parsed
        data object Other : Parsed
    }

    fun parse(segments: List<String>): Parsed = when {
        segments.getOrNull(0) == "project" && segments.getOrNull(2) == "view" && segments.size >= 4 ->
            Parsed.View(segments[3], commentId = segments.getOrNull(4)?.takeIf { it.isNotBlank() })
        segments.getOrNull(0) == "project" && segments.getOrNull(2) == "shares" && segments.size >= 3 ->
            Parsed.ProjectShares(segments[1], segments.getOrNull(3)?.takeIf { it.isNotBlank() })
        segments.getOrNull(0) == "project" && segments.size >= 2 ->
            Parsed.InProject(segments[1], segments.getOrNull(2))
        segments.getOrNull(0) == "share" && segments.size >= 2 ->
            Parsed.ShareLink(segments[1])
        else -> Parsed.Other
    }

    /** Full URI parse: extracts path segments plus `?comment_id=`, `#comment-...` and `?t=`. */
    fun parse(uri: Uri): Parsed {
        val base = parse(uri.pathSegments)
        if (base !is Parsed.View) return base
        val queryComment = uri.getQueryParameter("comment_id")?.takeIf { it.isNotBlank() }
        val fragComment = uri.fragment?.let { f ->
            if (f.startsWith("comment-", ignoreCase = true)) f.substring(8).takeIf { it.isNotBlank() }
            else if (f.startsWith("comment_", ignoreCase = true)) f.substring(8).takeIf { it.isNotBlank() }
            else null
        }
        val commentId = queryComment ?: fragComment ?: base.commentId
        val timeMs = parseTimeParamMs(uri.getQueryParameter("t"))
        return base.copy(commentId = commentId, timeMs = timeMs)
    }

    /**
     * Parses a `?t=` query parameter into milliseconds:
     * - numeric seconds: `"45"`, `"12.5"` -> 45_000, 12_500
     * - unit notation: `"1m30s"`, `"90s"`, `"1h2m3s"`, `"2m"`
     * - clock notation: `"01:23"`, `"1:02:03"`
     */
    internal fun parseTimeParamMs(raw: String?): Long? {
        val s = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        s.toDoubleOrNull()?.let { sec ->
            return if (sec >= 0.0 && sec.isFinite()) (sec * 1000.0).roundToLong() else null
        }
        if (':' in s) {
            val parts = s.split(':').map { it.toLongOrNull() ?: return null }
            if (parts.any { it < 0 }) return null
            return when (parts.size) {
                2 -> if (parts[1] < 60) (parts[0] * 60L + parts[1]) * 1_000L else null
                3 -> if (parts[1] < 60 && parts[2] < 60) (parts[0] * 3600L + parts[1] * 60L + parts[2]) * 1_000L else null
                else -> null
            }
        }
        val m = HMS_REGEX.matchEntire(s) ?: return null
        val h = m.groupValues[1].toDoubleOrNull() ?: 0.0
        val min = m.groupValues[2].toDoubleOrNull() ?: 0.0
        val sec = m.groupValues[3].toDoubleOrNull() ?: 0.0
        if (m.groupValues[1].isEmpty() && m.groupValues[2].isEmpty() && m.groupValues[3].isEmpty()) return null
        return ((h * 3600.0 + min * 60.0 + sec) * 1000.0).roundToLong()
    }

    private val HMS_REGEX = Regex("""^(?:(\d+)h)?(?:(\d+)m)?(?:(\d+(?:\.\d+)?)s)?$""")

    /**
     * f.io short links answer with one or more HTTPS redirects to the full Frame.io URL.
     * Follows up to [maxHops] (default 3) redirects, strictly refusing any non-HTTPS hop.
     */
    suspend fun expand(url: String, http: OkHttpClient, maxHops: Int = 3): String = withContext(Dispatchers.IO) {
        var current = url
        val client = http.newBuilder().followRedirects(false).followSslRedirects(false).build()
        repeat(maxHops) {
            val parsed = current.toUri()
            if (!parsed.scheme.equals("https", ignoreCase = true) || parsed.host != "f.io") return@withContext current
            val location = runCatchingCancellable {
                client.newCall(Request.Builder().url(current).head().build()).execute().use { resp ->
                    if (resp.code in 300..399) resp.header("Location") else null
                }
            }.getOrNull() ?: return@withContext current
            val resolved = current.toHttpUrlOrNull()?.resolve(location)?.toString() ?: location
            if (!resolved.startsWith("https://", ignoreCase = true) || resolved == current) return@withContext current
            current = resolved
        }
        current
    }

    /**
     * Resolves [url] into an in-app target. [others] are the user's other accounts, tried in order
     * for View, InProject, ProjectShares and ShareLink URLs when the current account doesn't hold them.
     */
    suspend fun resolve(url: String, account: String, repo: FrameioRepository, http: OkHttpClient, others: List<String> = emptyList()): LinkTarget {
        val full = expand(url, http)
        val uri = full.toUri()
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host !in APP_HOSTS) return LinkTarget.Browser(url)
        val accounts = (listOf(account) + others.filter { it != account }).distinct()
        return runCatchingCancellable {
            when (val p = parse(uri)) {
                is Parsed.View -> resolveView(p, account, accounts, repo, full)
                is Parsed.InProject -> {
                    accounts.firstNotNullOfOrNull { acc ->
                        runCatchingCancellable {
                            val project = repo.project(acc, p.projectId)
                            val folder = p.folderId?.takeIf { it != project.rootFolderId }
                            val t = if (folder == null) LinkTarget.Project(project.id, project.rootFolderId, project.name)
                            else LinkTarget.Folder(project.id, project.rootFolderId, folder, repo.folder(acc, folder).name, project.name)
                            if (acc == account) t else LinkTarget.InAccount(acc, t)
                        }.getOrNull()
                    } ?: LinkTarget.Browser(full)
                }
                is Parsed.ProjectShares -> {
                    accounts.firstNotNullOfOrNull { acc ->
                        runCatchingCancellable {
                            val project = repo.project(acc, p.projectId)
                            val t = LinkTarget.Shares(project.id, project.name, shareId = p.shareId)
                            if (acc == account) t else LinkTarget.InAccount(acc, t)
                        }.getOrNull()
                    } ?: LinkTarget.Browser(full)
                }
                is Parsed.ShareLink -> {
                    // The API reads shares only inside accounts the user belongs to: look in each, the
                    // current one first. A share from anyone else's account goes to the browser.
                    accounts.firstNotNullOfOrNull { acc ->
                        runCatchingCancellable { shareTarget(acc, p.shareId, repo) }.getOrNull()
                            ?.let { LinkTarget.FromShare(full, it) }
                            ?.let { if (acc == account) it else LinkTarget.InAccount(acc, it) }
                    } ?: LinkTarget.Browser(full)
                }
                Parsed.Other -> LinkTarget.Browser(full)
            }
        }.getOrElse { LinkTarget.Browser(full) }
    }

    private suspend fun resolveView(
        p: Parsed.View,
        primaryAccount: String,
        accounts: List<String>,
        repo: FrameioRepository,
        fullUrl: String,
    ): LinkTarget {
        if (accounts.size <= 1) {
            val type = if (repo.isVersionStack(primaryAccount, p.assetId)) "version_stack" else "file"
            return LinkTarget.File(p.assetId, type, commentId = p.commentId, timeMs = p.timeMs)
        }
        var sawMissingOnPrimary = false
        for (acc in accounts) {
            if (repo.isVersionStack(acc, p.assetId)) {
                val target = LinkTarget.File(p.assetId, "version_stack", commentId = p.commentId, timeMs = p.timeMs)
                return if (acc == primaryAccount) target else LinkTarget.InAccount(acc, target)
            }
            val fileAttempt = runCatchingCancellable { repo.fileNow(acc, p.assetId) }
            if (fileAttempt.isSuccess) {
                val target = LinkTarget.File(p.assetId, "file", commentId = p.commentId, timeMs = p.timeMs)
                return if (acc == primaryAccount) target else LinkTarget.InAccount(acc, target)
            }
            val err = fileAttempt.exceptionOrNull()
            if (acc == primaryAccount) {
                if (err is HttpException && err.code() in setOf(403, 404)) {
                    sawMissingOnPrimary = true
                } else {
                    // Network/offline error on primary: still open the viewer so offline copies work.
                    return LinkTarget.File(p.assetId, "file", commentId = p.commentId, timeMs = p.timeMs)
                }
            }
        }
        return if (sawMissingOnPrimary) LinkTarget.Browser(fullUrl)
        else LinkTarget.File(p.assetId, "file", commentId = p.commentId, timeMs = p.timeMs)
    }

    /** What a share holds, opened in [account]; null when the share has nothing (or isn't there). */
    private suspend fun shareTarget(account: String, shareId: String, repo: FrameioRepository): LinkTarget? {
        val items = repo.shareAssets(account, shareId)
        val only = items.singleOrNull()
        return when {
            only != null && !only.isFolder -> LinkTarget.File(only.id, only.type)
            only != null -> {
                val project = repo.project(account, only.projectId)
                LinkTarget.Folder(project.id, project.rootFolderId, only.id, only.name, project.name)
            }
            items.isNotEmpty() -> LinkTarget.Shares(
                items.first().projectId,
                repo.project(account, items.first().projectId).name,
                shareId = shareId,
            )
            else -> null
        }
    }

    /**
     * Opens [url] in a Custom Tab of a real browser, never in this app: the browser's package is set
     * explicitly, because asking Android for "the browser" (an app-browser selector) shows a chooser
     * of every app on some phones. No browser at all: the plain chooser, without us.
     */
    fun openInBrowserTab(context: Context, url: String) {
        val uri = url.toUri()
        val browser = browserPackage(context)
        runCatching {
            if (browser == null) {
                val view = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(
                    Intent.createChooser(view, null)
                        .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, dev.finalish.MainActivity::class.java)))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                return
            }
            val tab = CustomTabsIntent.Builder()
                .setDefaultColorSchemeParams(
                    CustomTabColorSchemeParams.Builder()
                        .setToolbarColor(0xFF0A0A0E.toInt())
                        .setNavigationBarColor(0xFF0A0A0E.toInt())
                        .build(),
                )
                .setColorScheme(CustomTabsIntent.COLOR_SCHEME_DARK)
                .setShowTitle(true)
                .build()
            tab.intent.setPackage(browser)
            tab.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            tab.launchUrl(context, uri)
        }.onFailure { dev.finalish.core.util.AppLog.w("Couldn't open a link in a browser", it) }
    }

    /** The default browser when it supports Custom Tabs, else any browser that does, else any browser. */
    private fun browserPackage(context: Context): String? {
        val pm = context.packageManager
        val probe = Intent(Intent.ACTION_VIEW, "https://example.com".toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
        val browsers = pm.queryIntentActivities(probe, PackageManager.MATCH_ALL)
            .map { it.activityInfo.packageName }
            .filter { it != context.packageName }
            .distinct()
        return CustomTabsClient.getPackageName(context, browsers) ?: browsers.firstOrNull()
    }
}
