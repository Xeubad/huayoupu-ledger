package net.ankio.ledger.data

import net.ankio.ledger.core.isTrustedMerchant
import java.text.Normalizer
import java.util.Locale
import java.security.MessageDigest

/**
 * Conservative exact-name sharing: keep branch names, punctuation and significant word spaces.
 * 只做全半角归一、空白折叠和大小写归一；不削尾部括号备注或「分店/门店」后缀，
 * 因为「咖啡(东门店)」和「咖啡(西门店)」是不同商户，削掉会串图标、串知识库分类。
 */
object MerchantNames {
    private val whitespace = Regex("[\\s\\p{Z}]+")

    fun key(name: String): String? = whitespace.replace(Normalizer.normalize(name, Normalizer.Form.NFKC), " ")
        .trim().lowercase(Locale.ROOT).takeIf(::isTrustedMerchant)?.let { normalized ->
            MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
        }

    /**
     * 编辑账单时的商户名：原值一字不改（含旧版空商户）时保留原文，不改写成兜底名或按首尾空白裁剪；
     * 只有改过商户名或新记账才归一并要求非空兜底。
     */
    fun edited(original: String?, input: String): String = when {
        original != null && original == input -> original
        else -> input.trim().ifBlank { "未填写商户" }
    }
}
