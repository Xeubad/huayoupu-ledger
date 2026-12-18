package net.ankio.ledger.capture

import android.net.Uri
import android.graphics.ImageDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.IngestResult
import net.ankio.ledger.ocr.RecognitionException

sealed class ImageImportState {
    data object Idle : ImageImportState()
    data object Working : ImageImportState()
    data class Finished(val result: IngestResult, val taskId: Long = 0, val origin: String? = null) : ImageImportState()
    data class Failed(val message: String, val taskId: Long = 0, val origin: String? = null) : ImageImportState()
}

/** Imports survive Activity recreation. The original Uri is used only for the duration of the job. */
class ImageImporter(private val app: LedgerApp, private val client: net.ankio.ledger.ocr.OcrClient = app.recognizer) {
    val state = MutableStateFlow<ImageImportState>(ImageImportState.Idle)
    @Volatile var previewBytes: ByteArray? = null
        private set
    private var job: kotlinx.coroutines.Job? = null
    @Volatile private var generation = 0L
    @Volatile var activeTask:Long?=null
        private set

    @Volatile var activeOrigin: String? = null
        private set

    @Synchronized fun consume(result: ImageImportState): Boolean {
        if (result !is ImageImportState.Finished && result !is ImageImportState.Failed) return false
        if (state.value !== result) return false
        state.value = ImageImportState.Idle
        return true
    }

    @Synchronized private fun finish(token: Long, result: ImageImportState) {
        if (generation != token) return
        if (result == ImageImportState.Idle) previewBytes = null
        activeTask = null
        activeOrigin = null
        state.value = result
    }

    @Synchronized fun cancel() {
        generation++; job?.cancel(); job = null; previewBytes = null; activeOrigin = null
        activeTask?.let { app.tasks.update(it,"CANCELLED","识别已停止，可以重新导入截图");app.changed() };activeTask=null
        state.value = ImageImportState.Idle
    }

    /** 手选与系统分享均须确认，来源仅决定识别配置和完成后的界面行为。 */
    @Synchronized fun start(uri: Uri, origin: String = "image"): Long? {
        require(origin == "image" || origin == "share")
        if (state.value == ImageImportState.Working) return null
        val token = ++generation
        val recognitionGeneration = app.recognitionSession.generation
        previewBytes = null
        activeOrigin = origin
        val taskId=app.tasks.create(Source.IMAGE,origin);activeTask=taskId;app.changed()
        state.value = ImageImportState.Working
        job = app.scope.launch {
            try {
                val preview = ImageDecoder.decodeBitmap(ImageDecoder.createSource(app.contentResolver, uri)) { decoder, info, _ ->
                    val longest = maxOf(info.size.width, info.size.height)
                    if (longest > 1440) decoder.setTargetSize(maxOf(1, info.size.width * 1440 / longest), maxOf(1, info.size.height * 1440 / longest))
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.setMemorySizePolicy(ImageDecoder.MEMORY_POLICY_LOW_RAM)
                }
                val image = try { client.prepareScreenshot(preview, maxDimension = 1440) } finally { preview.recycle() }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val allowed = { generation == token && app.recognitionSession.generation == recognitionGeneration }
                synchronized(this@ImageImporter) {
                    if (!allowed()) throw CancellationException("识别已停止")
                    previewBytes = image
                }
                app.changed()
                val result = CaptureProcessor(app, client).processShared(image, Source.IMAGE, origin, taskId, allowed)
                finish(token, ImageImportState.Finished(result, taskId, origin))
            } catch (cancelled: CancellationException) {
                app.tasks.update(taskId,"CANCELLED","识别已停止，可以重新导入截图")
                finish(token, ImageImportState.Idle)
                app.changed()
                throw cancelled
            } catch (error: Exception) {
                val message=(error as? RecognitionException)?.userMessage ?: "识别失败，请换一张清晰截图重试"
                app.tasks.update(taskId,"FAILED",message);app.changed()
                finish(token, ImageImportState.Failed(message, taskId, origin))
            }
        }
        return taskId
    }
}
