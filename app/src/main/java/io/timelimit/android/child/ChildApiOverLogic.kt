package io.timelimit.android.child

import android.content.Context
import android.content.Intent
import androidx.lifecycle.asFlow
import io.timelimit.android.data.IdGenerator
import io.timelimit.android.data.extensions.sortedCategories
import io.timelimit.android.data.model.AppAllowance
import io.timelimit.android.data.model.ChildRequest
import io.timelimit.android.data.model.ChildRequestAnswer
import io.timelimit.android.data.model.User
import io.timelimit.android.data.model.UserType
import io.timelimit.android.data.model.derived.CategoryRelatedData
import io.timelimit.android.data.model.derived.DeviceAndUserRelatedData
import io.timelimit.android.data.model.derived.UserRelatedData
import io.timelimit.android.date.DateInTimezone
import io.timelimit.android.date.getMinuteOfWeek
import io.timelimit.android.logic.AppLogic
import io.timelimit.android.logic.AppRuleCheck
import io.timelimit.android.logic.BlockingReason
import io.timelimit.android.logic.CurrentDeviceLogic
import io.timelimit.android.logic.DefaultAppLogic
import io.timelimit.android.logic.RealTime
import io.timelimit.android.logic.blockingreason.AppBaseHandling
import io.timelimit.android.logic.blockingreason.CategoryHandlingCache
import io.timelimit.android.logic.blockingreason.CategoryItselfHandling
import io.timelimit.android.sync.actions.CreateChildRequestAction
import io.timelimit.android.sync.actions.GrantByParentCodeAction
import io.timelimit.android.sync.actions.apply.ApplyActionUtil
import io.timelimit.api.App
import io.timelimit.api.AppAccess
import io.timelimit.api.CategoryClosed
import io.timelimit.api.CategoryToday
import io.timelimit.api.ChildApi
import io.timelimit.api.CloseReason
import io.timelimit.api.GrantChoice
import io.timelimit.api.GrantScope
import io.timelimit.api.ModeWindow
import io.timelimit.api.ParentCode
import io.timelimit.api.Request
import io.timelimit.api.Today
import io.timelimit.api.WaitingRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.util.TimeZone

// @tag:new-ui
class ChildApiOverLogic(private val logic: AppLogic) : ChildApi {
    companion object {
        private const val MINUTE = 60_000L
        private const val SETTINGS_PACKAGE = "com.android.settings"

        private var instance: ChildApiOverLogic? = null

        fun with(context: Context): ChildApiOverLogic = instance
            ?: ChildApiOverLogic(DefaultAppLogic.with(context)).also { instance = it }
    }

    // ponytail: recomputes on a 15 s tick instead of scheduling by CategoryItselfHandling.dependsOnMaxTime
    private val tick = flow { while (true) { emit(Unit); delay(15_000) } }

    private val userAndDevice = logic.database.derivedDataDao().getUserAndDeviceRelatedDataLive().asFlow()
    private val users = logic.database.user().getAllUsersFlow()

    override fun appAccess(packageName: String): Flow<AppAccess> = combine(
        userAndDevice, users, logic.currentDeviceLogic.borrowedCurrentDevice, tick
    ) { data, users, _, _ ->
        computeAccess(data, users, packageName)
    }.distinctUntilChanged().flowOn(Dispatchers.Default)

    override val today: Flow<Today> = combine(userAndDevice, users, tick) { data, users, _ ->
        computeToday(data, users)
    }.distinctUntilChanged().flowOn(Dispatchers.Default)

    // ponytail: every launchable app is recomputed on each tick, fine for a tablet's hundred apps
    // @tag:child-homescreen
    override val home: Flow<List<AppAccess>> = combine(
        userAndDevice, users, logic.currentDeviceLogic.borrowedCurrentDevice, tick
    ) { data, users, _, _ ->
        val hasParentCode = logic.database.config().getParentCodeSecretSync() != null

        launchablePackages().map { computeAccess(data, users, it, hasParentCode) }
    }.distinctUntilChanged().flowOn(Dispatchers.Default)

    /** Other home screens are left out: from this one the child would only switch to them. */
    private fun launchablePackages(): List<String> {
        val packageManager = logic.context.packageManager
        fun packagesOf(category: String) = packageManager
            .queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(category), 0)
            .map { it.activityInfo.packageName }
        // "com.android.settings" carries a fallback home screen, yet it is an app the child needs
        val homeScreens = packagesOf(Intent.CATEGORY_HOME).toSet() - SETTINGS_PACKAGE

        return packagesOf(Intent.CATEGORY_LAUNCHER).distinct() - homeScreens
    }

    // @tag:child-request
    override suspend fun ask(packageName: String, word: String) {
        val data = withContext(Dispatchers.IO) { logic.database.derivedDataDao().getUserAndDeviceRelatedDataSync() } ?: return
        val user = data.userRelatedData ?: return
        val categoryId = user.effectiveCategoryApps(data.deviceRelatedData.deviceEntry.id)
            .firstOrNull { it.appSpecifier.packageName == packageName }?.categoryId ?: ""

        sendRequest(packageName, categoryId, word)
    }

    // @tag:child-request
    override suspend fun askCategory(categoryId: String, word: String) = sendRequest("", categoryId, word)

    private suspend fun sendRequest(packageName: String, categoryId: String, word: String) {
        ApplyActionUtil.applyAppLogicAction(
            action = CreateChildRequestAction(IdGenerator.generateId(), packageName, categoryId, word.take(CreateChildRequestAction.MAX_WORD_LENGTH)),
            appLogic = logic,
            ignoreIfDeviceIsNotConfigured = true
        )
    }

    // @tag:parent-code
    override suspend fun checkParentCode(code: String): ParentCode? {
        val secret = withContext(Dispatchers.IO) { logic.database.config().getParentCodeSecretSync() } ?: return null

        return ParentCodeTotp.matchingStep(secret, code, now().timeInMillis)?.let { ParentCode(code, it) }
    }

    // @tag:parent-code @tag:app-allowance
    override suspend fun grant(packageName: String, code: ParentCode, scope: GrantScope, until: Long) {
        val categoryId = when (scope) {
            GrantScope.App -> ""
            GrantScope.Category -> withContext(Dispatchers.IO) {
                logic.database.derivedDataDao().getUserAndDeviceRelatedDataSync()?.let { blockingCategory(it, packageName) }
            }?.createdWithCategoryRelatedData?.category?.id ?: return
        }

        ApplyActionUtil.applyAppLogicAction(
            action = GrantByParentCodeAction(
                code = code.code, step = code.step,
                grant = if (scope == GrantScope.App) ChildRequestAnswer.KIND_APP else ChildRequestAnswer.KIND_CATEGORY,
                packageName = if (scope == GrantScope.App) packageName else "", categoryId = categoryId, until = until
            ),
            appLogic = logic,
            ignoreIfDeviceIsNotConfigured = true
        )
    }

    private fun app(packageName: String) =
        App(packageName, logic.platformIntegration.getLocalAppTitle(packageName) ?: packageName)

    private fun now(): RealTime = RealTime.newInstance().also { logic.realTimeLogic.getRealTime(it) }

    private fun handlingCache(data: DeviceAndUserRelatedData, user: UserRelatedData, time: RealTime, base: AppBaseHandling?) =
        CategoryHandlingCache().apply {
            reportStatus(
                user = user,
                batteryStatus = logic.platformIntegration.getBatteryStatus(),
                shouldTrustTimeTemporarily = time.shouldTrustTimeTemporarily,
                timeInMillis = time.timeInMillis,
                assumeCurrentDevice = CurrentDeviceLogic.handleDeviceAsCurrentDevice(data, logic.currentDeviceLogic.borrowedCurrentDevice.value) is CurrentDeviceLogic.HandleAsCurrentDevice.Yes,
                currentNetworkId = if (base?.needsNetworkId == true) logic.platformIntegration.getCurrentNetworkId() else null,
                hasPremiumOrLocalMode = data.deviceRelatedData.let { it.isLocalMode || it.isConnectedAndHasPremium }
            )
        }

    private fun baseHandling(data: DeviceAndUserRelatedData, user: UserRelatedData, packageName: String) = AppBaseHandling.calculate(
        foregroundAppPackageName = packageName,
        foregroundAppActivityName = null,
        pauseForegroundAppBackgroundLoop = false,
        pauseCounting = false,
        userRelatedData = user,
        deviceRelatedData = data.deviceRelatedData,
        isSystemImageApp = logic.platformIntegration.isSystemImageApp(packageName)
    )

    private fun blockingCategory(data: DeviceAndUserRelatedData, packageName: String): CategoryItselfHandling? {
        val user = data.userRelatedData ?: return null
        val base = baseHandling(data, user, packageName)
        val cache = handlingCache(data, user, now(), base)

        return base.getCategories(AppBaseHandling.GetCategoriesPurpose.Blocking)
            .map { cache.get(it) }
            .find { it.shouldBlockActivities }
    }

    // @tag:category-limits
    private fun limits(category: CategoryRelatedData, now: Long, timeZone: TimeZone) =
        CategoryLimits(category.rules, category.usedTimes, DateInTimezone.newInstance(now, timeZone), now)

    // @tag:category-limits
    private fun computeAccess(
        data: DeviceAndUserRelatedData?,
        users: List<User>,
        packageName: String,
        hasParentCode: Boolean = logic.database.config().getParentCodeSecretSync() != null,
    ): AppAccess {
        val app = app(packageName)
        val user = data?.userRelatedData
        if (user == null || user.user.type != UserType.Child) return AppAccess.Open(app, null, null)

        val time = now()
        val base = baseHandling(data, user, packageName)
        val cache = handlingCache(data, user, time, base)
        val allowedUntil = AppAllowance.activeUntil(user.user.appAllowances, packageName, time.timeInMillis, time.shouldTrustTimeTemporarily)
        val categories = base.getCategories(AppBaseHandling.GetCategoriesPurpose.Blocking).map { cache.get(it) }
        val blocking = categories.find { it.shouldBlockActivities(allowedUntil != null) }
        val parentName = { id: String -> users.find { it.id == id }?.name ?: "" }
        val request = ChildRequestStates.forApp(user.user.childRequests, packageName, time.timeInMillis, parentName)
        val grant = if (!hasParentCode) null
        else GrantChoice(blocking?.createdWithCategoryRelatedData?.category?.title, dayEnd(user, time.timeInMillis))

        return when {
            blocking != null -> AppAccess.Closed(
                app = app,
                categoryTitle = blocking.createdWithCategoryRelatedData.category.title,
                reason = closeReason(blocking, time.timeInMillis),
                opensAt = opensAt(blocking, time.timeInMillis, user.timeZone),
                remainingToday = blocking.remainingTime?.includingExtraTime?.takeIf { it > 0 },
                request = request,
                grant = grant,
                week = limits(blocking.createdWithCategoryRelatedData, time.timeInMillis, user.timeZone).week,
            )
            base is AppBaseHandling.BlockDueToNoCategory && allowedUntil == null -> AppAccess.Closed(
                app, null, CloseReason.NewApp, null, null, request, grant, null
            )
            // @tag:app-rule
            allowedUntil == null && categories.none { it.areLimitsTemporarilyDisabled } && time.shouldTrustTimeTemporarily &&
                    ruleVerdict(user, packageName, time.timeInMillis) != AppRuleCheck.Verdict.Open -> {
                val verdict = ruleVerdict(user, packageName, time.timeInMillis)
                val category = categories.firstOrNull()

                AppAccess.Closed(
                    app = app,
                    categoryTitle = category?.createdWithCategoryRelatedData?.category?.title,
                    reason = when (verdict) {
                        is AppRuleCheck.Verdict.NotToday -> CloseReason.AppOnlyOnDays(verdict.days)
                        AppRuleCheck.Verdict.LimitOver -> CloseReason.AppLimitOver
                        else -> CloseReason.AppClosedByParent
                    },
                    opensAt = when (verdict) {
                        is AppRuleCheck.Verdict.NotToday -> dayStartAfterModes(category, time.timeInMillis, user.timeZone, verdict.daysUntilAllowed)
                        AppRuleCheck.Verdict.LimitOver -> dayStartAfterModes(category, time.timeInMillis, user.timeZone, 1)
                        else -> null
                    },
                    remainingToday = null,
                    request = request,
                    grant = grant,
                    week = category?.let { limits(it.createdWithCategoryRelatedData, time.timeInMillis, user.timeZone).week },
                )
            }
            else -> {
                val categoryUntil = categories.filter { it.areLimitsTemporarilyDisabled }
                    .maxOfOrNull { it.createdWithCategoryRelatedData.category.disableLimitsUntil.coerceAtLeast(user.user.disableLimitsUntil) }
                val until = listOfNotNull(allowedUntil, categoryUntil).maxOrNull()

                AppAccess.Open(app, until, until?.let { ChildRequestStates.answeredBy(user.user.childRequests, packageName, parentName) })
            }
        }
    }

    private fun ruleVerdict(user: UserRelatedData, packageName: String, now: Long) = AppRuleCheck.check(
        user.user.appRules, packageName, now, user.timeZone, logic.appActivityReportLogic.unsentToday(packageName)
    )

    /** The first minute of the day [days] ahead that the category's modes leave open ("завтра после сна"). */
    private fun dayStartAfterModes(category: CategoryItselfHandling?, now: Long, timeZone: TimeZone, days: Int): Long {
        val nowMinute = getMinuteOfWeek(now, timeZone)
        val dayStart = ModeClock.nextDayStart(nowMinute) + (days - 1) * ModeClock.DAY
        val blocked = category?.createdWithCategoryRelatedData?.let { Schedules.blockedMinutes(it) }
        val afterModes = blocked?.let { ModeClock.minutesUntilOpen(it, dayStart % ModeClock.WEEK) } ?: 0

        return now - now % MINUTE + (dayStart - nowMinute + afterModes) * MINUTE
    }

    private fun dayEnd(user: UserRelatedData, now: Long): Long {
        val nowMinute = getMinuteOfWeek(now, user.timeZone)
        val minuteStart = now - now % MINUTE
        val untilMidnight = ModeClock.nextDayStart(nowMinute) - nowMinute

        return user.categories
            .mapNotNull { ModeClock.nextWindow(Schedules.blockedMinutes(it), nowMinute, untilMidnight)?.first }
            .minOrNull()
            .let { minuteStart + (it ?: untilMidnight) * MINUTE }
    }

    /** A soft mode (a ban that extra time gets through) closes as "time over"; the child is told the mode. */
    private fun reason(handling: CategoryItselfHandling, now: Long): BlockingReason =
        if (handling.activityBlockingReason == BlockingReason.TimeOver &&
            Schedules.blockedMinutes(handling.createdWithCategoryRelatedData)[getMinuteOfWeek(now, handling.createdWithUserRelatedData.timeZone)]
        ) BlockingReason.BlockedAtThisTime
        else handling.activityBlockingReason

    private fun daysUntilWeekOpens(handling: CategoryItselfHandling, now: Long): Int? =
        limits(handling.createdWithCategoryRelatedData, now, handling.createdWithUserRelatedData.timeZone).daysUntilWeekOpens

    // @tag:category-limits
    private fun closeReason(handling: CategoryItselfHandling, now: Long): CloseReason = when (reason(handling, now)) {
        BlockingReason.TimeOver -> if (daysUntilWeekOpens(handling, now) != null) CloseReason.WeekLimitOver else CloseReason.LimitOver
        BlockingReason.TimeOverExtraTimeCanBeUsedLater -> CloseReason.ExtraTimeLater(handling.createdWithExtraTime)
        BlockingReason.BlockedAtThisTime -> CloseReason.Mode(
            Schedules.kindAt(handling.createdWithCategoryRelatedData, getMinuteOfWeek(now, handling.createdWithUserRelatedData.timeZone))?.toApi()
        )
        BlockingReason.SessionDurationLimit -> handling.createdWithCategoryRelatedData.durations
            .filter { it.lastUsage + it.sessionPauseDuration > now }
            .maxByOrNull { it.lastSessionDuration }
            ?.let { CloseReason.Break(it.maxSessionDuration.toLong(), it.sessionPauseDuration.toLong()) }
            ?: CloseReason.Break(0, 0)
        BlockingReason.BatteryLimit -> CloseReason.LowBattery
        BlockingReason.MissingRequiredNetwork -> CloseReason.WifiRequired
        BlockingReason.ForbiddenNetwork -> CloseReason.ForbiddenNetwork
        BlockingReason.MissingNetworkCheckPermission -> CloseReason.NoNetworkPermission
        BlockingReason.MissingNetworkTime -> CloseReason.NoExactTime
        BlockingReason.RequiresCurrentDevice -> CloseReason.OtherDevice
        BlockingReason.NotPartOfAnCategory -> CloseReason.NewApp
        BlockingReason.TemporarilyBlocked, BlockingReason.NotificationsAreBlocked, BlockingReason.None -> CloseReason.ClosedByParent
    }

    // @tag:category-limits
    // ponytail: ignores rules limited to part of a day and a zero limit on the next day;
    // the full "when does it open" function is in docs/specification/child-ui.md, "До скольки"
    private fun opensAt(handling: CategoryItselfHandling, now: Long, timeZone: TimeZone): Long? {
        val category = handling.createdWithCategoryRelatedData.category
        val blocked = Schedules.blockedMinutes(handling.createdWithCategoryRelatedData)
        val nowMinute = getMinuteOfWeek(now, timeZone)
        val minuteStart = now - now % MINUTE

        return when (reason(handling, now)) {
            BlockingReason.TimeOver -> dayStartAfterModes(handling, now, timeZone, daysUntilWeekOpens(handling, now) ?: 1)
            BlockingReason.BlockedAtThisTime -> ModeClock.minutesUntilOpen(blocked, nowMinute)
                ?.takeIf { it > 0 }
                ?.let { minuteStart + it * MINUTE }
            BlockingReason.TemporarilyBlocked -> category.temporarilyBlockedEndTime.takeIf { it != 0L }
            BlockingReason.SessionDurationLimit -> handling.createdWithCategoryRelatedData.durations
                .map { it.lastUsage + it.sessionPauseDuration }
                .filter { it > now }
                .minOrNull()
            else -> null
        }
    }

    // @tag:category-limits
    private fun computeToday(data: DeviceAndUserRelatedData?, users: List<User>): Today {
        val time = now()
        val user = data?.userRelatedData

        if (data == null || user == null || user.user.type != UserType.Child) return Today(time.timeInMillis, emptyList(), emptyList(), null)

        val categoryApps = user.effectiveCategoryApps(data.deviceRelatedData.deviceEntry.id)

        val waiting = ChildRequestStates.waiting(user.user.childRequests, time.timeInMillis)
            .mapNotNull { request ->
                val asked = if (request.isForCategory) user.categoryById[request.categoryId]?.category?.title?.let { App.wholeCategory(it) }
                else app(request.packageName)

                asked?.let { WaitingRequest(it, request.createdAt) }
            }
        val parentName = { id: String -> users.find { it.id == id }?.name ?: "" }
        val cache = handlingCache(data, user, time, null)
        val nowMinute = getMinuteOfWeek(time.timeInMillis, user.timeZone)
        val minuteStart = time.timeInMillis - time.timeInMillis % MINUTE
        val appsByCategory = categoryApps.groupBy({ it.categoryId }, { it.appSpecifier.packageName })
        // @tag:app-rule
        val ruleClosed = AppRuleCheck.closedPackages(
            rules = user.user.appRules,
            allowedPackages = AppAllowance.activePackages(user.user.appAllowances, time.timeInMillis, time.shouldTrustTimeTemporarily),
            categoryIdsOf = { packageName -> categoryApps.filter { it.appSpecifier.packageName == packageName }.map { it.categoryId }.toSet() },
            handlingOf = cache::get,
            now = time.timeInMillis,
            timeZone = user.timeZone,
            trustTime = time.shouldTrustTimeTemporarily,
            unsentToday = logic.appActivityReportLogic::unsentToday
        )

        val categories = user.sortedCategories().map { (_, category) ->
            val chain = CategoryChain(user, category.category.id, cache)
            val limits = limits(category, time.timeInMillis, user.timeZone)

            CategoryToday(
                id = category.category.id,
                title = category.category.title,
                remaining = chain.remaining,
                closedNow = chain.closedNow,
                apps = appsByCategory[category.category.id].orEmpty().distinct()
                    .sortedByDescending { ruleClosed.contains(it) }
                    .mapNotNull { packageName -> logic.platformIntegration.getLocalAppTitle(packageName)?.let { App(packageName, it) } },
                week = limits.week,
                limitedBy = chain.limitedBy,
                closedApps = ruleClosed,
                usedToday = limits.usedToday,
                dayLimit = limits.dayLimit,
                // @tag:child-request
                closed = if (!chain.closedOnlyByItself) null else cache.get(category.category.id).let { handling ->
                    CategoryClosed(
                        reason = closeReason(handling, time.timeInMillis),
                        opensAt = opensAt(handling, time.timeInMillis, user.timeZone),
                        request = ChildRequestStates.forCategory(user.user.childRequests, category.category.id, time.timeInMillis, parentName),
                    )
                },
            )
        }
        val nextMode = user.categories
            .mapNotNull { category -> ModeClock.nextWindow(Schedules.blockedMinutes(category), nowMinute, ModeClock.DAY)?.let { it to category } }
            .minByOrNull { it.first.first }
            ?.let { (window, category) ->
                val (start, length) = window
                ModeWindow(Schedules.kindAt(category, nowMinute + start)?.toApi(), minuteStart + start * MINUTE, minuteStart + (start + length) * MINUTE)
            }

        val usedToday = user.sortedCategories().filter { (level, _) -> level == 0 }
            .sumOf { (_, category) -> limits(category, time.timeInMillis, user.timeZone).usedToday }

        return Today(time.timeInMillis, categories, waiting, nextMode, usedToday)
    }
}

/** How the child sees the requests of `users.data[].requests` (docs/specification/protocol-new-ui.md, section 1). */
// @tag:child-request
object ChildRequestStates {
    private const val SHOW_OUTCOME = 60 * 60 * 1000L

    fun forApp(requests: List<ChildRequest>, packageName: String, now: Long, parentName: (String) -> String): Request =
        latest(requests.filter { it.packageName == packageName }, now, parentName)

    fun forCategory(requests: List<ChildRequest>, categoryId: String, now: Long, parentName: (String) -> String): Request =
        latest(requests.filter { it.isForCategory && it.categoryId == categoryId }, now, parentName)

    private fun latest(requests: List<ChildRequest>, now: Long, parentName: (String) -> String): Request {
        val latest = requests.maxByOrNull { it.createdAt } ?: return Request.None
        val answer = latest.answer

        return when {
            latest.pending -> Request.Sending(latest.word)
            answer == null && now < latest.expiresAt -> Request.Sent(latest.createdAt, latest.word)
            answer == null -> if (now - latest.expiresAt < SHOW_OUTCOME) Request.Expired(latest.word) else Request.None
            answer.kind == ChildRequestAnswer.KIND_DENY && now - answer.at < SHOW_OUTCOME ->
                Request.Refused(answer.at, parentName(answer.parentUserId), answer.word.ifEmpty { null }, answer.repeatAfter)
            else -> Request.None
        }
    }

    fun waiting(requests: List<ChildRequest>, now: Long): List<ChildRequest> =
        requests.filter { it.pending || (it.answer == null && now < it.expiresAt) }

    fun answeredBy(requests: List<ChildRequest>, packageName: String, parentName: (String) -> String): String? =
        requests.filter { it.packageName == packageName && it.answer != null && it.answer.kind != ChildRequestAnswer.KIND_DENY }
            .maxByOrNull { it.answer!!.at }
            ?.let { parentName(it.answer!!.parentUserId) }
            ?.ifEmpty { null }
}

fun Schedules.Kind.toApi(): io.timelimit.api.ModeKind = when (this) {
    Schedules.Kind.Sleep -> io.timelimit.api.ModeKind.Sleep
    Schedules.Kind.Study -> io.timelimit.api.ModeKind.Study
}
