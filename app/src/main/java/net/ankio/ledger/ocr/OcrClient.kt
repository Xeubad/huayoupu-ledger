package net.ankio.ledger.ocr

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.ParsedBill
import net.ankio.ledger.data.CategoryCatalog
import net.ankio.ledger.data.CategoryResolver
import net.ankio.ledger.data.MerchantProfiles

/** 提示词里的一条商户档案，只含商户名和分类，不含备注等私密内容。 */
data class CategoryHint(val merchant: String, val category: String)

/**
 * 识别阶段向账本询问分类建议。真实实现查商户档案和历史统计；
 * 不注入时退回内置分类列表，仅做合法性校验。
 */
fun interface CategoryMemory {
    fun suggest(merchant: String, direction: Direction): Suggestion

    data class Suggestion(
        val memory: String?,
        val history: Map<String, Int>,
        val categories: List<String>,
        val profiles: List<CategoryHint> = emptyList(),
    )

    companion object {
        val builtIn = CategoryMemory { _, direction ->
            Suggestion(null, emptyMap(), CategoryCatalog.builtInNames(direction))
        }
    }
}

/**
 * 统一识别入口。本地 OCR 始终执行，用于商户图标定位和零成本回退；
 * 视觉 AI 只覆盖手动入口，失败时原样返回本地结果并标注引擎来源。
 */
class OcrClient(
    context: Context,
    private val backend: RecognitionBackend = RecognitionBackend { image, prepared, guard, liveAt, expenseOnly, origin ->
        LocalRecognitionClient(context).recognizePrepared(
            image, onPrepared = prepared, stillAllowed = guard, livePaymentAt = liveAt, expenseOnly = expenseOnly, origin = origin)
    },
    private val vision: VisionAiClient = VisionAiClient(),
    private val visionSettings: VisionAiSettings = VisionAiSettings(context),
    private val categoryMemory: CategoryMemory = CategoryMemory.builtIn,
) {
    suspend fun recognize(bitmap: Bitmap, onPrepared: (ByteArray) -> Unit = {}, stillAllowed: () -> Boolean = { true }): RecognitionResult =
        recognizePrepared(prepareScreenshot(bitmap), onPrepared, stillAllowed)

    suspend fun recognizePrepared(
        image: ByteArray,
        onPrepared: (ByteArray) -> Unit = {},
        stillAllowed: () -> Boolean = { true },
        livePaymentAt: Long? = null,
        expenseOnly: Boolean = false,
        origin: String = "",
    ): RecognitionResult {
        val config = visionSettings.config()
        val apiKey = visionSettings.apiKey()
        val cloudAllowed = !expenseOnly && livePaymentAt == null && visionSettings.allows(origin)
        // 手动导入和分享优先交给模型判断：本地规则面向支付成功页，容易把外卖、网购等订单页误判为非账单。
        val visionFirst = cloudAllowed && apiKey != null && (origin == "share" || origin == "image")
        if (visionFirst) {
            var visionError: Exception? = null
            val bill = try {
                // 方向未知时把收支两套分类都交给模型，由模型按截图自行选择。
                val categories = (categoryMemory.suggest("", Direction.EXPENSE).categories +
                    categoryMemory.suggest("", Direction.INCOME).categories).distinct()
                vision.recognize(image, config, apiKey!!, System.currentTimeMillis(), categories, allProfiles())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                visionError = error
                null
            }
            // 模型失败或判定不是账单时仍跑本地，保证有回退结果和商户图标定位。
            val local = backend.recognize(image, onPrepared, stillAllowed, livePaymentAt, expenseOnly, origin)
            if (bill == null) {
                return fallback(local, visionError?.let { (it as? RecognitionException)?.userMessage ?: "视觉 AI 不可用，已回退本地识别" }
                    ?: "模型判断不是账单")
            }
            if (!stillAllowed()) throw CancellationException("识别已停止")
            return merge(local, bill)
        }
        val local = backend.recognize(image, onPrepared, stillAllowed, livePaymentAt, expenseOnly, origin)
        // 已判定跳过的页面不再花成本；自动记账只有在记忆/历史都没命中时才允许模型补分类。
        if (local.skipReason != null) return local
        val automatic = expenseOnly || origin.startsWith("payment_auto")
        val automaticDecision = if (automatic) categoryDecision(local.bill, null) else null
        val memoryHit = automaticDecision?.source.let { it == CategoryResolver.MEMORY || it == CategoryResolver.HISTORY }
        val automaticCloud = automatic && !memoryHit && visionSettings.allowsAutomaticCategory(origin)
        if (!cloudAllowed && !automaticCloud) {
            // 云端不可用时仍应用本地记忆/历史，关闭 AI 也能按商户档案归类；未命中则保留本地规则结果。
            val decision = categoryDecision(local.bill, null)
            return if (local.bill != null && decision != null && decision.source != CategoryResolver.FALLBACK)
                local.copy(bill = local.bill.copy(category = decision.category), categorySource = decision.source)
            else local
        }
        val key = apiKey ?: return local
        return try {
            val bill = vision.recognize(
                image, config, key, System.currentTimeMillis(),
                categoryHint(local.bill).categories, categoryHint(local.bill).profiles,
            ) ?: return fallback(local, "模型判断不是账单")
            if (!stillAllowed()) throw CancellationException("识别已停止")
            merge(local, bill)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            fallback(local, (error as? RecognitionException)?.userMessage ?: "视觉 AI 不可用，已回退本地识别")
        }
    }

    private fun categoryHint(bill: ParsedBill?, merchant: String = bill?.merchant.orEmpty()): CategoryMemory.Suggestion =
        bill?.let { categoryMemory.suggest(merchant, it.direction ?: Direction.EXPENSE) }
            ?: CategoryMemory.Suggestion(null, emptyMap(), emptyList())

    /** 方向未知时合并收支两套档案去重；条数与档案提示词保持同一个上限，避免白白截断。 */
    private fun allProfiles(): List<CategoryHint> =
        (categoryMemory.suggest("", Direction.EXPENSE).profiles +
            categoryMemory.suggest("", Direction.INCOME).profiles)
            .distinctBy { it.merchant }.take(MerchantProfiles.RECENT_LIMIT)

    /** 商户记忆或历史统计已能给出结论时，自动路径不再调用模型。 */
    private fun categoryDecision(bill: ParsedBill?, aiSuggestion: String?, modelMerchant: String? = null): CategoryResolver.Decision? {
        bill ?: return null
        // 先按本地识别的商户查档案；本地 OCR 常把支付应用名（微信支付、美团支付）当成商户，
        // 这类名字查不到档案时，再用模型给出的商户名查一次，避免记忆永远命中不了。
        var hint = categoryHint(bill, bill.merchant)
        if (hint.memory == null && !modelMerchant.isNullOrBlank() && modelMerchant != bill.merchant) {
            hint = categoryHint(bill, modelMerchant)
        }
        return CategoryResolver.resolve(
            bill.direction ?: Direction.EXPENSE, hint.memory, hint.history, aiSuggestion, bill.category,
            hint.categories.toSet(),
        )
    }

    fun prepareScreenshot(bitmap: Bitmap): ByteArray {
        if (bitmap.isRecycled || bitmap.width < 1 || bitmap.height < 1) throw RecognitionException("截图已失效，请重新截图")
        val longest = maxOf(bitmap.width, bitmap.height)
        val scaled = if (longest > 1800) Bitmap.createScaledBitmap(bitmap,
            maxOf(1, bitmap.width * 1800 / longest), maxOf(1, bitmap.height * 1800 / longest), true) else bitmap
        return try {
            val bytes = java.io.ByteArrayOutputStream().use { stream ->
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, 88, stream)) throw RecognitionException("截图处理失败，请重试")
                stream.toByteArray()
            }
            if (bytes.size > 5 * 1024 * 1024) throw RecognitionException("图片过大，请裁剪后重试")
            bytes
        } finally { if (scaled !== bitmap) scaled.recycle() }
    }

    private fun fallback(local: RecognitionResult, reason: String) = local.copy(
        engine = "vision_ai_fallback",
        iconDetails = listOf("engine=vision_ai_fallback", "reason=$reason", local.iconDetails)
            .filter { it.isNotBlank() }.joinToString("; "),
    )

    /** 云端字段覆盖金额、方向、时间、订单号和退款；商户图标只在名称能对上时沿用本地裁图。 */
    private fun merge(local: RecognitionResult, bill: VisionBill): RecognitionResult {
        val localBill = local.bill
        val amountMismatch = localBill?.amountCents != null && bill.amountCents != null &&
            localBill.amountCents != bill.amountCents
        val reliable = bill.amountCents != null && bill.amountCents > 0 && bill.direction != null &&
            !amountMismatch && (localBill == null || localBill.reliable)
        val merchant = bill.merchant.ifBlank { localBill?.merchant.orEmpty() }.ifBlank { "未填写商户" }
        val iconMatches = local.merchantIcon != null && localBill != null && bill.merchant.isNotBlank() &&
            LocalIconLocator.merchantAnchorMatches(localBill.merchant, bill.merchant)
        val reasons = buildList {
            bill.reason.takeIf { it.isNotBlank() }?.let(::add)
            if (amountMismatch) add("金额与本地识别不一致")
        }.joinToString("；")
        // 分类按 记忆 > 历史 > AI > 本地规则 决策，模型建议必须能在本地分类树中找到。
        // 本地 OCR 没读出账单（常见于外卖订单页）时，用模型结果构造决策输入，避免丢弃模型给的分类。
        val decisionInput = localBill ?: ParsedBill(
            amountCents = bill.amountCents,
            direction = bill.direction,
            merchant = bill.merchant,
            category = "",
            occurredAt = bill.occurredAt ?: 0L,
            transactionId = bill.transactionId,
            reliable = true,
            reason = bill.reason,
        )
        val decision = categoryDecision(decisionInput, bill.category, bill.merchant) ?: CategoryResolver.Decision(
            decisionInput.category.ifBlank { "其他" },
            CategoryResolver.FALLBACK,
        )
        return RecognitionResult(
            rawText = local.rawText,
            bill = ParsedBill(
                amountCents = bill.amountCents,
                direction = bill.direction ?: Direction.EXPENSE.takeIf { bill.amountCents != null },
                merchant = merchant,
                category = decision.category,
                occurredAt = bill.occurredAt ?: localBill?.occurredAt ?: System.currentTimeMillis(),
                transactionId = bill.transactionId,
                reliable = reliable,
                reason = reasons,
                timeExplicit = bill.occurredAt != null,
                refund = bill.refund,
            ),
            screenshot = local.screenshot,
            iconRegion = if (iconMatches) local.iconRegion else null,
            merchantIcon = if (iconMatches) local.merchantIcon else null,
            iconStatus = if (iconMatches) local.iconStatus else "not_located",
            iconDetails = listOf("engine=vision_ai", local.iconDetails).filter { it.isNotBlank() }.joinToString("; "),
            // 模型给出可靠账单时忽略本地「不像账单」的判定，否则分享订单页仍会被跳过。
            skipReason = if (reliable) null else local.skipReason,
            engine = "vision_ai",
            categorySource = decision.source,
        )
    }
}
