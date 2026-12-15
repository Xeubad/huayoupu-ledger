package net.ankio.ledger.data

import net.ankio.ledger.core.*
import org.junit.Assert.*
import org.junit.Test

class PaymentIdentityTest {
    private val bill = ParsedBill(10000, Direction.EXPENSE, "微信支付", "其他", 1L, "ORDER-001", true, "")

    @Test fun paymentOcrAndImportedImageShareOnlyTheSameIssuer() {
        for ((app, label) in listOf(PaymentApps.WECHAT to "微信支付", PaymentApps.ALIPAY to "支付宝")) {
            val image = Capture(Source.IMAGE, "image", label, 1L)
            val issuer = TransactionIdentities.from(image, bill).single()
            for (prefix in listOf("shake", "payment_auto")) {
                val ocr = Capture(Source.OCR, "$prefix:$app", "合成付款页面", 1L)
                assertEquals(listOf(issuer), TransactionIdentities.from(ocr, bill))
                assertFalse(issuer in TransactionIdentities.from(ocr.copy(origin = "$prefix:$app.extra"), bill))
                assertFalse(issuer in TransactionIdentities.from(ocr.copy(origin = "other:$app"), bill))
                assertTrue(TransactionIdentities.from(ocr, bill.copy(transactionId = null)).isEmpty())
                assertTrue(TransactionIdentities.from(ocr.copy(text = "商户订单号 ORDER-001"), bill).isEmpty())
            }
        }
    }
}
