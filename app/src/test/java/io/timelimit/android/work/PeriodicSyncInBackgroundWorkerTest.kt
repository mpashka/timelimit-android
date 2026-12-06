package io.timelimit.android.work

import androidx.work.NetworkType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.concurrent.TimeUnit

// @tag:background-sync
class PeriodicSyncInBackgroundWorkerTest {
    @Test
    fun requestRunsEveryFifteenMinutesWithNetworkOnly() {
        val spec = PeriodicSyncInBackgroundWorker.buildRequest().workSpec

        assertEquals(TimeUnit.MINUTES.toMillis(15), spec.intervalDuration)
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
        assertFalse(spec.constraints.requiresBatteryNotLow())
    }
}
