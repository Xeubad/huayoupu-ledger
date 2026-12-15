package net.ankio.ledger.capture

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore

internal class RecognitionSlot {
    private val permit = Semaphore(1)

    suspend fun run(allowed: () -> Boolean, queued: () -> Unit, recognize: suspend () -> Unit) {
        if (!permit.tryAcquire()) {
            currentCoroutineContext().ensureActive()
            if (!allowed()) throw CancellationException("识别授权已关闭")
            queued()
            permit.acquire()
        }
        try {
            currentCoroutineContext().ensureActive()
            if (!allowed()) throw CancellationException("识别授权已关闭")
            recognize()
        } finally {
            permit.release()
        }
    }
}
