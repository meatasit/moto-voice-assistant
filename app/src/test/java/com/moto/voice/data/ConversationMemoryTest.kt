package com.moto.voice.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.4.16 — design `.claude/design-2026-12-22-javis-conversation.md`: Javis remembers the last
 * 6 exchanges, and forgets them after more than 15 minutes of silence.
 */
class ConversationMemoryTest {

    private fun ConversationMemory.say(atMs: Long, user: String, isOk: () -> Boolean = { true }) =
        record(atMs, user = user, action = "chat", query = null, speak = "ตอบ $user ค่ะ", isOk = isOk)

    private fun ConversationMemory.users(nowMs: Long) = recent(nowMs).map { it.user }

    @Test
    fun emptyMemoryHasNoTurns() {
        assertTrue(ConversationMemory().recent(0).isEmpty())
    }

    @Test
    fun turnsComeBackOldestFirst() {
        val m = ConversationMemory()
        m.say(0, "a")
        m.say(1_000, "b")
        assertEquals(listOf("a", "b"), m.users(2_000))
    }

    @Test
    fun keepsOnlyTheLastSixTurns() {
        val m = ConversationMemory()
        (1..7).forEach { m.say(it * 1_000L, "$it") }
        assertEquals(listOf("2", "3", "4", "5", "6", "7"), m.users(8_000))
    }

    @Test
    fun fifteenMinutesOfSilenceStartsOver() {
        val m = ConversationMemory()
        m.say(0, "old")
        assertTrue(m.recent(900_001).isEmpty())
        m.say(900_002, "new")
        assertEquals(listOf("new"), m.users(900_003))
    }

    @Test
    fun recordingAfterTheSilenceDropsTheOldTalk() {
        val m = ConversationMemory()
        m.say(0, "old")
        m.say(900_001, "new")
        assertEquals(listOf("new"), m.users(900_002))
    }

    @Test
    fun exactlyFifteenMinutesStillCounts() {
        val m = ConversationMemory()
        m.say(0, "a")
        assertEquals(1, m.recent(900_000).size)
    }

    @Test
    fun talkKeepsGoingWhileGapsStayShort() {
        val m = ConversationMemory()
        m.say(0, "a")
        m.say(600_000, "b")
        m.say(1_200_000, "c")
        assertEquals(listOf("a", "b", "c"), m.users(1_500_000))
    }

    @Test
    fun okIsReadWhenSentNotWhenRecorded() {
        val m = ConversationMemory()
        var failed = false
        m.say(0, "open youtube", isOk = { !failed })
        assertTrue(m.recent(1).single().ok)
        failed = true  // the YouTube nudge reports LAUNCH_BLOCKED seconds after the turn ended
        assertFalse(m.recent(2).single().ok)
    }

    @Test
    fun keepsActionQueryAndSpeak() {
        val m = ConversationMemory()
        m.record(0, user = "เปิดเพลง coldplay", action = "youtube_play", query = "Coldplay",
            speak = "เปิดเพลงของ Coldplay ค่ะ", isOk = { true })
        m.record(1, user = "สวัสดี", action = "chat", query = null, speak = "สวัสดีค่ะ", isOk = { true })
        val (music, hello) = m.recent(2)
        assertEquals(ConversationTurn("เปิดเพลง coldplay", "youtube_play", "Coldplay", "เปิดเพลงของ Coldplay ค่ะ", true), music)
        assertNull(hello.query)
    }

    /**
     * Review I2 — a follow-up command re-enters the pipeline with the SAME debug entry
     * (v1.4.10 log 1794222637676: follow-up "เปิดเพลง…" ended launch_blocked). The chat
     * before it must not be sent to Claude as failed.
     */
    @Test
    fun aFollowUpsLaunchFailureDoesNotFailTheTurnBeforeIt() {
        for (action in listOf("chat", "none", "stop", "call")) {
            var blocked = false
            val ok = ConversationMemory.outcomeOf(action, okNow = !blocked) { !blocked }
            blocked = true
            assertTrue(action, ok())
        }
    }

    @Test
    fun mediaTurnsLearnTheirLaunchResultLate() {
        for (action in listOf("youtube_play", "spotify_play", "seek", " YouTube_Play ")) {
            var blocked = false
            val ok = ConversationMemory.outcomeOf(action, okNow = !blocked) { !blocked }
            blocked = true
            assertFalse(action, ok())
        }
    }

    @Test
    fun aTurnThatHadAlreadyFailedStaysFailed() {
        assertFalse(ConversationMemory.outcomeOf("chat", okNow = false) { true }())
    }

    @Test
    fun clearForgetsEverything() {
        val m = ConversationMemory()
        m.say(0, "a")
        m.clear()
        assertTrue(m.recent(1).isEmpty())
    }

    @Test
    fun limitsMatchTheDesign() {
        assertEquals(6, ConversationMemory.MAX_TURNS)
        assertEquals(15 * 60 * 1000L, ConversationMemory.IDLE_RESET_MS)
    }
}
