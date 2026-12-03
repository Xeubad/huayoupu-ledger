package net.ankio.ledger

import android.graphics.BitmapFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.IngestResult
import net.ankio.ledger.data.MerchantNames
import net.ankio.ledger.data.MerchantProfile
import net.ankio.ledger.data.MerchantProfiles
import net.ankio.ledger.ocr.LocalRecognitionClient
import net.ankio.ledger.ocr.VisionAiSettings
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * 真实云端知识库探针：冷启动 → 写入档案 → 命中 → 改分类学习 → 删除档案失效。
 * 每轮都走完整识别链路（本地 OCR + 视觉 AI + 分类决策），结果落 probe-output.txt。
 *
 * 运行前需把 4 张订单截图推到 /sdcard/Android/data/net.ankio.ledger/files/：
 * kb-pushu.png、kb-manner.png、kb-didi.png、kb-meituan.png，并保证本机 AI 代理可用。
 */
@RunWith(AndroidJUnit4::class)
class MerchantKnowledgeRealProbe {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = ApplicationProvider.getApplicationContext<LedgerApp>()
    private val dir by lazy { context.getExternalFilesDir(null)!! }
    private val log = StringBuilder()
    private val createdKeys = mutableListOf<Pair<String, Direction>>()
    private val createdRecords = mutableListOf<Long>()

    private fun line(text: String) {
        log.appendLine(text)
    }

    /** 四张合成订单页。 */
    private val shots = listOf("kb-pushu.png", "kb-manner.png", "kb-didi.png", "kb-meituan.png")

    /** 本轮会写档案的商户名，开跑前先清掉旧档案，保证冷启动干净。 */
    private val expectedMerchants = listOf(
        "朴大叔拌饭（望京店）", "星巴克咖啡（朝阳大悦城店）", "滴滴出行", "黄焖鸡米饭·张亮麻辣烫",
    )

    @Test
    fun run() = runBlocking {
        // 真实云端：本机代理，模型用当前默认。
        VisionAiSettings(context).save(true, true, "custom", "http://10.0.2.2:3425/v1", "auto/deepseek-v4.1-flash", 1, "magpie")
        expectedMerchants.mapNotNull(MerchantNames::key)
            .forEach { app.store.deleteMerchantProfile(it, Direction.EXPENSE) }
        try {
            val local = LocalRecognitionClient(context)
            val merchants = mutableMapOf<String, String>()
            // 阶段 0：先拿本地 OCR 的商户名，档案必须用这个名字做键。
            for (name in shots) {
                val bill = local.recognizePrepared(prepared(name), origin = "image").bill
                merchants[name] = bill?.merchant.orEmpty()
                line("LOCAL $name merchant=${bill?.merchant} amount=${bill?.amountCents} category=${bill?.category}")
            }
            // 阶段 1：没有任何档案时的冷启动结果，作为对照。
            val cold = shots.associateWith { recognize(it) }
            cold.forEach { (name, result) ->
                line("COLD $name merchant=${result.bill?.merchant} amount=${result.bill?.amountCents} " +
                    "category=${result.bill?.category} source=${result.categorySource} engine=${result.engine}")
            }
            // 阶段 2：写入档案。星巴克故意给一个反直觉分类，用来证明记忆优先于模型判断。
            // 档案名取合并后的商户名（本地 OCR 在合成页面上只读到「微信支付」这类应用名）。
            fun mergedMerchant(name: String) = cold.getValue(name).bill?.merchant.orEmpty()
            seed(mergedMerchant("kb-pushu.png"), "餐饮/日常用餐")
            seed(mergedMerchant("kb-manner.png"), "购物/生活用品")
            seed(mergedMerchant("kb-didi.png"), "交通/打车租车")
            line("SEEDED count=${createdKeys.size}")

            // 阶段 3：命中档案，三家应走 memory；黄焖鸡没有档案，应走 ai。
            val warm = shots.associateWith { recognize(it) }
            warm.forEach { (name, result) ->
                line("WARM $name merchant=${result.bill?.merchant} category=${result.bill?.category} source=${result.categorySource}")
            }
            // 阶段 4：用户改一次分类就学习。用黄焖鸡的账单改到烧烤，再识别应命中记忆。
            val control = warm.getValue("kb-meituan.png").bill ?: error("对照账单为空，无法验证学习")
            val capture = Capture(Source.IMAGE, "test", "真实探针", System.currentTimeMillis())
            // 每次运行换交易号，避免重复账单被跳过。
            val draft = control.copy(transactionId = "PROBE-${UUID.randomUUID()}")
            val saved = app.store.ingest(capture, draft, defaultCategory = "其他支出") as? IngestResult.Saved
            line("INGEST control=${saved?.record?.state} category=${saved?.record?.bill?.category}")
            if (saved != null) {
                createdRecords += saved.record.id
                line("UPDATE accepted=${app.store.updateBillCategory(saved.record.id, saved.record.uid, "餐饮/烧烤")}")
                MerchantNames.key(control.merchant)?.let { key ->
                    createdKeys += key to Direction.EXPENSE
                    line("PROFILE after_update=${app.store.merchantProfile(key, Direction.EXPENSE)}")
                }
                val learnedKey = MerchantNames.key(control.merchant)
                line("LEARNED_STORE profile=${learnedKey?.let { app.store.merchantProfile(it, Direction.EXPENSE)?.category }} " +
                    "history=${app.store.categoryHistory(control.merchant, Direction.EXPENSE)}")
                val learned = recognize("kb-meituan.png")
                line("LEARNED merchant=${learned.bill?.merchant} category=${learned.bill?.category} " +
                    "source=${learned.categorySource} engine=${learned.engine}")
                // 关掉云端再识别一次，单独验证本地档案是否命中。
                VisionAiSettings(context).save(false, false, "custom", "http://10.0.2.2:3425/v1", "auto/deepseek-v4.1-flash", 1, "magpie")
                val offline = recognize("kb-meituan.png")
                line("LEARNED_OFFLINE merchant=${offline.bill?.merchant} category=${offline.bill?.category} source=${offline.categorySource}")
                VisionAiSettings(context).save(true, true, "custom", "http://10.0.2.2:3425/v1", "auto/deepseek-v4.1-flash", 1, "magpie")
            }

            // 阶段 5：删除 星巴克档案后，模型自己的判断应重新生效。
            val mannerKey = MerchantNames.key(mergedMerchant("kb-manner.png"))
            if (mannerKey != null) app.store.deleteMerchantProfile(mannerKey, Direction.EXPENSE)
            createdKeys.removeAll { it.first == mannerKey }
            val forgotten = recognize("kb-manner.png")
            line("FORGOTTEN merchant=${forgotten.bill?.merchant} category=${forgotten.bill?.category} source=${forgotten.categorySource}")
        } catch (error: Exception) {
            line("PROBE_ERR ${error.javaClass.name}: ${error.message}")
        } finally {
            createdRecords.forEach { runCatching { app.store.delete(it) } }
            createdKeys.forEach { (key, direction) -> runCatching { app.store.deleteMerchantProfile(key, direction) } }
            File(dir, "probe-output.txt").writeText(log.toString())
        }
    }

    private fun prepared(name: String): ByteArray {
        val file = File(dir, name)
        require(file.isFile) { "缺少截图 $name" }
        return app.recognizer.prepareScreenshot(BitmapFactory.decodeFile(file.absolutePath))
    }

    private suspend fun recognize(name: String) =
        app.recognizer.recognizePrepared(prepared(name), origin = "image")

    private fun seed(merchant: String, category: String) {
        val key = MerchantNames.key(merchant) ?: error("商户名无效：$merchant")
        MerchantProfiles.upsert(
            app.store.writableDatabase,
            MerchantProfile(key, Direction.EXPENSE, merchant, category),
        )
        createdKeys += key to Direction.EXPENSE
        line("SEED $merchant -> $category")
    }
}
