package net.ankio.ledger.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import net.ankio.ledger.core.Direction

/**
 * 商户 → 分类记忆。只在用户主动修改分类时写入；同一商户按最近一次覆盖。
 * 历史统计直接按 records.merchant 文本精确匹配，避免为归一化 key 做全表回填。
 */
object MerchantCategories {
    const val TABLE = "merchant_categories"
    const val SOURCE_USER = "user"
    const val HISTORY_LIMIT = 20

    fun create(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS $TABLE (
                merchant_key TEXT NOT NULL, direction TEXT NOT NULL, category TEXT NOT NULL,
                source TEXT NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(merchant_key, direction))"""
        )
    }

    fun category(db: SQLiteDatabase, merchantKey: String, direction: Direction): String? =
        db.rawQuery(
            "SELECT category FROM $TABLE WHERE merchant_key = ? AND direction = ?",
            arrayOf(merchantKey, direction.name),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }

    fun remember(
        db: SQLiteDatabase,
        merchantKey: String,
        direction: Direction,
        category: String,
        source: String = SOURCE_USER,
        updatedAt: Long = System.currentTimeMillis(),
    ) {
        // 主键冲突即覆盖，天然实现「最近一次为准」。
        db.insertWithOnConflict(
            TABLE, null,
            ContentValues().apply {
                put("merchant_key", merchantKey)
                put("direction", direction.name)
                put("category", category)
                put("source", source)
                put("updated_at", updatedAt)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    /** 最近若干笔已入账账单的商户分类频次，供 CategoryResolver 判断是否形成稳定习惯。 */
    fun history(
        db: SQLiteDatabase,
        merchant: String,
        direction: Direction,
        limit: Int = HISTORY_LIMIT,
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
