package net.ankio.ledger.data

import java.text.Normalizer
import java.util.Locale
import java.security.MessageDigest

/** Conservative exact-name sharing: keep branch names, punctuation and significant word spaces. */
object MerchantNames {
    private val whitespace = Regex("[\\s\\p{Z}]+")
    /** 尾部括号补充说明和门店级后缀，属于同一商户的常见 OCR 差异，归一并入同一档。 */
    private val trailingNote = Regex("[（(][^（()）]{1,20}[)）]$")
    private val trailingStore = Regex("(旗舰店|专卖店|分店|门店)$")
    private val generic = setOf("", "未知", "其他", "未知商户", "未知商家", "未填写商户", "未填写商家",
        "商家", "商户", "收款方", "付款方", "微信支付", "支付宝", "支付宝支出", "支付宝收入", "微信支出", "微信收入", "淘宝支出", "支出记账", "收入记账", "微信用户", "用户")

    /** 只削掉确定的冗余：尾部括号备注、旗舰店/专卖店/分店/门店；不动裸「店」，避免把「饭店」削成「饭」。 */
    private fun canonical(name: String): String = name.trim()
        .replace(trailingNote, "")
        .replace(trailingStore, "")
        .trim()

    fun key(name: String): String? = whitespace.replace(Normalizer.normalize(canonical(name), Normalizer.Form.NFKC), " ")
        .trim().lowercase(Locale.ROOT).takeUnless { it in generic || net.ankio.ledger.core.LocalOcrBillParser.isMerchantInterfaceText(it) }?.let { normalized ->
            MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
        }
}
