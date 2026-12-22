package com.moto.voice.data

/**
 * One earlier exchange as it is sent to the workflow in the webhook body's `history` array.
 * The field names are the wire contract with n8n's Build Prompt node — do not rename them.
 */
data class ConversationTurn(
    val user: String,
    val action: String,
    val query: String?,
    val speak: String,
    val ok: Boolean,
)

/**
 * v1.4.16 — short conversation memory so the rider can ask a follow-up ("แล้วเพลงไหนของเขาดังสุด")
 * and Claude knows what was just said. Design: `.claude/design-2026-12-22-javis-conversation.md`.
 *
 * - Keeps the last [MAX_TURNS] exchanges that reached the workflow (local intercepts never do).
 * - More than [IDLE_RESET_MS] since the last exchange = a new conversation; exactly 15 minutes
 *   still counts as the same one.
 * - RAM only: an app restart starts over, nothing is left on the phone.
 * - `ok` is read through [record]'s `isOk` when the history is sent, not when the turn ends,
 *   because the YouTube nudge stamps `launchBlocked` on the debug entry seconds later.
 *
 * Callers pass a monotonic clock that keeps counting in deep sleep (`SystemClock.elapsedRealtime()`),
 * so the class stays pure JVM.
 */
class ConversationMemory(
    private val maxTurns: Int = MAX_TURNS,
    private val idleResetMs: Long = IDLE_RESET_MS,
) {
    private class Entry(
        val atMs: Long,
        val user: String,
        val action: String,
        val query: String?,
        val speak: String,
        val isOk: () -> Boolean,
    )

    private val entries = ArrayDeque<Entry>()

    @Synchronized
    fun record(nowMs: Long, user: String, action: String, query: String?, speak: String, isOk: () -> Boolean) {
        dropIfIdle(nowMs)
        entries.addLast(Entry(nowMs, user, action, query, speak, isOk))
        while (entries.size > maxTurns) entries.removeFirst()
    }

    /** The remembered exchanges, oldest first. */
    @Synchronized
    fun recent(nowMs: Long): List<ConversationTurn> {
        dropIfIdle(nowMs)
        return entries.map { ConversationTurn(it.user, it.action, it.query, it.speak, it.isOk()) }
    }

    @Synchronized
    fun clear() = entries.clear()

    private fun dropIfIdle(nowMs: Long) {
        val last = entries.lastOrNull() ?: return
        if (nowMs - last.atMs > idleResetMs) entries.clear()
    }

    companion object {
        const val MAX_TURNS = 6
        const val IDLE_RESET_MS = 15 * 60 * 1000L

        /** One memory for the whole process: a new pipeline is built for every interaction. */
        val shared = ConversationMemory()

        /**
         * Actions whose launch result arrives seconds after the turn ends: the YouTube /
         * Spotify nudge stamps `launchBlocked` on the debug entry later. None of them opens
         * the follow-up window, so nothing else writes to that entry afterwards.
         */
        private val LATE_OUTCOME_ACTIONS = setOf("youtube_play", "spotify_play", "seek")

        /**
         * The `isOk` to [record] for a turn. Media turns read their result late ([okLater]).
         * Every other action's result is known now and is frozen: a follow-up command
         * re-enters the pipeline with the same debug entry, and its own launch failure must
         * not mark this turn failed (review I2; v1.4.10 log 1794222637676).
         */
        fun outcomeOf(action: String, okNow: Boolean, okLater: () -> Boolean): () -> Boolean =
            if (action.trim().lowercase() in LATE_OUTCOME_ACTIONS) okLater else { { okNow } }
    }
}
