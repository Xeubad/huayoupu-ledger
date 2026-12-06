package net.ankio.ledger.ocr

import net.ankio.ledger.core.ParsedBill

data class RecognitionResult(val rawText:String,val bill:ParsedBill?,val screenshot:ByteArray?=null,
    val iconRegion:MerchantIconRegion?=null,val merchantIcon:ByteArray?=null,
    val iconStatus:String="not_bill",val iconDetails:String="",val skipReason:String?=null,
    /** local / vision_ai / vision_ai_fallback；只用于诊断展示，不参与入账判定。 */
    val engine:String="local",
    /** 分类来源（memory/history/ai/local/fallback），仅用于结果页提示。 */
    val categorySource:String?=null)

/** In-process seam for cancellation/queue tests; the app always uses the bundled implementation. */
fun interface RecognitionBackend {
    suspend fun recognize(image:ByteArray,onPrepared:(ByteArray)->Unit,stillAllowed:()->Boolean,
        livePaymentAt:Long?,expenseOnly:Boolean,origin:String):RecognitionResult
}
