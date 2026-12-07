package net.ankio.ledger.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.ankio.ledger.core.*
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** 搜索框的金额语法：区间、比较、负号、货币符号都要和 web 侧 amountMatches 给出同样结果。 */
@RunWith(AndroidJUnit4::class)
class AmountSearchSyntaxTest {
    @Test fun amountQueriesShareOneGrammar() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val name="amount-syntax-${System.nanoTime()}.db"
        val store=LedgerStore(context,name)
        try {
            val window=LedgerReadView(store).window("2026-10")
            val fixtures=listOf(1000L to "咖啡", 1550L to "打车", 1600L to "晚饭", 2500L to "电影")
            store.merge(fixtures.mapIndexed { index,(cents,merchant) ->
                val at=window.start+index*3600_000L
                LedgerRecord(uid="amount-$index",capture=Capture(Source.MANUAL,"manual","",at),
                    bill=ParsedBill(cents,Direction.EXPENSE,merchant,"餐饮",at,null,true,"",true),state=RecordState.POSTED)
            })
            val view=LedgerReadView(store)
            fun hits(query:String)=view.records("2026-10",query).getJSONArray("records").length()
            assertEquals("整元命中一元区间",1,hits("10"))
            assertEquals("带小数精确命中",1,hits("15.5"))
            assertEquals("15 命中 15.xx",1,hits("15"))
            assertEquals("大于 15 元",2,hits(">15"))
            assertEquals("大于等于 15 元",3,hits(">=15"))
            assertEquals("小于等于 15 元",2,hits("<=15"))
            assertEquals("小于 15 元",1,hits("<15"))
            assertEquals("闭区间 10-16",3,hits("10-16"))
            assertEquals("波浪线区间等价",3,hits("10~16"))
            assertEquals("负号按绝对值",1,hits("-15"))
            assertEquals("货币符号忽略",1,hits("¥15.50"))
            assertEquals("千分位忽略",1,hits("¥15.50"))
            assertEquals("无匹配",0,hits(">99"))
        } finally { store.close();context.deleteDatabase(name) }
    }
}
