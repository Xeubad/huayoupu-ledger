package net.ankio.ledger

import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.data.LedgerAccount
import net.ankio.ledger.ui.LedgerWebBridge
import net.ankio.ledger.ui.MainActivity
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AccountEditConcurrencyTest {
    @Test fun expenseDuringEditPreservesPostingAndRejectsStaleCorrection() {
        val app = ApplicationProvider.getApplicationContext<LedgerApp>()
        requireDeviceQaTarget(app)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var bridge: LedgerWebBridge
            scenario.onActivity { bridge = LedgerWebBridge(it) }
            synchronized(app.store) {
                val db = app.store.writableDatabase
                db.beginTransaction()
                try {
                    val suffix = UUID.randomUUID().toString().take(8)
                    val account = app.store.saveAccount(LedgerAccount(name = "钱包$suffix", amountCents = 10000))
                    val edit = JSONObject().put("id", account.id).put("uid", account.uid)
                        .put("kind", account.kind).put("type", account.type.name).put("name", "日常$suffix")
                        .put("expectedAmountCents", account.amountCents).put("amount", "100.00")
                    val expense = JSONObject().put("id", 0).put("amount", "20").put("direction", "EXPENSE")
                        .put("merchant", "合成商店$suffix").put("category", "餐饮").put("note", "")
                        .put("occurredAt", System.currentTimeMillis()).put("accountUid", account.uid)
                        .put("confirmDuplicate", false)
                    val posted = JSONObject(bridge.save(expense.toString()))
                    assertTrue(posted.toString(), posted.getBoolean("ok"))
                    fun current() = requireNotNull(app.store.getAccount(account.id))
                    assertEquals(8000L, current().amountCents)
                    assertTrue(JSONObject(bridge.saveAccount(edit.toString())).getBoolean("ok"))
                    assertEquals("日常$suffix", current().name)
                    assertEquals(8000L, current().amountCents)

                    edit.put("amount", "125.01").put("name", "备用$suffix")
                    val conflict = JSONObject(bridge.saveAccount(edit.toString()))
                    assertFalse(conflict.getBoolean("ok"))
                    assertTrue(conflict.getBoolean("balanceConflict"))
                    assertEquals("日常$suffix", current().name)
                    assertEquals(8000L, current().amountCents)

                    edit.put("expectedAmountCents", 8000)
                    assertTrue(JSONObject(bridge.saveAccount(edit.toString())).getBoolean("ok"))
                    assertEquals(12501L, current().amountCents)
                    assertEquals(2000L, app.store.get(posted.getLong("id"))!!.bill.amountCents!!)
                } finally {
                    // 外层事务仅用于隔离合成账单和账户，结束时整体回滚。
                    db.endTransaction()
                }
            }
        }
    }
}
