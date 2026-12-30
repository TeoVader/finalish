package dev.finalish.ui.screenshots

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.size
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.finalish.core.model.User
import dev.finalish.ui.components.Avatar
import dev.finalish.ui.components.BrandMark
import dev.finalish.ui.components.EmptyState
import dev.finalish.ui.components.ErrorState
import dev.finalish.ui.components.StatusPill
import dev.finalish.ui.components.TransferProgress
import dev.finalish.ui.login.AdobeLinkHelpContent
import dev.finalish.ui.login.AdobeLinkHelpRow
import dev.finalish.ui.onboarding.BrandLockup
import dev.finalish.ui.theme.AccentTheme
import dev.finalish.ui.theme.ApplyThemeSettings
import dev.finalish.ui.theme.FinalishTheme
import dev.finalish.ui.theme.Palette
import dev.finalish.ui.theme.ThemeState
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Screenshot tests of the design-system pieces, compared against the mockup.
 * Record: ./gradlew :app:recordRoborazziDebug   Verify: ./gradlew :app:verifyRoborazziDebug
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// Same proportions as the Pixel 11 Pro XL (1344×2992 px): every screenshot is a full phone screen.
@Config(sdk = [35], qualifiers = "w448dp-h997dp-night-xxhdpi", application = android.app.Application::class)
class ComponentsScreenshotTest {

    @get:Rule val compose = createComposeRule()

    @After
    fun resetThemeState() {
        ThemeState.accent = AccentTheme.Glicine.color
        ThemeState.accentLight = AccentTheme.Glicine.light
        ThemeState.accentTint = AccentTheme.Glicine.tint
        ThemeState.onAccent = androidx.compose.ui.graphics.Color(0xFF0B0A0E)
        ThemeState.pureBlack = false
    }

    private fun snap(name: String, content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.mainClock.autoAdvance = false // freeze infinite animations (wave, shimmer)
        compose.setContent {
            FinalishTheme {
                Column(Modifier.fillMaxSize().background(Palette.Ink).statusBarsPadding().padding(16.dp)) { content() }
            }
        }
        compose.mainClock.advanceTimeBy(500)
        compose.onRoot().captureRoboImage("src/test/screenshots/$name.png")
    }

    @OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
    @Test fun downloadsDisabledTools() = snap("downloads_disabled_tools") {
        dev.finalish.ui.viewer.PlaybackOptionsSheet(
            file = dev.finalish.core.model.Asset("restricted", name = "Review.mp4", mediaType = "video/mp4"),
            quality = dev.finalish.core.data.PlaybackQuality.Auto,
            active = null,
            renditions = emptyList(),
            playingHeight = 720,
            offline = false,
            options = dev.finalish.ui.viewer.ViewOptions(),
            onQuality = {}, onOptions = {}, onDownloadStill = {}, onDismiss = {},
        )
    }

    // A share link of the user's own account opened as the plain file: what doesn't apply, and the way to the link.
    @Test fun shareAccessNotice() = snap("share_access_notice") {
        dev.finalish.ui.shares.ShareAccessNotice(onOpenInBrowser = {}, onDismiss = {})
    }

    // "No preview on the device" when downloads are off (file or role): no Open with / Download buttons.
    @Test fun noPreviewDownloadsDisabled() = snap("no_preview_downloads_disabled") {
        dev.finalish.ui.viewer.OtherStage(
            file = dev.finalish.core.model.Asset("design", name = "Poster.psd", mediaType = "image/vnd.adobe.photoshop"),
            modifier = Modifier.fillMaxSize(),
            downloadsDisabled = true,
        )
    }

    @Test fun brand() = snap("brand") {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            BrandMark(72.dp)
            BrandMark(40.dp)
        }
        BrandLockup(Modifier.padding(top = 16.dp))
    }

    @Test fun avatarsAndStatus() = snap("avatars_status") {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Avatar(User(id = "1", name = "Noa Lindqvist"), 34.dp)
            Avatar(User(id = "2", name = "Sam"), 34.dp)
            Avatar(null, 34.dp)
        }
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusPill("Approved")
            StatusPill("Needs review")
            StatusPill("In progress")
        }
    }

    @Test fun progress() = snap("progress") {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            TransferProgress(0.6f, Modifier.fillMaxWidth())
            TransferProgress(0.35f, Modifier.fillMaxWidth(), moving = false)
        }
    }

    @Test fun emptyAndError() = snap("empty_error") {
        EmptyState(Icons.Rounded.FolderOpen, "Nothing here yet", "Upload files or create a folder.", actionLabel = "Upload", onAction = {})
        ErrorState("Check your connection and try again.", onRetry = {})
    }

    @Test fun adobeLinkHelp() = snap("adobe_link_help") {
        AdobeLinkHelpRow(onClick = {})
        Column(Modifier.padding(top = 16.dp).background(Palette.Surface1).padding(top = 20.dp)) {
            AdobeLinkHelpContent(email = "noa@example.com", onSignInAgain = {})
        }
    }

    /** Versions (mockup): newest first, the head marked Current, ⋯ per version, + New version. */
    private fun comments(n: Int) = dev.finalish.core.model.MetadataField(fieldType = "number", name = "Comment Count", value = kotlinx.serialization.json.JsonPrimitive(n.toDouble()))

    @Test fun versions() = snap("versions") {
        val me = dev.finalish.core.model.User(id = "u", name = "Noa Lindqvist")
        val versions = listOf(
            dev.finalish.core.model.Asset("v1", name = "Full Spot - Offline edit.mp4", mediaType = "video/mp4", creator = me, metadata = listOf(comments(12))),
            dev.finalish.core.model.Asset("v2", name = "Full Spot - Graded.mp4", mediaType = "video/mp4", creator = me, metadata = listOf(comments(3))),
        )
        androidx.compose.foundation.layout.Box(Modifier.height(560.dp)) {
            dev.finalish.ui.viewer.VersionsPanel(versions, "v1", {}, { _, _ -> }, onReorder = { _, _, _ -> }, onNewVersion = {}, onUnstack = {})
        }
    }

    /** Transfers › Downloads: a folder on its way, a file, a folder with a failed file, and a finished file. */
    @Test fun downloadsInTransfers() = snap("downloads_transfers") {
        val s = dev.finalish.core.transfer.TransferState.Running
        fun d(name: String, state: dev.finalish.core.transfer.TransferState, folder: Boolean, saved: Int = 0, failed: Int = 0, skipped: Int = 0, done: Long = 0, total: Long = 4_300_000_000, kind: dev.finalish.core.model.MediaKind = dev.finalish.core.model.MediaKind.Video) =
            dev.finalish.core.transfer.DeviceDownload(
                id = name, accountId = "a", name = name, folder = folder, path = if (folder) "Finalish/$name" else "Finalish",
                kind = kind, files = if (folder) 40 else 1, saved = saved, failed = failed, skipped = skipped,
                failedItems = List(failed) { dev.finalish.core.transfer.PlannedDownload("x$it", "x", 1) },
                totalBytes = total, doneBytes = done, state = state,
            )
        Column(Modifier.padding(12.dp), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
            dev.finalish.ui.transfers.DeviceDownloadRow(d("Day 2 rushes", s, true, saved = 12, done = 1_300_000_000), {}, {}, {}, Modifier)
            dev.finalish.ui.transfers.DeviceDownloadRow(d("Edit_v3.mov", s, false, done = 820_000_000, total = 1_900_000_000), {}, {}, {}, Modifier)
            dev.finalish.ui.transfers.DeviceDownloadRow(d("Brand film", dev.finalish.core.transfer.TransferState.Done, true, saved = 38, skipped = 1, failed = 1), {}, {}, {}, Modifier)
            dev.finalish.ui.transfers.DeviceDownloadRow(d("Moodboard.png", dev.finalish.core.transfer.TransferState.Done, false, saved = 1, total = 8_100_000, kind = dev.finalish.core.model.MediaKind.Image), {}, {}, {}, Modifier)
        }
    }

    /** "Import from link" in Transfers: Frame.io fetching it, done, and failed. */
    @Test fun importsInTransfers() = snap("imports_transfers") {
        fun item(name: String, state: dev.finalish.core.transfer.TransferState, error: String? = null) = dev.finalish.core.transfer.UploadItem(
            id = name, accountId = "a", folderId = "f", folderName = "Locations", uri = "https://example.com/$name",
            name = name, mimeType = "", totalBytes = 0, state = state, error = error,
            remoteFileId = "r", remoteSource = "https://example.com/$name",
        )
        Column(Modifier.padding(12.dp), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
            dev.finalish.ui.transfers.UploadRow(item("Drone_B-roll.mov", dev.finalish.core.transfer.TransferState.Running), {}, {}, Modifier)
            dev.finalish.ui.transfers.UploadRow(item("Scouting_day2.mp4", dev.finalish.core.transfer.TransferState.Done), {}, {}, Modifier)
            dev.finalish.ui.transfers.UploadRow(item("Interview_raw.mxf", dev.finalish.core.transfer.TransferState.Failed, "Frame.io couldn't fetch the file from the link"), {}, {}, Modifier)
        }
    }

    /** Share link › Watermark template: default plus the account's templates. */
    @Test fun watermarkTemplates() = snap("watermark_templates") {
        val wm = dev.finalish.core.model.WatermarkTemplate(
            "a", "Client review",
            listOf(dev.finalish.core.model.WatermarkBlock("bottom_right", listOf(
                dev.finalish.core.model.WatermarkDataPoint("email", order = 1.0), dev.finalish.core.model.WatermarkDataPoint("timestamp", order = 2.0),
            ))),
        )
        val conf = dev.finalish.core.model.WatermarkTemplate(
            "b", "Confidential",
            listOf(dev.finalish.core.model.WatermarkBlock("middle_center", listOf(dev.finalish.core.model.WatermarkDataPoint("custom_text", "CONFIDENTIAL", 1.0)))),
        )
        Column(Modifier.background(Palette.Surface1).padding(top = 12.dp)) {
            dev.finalish.ui.shares.WatermarkTemplateList(listOf(wm, conf), "a", onPick = {})
        }
    }

    /** Settings › Metadata fields: custom fields, then the built-in ones. */
    @Test fun metadataFields() = snap("metadata_fields") {
        fun select(id: String, name: String, type: String, vararg o: String) = dev.finalish.core.model.FieldDefinition(
            id, name, type,
            configuration = kotlinx.serialization.json.buildJsonObject {
                put("options", kotlinx.serialization.json.JsonArray(o.map { kotlinx.serialization.json.buildJsonObject { put("display_name", kotlinx.serialization.json.JsonPrimitive(it)) } }))
            },
        )
        val fields = listOf(
            select("1", "Scene", "select", "Exterior", "Interior", "Day", "Night"),
            dev.finalish.core.model.FieldDefinition("2", "Take", "number"),
            select("3", "Deliverables", "select_multi", "Web", "TV", "Social"),
            dev.finalish.core.model.FieldDefinition("4", "Approved by", "user_single"),
            dev.finalish.core.model.FieldDefinition("5", "Status", "select", mutable = false),
            dev.finalish.core.model.FieldDefinition("6", "Rating", "rating", mutable = false),
            dev.finalish.core.model.FieldDefinition("7", "Notes", "long_text", mutable = false),
        )
        dev.finalish.ui.settings.MetadataFieldList(fields) {}
    }

    /** New field sheet with a single select and its options. */
    @Test fun newMetadataField() = snap("metadata_field_new") {
        Column(Modifier.background(Palette.Surface1).padding(top = 16.dp)) {
            dev.finalish.ui.settings.NewFieldForm({ _, _, _ -> }, initialType = "select", initialName = "Scene", initialOptions = listOf("Exterior", "Interior"))
        }
    }

    /** Settings › Groups, a group's people, and groups with a role in Members. */
    @Test fun userGroups() = snap("user_groups") {
        val editors = dev.finalish.core.model.UserGroup("1", "Editors", "✂️", 4)
        val client = dev.finalish.core.model.UserGroup("2", "Client", "🤝", 2)
        val sound = dev.finalish.core.model.UserGroup("3", "Sound team", "🎧", 3, source = "adobe")
        Column {
            androidx.compose.foundation.layout.Box(Modifier.height(330.dp)) { dev.finalish.ui.members.GroupList(listOf(client, editors, sound)) {} }
            dev.finalish.ui.members.GroupRoleRow(dev.finalish.core.model.GroupRole(editors, "editor"), "projects", {}, {})
            dev.finalish.ui.members.GroupRoleRow(dev.finalish.core.model.GroupRole(client, "commenter"), "projects", {}, {})
            androidx.compose.foundation.layout.Box(Modifier.height(260.dp)) {
                dev.finalish.ui.members.GroupPeople(
                    editors,
                    listOf(
                        dev.finalish.core.model.User("u1", name = "Giulia Bianchi", email = "giulia@example.com"),
                        dev.finalish.core.model.User("u2", name = "Marco Rossi", email = "marco@example.com"),
                    ),
                ) {}
            }
        }
    }

    /** New group sheet: name and emoji. */
    @Test fun newGroup() = snap("group_new") {
        Column(Modifier.background(Palette.Surface1).padding(top = 16.dp)) {
            dev.finalish.ui.members.GroupNameForm("New group", "Create group", { _, _ -> }, initialName = "Editors", initialEmoji = "✂️")
        }
    }

    /** Offline folder: saved files stay bright, the rest fade back and say they need the network. */
    @Test fun offlineFiles() = snap("offline_files") {
        dev.finalish.ui.components.OfflineBannerContent()
        val files = listOf(
            dev.finalish.core.model.Asset("1", name = "Full Spot - Graded.mp4", fileSize = 412_000_000, mediaType = "video/mp4") to true,
            dev.finalish.core.model.Asset("2", name = "60 Second Cut.mp4", fileSize = 310_000_000, mediaType = "video/mp4") to false,
            dev.finalish.core.model.Asset("3", name = "Sopralluogo_01.jpg", fileSize = 3_000_000, mediaType = "image/jpeg") to false,
        )
        Column(Modifier.padding(top = 12.dp)) {
            files.forEach { (a, saved) ->
                dev.finalish.ui.browser.AssetListRow(a, selected = false, selecting = false, offline = saved, onClick = {}, onLongClick = {}, online = false)
            }
        }
    }

    /** "Share to Final(ish)": three gallery files to last time's folder, then one file stacked as a new version. */
    @Test fun shareIn() = snap("share_in") {
        val files = listOf(
            dev.finalish.ui.home.SharedFile("content://x/1", "video/mp4", 120_000_000),
            dev.finalish.ui.home.SharedFile("content://x/2", "image/jpeg", 4_000_000),
            dev.finalish.ui.home.SharedFile("content://x/3", "audio/wav", 90_000_000),
        )
        Column(Modifier.background(Palette.Surface1).padding(top = 20.dp)) {
            dev.finalish.ui.home.ShareInContent(files, "Gallery", "Demo Project › Locations", null, {}, {}, {}, {})
        }
        Column(Modifier.padding(top = 16.dp).background(Palette.Surface1).padding(top = 20.dp)) {
            dev.finalish.ui.home.ShareInContent(files.take(1), null, "Demo Project › Cuts", "Teaser_v3.mov", {}, {}, {}, {})
        }
    }

    /** The launcher icons for "Matching app icon", one per accent (as the adaptive icon's 66% safe zone). */
    @OptIn(coil3.annotation.ExperimentalCoilApi::class)
    @Test fun projectCovers() = snap("project_covers") {
        // Preview handler: each fake URL draws as a flat colour instead of loading.
        val colors = mapOf("a" to 0xFF3D4F7A, "b" to 0xFFC9B48E, "c" to 0xFFB84A4A, "d" to 0xFF9BD36A, "e" to 0xFFCFC6B8)
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.ui.platform.LocalInspectionMode provides true,
            coil3.compose.LocalAsyncImagePreviewHandler provides coil3.compose.AsyncImagePreviewHandler { r ->
                coil3.ColorImage(colors[r.data.toString()]?.toInt() ?: 0xFF444444.toInt())
            },
        ) {
            // Phone width: two columns, as in the Projects grid. A full stack, a two-file project, one with no files yet.
            val cards = listOf(
                Triple("Mosswood Pictures", dev.finalish.core.model.FolderPreview(listOf("a", "b", "c").map { dev.finalish.core.model.ImageRef(it, it) }, 27), "3d ago · 42.3 GB"),
                Triple("Saltmarsh", dev.finalish.core.model.FolderPreview(listOf("d", "e").map { dev.finalish.core.model.ImageRef(it, it) }, 2), "5d ago · 2.1 GB"),
                Triple("New project", dev.finalish.core.model.FolderPreview(), ""),
            )
            androidx.compose.foundation.layout.Column(
                Modifier.width(390.dp).padding(16.dp),
                verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(16.dp),
            ) {
                cards.chunked(2).forEach { row ->
                    androidx.compose.foundation.layout.Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)) {
                        row.forEach { (name, cover, meta) ->
                            dev.finalish.ui.home.ProjectStack(
                                name = name, meta = meta, seed = name, image = null, cover = cover, onMenu = {},
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (row.size == 1) androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }

    @Test fun notifications() = snap("notifications") {
        fun e(id: String, kind: dev.finalish.core.notify.ActivityEvent.Kind, title: String, actors: List<String>, count: Int, at: String, read: Boolean = false, text: String? = null) =
            dev.finalish.core.notify.ActivityEvent(id, kind, "a", "p1", title, fileId = "f$id", actors = actors, count = count, text = text, at = at, read = read)
        dev.finalish.ui.notifications.NotificationList(
            listOf(
                e("1", dev.finalish.core.notify.ActivityEvent.Kind.Comments, "Saltmarsh_Grade_v2.mp4", listOf("Tomás Okafor"), 2, "2025-10-06T14:32:00Z"),
                e("2", dev.finalish.core.notify.ActivityEvent.Kind.Mention, "Kites_Cut_v4.mp4", listOf("Ines Varga"), 1, "2025-09-28T09:10:00Z", text = "@Noa Lindqvist can you check the grade here?"),
                e("3", dev.finalish.core.notify.ActivityEvent.Kind.Replies, "Kites_Cut_v4.mp4", listOf("Ines Varga", "Tomás Okafor"), 3, "2025-09-28T08:05:00Z"),
                e("4", dev.finalish.core.notify.ActivityEvent.Kind.UploadReady, "Teaser_v3.mov", emptyList(), 1, "2025-09-27T18:40:00Z", read = true),
                e("5", dev.finalish.core.notify.ActivityEvent.Kind.ShareViewed, "Client review", listOf("Kai Brennan"), 4, "2025-09-27T11:00:00Z", read = true),
            ),
            mapOf("p1" to "Saltmarsh"),
        ) {}
    }

    @Test fun backgroundLimitHint() = snap("background_limit_hint") {
        dev.finalish.ui.notifications.BackgroundLimitHint(onOpenSettings = {})
    }

    @Test fun officePreviews() {
        fun read(name: String, ext: String) =
            dev.finalish.core.media.OfficePreview.read(java.io.File(javaClass.classLoader!!.getResource("office/$name")!!.toURI()), ext)!!
        val doc = read("sample.docx", "docx") as dev.finalish.core.media.OfficeDoc.Document
        val sheet = read("sample.xlsx", "xlsx") as dev.finalish.core.media.OfficeDoc.Sheet
        val slides = read("sample.pptx", "pptx") as dev.finalish.core.media.OfficeDoc.Slides
        snap("office_previews") {
            androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth().height(380.dp)) { dev.finalish.ui.viewer.DocumentView(doc) }
            androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth().height(220.dp)) { dev.finalish.ui.viewer.SheetView(sheet) }
            androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth().height(340.dp)) { dev.finalish.ui.viewer.SlidesView(slides) }
        }
    }

    /** Settings › Open-source licenses, from the list the AboutLibraries plugin generates. */
    @Test fun licenses() = snap("licenses") {
        // Loaded up front: the screen's own async load would make the capture racy.
        val json = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            .resources.openRawResource(dev.finalish.R.raw.aboutlibraries).bufferedReader().use { it.readText() }
        val libs = com.mikepenz.aboutlibraries.Libs.Builder().withJson(json).build()
        dev.finalish.ui.settings.LicensesScreen(libs, onBack = {})
    }

    /** Tablet (expanded width): the home bar stands on the left; text-heavy tabs keep a readable width. */
    @Test
    @Config(qualifiers = "w1280dp-h800dp-night-xhdpi")
    fun tabletHome() = snap("tablet_home") {
        val json = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            .resources.openRawResource(dev.finalish.R.raw.aboutlibraries).bufferedReader().use { it.readText() }
        val libs = com.mikepenz.aboutlibraries.Libs.Builder().withJson(json).build()
        androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
            dev.finalish.ui.home.FloatingNav(current = 3, badge = 1, onSelect = {}, vertical = true, modifier = Modifier.align(androidx.compose.ui.Alignment.CenterStart))
            androidx.compose.foundation.layout.Box(Modifier.fillMaxSize().padding(start = 88.dp), contentAlignment = androidx.compose.ui.Alignment.TopCenter) {
                androidx.compose.foundation.layout.Box(Modifier.widthIn(max = 720.dp)) { dev.finalish.ui.settings.LicensesScreen(libs, onBack = {}) }
            }
        }
    }

    /** Intro art: the three steps once their light entrance has played. */
    @Test
    @Config(qualifiers = "w1100dp-h500dp-night-xhdpi")
    fun introArt() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            FinalishTheme {
                Row(Modifier.fillMaxSize().background(Palette.Ink).padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    repeat(3) { i ->
                        androidx.compose.foundation.layout.Box(
                            Modifier.weight(1f).height(340.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(20.dp)).background(Palette.Surface1),
                        ) { dev.finalish.ui.onboarding.IntroArt(i) }
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(3000) // past the entrance animations (the upload is still going)
        compose.onRoot().captureRoboImage("src/test/screenshots/intro_art.png")
    }

    /** Share link with several files: a mosaic of the first few, "+N" for the rest (3, 5 and 8 files). */
    @Test fun shareMosaic() = snap("share_mosaic") {
        val share = dev.finalish.core.model.Share("s1", name = "Saltmarsh")
        fun files(n: Int) = List(n) { i -> dev.finalish.core.model.Asset("f$i", name = "Shot_${i + 1}.mp4", mediaType = if (i % 2 == 0) "video/mp4" else "image/jpeg") }
        listOf(3, 5, 8).forEach { n ->
            dev.finalish.ui.shares.ShareMosaic(null, share, files(n), Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(androidx.compose.foundation.shape.RoundedCornerShape(16.dp)))
            androidx.compose.foundation.layout.Spacer(Modifier.height(16.dp))
        }
    }

    /** End of a share link's file list while more pages are still loading. */
    @Test fun shareFilesLoadingMore() = snap("share_files_loading_more") {
        Column(Modifier.fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(16.dp)).background(Palette.Surface2)) {
            dev.finalish.ui.shares.ShareFilesLoadingMore()
        }
    }

    /** Report form: the Frame.io plan the reporter is on (Italian, unanswered and answered). */
    @Test
    @Config(qualifiers = "it-w448dp-h997dp-night-xxhdpi")
    fun feedbackPlan() = snap("feedback_plan_it") {
        dev.finalish.ui.feedback.PlanLine(dev.finalish.core.feedback.FramePlan.Unknown) {}
        dev.finalish.ui.feedback.PlanLine(dev.finalish.core.feedback.FramePlan.Free) {}
    }

    /** Phone in landscape (compact height): the home bar moves to the left side, as on tablets. */
    @Test
    @Config(qualifiers = "w731dp-h411dp-night-xxhdpi")
    fun phoneLandscapeHome() = snap("phone_landscape_home") {
        val json = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            .resources.openRawResource(dev.finalish.R.raw.aboutlibraries).bufferedReader().use { it.readText() }
        val libs = com.mikepenz.aboutlibraries.Libs.Builder().withJson(json).build()
        androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
            dev.finalish.ui.home.FloatingNav(current = 2, badge = 1, onSelect = {}, vertical = true, modifier = Modifier.align(androidx.compose.ui.Alignment.CenterStart))
            androidx.compose.foundation.layout.Box(Modifier.fillMaxSize().padding(start = 88.dp)) { dev.finalish.ui.settings.LicensesScreen(libs, onBack = {}) }
        }
    }

    /** Tablet: a secondary screen (notifications) keeps a readable column instead of stretching. */
    @Test
    @Config(qualifiers = "w1280dp-h800dp-night-xhdpi")
    fun tabletNotifications() = snap("tablet_notifications") {
        fun e(id: String, kind: dev.finalish.core.notify.ActivityEvent.Kind, title: String, actors: List<String>, count: Int, at: String, read: Boolean = false) =
            dev.finalish.core.notify.ActivityEvent(id, kind, "a", "p1", title, fileId = "f$id", actors = actors, count = count, at = at, read = read)
        dev.finalish.ui.components.ReadableScreen {
            Column {
                dev.finalish.ui.shares.SimpleTopBar("Notifications", null, onBack = {})
                dev.finalish.ui.notifications.NotificationList(
                    listOf(
                        e("1", dev.finalish.core.notify.ActivityEvent.Kind.Comments, "Saltmarsh_Grade_v2.mp4", listOf("Tomás Okafor"), 2, "2025-10-06T14:32:00Z"),
                        e("2", dev.finalish.core.notify.ActivityEvent.Kind.Replies, "Kites_Cut_v4.mp4", listOf("Ines Varga", "Tomás Okafor"), 3, "2025-09-28T08:05:00Z"),
                        e("3", dev.finalish.core.notify.ActivityEvent.Kind.UploadReady, "Teaser_v3.mov", emptyList(), 1, "2025-09-27T18:40:00Z", read = true),
                    ),
                    mapOf("p1" to "Saltmarsh"),
                ) {}
            }
        }
    }

    /** Tablet (portrait): the intro keeps phone width, art and text together in the middle. */
    @Test
    @Config(qualifiers = "w800dp-h1280dp-night-xhdpi")
    fun tabletOnboarding() {
        compose.mainClock.autoAdvance = false
        compose.setContent { FinalishTheme { dev.finalish.ui.onboarding.IntroPager(onDone = {}, onDemo = {}) } }
        compose.mainClock.advanceTimeBy(3000) // past the art's entrance
        compose.onRoot().captureRoboImage("src/test/screenshots/tablet_onboarding.png")
    }

    /** Italian: the open pill grows to fit long labels ("Trasferimenti", "Impostazioni"). */
    @Test
    @Config(qualifiers = "it-w448dp-h997dp-night-xxhdpi")
    fun floatingNavItalian() = snap("floating_nav_it") {
        dev.finalish.ui.home.FloatingNav(current = 2, badge = 0, onSelect = {})
        androidx.compose.foundation.layout.Spacer(Modifier.height(16.dp))
        dev.finalish.ui.home.FloatingNav(current = 3, badge = 0, onSelect = {})
    }

    /** Comment field in Italian: phone width, then a 400dp side panel where the timecode moves above it. */
    @Test
    @Config(qualifiers = "it-w600dp-h600dp-night-xxhdpi")
    fun commentComposerNarrow() = snap("comment_composer_it") {
        listOf(448.dp, 400.dp).forEach { w ->
            dev.finalish.ui.viewer.CommentComposer(
                composer = dev.finalish.ui.viewer.ComposerState(),
                timed = true, currentTime = { "00:00:12:08" }, rangeLabel = { null },
                onText = {}, onToggleTime = {}, onToggleRange = {}, onToggleDraw = {}, onTogglePin = {}, onClearPin = {},
                onTool = {}, onColor = {}, onUndo = {}, onCancelEdit = {}, onSend = {},
                modifier = Modifier.width(w),
            )
            androidx.compose.foundation.layout.Spacer(Modifier.height(24.dp))
        }
    }

    /** A comment with replies: "Reply" opens the file on Frame.io (the public API can't post replies). */
    @Test fun commentReplies() = snap("comment_replies") {
        val noa = User(id = "1", name = "Noa Lindqvist")
        val mira = User(id = "2", name = "Mira Solberg")
        val comment = dev.finalish.core.model.Comment(
            id = "c1", text = "Can we hold the wide shot a beat longer?", owner = noa,
            timestamp = kotlinx.serialization.json.JsonPrimitive(290),
            replies = listOf(dev.finalish.core.model.Comment(id = "r1", text = "Sure, adding 12 frames.", owner = mira)),
        )
        dev.finalish.ui.viewer.CommentsList(
            state = dev.finalish.ui.viewer.ViewerState(
                file = dev.finalish.core.model.Asset("f1", name = "Saltmarsh_cut_v3.mp4", viewUrl = "https://next.frame.io/project/p1/view/f1"),
                loading = false, comments = listOf(comment), commentsLoading = false, me = mira,
            ),
            listState = androidx.compose.foundation.lazy.rememberLazyListState(),
            timeOf = { "00:00:12:02" },
            onSelect = {}, onToggleComplete = {}, onEdit = {}, onDelete = {}, onFilter = {},
        )
    }

    @Test fun appIcons() = snap("app_icons") {
        val icons = listOf(
            "Wisteria" to dev.finalish.R.drawable.ic_launcher_foreground,
            "Lavender" to dev.finalish.R.drawable.ic_launcher_foreground_lavanda,
            "Amber" to dev.finalish.R.drawable.ic_launcher_foreground_ambra,
            "Lime" to dev.finalish.R.drawable.ic_launcher_foreground_lime,
            "Mint" to dev.finalish.R.drawable.ic_launcher_foreground_menta,
            "Coral" to dev.finalish.R.drawable.ic_launcher_foreground_corallo,
            "Cyan" to dev.finalish.R.drawable.ic_launcher_foreground_ciano,
            "Black & white" to dev.finalish.R.drawable.ic_launcher_foreground_mono,
        )
        icons.chunked(2).forEach { row ->
            Row(Modifier.padding(bottom = 20.dp), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                row.forEach { (label, res) ->
                    Column(Modifier.weight(1f), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                        androidx.compose.foundation.layout.Box(
                            Modifier.size(120.dp).clip(androidx.compose.foundation.shape.CircleShape).background(androidx.compose.ui.graphics.Color(0xFF0A0A0C)),
                        ) {
                            androidx.compose.foundation.Image(
                                androidx.compose.ui.res.painterResource(res), label,
                                Modifier.size(120.dp).graphicsLayer { scaleX = 1.5f; scaleY = 1.5f },
                            )
                        }
                        androidx.compose.material3.Text(label, color = androidx.compose.ui.graphics.Color.White, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            }
        }
    }

    @Test fun folderUploadSheet() = snap("folder_upload_sheet") {
        val f = { name: String, size: Long -> dev.finalish.core.transfer.LocalFile("content://x/$name", name, size) }
        val root = dev.finalish.core.transfer.LocalFolder(
            name = "Day 2 rushes",
            files = listOf(f("A001.mov", 2_100_000_000), f("A002.mov", 1_800_000_000)),
            folders = listOf(dev.finalish.core.transfer.LocalFolder("Sound", files = listOf(f("Boom.wav", 410_000_000)))),
        )
        val uri = android.net.Uri.parse("content://x/tree")
        androidx.compose.foundation.layout.Box(Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(24.dp)).background(Palette.Surface2).padding(top = 20.dp)) {
            dev.finalish.ui.browser.FolderUploadContent(
                dev.finalish.ui.browser.FolderUploadUi.Ready(
                    uri, root, newName = "Day 2 rushes (2)",
                    existing = dev.finalish.core.transfer.FolderTree("Day 2 rushes", files = listOf(dev.finalish.core.transfer.RemoteFile("r", "A001.mov", 2_100_000_000)), id = "R"),
                ),
                "Brand film", {}, {}, {}, {},
            )
        }
        androidx.compose.foundation.layout.Spacer(Modifier.height(16.dp))
        androidx.compose.foundation.layout.Box(Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(24.dp)).background(Palette.Surface2).padding(top = 20.dp)) {
            dev.finalish.ui.browser.FolderUploadContent(dev.finalish.ui.browser.FolderUploadUi.Scanning(uri, 12), "Brand film", {}, {}, {}, {})
        }
    }

    /** Status, rating and the other fields for a selection of files (the folder's ⋯ menu). */
    @Test fun bulkFields() = snap("bulk_fields") {
        val status = dev.finalish.core.model.MetadataField(
            fieldType = "select", definitionId = "st", name = "Status", mutable = true,
            options = listOf(
                dev.finalish.core.model.SelectOption("1", "Needs Review"),
                dev.finalish.core.model.SelectOption("2", "In Progress"),
                dev.finalish.core.model.SelectOption("3", "Approved"),
            ),
        )
        val rating = dev.finalish.core.model.MetadataField(fieldType = "rating", definitionId = "rt", name = "Rating", mutable = true)
        val others = listOf(
            dev.finalish.core.model.MetadataField(fieldType = "select", definitionId = "ch", name = "Channel", mutable = true, options = listOf(dev.finalish.core.model.SelectOption("tv", "TV"), dev.finalish.core.model.SelectOption("web", "Web"))),
            dev.finalish.core.model.MetadataField(fieldType = "text", definitionId = "nt", name = "Notes", mutable = true),
            dev.finalish.core.model.MetadataField(fieldType = "toggle", definitionId = "fn", name = "Final", mutable = true),
            dev.finalish.core.model.MetadataField(fieldType = "date", definitionId = "dl", name = "Deadline", mutable = true, value = kotlinx.serialization.json.JsonPrimitive("2026-12-01")),
        )
        val fields = dev.finalish.core.data.Remote(data = dev.finalish.ui.browser.FolderViewModel.BulkFields(status, rating, others), loading = false)
        val dialog = Modifier.fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(24.dp)).background(Palette.Surface2).padding(20.dp)
        androidx.compose.foundation.layout.Box(dialog) {
            dev.finalish.ui.browser.BulkFieldDialogContent(skippedFolders = true, isStatus = true, fields = fields, onStatus = { _, _ -> }, onRating = { _, _ -> })
        }
        androidx.compose.foundation.layout.Spacer(Modifier.height(12.dp))
        androidx.compose.foundation.layout.Box(dialog) {
            dev.finalish.ui.browser.BulkFieldDialogContent(skippedFolders = false, isStatus = false, fields = fields, onStatus = { _, _ -> }, onRating = { _, _ -> })
        }
        androidx.compose.foundation.layout.Spacer(Modifier.height(16.dp))
        androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(24.dp)).background(Palette.Surface1).padding(top = 16.dp)) {
            dev.finalish.ui.browser.BulkFieldsContent(3, skippedFolders = true, fields = fields, onDone = {}) { f ->
                dev.finalish.ui.viewer.MetadataFieldRow(f, emptyMap(), {}, {}, {}, {}, {}, {}, {})
            }
        }
    }

    @Test fun folderDownloadSheet() = snap("folder_download_sheet") {
        val f = { id: String, name: String, size: Long -> dev.finalish.core.transfer.RemoteFile(id, name, size) }
        val tree = dev.finalish.core.transfer.FolderTree(
            name = "Brand film",
            files = listOf(f("1", "Script.pdf", 2_400_000), f("2", "Moodboard.png", 8_100_000)),
            stacks = listOf(dev.finalish.core.transfer.RemoteStack("Edit.mov", listOf(f("3", "Edit_v2.mov", 1_900_000_000), f("4", "Edit_v1.mov", 1_700_000_000)))),
            folders = listOf(dev.finalish.core.transfer.FolderTree("Stills", files = listOf(f("5", "A.jpg", 6_000_000), f("6", "B.jpg", 5_500_000)))),
        )
        androidx.compose.foundation.layout.Box(Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(24.dp)).background(Palette.Surface2).padding(top = 20.dp)) {
            dev.finalish.ui.browser.FolderDownloadContent(dev.finalish.ui.browser.FolderDownloadUi.Ready("Brand film", tree), {}, {}, {})
        }
        androidx.compose.foundation.layout.Spacer(Modifier.height(16.dp))
        androidx.compose.foundation.layout.Box(Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(24.dp)).background(Palette.Surface2).padding(top = 20.dp)) {
            dev.finalish.ui.browser.FolderDownloadContent(dev.finalish.ui.browser.FolderDownloadUi.Scanning("Brand film", 37), {}, {}, {})
        }
    }

    @Test fun sharesPicker() = snap("shares_picker") {
        val shares = listOf(
            dev.finalish.core.model.Share("s1", name = "Rough Cut Review", access = "public", enabled = true, createdAt = "2026-01-02T00:00:00Z"),
            dev.finalish.core.model.Share("s2", name = "Color Grade", access = "passphrase", enabled = true, createdAt = "2026-01-01T00:00:00Z"),
            dev.finalish.core.model.Share("s3", name = null, access = "private", enabled = false, createdAt = "2025-12-28T00:00:00Z"),
        )
        androidx.compose.foundation.layout.Box(Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(24.dp)).background(Palette.Surface2).padding(vertical = 12.dp)) {
            dev.finalish.ui.shares.SharesPicker(shares = shares, onPick = {})
        }
    }

    /** Frame.io finished the file but gives this user no media: the viewer stage offers the web instead. */
    @Test fun mediaUnavailable() = snap("media_unavailable") {
        androidx.compose.foundation.layout.Box(
            Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(androidx.compose.foundation.shape.RoundedCornerShape(16.dp))
                .background(androidx.compose.ui.graphics.Color.Black),
            contentAlignment = androidx.compose.ui.Alignment.Center,
        ) {
            dev.finalish.ui.viewer.MediaUnavailableCard(onOpenOnFrameio = {}, modifier = Modifier.padding(16.dp))
        }
    }

    /** A viewer's project "⋯": only notifications, Members and Collections; no rename, archive, delete or sharing. */
    @Test fun projectMenuViewer() = snap("project_menu_viewer") {
        androidx.compose.foundation.layout.Box(Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(24.dp)).background(Palette.Surface2).padding(top = 20.dp)) {
            dev.finalish.ui.home.ProjectMenuContent(
                project = dev.finalish.core.model.Project("p1", name = "Saltmarsh", storage = 2_100_000_000),
                workspaceName = "Mosswood Pictures", cover = null,
                members = 4, shares = 2, collections = 1,
                notifying = true, onNotifying = {},
                actions = dev.finalish.ui.home.projectActionsFor(dev.finalish.core.model.FileAccess.ofRole("viewer")),
                onShares = {}, onCollections = {}, onMembers = {}, onTrash = {}, onSendLink = {},
                onRename = {}, onRestricted = {}, onArchive = {}, onDelete = {},
            )
        }
    }

    /** A viewer's Members screen: the list and roles, no Add, no role menus. */
    @Test fun membersViewer() = snap("members_viewer") {
        val editors = dev.finalish.core.model.UserGroup("1", "Editors", "✂️", 4)
        dev.finalish.ui.members.GroupRoleRow(dev.finalish.core.model.GroupRole(editors, "editor"), "projects", {}, {}, canManage = false)
        listOf(
            dev.finalish.core.model.UserRole("full_access", User("u1", name = "Noa Lindqvist", email = "noa@example.com")),
            dev.finalish.core.model.UserRole("commenter", User("u2", name = "Mira Solberg", email = "mira@example.com")),
            dev.finalish.core.model.UserRole("viewer", User("u3", name = "Teo Varga", email = "teo@example.com")),
        ).forEach { dev.finalish.ui.members.MemberRow(it, "projects", {}, {}, canManage = false) }
    }

    /** Share link › Watermark template › New template / edit. */
    @Test fun watermarkEditor() = snap("watermark_editor") {
        androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(24.dp)).background(Palette.Surface1).padding(top = 20.dp)) {
            dev.finalish.ui.shares.WatermarkTemplateEditorContent(
                draft = dev.finalish.ui.shares.WatermarkDraft(name = "Client review", lines = listOf("email", "timestamp", "custom_text"), customText = "CONFIDENTIAL", position = "bottom_right", fontSize = "medium", alpha = 0.6),
                isNew = false, otherBlocks = 1, saving = false, error = null, onChange = {}, onSave = {},
            )
        }
    }

    /** Settings › People in the account, for an admin: roles to change, owner fixed, no Add or Remove. */
    @Test fun membersAccount() = snap("members_account") {
        listOf(
            dev.finalish.core.model.UserRole("owner", User("u1", name = "Noa Lindqvist", email = "noa@example.com")),
            dev.finalish.core.model.UserRole("admin", User("u2", name = "Mira Solberg", email = "mira@example.com")),
            dev.finalish.core.model.UserRole("member", User("u3", name = "Teo Varga", email = "teo@example.com")),
        ).forEach { dev.finalish.ui.members.MemberRow(it, dev.finalish.ui.members.ACCOUNT_SCOPE, {}, {}, canManage = true) }
    }

    /** A viewer's comments: no marking done, and a note where the composer would be. */
    @Test fun commentsViewer() = snap("comments_viewer") {
        val noa = User(id = "1", name = "Noa Lindqvist")
        val comment = dev.finalish.core.model.Comment(
            id = "c1", text = "Can we hold the wide shot a beat longer?", owner = noa,
            timestamp = kotlinx.serialization.json.JsonPrimitive(290),
        )
        androidx.compose.foundation.layout.Box(Modifier.height(260.dp)) {
            dev.finalish.ui.viewer.CommentsList(
                state = dev.finalish.ui.viewer.ViewerState(
                    file = dev.finalish.core.model.Asset("f1", name = "Saltmarsh_cut_v3.mp4", viewUrl = "https://next.frame.io/project/p1/view/f1"),
                    loading = false, comments = listOf(comment), commentsLoading = false, me = User(id = "3", name = "Teo Varga"),
                    access = dev.finalish.core.model.FileAccess.ofRole("viewer"),
                ),
                listState = androidx.compose.foundation.lazy.rememberLazyListState(),
                timeOf = { "00:00:12:02" },
                onSelect = {}, onToggleComplete = {}, onEdit = {}, onDelete = {}, onFilter = {},
                canComment = false,
            )
        }
        dev.finalish.ui.viewer.CommentsReadOnlyNote()
    }

    /** "Share to Final(ish)" → Upload to: a project where the role can't upload is dimmed with a note. */
    @Test fun shareInProjectsViewer() = snap("share_in_projects_viewer") {
        Column(Modifier.background(Palette.Surface1).padding(top = 20.dp)) {
            dev.finalish.ui.home.ShareInProjects(
                projects = listOf(
                    dev.finalish.core.model.Project("p1", name = "Saltmarsh"),
                    dev.finalish.core.model.Project("p2", name = "Client review (shared)"),
                    dev.finalish.core.model.Project("p3", name = "Mosswood promo"),
                ),
                lastUsed = "p1", readOnly = setOf("p2"), checking = null, onPick = {},
            )
        }
    }

    /** DrawToolbar in a narrow 340 dp landscape side panel: tools, colors, undo/redo/clear stay scrollable beside Done. */
    @Test fun drawToolbarNarrow() = snap("draw_toolbar_narrow") {
        androidx.compose.foundation.layout.Box(Modifier.width(340.dp)) {
            dev.finalish.ui.viewer.DrawToolbar(
                composer = dev.finalish.ui.viewer.ComposerState(
                    drawing = true,
                    tool = dev.finalish.ui.viewer.DrawTool.Arrow,
                    color = Palette.Annotation[1],
                ),
                onTool = {},
                onColor = {},
                onUndo = {},
                onRedo = {},
                onClearShapes = {},
                onDone = {},
            )
        }
    }

    /** Mono accent + OLED Pure Black: verifies Palette.OnAccent contrast across badges, VersionsPanel and FloatingNav. */
    @Test fun monoOledContrast() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            ApplyThemeSettings(accent = AccentTheme.Mono.name, dynamic = false, pureBlack = true)
            FinalishTheme {
                Column(
                    Modifier.fillMaxSize().background(Palette.Ink).statusBarsPadding().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        dev.finalish.ui.browser.VersionBadge(count = 3)
                        dev.finalish.ui.viewer.ResolutionBadge("4K")
                        dev.finalish.ui.home.AccountBadge(dev.finalish.core.model.Account(id = "a1", displayName = "Mosswood Pictures"), 32.dp)
                    }
                    val me = User(id = "u", name = "Noa Lindqvist")
                    val versions = listOf(
                        dev.finalish.core.model.Asset("v1", name = "Spot - Offline.mp4", mediaType = "video/mp4", creator = me),
                        dev.finalish.core.model.Asset("v2", name = "Spot - Graded.mp4", mediaType = "video/mp4", creator = me),
                    )
                    androidx.compose.foundation.layout.Box(Modifier.height(260.dp)) {
                        dev.finalish.ui.viewer.VersionsPanel(versions, "v2", {}, { _, _ -> })
                    }
                    dev.finalish.ui.home.FloatingNav(current = 0, badge = 2, onSelect = {})
                }
            }
        }
        compose.mainClock.advanceTimeBy(500)
        compose.onRoot().captureRoboImage("src/test/screenshots/mono_oled_contrast.png")
    }

    /** FloatingNav at 200% font scale on a 360 dp phone: active pill caps responsively without clipping right-hand tabs. */
    @Test
    @Config(qualifiers = "w360dp-h640dp-night-xxhdpi")
    fun floatingNavLargeFont() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val base = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(base.density, fontScale = 2.0f),
            ) {
                FinalishTheme {
                    Column(
                        Modifier.fillMaxSize().background(Palette.Ink).statusBarsPadding().padding(horizontal = 8.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                        horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                    ) {
                        dev.finalish.ui.home.FloatingNav(current = 0, badge = 0, onSelect = {})
                        dev.finalish.ui.home.FloatingNav(current = 2, badge = 1, onSelect = {})
                        dev.finalish.ui.home.FloatingNav(current = 3, badge = 0, onSelect = {})
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(500)
        compose.onRoot().captureRoboImage("src/test/screenshots/floating_nav_large_font.png")
    }

    /** Settings › Account People › tap a user: groups, workspaces, and projects with roles. */
    @Test fun userMemberships() = snap("user_memberships") {
        val member = dev.finalish.core.model.UserRole(
            role = "member",
            user = User(id = "u2", name = "Kai Brennan", email = "kai@example.com"),
        )
        val memberships = listOf(
            dev.finalish.core.model.AccountUserMembership("g1", type = "group", name = "Editors"),
            dev.finalish.core.model.AccountUserMembership("g2", type = "group", name = "Sound team"),
            dev.finalish.core.model.AccountUserMembership("ws1", type = "workspace", name = "Commercial", role = "editor"),
            dev.finalish.core.model.AccountUserMembership("ws2", type = "workspace", name = "Documentary", role = "commenter"),
            dev.finalish.core.model.AccountUserMembership("p1", type = "project", name = "Saltmarsh — Spring Campaign", role = "full_access"),
            dev.finalish.core.model.AccountUserMembership("p2", type = "project", name = "Velo Bikes Launch", role = "editor"),
        )
        androidx.compose.foundation.layout.Box(
            Modifier.fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(24.dp)).background(Palette.Surface1).padding(top = 20.dp),
        ) {
            dev.finalish.ui.members.UserMembershipsContent(
                member = member,
                memberships = memberships,
                error = null,
                onRetry = {},
            )
        }
    }

    @Test fun transcriptPanelAndCaptionOverlay() {
        compose.mainClock.autoAdvance = false
        val tracks = listOf(
            dev.finalish.core.model.Transcription(
                id = "tr-1",
                fileId = "v1",
                displayName = "English (US)",
                locale = "en-US",
                source = "generated",
                status = "success",
            ),
            dev.finalish.core.model.Transcription(
                id = "tr-2",
                fileId = "v1",
                displayName = "Italiano (IT)",
                locale = "it-IT",
                source = "upload",
                status = "success",
            ),
        )
        val cues = listOf(
            dev.finalish.core.media.TranscriptCue(0, 500L, 4200L, "At first light, the tide pulls back across the saltmarsh.", "Narrator"),
            dev.finalish.core.media.TranscriptCue(1, 4400L, 9100L, "Every colour in the spring collection starts right here on the coast.", "Narrator"),
            dev.finalish.core.media.TranscriptCue(2, 9500L, 14800L, "Hold the wide frame six more frames before cutting to the detail shot.", "Kai"),
            dev.finalish.core.media.TranscriptCue(3, 15200L, 21000L, "Lift the shadows slightly in the foreground and keep the natural grain.", "Ines"),
        )
        val state = dev.finalish.ui.viewer.TranscriptState(
            tracks = tracks,
            selectedTrackId = "tr-1",
            cues = cues,
            captionsEnabled = true,
        )
        compose.setContent {
            FinalishTheme {
                Column(Modifier.fillMaxSize().background(Palette.Ink).statusBarsPadding()) {
                    androidx.compose.foundation.layout.Box(
                        Modifier
                            .fillMaxWidth()
                            .height(140.dp)
                            .background(androidx.compose.ui.graphics.Color(0xFF161920)),
                    ) {
                        dev.finalish.ui.viewer.CaptionOverlay(
                            cues = cues,
                            positionMs = { 6000L },
                            modifier = Modifier
                                .align(androidx.compose.ui.Alignment.BottomCenter)
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    }
                    dev.finalish.ui.viewer.TranscriptPanel(
                        state = state,
                        positionMs = { 6000L },
                        timeLabel = { ms -> dev.finalish.core.util.Format.clock(ms) },
                        showCaptionsToggle = true,
                        canExport = true,
                        onQuery = {},
                        onSeek = {},
                        onSelectTrack = {},
                        onSelectLocale = {},
                        onToggleCaptions = {},
                        onExport = {},
                        onRefresh = {},
                        onRetry = {},
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        compose.mainClock.advanceTimeBy(500)
        compose.onRoot().captureRoboImage("src/test/screenshots/transcript_panel.png")
    }
}
