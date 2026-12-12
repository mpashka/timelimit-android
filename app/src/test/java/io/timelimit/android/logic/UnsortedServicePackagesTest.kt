package io.timelimit.android.logic

import io.timelimit.android.data.customtypes.ImmutableBitmask
import io.timelimit.android.data.model.Category
import io.timelimit.android.data.model.CategoryApp
import io.timelimit.android.data.model.User
import io.timelimit.android.data.model.UserType
import io.timelimit.android.data.model.derived.CategoryRelatedData
import io.timelimit.android.data.model.derived.UserRelatedData
import io.timelimit.android.logic.SuspendAppsLogic.Companion.unsortedServicePackages
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.BitSet

// @tag:new-app @tag:app-hidden
class UnsortedServicePackagesTest {
    private fun user(categoryForNotAssignedApps: String) = User(
        id = "child1", name = "Миша", password = "", secondPasswordSalt = "", type = UserType.Child,
        timeZone = "Europe/Berlin", disableLimitsUntil = 0, mail = "", currentDevice = "",
        categoryForNotAssignedApps = categoryForNotAssignedApps, relaxPrimaryDevice = false, mailNotificationFlags = 0, flags = 0
    )

    private fun category(id: String) = CategoryRelatedData(
        Category(
            id = id, childId = "child1", title = id, blockedMinutesInWeek = ImmutableBitmask(BitSet()),
            extraTimeInMillis = 0, extraTimeDay = -1, temporarilyBlocked = false, temporarilyBlockedEndTime = 0,
            baseVersion = "", assignedAppsVersion = "", timeLimitRulesVersion = "", usedTimesVersion = "", tasksVersion = "",
            parentCategoryId = "", blockAllNotifications = false, timeWarnings = 0, minBatteryLevelWhileCharging = 0,
            minBatteryLevelMobile = 0, sort = 0, disableLimitsUntil = 0, flags = 0, blockNotificationDelay = 0
        ),
        emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList()
    )

    private fun data(categoryForNotAssignedApps: String, vararg apps: Pair<String, String>) = UserRelatedData(
        user(categoryForNotAssignedApps), listOf(category("games1"), category("unknwn")),
        apps.map { (specifier, categoryId) -> CategoryApp(categoryId = categoryId, appSpecifierString = specifier) }
    )

    private val installed = listOf("com.game", "com.new.game", "com.service", "com.sorted.service", "com.other.tablet", "com.miui.daemon")
    private val launchable = setOf("com.game", "com.new.game")
    private val systemImage = setOf("com.miui.daemon")

    @Test
    fun unsortedPackagesWithoutAnIconOutsideTheSystemImageAreHidden() {
        val user = data("", "com.game" to "games1", "com.sorted.service" to "games1", "com.other.tablet@tablet2" to "games1")

        assertEquals(
            setOf("com.service", "com.other.tablet"),
            unsortedServicePackages(installed, launchable, user, "tablet1", systemImage::contains)
        )
    }

    @Test
    fun aTimeLimitedCategoryForNotAssignedAppsDoesNotKeepThemOpen() {
        val user = data("unknwn", "com.game" to "games1")

        assertEquals(
            setOf("com.service", "com.sorted.service", "com.other.tablet"),
            unsortedServicePackages(installed, launchable, user, "tablet1", systemImage::contains)
        )
    }
}
