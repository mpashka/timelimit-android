package io.timelimit.android.integration.platform.android.receiver

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.getSystemService
import io.timelimit.android.coroutines.runAsync
import io.timelimit.android.logic.DefaultAppLogic
import kotlinx.coroutines.withTimeoutOrNull

// @tag:bypass-audit
class ProcessWatchdogReceiver : BroadcastReceiver() {
    companion object {
        private const val INTERVAL_MILLIS = 60 * 1000L

        // @tag:background-sync
        // Doze holds back the periodic WorkManager sync; setAndAllowWhileIdle fires anyway, needs
        // no permission, and is throttled to one alarm per ~9 minutes — below this interval.
        private const val SYNC_INTERVAL_MILLIS = 15 * 60 * 1000L
        private const val ACTION_SYNC = "io.timelimit.android.action.SYNC_WHILE_IDLE"
        private const val SYNC_TIMEOUT_MILLIS = 60 * 1000L

        // Only a device owner may start the foreground BackgroundService from an inexact alarm;
        // elsewhere (parent phones) the alarm would merely revive a process the system reclaimed.
        fun schedule(context: Context) {
            if (!isDeviceOwner(context)) return

            scheduleWatchdog(context)
            scheduleSync(context)
        }

        private fun isDeviceOwner(context: Context) =
            context.getSystemService<DevicePolicyManager>()!!.isDeviceOwnerApp(context.packageName)

        // Non-wakeup and inexact: no exact alarm permission needed, and a sleeping tablet is not woken —
        // the alarm fires once the screen is on, which is when limits matter.
        private fun scheduleWatchdog(context: Context) {
            context.getSystemService<AlarmManager>()!!.set(
                AlarmManager.ELAPSED_REALTIME,
                SystemClock.elapsedRealtime() + INTERVAL_MILLIS,
                pendingIntent(context, requestCode = 0, action = null)
            )
        }

        // @tag:background-sync
        private fun scheduleSync(context: Context) {
            context.getSystemService<AlarmManager>()!!.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + SYNC_INTERVAL_MILLIS,
                pendingIntent(context, requestCode = 1, action = ACTION_SYNC)
            )
        }

        private fun pendingIntent(context: Context, requestCode: Int, action: String?) = PendingIntent.getBroadcast(
            context,
            requestCode,
            Intent(context, ProcessWatchdogReceiver::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val logic = DefaultAppLogic.with(context)

        if (intent?.action != ACTION_SYNC) {
            // @tag:background-sync
            // The watchdog alarm only: rescheduling the sync alarm from here would push its 15
            // minutes forward every minute the screen is on and every Doze maintenance window, so
            // it would never fire (measured 06.12: 0 wakeups of this app in 1.5 hours).
            if (isDeviceOwner(context)) {
                scheduleWatchdog(context)
            }

            return
        }

        // @tag:background-sync
        // In Doze the cpu sleeps again as soon as onReceive returns, so the sync holds its own lock.
        scheduleSync(context)

        val wakeLock = context.getSystemService<PowerManager>()!!
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "timelimit:background-sync")
            .apply { acquire(SYNC_TIMEOUT_MILLIS) }

        runAsync {
            try {
                withTimeoutOrNull(SYNC_TIMEOUT_MILLIS) { logic.syncUtil.doSync() }
            } catch (ex: Exception) {
                // the next alarm tries again; a sync error must not crash the receiver
            } finally {
                if (wakeLock.isHeld) {
                    wakeLock.release()
                }
            }
        }
    }
}
