package dev.finalish.baselineprofile

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Records startup and steady-state baseline profiles using locale-independent Compose test tags
 * exposed via `testTagsAsResourceId = true`:
 *  - [startupProfile]: cold launch up to the first populated Home / Projects frame.
 *  - [baselineProfile]: Home, Folder, Viewer, Shares, Search, and Transfers journeys.
 *
 * Run on a connected device signed in to Frame.io:
 *   ANDROID_SERIAL=emulator-5554 ./gradlew :app:generateReleaseBaselineProfile
 * Signed out, [startupProfile] still records the startup path.
 */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {

    @get:Rule
    val rule = BaselineProfileRule()

    @Test
    fun startupProfile() = rule.collect(
        packageName = PACKAGE,
        includeInStartupProfile = true,
    ) {
        pressHome()
        startActivityAndWait()
        // Wait for the first Projects grid or project card to appear.
        device.wait(Until.hasObject(By.res("project_card")), 10_000)
        device.waitForIdle()
    }

    @Test
    fun baselineProfile() = rule.collect(
        packageName = PACKAGE,
        includeInStartupProfile = false,
    ) {
        pressHome()
        startActivityAndWait()

        // Home / Projects: scroll and open the first project card.
        if (!device.wait(Until.hasObject(By.res("project_card")), 15_000)) return@collect
        device.findObject(By.res("projects_grid"))?.let { grid ->
            grid.setGestureMargin(device.displayWidth / 5)
            grid.fling(Direction.DOWN)
            device.waitForIdle()
            grid.fling(Direction.UP)
            device.waitForIdle()
        }

        // Folder: open project, exercise Shares and grid scroll, then open an asset in Viewer.
        device.findObject(By.res("project_card"))?.click()
        device.wait(Until.hasObject(By.res("folder_grid")), 10_000)
        device.waitForIdle()

        // Shares: open from project root strip if visible, then return to folder.
        device.findObject(By.res("shares_see_all"))?.let { seeAll ->
            seeAll.click()
            device.wait(Until.hasObject(By.res("shares_list")), 8_000)
            device.waitForIdle()
            device.pressBack()
            device.waitForIdle()
        }

        // Scroll folder grid both ways.
        device.findObject(By.res("folder_grid"))?.let { grid ->
            grid.setGestureMargin(device.displayWidth / 5)
            grid.fling(Direction.DOWN)
            device.waitForIdle()
            grid.fling(Direction.UP)
            device.waitForIdle()
        }

        // Viewer: open first asset card, switch info tab, return to Home.
        if (device.wait(Until.hasObject(By.res("asset_card")), 8_000)) {
            device.findObject(By.res("asset_card"))?.click()
            device.wait(Until.hasObject(By.res("viewer_panel")), 8_000)
            device.waitForIdle()
            device.findObject(By.res("viewer_tab_info"))?.click()
            device.waitForIdle()
            device.pressBack()
            device.waitForIdle()
        }

        // Return to Home.
        device.pressBack()
        device.wait(Until.hasObject(By.res("home_tab_search")), 8_000)

        // Search tab.
        device.findObject(By.res("home_tab_search"))?.click()
        device.wait(Until.hasObject(By.res("search_input")), 5_000)
        device.waitForIdle()

        // Transfers tab.
        device.findObject(By.res("home_tab_transfers"))?.click()
        device.wait(Until.hasObject(By.res("transfers_list")), 5_000)
        device.waitForIdle()

        // Back to Projects tab.
        device.findObject(By.res("home_tab_projects"))?.click()
        device.waitForIdle()
    }

    private companion object {
        const val PACKAGE = "dev.finalish"
    }
}
