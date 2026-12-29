package dev.finalish.ui.search

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
import dev.finalish.core.data.SettingsStore
import dev.finalish.testing.ViewModelTest
import dev.finalish.testing.awaitValue
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SearchViewModelTest : ViewModelTest() {
    private lateinit var settings: SettingsStore
    private lateinit var vm: SearchViewModel

    @Before fun setUp() {
        val dataStore = PreferenceDataStoreFactory.create(scope = testScope) {
            File(app.filesDir, "search-settings-${UUID.randomUUID()}.preferences_pb")
        }
        settings = SettingsStore(app, testScope, dataStore)
        vm = SearchViewModel(app, SavedStateHandle(), frameio.repository, settings)
    }

    private fun hit(id: String, name: String) =
        """{"type":"file_result","result":{"id":"$id","type":"file","name":"$name"}}"""

    @Test fun `RememberRecent saves query without resetting pagination or refiring search`() {
        frameio.on(
            "POST accounts/acc1/search",
            """{"data":[${hit("f1", "clip.mov")}],"links":{"next":"/v4/accounts/acc1/search?after=cur2"}}""",
        )
        vm.onEvent(SearchEvent.SetAccount("acc1"))
        vm.onEvent(SearchEvent.SetQuery("clip"))
        vm.onEvent(SearchEvent.Submit)
        awaitValue(vm.ui) { it.results?.size == 1 && it.next == "cur2" }
        val callsBefore = frameio.calls.size

        vm.onEvent(SearchEvent.RememberRecent("clip"))

        assertEquals(callsBefore, frameio.calls.size)
        assertEquals("cur2", vm.ui.value.next)
        assertEquals(listOf("clip"), vm.ui.value.recent)
    }

    @Test fun `RemoveRecent removes entry from recent history and persists to SettingsStore`() = runBlocking {
        vm.onEvent(SearchEvent.RememberRecent("drone"))
        vm.onEvent(SearchEvent.RememberRecent("grade"))
        assertEquals(listOf("grade", "drone"), vm.ui.value.recent)

        vm.onEvent(SearchEvent.RemoveRecent("grade"))

        assertEquals(listOf("drone"), vm.ui.value.recent)
        awaitValue(settings.settings) { it.recentSearches == listOf("drone") }
        assertEquals(listOf("drone"), settings.current().recentSearches)
    }

    @Test fun `switching account clears old results and re-runs non-empty query`() {
        frameio.on("POST accounts/acc1/search", """{"data":[${hit("f1", "a.mov")}],"links":{"next":"/v4/accounts/acc1/search?after=cur1"}}""")
        frameio.on("POST accounts/acc2/search", """{"data":[${hit("f2", "b.mov")}],"links":{"next":null}}""")

        vm.onEvent(SearchEvent.SetAccount("acc1"))
        vm.onEvent(SearchEvent.SetQuery("cut"))
        vm.onEvent(SearchEvent.Submit)
        awaitValue(vm.ui) { it.results?.size == 1 && it.next == "cur1" }

        vm.onEvent(SearchEvent.SetAccount("acc2"))
        val afterSwitch = awaitValue(vm.ui) {
            it.results?.singleOrNull()?.let { r -> (r as dev.finalish.core.data.SearchResult.AssetHit).asset.id == "f2" } == true
        }
        assertNull(afterSwitch.next)
        assertTrue("POST accounts/acc2/search" in frameio.calls)
    }

    @Test fun `LoadMore advances pageSeq even when the next page only has duplicates`() {
        frameio.on(
            "POST accounts/acc1/search",
            """{"data":[${hit("f1", "clip.mov")}],"links":{"next":"/v4/accounts/acc1/search?after=p2"}}""",
        )
        vm.onEvent(SearchEvent.SetAccount("acc1"))
        vm.onEvent(SearchEvent.SetQuery("clip"))
        vm.onEvent(SearchEvent.Submit)
        val p1 = awaitValue(vm.ui) { it.results?.size == 1 && it.next == "p2" }

        // Next page returns the same item (duplicate) and another cursor.
        frameio.on(
            "POST accounts/acc1/search",
            """{"data":[${hit("f1", "clip.mov")}],"links":{"next":"/v4/accounts/acc1/search?after=p3"}}""",
        )
        vm.onEvent(SearchEvent.LoadMore)
        val p2 = awaitValue(vm.ui) { it.next == "p3" }

        assertEquals(1, p2.results?.size)
        assertTrue(p2.pageSeq > p1.pageSeq)
    }

    @Test fun `combinable MediaKind and Project filters narrow SearchUi results`() {
        frameio.on(
            "POST accounts/acc1/search",
            """{"data":[
                {"type":"file_result","result":{"id":"f1","type":"file","name":"clip.mov","media_type":"video/quicktime","project_id":"p1"}},
                {"type":"file_result","result":{"id":"f2","type":"file","name":"still.jpg","media_type":"image/jpeg","project_id":"p1"}},
                {"type":"file_result","result":{"id":"f3","type":"file","name":"cut.mp4","media_type":"video/mp4","project_id":"p2"}}
            ],"links":{"next":null}}""",
        )
        vm.onEvent(SearchEvent.SetAccount("acc1"))
        vm.onEvent(SearchEvent.SetQuery("cut"))
        vm.onEvent(SearchEvent.Submit)
        awaitValue(vm.ui) { it.results?.size == 3 }

        vm.onEvent(SearchEvent.SetMediaKind(dev.finalish.core.model.MediaKind.Video))
        assertEquals(listOf("f1", "f3"), vm.ui.value.filteredResults?.map { (it as dev.finalish.core.data.SearchResult.AssetHit).asset.id })

        vm.onEvent(SearchEvent.SetProject("p2"))
        assertEquals(listOf("f3"), vm.ui.value.filteredResults?.map { (it as dev.finalish.core.data.SearchResult.AssetHit).asset.id })

        // Tapping same project clears it.
        vm.onEvent(SearchEvent.SetProject("p2"))
        assertEquals(listOf("f1", "f3"), vm.ui.value.filteredResults?.map { (it as dev.finalish.core.data.SearchResult.AssetHit).asset.id })
    }

    @Test fun `changing query clears stale pagination cursor immediately before debounce fires`() {
        frameio.on(
            "POST accounts/acc1/search",
            """{"data":[${hit("f1", "clip.mov")}],"links":{"next":"/v4/accounts/acc1/search?after=old_cur"}}""",
        )
        vm.onEvent(SearchEvent.SetAccount("acc1"))
        vm.onEvent(SearchEvent.SetQuery("clip"))
        vm.onEvent(SearchEvent.Submit)
        awaitValue(vm.ui) { it.next == "old_cur" }

        // Typing a new query must immediately invalidate `next` before the 350ms debounce elapses.
        vm.onEvent(SearchEvent.SetQuery("drone"))
        assertNull(vm.ui.value.next)
        val callsBefore = frameio.calls.size
        vm.onEvent(SearchEvent.LoadMore)
        assertEquals(callsBefore, frameio.calls.size)
    }

    @Test fun `AutoLoadMore caps consecutive pages when client-side filters are active and manual LoadMore resumes`() {
        var pageNum = 0
        frameio.duringCall = { route ->
            if (route == "POST accounts/acc1/search") {
                val n = ++pageNum
                frameio.on(
                    "POST accounts/acc1/search",
                    """{"data":[{"type":"file_result","result":{"id":"f$n","type":"file","name":"still$n.jpg","media_type":"image/jpeg","project_id":"p1"}}],"links":{"next":"/v4/accounts/acc1/search?after=c$n"}}""",
                )
            }
        }
        vm.onEvent(SearchEvent.SetAccount("acc1"))
        vm.onEvent(SearchEvent.SetQuery("still"))
        vm.onEvent(SearchEvent.Submit)
        awaitValue(vm.ui) { it.results?.size == 1 && it.next == "c1" }

        // Active client-side filter yields 0 matching hits on every page.
        vm.onEvent(SearchEvent.SetMediaKind(dev.finalish.core.model.MediaKind.Video))
        repeat(3) { step ->
            vm.onEvent(SearchEvent.AutoLoadMore)
            awaitValue(vm.ui) { it.autoLoadPages == step + 1 && !it.loadingMore }
        }
        assertTrue(vm.ui.value.autoLoadCapped)
        val callsAtCap = frameio.calls.size

        // A 4th automatic trigger is ignored.
        vm.onEvent(SearchEvent.AutoLoadMore)
        assertEquals(callsAtCap, frameio.calls.size)

        // Manual LoadMore explicitly continues and resets the auto-load counter.
        vm.onEvent(SearchEvent.LoadMore)
        awaitValue(vm.ui) { it.results?.size == 5 && !it.loadingMore }
        assertEquals(0, vm.ui.value.autoLoadPages)
    }
}
