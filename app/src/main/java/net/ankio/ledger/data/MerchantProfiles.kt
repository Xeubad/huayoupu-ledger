package net.ankio.ledger.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import net.ankio.ledger.core.Direction

/** 单个商户的记账档案；只存记账需要的字段，不存原始截图或自由文本。 */
data class MerchantProfile(
    val merchantKey: String,
    val direction: Direction,
    val merchantName: String,
    val category: String,
    val tags: List<String> = emptyList(),
    val note: String = "",
    val source: String = MerchantProfiles.SOURCE_USER,
    val updatedAt: Long = 0,
)

/**
 * 商户知识库：分类、标签、备注等按商户归档，供识别决策和提示词参考。
 * 用户改分类或确认入账时写 user 档案；自动入账补写 auto 档案作为低权重先验，不覆盖用户档案。
 */
object MerchantProfiles {
    const val TABLE = "merchant_profiles"
    const val SOURCE_USER = "user"
    const val SOURCE_AUTO = "auto"
    const val RECENT_LIMIT = 20

    fun create(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS $TABLE (
                merchant_key TEXT NOT NULL, direction TEXT NOT NULL, merchant_name TEXT NOT NULL,
                category TEXT NOT NULL, tags TEXT NOT NULL DEFAULT '', note TEXT NOT NULL DEFAULT '',
                source TEXT NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(merchant_key, direction))"""
        )
    }

    /** v20：把 v19 的分类记忆搬进档案表，旧表用完即删。 */
    fun migrateFromCategories(db: SQLiteDatabase) {
        create(db)
        if (!tableExists(db, "merchant_categories")) return
        db.execSQL(
            """INSERT OR IGNORE INTO $TABLE(merchant_key, direction, merchant_name, category, source, updated_at)
               SELECT merchant_key, direction, '', category, source, updated_at FROM merchant_categories"""
        )
        db.execSQL("DROP TABLE merchant_categories")
    }

    private fun tableExists(db: SQLiteDatabase, name: String): Boolean =
        db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name = ?", arrayOf(name))
            .use { it.moveToFirst() }

    fun get(db: SQLiteDatabase, merchantKey: String, direction: Direction): MerchantProfile? =
        db.rawQuery(
            "SELECT merchant_name, category, tags, note, source, updated_at FROM $TABLE WHERE merchant_key = ? AND direction = ?",
            arrayOf(merchantKey, direction.name),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            MerchantProfile(
                merchantKey = merchantKey,
                direction = direction,
                merchantName = cursor.getString(0),
                category = cursor.getString(1),
                // 损坏的标签不影响档案本身，按空列表处理。
                tags = runCatching { BillTags.fromStorage(cursor.getString(2)) }.getOrDefault(emptyList()),
                note = cursor.getString(3),
                source = cursor.getString(4),
                updatedAt = cursor.getLong(5),
            )
        }

    fun upsert(db: SQLiteDatabase, profile: MerchantProfile) {
        db.insertWithOnConflict(
            TABLE, null,
            ContentValues().apply {
                put("merchant_key", profile.merchantKey)
                put("direction", profile.direction.name)
                put("merchant_name", profile.merchantName)
                put("category", profile.category)
                put("tags", BillTags.toStorage(profile.tags))
                put("note", profile.note)
                put("source", profile.source)
                put("updated_at", profile.updatedAt)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    /**
     * 自动入账学到的分类：只写低权重 auto 档案，已有用户档案绝不覆盖。
     * 兜底分类不写入，避免「其他支出」把后续识别固定住。
     */
    fun learn(
        db: SQLiteDatabase,
        merchant: String,
        direction: Direction,
        category: String,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val name = merchant.trim()
        if (name.isEmpty() || CategoryResolver.isFallback(category)) return false
        val key = MerchantNames.key(name) ?: return false
        val existing = get(db, key, direction)
        if (existing?.source == SOURCE_USER) return false
        upsert(
            db,
            MerchantProfile(
                merchantKey = key,
                direction = direction,
                merchantName = existing?.merchantName?.ifBlank { name } ?: name,
                category = category,
                tags = existing?.tags.orEmpty(),
                note = existing?.note.orEmpty(),
                source = SOURCE_AUTO,
                updatedAt = now,
            ),
        )
        return true
    }

    /**
     * 一次性回填：从已入账账单聚合出缺失的 auto 档案；已有档案一律不动。
     * 每个商户按出现次数最高的分类取一条，兜底分类跳过。
     */
    fun backfillFromRecords(db: SQLiteDatabase): Int {
        val rows = db.rawQuery(
            """SELECT merchant, direction, category, COUNT(*) AS n FROM records
               WHERE state = 'POSTED' AND merchant <> '' AND category <> ''
               GROUP BY merchant, direction, category
               ORDER BY merchant, direction, n DESC""",
            null,
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(Triple(cursor.getString(0), cursor.getString(1), cursor.getString(2)))
            }
        }
        var added = 0
        db.beginTransaction()
        try {
            val seen = mutableSetOf<String>()
            rows.forEach { (merchant, rawDirection, category) ->
                val direction = Direction.entries.firstOrNull { it.name == rawDirection } ?: return@forEach
                val key = MerchantNames.key(merchant) ?: return@forEach
                // 同一商户第一行即最高频分类；命中过就跳过后续分类。
                if (!seen.add(key + "/" + direction.name)) return@forEach
                if (CategoryResolver.isFallback(category)) return@forEach
                if (get(db, key, direction) != null) return@forEach
                upsert(db, MerchantProfile(key, direction, merchant, category, source = SOURCE_AUTO))
                added++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return added
    }

    /** 恢复备份时写入：本地已有的商户保持原样，只补缺失的，避免旧备份覆盖新习惯。 */
    fun mergeMissing(db: SQLiteDatabase, profiles: List<MerchantProfile>): Int {
        var added = 0
        db.beginTransaction()
        try {
            profiles.forEach { profile ->
                if (get(db, profile.merchantKey, profile.direction) != null) return@forEach
                upsert(db, profile)
                added++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return added
    }

    /** 最近更新的档案，供识别时注入提示词；用户确认过的档案优先于自动学习，当前商户由调用方另外查找。 */
    fun recent(db: SQLiteDatabase, direction: Direction, limit: Int = RECENT_LIMIT): List<MerchantProfile> =
        db.rawQuery(
            "SELECT merchant_key, merchant_name, category, tags, note, source, updated_at FROM $TABLE " +
                "WHERE direction = ? ORDER BY (source = '" + SOURCE_USER + "') DESC, updated_at DESC LIMIT ?",
            arrayOf(direction.name, limit.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        MerchantProfile(
                            merchantKey = cursor.getString(0),
                            direction = direction,
                            merchantName = cursor.getString(1),
                            category = cursor.getString(2),
                            tags = runCatching { BillTags.fromStorage(cursor.getString(3)) }.getOrDefault(emptyList()),
                            note = cursor.getString(4),
                            source = cursor.getString(5),
                            updatedAt = cursor.getLong(6),
                        )
                    )
                }
            }
        }

    fun delete(db: SQLiteDatabase, merchantKey: String, direction: Direction): Boolean =
        db.delete(TABLE, "merchant_key = ? AND direction = ?", arrayOf(merchantKey, direction.name)) > 0

    /** 最近若干笔已入账账单的商户分类频次，供 CategoryResolver 判断是否形成稳定习惯。 */
    fun history(
        db: SQLiteDatabase,
        merchant: String,
        direction: Direction,
        limit: Int = 20,
    ): Map<String, Int> = db.rawQuery(
        """SELECT category, COUNT(*) FROM (
             SELECT category FROM records
             WHERE merchant = ? AND direction = ? AND state = 'POSTED' AND category <> ''
             ORDER BY occurred_at DESC LIMIT ?
           ) GROUP BY category""",
        arrayOf(merchant, direction.name, limit.toString()),
    ).use { cursor ->
        buildMap { while (cursor.moveToNext()) put(cursor.getString(0), cursor.getInt(1)) }
    }
}
