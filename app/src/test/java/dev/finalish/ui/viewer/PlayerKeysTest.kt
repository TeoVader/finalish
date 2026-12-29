package dev.finalish.ui.viewer

import androidx.compose.ui.input.key.Key
import dev.finalish.core.model.Comment
import dev.finalish.ui.navigation.FolderCrumb
import dev.finalish.ui.navigation.decodeFolderTrail
import dev.finalish.ui.navigation.encodeFolderTrail
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlayerKeysTest {
    @Test
    fun mapsTheWebPlayerKeys() {
        assertEquals(PlayerKey.TogglePlay, playerKeyFor(Key.Spacebar, shift = false))
        assertEquals(PlayerKey.Back, playerKeyFor(Key.J, shift = false))
        assertEquals(PlayerKey.Pause, playerKeyFor(Key.K, shift = false))
        assertEquals(PlayerKey.Forward, playerKeyFor(Key.L, shift = false))
        assertEquals(PlayerKey.StepBack, playerKeyFor(Key.DirectionLeft, shift = false))
        assertEquals(PlayerKey.StepForward, playerKeyFor(Key.DirectionRight, shift = false))
        assertEquals(PlayerKey.JumpBack, playerKeyFor(Key.DirectionLeft, shift = true))
        assertEquals(PlayerKey.JumpForward, playerKeyFor(Key.DirectionRight, shift = true))
        assertEquals(PlayerKey.PrevComment, playerKeyFor(Key.LeftBracket, shift = false))
        assertEquals(PlayerKey.NextComment, playerKeyFor(Key.RightBracket, shift = false))
        assertEquals(PlayerKey.Fullscreen, playerKeyFor(Key.F, shift = false))
        assertEquals(PlayerKey.ExitFullscreen, playerKeyFor(Key.Escape, shift = false))
    }

    @Test
    fun otherKeysStayWithTheApp() {
        assertNull(playerKeyFor(Key.A, shift = false))
        assertNull(playerKeyFor(Key.Enter, shift = false))
    }

    @Test
    fun lStartsAtThePickedSpeedThenDoublesUpToFour() {
        val s = Shuttle()
        assertEquals(1.5f, s.forward(playing = false, speed = 1.5f))
        assertEquals(2f, s.forward(playing = true, speed = 1f))
        assertEquals(4f, s.forward(playing = true, speed = 2f))
        assertEquals(4f, s.forward(playing = true, speed = 4f))
    }

    @Test
    fun stopGoesBackToTheSpeedBeforeTheShuttle() {
        val s = Shuttle()
        s.forward(playing = true, speed = 1.25f)
        s.forward(playing = true, speed = 2.5f)
        assertEquals(1.25f, s.stop())
        assertNull(s.stop())
    }

    @Test
    fun lAfterAPauseMidShuttlePlaysAtThePickedSpeed() {
        val s = Shuttle()
        s.forward(playing = true, speed = 1f)
        assertEquals(1f, s.forward(playing = false, speed = 4f))
        assertNull(s.stop())
    }

    @Test
    fun adjacentTimedCommentNavigatesChronologically() {
        val c1 = Comment(id = "c1", text = "First", timestamp = JsonPrimitive(24))
        val c2 = Comment(id = "c2", text = "Second", timestamp = JsonPrimitive(72))
        val c3 = Comment(id = "c3", text = "Third", timestamp = JsonPrimitive(120))
        val untimed = Comment(id = "c0", text = "General")
        val msOf: (Comment) -> Long? = { c -> (c.timestamp as? JsonPrimitive)?.content?.toLongOrNull()?.let { it * 1000L / 24L } }
        val list = listOf(c3, untimed, c1, c2)

        assertEquals(c1, adjacentTimedComment(list, selectedId = null, positionMs = 0L, commentMs = msOf, delta = 1))
        assertEquals(c2, adjacentTimedComment(list, selectedId = "c1", positionMs = 1000L, commentMs = msOf, delta = 1))
        assertEquals(c3, adjacentTimedComment(list, selectedId = "c2", positionMs = 3000L, commentMs = msOf, delta = 1))
        assertEquals(c3, adjacentTimedComment(list, selectedId = "c3", positionMs = 5000L, commentMs = msOf, delta = 1))
        assertEquals(c2, adjacentTimedComment(list, selectedId = "c3", positionMs = 5000L, commentMs = msOf, delta = -1))
        assertEquals(c1, adjacentTimedComment(list, selectedId = null, positionMs = 2000L, commentMs = msOf, delta = -1))
    }

    @Test
    fun folderTrailRoundTrips() {
        val trail = listOf(FolderCrumb("root", "Project"), FolderCrumb("f1", "Shoot / Day 1"), FolderCrumb("f2", "Cam A"))
        assertEquals(trail, decodeFolderTrail(encodeFolderTrail(trail)))
        assertEquals(emptyList<FolderCrumb>(), decodeFolderTrail(""))
    }

    @Test
    fun sanitizeFractionHandlesNaNAndInfinities() {
        assertEquals(0f, sanitizeFraction(Float.NaN), 0f)
        assertEquals(0.5f, sanitizeFraction(Float.NaN, fallback = 0.5f), 0f)
        assertEquals(0f, sanitizeFraction(Float.POSITIVE_INFINITY), 0f)
        assertEquals(0.5f, sanitizeFraction(Float.NEGATIVE_INFINITY, fallback = 0.5f), 0f)
        assertEquals(0f, sanitizeFraction(-0.25f), 0f)
        assertEquals(1f, sanitizeFraction(1.5f), 0f)
        assertEquals(0.42f, sanitizeFraction(0.42f), 0.0001f)
    }

    @Test
    fun effectiveFolderTrailNeverCreatesDeadSelfAncestor() {
        assertEquals(
            emptyList<FolderCrumb>(),
            dev.finalish.ui.browser.effectiveFolderTrail(
                breadcrumbs = emptyList(),
                isProjectRoot = false,
                projectName = "Saltmarsh",
                rootFolderId = "f1",
                folderId = "f1",
                title = "Dailies",
            ),
        )
        assertEquals(
            listOf(FolderCrumb("root", "Saltmarsh"), FolderCrumb("f1", "Dailies")),
            dev.finalish.ui.browser.effectiveFolderTrail(
                breadcrumbs = emptyList(),
                isProjectRoot = false,
                projectName = "Saltmarsh",
                rootFolderId = "root",
                folderId = "f1",
                title = "Dailies",
            ),
        )
        assertEquals(
            emptyList<FolderCrumb>(),
            dev.finalish.ui.browser.effectiveFolderTrail(
                breadcrumbs = listOf(FolderCrumb("f1", "Saltmarsh"), FolderCrumb("f1", "Dailies")),
                isProjectRoot = false,
                projectName = "Saltmarsh",
                rootFolderId = "f1",
                folderId = "f1",
                title = "Dailies",
            ),
        )
    }
}
