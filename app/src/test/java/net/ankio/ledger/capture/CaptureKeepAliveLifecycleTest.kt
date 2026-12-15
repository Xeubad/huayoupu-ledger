package net.ankio.ledger.capture

import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureKeepAliveLifecycleTest {
    private val events = mutableListOf<String>()
    private val lifecycle = CaptureKeepAliveLifecycle<String>(
        promote = { events.add("foreground $it") },
        stopService = { events.add("stop $it") },
    )

    private fun start(accepted: Boolean = true) {
        lifecycle.start {
            events.add("request")
            accepted
        }
    }

    @Test fun permissionLossDuringStartStopsOnlyAfterPromotion() {
        start()
        lifecycle.stop()
        lifecycle.stop()
        assertEquals(listOf("request"), events)
        lifecycle.onStartCommand("A")
        assertEquals(listOf("request", "foreground A", "stop A"), events)
    }

    @Test fun reconnectAndHealthRefreshReuseTheOutstandingStart() {
        start()
        start()
        lifecycle.stop()
        start()
        lifecycle.onStartCommand("A")
        start()
        assertEquals(listOf("request", "foreground A"), events)
        lifecycle.stop()
        lifecycle.stop()
        assertEquals(listOf("request", "foreground A", "stop A"), events)
    }

    @Test fun lateDestroyCannotClearANewerStartOrService() {
        start()
        lifecycle.onStartCommand("A")
        lifecycle.stop()
        start()
        lifecycle.onDestroy("A")
        start()
        lifecycle.onStartCommand("B")
        lifecycle.onDestroy("A")
        lifecycle.stop()
        assertEquals(listOf("request", "foreground A", "stop A", "request", "foreground B", "stop B"), events)
    }

    @Test fun rejectedStartAndUnexpectedDestructionAllowNextRefreshToRetry() {
        start(accepted = false)
        start()
        lifecycle.onStartCommand("A")
        lifecycle.onDestroy("A")
        start()
        assertEquals(listOf("request", "request", "foreground A", "request"), events)
    }

    @Test fun deliveryWithoutLiveRuntimePromotesAndImmediatelyStops() {
        lifecycle.onStartCommand("A")
        assertEquals(listOf("foreground A", "stop A"), events)
    }
}
