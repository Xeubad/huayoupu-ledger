package net.ankio.ledger.data

internal enum class WriteKind { LOCAL, MERGE, CSV, ZIP, MIGRATION, LEGACY }

internal data class Evidence(val writeKind: WriteKind, val eligible: Boolean, val seq: Long)

internal fun eligible(row: Evidence, forgotThrough: Long): Boolean =
    row.writeKind == WriteKind.LOCAL && row.eligible && row.seq > forgotThrough && row.seq > 0

internal fun android.database.Cursor.eligibleEvidence(): Boolean {
    val kind = WriteKind.entries.firstOrNull { it.name == getString(0) } ?: return false
    return eligible(Evidence(kind, getInt(1) == 1, getLong(2)), getLong(3))
}
