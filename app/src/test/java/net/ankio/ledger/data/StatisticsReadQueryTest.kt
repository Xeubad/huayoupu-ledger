package net.ankio.ledger.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StatisticsReadQueryTest {
    private fun request(drill: Any = JSONObject.NULL, cursor: Any = JSONObject.NULL) = JSONObject()
        .put("from", "2024-02-29").put("through", "2024-03-03").put("reimbursement", "required")
        .put("direction", "EXPENSE").put("drill", drill).put("cursor", cursor).put("expectedRevision", "123")

    @Test fun acceptsOpaqueKeysAndSignedLocalDateCursor() {
        val drill = JSONObject().put("type", "merchant").put("key", "text:合成_%'/店")
        // Date range also supports dates before 1970.
        val input = request(drill, JSONObject().put("occurredAt", -1L).put("id", 7))
            .put("from", "1969-12-31").put("through", "1970-01-01")
        val query = StatisticsReadQuery.parse(input)
        assertEquals("text:合成_%'/店", query.drill!!.key)
        assertEquals(-1L, query.cursor!!.occurredAt)
        assertEquals(7L, query.cursor!!.id)
        assertEquals("123", query.expectedRevision)
    }

    @Test fun rejectsUnknownDimensionsAndInvalidCursorValues() {
        for ((type, key) in listOf("unknown" to "x", "hour" to "24", "weekday" to "0", "amountBand" to "999")) {
            val drill = JSONObject().put("type", type).put("key", key)
            assertThrows(IllegalArgumentException::class.java) { StatisticsReadQuery.parse(request(drill)) }
        }
        for (id in listOf(0, -1, 1.5, "1", 9_007_199_254_740_992L)) {
            assertThrows(IllegalArgumentException::class.java) {
                StatisticsReadQuery.parse(request(cursor = JSONObject().put("occurredAt", 0L).put("id", id)))
            }
        }
    }

    @Test fun acceptsAllOrIndividualBillDirectionsAndRejectsTransfer() {
        for (direction in listOf("", "EXPENSE", "INCOME")) {
            assertEquals(direction, StatisticsReadQuery.parse(request().put("direction", direction)).direction)
        }
        assertThrows(IllegalArgumentException::class.java) {
            StatisticsReadQuery.parse(request().put("direction", "TRANSFER"))
        }
    }

    @Test fun invalidRevisionReturnsResetWithoutReadingDetails() {
        val query = StatisticsReadQuery.parse(request())
        var calls = 0
        val result = query.readVersioned({ "124" }) { calls++; JSONObject() }
        assertTrue(result.getBoolean("ok"))
        assertTrue(result.getBoolean("reset"))
        assertFalse(result.has("records"))
        assertEquals(0, calls)
    }

    @Test fun revisionChangeDuringReadDiscardsDetails() {
        val query = StatisticsReadQuery.parse(request())
        var revision = "123"
        val result = query.readVersioned({ revision }) {
            revision = "124"
            JSONObject().put("records", "synthetic")
        }
        assertTrue(result.getBoolean("reset"))
        assertFalse(result.has("records"))
    }
}
