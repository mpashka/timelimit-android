package io.timelimit.ui.child

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.BottomNavigation
import androidx.compose.material.BottomNavigationItem
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.LinearProgressIndicator
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.PanTool
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.timelimit.api.App
import io.timelimit.api.AppAccess
import io.timelimit.api.CategoryClosed
import io.timelimit.api.CategoryToday
import io.timelimit.api.ChildApi
import io.timelimit.api.Request
import io.timelimit.api.Today
import io.timelimit.api.WeekLimit
import io.timelimit.ui.R
import kotlinx.coroutines.launch

private enum class ChildTab(val title: Int, val icon: ImageVector) {
    Today(R.string.child_tab_today, Icons.Outlined.Schedule),
    Ask(R.string.child_tab_ask, Icons.Outlined.PanTool),
    Stats(R.string.child_tab_stats, Icons.Outlined.BarChart),
}

/** В1 of docs/specification/mockups/child.html: what can be used now, opened from the widget and from the launcher. */
// @tag:new-ui
@Composable
fun WhatCanScreen(
    api: ChildApi,
    openParent: () -> Unit,
    launch: (App) -> Unit,
    onParentNearby: (String) -> Unit,
    onUseThisDevice: (String) -> Unit,
) {
    val today by api.today.collectAsState(initial = null)
    var tab by rememberSaveable { mutableStateOf(ChildTab.Today) }

    ChildTheme {
        val colors = LocalChildColors.current

        Column(Modifier.fillMaxSize().background(colors.ground).safeDrawingPadding()) {
            Box(Modifier.weight(1f)) {
                today?.let {
                    when (tab) {
                        ChildTab.Today -> TodayTab(it, openParent)
                        ChildTab.Ask -> AskTab(it, api, launch, onParentNearby, onUseThisDevice)
                        ChildTab.Stats -> StatsTab(it)
                    }
                }
            }
            BottomNavigation(backgroundColor = colors.surface) {
                ChildTab.entries.forEach {
                    BottomNavigationItem(
                        selected = tab == it, onClick = { tab = it },
                        icon = { Icon(it.icon, contentDescription = null) },
                        label = { Text(stringResource(it.title), fontSize = 14.sp) },
                        selectedContentColor = colors.action, unselectedContentColor = colors.secondary
                    )
                }
            }
        }
    }
}

@Composable
private fun TabTitle(tab: ChildTab) =
    Text(stringResource(tab.title), color = LocalChildColors.current.text, fontSize = 30.sp, fontWeight = FontWeight.Bold)

@Composable
private fun ScrolledTab(tab: ChildTab, content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp)
) {
    TabTitle(tab)
    content()
}

@Composable
private fun TodayTab(today: Today, openParent: () -> Unit) = ScrolledTab(ChildTab.Today) {
    val colors = LocalChildColors.current

    today.nextMode?.let { mode ->
        Text(
            if (mode.kind != null) stringResource(R.string.child_mode_next_named, formatClock(mode.from), modeName(mode.kind!!), formatClock(mode.until))
            else stringResource(R.string.child_mode_next, formatClock(mode.from), formatClock(mode.until)),
            color = colors.secondary, fontSize = 16.sp
        )
    }

    if (today.categories.isEmpty()) Text(stringResource(R.string.child_no_categories), color = colors.secondary, fontSize = 18.sp)

    today.categories.forEach { CategoryCard(it) }

    today.waiting.forEach { waiting ->
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            AppIcon(waiting.app.packageName, waiting.app.title, 32.dp)
            Text(
                stringResource(R.string.child_waiting_request, waiting.app.title, formatClock(waiting.sentAt)),
                color = colors.text, fontSize = 16.sp
            )
        }
    }

    TextButton(onClick = openParent, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.child_for_parent), color = colors.secondary, fontSize = 16.sp)
    }
}

@Composable
private fun CategoryToday.accent(): Color {
    val colors = LocalChildColors.current
    val left = remaining

    return when {
        closedNow -> colors.closed
        left != null && left <= 10 * 60_000 -> colors.endingSoon
        else -> colors.allowed
    }
}

@Composable
private fun CategoryToday.state(): String {
    val left = remaining

    return when {
        closedNow -> stringResource(R.string.child_closed_now)
        left == null -> stringResource(R.string.child_no_limit)
        else -> formatDuration(left)
    }
}

private val cardShape = RoundedCornerShape(16.dp)

@Composable
private fun CategoryCard(category: CategoryToday) {
    val colors = LocalChildColors.current

    Row(
        Modifier.fillMaxWidth().clip(cardShape).background(colors.surface).padding(20.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(category.title, color = colors.text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            category.week?.let { WeekLine(it, 16.sp) }
            category.limitedBy?.takeUnless { category.closedNow }?.let {
                Text(stringResource(R.string.limited_by_parent_category, it), color = colors.secondary, fontSize = 16.sp)
            }
        }
        Text(category.state(), color = category.accent(), fontSize = 30.sp, fontWeight = FontWeight.Bold)
    }
}

// @tag:child-request
@Composable
private fun AskTab(
    today: Today,
    api: ChildApi,
    launch: (App) -> Unit,
    onParentNearby: (String) -> Unit,
    onUseThisDevice: (String) -> Unit,
) {
    val colors = LocalChildColors.current
    val home by api.home.collectAsState(initial = null)
    var query by rememberSaveable { mutableStateOf("") }
    // the key of the open row: one is open at a time
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    val apps = home ?: return
    val sections = remember(today, apps, query) { askSections(today, apps, query) }

    BackHandler(enabled = open != null) { open = null }

    Column(
        Modifier.fillMaxSize().padding(start = 24.dp, end = 24.dp, top = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        TabTitle(ChildTab.Ask)
        OutlinedTextField(
            value = query, onValueChange = { query = it }, singleLine = true,
            placeholder = { Text(stringResource(R.string.child_search)) },
            leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
            trailingIcon = if (query.isEmpty()) null else ({
                IconButton(onClick = { query = "" }) { Icon(Icons.Outlined.Close, stringResource(R.string.child_search_clear)) }
            }),
            modifier = Modifier.fillMaxWidth()
        )
        if (sections.isEmpty()) Text(stringResource(R.string.child_search_nothing), color = colors.secondary, fontSize = 18.sp)

        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            sections.forEach { section ->
                // titles may repeat, the place in the family's list does not
                val sectionKey = today.categories.indexOf(section.category).toString()

                item(sectionKey) {
                    Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                section.category?.title ?: stringResource(R.string.child_new_apps),
                                color = colors.text, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f)
                            )
                            section.category?.let { Text(it.state(), color = it.accent(), fontSize = 18.sp, fontWeight = FontWeight.SemiBold) }
                        }
                        section.category?.let { category ->
                            category.closed?.takeIf { it.reason.canAsk }?.let {
                                AskCategory(category, it, api, open == sectionKey) { open = if (open == sectionKey) null else sectionKey }
                            }
                        }
                    }
                }
                items(section.apps, key = { "$sectionKey/${it.app.packageName}" }) { access ->
                    val key = "$sectionKey/${access.app.packageName}"

                    AppRow(
                        access = access,
                        categoryClosed = section.category?.closedNow == true,
                        open = open == key,
                        onClick = {
                            if (access is AppAccess.Open) launch(access.app)
                            else open = if (open == key) null else key
                        }
                    ) { closed ->
                        AppDetails(closed, api, { onParentNearby(closed.app.packageName) }, { onUseThisDevice(closed.app.packageName) })
                    }
                }
            }
        }
    }
}

/** В3·б of docs/specification/mockups/child.html: one request for every app of the closed category. */
// @tag:child-request
@Composable
private fun AskCategory(category: CategoryToday, closed: CategoryClosed, api: ChildApi, open: Boolean, onClick: () -> Unit) {
    val colors = LocalChildColors.current
    val scope = rememberCoroutineScope()
    val waiting = closed.request is Request.Sent || closed.request is Request.Sending

    TextButton(onClick = onClick, modifier = Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(0.dp)) {
        Text(
            stringResource(if (waiting) R.string.child_ask_is_waiting else R.string.child_ask_category),
            color = if (waiting) colors.secondary else colors.action, fontSize = 16.sp, fontWeight = FontWeight.SemiBold
        )
    }
    if (open) Column(
        Modifier.fillMaxWidth().clip(cardShape).background(colors.surface).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(reasonText(closed.reason, category.title, category.title, closed.opensAt), color = colors.text, fontSize = 18.sp)
        Text(stringResource(R.string.child_ask_category_hint, category.title), color = colors.secondary, fontSize = 16.sp)
        RequestPane(closed.request, rememberNow(), stringResource(R.string.child_ask_category_named, category.title)) { word -> scope.launch { api.askCategory(category.id, word) } }
    }
}

@Composable
private fun AppRow(access: AppAccess, categoryClosed: Boolean, open: Boolean, onClick: () -> Unit, details: @Composable (AppAccess.Closed) -> Unit) {
    val colors = LocalChildColors.current
    val closed = access as? AppAccess.Closed
    val waiting = closed?.request is Request.Sent || closed?.request is Request.Sending

    Column(Modifier.fillMaxWidth().clip(cardShape).background(colors.surface)) {
        Row(
            Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            AppIcon(access.app.packageName, access.app.title)
            Column(Modifier.weight(1f)) {
                Text(access.app.title, color = colors.text, fontSize = 18.sp)
                // the category's own reason is in its header; here is what holds only this app
                if (closed != null && !categoryClosed && !open) Text(closed.reasonText(), color = colors.secondary, fontSize = 14.sp)
            }
            // the open row has its own button
            if (!open || closed == null) Text(
                stringResource(
                    when {
                        waiting -> R.string.child_ask_is_waiting
                        closed == null -> R.string.child_open_app
                        closed.reason.canAsk -> R.string.child_ask
                        else -> R.string.child_closed_now
                    }
                ),
                color = if (waiting || closed?.reason?.canAsk == false) colors.secondary else colors.action,
                fontSize = 16.sp, fontWeight = FontWeight.SemiBold
            )
        }
        if (open && closed != null) details(closed)
    }
}

@Composable
private fun AppAccess.Closed.reasonText() =
    reasonText(reason, categoryTitle ?: stringResource(R.string.child_category_fallback), app.title, opensAt)

/** The open row: why the app is closed, until when, and what to do — in place, so "back" keeps the list. */
@Composable
private fun AppDetails(access: AppAccess.Closed, api: ChildApi, onUpstreamParent: () -> Unit, onUseThisDevice: () -> Unit) {
    val colors = LocalChildColors.current
    val scope = rememberCoroutineScope()
    val now = rememberNow()
    var parentNearby by remember { mutableStateOf(false) }
    val grant = access.grant
    val packageName = access.app.packageName

    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (parentNearby && grant != null) {
            BackHandler { parentNearby = false }
            ParentNearby(
                app = access.app,
                choice = grant,
                checkCode = api::checkParentCode,
                grant = { code, grantScope, until -> api.grant(packageName, code, grantScope, until) },
                onBack = { parentNearby = false },
                onUpstreamScreen = onUpstreamParent,
            )
        } else {
            Text(access.reasonText(), color = colors.text, fontSize = 18.sp)
            access.opensAt?.let {
                Text(stringResource(R.string.child_opens_line, formatDay(it, now), formatClock(it)), color = colors.closed, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            }
            ClosedAppActions(
                access, now,
                onAsk = { word -> scope.launch { api.ask(packageName, word) } },
                onParentNearby = { if (grant != null) parentNearby = true else onUpstreamParent() },
                onUseThisDevice = onUseThisDevice,
            )
        }
    }
}

// ponytail: categories of today only; the time by app waits for the screen-off fix (docs/implementation/android-app.md)
@Composable
private fun StatsTab(today: Today) = ScrolledTab(ChildTab.Stats) {
    val colors = LocalChildColors.current

    @Composable
    fun usage(title: String, used: Long, limit: Long?) {
        Row(Modifier.fillMaxWidth()) {
            Text(title, color = colors.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Text(
                if (limit == null) formatDuration(used) else stringResource(R.string.child_used_of, formatDuration(used), formatDuration(limit)),
                color = colors.text, fontSize = 18.sp
            )
        }
    }

    @Composable
    fun bar(used: Long, limit: Long) = LinearProgressIndicator(
        progress = (used.toFloat() / limit).coerceIn(0f, 1f),
        color = if (used >= limit) colors.closed else colors.action, backgroundColor = colors.ground,
        modifier = Modifier.fillMaxWidth()
    )

    today.categories.forEach { category ->
        Column(
            Modifier.fillMaxWidth().clip(cardShape).background(colors.surface).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            usage(category.title, category.usedToday, category.dayLimit)
            category.dayLimit?.let { bar(category.usedToday, it) }
            category.week?.let {
                WeekLine(it, 16.sp)
                bar(it.used, it.limit)
            }
        }
    }
    Column(Modifier.padding(horizontal = 20.dp)) { usage(stringResource(R.string.child_used_total), today.usedToday, null) }
}

/** Shown whenever the category has a weekly limit: the day line alone reads as "time over at 6 of 60". */
// @tag:category-limits
@Composable
fun WeekLine(week: WeekLimit, fontSize: TextUnit) {
    val colors = LocalChildColors.current

    Text(
        stringResource(R.string.week_used_of, formatDuration(week.used), formatDuration(week.limit)),
        color = if (week.used >= week.limit) colors.closed else colors.secondary, fontSize = fontSize
    )
}

@Preview(widthDp = 800, heightDp = 1100)
@Composable
private fun TodayPreview() = ChildTheme { TodayTab(FakeChildApi.exampleToday) {} }

@Preview(widthDp = 800, heightDp = 1100)
@Composable
private fun AskPreview() = ChildTheme { AskTab(FakeChildApi.exampleToday, FakeChildApi(), {}, {}, {}) }

@Preview(widthDp = 800, heightDp = 1100)
@Composable
private fun StatsPreview() = ChildTheme { StatsTab(FakeChildApi.exampleToday) }
