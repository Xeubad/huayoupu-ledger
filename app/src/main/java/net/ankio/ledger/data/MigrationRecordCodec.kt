package net.ankio.ledger.data

import android.content.ContentValues
import android.database.Cursor
import net.ankio.ledger.core.*
import org.json.JSONArray
import org.json.JSONObject

// 按已校验的原始路径往返，迁移期间不运行自动分类或商户学习。
internal object MigrationRecordCodec {
    fun values(r: LedgerRecord) = ContentValues().apply {
        put("uid", r.uid); put("source", r.capture.source.name); put("origin", r.capture.origin)
        put("raw_text", r.capture.text); put("received_at", r.capture.receivedAt)
        put("amount", r.bill.amountCents); put("direction", r.bill.direction?.name)
        put("merchant", r.bill.merchant); put("category", r.bill.category)
        put("occurred_at", r.bill.occurredAt); put("transaction_id", r.bill.transactionId)
        put("reliable", if (r.bill.reliable) 1 else 0); put("time_explicit", if (r.bill.timeExplicit) 1 else 0)
        put("state", r.state.name); put("reason", r.reason); put("duplicate_id", r.duplicateId)
        put("note", r.note);put("tags",BillTags.toStorage(r.tags))
        put("requires_reimbursement",if(r.requiresReimbursement)1 else 0)
        put("user_provider",r.userProvider)
        put("account_uid",r.accountUid);put("account_effect",r.accountEffect)
        put("transaction_identities",TransactionIdentities.encode(r.identities))
        put("refund_provider", r.bill.refund?.provider);put("refund_original", r.bill.refund?.originalAmountCents)
        put("refund_amount", r.bill.refund?.refundedCents);put("refund_mode",r.bill.refund?.mode);put("refund_id",r.bill.refund?.refundId)
    }

    fun read(c: Cursor): LedgerRecord {
        fun text(key: String) = c.getString(c.getColumnIndexOrThrow(key))
        fun number(key: String) = c.getLong(c.getColumnIndexOrThrow(key))
        fun optionalNumber(key: String): Long? = c.getColumnIndexOrThrow(key).let { if (c.isNull(it)) null else c.getLong(it) }
        fun optionalText(key: String): String? = c.getColumnIndexOrThrow(key).let { if (c.isNull(it)) null else c.getString(it) }
        return LedgerRecord(number("id"), text("uid"), Capture(Source.valueOf(text("source")),
            text("origin"), text("raw_text"), number("received_at")),
            ParsedBill(optionalNumber("amount"), optionalText("direction")?.let(Direction::valueOf),
                text("merchant"), text("category"), number("occurred_at"), optionalText("transaction_id"),
                number("reliable") == 1L, text("reason"), number("time_explicit") == 1L,
                optionalText("refund_provider")?.let { RefundInfo(it,number("refund_original"),number("refund_amount"),text("refund_mode"),optionalText("refund_id")) }),
            RecordState.valueOf(text("state")), text("reason"), optionalNumber("duplicate_id"), text("note"),
            TransactionIdentities.decode(text("transaction_identities")),BillTags.fromStorage(text("tags")),number("requires_reimbursement")==1L,if(c.getColumnIndex("account_uid")>=0)optionalText("account_uid") else null,if(c.getColumnIndex("account_effect")>=0)number("account_effect") else 0,
            if(c.getColumnIndex("user_provider")>=0)optionalText("user_provider") else null).also { record ->
            if (c.getColumnIndex("edit_revision") >= 0) record.revision = number("edit_revision")
            if (c.getColumnIndex("manual_merchant") >= 0) {
                optionalNumber("manual_merchant")?.let { record.manualMerchantEligible = it == 1L }
            }
        }
    }
    // ChannelSettings 构造时会清理偏好。只读快照仅编码账单，不构造采集配置。
    fun encode(records: List<LedgerRecord>): JSONArray {
        val array = JSONArray()
        records.forEach { r -> array.put(JSONObject().apply {
            put("uid", r.uid); put("source", r.capture.source.name); put("origin", r.capture.origin)
            put("text", r.capture.text); put("receivedAt", r.capture.receivedAt)
            put("amount", r.bill.amountCents ?: JSONObject.NULL)
            put("direction", r.bill.direction?.name ?: JSONObject.NULL)
            put("merchant", r.bill.merchant); put("category", r.bill.category)
            put("occurredAt", r.bill.occurredAt); put("transactionId", r.bill.transactionId ?: JSONObject.NULL)
            put("reliable", r.bill.reliable); put("timeExplicit", r.bill.timeExplicit)
            put("state", r.state.name); put("reason", r.reason)
            put("note", r.note);put("tags",JSONArray(BillTags.encode(r.tags)));put("requiresReimbursement",r.requiresReimbursement)
            if(r.userProvider!=null)put("userProvider",r.userProvider)
            put("identities",JSONArray(TransactionIdentities.encode(r.identities)))
            put("accountUid",r.accountUid ?: JSONObject.NULL);put("accountEffect",r.accountEffect)
            r.bill.refund?.let { refund -> put("refund",JSONObject().put("provider",refund.provider)
                .put("originalAmountCents",refund.originalAmountCents).put("refundedCents",refund.refundedCents)
                .put("mode",refund.mode).put("refundId",refund.refundId?:JSONObject.NULL)) }
        }) }
        return array
    }
}
