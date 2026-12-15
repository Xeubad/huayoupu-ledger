package net.ankio.ledger.data

import org.junit.Assert.*
import org.junit.Test

class MigrationBalanceTest {
    @Test fun adjustedBalance() {
        assertEquals(80000L, syntheticPlan("full").accountPlans.singleOrNull()?.afterCents)
        assertFalse(syntheticPlan("partialPending").canApply)
        assertEquals(72000L, syntheticPlan("partialManual").accountPlans.single().afterCents)
        assertFalse(syntheticPlan("invalidate").canApply)
    }
    @Test fun existingDelta() {
        assertEquals(47000L, syntheticPlan("existing").accountPlans.singleOrNull()?.afterCents)
        assertEquals(53000L, syntheticPlan("refundBound").accountPlans.single().afterCents)
        assertEquals(0L, syntheticPlan("refundAgain").accountPlans.single().deltaCents)
    }
    @Test fun transferAtomic() {
        assertTrue(syntheticPlan("bothSides").canApply)
        assertFalse(syntheticPlan("oneSide").canApply)
        assertFalse(syntheticPlan("skipSide").canApply)
    }
    @Test fun allAccountExpectations() {
        for (case in MigrationFixtures.cases.rows("plan")) {
            val id = case.getString("id")
            val expected = case.getJSONObject("expect")
            val plan = syntheticPlan(id)
            fun account(name: String) = plan.accountPlans.single { it.uid == syntheticUid(name) }
            for (row in expected.rows("accounts")) {
                val entry = account(row.getString("uid"))
                assertEquals(id, row.getString("basis"), entry.basis)
                if (entry.basis == "SKIP") continue
                assertTrue(id, entry.confirmed)
                assertEquals(id, if (row.isNull("beforeCents")) null else row.getLong("beforeCents"), entry.beforeCents)
                assertEquals(id, row.getLong("afterCents"), entry.afterCents)
                if (row.has("deltaCents")) assertEquals(id, row.getLong("deltaCents"), entry.deltaCents)
            }
            expected.optJSONArray("needsConfirmation")?.let { names ->
                for (i in 0 until names.length()) assertFalse(id, account(names.getString(i)).confirmed)
            }
            expected.optJSONObject("unchangedCents")?.let { balances ->
                for (name in balances.keys()) assertEquals(id, balances.getLong(name), account(name).afterCents)
            }
        }
    }
}
