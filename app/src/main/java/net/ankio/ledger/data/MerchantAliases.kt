package net.ankio.ledger.data

import android.database.sqlite.SQLiteDatabase
import net.ankio.ledger.core.Direction

internal data class AliasMatch(
    val aliasKey: String,
    val brandKey: String,
    val direction: Direction,
    val confirmedSeq: Long,
    val brandName: String,
    val path: String,
) {
    fun preference(key: String, side: Direction): MerchantPreference? {
        if (confirmedSeq <= 0 || aliasKey != key || direction != side || aliasKey == brandKey) return null
        if (MerchantNames.key(brandName) != brandKey || path.isBlank()) return null
        return MerchantPreference(key, side, path)
    }
}

internal fun canLink(alias: String, brand: String, branchIsBrand: Boolean, brandIsAlias: Boolean) =
    alias != brand && !branchIsBrand && !brandIsAlias

internal object MerchantAliases {
    fun create(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS merchant_alias(aliasKey TEXT NOT NULL,brandKey TEXT NOT NULL,
            direction TEXT NOT NULL,confirmedSeq INTEGER NOT NULL CHECK(confirmedSeq>0),
            PRIMARY KEY(aliasKey,direction),CHECK(aliasKey<>brandKey))""")
        db.execSQL("CREATE INDEX IF NOT EXISTS alias_brand ON merchant_alias(brandKey,direction)")
    }

    fun resolve(db: SQLiteDatabase, key: String, direction: Direction): AliasMatch? =
        db.rawQuery("""SELECT a.brandKey,a.confirmedSeq,b.merchantName,b.path FROM merchant_alias a
            JOIN merchant_choice b ON b.[key]=a.brandKey AND b.direction=a.direction AND b.mode='SET'
            LEFT JOIN merchant_choice c ON c.[key]=a.aliasKey AND c.direction=a.direction
            WHERE a.aliasKey=? AND a.direction=? AND COALESCE(c.mode,'')<>'FORGET'""",
            arrayOf(key, direction.name)).use { c ->
            if (!c.moveToFirst()) return null
            AliasMatch(key, c.getString(0), direction, c.getLong(1), c.getString(2), c.getString(3))
                .takeIf { it.preference(key, direction) != null }
        }

    fun link(db: SQLiteDatabase, key: String, brand: String, direction: Direction) {
        val side = direction.name
        db.rawQuery("""SELECT EXISTS(SELECT 1 FROM merchant_alias WHERE brandKey=? AND direction=?),
            EXISTS(SELECT 1 FROM merchant_alias WHERE aliasKey IN (?,?) AND direction=?)""",
            arrayOf(key, side, key, brand, side)).use { c ->
            check(c.moveToFirst())
            require(canLink(key, brand, c.getInt(0) != 0, c.getInt(1) != 0)) { "请先解除已有关系，不能重复、循环或多级关联" }
        }
        db.execSQL("INSERT INTO merchant_alias VALUES(?,?,?,?)", arrayOf(key, brand, side, MerchantChoiceStore.nextSequence(db)))
    }

    fun unlink(db: SQLiteDatabase, key: String, brand: String, direction: Direction) {
        require(db.delete("merchant_alias", "aliasKey=? AND brandKey=? AND direction=?",
            arrayOf(key, brand, direction.name)) == 1) { "关联已变更" }
        MerchantChoiceStore.nextSequence(db)
    }
}
