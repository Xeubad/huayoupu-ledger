package net.ankio.ledger.capture

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RecognitionLifecycleTest {
    private var automatic = 1L
    private var shake = 2L
    private var session = 3L
    private var permitted = true

    private fun capture(auto: Boolean = true) = RecognitionAuthorization(
        { if (auto) automatic else shake }, { session }, { permitted }
    )

    @Test fun reopenedChannelOnlyInvalidatesItsOriginalTasks() {
        val payment = capture()
        val manual = capture(false)
        automatic += 2
        assertFalse(payment.valid())
        assertTrue(manual.valid())
        val next = capture()
        shake += 2
        assertFalse(manual.valid())
        assertTrue(next.valid())
        session++
        assertFalse(next.valid())
        assertTrue(capture().valid())
    }

    @Test fun permissionLostBeforePersistenceSkipsWrite() {
        val original = capture()
        permitted = false
        assertThrows(CancellationException::class.java) {
            original.persist({ true }) { error("不应写入截图") }
        }
    }

    @Test fun revocationDuringPersistencePreventsRegistration() {
        val original = capture(false)
        var registered = false
        assertThrows(CancellationException::class.java) {
            original.persist({ true }) { shake += 2; true }
            registered = true
        }
        assertFalse(registered)
    }

    @Test fun cancelledAcquisitionCannotHandOffEvenWithValidChannel() {
        var acquiring = true
        val original = capture()
        assertThrows(CancellationException::class.java) {
            original.persist({ acquiring }) { acquiring = false; true }
        }
        assertTrue(original.valid())
    }

    @Test fun sessionInvalidatedWhileQueuedNeverRecognizesOrPosts() = runBlocking {
        val slot = RecognitionSlot()
        val release = CompletableDeferred<Unit>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            slot.run({ true }, {}) { release.await() }
        }
        val original = capture()
        var queued = false
        var calls = 0
        var posted = 0
        val second = launch(start = CoroutineStart.UNDISPATCHED) {
            slot.run(original::valid, { queued = true }) {
                calls++
                posted++
            }
        }
        assertTrue(queued)
        session++
        release.complete(Unit)
        first.join()
        second.join()
        assertTrue(second.isCancelled)
        assertEquals(0, calls)
        assertEquals(0, posted)
    }

    @Test fun revocationAfterLoadStopsAtProcessingBoundary() {
        val original = capture()
        original.persist({ true }) { true }
        automatic++
        assertThrows(CancellationException::class.java) {
            requireRecognitionActive(original::valid)
            error("不应进入识别或记账")
        }
    }

    @Test fun onlyMatchingTaskAndNotificationCanWithdrawOnce() {
        val owner = RecognitionProgress.Owner(7, 11, Any())
        RecognitionProgress.display(owner)
        assertFalse(RecognitionProgress.withdraw(owner.copy(taskId = 8)))
        assertFalse(RecognitionProgress.withdraw(owner.copy(generation = 10)))
        assertFalse(RecognitionProgress.withdraw(owner.copy(publisher = Any())))
        assertTrue(RecognitionProgress.withdraw(owner))
        assertFalse(RecognitionProgress.withdraw(owner))
    }

    @Test fun lateCancellationCannotClearNewProgressOrResult() {
        val queued = RecognitionProgress.Owner(5, 1, Any())
        val loading = queued.copy(generation = 2)
        val another = queued.copy(taskId = 6, generation = 3)
        RecognitionProgress.display(queued)
        RecognitionProgress.display(loading)
        assertFalse(RecognitionProgress.withdraw(queued))
        RecognitionProgress.display(another)
        assertFalse(RecognitionProgress.withdraw(loading))
        RecognitionProgress.display(null)
        assertFalse(RecognitionProgress.withdraw(another))
    }
}
