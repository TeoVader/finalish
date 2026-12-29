package dev.finalish.ui.navigation

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable data object LoginRoute
@Serializable data object HomeRoute

/** One step in the folder breadcrumb trail (project root → nested subfolders). */
@Serializable
data class FolderCrumb(val id: String, val name: String)

private val TrailJson = Json { ignoreUnknownKeys = true }

fun encodeFolderTrail(crumbs: List<FolderCrumb>): String =
    if (crumbs.isEmpty()) "" else TrailJson.encodeToString(crumbs)

fun decodeFolderTrail(raw: String): List<FolderCrumb> =
    if (raw.isBlank()) emptyList() else runCatching { TrailJson.decodeFromString<List<FolderCrumb>>(raw) }.getOrDefault(emptyList())

@Serializable
data class FolderRoute(
    val projectId: String,
    val rootFolderId: String,
    val folderId: String,
    val title: String,
    val isProjectRoot: Boolean = false,
    /** Shown above a subfolder's title; looked up when empty. */
    val projectName: String = "",
    /** An item to scroll to and flash once loaded ("Show in project"). */
    val focusId: String? = null,
    /** Encoded ancestor trail ([FolderCrumb] list) for clickable subfolder breadcrumbs. */
    val trail: String = "",
)

@Serializable
data class ViewerRoute(
    val assetId: String,
    val type: String = "file",
    val offline: Boolean = false,
    /** Optional siblings (file ids) for swiping between assets in a folder. */
    val folderId: String? = null,
    /** Optional comment to select and seek to on open (from deep links or notifications). */
    val commentId: String? = null,
    /** Optional timestamp in ms to seek to on open (from `?t=...` deep links). */
    val initialMs: Long? = null,
)

@Serializable
data class CompareRoute(val leftId: String, val rightId: String)

@Serializable
data class SharesRoute(val projectId: String, val projectName: String, val shareId: String? = null)

@Serializable
/** [projectId]: the project a folder belongs to (scope "folders"), whose role decides who manages its members. */
data class MembersRoute(val scope: String, val id: String, val title: String, val projectId: String = "")

@Serializable data object MetadataFieldsRoute
@Serializable data object LicensesRoute

@Serializable data object GroupsRoute

@Serializable data object NotificationsRoute

@Serializable
data class GroupRoute(val id: String, val name: String, val emoji: String, val memberCount: Int, val source: String)

@Serializable
data class TrashRoute(val projectId: String, val projectName: String)

@Serializable
data class FeedbackRoute(val kind: String = "Bug")

@Serializable
data class CollectionsRoute(val projectId: String, val projectName: String)
