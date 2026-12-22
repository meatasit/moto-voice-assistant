package com.moto.voice.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.4.13 — a CLEAR_TASK restart that sits `stopped` behind the secure keyguard is not
 * lost, it is waiting for one more launch. Until now the only thing sending that launch
 * was the rider's next command.
 *
 * Field log 1795045364488 (v1.4.12, helmet ride, locked, cellular), two pairs:
 *
 * ```
 * 1794999172458  prior: playing "Chill & Enjoy Music…"   want 53TJ1Zo-M1w "Start Your Day Right…"
 *   ops: …launch→fullScreenIntent;nudge→sessionSeen(stopped);nudge→restartSettling(stopped);
 *        nudge→launchBlocked(stillPrior)                       ← 15 s of silence, then "ลองสั่งอีกครั้ง"
 * 1794999213657  prior: stopped "Chill & Enjoy Music…"   want 53TJ1Zo-M1w (same clip, 41 s later)
 *   ops: …launch→fullScreenIntent;nudge→sessionSeen(stopped);nudge→confirmed
 *
 * 1794999294967  prior: playing "Start Your Day Right…"  want C_2rJ7_hFGY "Momos & Maggie…"
 *   ops: …nudge→sessionSeen(stopped);nudge→restartSettling(stopped);nudge→launchBlocked(stillPrior)
 * 1794999334044  prior: stopped "Start Your Day Right…"  want XGt1YZi9k7U "VIRAL PHONK…" (40 s later)
 *   ops: …launch→fullScreenIntent;nudge→sessionSeen(stopped);nudge→launchBlocked(wrongVideo)
 *   mediaActualTitle: "Momos & Maggie…"                        ← the PREVIOUS command's clip
 * ```
 *
 * The second pair is the decisive one. The follow-up launch asked for a different clip and
 * what started was the clip the stuck restart had loaded: the plain launch did not navigate,
 * it only woke the task. Field log 1794208929620 (entries 1794188420595 → 1794188497352) is
 * the same shape a third time. Three stuck restarts, three woken by the next plain launch,
 * none by waiting.
 *
 * So the nudge sends that plain launch itself, once, part-way through the settle window.
 * Whether it lands as fast as the rider's own retry did is the Acceptance Suite's to
 * confirm; the op log names it (`nudge→wakeRestart(plain)@<ms>`) so the next ride says.
 */
class SettlingRestartWakeTest {

    private val wakeAt = 10_000L

    @Test fun aRestartInFlightIsLeftAloneFirst() = assertFalse(
        "entries 1794999406302 and 1794999579885 landed on their own; do not launch on top of those",
        MediaOrchestrator.shouldWakeSettlingRestart(
            alreadyWoken = false, nowMs = wakeAt - 1L, wakeAt = wakeAt, haveLinkTarget = true,
        ),
    )

    @Test fun aRestartStillStoppedAtWakeTimeGetsOnePlainLaunch() = assertTrue(
        "entries 1794999172458 / 1794999294967 sat stopped for the whole window; the next plain launch started them",
        MediaOrchestrator.shouldWakeSettlingRestart(
            alreadyWoken = false, nowMs = wakeAt, wakeAt = wakeAt, haveLinkTarget = true,
        ),
    )

    @Test fun onlyOneWakePerLaunch() = assertFalse(
        "a second trampoline every 500 ms would be the re-fire war v1.3.36 already paid for",
        MediaOrchestrator.shouldWakeSettlingRestart(
            alreadyWoken = true, nowMs = wakeAt + 5_000L, wakeAt = wakeAt, haveLinkTarget = true,
        ),
    )

    @Test fun nothingToLaunchMeansNoWake() = assertFalse(
        MediaOrchestrator.shouldWakeSettlingRestart(
            alreadyWoken = false, nowMs = wakeAt + 1L, wakeAt = wakeAt, haveLinkTarget = false,
        ),
    )

    /**
     * This wake belongs to our own restart only. A clip the RIDER paused (v1.4.8, field log
     * 1789697284287) never reaches it. Up to v1.4.14 that shape went straight to
     * GiveUpNeedsUnlock, out of concern that a plain launch would resume the old clip.
     *
     * v1.4.15 gives it a wake of its own ([MediaOrchestrator.PausedPriorAction.WakePaused],
     * see SelfInflictedStopTest). The logs showed that a plain launch to a stopped YouTube
     * starts the queued clip, as in 1794999334044 above, and that giving up had landed 0 of 11.
     * If it does resume the old clip, the rider hears that clip, not silence. The wake also
     * counts as the launch's escalation, so no CLEAR_TASK follows it.
     */
    @Test fun aRiderPausedClipGetsItsOwnWakeNotTheRestartOne() = assertTrue(
        MediaOrchestrator.pausedPriorAction(
            firstFireRestarted = false, nowMs = wakeAt, refireAt = wakeAt - 3_500L, windowExhausted = false,
            alreadyWoken = false, haveLinkTarget = true,
        ) == MediaOrchestrator.PausedPriorAction.WakePaused,
    )

    // ─── v1.4.15 — field log 1797909160842 ───────────────────────────────────────

    /**
     * Entry 1797902855020: `nudge→sessionSeen(playing);nudge→refireSwitch(clearTask);…;
     * nudge→restartSettling(stopped);nudge→wakeRestart(plain)@13082ms;…;
     * nudge→launchBlocked(stillPrior)`, `mediaResolvedMs: 18672`. The old live show reported
     * `playing` until about 13 s, a second CLEAR_TASK was fired on top of the first, and
     * the late wake had 5.6 s left. Each assertion below closes one of those three gaps.
     */
    @Test fun aFirstDeliveryWithClearTaskHasSpentTheEscalation() {
        assertTrue(MediaOrchestrator.escalationSpentAtFire(firstFireRestarted = true))
        assertFalse(MediaOrchestrator.escalationSpentAtFire(firstFireRestarted = false))
    }

    @Test fun aRestartedFirstDeliveryIsJudgedOnTheColdWindow() {
        val prior = "ถ่ายทอดสด เรื่องเล่าเช้านี้ วันที่ 22 ธันวาคม 2569"
        assertTrue(
            MediaOrchestrator.firstWindowMsFor(prior, firstFireRestarted = true) ==
                MediaOrchestrator.pollWindowMsFor(null),
        )
        assertTrue(
            "a plain warm delivery keeps the warm window",
            MediaOrchestrator.firstWindowMsFor(prior, firstFireRestarted = false) ==
                MediaOrchestrator.pollWindowMsFor(prior),
        )
    }

    @Test fun aLateWakeKeepsTheRoomTheWorkingOnesHad() {
        val windowEnd = 15_800L
        val lateWake = 13_000L
        assertTrue(
            MediaOrchestrator.windowAfterWake(windowEnd, lateWake) ==
                lateWake + MediaOrchestrator.WAKE_VERIFY_MS,
        )
        assertTrue(
            "an early wake never shortens the window",
            MediaOrchestrator.windowAfterWake(windowEnd, 1_000L) == windowEnd,
        )
    }
}
