package net.ankio.ledger.data

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.*
import org.junit.Test

class MigrationGateTest {
    @Test fun activeSaveFinishesBeforeMigrationAndDelayedSaveCannotCrossIt() {
        val gate = MigrationGate()
        val pending = gate.ticket()!!
        val pool = Executors.newFixedThreadPool(2)
        val saving = CountDownLatch(1)
        val saved = CountDownLatch(1)
        val migrating = CountDownLatch(1)
        val finish = CountDownLatch(1)
        try {
            val first = pool.submit<Boolean> {
                gate.write(pending) {
                    saving.countDown()
                    saved.await(5, SECONDS)
                }
            }
            assertTrue(saving.await(5, SECONDS))
            val migration = pool.submit {
                gate.exclusive {
                    assertEquals(0L, saved.count)
                    migrating.countDown()
                    assertTrue(finish.await(5, SECONDS))
                }
            }
            saved.countDown()
            assertTrue(migrating.await(5, SECONDS))
            assertTrue(first.get(5, SECONDS))
            assertNull(gate.ticket())
            assertFalse(gate.write { error("迁移中写入") })
            finish.countDown()
            migration.get(5, SECONDS)
            assertFalse(gate.valid(pending))
            assertFalse(gate.write(pending) { error("过期弹窗覆盖迁移结果") })
            assertTrue(gate.write { true })
        } finally {
            saved.countDown()
            finish.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun unexpectedRecoveryFailureLocksOutCaptureAndSettings() {
        val gate = MigrationGate()
        val capture = gate.ticket()!!
        assertThrows(IllegalStateException::class.java) { gate.exclusive { error("合成恢复失败") } }
        assertTrue(gate.locked)
        assertFalse(gate.valid(capture))
        assertFalse(gate.write { error("锁定后写入") })
        assertThrows(IllegalStateException::class.java) { gate.exclusive { fail() } }
    }
}
