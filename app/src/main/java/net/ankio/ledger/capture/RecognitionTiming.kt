package net.ankio.ledger.capture

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** 每次采集独立计时。仅保留阶段和相对耗时，内部唤醒没有事件起点。 */
internal class RecognitionTiming(eventAt: Long?, firstCheckAt: Long, private val now: () -> Long) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RecognitionTiming>

    enum class Stage {
        FIRST_CHECK, DETECTION, PREFLIGHT, SCREENSHOT, PREPARE, QUEUE, LOAD, LOCAL,
        MODEL_WAIT, DECODE, INITIALIZATION, INFERENCE, RELEASE_AND_CONVERT, PARSE,
        POST_PARSE, CATEGORY, SAVE, FEEDBACK, NATIVE_ACCEPTED, VISIBLE, STOPPED
    }

    data class Sample(val state: Stage, val durationsMs: Map<Stage, Long>) {
        val endToEndMs: Long? get() = if (state == Stage.VISIBLE && Stage.FIRST_CHECK in durationsMs)
            durationsMs.values.sum() else null
    }

    private val durations = linkedMapOf<Stage, Long>()
    private var stage = Stage.PREFLIGHT
    private var since = now()

    init {
        if (eventAt != null) durations[Stage.FIRST_CHECK] = firstCheckAt - eventAt
        durations[Stage.DETECTION] = since - firstCheckAt
    }

    @Synchronized fun enter(next: Stage) {
        if (stage == Stage.VISIBLE || stage == Stage.STOPPED || stage == next) return
        val at = now()
        durations[stage] = at - since
        since = at
        stage = next
    }

    fun stop() = enter(Stage.STOPPED)
    fun visible() = enter(Stage.VISIBLE)
    @Synchronized fun snapshot() = Sample(stage, durations.toMap())
}
