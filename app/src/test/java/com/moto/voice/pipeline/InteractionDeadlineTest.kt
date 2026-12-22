package com.moto.voice.pipeline

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.4.16 review I1 — the 45 s watchdog cut long answers and the follow-up after one.
 * Field logs (v1.4.12–14) speak chat replies at 10.5–11.1 Thai chars/s, so a 400-char answer
 * alone takes ~38 s on top of ~11 s of SCO + STT + webhook.
 */
class InteractionDeadlineTest {

    private fun TestScope.now() = testScheduler.currentTime

    @Test
    fun startsWithTheFortyFiveSecondBudget() {
        assertEquals(45_000L, InteractionDeadline(1_000).remainingMs(1_000))
    }

    @Test
    fun workThatFinishesInTimeCompletes() = runTest {
        val deadline = InteractionDeadline(now())
        val done = withInteractionDeadline(deadline, { now() }) { delay(10_000) }
        assertTrue(done)
        assertEquals(10_000L, now())
    }

    @Test
    fun wedgedWorkIsStoppedAtFortyFiveSeconds() = runTest {
        val deadline = InteractionDeadline(now())
        var cleanedUp = false
        val done = withInteractionDeadline(deadline, { now() }) {
            try { delay(1_000_000) } finally { cleanedUp = true }
        }
        assertFalse(done)
        assertTrue(cleanedUp)
        assertEquals(45_000L, now())
    }

    @Test
    fun aLongAnswerIsNotCutOff() = runTest {
        val deadline = InteractionDeadline(now())
        val done = withInteractionDeadline(deadline, { now() }) {
            delay(12_000)                      // SCO + STT + webhook
            deadline.allowSpeech(now(), 400)   // a 5-sentence explanation
            delay(40_000)                      // ~10 chars/s, as in the field logs
        }
        assertTrue(done)
        assertEquals(52_000L, now())
    }

    @Test
    fun speechThatNeverEndsIsStillStopped() = runTest {
        val deadline = InteractionDeadline(now())
        val done = withInteractionDeadline(deadline, { now() }) {
            delay(12_000)
            deadline.allowSpeech(now(), 400)
            delay(1_000_000)                   // TTS never calls onDone
        }
        assertFalse(done)
        assertEquals(12_000L + 400 * InteractionDeadline.SPEECH_MS_PER_CHAR + InteractionDeadline.SPEECH_SLACK_MS, now())
    }

    @Test
    fun aShortReplyNeverShortensTheBudget() {
        val deadline = InteractionDeadline(0)
        deadline.allowSpeech(1_000, 5)
        assertEquals(44_000L, deadline.remainingMs(1_000))
    }

    @Test
    fun theFollowUpAfterALongAnswerGetsItsOwnBudget() = runTest {
        val deadline = InteractionDeadline(now())
        val done = withInteractionDeadline(deadline, { now() }) {
            delay(12_000)
            deadline.allowSpeech(now(), 215)   // the design's own example answer
            delay(21_000)
            deadline.freshBudget(now())        // follow-up window opens at 33 s
            delay(30_000)                      // listen + STT + webhook + a short reply
        }
        assertTrue(done)
        assertEquals(63_000L, now())
    }

    @Test
    fun aFreshBudgetNeverShortensTheDeadline() {
        val deadline = InteractionDeadline(0)
        deadline.allowSpeech(0, 600)
        val before = deadline.remainingMs(1_000)
        deadline.freshBudget(1_000)
        assertEquals(before, deadline.remainingMs(1_000))
    }

    @Test
    fun errorsFromTheWorkStillReachTheCaller() {
        assertThrows(IllegalStateException::class.java) {
            runTest {
                withInteractionDeadline(InteractionDeadline(now()), { now() }) { error("boom") }
            }
        }
    }
}
