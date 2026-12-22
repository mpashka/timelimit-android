package io.timelimit.ui.child

import io.timelimit.api.App
import io.timelimit.api.AppAccess
import io.timelimit.api.CloseReason
import io.timelimit.api.Request
import org.junit.Assert.assertEquals
import org.junit.Test

// @tag:child-request
class AskListTest {
    private val today = FakeChildApi.exampleToday
    private val newApp = AppAccess.Closed(App("new.game", "Новая игра"), null, CloseReason.NewApp, null, null, Request.None, null, null)
    private val home = FakeChildApi.exampleHome + newApp

    private fun titles(query: String) = askSections(today, home, query)
        .map { section -> section.category?.title to section.apps.map { it.app.title } }

    @Test
    fun `new apps come first, then every category with its apps by name`() {
        assertEquals(
            listOf(
                null to listOf("Новая игра"),
                "Игры" to listOf("Brawl Stars", "Minecraft"),
                "Видео" to listOf("YouTube"),
                "Учёба" to listOf("Duolingo", "Учи.ру"),
                "Всегда можно" to listOf("Chrome", "Камера"),
            ),
            titles("")
        )
    }

    @Test
    fun `an app the tablet cannot launch is not found`() = assertEquals(emptyList<Any>(), titles("roblox"))

    @Test
    fun `search ignores case and looks into every category`() =
        assertEquals(listOf(null to listOf("Новая игра"), "Всегда можно" to listOf("Камера")), titles(" РА").filter { it.first == null || it.first == "Всегда можно" })
}
