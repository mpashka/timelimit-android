package io.timelimit.android.logic

import io.timelimit.android.data.customtypes.ImmutableBitmask
import io.timelimit.android.data.model.Category
import io.timelimit.android.data.model.CategoryApp
import io.timelimit.android.data.model.User
import io.timelimit.android.data.model.UserType
import io.timelimit.android.data.model.derived.CategoryRelatedData
import io.timelimit.android.data.model.derived.UserRelatedData
import io.timelimit.android.logic.AppActivityReportLogic.Companion.newAppsToReport
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.BitSet

// @tag:new-app
class NewAppsToReportTest {
    private val user = User(
        id = "child1", name = "Миша", password = "", secondPasswordSalt = "", type = UserType.Child,
        timeZone = "Europe/Berlin", disableLimitsUntil = 0, mail = "", currentDevice = "",
        categoryForNotAssignedApps = "unknwn", relaxPrimaryDevice = false, mailNotificationFlags = 0, flags = 0
    )

    private fun category(id: String) = CategoryRelatedData(
        Category(
            id = id, childId = user.id, title = id, blockedMinutesInWeek = ImmutableBitmask(BitSet()),
            extraTimeInMillis = 0, extraTimeDay = -1, temporarilyBlocked = false, temporarilyBlockedEndTime = 0,
            baseVersion = "", assignedAppsVersion = "", timeLimitRulesVersion = "", usedTimesVersion = "", tasksVersion = "",
            parentCategoryId = "", blockAllNotifications = false, timeWarnings = 0, minBatteryLevelWhileCharging = 0,
            minBatteryLevelMobile = 0, sort = 0, disableLimitsUntil = 0, flags = 0, blockNotificationDelay = 0
        ),
        emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList()
    )

    private fun data(vararg apps: Pair<String, String>) = UserRelatedData(
        user, listOf(category("games1"), category("systm1"), category("unknwn")),
        apps.map { (specifier, categoryId) -> CategoryApp(categoryId = categoryId, appSpecifierString = specifier) }
    )

    private val installed = listOf("com.game", "com.other.tablet", "com.service", "com.miui.notes", "com.gone")
    private val systemImage = setOf("com.miui.notes")

    @Test
    fun unsortedPackagesAreReportedDespiteTheCategoryForNotAssignedApps() {
        val user = data(
            "com.game" to "games1",
            "com.other.tablet@tablet2" to "games1",
            "com.gone" to "gone01"
        )

        assertEquals(
            setOf("com.other.tablet", "com.service", "com.miui.notes", "com.gone"),
            newAppsToReport(installed, user, "tablet1", systemImage::contains)
        )
    }

    @Test
    fun systemImagePackagesAreSortedThroughTheDummyApp() {
        val user = data("com.game@tablet1" to "games1", DummyApps.NOT_ASSIGNED_SYSTEM_IMAGE_APP to "systm1")

        assertEquals(
            setOf("com.other.tablet", "com.service", "com.gone"),
            newAppsToReport(installed, user, "tablet1", systemImage::contains)
        )
    }
}
