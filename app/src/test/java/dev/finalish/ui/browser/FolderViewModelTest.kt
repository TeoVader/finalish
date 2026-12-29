package dev.finalish.ui.browser

import androidx.lifecycle.SavedStateHandle
import dev.finalish.core.data.SettingsStore
import dev.finalish.core.transfer.TransferManager
import dev.finalish.core.transfer.TransferStore
import dev.finalish.testing.FakeFrameio.Companion.page
import dev.finalish.testing.ViewModelTest
import dev.finalish.testing.awaitValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class FolderViewModelTest : ViewModelTest() {
    private lateinit var vm: FolderViewModel
    private lateinit var saved: SavedStateHandle

    @Before fun setUp() {
        frameio.on(
            "GET accounts/acc/folders/f1/children",
            page(
                """{"id":"c1","type":"file","name":"clip.mov","media_type":"video/quicktime","created_at":"2026-01-02T00:00:00Z"}""",
                """{"id":"p1","type":"file","name":"photo.jpg","media_type":"image/jpeg","created_at":"2026-01-03T00:00:00Z"}""",
                """{"id":"d1","type":"folder","name":"Dailies"}""",
                """{"id":"n1","type":"file","name":"notes.pdf","media_type":"application/pdf","created_at":"2026-01-01T00:00:00Z"}""",
            ),
        )
        val settings = SettingsStore(app, testScope)
        val transfers = TransferStore(app.filesDir.resolve("folder-test").apply { deleteRecursively() })
        saved = SavedStateHandle()
        vm = FolderViewModel(app, saved, frameio.repository, settings, transfers, TransferManager(app, transfers, settings, testScope))
        vm.bind("acc", "f1")
        awaitValue(vm.items) { it.size == 4 }
    }

    @Test fun `folders come first`() {
        assertEquals("d1", vm.items.value.first().id)
    }

    @Test fun `the search field filters by name and survives process death`() {
        vm.setFilter("CLIP")
        assertEquals(listOf("c1"), awaitValue(vm.items) { it.size == 1 }.map { it.id })
        assertEquals("CLIP", saved.get<String>("filter"))
    }

    @Test fun `a type chip shows only that kind and toggles off when tapped again`() {
        vm.setKind(KindFilter.Images)
        assertEquals(listOf("p1"), awaitValue(vm.items) { it.size == 1 }.map { it.id })
        vm.setKind(KindFilter.Images)
        assertEquals(KindFilter.All, vm.kind.value)
        awaitValue(vm.items) { it.size == 4 }
    }

    @Test fun `select all takes what is visible, and selection toggles`() {
        vm.setKind(KindFilter.Documents)
        awaitValue(vm.items) { it.size == 1 }
        vm.selectAll()
        assertEquals(setOf("n1"), vm.selection.value)
        vm.toggleSelect("c1")
        assertEquals(setOf("n1", "c1"), vm.selection.value)
        vm.toggleSelect("n1")
        assertEquals(listOf("c1"), vm.selected().map { it.id })
        vm.clearSelection()
        assertTrue(vm.selection.value.isEmpty())
    }

    @Test fun `addToShare adds single item, clears selection and reports success`() {
        frameio.on("POST accounts/acc/shares/s1/assets", "{}")
        val share = dev.finalish.core.model.Share("s1", name = "Client Review")
        val asset = vm.items.value.first { it.id == "c1" }
        vm.toggleSelect("c1")
        assertEquals(setOf("c1"), vm.selection.value)
        val messages = record(vm.messages)

        vm.addToShare(share, listOf(asset))

        assertTrue(vm.selection.value.isEmpty())
        assertTrue("POST accounts/acc/shares/s1/assets" in frameio.calls)
        assertEquals(listOf(app.getString(dev.finalish.R.string.viewer_msg_added_to_share, "Client Review")), awaitValue(messages) { it.isNotEmpty() })
    }

    @Test fun `addToShare adds multiple items and reports count`() {
        frameio.on("POST accounts/acc/shares/s1/assets", "{}")
        val share = dev.finalish.core.model.Share("s1", name = "Client Review")
        val assets = vm.items.value.take(2)
        vm.toggleSelect(assets[0].id)
        vm.toggleSelect(assets[1].id)
        val messages = record(vm.messages)

        vm.addToShare(share, assets)

        assertTrue(vm.selection.value.isEmpty())
        assertEquals(listOf(app.getString(dev.finalish.R.string.shares_added_n_to_link, 2)), awaitValue(messages) { it.isNotEmpty() })
    }

    @Test fun `addToShare reports single item failure with error message`() {
        frameio.on("POST accounts/acc/shares/s1/assets", """{"errors":[{"detail":"Folders cannot be added to share"}]}""", code = 422)
        val share = dev.finalish.core.model.Share("s1", name = "Client Review")
        val folder = vm.items.value.first { it.id == "d1" }
        val messages = record(vm.messages)

        vm.addToShare(share, listOf(folder))

        assertTrue(vm.selection.value.isEmpty())
        assertEquals(listOf("Folders cannot be added to share"), awaitValue(messages) { it.isNotEmpty() })
    }

    @Test fun `addToShare reports failure count for multiple items`() {
        frameio.on("POST accounts/acc/shares/s1/assets", """{"errors":[{"detail":"Cannot add"}]}""", code = 422)
        val share = dev.finalish.core.model.Share("s1", name = "Client Review")
        val assets = vm.items.value.take(3)
        val messages = record(vm.messages)

        vm.addToShare(share, assets)

        assertTrue(vm.selection.value.isEmpty())
        assertEquals(listOf(app.resources.getQuantityString(dev.finalish.R.plurals.shares_couldnt_add_items, 3, 3)), awaitValue(messages) { it.isNotEmpty() })
    }

    private val selection = listOf(
        dev.finalish.core.model.Asset("c1", type = "file", name = "clip.mov", projectId = "pr"),
        dev.finalish.core.model.Asset("s1", type = "version_stack", name = "cut", projectId = "pr", headVersion = dev.finalish.core.model.Asset("h1", name = "cut v3")),
        dev.finalish.core.model.Asset("d1", type = "folder", name = "Dailies", projectId = "pr"),
    )
    private val status = dev.finalish.core.model.MetadataField(fieldType = "select", definitionId = "st", name = "Status", mutable = true)
    private val rating = dev.finalish.core.model.MetadataField(fieldType = "rating", definitionId = "rt", name = "Rating", mutable = true)
    private val metadataRoute = "PATCH accounts/acc/projects/pr/metadata/values"

    @Test fun `a status goes on the selected files and each stack's current version in one call, folders left out`() {
        frameio.on(metadataRoute, "{}")
        val messages = record(vm.messages)

        vm.setBulkStatus(selection, status, dev.finalish.core.model.SelectOption("approved", "Approved"))

        val sent = frameio.bodies.filter { it.first == metadataRoute }.map { it.second }
        assertEquals(1, sent.size)
        assertTrue(sent.single(), sent.single().contains("""file_ids":["c1","h1"]"""))
        assertTrue(sent.single(), sent.single().contains("""value":["approved"]"""))
        assertEquals(listOf("Status set on 2 files"), awaitValue(messages) { it.isNotEmpty() })
    }

    @Test fun `no status sends an empty list`() {
        frameio.on(metadataRoute, "{}")
        vm.setBulkStatus(selection.take(1), status, null)
        assertTrue(frameio.bodies.single { it.first == metadataRoute }.second.contains("""value":[]"""))
    }

    @Test fun `removing the rating clears it file by file`() {
        frameio.on(metadataRoute, "{}")
        vm.setBulkRating(selection, rating, 0)
        val sent = frameio.bodies.filter { it.first == metadataRoute }.map { it.second }
        assertEquals(2, sent.size)
        assertTrue(sent[0].contains("""file_ids":["c1"]""") && sent[1].contains("""file_ids":["h1"]"""))
    }

    @Test fun `another field goes on all files at once, and a cleared text field goes file by file`() {
        frameio.on(metadataRoute, "{}")
        val notes = dev.finalish.core.model.MetadataField(fieldType = "text", definitionId = "nt", name = "Notes", mutable = true)
        vm.toggleSelect("c1")

        vm.setBulkField(selection, notes, kotlinx.serialization.json.JsonPrimitive("Graded"))
        vm.setBulkField(selection, notes, kotlinx.serialization.json.JsonArray(emptyList()))

        val sent = frameio.bodies.filter { it.first == metadataRoute }.map { it.second }
        assertEquals(3, sent.size)
        assertTrue(sent[0], sent[0].contains("""file_ids":["c1","h1"]""") && sent[0].contains("""value":"Graded""""))
        assertTrue(sent[1].contains("""file_ids":["c1"]""") && sent[2].contains("""file_ids":["h1"]"""))
        // The fields sheet stays open on the same selection.
        assertEquals(setOf("c1"), vm.selection.value)
    }

    @Test fun `deleting skips version stacks and says so`() {
        frameio.on("DELETE accounts/acc/files/c1", "", code = 204)
        val messages = record(vm.messages)
        val file = dev.finalish.core.model.Asset("c1", type = "file", name = "clip.mov", parentId = "f1")
        val stack = dev.finalish.core.model.Asset("s1", type = "version_stack", name = "cut", parentId = "f1")

        vm.delete(listOf(file, stack))

        assertTrue(frameio.calls.contains("DELETE accounts/acc/files/c1"))
        assertTrue(frameio.calls.none { "version_stacks" in it && it.startsWith("DELETE") })
        val skipped = app.resources.getQuantityString(dev.finalish.R.plurals.browser_msg_stacks_not_deleted, 1, 1)
        assertTrue(awaitValue(messages) { it.size >= 2 }.contains(skipped))
    }

    @Test fun `a version stack has no Delete in its menu`() {
        val stack = dev.finalish.core.model.Asset("s1", type = "version_stack", name = "cut")
        val file = dev.finalish.core.model.Asset("c1", type = "file", name = "clip.mov")
        val full = dev.finalish.core.model.FileAccess.Full
        assertTrue(FileAction.Delete !in fileActionsFor(stack, full))
        assertTrue(FileAction.Delete in fileActionsFor(file, full))
    }

    @Test fun `clearAllFilters resets text, kind and field filters together`() {
        vm.setFilter("clip")
        vm.setKind(KindFilter.Video)
        vm.addFilter(FieldFilter("Status", FilterOp.Is, "Approved"))
        awaitValue(vm.items) { it.isEmpty() }

        vm.clearAllFilters()

        assertEquals("", vm.filter.value)
        assertEquals(KindFilter.All, vm.kind.value)
        assertTrue(vm.filters.value.isEmpty())
        assertEquals(4, awaitValue(vm.items) { it.size == 4 }.size)
    }

    @Test fun `batch delete continues past individual failures and reports partial outcome`() {
        frameio.on("DELETE accounts/acc/files/c1", "", code = 204)
        frameio.on("DELETE accounts/acc/files/p1", """{"errors":[{"detail":"Forbidden"}]}""", code = 403)
        frameio.on("DELETE accounts/acc/files/n1", "", code = 204)
        val messages = record(vm.messages)
        val targets = vm.items.value.filter { it.isFile }

        vm.delete(targets)

        val shown = awaitValue(messages) { it.isNotEmpty() }
        assertTrue("DELETE accounts/acc/files/c1" in frameio.calls)
        assertTrue("DELETE accounts/acc/files/p1" in frameio.calls)
        assertTrue("DELETE accounts/acc/files/n1" in frameio.calls)
        assertEquals(listOf(app.getString(dev.finalish.R.string.browser_msg_delete_partial, 2, 1)), shown)
    }

    @Test fun `offline download emits one summary snackbar and notes skipped folders`() {
        frameio.on(
            "GET accounts/acc/files/c1",
            dev.finalish.testing.FakeFrameio.data("""{"id":"c1","type":"file","name":"clip.mov","media_type":"video/quicktime","media_links":{"original":{"download_url":"https://example.com/c1.mov"}}}"""),
        )
        frameio.on(
            "GET accounts/acc/files/p1",
            dev.finalish.testing.FakeFrameio.data("""{"id":"p1","type":"file","name":"photo.jpg","media_type":"image/jpeg","media_links":{"original":{"download_url":"https://example.com/p1.jpg"}}}"""),
        )
        val messages = record(vm.messages)
        val mixed = listOf(
            vm.items.value.first { it.id == "c1" },
            vm.items.value.first { it.id == "p1" },
            vm.items.value.first { it.id == "d1" },
        )

        vm.download(mixed)

        val shown = awaitValue(messages) { it.isNotEmpty() }
        assertEquals(1, shown.size)
        assertTrue(shown.single().contains(app.resources.getQuantityString(dev.finalish.R.plurals.browser_msg_saving_offline, 2, 2)))
        assertTrue(shown.single().contains(app.resources.getQuantityString(dev.finalish.R.plurals.browser_msg_folders_skipped, 1, 1)))
    }

    @Test fun `smart search matches multi-token name, status, codec and creator with relevance ranking`() {
        frameio.on(
            "GET accounts/acc/folders/f2/children",
            page(
                """{"id":"meta","type":"file","name":"Take_01.mov","media_type":"video/quicktime","creator":{"name":"Elena"},"metadata":[{"field_type":"select","field_definition_name":"Status","value":[{"id":"1","display_name":"Approved"}]},{"field_type":"text","field_definition_name":"Video Codec","value":"ProRes"}]}""",
                """{"id":"sub","type":"file","name":"superprores_clip.mov","media_type":"video/quicktime"}""",
                """{"id":"bound","type":"file","name":"A004_ProRes_V2.mov","media_type":"video/quicktime"}""",
                """{"id":"prefix","type":"file","name":"prores_master.mov","media_type":"video/quicktime"}""",
            ),
        )
        val settings = SettingsStore(app, testScope)
        val transfers = TransferStore(app.filesDir.resolve("folder-smart-test").apply { deleteRecursively() })
        val smartVm = FolderViewModel(app, SavedStateHandle(), frameio.repository, settings, transfers, TransferManager(app, transfers, settings, testScope))
        smartVm.bind("acc", "f2")
        awaitValue(smartVm.items) { it.size == 4 }

        // Relevance order: prefix -> boundary -> substring -> metadata match.
        smartVm.setFilter("prores")
        assertEquals(listOf("prefix", "bound", "sub", "meta"), awaitValue(smartVm.items) { it.firstOrNull()?.id == "prefix" }.map { it.id })

        // Multi-token AND across name + creator + status.
        smartVm.setFilter("elena approved")
        assertEquals(listOf("meta"), awaitValue(smartVm.items) { it.size == 1 }.map { it.id })
    }
}
