package io.timelimit.api

import kotlinx.coroutines.flow.Flow

/**
 * What the child's screens need from the rest of the app: state as flows, actions as commands.
 * Times are epoch milliseconds, durations are milliseconds.
 */
// @tag:new-ui
interface ChildApi {
    fun appAccess(packageName: String): Flow<AppAccess>

    val today: Flow<Today>

    /** Every app this tablet can launch, with its access now: what the child's home screen shows. */
    // @tag:child-homescreen
    val home: Flow<List<AppAccess>>

    // @tag:child-request
    suspend fun ask(packageName: String, word: String)

    // @tag:child-request
    suspend fun askCategory(categoryId: String, word: String)

    /** null — the code does not match (it changes every 30 s). */
    // @tag:parent-code
    suspend fun checkParentCode(code: String): ParentCode?

    // @tag:parent-code
    suspend fun grant(packageName: String, code: ParentCode, scope: GrantScope, until: Long)
}

data class ParentCode(val code: String, val step: Long)

enum class GrantScope { App, Category }

/**
 * What a parent next to the child can open with the parent code.
 * [categoryTitle] null — the app has no category, only the app itself can be opened;
 * [dayEnd] — "до конца дня": the start of the next mode today, else midnight.
 */
data class GrantChoice(val categoryTitle: String?, val dayEnd: Long)

data class App(val packageName: String, val title: String) {
    /** What a request asks for, when it is a category and not an app: [title] is the category's. */
    // @tag:child-request
    val isWholeCategory: Boolean get() = packageName.isEmpty()

    companion object {
        fun wholeCategory(title: String) = App("", title)
    }
}

sealed interface AppAccess {
    val app: App

    /** [allowedUntil] and [allowedBy] (the parent's account name) are set when a parent opened it for a while. */
    data class Open(override val app: App, val allowedUntil: Long?, val allowedBy: String?) : AppAccess

    data class Closed(
        override val app: App,
        val categoryTitle: String?,
        val reason: CloseReason,
        /** null — not known when, or only a person can open it */
        val opensAt: Long?,
        /** what stays for today once it opens; null — no limit */
        val remainingToday: Long?,
        val request: Request,
        /** null — no parent code on this device (no server secret yet) */
        val grant: GrantChoice?,
        /** null — the category has no weekly limit today */
        // @tag:category-limits
        val week: WeekLimit?,
    ) : AppAccess
}

sealed interface CloseReason {
    data object LimitOver : CloseReason
    // @tag:category-limits
    data object WeekLimitOver : CloseReason
    data class ExtraTimeLater(val extraTime: Long) : CloseReason
    data class Mode(val kind: ModeKind?) : CloseReason
    data object ClosedByParent : CloseReason
    data class Break(val playLength: Long, val breakLength: Long) : CloseReason
    data object NewApp : CloseReason
    data object LowBattery : CloseReason
    data object WifiRequired : CloseReason
    data object ForbiddenNetwork : CloseReason
    data object NoExactTime : CloseReason
    data object NoNetworkPermission : CloseReason
    data object OtherDevice : CloseReason

    /** The app's own rule: only on [days] (bit 0 — Monday). */
    // @tag:app-rule
    data class AppOnlyOnDays(val days: Int) : CloseReason
    data object AppClosedByParent : CloseReason
    data object AppLimitOver : CloseReason
}

/** The request states of docs/specification/protocol-new-ui.md, section 1, as the child sees them. */
// @tag:child-request
sealed interface Request {
    data object None : Request
    data class Sending(val word: String) : Request
    data class Sent(val at: Long, val word: String) : Request
    data class Refused(val at: Long, val parentName: String, val parentWord: String?, val askAgainAt: Long) : Request
    data class Expired(val word: String) : Request
}

data class Today(
    val now: Long,
    val categories: List<CategoryToday>,
    val waiting: List<WaitingRequest>,
    val nextMode: ModeWindow?,
    /** a child category spends the time of its parent too, so only the top ones are summed */
    val usedToday: Long = 0,
)

data class CategoryToday(
    val id: String,
    val title: String,
    /** null — no limit */
    val remaining: Long?,
    val closedNow: Boolean,
    val apps: List<App>,
    /** null — no weekly limit today */
    val week: WeekLimit?,
    /** the parent category that runs out first: [remaining] is its time */
    val limitedBy: String? = null,
    /** packages of [apps] closed by their own rule while the category is open */
    // @tag:app-rule
    val closedApps: Set<String> = emptySet(),
    /** on all tablets of the child */
    val usedToday: Long = 0,
    /** null — no day limit today */
    // @tag:category-limits
    val dayLimit: Long? = null,
    /** null — open, or closed by its parent category: opening this one alone would not help */
    // @tag:child-request
    val closed: CategoryClosed? = null,
)

/** Why the category itself is closed and what became of the child's request for it. */
// @tag:child-request
data class CategoryClosed(val reason: CloseReason, val opensAt: Long?, val request: Request)

/** A rule that sums the days it applies to over the current week (perDay off), as used/limit milliseconds. */
// @tag:category-limits
data class WeekLimit(val used: Long, val limit: Long)

data class WaitingRequest(val app: App, val sentAt: Long)

/** A mode recognised by its shape (docs/specification/ui-contract.md, «режим»); null — some other closed time. */
enum class ModeKind {
    Sleep, Study;

    companion object {
        private const val DAY_END = 24 * 60 - 1
        private const val EVENING = 18 * 60
        private const val MORNING = 5 * 60

        /**
         * Modes are recognised by shape, as the web console does (timelimit-parent/src/shared/schedules.ts):
         * sleep runs past midnight or up to it from the evening, study lies within the day. [end] is inclusive.
         */
        fun of(start: Int, end: Int): ModeKind? = when {
            start > end || (end == DAY_END && start >= EVENING) -> Sleep
            start >= MORNING && end < EVENING -> Study
            else -> null
        }
    }
}

data class ModeWindow(val kind: ModeKind?, val from: Long, val until: Long)
