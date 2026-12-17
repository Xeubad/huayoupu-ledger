package net.ankio.ledger.data

import net.ankio.ledger.core.isTrustedMerchant
import org.junit.Assert.*
import org.junit.Test

class MerchantEligibilityTest {
    @Test fun onlyTrustedNamesReceiveKeys() {
        for (name in listOf("", "  ", "null", "支付宝扣款", "支付　宝 扣款", "支付宝支出", "未填写商户", "附近门店>")) {
            assertFalse(name, isTrustedMerchant(name))
            assertNull(name, MerchantNames.key(name))
        }
        val name = "合成支付宝扣款服务店"
        assertTrue(isTrustedMerchant(name))
        assertNotNull(MerchantNames.key(name))
        assertEquals(MerchantNames.key("ＡＢＣ  东门店"), MerchantNames.key("abc 东门店"))
        assertNotEquals(MerchantNames.key("abc 东门店"), MerchantNames.key("abc 西门店"))
    }

    @Test fun unchangedEditedMerchantKeepsOriginalText() {
        // 旧版迁移的空商户、带首尾空白的商户只改备注时不得被改写。
        assertEquals("", MerchantNames.edited("", ""))
        assertEquals(" ", MerchantNames.edited(" ", " "))
        assertEquals(" 合成咖啡店 ", MerchantNames.edited(" 合成咖啡店 ", " 合成咖啡店 "))
        assertEquals("合成咖啡店", MerchantNames.edited(" 合成咖啡店 ", "合成咖啡店"))
        assertEquals("未填写商户", MerchantNames.edited("", " "))
        assertEquals("未填写商户", MerchantNames.edited(null, "  "))
        assertEquals("新商户", MerchantNames.edited("旧名", " 新商户 "))
    }
}
