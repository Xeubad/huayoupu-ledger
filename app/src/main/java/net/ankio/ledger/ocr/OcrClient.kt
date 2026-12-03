package net.ankio.ledger.ocr

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.ParsedBill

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
                vision.recognize(image, config, apiKey!!, System.currentTimeMillis())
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
        // 自动记账、实时成功页和已判定跳过的页面永不走云端。
        if (!cloudAllowed || local.skipReason != null) return local
        val key = apiKey ?: return local
        return try {
            val bill = vision.recognize(image, config, key, System.currentTimeMillis())
                ?: return fallback(local, "模型判断不是账单")
            if (!stillAllowed()) throw CancellationException("识别已停止")
            merge(local, bill)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            fallback(local, (error as? RecognitionException)?.userMessage ?: "视觉 AI 不可用，已回退本地识别")
        }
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
        return RecognitionResult(
            rawText = local.rawText,
            bill = ParsedBill(
                amountCents = bill.amountCents,
                direction = bill.direction ?: Direction.EXPENSE.takeIf { bill.amountCents != null },
                merchant = merchant,
                // 分类仍按本地规则推断；本地没有结果时落到“其他”，由用户确认。
                category = localBill?.category?.takeIf { it.isNotBlank() } ?: "其他",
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
        )
    }
}
