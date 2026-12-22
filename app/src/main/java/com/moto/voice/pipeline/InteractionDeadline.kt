package com.moto.voice.pipeline

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The interaction watchdog's deadline (spec v1.3.8 A3, reworked in v1.4.16).
 *
 * Until v1.4.15 the watchdog was a fixed 45 s around the whole interaction: STT, webhook,
 * speaking the reply and the follow-up window. v1.4.16 lets Javis explain in up to 5
 * sentences, and field logs (v1.4.12–14) speak chat replies at 10.5–11.1 Thai chars/s, so a
 * long answer or the follow-up after one would be cut mid-sentence (review I1).
 *
 * The deadline still starts at [BUDGET_MS] and still catches a wedged pipeline. It moves out
 * for two legitimate reasons only, and never moves in:
 * - [allowSpeech]: a reply about to be spoken gets its expected playing time plus slack.
 *   A TTS engine that never calls onDone is still stopped when that runs out.
 * - [freshBudget]: the follow-up window opens. The rider is talking again, "as if BVRA was
 *   pressed again", so it gets the same budget as a new interaction.
 *
 * Pure JVM: callers pass a monotonic clock (`SystemClock.elapsedRealtime()`).
 */
class InteractionDeadline(startMs: Long) {

    @Volatile
    private var atMs: Long = startMs + BUDGET_MS

    @Synchronized
    fun allowSpeech(nowMs: Long, chars: Int) {
        atMs = maxOf(atMs, nowMs + chars * SPEECH_MS_PER_CHAR + SPEECH_SLACK_MS)
    }

    @Synchronized
    fun freshBudget(nowMs: Long) {
        atMs = maxOf(atMs, nowMs + BUDGET_MS)
    }

    fun remainingMs(nowMs: Long): Long = atMs - nowMs

    companion object {
        /** Longer than SCO (~0.3 s) + STT (~10 s) + webhook (~15 s) + a short action. */
        const val BUDGET_MS = 45_000L

        /** ≈6.7 chars/s: about 1.6× slower than the field logs' 10.5–11.1 chars/s. */
        const val SPEECH_MS_PER_CHAR = 150L

        /** Room after the speech for finish(), earcons and opening the follow-up window. */
        const val SPEECH_SLACK_MS = 10_000L
    }
}

/**
 * Runs [body] until it returns (true) or [deadline] passes (false: [body] is cancelled and
 * its finally blocks have run). The deadline is re-read every time it is reached, so
 * [InteractionDeadline.allowSpeech] and [InteractionDeadline.freshBudget] called from inside
 * [body] keep it alive. An exception from [body] reaches the caller, as before.
 */
suspend fun withInteractionDeadline(
    deadline: InteractionDeadline,
    nowMs: () -> Long,
    body: suspend () -> Unit,
): Boolean = coroutineScope {
    val work = async { body() }
    while (true) {
        val left = deadline.remainingMs(nowMs())
        if (left <= 0) {
            work.cancelAndJoin()
            return@coroutineScope false
        }
        if (withTimeoutOrNull(left) { work.join() } != null) break
    }
    work.await()
    true
}
