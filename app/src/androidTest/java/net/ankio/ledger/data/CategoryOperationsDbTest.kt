package net.ankio.ledger.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.core.Direction.EXPENSE
import net.ankio.ledger.core.Direction.INCOME
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class CategoryOperationsDbTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val name = "category-operations-${UUID.randomUUID()}"
    private val store = LedgerStore(context, "$name.db")
    private val db get() = store.writableDatabase
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val ops = CategoryOperations(store, prefs)
    private val channel = "default_category:demo"
    private val rename = """{"kind":"RENAME","sourceKey":{"direction":"EXPENSE","path":"自建"},"newName":"新名称"}"""

    @Before fun init() {
        store.addCategory(CustomCategory("自建", EXPENSE))
        store.addCategory(CustomCategory("自建", INCOME))
        store.addCategory(CustomCategory("隐藏", EXPENSE, "自建"))
        CategoryState.set(db, EXPENSE, "自建/隐藏", true)
        db.execSQL("INSERT INTO category_icons VALUES('EXPENSE','自建/隐藏','gift')")
        db.execSQL("INSERT INTO accounts(uid,name,description,amount,kind,type) VALUES('demo','合成账户','',88888,'cash','ASSET')")
        row("a", "自建")
        row("b", "自建/隐藏")
        row("c", "自建", "REVIEW")
        row("d", "自建")
        row("e", "自建", direction = "INCOME")
        db.execSQL("INSERT INTO record_deletions SELECT id,9223372036854775807 FROM records WHERE uid='d'")
        db.execSQL("UPDATE records SET refund_provider='demo',refund_original=1100,refund_amount=100 WHERE uid='a'")
        db.execSQL("""INSERT INTO capture_history(record_id,sequence,at,kind,amount,refunded,raw_text,refund_mode)
            SELECT id,1,1,'REFUND',1000,100,'原始证据','DEMO' FROM records WHERE uid='a'""")
        db.execSQL("""INSERT INTO merchant_choice([key],direction,path,source,seq,mode,forgotThrough,merchantName)
            VALUES('brand','EXPENSE','自建/隐藏','USER',9,'SET',7,'合成品牌')""")
        db.execSQL("INSERT INTO merchant_alias VALUES('shop','brand','EXPENSE',10)")
        db.execSQL("""INSERT INTO merchant_profiles(merchant_key,direction,merchant_name,category,source,updated_at)
            VALUES('brand','EXPENSE','合成品牌','自建/隐藏','USER',9)""")
        check(prefs.edit().putString(channel, "自建").commit())
    }

    private fun row(uid: String, path: String, state: String = "POSTED", direction: String = "EXPENSE") {
        db.execSQL("""INSERT INTO records(uid,source,origin,raw_text,received_at,amount,direction,merchant,category,
            occurred_at,reliable,time_explicit,state,reason,note,transaction_id)
            VALUES(?,'OCR','demo','原始证据',1,1000,?,'合成商户',?,1,1,1,?,'','',?)""", arrayOf(uid, direction, path, state, uid))
        db.execSQL("INSERT INTO record_origin VALUES(?,'OCR','LOCAL',1,4,'shop')", arrayOf(uid))
    }

    private fun snapshot(columns: String): List<String> = db.rawQuery("SELECT $columns", null).use { rows ->
        buildList {
            while (rows.moveToNext()) add((0 until rows.columnCount).joinToString("|") { rows.getString(it) ?: "NULL" })
        }
    }

    private fun evidence() = snapshot("uid,amount,raw_text,transaction_id,refund_provider,refund_amount,state,occurred_at FROM records ORDER BY uid") +
        snapshot("* FROM capture_history") + snapshot("* FROM record_deletions") + snapshot("* FROM accounts ORDER BY rowid")

    private fun confirm(preview: JSONObject, service: CategoryOperations = ops): JSONObject {
        assertTrue(preview.toString(), preview.getBoolean("ok"))
        val input = JSONObject().put("planId", preview.getJSONObject("data").getString("planId"))
            .put("expectedRev", preview.getString("rev"))
        return JSONObject(service.applyChange(input.toString()))
    }

    @Test fun restoreRejectsDifferentParentsAndAmbiguousNewPathsAtomically() {
        val tea = CustomCategory("茶点", EXPENSE, "餐饮")
        store.addCategory(tea)
        val before = store.customCategories()
        store.merge(emptyList(), categories = listOf(tea))
        val member = CustomCategory("会员", EXPENSE)
        for (categories in listOf(
            listOf(member, tea.copy(parent = "自建")),
            listOf(CustomCategory("家宴", EXPENSE, "餐饮"), CustomCategory("家宴", EXPENSE, "自建")),
            listOf(CustomCategory("通讯", EXPENSE, "会员"), member)
        )) {
            assertThrows(IllegalArgumentException::class.java) { store.merge(emptyList(), categories = categories) }
            assertEquals(before, store.customCategories())
        }
    }

    @Test fun legacyChildBlocksDeletionAndStructuralChange() {
        store.addCategory(CustomCategory("空组", EXPENSE))
        row("old", "空组/茶点")
        val deletion = JSONObject(ops.deleteBlockers("""{"direction":"EXPENSE","path":"空组"}"""))
        assertEquals("", deletion.getJSONObject("data").getString("planId"))
        row("old2", "自建/茶点")
        assertEquals("", JSONObject(ops.previewChange(rename)).getJSONObject("data").getString("planId"))
    }

    @Test fun occupiedTargetInvalidatesPendingPlan() {
        val plan = JSONObject(ops.previewChange(rename))
        row("late", "新名称/隐藏")
        assertEquals("STALE", confirm(plan).getString("code"))
        assertEquals("自建", prefs.getString(channel, null))
        db.execSQL("UPDATE records SET category='新名称/遗留' WHERE uid='late'")
        assertEquals("", JSONObject(ops.previewChange(rename)).getJSONObject("data").getString("planId"))
        db.execSQL("UPDATE records SET direction='INCOME' WHERE uid='late'")
        db.execSQL("UPDATE merchant_choice SET path='新名称'")
        assertEquals("", JSONObject(ops.previewChange(rename)).getJSONObject("data").getString("planId"))
    }

    @Test fun legacyAmbiguityRejectsDirectWrites() {
        store.addCategory(CustomCategory("会员", EXPENSE))
        db.execSQL("INSERT INTO custom_categories(name,direction,parent) VALUES('通讯','EXPENSE','会员')")
        assertThrows(IllegalArgumentException::class.java) { store.setCategoryDisabled(EXPENSE, "会员/通讯", true) }
        assertThrows(IllegalArgumentException::class.java) { store.editCategory(EXPENSE, "会员/通讯", null, "gift") }
        assertTrue(snapshot("path FROM category_icons WHERE path='会员/通讯'").isEmpty())
        assertTrue(snapshot("path FROM category_disabled WHERE path='会员/通讯'").isEmpty())
    }

    @Test fun fallbackLockIsDirectional() {
        for ((direction, path) in listOf(EXPENSE to "其他收益", INCOME to "其他支出")) {
            store.addCategory(CustomCategory(path, direction))
            store.setCategoryDisabled(direction, path, true)
            store.setCategoryDisabled(direction, path, false)
            val plan = JSONObject(ops.previewChange(rename.replace("EXPENSE", direction.name).replace("自建", path)))
            assertTrue(confirm(plan).getBoolean("ok"))
            val deletion = JSONObject(ops.deleteBlockers("""{"direction":"$direction","path":"新名称"}"""))
            assertTrue(confirm(deletion).getBoolean("ok"))
        }
    }

    @Test fun slashRootAndPrefixHaveSeparateRecordsStatisticsAndReports() {
        store.addCategory(CustomCategory("会员", EXPENSE))
        store.addCategory(CustomCategory("茶点", EXPENSE, "会员"))
        val day = "2026-12-14"
        val time = LocalDate.parse(day).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        listOf("会员", "会员/茶点", "会员/通讯", "会员/通讯/话费").forEachIndexed { i, path -> row("m$i", path) }
        db.execSQL("UPDATE records SET occurred_at=? WHERE uid LIKE 'm%'", arrayOf(time))
        val view = LedgerReadView(store)
        for ((path, ids) in mapOf("会员" to setOf("m0", "m1"), "会员/通讯" to setOf("m2", "m3"))) {
            val matching = view.records("2026-12", direction = "EXPENSE", category = path).getJSONArray("records")
            assertEquals(ids, (0 until matching.length()).map { matching.getJSONObject(it).getString("uid") }.toSet())
            val criteria = BillReport.Criteria(day, day, direction = "EXPENSE", category = path)
            assertEquals(ids, BillReports(store).generate(criteria).rows.map { it.uid }.toSet())
        }
        for (report in listOf(view.statistics(day, day, false, ""), view.summary("2026-12"))) {
            val groups = report.getJSONArray("categories")
            assertEquals(mapOf("会员" to 2, "会员/通讯" to 2), (0 until groups.length()).associate {
                val group = groups.getJSONObject(it)
                group.getString("name") to group.getInt("count")
            })
        }
        db.execSQL("INSERT INTO category_names(direction,path,name) VALUES ('EXPENSE','会员','合成别名')")
        val matching = view.records("2026-12", search = "合成别名").getJSONArray("records")
        assertEquals(setOf("m0", "m1"), (0 until matching.length()).map { matching.getJSONObject(it).getString("uid") }.toSet())
    }

    @Test fun renameAllReferencesAndReplayOnce() {
        val before = evidence()
        val origins = snapshot("* FROM record_origin ORDER BY recordUid")
        val plan = JSONObject(ops.previewChange(rename))
        val data = plan.getJSONObject("data")
        assertEquals(2, data.getJSONObject("countsByState").getInt("POSTED"))
        assertEquals(1, data.getJSONObject("countsByState").getInt("REVIEW"))
        assertEquals(1, data.getJSONObject("countsByState").getInt("TRASH"))
        for (ref in listOf("REFUND", "HISTORY", "UNDO", "MERCHANT", "CHOICE", "BRAND", "CHANNEL")) {
            assertEquals(1, data.getJSONObject("references").getInt(ref))
        }
        assertEquals("自建", prefs.getString(channel, null))
        assertTrue(snapshot("* FROM category_receipt").isEmpty())
        val result = confirm(plan)
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertEquals(result.getString("rev"), confirm(plan, CategoryOperations(store, prefs)).getString("rev"))
        assertEquals(1, snapshot("* FROM category_receipt").size)
        assertEquals(listOf("新名称", "新名称/隐藏", "新名称", "新名称", "自建"), snapshot("category FROM records ORDER BY uid"))
        assertEquals(listOf("新名称/隐藏|9|7"), snapshot("path,seq,forgotThrough FROM merchant_choice"))
        assertEquals(listOf("新名称/隐藏|USER|9"), snapshot("category,source,updated_at FROM merchant_profiles"))
        assertEquals("新名称", prefs.getString(channel, null))
        val child = store.tree(EXPENSE, true).findCategory("新名称/隐藏")!!
        assertTrue(child.ownDisabled)
        assertEquals("gift", child.icon)
        assertEquals(before, evidence())
        assertEquals(origins, snapshot("* FROM record_origin ORDER BY recordUid"))
    }

    @Test fun staleReferenceAndFailedReceiptRollbackBothStores() {
        val plan = JSONObject(ops.previewChange(rename))
        db.execSQL("UPDATE merchant_choice SET seq=15")
        assertEquals("STALE", confirm(plan).getString("code"))
        val fresh = JSONObject(ops.previewChange(rename))
        val before = snapshot("* FROM records ORDER BY uid")
        db.execSQL("CREATE TRIGGER reject_receipt BEFORE INSERT ON category_receipt BEGIN SELECT RAISE(ABORT,'demo'); END")
        assertFalse(confirm(fresh).getBoolean("ok"))
        assertEquals(before, snapshot("* FROM records ORDER BY uid"))
        assertEquals("自建", prefs.getString(channel, null))
        assertEquals(listOf("自建/隐藏"), snapshot("path FROM merchant_choice"))
        assertTrue(snapshot("* FROM category_receipt").isEmpty())
    }

    @Test fun transferDirectPostedOnlyAndDoNotLearn() {
        val before = evidence()
        val choice = snapshot("* FROM merchant_choice")
        val request = JSONObject("""{"fromKey":{"direction":"EXPENSE","path":"自建"},
            "toKey":{"direction":"EXPENSE","path":"餐饮"},"states":["POSTED"]}""")
        val plan = JSONObject(ops.previewBills(request.toString()))
        val item = plan.getJSONObject("data").getJSONArray("items").getJSONObject(0)
        assertEquals(1, item.getInt("count"))
        assertEquals("-1000", item.getString("amountCents"))
        val all = JSONObject(ops.previewBills(request.put("includeChildren", true).toString()))
        assertEquals(2, all.getJSONObject("data").getJSONObject("countsByState").getInt("POSTED"))
        assertTrue(confirm(plan).getBoolean("ok"))
        assertEquals("STALE", confirm(all).getString("code"))
        assertEquals(listOf("餐饮", "自建/隐藏", "自建", "自建", "自建"), snapshot("category FROM records ORDER BY uid"))
        assertEquals(listOf("a|OCR|MIGRATION"), snapshot("recordUid,originalSource,writeKind FROM record_origin WHERE eligible=0"))
        assertEquals(choice, snapshot("* FROM merchant_choice"))
        assertEquals(before, evidence())
    }

    @Test fun deleteChecksHiddenAndLateReferencesThenClearsOnlyExactPath() {
        val parent = JSONObject(ops.deleteBlockers("""{"direction":"EXPENSE","path":"自建"}"""))
        assertEquals(1, parent.getJSONObject("data").getJSONObject("blockers").getInt("子分类"))
        store.addCategory(CustomCategory("空白", EXPENSE, "会员/通讯"))
        val key = """{"direction":"EXPENSE","path":"会员/通讯/空白"}"""
        CategoryState.set(db, EXPENSE, "会员/通讯/空白", true)
        val plan = JSONObject(ops.deleteBlockers(key))
        row("late", "会员/通讯/空白")
        assertEquals("STALE", confirm(plan).getString("code"))
        db.execSQL("UPDATE records SET category='餐饮' WHERE uid='late'")
        assertTrue(confirm(JSONObject(ops.deleteBlockers(key))).getBoolean("ok"))
        assertNull(store.tree(EXPENSE, true).findCategory("会员/通讯/空白"))
        assertEquals(setOf("自建/隐藏"), CategoryState.disabled(db, EXPENSE))
        assertNotNull(store.tree(EXPENSE, true).findCategory("会员/通讯/话费"))
    }

    @Test fun legacyManualMerchantIdentitySurvivesBothKindsOfChange() {
        db.execSQL("UPDATE records SET source='MANUAL',manual_merchant=NULL,merchant=category WHERE uid='a'")
        db.execSQL("UPDATE records SET source='MANUAL',manual_merchant=NULL,merchant='新名称/隐藏' WHERE uid='b'")
        fun identity() = snapshot("uid,COALESCE(manual_merchant,TRIM(merchant)<>category) FROM records WHERE source='MANUAL' ORDER BY uid")
        val original = listOf("a|0", "b|1")
        assertEquals(original, identity())
        assertTrue(confirm(JSONObject(ops.previewChange(rename))).getBoolean("ok"))
        assertEquals(original, identity())
        db.execSQL("UPDATE records SET source='MANUAL',manual_merchant=NULL,merchant=category WHERE uid='a'")
        val bills = """{"fromKey":{"direction":"EXPENSE","path":"新名称"},"toKey":{"direction":"EXPENSE","path":"餐饮"}}"""
        assertTrue(confirm(JSONObject(ops.previewBills(bills))).getBoolean("ok"))
        assertEquals(original, identity())
    }

    @Test fun archiveKeepsOwnFlagsAndInvalidatesPriorPlansEvenAfterReenable() {
        store.addCategory(CustomCategory("正常", EXPENSE, "自建"))
        val plan = JSONObject(ops.previewChange(rename))
        store.setCategoryDisabled(EXPENSE, "自建", true)
        val child = store.tree(EXPENSE, true).findCategory("自建/正常")!!
        assertTrue(child.effectiveDisabled)
        assertFalse(child.ownDisabled)
        store.setCategoryDisabled(EXPENSE, "自建", false)
        assertEquals("STALE", confirm(plan).getString("code"))
        store.editCategory(EXPENSE, "自建/隐藏", null, "taxi")
        val enabled = store.tree(EXPENSE, true)
        assertFalse(enabled.findCategory("自建/正常")!!.effectiveDisabled)
        assertTrue(enabled.findCategory("自建/隐藏")!!.ownDisabled)
        assertEquals("taxi", enabled.findCategory("自建/隐藏")!!.icon)
        assertTrue(runCatching { store.setCategoryDisabled(EXPENSE, "其他支出", true) }.isFailure)
    }

    @Test fun moveLeafAcrossSlashParentPreservesBrandForgetAndUnlearnedRecords() {
        store.addCategory(CustomCategory("移动项", EXPENSE))
        store.editCategory(EXPENSE, "移动项", null, "gift")
        row("leaf", "移动项")
        db.execSQL("UPDATE record_origin SET eligible=0 WHERE recordUid='leaf'")
        val brand = requireNotNull(MerchantNames.key("合成品牌"))
        db.execSQL("UPDATE merchant_choice SET path='移动项',[key]=?", arrayOf(brand))
        db.execSQL("UPDATE merchant_alias SET brandKey=?", arrayOf(brand))
        db.execSQL("""INSERT INTO merchant_choice([key],direction,path,source,seq,mode,forgotThrough,merchantName)
            VALUES('forgot','EXPENSE','','USER',11,'FORGET',11,'已遗忘')""")
        val forgotten = snapshot("* FROM merchant_choice WHERE mode='FORGET'")
        val origins = snapshot("* FROM record_origin ORDER BY recordUid")
        fun preview(kind: String, path: String, parent: String?): JSONObject {
            fun key(name: String) = JSONObject().put("direction", "EXPENSE").put("path", name)
            val input = JSONObject().put("kind", kind).put("sourceKey", key(path))
                .put("targetParent", parent?.let { key(it) } ?: JSONObject.NULL)
            return JSONObject(ops.previewChange(input.toString()))
        }
        check(prefs.edit().putString(channel, "移动项").commit())
        val blocked = preview("DEMOTE", "移动项", "会员/通讯").getJSONObject("data")
        assertEquals("", blocked.getString("planId"))
        assertEquals(1, blocked.getJSONObject("blockers").length())
        check(prefs.edit().putString(channel, "自建").commit())
        fun move(kind: String, path: String, parent: String?, target: String) {
            val result = confirm(preview(kind, path, parent))
            assertTrue(result.toString(), result.getBoolean("ok"))
            val tree = store.tree(EXPENSE, true)
            assertNull(tree.findCategory(path))
            assertEquals("gift", tree.findCategory(target)!!.icon)
            assertEquals(target, MerchantAliases.resolve(db, "shop", EXPENSE)?.path)
            assertEquals(listOf(target), snapshot("category FROM records WHERE uid='leaf'"))
            assertEquals(listOf("9|7"), snapshot("seq,forgotThrough FROM merchant_choice WHERE mode='SET'"))
            assertEquals(listOf("10"), snapshot("confirmedSeq FROM merchant_alias"))
            assertEquals(forgotten, snapshot("* FROM merchant_choice WHERE mode='FORGET'"))
            assertEquals(origins, snapshot("* FROM record_origin ORDER BY recordUid"))
            assertFalse(MerchantKnowledge.hasDecision(db, "shop", EXPENSE))
        }
        move("DEMOTE", "移动项", "会员/通讯", "会员/通讯/移动项")
        move("REPARENT", "会员/通讯/移动项", "餐饮", "餐饮/移动项")
        move("PROMOTE", "餐饮/移动项", null, "移动项")
    }

    @Test fun recoveryUsesReceiptAndCanBeRepeated() {
        val journalKey = "category_change_journal"
        fun interrupt(id: String) {
            val journal = JSONObject().put("planId", id).put("before", JSONObject().put(channel, "自建"))
            check(prefs.edit().putString(journalKey, journal.toString()).putString(channel, "新名称").commit())
            CategoryOperations(store, prefs).recover()
            ops.recover()
            assertFalse(prefs.contains(journalKey))
        }
        interrupt("rolled-back")
        assertEquals("自建", prefs.getString(channel, null))
        val plan = JSONObject(ops.previewChange(rename))
        assertTrue(confirm(plan).getBoolean("ok"))
        interrupt(plan.getJSONObject("data").getString("planId"))
        assertEquals("新名称", prefs.getString(channel, null))
    }

    @Test fun migrationUsesLocalDatesRejectsEditedRowsAndSurvivesProfileRebuild() {
        val date = LocalDate.of(2026, 12, 14)
        val start = date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val end = date.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        row("last", "自建")
        row("next", "自建")
        db.execSQL("UPDATE records SET occurred_at=? WHERE uid='a'", arrayOf(start))
        db.execSQL("UPDATE records SET occurred_at=? WHERE uid='last'", arrayOf(end - 1))
        db.execSQL("UPDATE records SET occurred_at=? WHERE uid='next'", arrayOf(end))
        db.execSQL("UPDATE record_origin SET eligible=0 WHERE recordUid NOT IN ('a','last')")
        val input = """{"fromKey":{"direction":"EXPENSE","path":"自建"},"toKey":{"direction":"EXPENSE","path":"餐饮"},
            "fromDate":"$date","throughDate":"$date","states":["POSTED"]}"""
        val old = JSONObject(ops.previewBills(input))
        db.execSQL("UPDATE records SET edit_revision=edit_revision+1 WHERE uid='a'")
        assertEquals("STALE", confirm(old).getString("code"))
        assertTrue(confirm(JSONObject(ops.previewBills(input))).getBoolean("ok"))
        assertEquals(listOf("a", "last"), snapshot("uid FROM records WHERE category='餐饮' ORDER BY uid"))
        assertFalse(MerchantKnowledge.canLearn(db, "a", "shop", EXPENSE))
        assertEquals(0, MerchantProfiles.backfillFromRecords(db))
    }

    @Test fun upgradeFrom26PreservesDisabledAndForgottenRows() {
        SQLiteDatabase.create(null).use { old ->
            old.execSQL("CREATE TABLE records(uid TEXT,user_provider TEXT)")
            old.execSQL("CREATE TABLE category_disabled(direction TEXT,path TEXT,PRIMARY KEY(direction,path))")
            old.execSQL("INSERT INTO category_disabled VALUES('EXPENSE','交通')")
            old.execSQL("CREATE TABLE merchant_choice(mode TEXT,forgotThrough INTEGER)")
            old.execSQL("INSERT INTO merchant_choice VALUES('FORGET',42)")
            store.onUpgrade(old, 26, LedgerStore.DATABASE_VERSION)
            assertEquals(setOf("交通"), CategoryState.disabled(old, EXPENSE))
            old.rawQuery("SELECT forgotThrough FROM merchant_choice WHERE mode='FORGET'", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(42, it.getInt(0))
            }
            for (table in listOf("category_receipt", "category_generation", "category_order", "category_child_order")) {
                old.rawQuery("SELECT * FROM $table", null).use { assertFalse(it.moveToFirst()) }
            }
        }
    }

    @Test fun upgradeFrom27KeepsCategoryOrderAndCreatesEmptyMigrationTables() {
        SQLiteDatabase.create(null).use { old ->
            old.execSQL("CREATE TABLE records(uid TEXT,user_provider TEXT)")
            CategoryState.create(old)
            CategoryOperations.create(old)
            CategoryState.saveOrder(old, EXPENSE, listOf("交通", "餐饮"))
            CategoryState.set(old, EXPENSE, "交通", true)
            val revision = 42L
            old.execSQL("INSERT INTO category_generation(id,rev) VALUES(1,?)", arrayOf(revision))

            store.onUpgrade(old, 27, LedgerStore.DATABASE_VERSION)

            assertEquals(listOf("交通", "餐饮"), CategoryState.order(old, EXPENSE))
            assertEquals(setOf("交通"), CategoryState.disabled(old, EXPENSE))
            old.rawQuery("SELECT rev FROM category_generation WHERE id=1", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(revision, it.getLong(0))
            }
            for (table in listOf("migration_pending", "migration_receipts", "migration_entities")) {
                old.rawQuery("SELECT * FROM $table", null).use { assertFalse(it.moveToFirst()) }
            }
        }
    }

    @After fun close() {
        store.close()
        context.deleteDatabase("$name.db")
        context.deleteSharedPreferences(name)
    }
}
