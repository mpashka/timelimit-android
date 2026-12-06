/*
 * TimeLimit Copyright <C> 2019 - 2026 Jonas Lochmann
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation version 3 of the License.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package io.timelimit.android.sync

import io.timelimit.android.child.ParentRequestNotification
import io.timelimit.android.child.RequestOutcomeNotification
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import io.timelimit.android.BuildConfig
import io.timelimit.android.R
import io.timelimit.android.async.Threads
import io.timelimit.android.coroutines.executeAndWait
import io.timelimit.android.coroutines.runAsync
import io.timelimit.android.livedata.*
import io.timelimit.android.logic.AppLogic
import io.timelimit.android.logic.ServerLogic
import io.timelimit.android.logic.crypto.CryptoSyncLogic
import io.timelimit.android.sync.actions.apply.UploadActionsUtil
import io.timelimit.android.sync.network.ClientDataStatus
import io.timelimit.android.sync.network.ServerPing
import io.timelimit.android.sync.network.api.UnauthorizedHttpError
import io.timelimit.android.ui.IsAppInForeground
import io.timelimit.android.work.SyncInBackgroundWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.*

class SyncUtil (private val logic: AppLogic) {
    companion object {
        private val random: Random by lazy { Random() }
        private const val LOG_TAG = "SyncUtil"
        private val appVersion = BuildConfig.VERSION_CODE.toString()
    }

    private val upload = UploadActionsUtil(
            database = logic.database,
            syncConflictHandler = {
                Toast.makeText(logic.context, R.string.sync_status_conflict_toast, Toast.LENGTH_SHORT).show()
            }
    )

    private val importantSyncRequested = MutableLiveData<Boolean>().apply { value = false }
    private val unimportantSyncRequested = MutableLiveData<Boolean>().apply { value = false }
    private val veryUnimportantSyncRequested = MutableLiveData<Boolean>().apply { value = false }

    val isNormalSyncRequested = importantSyncRequested.or(unimportantSyncRequested)
    val isVeryUnimportantSyncRequested = veryUnimportantSyncRequested.castDown()

    private val lastSync = MutableLiveData<Long>().apply { value = 0 }
    private val isSyncingLock = Mutex()
    private val lastSyncLongAgo = object: LiveData<Boolean>() {
        private val setToTrueRunnable = Runnable {
            value = true
        }

        init {
            value = true

            lastSync.ignoreUnchanged().observeForever {
                _ ->

                logic.timeApi.cancelScheduledAction(setToTrueRunnable)
                logic.timeApi.runDelayed(setToTrueRunnable, 1000 * 60 * 10) // 10 minutes

                value = false
            }
        }
    }

    private val shouldSyncBase = logic.isConnected.and(logic.enable)
    private val shouldSyncImportant = importantSyncRequested
    private val shouldSyncUnimportant = unimportantSyncRequested.and(IsAppInForeground.isRunning)
    private val shouldSyncVeryUnimportant = veryUnimportantSyncRequested.and(lastSyncLongAgo)

    private val shouldSync = shouldSyncBase.and(
            shouldSyncImportant.or(shouldSyncUnimportant).or(shouldSyncVeryUnimportant)
    )

    private val lastSyncExceptionInternal = MutableLiveData<Exception?>().apply { postValue(null) }
    val lastSyncException = lastSyncExceptionInternal.castDown()
    val isSyncing = liveDataFromFunction (pollInterval = 100) { isSyncingLock.isLocked }

    init {
        runAsync {
            wipeCacheIfUpdated()

            // only one request per 30 seconds on average
            val overloadProtectionBucket = TokenBucket(
                timeApi = logic.timeApi,
                interval = 30 * 1000,
                tokenPerInterval = 1,
                maxTokens = 30,
                startTokens = 30
            )

            val burstLimitTokenBucket = TokenBucket(
                timeApi = logic.timeApi,
                interval = 2500,
                tokenPerInterval = 1,
                maxTokens = 3,
                startTokens = 1
            )

            while (true) {
                if (BuildConfig.DEBUG) {
                    Log.d(LOG_TAG, "wait until sync should happen")
                }

                overloadProtectionBucket.consume()

                shouldSync.waitUntilValueMatches { it == true }
                importantSyncRequested.value = false
                unimportantSyncRequested.value = false
                veryUnimportantSyncRequested.value = false

                try {
                    if (BuildConfig.DEBUG) {
                        Log.d(LOG_TAG, "do sync now")
                    }

                    doSync()

                    if (BuildConfig.DEBUG) {
                        Log.d(LOG_TAG, "sync done - force pause")
                    }

                    lastSync.value = logic.timeApi.getCurrentUptimeInMillis()

                    SyncInBackgroundWorker.deschedule(logic.context)
                    lastSyncExceptionInternal.postValue(null)

                    // wait 2.5 seconds before the next sync but permit bursts
                    burstLimitTokenBucket.consume()
                } catch (ex: Exception) {
                    // wait 10 to 15 seconds before retrying

                    lastSyncExceptionInternal.postValue(ex)

                    if (BuildConfig.DEBUG) {
                        Log.w(LOG_TAG, "sync failed", ex)
                    }

                    importantSyncRequested.value = true
                    logic.timeApi.sleep(10 * 1000 + random.nextInt(5 * 1000).toLong())
                }
            }
        }
    }

    fun requestImportantSync(enqueueIfOffline: Boolean = false) {
        if (BuildConfig.DEBUG) {
            Log.d(LOG_TAG, "request important sync")
        }

        importantSyncRequested.postValue(true)

        if (enqueueIfOffline) {
            SyncInBackgroundWorker.enqueueDelayed(logic.context)
        }
    }

    fun requestUnimportantSync() {
        if (BuildConfig.DEBUG) {
            Log.d(LOG_TAG, "request unimportant sync")
        }

        unimportantSyncRequested.postValue(true)
    }

    suspend fun requestImportantSyncAndWait() {
        withContext (Dispatchers.Main) {
            val currentLastSync = lastSync.value

            importantSyncRequested.value = true

            lastSync.waitUntilValueMatches { it != currentLastSync }
        }
    }

    fun requestVeryUnimportantSync() {
        if (BuildConfig.DEBUG) {
            Log.d(LOG_TAG, "request very unimportant sync")
        }

        veryUnimportantSyncRequested.postValue(true)
    }

    suspend fun doSync() {
        isSyncingLock.withLock {
            val server = logic.serverLogic.getServerConfigCoroutine()

            if (!server.hasAuthToken) {
                // no sync enabled

                throw SyncingDisabledException()
            }

            try {
                doSyncRoundRetryOnNewActions(server)

                logic.syncNotificationLogic.sync(forceUiSync = false)
            } catch (ex: UnauthorizedHttpError) {
                if (BuildConfig.DEBUG) {
                    Log.d(LOG_TAG, "authentication error, check if reset should happen")
                }

                if (server.api.isDeviceRemoved(server.deviceAuthToken)) {
                    if (BuildConfig.DEBUG) {
                        Log.d(LOG_TAG, "reset should happen")
                    }

                    logic.appSetupLogic.dangerousRemoteReset()
                } else {
                    if (BuildConfig.DEBUG) {
                        Log.d(LOG_TAG, "no reset should happen")
                    }

                    throw ex
                }
            }
        }
    }

    private suspend fun doSyncRoundRetryOnNewActions(server: ServerLogic.ServerConfig) {
        // retry two times
        for (i in 1..2) {
            try {
                doSyncRound(server = server)

                return
            } catch (ex: ApplyServerDataStatus.PendingSyncActionException) {
                if (BuildConfig.DEBUG) {
                    Log.d(LOG_TAG, "got new actions while receiving the status => retry")
                }

                delay(250)

                continue
            }
        }

        // and do not catch at the last time
        doSyncRound(server = server)
    }

    private suspend fun doSyncRound(server: ServerLogic.ServerConfig) {
        pushActions(server = server)
        pullStatus(server = server)
    }

    private suspend fun pushActions(server: ServerLogic.ServerConfig) {
        upload.uploadActions(server)
    }

    private suspend fun pullStatus(server: ServerLogic.ServerConfig) {
        val currentStatus = Threads.database.executeAndWait { ClientDataStatus.getClientDataStatusSync(logic.database) }
        val serverResponse = server.api.pullChanges(server.deviceAuthToken, currentStatus)
        val applyResult = ApplyServerDataStatus.applyServerDataStatusCoroutine(serverResponse, logic.database, logic.platformIntegration)
        ApplyServerDataStatus.postNotifications(applyResult, logic.platformIntegration)
        RequestOutcomeNotification.show(logic.context, applyResult.answeredRequests) // @tag:child-request
        ParentRequestNotification.show(logic, applyResult.newRequests, applyResult.answeredRequests) // @tag:child-request
        serverResponse.deviceStates?.let { logic.deviceStates.value = it } // @tag:device-state
        val cryptoResult = CryptoSyncLogic.postPullHook(logic.database, serverResponse.pendingKeyRequests, serverResponse.keyResponses)

        serverResponse.pings.filter { it.type == ServerPing.Type.Pong }.forEach { pong ->
            logic.currentDeviceLogic.handlePong(pong.deviceId, pong.token)
        }

        if (applyResult.didCreateNewActions or cryptoResult.didSendReplies) {
            if (BuildConfig.DEBUG) {
                Log.d(LOG_TAG, "request next sync")
            }

            // @tag:background-sync
            // without the websocket (dark screen, background worker) the request alone waits for the
            // screen; a one-time worker sends the new actions, like the PONG for just applied settings.
            // Asked from inside that very worker, the request is dropped (ExistingWorkPolicy.KEEP) and
            // the rest of the actions wait for the next period — which is also what rules out a loop.
            requestImportantSync(enqueueIfOffline = logic.isConnected.value != true)
        }
    }

    private suspend fun wipeCacheIfUpdated() {
        Threads.database.executeAndWait {
            logic.database.runInTransaction {
                if (logic.database.config().getLastAppVersionWhichSynced() != appVersion) {
                    if (BuildConfig.DEBUG) {
                        Log.d(LOG_TAG, "app update -> wipe cache")
                    }

                    UploadActionsUtil.deleteAllVersionNumbersSync(logic.database)

                    logic.database.config().setLastAppVersionWhichSynced(appVersion)
                } else {
                    if (BuildConfig.DEBUG) {
                        Log.d(LOG_TAG, "no app update -> keep cache")
                    }
                }
            }
        }
    }
}

class SyncingDisabledException: RuntimeException()
