package io.timelimit.ui.child

import io.timelimit.api.App
import io.timelimit.api.AppAccess
import io.timelimit.api.CategoryToday
import io.timelimit.api.Today

/** [category] null — the apps no category holds yet. */
data class AskSection(val category: CategoryToday?, val apps: List<AppAccess>)

/**
 * The «Попросить» tab: every app the tablet can launch under its category, new apps first. An app a
 * parent hid is not launchable, so it is in neither the list nor the search.
 */
// @tag:child-request
fun askSections(today: Today, home: List<AppAccess>, query: String): List<AskSection> {
    val access = home.associateBy { it.app.packageName }
    val categorized = today.categories.flatMap { it.apps }.map { it.packageName }.toSet()
    val words = query.trim()
    fun found(app: App) = app.title.contains(words, ignoreCase = true)
    fun List<AppAccess>.shown() = filter { found(it.app) }.sortedBy { it.app.title.lowercase() }

    val uncategorized = AskSection(null, home.filter { it is AppAccess.Closed && it.app.packageName !in categorized }.shown())
    val sections = today.categories.map { category ->
        AskSection(category, category.apps.mapNotNull { access[it.packageName] }.shown())
    }

    return (listOf(uncategorized) + sections).filter { it.apps.isNotEmpty() }
}
