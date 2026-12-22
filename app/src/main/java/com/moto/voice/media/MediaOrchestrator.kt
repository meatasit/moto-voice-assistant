package com.moto.voice.media

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.moto.voice.actions.MediaStopper
import com.moto.voice.bt.MotoMediaNotificationListener
import com.moto.voice.data.NetworkState
import com.moto.voice.debug.DebugEntry
import com.moto.voice.debug.FinishReason
import com.moto.voice.nlu.ErrorSpeech
import com.moto.voice.pipeline.NudgeDecider
import com.moto.voice.pipeline.StopSequenceTargets
import com.moto.voice.tts.ThaiTTS
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * v1.3.20 stabilization sprint — the SINGLE OWNER of every media control operation
 * (openYoutube / playContinue / pauseAll / seek). All previously-scattered logic
 * — prepauseIfMusicActive, stopYoutubeControllerIfActive, scheduleYoutubeNudge,
 * scheduleYoutubeNudgeFallback, executeStopSequence's controller loop, handleSeek —
 * has been consolidated here so a rider's field log never again shows our own code
 * dispatching a media key to the wrong app.
 *
 * Three iron rules (also recorded in [CLAUDE.md]):
 *
 *   **Rule #1 — Every op has an explicit targetPkg.**
 *   Media keys (KEYCODE_MEDIA_PLAY / PAUSE / FF / REW) are the "aimless gun" that
 *   hijacked Spotify in field log 1784028862496. They dispatch to whichever session
 *   is currently focused, which is not necessarily what we asked for. This class
 *   uses [MediaController.transportControls] with an explicit target package
 *   whenever notification-listener access is granted. Media keys are only used as
 *   a fallback when [MediaSessions.hasPermission] returns false — the rider hasn't
 *   granted us the ability to name a target.
 *
 *   **Rule #2 — Remember [MediaSessionMemory.lastOpenedApp] and [MediaSessionMemory.lastVideoId].**
 *   "เล่นต่อ" targets what WE opened, not whichever session is topmost. If the
 *   rider names an app in the sentence ("เล่น YouTube ต่อ"), that name wins.
 *   If the target has no session (e.g. YouTube got Background-Activity-Launch
 *   blocked while the screen was locked), we refire the deep link for
 *   [MediaSessionMemory.lastVideoId] rather than dispatching play() into thin air.
 *
 *   **Rule #3 — Every op writes [DebugEntry.mediaTargetPkg] + appends to
 *   [DebugEntry.mediaOperations].** Field logs must answer "who did we command,
 *   and what actually happened" without guessing.
 *
 * Operations are serialized by [mutex] so a nudge running via [Handler] can't
 * collide with a fresh openYoutube. Pending nudges are cancelled at the top of
 * every op — a new command supersedes an in-flight one.
 *
 * All suspend methods return a [Result] so the pipeline can log outcomes for
 * debugging and speak honest TTS ("launch blocked", "opened not playing", etc.).
 * The pipeline never touches [android.media.session.MediaController] directly
 * outside this class after the sprint.
 */
object MediaOrchestrator {

    private const val TAG = "MediaOrchestrator"

    /**
     * Wait for the target app to register a MediaSession after the deep link.
     * Deep-link cold-start + splash typically 800ms–3s; extended to 9s after
     * v1.3.19 so active play() attempts inside the window have room to work.
     */
    private const val POLL_INITIAL_DELAY_MS = 800L
    private const val POLL_INTERVAL_MS = 500L
    private const val POLL_WINDOW_MS = 9_000L
    /**
     * v1.3.36 — a COLD target (nothing playing when we fired, so no prior session) needs
     * longer than a warm switch. Field logs 1786072158662 (entry 1786066108846) and
     * 1786104958601 (entries 1786100870242 / 1786100948949) share one shape:
     * `fsiTrampolineLaunchOk=true`, `mediaCtrlPkgMiss=none` — the launch fired, nothing
     * else held focus, YouTube simply had not registered a session inside 9.8s, and the
     * rider was told the open failed when it was only slow. Warm switches keep the tighter
     * window so a genuine failure is still reported promptly.
     */
    private const val POLL_WINDOW_COLD_MS = 15_000L
    /**
     * v1.3.26 (fix 1) — if the session is still on the PRIOR video this long after the poll
     * started, re-fire the deep link ONCE. A locked YouTube→YouTube switch often ignores the
     * first delivery (YouTube already the running task); the rider's manual retry lands it,
     * so we automate one retry.
     *
     * v1.3.36 — field log 1786104958601 disproved the "send the same link again" half of
     * that fix: ELEVEN consecutive locked switches ended `launchBlocked(stillPrior)`, every
     * one of them AFTER a `refireSwitch` — 22 deliveries of a `vnd.youtube:` VIEW intent,
     * none of which navigated. `mediaActualTitle` sat on the same "crazy chill song
     * playlist" for 12 minutes while the rider kept asking for other things. Re-sending an
     * identical intent to a task that is already running IS the no-op, so the re-fire now
     * escalates instead of repeating — see [fireYoutubeIntent]'s `forceRestart`.
     */
    private const val REFIRE_STILL_PRIOR_MS = 2_500L

    /**
     * v1.4.5 — how long to sit with NO target session at all before escalating with a
     * CLEAR_TASK re-fire.
     *
     * Field log 1789561893967: SIX consecutive `youtube_play` attempts ended
     * `nudge->launchBlocked(noSession)` with `fsiTrampolineRan=true`,
     * `fsiTrampolineLaunchOk=true`, `screenLocked=true`, `screenInteractive=false` — the
     * full-screen intent was honored and the trampoline's startActivity succeeded, yet
     * YouTube never registered a MediaSession inside the 15 s cold window. Not once did
     * the poll log a `nudge->sessionSeen`.
     *
     * The escalation that fixes it was already in the log: entry 1789561588003 blocked,
     * and 40 s later entry 1789561627775 — same lock state, same transport — landed with
     * `sessionSeen(none);play#1;confirmed`. Firing the launch a second time is what makes
     * it stick; until now the only thing doing that was the rider saying it again.
     * [REFIRE_STILL_PRIOR_MS]'s escalation lives in the STILL_PRIOR branch, which needs a
     * controller to reach and so could never help this shape.
     *
     * Longer than the stillPrior re-fire: a genuine cold start is documented at 800 ms-3 s
     * and CLEAR_TASK would tear down a launch that is merely slow. 6 s is past that range
     * and still leaves the window room to extend.
     */
    private const val REFIRE_NO_SESSION_MS = 6_000L

    /**
     * v1.4.13 — how long our own CLEAR_TASK restart may sit `stopped` on the old title
     * before the nudge sends it one plain launch (no CLEAR_TASK) to wake it.
     *
     * Field log 1795045364488, entries 1794999172458 and 1794999294967: a warm switch from a
     * PLAYING target behind the secure keyguard, `sessionSeen(stopped)` →
     * `restartSettling(stopped)` → `launchBlocked(stillPrior)` after the full 15 s. Each was
     * followed 40 s later by a plain launch from the rider's next command, and each time the
     * clip the stuck restart had loaded started at once — in the second pair even though that
     * next command asked for a DIFFERENT clip (`launchBlocked(wrongVideo)`, actual title = the
     * previous command's). Field log 1794208929620 (1794188420595 → 1794188497352) is a third
     * instance. So the restart is not lost; it is waiting for one more launch.
     *
     * Same reasoning as [REFIRE_NO_SESSION_MS] for the value: past the 800 ms–3 s in which a
     * restart lands on its own (entries 1794999406302 / 1794999579885 in the same log did),
     * and early enough to leave the woken clip a warm window's worth of time to be verified.
     */
    private const val WAKE_SETTLING_RESTART_MS = 6_000L

    /**
     * v1.4.15 — the least time a plain wake launch gets to show the new clip before the poll
     * may declare the launch blocked.
     *
     * In field log 1797900533372 the three wakes that worked (1796953662557, 1797469741574,
     * and 1796952102322, which loaded but did not play) fired at ~6.9 s, when the cold window
     * still had about 8 s left, and the two that confirmed did so 1.5–2.0 s after the wake.
     * In field log 1797909160842, entry 1797902855020, the wake fired at 13.1 s because the
     * old live show took that long to stop, and the window closed 5.6 s later with nothing. A
     * wake that fires late now keeps the same 8 s that the successful ones had.
     */
    internal const val WAKE_VERIFY_MS = 8_000L
    /**
     * v1.4.14 — "ปิดแอป" timing. The media notification of a PLAYING app belongs to a
     * foreground service and cannot be dismissed; after pause/stop the app normally drops it
     * to a dismissable one within a few hundred ms. So: dismiss twice, [CLOSE_DISMISS_SPACING_MS]
     * apart, then give the app [CLOSE_VERIFY_MS] to release its session before we look.
     * About 2.5 s in all, inside the interaction, before the line is spoken.
     */
    private const val CLOSE_DISMISS_ATTEMPTS = 2
    private const val CLOSE_DISMISS_SPACING_MS = 600L
    private const val CLOSE_VERIFY_MS = 1_200L
    private const val NUDGE_SETTLE_MS = 2_000L
    private const val NUDGE_MAX_ATTEMPTS = 3
    private const val NUDGE_RETRY_SPACING_MS = 1_500L

    /**
     * How long to wait for the target's session before declaring the launch blocked.
     * Pure so a JVM test can lock the cold/warm split without a Handler.
     *
     * @param priorTitle what the target was playing when we fired — null means nothing was
     *   playing, i.e. the app is cold and has a whole startup ahead of it.
     */
    internal fun pollWindowMsFor(priorTitle: String?): Long =
        if (priorTitle == null) POLL_WINDOW_COLD_MS else POLL_WINDOW_MS

    /**
     * v1.4.15 — the window a launch starts with. A first delivery that carried CLEAR_TASK
     * ([firstFireNeedsRestart]) tore the running task down, so it is judged as the cold start
     * it is (v1.3.37) from the first tick.
     *
     * Before this, it started on the warm 9 s and was only extended once a tick saw the old
     * session `stopped` ([PausedPriorAction.SettleRestart]). Field log 1797909160842, entry
     * 1797902855020: the old session was a LIVE show and kept reporting `playing` on its old
     * title for about 13 s after our restart. Every ordinary clip in the earlier logs had
     * stopped within 2.5 s.
     */
    internal fun firstWindowMsFor(priorTitle: String?, firstFireRestarted: Boolean): Long =
        if (firstFireRestarted) POLL_WINDOW_COLD_MS else pollWindowMsFor(priorTitle)

    /**
     * v1.4.15 — has this launch already used its one CLEAR_TASK escalation (v1.4.5) at fire time?
     *
     * Yes when the first delivery carried CLEAR_TASK. v1.4.6 left the stillPrior re-fire armed
     * anyway, "so a switch that somehow still misses gets its one re-fire". Across every log
     * since v1.4.11 (28 locked switches from a playing YouTube), that second CLEAR_TASK ran
     * exactly once: field log 1797909160842, entry 1797902855020. It went
     * `sessionSeen(playing)` → `refireSwitch(clearTask)` → `restartSettling(stopped)` →
     * `launchBlocked(stillPrior)`. The rider was left with silence and a YouTube session stuck
     * `stopped` on the old show, and the five opens after it all failed on that stuck session.
     * The switches that landed never needed a second restart.
     *
     * The same flag gates the noSession re-fire ([shouldRefireNoSession]), so that one is
     * also off for these launches. Behind the secure keyguard it was already off (v1.4.7).
     * Unlocked, a launch that tore the task down and then lost the session gets no second
     * teardown, and v1.4.5's one-escalation rule says it should not.
     */
    internal fun escalationSpentAtFire(firstFireRestarted: Boolean): Boolean = firstFireRestarted

    /**
     * v1.4.15 — the window end after a plain wake launch: never less than [WAKE_VERIFY_MS]
     * from the wake, never shorter than it already was.
     */
    internal fun windowAfterWake(pollWindowEndAt: Long, nowMs: Long): Long =
        maxOf(pollWindowEndAt, nowMs + WAKE_VERIFY_MS)

    /**
     * v1.4.11 — is this the one launch shape the deep link provably cannot do? Pure so a JVM
     * test can pin the scope of the headless path ([YoutubeMediaBrowser]).
     *
     * Both conditions matter, and each one on its own would be wrong:
     *   * **locked** — an unlocked launch puts YouTube's player on screen, it plays, and
     *     nothing here is broken. Field log 1786763666528 is a clean unlocked run.
     *   * **cold** (`priorTitle == null`) — a WARM YouTube already has its playback service
     *     alive, so the new video reaches that service and starts with no UI needed. Warm
     *     switches land (field log 1794208929620, 3 of 4 on the first delivery); they must
     *     keep using the deep link, which can name an exact video id where the browser can
     *     only search.
     *
     * Field log 1794225000029 is the shape this is for: five cold opens behind a secure
     * keyguard, five `launchBlocked(noSession)`, five `mediaBrowserConnect: connected(token)`.
     */
    internal fun shouldTryMediaBrowser(
        enabled: Boolean, locked: Boolean?, priorTitle: String?,
    ): Boolean = enabled && locked == true && priorTitle == null

    /**
     * v1.4.11 — what a headless start should search for.
     *
     * The full title is the most specific string we hold, so it is far likelier to land on
     * the exact video than the rider's own phrasing ("เพลงชิวๆ" would return anything). Falls
     * back to the webhook's query when no title came through, and to null when we hold
     * neither — nothing to search, so the deep link runs instead.
     */
    internal fun browserSearchTerm(expectedTitle: String?, query: String?): String? =
        expectedTitle?.takeIf { it.isNotBlank() } ?: query?.takeIf { it.isNotBlank() }

    private val mutex = Mutex()
    // `lazy` so pure-JVM tests (which never schedule a nudge) don't trip on
    // Handler(Looper.getMainLooper()) — that call throws in a non-instrumented
    // test because android.os.Looper isn't mocked.
    private val handler: Handler by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var pendingNudge: Runnable? = null
    /** v1.4.4 — the entry the pending nudge writes into, so a cancel can be logged there. */
    @Volatile private var pendingEntry: DebugEntry? = null

    /**
     * v1.3.25 diagnostic breadcrumb for the locked-screen FSI path. [LockLaunchActivity]
     * (the trampoline) runs asynchronously after [openYoutube] returns and has no handle
     * on the pipeline's [DebugEntry], so it can't log directly. It stamps this instead;
     * the nudge reads it via [stampTrampoline] when the poll resolves. Ops are serialized
     * by [mutex] and stale nudges cancelled, so only one launch is ever in flight.
     */
    private class TrampolineCrumb {
        @Volatile var ran: Boolean = false
        @Volatile var launchOk: Boolean = false
    }
    @Volatile private var trampolineCrumb: TrampolineCrumb? = null

    /**
     * Called by [LockLaunchActivity] the moment it runs, reporting whether it managed to
     * startActivity the real YouTube deep link. Lets the next field log tell "FSI demoted,
     * trampoline never ran" (ran stays false) apart from "trampoline ran but the deep link
     * was BAL-dropped" (ran=true, launchOk=false).
     */
    fun onTrampolineResult(launchOk: Boolean) {
        trampolineCrumb?.let {
            it.ran = true
            it.launchOk = launchOk
        }
    }

    /** Copy the FSI trampoline breadcrumb onto [entry] as the nudge resolves. No-op off the FSI path. */
    private fun stampTrampoline(entry: DebugEntry) {
        val crumb = trampolineCrumb ?: return
        entry.fsiTrampolineRan = crumb.ran
        entry.fsiTrampolineLaunchOk = if (crumb.ran) crumb.launchOk else false
    }

    /** v1.4.13 — uptime at which the nudge in flight was scheduled; see [stampResolved]. */
    @Volatile private var nudgeFiredAt: Long = 0L

    /**
     * v1.4.13 — how long the launch took to resolve, either way. The op log has an order but
     * no clock, so field log 1795045364488 could not say whether the restart that landed
     * (entry 1794999406302) took 3 s or 14 s — the one number the wake timing depends on.
     */
    private fun stampResolved(appCtx: Context, entry: DebugEntry) {
        if (nudgeFiredAt > 0L) entry.mediaResolvedMs = SystemClock.uptimeMillis() - nudgeFiredAt
        stampTvHint(appCtx, entry)
    }

    /**
     * v1.4.14 — see [DebugEntry.mediaTvHint]. Read only: the YouTube session's playback type
     * (a cast/TV session reports PLAYBACK_TYPE_REMOTE) and what YouTube has in the shade.
     */
    private fun stampTvHint(appCtx: Context, entry: DebugEntry) {
        entry.mediaTvHint = runCatching {
            val ctrl = MediaSessions.controllerFor(appCtx, MediaSessions.YOUTUBE_PKG)
            val session = when (ctrl?.playbackInfo?.playbackType) {
                null -> "none"
                android.media.session.MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE -> "remote"
                else -> "local"
            }
            val notifs = MotoMediaNotificationListener.describeForDebug(MediaSessions.YOUTUBE_PKG)
            "session=$session;notifs=$notifs"
        }.getOrNull()
    }

    /**
     * v1.3.42 — whether to open videos with the https App Link rather than `vnd.youtube:`.
     * Set from [com.moto.voice.data.AppSettings.youtubeWebLink] by the pipeline before each
     * op, same way [speakPlayConfirmed] works. Default true.
     */
    @Volatile var webLinkPreferred: Boolean = true

    /**
     * v1.4.11 — whether a cold launch behind a locked screen may start YouTube through its
     * MediaBrowserService instead of a deep link. Set from
     * [com.moto.voice.data.AppSettings.youtubeMediaBrowser] by the pipeline before each op,
     * same way [webLinkPreferred] works. Default true; the rider can switch it off without a
     * new build if the headless start ever picks the wrong video on the road.
     */
    @Volatile var browserPreferred: Boolean = true

    /**
     * Whether a successful nudge should speak [ErrorSpeech.MEDIA_PLAY_CONFIRMED].
     * Rider preference — [com.moto.voice.data.AppSettings.confirmMediaStart].
     * Pipeline sets this before each op; default true.
     */
    @Volatile var speakPlayConfirmed: Boolean = true

    /** What an orchestrated op accomplished (or didn't) — spoken/logged by caller. */
    sealed class Result {
        object Success : Result()
        /** Deep link succeeded but the target app's session never registered. */
        object LaunchBlocked : Result()
        /**
         * v1.4.4 — the deep link could not even be fired (no resolvable intent,
         * startActivity threw, or the lock-screen notification could not be posted).
         * Nothing is polling, so the CALLER must speak — the review found both openYoutube
         * call sites discarding the Result, leaving the rider with "กำลังเปิด…" and silence.
         */
        object LaunchFailed : Result()
        /** Target session found + [MediaController.TransportControls] call fired. */
        object CommandDispatched : Result()
        /**
         * v1.4.5 — a non-YouTube target had no session, so all we could do was launch the
         * app by package. It comes up PAUSED: the app is open, nothing is playing. v1.4.4
         * returned [Success] here and left the caller to speak "เล่นแล้ว" over silence; it
         * was filed below the cut until field log 1789561893967 showed `spotify_play`
         * reaching the rider for real.
         */
        object AppLaunchedNotPlaying : Result()
        /** No target could be identified (e.g. seek with no lastOpenedApp). */
        object NoTarget : Result()
        /** No permission to enumerate sessions + no explicit target → nothing safe to do. */
        object NoPermission : Result()
        /** Media-key fallback path used (only when [MediaSessions.hasPermission] is false). */
        data class MediaKeyFallback(val keycode: String) : Result()
    }

    /**
     * Open a YouTube deep link. Consolidates the v1.3.11 openYoutube + v1.3.18
     * pause-not-stop pre-clean + v1.3.19 active nudge into one orchestrated op.
     */
    suspend fun openYoutube(
        context: Context, videoId: String?, query: String?, entry: DebugEntry,
        expectedTitle: String? = null,
    ): Result = mutex.withLock {
        cancelPendingNudge()
        logOp(entry, "openYoutube:${videoId ?: query.orEmpty()}", MediaSessions.YOUTUBE_PKG)
        entry.mediaExpectedTitle = expectedTitle
        entry.screenLocked = isScreenLocked(context)

        // v1.3.21 — capture what YouTube is playing BEFORE we fire the intent. If the
        // session still shows this same title after the poll window, the switch never
        // happened (Background-Activity-Launch block while locked, per field log
        // 1784074856214) and we must NOT resume it — that masked the failure as success.
        val priorCtrl = MediaSessions.controllerFor(context, MediaSessions.YOUTUBE_PKG)
        val priorTitle = sessionTitle(priorCtrl)
        // v1.4.8 — and whether it was actually PLAYING. A paused session behind a secure
        // keyguard is the one shape a CLEAR_TASK must never be fired at; see
        // [clearTaskCanLand].
        val priorPlaying = isActivelyPlaying(priorCtrl?.playbackState?.state)
        // v1.4.1 — diagnostics for the cold-launch failures (see DebugEntry.mediaPriorTitle).
        entry.mediaPriorTitle = priorTitle
        entry.mediaPriorState = priorCtrl?.let { MediaSessions.stateName(it.playbackState?.state) }
        entry.netTransport = runCatching { NetworkState.transportName(context) }.getOrNull()
        // v1.4.2 — see DebugEntry.keyguardSecure / mediaBrowserAvail.
        entry.keyguardSecure = runCatching {
            context.getSystemService(android.app.KeyguardManager::class.java)?.isDeviceSecure
        }.getOrNull()
        entry.screenInteractive = runCatching {
            context.getSystemService(android.os.PowerManager::class.java)?.isInteractive
        }.getOrNull()
        entry.mediaBrowserAvail = runCatching { probeMediaBrowsers(context) }.getOrNull()

        // Rule #1: pre-clean via targeted controller.pause() (NOT media key which
        // would go to Spotify per field-log evidence). Only for YouTube — leaves
        // other apps alone.
        //
        // v1.3.26 (fix 2) — but NOT when the screen is locked. Field log 1784203179701
        // showed locked YouTube→YouTube switches frequently fail to navigate (stillPrior);
        // having paused the current video A first left the rider in DEAD SILENCE. The
        // title-based verify (not isMusicActive) no longer needs a paused baseline, and
        // classify() checks the prior title first so a still-playing A can never
        // false-confirm. Leaving A playing means a failed switch degrades to "old video
        // keeps playing", not silence.
        if (entry.screenLocked != true) prepauseTarget(context, MediaSessions.YOUTUBE_PKG)

        // v1.3.25 — free audio focus before launching YouTube. Field log 1784173407858
        // (morning session, after a BT reconnect) failed EVERY youtube_play with
        // mediaCtrlPkgMiss=com.spotify.music: the helmet auto-resumed Spotify, and with
        // Spotify holding focus YouTube never registered a session (noSession). Pause any
        // foreign player explicitly (Rule #1: targeted controller, never a media key).
        prepauseForeignPlayers(context, entry)

        // v1.4.6 — a WARM switch fires with CLEAR_TASK from the start. Two field logs
        // agree that a plain NEW_TASK delivery to a YouTube task that is already running
        // never navigates: 11/11 stillPrior in 1786104958601, and in 1789637279880 all four
        // warm switches logged sessionSeen(playing) → refireSwitch(clearTask) → confirmed,
        // i.e. the first delivery did nothing and the escalation is what landed every one.
        // We already know at fire time which case this is — priorTitle is non-null exactly
        // when YouTube has a live session — so spending the first delivery on a known no-op
        // costs the rider REFIRE_STILL_PRIOR_MS plus a wasted trampoline for nothing.
        //
        // The stillPrior escalation stays armed: `refired` is untouched here, so a switch
        // that somehow still misses gets its one re-fire exactly as before.
        val behindSecureKeyguard = entry.screenLocked == true && entry.keyguardSecure == true
        val firstFireRestarted = firstFireNeedsRestart(priorTitle, priorPlaying, behindSecureKeyguard)

        // v1.4.11 — headless first, but ONLY where the keyguard is what breaks us. A cold
        // YouTube started behind a secure lock screen never gets a visible window, so it never
        // begins playback and never registers a session; binding to its MediaBrowserService
        // starts audio with no Activity involved. See [YoutubeMediaBrowser] for the field-log
        // proof. Warm switches and unlocked launches are untouched by this branch.
        val browserUsed = tryBrowserLaunch(context, expectedTitle, query, priorTitle, entry)

        if (!browserUsed) {
            val launched = fireYoutubeIntent(
                context, videoId, query, entry, forceRestart = firstFireRestarted,
            )
            if (!launched) {
                // v1.4.4 — never silent (Rule #3). Stamp the entry like a blocked launch so
                // the field log categorizes it, and hand the caller a Result it cannot
                // mistake for "the nudge will speak for me".
                entry.launchBlocked = true
                entry.finishReason = FinishReason.LAUNCH_BLOCKED
                logOp(entry, "openYoutube→launchFailed", MediaSessions.YOUTUBE_PKG)
                return@withLock Result.LaunchFailed
            }
        }

        // Remember what we opened for rule #2 lookups.
        MediaSessionMemory.rememberOpenedApp(MediaSessions.YOUTUBE_PKG, videoId)

        scheduleTargetedNudge(
            context, MediaSessions.YOUTUBE_PKG, expectedTitle, priorTitle, entry,
            videoId = videoId, query = query, firstFireRestarted = firstFireRestarted,
            browserUsed = browserUsed,
        )
        Result.Success
    }

    /**
     * v1.4.11 — attempt the headless start. Returns true when [YoutubeMediaBrowser] dispatched
     * a `playFromSearch`, which means the caller must NOT also fire a deep link now (the nudge
     * holds the deep link in reserve — see `deepLinkPending` in [scheduleTargetedNudge]).
     *
     * Rule #3: every outcome is written to the op log, so a field entry always says which
     * path ran and, when the headless one was refused, why. Nothing here reports success —
     * the same nudge verification judges a browser start exactly as it judges a deep link.
     */
    private suspend fun tryBrowserLaunch(
        context: Context, expectedTitle: String?, query: String?, priorTitle: String?,
        entry: DebugEntry,
    ): Boolean {
        val term = browserSearchTerm(expectedTitle, query)
        if (term == null ||
            !shouldTryMediaBrowser(browserPreferred, entry.screenLocked, priorTitle)
        ) {
            return false
        }
        return when (val outcome = YoutubeMediaBrowser.playFromSearch(context, term)) {
            is YoutubeMediaBrowser.Outcome.Dispatched -> {
                logOp(entry, "browser→playFromSearch", MediaSessions.YOUTUBE_PKG)
                true
            }
            is YoutubeMediaBrowser.Outcome.Failed -> {
                logOp(entry, "browser→${outcome.reason}", MediaSessions.YOUTUBE_PKG)
                false
            }
        }
    }

    /**
     * "เล่นต่อ" — resume playback on target. If target has no session, refire
     * the deep link for [MediaSessionMemory.lastVideoId] rather than play() into
     * a random session.
     *
     * @param appHint app name the rider explicitly said ("youtube" / "spotify"),
     *   or null when the rider said "เล่นต่อ" alone.
     */
    suspend fun playContinue(
        context: Context, appHint: String?, entry: DebugEntry,
    ): Result = mutex.withLock {
        cancelPendingNudge()
        val target = resolveTarget(appHint) ?: MediaSessions.YOUTUBE_PKG
        logOp(entry, "playContinue", target)

        val ctrl = MediaSessions.controllerFor(context, target)
        if (ctrl != null) {
            entry.mediaCtrlUsed = true
            entry.playbackState = MediaSessions.stateName(ctrl.playbackState?.state)
            runCatching { ctrl.transportControls.play() }
                .onFailure { Log.w(TAG, "playContinue: transportControls.play() failed for $target", it) }
            return@withLock Result.CommandDispatched
        }

        // Target has no session. Rule #2: refire deep link, don't play() into thin air.
        return@withLock when (target) {
            MediaSessions.YOUTUBE_PKG -> {
                val lastVideo = MediaSessionMemory.lastVideoId()
                if (!lastVideo.isNullOrBlank()) {
                    logOp(entry, "playContinue→refireDeeplink", target)
                    // v1.4.4 — verify against the FULL title. currentTitle() is the 60-char
                    // speech title and failed the 70% rule on long titles (review finding).
                    val expectedTitle = MediaSessionMemory.currentVerifyTitle().ifBlank { null }
                    entry.mediaExpectedTitle = expectedTitle
                    entry.screenLocked = isScreenLocked(context)
                    // v1.4.11 — this path never stamped keyguardSecure, so the v1.4.7 gate in
                    // shouldRefireNoSession read "not secure" and fired a CLEAR_TASK restart that
                    // cannot land behind a secure keyguard. Field log 1794225000029, entry
                    // 1794222694408 ("กด Play เลย"): `refireNoSession(clearTask)` with
                    // `mediaBlockedKeyguard: locked=true,secure=false` on a phone whose every
                    // other entry says `keyguardSecure: true`.
                    entry.keyguardSecure = runCatching {
                        context.getSystemService(android.app.KeyguardManager::class.java)?.isDeviceSecure
                    }.getOrNull()
                    // v1.3.25 — same focus-steal guard as openYoutube: we only reach here
                    // because YouTube had no session, so a foreign player (Spotify auto-resumed
                    // on BT reconnect) may be holding audio focus. Pause it before refiring.
                    prepauseForeignPlayers(context, entry)
                    // v1.4.11 — same shape as a cold open (no session, screen locked), so the
                    // same headless-first rule applies; the nudge keeps the deep link in reserve.
                    val browserUsed = tryBrowserLaunch(context, expectedTitle, null, priorTitle = null, entry = entry)
                    if (!browserUsed && !fireYoutubeIntent(context, lastVideo, null, entry)) {
                        entry.launchBlocked = true
                        entry.finishReason = FinishReason.LAUNCH_BLOCKED
                        logOp(entry, "playContinue→launchFailed", target)
                        return@withLock Result.LaunchFailed
                    }
                    // priorTitle = null: we only reach here because YouTube had no active
                    // session, so there's no old video to guard against.
                    scheduleTargetedNudge(
                        context, target, expectedTitle, priorTitle = null, entry = entry,
                        videoId = lastVideo, query = null, firstFireRestarted = false,
                        browserUsed = browserUsed,
                    )
                    Result.Success
                } else {
                    Result.NoTarget
                }
            }
            else -> {
                // Non-YouTube target with no session and no known deep-link — best-effort
                // launch by package name (Play Store apps typically expose a main activity).
                logOp(entry, "playContinue→launchApp", target)
                if (!launchAppByPackage(context, target)) {
                    // v1.4.5 — Rule #3: a launch that never fired is stamped, not silent.
                    entry.launchBlocked = true
                    entry.finishReason = FinishReason.LAUNCH_BLOCKED
                    logOp(entry, "playContinue→launchFailed", target)
                    return@withLock Result.LaunchFailed
                }
                // The app is up but paused — say that, don't claim playback.
                Result.AppLaunchedNotPlaying
            }
        }
    }

    /**
     * "หยุด" — pause every active controller.
     * Rule #1: media key is only allowed on builds without notification-listener
     * permission. With permission, we pause each session by explicit target.
     */
    suspend fun pauseAll(context: Context, entry: DebugEntry): Result = mutex.withLock {
        cancelPendingNudge()
        val hasPerm = MediaSessions.hasPermission(context)
        val controllers = if (hasPerm) MediaSessions.activeControllers(context) else emptyList()
        val targets = controllers.filter { StopSequenceTargets.shouldPauseAtState(it.playbackState?.state) }

        if (targets.isNotEmpty()) {
            entry.mediaCtrlUsed = true
            entry.playbackState = targets.joinToString(",") {
                "${it.packageName.substringAfterLast('.')}=${MediaSessions.stateName(it.playbackState?.state)}"
            }
            targets.forEach { ctrl ->
                logOp(entry, "pauseTarget", ctrl.packageName)
                runCatching { ctrl.transportControls.pause() }
                    .onFailure { Log.w(TAG, "pauseAll: pause() failed for ${ctrl.packageName}", it) }
            }
            return@withLock Result.CommandDispatched
        }

        // Rule #1: no controllers OR no permission → media key ONLY when no permission.
        // With permission, no controllers means the system genuinely has nothing to
        // pause — dispatching MEDIA_PAUSE would wake a random app (the bug we fixed).
        if (!hasPerm) {
            logOp(entry, "pauseAll→mediaKey", "unknown")
            MediaStopper.dispatchExternalPauseOnly(context)
            return@withLock Result.MediaKeyFallback("MEDIA_PAUSE")
        }
        logOp(entry, "pauseAll→noop", null)
        Result.NoTarget
    }

    /**
     * v1.4.14 — "ปิดแอป": stop each target, dismiss its media notification, then check that
     * its session is really gone. See [CloseApps] for why, and for what this can and cannot do
     * (no force-stop exists for another app on Android 14+).
     *
     * Rule #1: only targeted controllers and the target's own notifications; no media key,
     * and nothing at all without notification access (the caller's stop sequence has already
     * done the permission-less pause). Rule #3: every step and the final state per package go
     * to the op log, e.g. `closeApp:stop(paused)[pkg];closeApp→dismiss#1(found=1)[pkg];
     * closeApp→sessionGone(notifLeft=0)[pkg]`.
     */
    suspend fun closeApps(
        context: Context, targetPkgs: List<String>, entry: DebugEntry,
    ): CloseApps.Report = mutex.withLock {
        cancelPendingNudge()
        val appCtx = context.applicationContext
        if (!MediaSessions.hasPermission(appCtx)) {
            logOp(entry, "closeApps→noPermission", targetPkgs.joinToString(","))
            return@withLock CloseApps.Report(emptyMap(), hasPermission = false)
        }

        val hadSession = mutableMapOf<String, Boolean>()
        for (pkg in targetPkgs) {
            val ctrl = MediaSessions.controllerFor(appCtx, pkg)
            hadSession[pkg] = ctrl != null
            if (ctrl == null) continue
            entry.mediaCtrlUsed = true
            logOp(entry, "closeApp:stop(${MediaSessions.stateName(ctrl.playbackState?.state)})", pkg)
            // pause() first: it is what makes a playing app leave the foreground-service state
            // its notification is pinned by. stop() is the "done with it" signal on top.
            runCatching { ctrl.transportControls.pause() }
                .onFailure { Log.w(TAG, "closeApps: pause() failed for $pkg", it) }
            runCatching { ctrl.transportControls.stop() }
                .onFailure { Log.w(TAG, "closeApps: stop() failed for $pkg", it) }
        }

        val running = targetPkgs.filter { hadSession[it] == true }
        if (running.isNotEmpty()) {
            for (attempt in 1..CLOSE_DISMISS_ATTEMPTS) {
                delay(CLOSE_DISMISS_SPACING_MS)
                for (pkg in running) {
                    val found = MotoMediaNotificationListener.dismissMediaNotifications(appCtx, pkg)
                    logOp(entry, "closeApp→dismiss#$attempt(${found?.let { "found=$it" } ?: "listenerUnbound"})", pkg)
                }
            }
            delay(CLOSE_VERIFY_MS)
        }

        val outcomes = LinkedHashMap<String, CloseApps.Outcome>()
        for (pkg in targetPkgs) {
            val after = MediaSessions.controllerFor(appCtx, pkg)
            val outcome = CloseApps.outcome(hadSession[pkg] == true, after != null)
            outcomes[pkg] = outcome
            val left = MotoMediaNotificationListener.mediaNotificationCount(pkg)?.toString() ?: "?"
            val stateAfter = after?.let { MediaSessions.stateName(it.playbackState?.state) }
            logOp(entry, "${CloseApps.opName(outcome, stateAfter)}(notifLeft=$left)", pkg)
        }
        entry.mediaTargetPkg = targetPkgs.joinToString(",")
        entry.playbackState = outcomes.entries.joinToString(",") {
            "${it.key.substringAfterLast('.')}=${it.value.name}"
        }
        CloseApps.Report(outcomes, hasPermission = true)
    }

    /**
     * Seek by [deltaSeconds] on target's controller. Combines v1.3.11 seek-controller
     * path + v1.3.12 auto-resume + v1.3.17 metadata verification into one op.
     */
    suspend fun seek(
        context: Context, deltaSeconds: Int, appHint: String?, entry: DebugEntry,
    ): Result = mutex.withLock {
        // v1.4.4 — seek was the one op that skipped this; an in-flight warm-switch nudge
        // survived the seek and its CLEAR_TASK re-fire then restarted YouTube on top of the
        // position the rider had just been told was set (review finding).
        cancelPendingNudge()
        val target = resolveTarget(appHint) ?: MediaSessionMemory.lastOpenedApp()
        logOp(entry, "seek:${deltaSeconds}s", target ?: "unknown")

        val ctrl = target?.let { MediaSessions.controllerFor(context, it) }
        if (ctrl != null) {
            val pos = ctrl.playbackState?.position ?: 0L
            val newPos = (pos + deltaSeconds * 1000L).coerceAtLeast(0L)
            entry.mediaCtrlUsed = true
            entry.playbackState = MediaSessions.stateName(ctrl.playbackState?.state)
            runCatching { ctrl.transportControls.seekTo(newPos) }
            // v1.3.12 auto-resume — seek doesn't imply play, so kick play() after.
            runCatching { ctrl.transportControls.play() }
            return@withLock Result.CommandDispatched
        }

        // No target session. Rule #1: media key ONLY when no permission.
        if (!MediaSessions.hasPermission(context)) {
            logOp(entry, "seek→mediaKey", "unknown")
            MediaStopper.dispatchMediaSeek(context, forward = deltaSeconds >= 0)
            delay(200L)
            MediaStopper.dispatchMediaPlay(context)
            return@withLock Result.MediaKeyFallback(
                if (deltaSeconds >= 0) "MEDIA_FAST_FORWARD" else "MEDIA_REWIND"
            )
        }
        Result.NoTarget
    }

    // ─── Internal helpers ─────────────────────────────────────────────────────

    /**
     * Rule #2 target resolution:
     *   * explicit rider hint wins,
     *   * otherwise [MediaSessionMemory.lastOpenedApp],
     *   * otherwise null → caller decides fallback.
     *
     * `internal` so JVM tests can exercise the mapping without needing a live
     * [android.content.Context] or [MediaSession]. This is pure logic — the only
     * side effect is a read of [MediaSessionMemory.lastOpenedApp].
     */
    internal fun resolveTarget(appHint: String?): String? {
        appHint?.let { hint ->
            val normalized = hint.lowercase().trim()
            return when {
                normalized.contains("youtube") || normalized.contains("ยูทูป") || normalized.contains("ยูทูบ") ->
                    MediaSessions.YOUTUBE_PKG
                normalized.contains("spotify") || normalized.contains("สปอติฟาย") ->
                    SPOTIFY_PKG
                else -> null
            }
        }
        return MediaSessionMemory.lastOpenedApp()
    }

    /**
     * v1.3.25 — pause every OTHER app that is actively PLAYING/BUFFERING before we
     * launch YouTube, so YouTube can take audio focus. The rider's helmet auto-resumes
     * Spotify on every BT reconnect (field log 1784173407858), and a foreign player
     * holding focus is the leading suspect for YouTube's session never appearing.
     * Rule #1: each pause targets an explicit controller — never a media key. Records
     * what we paused into [DebugEntry.mediaForeignPaused] to confirm the hypothesis in
     * the next field log.
     */
    private suspend fun prepauseForeignPlayers(context: Context, entry: DebugEntry) {
        val foreign = foreignActivePlayers(context)
        if (foreign.isEmpty()) return
        entry.mediaForeignPaused = foreign.joinToString(",") {
            "${it.packageName}=${MediaSessions.stateName(it.playbackState?.state)}"
        }
        foreign.forEach { ctrl ->
            logOp(entry, "prepauseForeign", ctrl.packageName)
            Log.d(TAG, "prepauseForeignPlayers: pausing ${ctrl.packageName} to free focus for YouTube")
            runCatching { ctrl.transportControls.pause() }
                .onFailure { Log.w(TAG, "prepauseForeignPlayers: pause() failed for ${ctrl.packageName}", it) }
        }
        delay(300L)
    }

    /**
     * Non-YouTube sessions actively PLAYING/BUFFERING right now — the foreign players
     * that can hold audio focus away from YouTube. Shared by the launch-instant
     * [prepauseForeignPlayers] and the per-tick re-pause inside [scheduleTargetedNudge].
     */
    private fun foreignActivePlayers(
        context: Context,
    ): List<android.media.session.MediaController> =
        MediaSessions.activeControllers(context).filter {
            isForeignPackage(it.packageName, context.packageName) &&
                (it.playbackState?.state == PlaybackState.STATE_PLAYING ||
                    it.playbackState?.state == PlaybackState.STATE_BUFFERING)
        }

    /**
     * v1.4.4 — a "foreign" player is neither the target (YouTube) nor US. Our own
     * FmPlayerService registers a media3 session under the app's package; without this
     * check the per-tick re-pause killed the radio every 500 ms while a YouTube nudge was
     * still polling (review finding).
     */
    internal fun isForeignPackage(pkg: String?, selfPkg: String?): Boolean =
        pkg != null && pkg != MediaSessions.YOUTUBE_PKG && pkg != selfPkg

    /** Pause the [targetPkg] session directly. No-op if the controller doesn't exist. */
    private suspend fun prepauseTarget(context: Context, targetPkg: String) {
        val ctrl = MediaSessions.controllerFor(context, targetPkg) ?: return
        val state = ctrl.playbackState?.state ?: return
        val shouldPause = state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING
        if (!shouldPause) return
        Log.d(TAG, "prepauseTarget: pausing $targetPkg (state=${MediaSessions.stateName(state)})")
        runCatching { ctrl.transportControls.pause() }
        delay(300L)
    }

    /**
     * Build the best YouTube Intent for [videoId] or [query] (app deep link → web
     * fallback; search intent → web results). Returns null when there's nothing to open.
     * Split out of [fireYoutubeIntent] so both the direct-launch and over-lock-screen
     * paths choose the exact same target.
     */
    /**
     * v1.4.2 — does [pkg] declare a MediaBrowserService? Needs the manifest `<queries>`.
     * "absent" when the package is not installed at all.
     */
    private fun probeMediaBrowsers(context: Context): String {
        val pm = context.packageManager
        fun probe(pkg: String): String {
            val installed = runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess
            if (!installed) return "absent"
            val svc = Intent("android.media.browse.MediaBrowserService").setPackage(pkg)
            return runCatching { pm.queryIntentServices(svc, 0).isNotEmpty() }.getOrDefault(false).toString()
        }
        return "yt=${probe(MediaSessions.YOUTUBE_PKG)},ytm=${probe(YOUTUBE_MUSIC_PKG)}"
    }

    /**
     * v1.4.7 — try to CONNECT to [targetPkg]'s MediaBrowserService and record what happened.
     *
     * Field log 1789649814596 established that re-delivering the deep link cannot start
     * playback behind a secure keyguard: YouTube holds the video loaded and only plays once
     * its Activity resumes, which is what the rider saw when he unlocked. A MediaBrowser
     * connection would reach YouTube's session without its Activity ever resuming — but
     * [probeMediaBrowsers] only ever asked whether the service is DECLARED, and `yt=true` has
     * sat in the log since v1.4.2 with nobody checking whether it will talk to us. YouTube's
     * is built for Android Auto and may well refuse an unknown caller.
     *
     * So: measure first (ห้ามแก้ก่อนพิสูจน์). This connects, writes the outcome, and
     * disconnects. **Nothing is dispatched through it** — if the next log says `refused` the
     * lead is closed for good, and if it says `connected(token)` we have a real fix to build.
     *
     * Framework [android.media.browse.MediaBrowser], not the androidx wrapper, so this adds
     * no dependency. Runs on the nudge's Handler, i.e. the main thread, as it requires.
     */
    private fun probeMediaBrowserConnect(appCtx: Context, targetPkg: String, entry: DebugEntry) {
        val svcIntent = Intent("android.media.browse.MediaBrowserService").setPackage(targetPkg)
        val service = runCatching {
            appCtx.packageManager.queryIntentServices(svcIntent, 0).firstOrNull()?.serviceInfo
        }.getOrNull()
        if (service == null) {
            entry.mediaBrowserConnect = "noService"
            return
        }
        val component = ComponentName(service.packageName, service.name)
        var browser: android.media.browse.MediaBrowser? = null
        val callback = object : android.media.browse.MediaBrowser.ConnectionCallback() {
            override fun onConnected() {
                val token = runCatching { browser?.sessionToken }.getOrNull()
                entry.mediaBrowserConnect = if (token != null) "connected(token)" else "connected(noToken)"
                Log.w(TAG, "mediaBrowser probe: CONNECTED to $component token=${token != null}")
                runCatching { browser?.disconnect() }
            }

            override fun onConnectionFailed() {
                entry.mediaBrowserConnect = "refused"
                Log.w(TAG, "mediaBrowser probe: $component refused the connection")
                runCatching { browser?.disconnect() }
            }

            override fun onConnectionSuspended() {
                entry.mediaBrowserConnect = "suspended"
                runCatching { browser?.disconnect() }
            }
        }
        browser = runCatching {
            android.media.browse.MediaBrowser(appCtx, component, callback, null)
        }.getOrNull()
        if (browser == null) {
            entry.mediaBrowserConnect = "ctorFailed"
            return
        }
        // Overwritten by whichever callback lands; "connecting" surviving into the export
        // means neither ever did, which is itself the answer.
        entry.mediaBrowserConnect = "connecting"
        runCatching { browser.connect() }.onFailure {
            entry.mediaBrowserConnect = "connectThrew:${it.javaClass.simpleName}"
            Log.w(TAG, "mediaBrowser probe: connect() threw", it)
        }
    }

    private const val YOUTUBE_MUSIC_PKG = "com.google.android.apps.youtube.music"

    private fun buildYoutubeIntent(
        context: Context, videoId: String?, query: String?, forceRestart: Boolean = false,
        entry: DebugEntry? = null,
    ): Intent? {
        // v1.3.36 — CLEAR_TASK (only legal alongside NEW_TASK) tears down YouTube's existing
        // task and starts it fresh at the requested video. That is the difference between the
        // re-fire and the first attempt: a plain NEW_TASK delivered to a task that is already
        // running just brings that task forward — Android does not deliver the new intent, so
        // the deep link is dropped on the floor while startActivity still returns normally.
        // That is exactly the 11-in-a-row stillPrior signature in field log 1786104958601.
        val restartFlag = if (forceRestart) Intent.FLAG_ACTIVITY_CLEAR_TASK else 0
        fun view(uri: Uri) =
            Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or restartFlag)
        val pm = context.packageManager
        if (videoId != null) {
            // v1.3.42 — prefer the https App Link over the vnd.youtube: custom scheme; see
            // AppSettings.youtubeWebLink for the evidence. Package-targeted so no chooser can
            // appear, and we only use it if YouTube actually claims it — otherwise this falls
            // through to exactly what shipped before.
            // v1.4.2 — log WHICH form fires. Until the manifest <queries> block landed in this
            // same version, every resolveActivity() here most likely answered null on the
            // rider's Android 14 phone, i.e. the untargeted https fallback was what ran.
            if (webLinkPreferred) {
                val web = view(Uri.parse("https://www.youtube.com/watch?v=$videoId"))
                    .setPackage(MediaSessions.YOUTUBE_PKG)
                if (web.resolveActivity(pm) != null) {
                    entry?.let { logOp(it, "link→webTargeted", MediaSessions.YOUTUBE_PKG) }
                    return web
                }
            }
            val app = view(Uri.parse("vnd.youtube:$videoId"))
            val web = view(Uri.parse("https://www.youtube.com/watch?v=$videoId"))
            return if (app.resolveActivity(pm) != null) {
                entry?.let { logOp(it, "link→vnd", MediaSessions.YOUTUBE_PKG) }
                app
            } else {
                entry?.let { logOp(it, "link→webUntargeted", MediaSessions.YOUTUBE_PKG) }
                web
            }
        }
        val q = query?.takeIf { it.isNotBlank() } ?: return null
        val search = Intent(Intent.ACTION_SEARCH).apply {
            setPackage(MediaSessions.YOUTUBE_PKG)
            putExtra("query", q)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or restartFlag)
        }
        return if (search.resolveActivity(pm) != null) {
            entry?.let { logOp(it, "link→search", MediaSessions.YOUTUBE_PKG) }
            search
        } else {
            entry?.let { logOp(it, "link→searchWeb", MediaSessions.YOUTUBE_PKG) }
            view(Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(q)}"))
        }
    }

    /**
     * Fire the YouTube launch. When the screen is LOCKED and we hold USE_FULL_SCREEN_INTENT,
     * route through [LockScreenLauncher] so the deep link isn't silently BAL-dropped (field
     * logs 1784078976959 / 1784082476746). Otherwise start it directly.
     */
    private fun fireYoutubeIntent(
        context: Context, videoId: String?, query: String?, entry: DebugEntry,
        forceRestart: Boolean = false,
    ): Boolean {
        val target = buildYoutubeIntent(context, videoId, query, forceRestart, entry) ?: run {
            entry.error = ((entry.error ?: "") + " youtube_launch_failed").trim()
            return false
        }
        val locked = isScreenLocked(context) == true
        if (locked && LockScreenLauncher.canUseFullScreenIntent(context)) {
            logOp(entry, "launch→fullScreenIntent", MediaSessions.YOUTUBE_PKG)
            // v1.3.25 diagnostic — arm a fresh breadcrumb the trampoline will stamp when
            // (if) the OS honors the FSI. Reset BEFORE posting so a demoted FSI leaves
            // ran=false, which the nudge reads as "trampoline never launched".
            trampolineCrumb = TrampolineCrumb()
            val posted = LockScreenLauncher.launchOverLockScreen(context, target)
            if (!posted) entry.error = ((entry.error ?: "") + " fsi_notify_failed").trim()
            return posted
        }
        if (locked) {
            // Locked but no full-screen-intent permission → the direct start will likely be
            // BAL-dropped; mark it so the log + rider know to grant the permission.
            logOp(entry, "launch→startActivity(lockedNoFsiPerm)", MediaSessions.YOUTUBE_PKG)
            entry.error = ((entry.error ?: "") + " no_fsi_permission").trim()
        }
        return runCatching { context.startActivity(target) }.isSuccess.also {
            if (!it) entry.error = ((entry.error ?: "") + " youtube_launch_failed").trim()
        }
    }

    private fun launchAppByPackage(context: Context, packageName: String): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    /**
     * Schedule an active nudge that polls [targetPkg]'s controller and calls play()
     * on the target directly — never on other apps' sessions. If no controller
     * ever appears, mark [DebugEntry.launchBlocked] and speak the honest TTS.
     */
    private fun scheduleTargetedNudge(
        context: Context, targetPkg: String,
        expectedTitle: String?, priorTitle: String?, entry: DebugEntry,
        videoId: String?, query: String?,
        /** v1.4.8 — whether the first delivery already carried CLEAR_TASK (see [firstFireNeedsRestart]). */
        firstFireRestarted: Boolean,
        /** v1.4.11 — the launch went through [YoutubeMediaBrowser]; no deep link has been fired yet. */
        browserUsed: Boolean = false,
    ) {
        val appCtx = context.applicationContext
        // v1.4.4 — uptimeMillis, the clock Handler.postDelayed and NudgeDecider run on. The
        // wall clock kept ticking through a deep sleep between two 500 ms ticks and expired
        // the window with almost no CPU time spent (review finding).
        val pollStartAt = SystemClock.uptimeMillis() + POLL_INITIAL_DELAY_MS
        // var: a CLEAR_TASK re-fire restarts YouTube from scratch and gets the window
        // extended below — v1.3.36 shipped the escalation but kept judging it on the warm
        // clock, so it was declared failed while it was still working.
        // v1.4.15 — a first delivery that already carried CLEAR_TASK is a cold start from the
        // first tick (v1.3.37), not only once the poll happens to see it `stopped`; see
        // [firstWindowMsFor].
        var pollWindowEndAt = pollStartAt + firstWindowMsFor(priorTitle, firstFireRestarted)
        val refireAt = pollStartAt + REFIRE_STILL_PRIOR_MS
        val refireNoSessionAt = pollStartAt + REFIRE_NO_SESSION_MS
        var playAttempts = 0
        var lastPlayAttemptAt = 0L
        // v1.4.5 — ONE escalation per launch, shared by both branches that can ask for it
        // (stillPrior and noSession). Two CLEAR_TASK restarts racing each other would be a
        // re-fire war, which is the failure mode v1.3.36 already paid for once.
        // v1.4.15 — and a first delivery WITH CLEAR_TASK (v1.4.6) is that one escalation; see
        // [escalationSpentAtFire].
        var refired = escalationSpentAtFire(firstFireRestarted)
        /**
         * v1.4.11 — a headless start still owes us the deep link if it produced nothing. True
         * only on a browser launch, consumed once. See the poll body.
         */
        var deepLinkPending = browserUsed
        // v1.4.10 — set once when a paused/stopped prior session turns out to be our own
        // CLEAR_TASK first delivery settling (see pausedPriorAction); extends the window once.
        var restartSettling = false
        // v1.4.13 — one plain launch to wake a restart that is stuck `stopped`; see
        // [WAKE_SETTLING_RESTART_MS]. Separate from `refired`: this one never tears anything down.
        var restartWoken = false
        val wakeRestartAt = pollStartAt + WAKE_SETTLING_RESTART_MS
        // v1.4.15 — the same kind of plain wake, for a prior the RIDER left paused/stopped; see
        // [pausedPriorAction]. Its own flag so each rule's "once" stays readable on its own.
        var pausedWoken = false
        nudgeFiredAt = SystemClock.uptimeMillis()
        // v1.4.2 — did the target EVER show a session during this window? Field log
        // 1789518388540 (entry 1789518322022): the poll saw YouTube PLAYING the right video
        // mid-window (mediaActualTitle / playbackState were stamped), then the session was
        // gone by window end and the rider heard "เปิดไม่สำเร็จ" — for a video that HAD
        // started. "It started and then stopped" is a different fact from "it never
        // appeared", and it points at the keyguard (YouTube pauses when its player is not
        // visible), so it gets its own reason and its own line.
        var sawSession = false
        // v1.4.4 — sawSession fires on ANY controller, which on a warm switch is the PRIOR
        // video's session, so "sessionLost" was reachable for switches that never landed and
        // the rider was told "it opened and then stopped" about a video that never opened
        // (review finding). sessionLost now needs a session that was demonstrably not the
        // old one — see [countsAsNewSession]. sawSession stays for the sessionSeen op log.
        var sawNewSession = false
        // v1.3.31 — packages we've already logged a mid-window re-pause for (log once each).
        val foreignRepaused = mutableSetOf<String>()
        lateinit var poll: Runnable
        poll = Runnable {
            // v1.3.31 — the launch-instant prepause is a single snapshot. Field log
            // 1784768501667 proved Spotify auto-resumes AFTER that snapshot on a BT
            // reconnect (the morning noSession cluster) so it was never caught —
            // prepauseForeign never fired, yet Spotify held a session at block time and
            // YouTube never registered one. Re-check every tick and pause any foreign
            // player that (re)started so YouTube can take focus. Rule #1: targeted
            // controller.pause(), never a media key. Log once per pkg; keep pausing while
            // it keeps resuming. The 9s window bounds the pause-war; on window end the
            // ctrl==null branch still declares noSession honestly.
            for (fc in foreignActivePlayers(appCtx)) {
                val pkg = fc.packageName
                if (foreignRepaused.add(pkg)) {
                    logOp(entry, "repauseForeign", pkg)
                    entry.mediaForeignPaused =
                        (entry.mediaForeignPaused?.let { "$it," } ?: "") +
                            "$pkg=${MediaSessions.stateName(fc.playbackState?.state)}"
                    Log.w(TAG, "nudge: foreign $pkg resumed mid-window — re-pausing to free focus for YouTube")
                }
                runCatching { fc.transportControls.pause() }
            }
            // v1.4.11 — the live lookup stays authoritative; the browser's own controller is
            // the fallback for a phone that never granted notification-listener access. There,
            // controllerFor() is null by definition, and without this the nudge would read a
            // perfectly good headless start as "no session" and fire a deep link on top of
            // music that had already begun.
            val ctrl = MediaSessions.controllerFor(appCtx, targetPkg)
                ?: (if (browserUsed) YoutubeMediaBrowser.activeController() else null)

            // v1.4.11 — the headless start gets REFIRE_STILL_PRIOR_MS to show something. If
            // nothing is playing or buffering by then, fire the deep link ONCE and give it a
            // cold start's worth of time from this moment. The two paths are complementary
            // rather than redundant: YouTube may accept the bind and then ignore the search,
            // and the deep link now runs against a YouTube the browser attempt has already
            // warmed — the state in which the morning entry of field log 1794208929620
            // (1794187133692) landed a cold locked open on play#1..3.
            if (deepLinkPending && SystemClock.uptimeMillis() >= refireAt) {
                deepLinkPending = false
                if (!isActivelyPlaying(ctrl?.playbackState?.state) && (videoId != null || query != null)) {
                    logOp(entry, "browser→fallbackDeeplink", targetPkg)
                    Log.w(TAG, "nudge: headless start produced nothing — falling back to the deep link")
                    fireYoutubeIntent(appCtx, videoId, query, entry)
                    pollWindowEndAt = SystemClock.uptimeMillis() + POLL_WINDOW_COLD_MS
                }
            }

            if (ctrl == null) {
                // Rule #1: NO media-key fallback here. If YouTube's session isn't there,
                // dispatching MEDIA_PLAY would wake Spotify (per field log 1784028862496).
                //
                // v1.4.5 — but do not just wait out the window either. Field log
                // 1789561893967 has six consecutive launches that died here having never
                // seen a session, each one rescued by the rider repeating himself. Escalate
                // ONCE the way the stillPrior branch does — CLEAR_TASK tears down a YouTube
                // task that came up behind the keyguard without ever resuming (so it never
                // registered a session) and starts it again at the requested video. See
                // [REFIRE_NO_SESSION_MS].
                //
                // Gated on !sawSession: if a session DID appear and then vanished, the honest
                // "it opened and then stopped" line is more useful to the rider than a restart
                // that will hit the same keyguard again.
                if (shouldRefireNoSession(
                        alreadyRefired = refired,
                        sawSession = sawSession,
                        nowMs = SystemClock.uptimeMillis(),
                        refireAt = refireNoSessionAt,
                        haveLinkTarget = videoId != null || query != null,
                        // Live, not the fire-time stamp: if the rider unlocked mid-window the
                        // escalation becomes worth trying again.
                        behindSecureKeyguard = isScreenLocked(appCtx) == true &&
                            entry.keyguardSecure == true,
                    )
                ) {
                    refired = true
                    logOp(entry, "nudge→refireNoSession(clearTask)", targetPkg)
                    Log.w(TAG, "nudge: $targetPkg never registered a session — re-firing deep link with CLEAR_TASK")
                    fireYoutubeIntent(appCtx, videoId, query, entry, forceRestart = true)
                    // A CLEAR_TASK restart is a full cold start, so it gets a cold start's
                    // budget from this moment — same reasoning as the v1.3.37 stillPrior fix.
                    pollWindowEndAt = SystemClock.uptimeMillis() + POLL_WINDOW_COLD_MS
                }
                // If the poll window has elapsed with no controller, mark launch_blocked.
                if (SystemClock.uptimeMillis() >= pollWindowEndAt) {
                    declareLaunchBlocked(
                        appCtx, targetPkg, entry,
                        reason = if (sawNewSession) "sessionLost" else "noSession",
                    )
                    return@Runnable
                }
                handler.postDelayed(poll, POLL_INTERVAL_MS)
                return@Runnable
            }
            val state = ctrl.playbackState?.state
            entry.playbackState = MediaSessions.stateName(state)
            entry.mediaCtrlUsed = true
            if (!sawSession) {
                sawSession = true
                logOp(entry, "nudge→sessionSeen(${MediaSessions.stateName(state)})", targetPkg)
            }

            // v1.3.21 — verify by TITLE, not mediaId (YouTube leaves mediaId blank). The
            // decisive signal is whether the title moved away from what was playing before
            // we fired the intent. STILL_PRIOR after the window = the switch was blocked.
            val currentTitle = sessionTitle(ctrl)
            entry.mediaActualTitle = currentTitle
            val verdict = YoutubeVerify.classify(currentTitle, priorTitle, expectedTitle)
            if (!sawNewSession && countsAsNewSession(verdict, priorTitle)) sawNewSession = true
            val windowExhausted = SystemClock.uptimeMillis() >= pollWindowEndAt

            if (verdict == YoutubeVerify.Verdict.STILL_PRIOR) {
                // The session is still showing the OLD video — the requested switch did not
                // land. Do NOT play() it (that would resume the wrong video and fake success).
                //
                // v1.3.26 (fix 1) — a locked YouTube→YouTube switch often doesn't navigate on
                // the FIRST deep-link delivery: YouTube is already the running task and a bare
                // vnd.youtube:VID (NEW_TASK) gets handed to it without a fresh navigation.
                // Field log 1784203179701 proved the rider's manual "say it again" lands the
                // switch — so re-fire the SAME deep link ONCE, mid-window, automating that.
                //
                // v1.3.36 — and the re-fire now ESCALATES. Repeating the same intent was
                // proven useless (11/11 stillPrior in field log 1786104958601, each after a
                // refireSwitch); this one adds CLEAR_TASK so YouTube's running task is torn
                // down and restarted at the requested video instead of merely being brought
                // forward. Logged under a distinct op name so the next field log says which
                // kind of re-fire ran.
                // v1.4.8 — but NOT at a target that is paused or stopped behind a secure
                // keyguard. Field log 1789697284287, entries 1789695568166 → 1789695850981: the
                // rider paused YouTube from the helmet, then asked for a different clip four
                // times. Every attempt: `sessionSeen(paused|stopped)` → CLEAR_TASK →
                // `launchBlocked(stillPrior)`, and the state went paused → stopped after the
                // first one — the restart tore down a task that, behind the keyguard, could
                // never come back up (v1.4.7's finding), so his Play/Pause button went dead
                // too. A CLEAR_TASK here cannot land AND costs him the session he still had.
                // Both warm switches in the same log with the target PLAYING landed on the
                // first delivery, so this is precisely the paused case and nothing wider.
                //
                // If the first delivery did not restart either (the gate said no at fire
                // time), v1.4.8 treated the plain intent as a known no-op and gave the honest
                // answer at refireAt. v1.4.15 found it queued rather than lost, and sends it
                // once more first; see [pausedPriorAction].
                val targetPlaying = isActivelyPlaying(state)
                val behindSecure = isScreenLocked(appCtx) == true && entry.keyguardSecure == true
                if (!clearTaskCanLand(targetPlaying, behindSecure)) {
                    // v1.4.10 — but WHO stopped it? Field log 1794208929620, entry
                    // 1794188420595: `mediaPriorState: playing` at fire time, so the v1.4.6 rule
                    // fired the first delivery WITH CLEAR_TASK — and the very first poll tick
                    // then saw `sessionSeen(stopped)` on the old title. That `stopped` is OUR
                    // restart in flight, not the rider's pause, yet this gate read the live
                    // state, took the v1.4.8 paused branch, sat out the warm 9 s window and spoke
                    // SWITCH_NEEDS_UNLOCK: "คลิปที่หยุดไว้เปลี่ยนตอนจอล็อคไม่ได้" to a rider who
                    // had paused nothing. 77 s later (entry 1794188497352) he asked for the same
                    // clip, screen still locked, and it went `sessionSeen(stopped)` → `confirmed`.
                    // The v1.4.8 case is told apart by the fire-time stamp: `firstFireRestarted`
                    // is true exactly when the target was PLAYING when we fired. Then the restart
                    // is a cold start (v1.3.37) and gets a cold start's window; if it still has
                    // not landed by then, the honest line is SWITCH_NOT_LANDED — "say it again",
                    // which is what worked in this log — never the paused-clip line.
                    when (pausedPriorAction(
                        firstFireRestarted = firstFireRestarted,
                        nowMs = SystemClock.uptimeMillis(),
                        refireAt = refireAt,
                        windowExhausted = windowExhausted,
                        alreadyWoken = pausedWoken,
                        haveLinkTarget = videoId != null || query != null,
                    )) {
                        PausedPriorAction.SettleRestart -> {
                            if (!restartSettling) {
                                restartSettling = true
                                logOp(entry, "nudge→restartSettling(${MediaSessions.stateName(state)})", targetPkg)
                                Log.w(TAG, "nudge: $targetPkg ${MediaSessions.stateName(state)} after our CLEAR_TASK first delivery — cold-start window")
                                pollWindowEndAt = maxOf(pollWindowEndAt, pollStartAt + POLL_WINDOW_COLD_MS)
                            }
                            // v1.4.13 — still stopped on the old title this far in: the
                            // restart has the clip loaded and is waiting for one more launch
                            // (field log 1795045364488, see [WAKE_SETTLING_RESTART_MS]). Send
                            // the SAME link once, plain — no CLEAR_TASK, so nothing is torn
                            // down and a restart that was about to land is only brought
                            // forward. The title check below still judges the result.
                            if (shouldWakeSettlingRestart(
                                    alreadyWoken = restartWoken,
                                    nowMs = SystemClock.uptimeMillis(),
                                    wakeAt = wakeRestartAt,
                                    haveLinkTarget = videoId != null || query != null,
                                )
                            ) {
                                restartWoken = true
                                logOp(
                                    entry,
                                    "nudge→wakeRestart(plain)@${SystemClock.uptimeMillis() - nudgeFiredAt}ms",
                                    targetPkg,
                                )
                                Log.w(TAG, "nudge: $targetPkg still ${MediaSessions.stateName(state)} after our restart — one plain launch to wake it")
                                fireYoutubeIntent(appCtx, videoId, query, entry)
                                // v1.4.15 — a late wake keeps the room the working ones had.
                                pollWindowEndAt = windowAfterWake(pollWindowEndAt, SystemClock.uptimeMillis())
                            }
                            if (SystemClock.uptimeMillis() >= pollWindowEndAt) {
                                declareLaunchBlocked(appCtx, targetPkg, entry, reason = "stillPrior")
                                return@Runnable
                            }
                            handler.postDelayed(poll, POLL_INTERVAL_MS)
                            return@Runnable
                        }
                        PausedPriorAction.WakePaused -> {
                            // v1.4.15 — the rider's own paused/stopped prior: send the SAME link
                            // once more, plain, instead of giving up at refireAt. See
                            // [pausedPriorAction] for the log lines. A plain launch tears nothing
                            // down, so v1.4.8's reason for never restarting this shape still holds.
                            // It counts as this launch's one escalation: if it resumes the old
                            // clip instead, the rider hears that clip and the "say it again" line,
                            // never a CLEAR_TASK on top of it.
                            pausedWoken = true
                            refired = true
                            logOp(
                                entry,
                                "nudge→wakePaused(plain)@${SystemClock.uptimeMillis() - nudgeFiredAt}ms",
                                targetPkg,
                            )
                            Log.w(TAG, "nudge: $targetPkg ${MediaSessions.stateName(state)} on the old title — one plain launch to wake it")
                            fireYoutubeIntent(appCtx, videoId, query, entry)
                            pollWindowEndAt = windowAfterWake(pollWindowEndAt, SystemClock.uptimeMillis())
                            handler.postDelayed(poll, POLL_INTERVAL_MS)
                            return@Runnable
                        }
                        PausedPriorAction.GiveUpNeedsUnlock -> {
                            logOp(entry, "nudge→switchNeedsUnlock(${MediaSessions.stateName(state)})", targetPkg)
                            declareLaunchBlocked(appCtx, targetPkg, entry, reason = "stillPriorPaused")
                            return@Runnable
                        }
                        PausedPriorAction.KeepPolling -> {
                            handler.postDelayed(poll, POLL_INTERVAL_MS)
                            return@Runnable
                        }
                    }
                }
                if (!refired && SystemClock.uptimeMillis() >= refireAt &&
                    (videoId != null || query != null)
                ) {
                    refired = true
                    logOp(entry, "nudge→refireSwitch(clearTask)", targetPkg)
                    Log.w(TAG, "nudge: $targetPkg still on prior video — re-firing deep link with CLEAR_TASK")
                    fireYoutubeIntent(appCtx, videoId, query, entry, forceRestart = true)
                    // v1.3.37 — CLEAR_TASK works, we were just judging it on the wrong clock.
                    // Field log 1786178611552: entry 1786164662718 declared stillPrior, and the
                    // NEXT interaction 57s later found YouTube playing -CXDKsZY80I — exactly the
                    // video that "failed". Tearing the task down and starting it again is a full
                    // cold start, so give it a cold start's worth of time from this moment.
                    pollWindowEndAt = SystemClock.uptimeMillis() + POLL_WINDOW_COLD_MS
                }
                // Give it until the window ends in case the new video is still loading; then
                // speak the honest "can't open while locked" instead.
                if (windowExhausted) {
                    declareLaunchBlocked(appCtx, targetPkg, entry, reason = "stillPrior")
                    return@Runnable
                }
                handler.postDelayed(poll, POLL_INTERVAL_MS)
                return@Runnable
            }

            if (state == PlaybackState.STATE_PLAYING) {
                val decision = playingDecision(
                    verdict = verdict,
                    expectedKnown = !expectedTitle.isNullOrBlank(),
                    windowExhausted = windowExhausted,
                )
                when (decision) {
                    PlayingDecision.Confirm -> {
                        stampTrampoline(entry)
                        stampResolved(appCtx, entry)
                        logOp(entry, "nudge→confirmed", targetPkg)
                        Log.d(TAG, "nudge: $targetPkg playing, verdict=$verdict title=\"$currentTitle\" — confirmed")
                        if (speakPlayConfirmed && audioIsSettled(appCtx)) {
                            speakOutOfPipeline(appCtx, ErrorSpeech.MEDIA_PLAY_CONFIRMED)
                        }
                        pendingNudge = null
                        return@Runnable
                    }
                    PlayingDecision.WrongVideo -> {
                        // Playing, but not what was asked for — see [playingDecision].
                        Log.w(TAG, "nudge: $targetPkg playing the WRONG title: want=\"$expectedTitle\" got=\"$currentTitle\"")
                        declareLaunchBlocked(appCtx, targetPkg, entry, reason = "wrongVideo")
                        return@Runnable
                    }
                    PlayingDecision.KeepPolling -> {
                        handler.postDelayed(poll, POLL_INTERVAL_MS)
                        return@Runnable
                    }
                }
            }
            when (NudgeDecider.decide(
                state = state,
                nowMs = SystemClock.uptimeMillis(),
                pollStartAt = pollStartAt,
                pollWindowEndAt = pollWindowEndAt,
                playAttempts = playAttempts,
                lastPlayAttemptAt = lastPlayAttemptAt,
                maxAttempts = NUDGE_MAX_ATTEMPTS,
                settleMs = NUDGE_SETTLE_MS,
                retrySpacingMs = NUDGE_RETRY_SPACING_MS,
            )) {
                NudgeDecider.Action.PlayNow -> {
                    playAttempts++
                    lastPlayAttemptAt = SystemClock.uptimeMillis()
                    entry.youtubeNudged = true
                    logOp(entry, "nudge→play#$playAttempts", targetPkg)
                    Log.w(TAG, "nudge: state=${MediaSessions.stateName(state)} — controller.play() attempt $playAttempts/$NUDGE_MAX_ATTEMPTS on $targetPkg")
                    runCatching { ctrl.transportControls.play() }
                    handler.postDelayed(poll, POLL_INTERVAL_MS)
                }
                NudgeDecider.Action.GiveUp -> {
                    stampResolved(appCtx, entry)
                    logOp(entry, "nudge→giveUp", targetPkg)
                    Log.w(TAG, "nudge: still not playing after ${POLL_WINDOW_MS}ms and $playAttempts play attempts on $targetPkg")
                    speakOutOfPipeline(appCtx, ErrorSpeech.MEDIA_OPENED_NOT_PLAYING)
                    pendingNudge = null
                }
                NudgeDecider.Action.KeepPolling -> {
                    handler.postDelayed(poll, POLL_INTERVAL_MS)
                }
            }
        }
        pendingNudge = poll
        pendingEntry = entry
        handler.postDelayed(poll, POLL_INITIAL_DELAY_MS)
    }

    /**
     * v1.3.21 — the title the target session reports, our only reliable verification
     * signal (YouTube leaves METADATA_KEY_MEDIA_ID blank). Null when there is no
     * controller / no metadata / blank title.
     */
    private fun sessionTitle(controller: android.media.session.MediaController?): String? {
        val md = controller?.metadata ?: return null
        return md.getString(android.media.MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
    }

    /** KeyguardManager.isKeyguardLocked, or null when the service is unavailable. */
    private fun isScreenLocked(context: Context): Boolean? {
        val km = context.getSystemService(android.app.KeyguardManager::class.java) ?: return null
        return runCatching { km.isKeyguardLocked }.getOrNull()
    }

    /**
     * Mark the interaction launch-blocked, speak the honest error, stop polling.
     * Two ways in: the target session never appeared at all (`noSession`), or it
     * appeared but kept playing the previous video (`stillPrior`, the locked-switch case
     * from field log 1784074856214). Either way: never silent, never a wrong-app nudge.
     */
    private fun declareLaunchBlocked(
        appCtx: Context, targetPkg: String, entry: DebugEntry, reason: String,
    ) {
        stampTrampoline(entry)
        stampResolved(appCtx, entry)
        val available = MediaSessions.activePackagesForDebug(appCtx)
        entry.mediaCtrlPkgMiss = if (available.isEmpty()) "none" else available.joinToString(",")
        entry.launchBlocked = true
        // Overwrite whatever finishReason the pipeline set — LAUNCH_BLOCKED is more
        // informative than "ok". Field-log exports key off finishReason to categorize.
        entry.finishReason = FinishReason.LAUNCH_BLOCKED
        logOp(entry, "nudge→launchBlocked($reason)", targetPkg)
        Log.w(TAG, "nudge: $targetPkg launch blocked ($reason). available=$available")
        // v1.3.30 — split the honest line by WHY it blocked (field log 1784551582120):
        //   stillPrior → the app IS open and playing the old clip; the switch just didn't
        //                land in-window. Say the clip hasn't switched yet and to try again.
        //   noSession  → the app never registered a session. This is a lock-screen BAL block
        //                ONLY when the screen is actually locked. v1.3.34 (field log
        //                1786018272868, entry 1786016733912): screenLocked=false yet the rider
        //                heard "can't open while locked, unlock first" — a wrong instruction he
        //                could see was false (screen was unlocked; YouTube just never loaded the
        //                clip, likely weak signal). Re-check the LIVE lock state here — it's what
        //                is true when the rider hears the line — and never tell an unlocked rider
        //                to unlock.
        //
        // v1.3.36 — "เปิดไม่ได้ตอนจอล็อค" is only true when the keyguard stopped the launch
        // itself. Field log 1786104958601 has locked opens with fsiTrampolineRan=true AND
        // fsiTrampolineLaunchOk=true where the rider heard it anyway and logged it as a bug:
        // the intent HAD fired, so "couldn't open" was false.
        //
        // v1.4.7 — but the conclusion drawn from that ("so the session was merely slow, and
        // unlocking would not have helped") was an inference, and field log 1789649814596
        // overturned it with an observation: three noSession blocks with the FSI honored, and
        // the rider unlocking made YouTube play by itself. Both facts are true at once —
        // the launch fired AND the keyguard is what stops playback — so they get two separate
        // lines. See [blockedLineFor].
        val fsiHonored = entry.fsiTrampolineRan == true && entry.fsiTrampolineLaunchOk == true
        // v1.4.7 — what is true NOW, at the moment the line is spoken, not at fire time.
        val lockedNow = isScreenLocked(appCtx) == true
        val secure = entry.keyguardSecure == true
        entry.mediaBlockedKeyguard = "locked=$lockedNow,secure=$secure"
        // v1.4.7 — the one route left to starting playback without YouTube's Activity being
        // resumed. Probe only; see [DebugEntry.mediaBrowserConnect].
        // v1.4.8 — and on the stillPrior family: it is the same question (can we reach the
        // session without the Activity), and field log 1789697284287 had four stillPrior
        // blocks and zero noSession ones, so the probe never ran.
        if (reason == "noSession" || reason.startsWith("stillPrior")) {
            probeMediaBrowserConnect(appCtx, targetPkg, entry)
        }
        val line = when (blockedLineFor(reason, lockedNow, fsiHonored, secure)) {
            BlockedLine.SwitchNotLanded -> ErrorSpeech.SWITCH_NOT_LANDED
            BlockedLine.SwitchNeedsUnlock -> ErrorSpeech.SWITCH_NEEDS_UNLOCK
            BlockedLine.LockedNoFsi -> ErrorSpeech.LAUNCH_BLOCKED_LOCKED
            BlockedLine.WaitingForUnlock -> ErrorSpeech.MEDIA_WAITING_FOR_UNLOCK
            BlockedLine.NoSession -> ErrorSpeech.LAUNCH_FAILED_NO_SESSION
            BlockedLine.SessionLost -> ErrorSpeech.MEDIA_STOPPED_AFTER_OPEN
        }
        speakOutOfPipeline(appCtx, line)
        pendingNudge = null
    }

    /** What to do when the target is PLAYING but we still have to judge WHAT it's playing. */
    internal enum class PlayingDecision { Confirm, KeepPolling, WrongVideo }

    /**
     * v1.3.41 — "playing" is not the same as "playing what the rider asked for".
     *
     * Field log 1787294052224 caught the difference costing the rider three commands in a
     * row. He asked for เรื่องเล่าเช้านี้ (landed), then for instrumental music twice — both
     * declared `stillPrior` — then for กรรมกรข่าว, and got:
     *
     * ```
     * want: Live "กรรมกรข่าว คุยนอกจอ" 21 สิงหาคม 2569
     * got:  ดนตรีเพราะๆ บรรเลง เสียงธรรมชาติ ฟังเพลินๆ 1 ชม.      ← the music from two commands ago
     * ops:  …;nudge→confirmed
     * ```
     *
     * The CLEAR_TASK restart from the music command landed AFTER its window closed, so
     * YouTube switched to the music while we were verifying the news request. The old rule
     * confirmed on any verdict except UNKNOWN, and [YoutubeVerify.Verdict.SWITCHED] only
     * means "the title moved away from the prior one" — so a late arrival from a previous
     * command reads as success for the current one.
     *
     * SWITCHED is only trustworthy when there was nothing to check against ("อันต่อไป",
     * where [expectedTitle] is blank). With a known target, a title that matches neither the
     * target nor the prior one means something else is playing: keep polling in case ours is
     * still loading, and if the window runs out, say so instead of claiming success.
     */
    internal fun playingDecision(
        verdict: YoutubeVerify.Verdict,
        expectedKnown: Boolean,
        windowExhausted: Boolean,
    ): PlayingDecision = when {
        verdict == YoutubeVerify.Verdict.CONFIRMED_TARGET -> PlayingDecision.Confirm
        // No target to verify against — playing anything new is the best we can know.
        verdict == YoutubeVerify.Verdict.SWITCHED && !expectedKnown -> PlayingDecision.Confirm
        verdict == YoutubeVerify.Verdict.SWITCHED && windowExhausted -> PlayingDecision.WrongVideo
        verdict == YoutubeVerify.Verdict.SWITCHED -> PlayingDecision.KeepPolling
        // No title at all, but audio IS playing: accept at the edge rather than false-block.
        verdict == YoutubeVerify.Verdict.UNKNOWN && windowExhausted -> PlayingDecision.Confirm
        else -> PlayingDecision.KeepPolling
    }

    /**
     * v1.4.4 — does this poll tick prove the TARGET's own session exists, as opposed to the
     * session of whatever was playing before we fired? Cold launch (no prior): any session
     * is new. Warm switch: only a title that moved away from the prior one counts; a blank
     * title could still be the old session mid-transition.
     */
    internal fun countsAsNewSession(verdict: YoutubeVerify.Verdict, priorTitle: String?): Boolean =
        priorTitle == null ||
            verdict == YoutubeVerify.Verdict.CONFIRMED_TARGET ||
            verdict == YoutubeVerify.Verdict.SWITCHED

    /**
     * v1.4.6 — should the FIRST deep-link delivery already carry CLEAR_TASK?
     *
     * Yes when YouTube already has a session ([priorTitle] non-null) — the case in which a
     * plain NEW_TASK intent is delivered to a task that is already running and Android simply
     * brings it forward without handing over the new intent — AND the restart can actually
     * land ([clearTaskCanLand], v1.4.8: not at a paused target behind a secure keyguard). A cold target has no task to clear, so it keeps the plain intent — tearing
     * down a launch that is merely slow is the mistake [REFIRE_NO_SESSION_MS] is careful to
     * avoid, and it should not be made here either.
     *
     * Pure so a JVM test can lock it; whether it saves the rider the wait is the Acceptance
     * Suite's to confirm.
     */
    internal fun firstFireNeedsRestart(
        priorTitle: String?,
        priorPlaying: Boolean,
        behindSecureKeyguard: Boolean,
    ): Boolean = priorTitle != null && clearTaskCanLand(priorPlaying, behindSecureKeyguard)

    /**
     * v1.4.8 — can a CLEAR_TASK restart of the target actually land right now?
     *
     * Yes if the target is actively playing (its player is alive and handles the new intent —
     * field log 1789697284287, both warm switches, first delivery), and yes if the screen is
     * not behind a secure keyguard (the restarted activity can resume). **No** when it is
     * paused/stopped AND behind a secure keyguard: the restarted task can never resume
     * (v1.4.7's finding), so the switch cannot land, and the restart destroys the paused
     * session the rider could still have resumed from the helmet — in that log the state went
     * paused → stopped after our first CLEAR_TASK and his Play/Pause button went silent.
     *
     * Pure so a JVM test can lock all four cells.
     */
    internal fun clearTaskCanLand(targetPlaying: Boolean, behindSecureKeyguard: Boolean): Boolean =
        targetPlaying || !behindSecureKeyguard

    /** v1.4.10 — what to do when the prior session is paused/stopped behind a secure keyguard. */
    internal enum class PausedPriorAction { SettleRestart, WakePaused, GiveUpNeedsUnlock, KeepPolling }

    /**
     * v1.4.10 — the STILL_PRIOR branch has found the target paused or stopped behind a secure
     * keyguard, where a CLEAR_TASK cannot land ([clearTaskCanLand]). Two different facts
     * produce that state and they need two different answers:
     *
     *  * **We stopped it.** [firstFireRestarted] is true: the target was PLAYING when we fired,
     *    so the first delivery carried CLEAR_TASK (v1.4.6) and the task is mid-restart. Field
     *    log 1794208929620, entry 1794188420595: `mediaPriorState: playing`, then
     *    `sessionSeen(stopped)` on the first tick, then `launchBlocked(stillPriorPaused)` and
     *    the paused-clip line — to a rider who had paused nothing. The same clip, asked for
     *    again 77 s later with the screen still locked, went `stopped` → `confirmed`. So:
     *    treat the restart as the cold start it is (v1.3.37) and keep waiting;
     *    [SettleRestart]. The caller extends the window once and, if it still runs out,
     *    declares plain `stillPrior` (SWITCH_NOT_LANDED — "say it again", which worked).
     *  * **The rider stopped it.** [firstFireRestarted] is false because the gate already said
     *    no at fire time (prior state paused/stopped + secure keyguard — v1.4.8, field log
     *    1789697284287), so the first delivery was plain.
     *
     *    v1.4.8 called that plain delivery "a known no-op" and gave the paused-clip answer at
     *    [refireAt]. That answer was given every time and nothing ever landed: 0 of 11 opens
     *    across field logs 1797900533372 (6) and 1797909160842 (5), each `switchNeedsUnlock`
     *    about 3.3 s in. But the delivery is NOT a no-op. It is queued, the same way v1.4.13
     *    found our own restart waiting for one more launch:
     *     - 1797900533372, entry 1796952589629 asked for "Best English Songs 2023…" with
     *       YouTube `stopped` and gave up. The rider's next open, 1796952740928, asked for a
     *       different clip, and the clip YouTube started was "Best English Songs 2023…"
     *       (`launchBlocked(wrongVideo)`).
     *     - The same log, entry 1797471766628 asked for "Happy Relaxing Music - Jazz For Kids"
     *       with YouTube `paused` and gave up. By 1797507805311 that clip was YouTube's
     *       session title.
     *
     *    v1.4.15: at [refireAt], send the SAME link once more, plain ([WakePaused]), and give
     *    it [WAKE_VERIFY_MS]. Only after that, at the window end, comes the paused-clip line
     *    ([GiveUpNeedsUnlock]). Nothing is torn down, so v1.4.8's reason for never restarting
     *    this shape is untouched. With no link to re-send, the old early answer stays.
     *
     * Pure so a JVM test can lock both shapes against their log lines.
     */
    internal fun pausedPriorAction(
        firstFireRestarted: Boolean,
        nowMs: Long,
        refireAt: Long,
        windowExhausted: Boolean,
        alreadyWoken: Boolean,
        haveLinkTarget: Boolean,
    ): PausedPriorAction = when {
        firstFireRestarted -> PausedPriorAction.SettleRestart
        windowExhausted -> PausedPriorAction.GiveUpNeedsUnlock
        nowMs < refireAt -> PausedPriorAction.KeepPolling
        alreadyWoken -> PausedPriorAction.KeepPolling
        haveLinkTarget -> PausedPriorAction.WakePaused
        else -> PausedPriorAction.GiveUpNeedsUnlock
    }

    /**
     * v1.4.13 — should this tick send the one plain launch that wakes our own stuck restart?
     * Only ever asked from the [PausedPriorAction.SettleRestart] branch, i.e. the target was
     * PLAYING when we fired, the first delivery carried CLEAR_TASK, and the session is still
     * paused/stopped on the old title behind the secure keyguard. A clip the rider paused
     * never gets here ([pausedPriorAction] answers GiveUpNeedsUnlock for it).
     *
     * Pure so a JVM test can pin it to the log lines; whether the wake lands is the
     * Acceptance Suite's to confirm.
     */
    internal fun shouldWakeSettlingRestart(
        alreadyWoken: Boolean,
        nowMs: Long,
        wakeAt: Long,
        haveLinkTarget: Boolean,
    ): Boolean = !alreadyWoken && haveLinkTarget && nowMs >= wakeAt

    /** PLAYING or BUFFERING — the states in which a target's player is demonstrably alive. */
    internal fun isActivelyPlaying(state: Int?): Boolean =
        state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING

    /**
     * v1.4.5 — should this poll tick escalate a launch that has produced no session at all?
     * Pure so a JVM test can lock the rule without a Handler or a live MediaSession; the
     * instrumented half (does the CLEAR_TASK re-fire actually land?) is the Acceptance Suite's.
     *
     * @param sawSession whether the target has shown a controller at ANY point in this window.
     *   True means this is "opened then stopped", not "never opened" — a different fact, and
     *   restarting it would only hit the same keyguard again.
     * @param haveLinkTarget false when we have neither a video id nor a query, i.e. nothing
     *   to re-fire.
     * @param behindSecureKeyguard v1.4.7 — **disproven here, so we stop paying for it.** In
     *   field log 1789649814596 this escalation fired for the first time and failed all three
     *   times it ran: `refireNoSession(clearTask)` → a second honored FSI launch → still
     *   `launchBlocked(noSession)`, every one with `keyguardSecure=true` and
     *   `screenInteractive=false`. The rider then reported the decisive part: **unlocking the
     *   screen made YouTube start playing on its own.** So the video was loaded and waiting the
     *   whole time — YouTube simply does not start its player, or register a MediaSession,
     *   while its Activity is held behind a secure keyguard, and re-delivering the link cannot
     *   change that. Re-firing there only buys a second wasted trampoline and
     *   POLL_WINDOW_COLD_MS more silence before the rider is told anything.
     *
     *   Kept for the unlocked / non-secure case, where it has never been tried.
     */
    internal fun shouldRefireNoSession(
        alreadyRefired: Boolean,
        sawSession: Boolean,
        nowMs: Long,
        refireAt: Long,
        haveLinkTarget: Boolean,
        behindSecureKeyguard: Boolean,
    ): Boolean = !alreadyRefired && !sawSession && haveLinkTarget && !behindSecureKeyguard &&
        nowMs >= refireAt

    /** Which honest line a blocked launch should speak. Named so a JVM test can lock it. */
    internal enum class BlockedLine { SwitchNotLanded, SwitchNeedsUnlock, LockedNoFsi, WaitingForUnlock, NoSession, SessionLost }

    /**
     * Pure decision behind [declareLaunchBlocked]'s TTS. The rule that matters:
     * **the line must match what actually happened**, because the rider can check every one
     * of these against what he hears and sees.
     */
    internal fun blockedLineFor(
        reason: String,
        locked: Boolean,
        fsiHonored: Boolean,
        keyguardSecure: Boolean = false,
    ): BlockedLine =
        when {
            // v1.3.41 — "wrongVideo" is the same rider-facing situation as "stillPrior":
            // something IS audible, it just isn't what was asked for. "Can't open" would
            // contradict what he can hear.
            // v1.4.8 — the target is paused/stopped on the old clip behind a secure keyguard.
            // "ลองสั่งเปลี่ยนอีกครั้ง" cannot work (four for four in field log 1789697284287);
            // what works is the helmet's play button (the session is still there — we no
            // longer destroy it) or an unlock.
            reason == "stillPriorPaused" -> BlockedLine.SwitchNeedsUnlock
            reason == "stillPrior" || reason == "wrongVideo" -> BlockedLine.SwitchNotLanded
            // v1.4.2 — it opened and then stopped: say that, not "couldn't open".
            reason == "sessionLost" -> BlockedLine.SessionLost
            // v1.4.7 — the keyguard IS the obstacle after all, and v1.3.36 read it backwards.
            // That version inferred from `fsiTrampolineLaunchOk=true` that unlocking would not
            // have helped and the session was merely slow. Field log 1789649814596 replaced
            // that inference with an observation: three blocks with the FSI honored, and the
            // rider unlocking made YouTube play by itself. "ลองสั่งใหม่อีกครั้ง" is advice that
            // cannot work — saying it again reproduces the same block, three for three — while
            // "ปลดล็อคก่อน" is the thing he had already found does work.
            //
            // Scoped to exactly that shape: the target never registered a session AND the
            // screen is still locked AND the keyguard is secure (a swipe keyguard the
            // trampoline can dismiss is not this case). `stillPrior` keeps SwitchNotLanded and
            // `sessionLost` keeps its own line, so v1.3.36's real complaint — being told to
            // unlock while audio was audibly playing — stays fixed.
            // Genuinely could not launch: no FSI path was taken, so the keyguard stopped
            // the intent itself. "เปิดไม่ได้ตอนจอล็อค" is literally true here.
            locked && !fsiHonored -> BlockedLine.LockedNoFsi
            // v1.4.7 — the launch DID fire and YouTube IS sitting there with the video
            // loaded; it just will not start playing behind a secure keyguard. Saying
            // "เปิดไม่ได้" would be false — the rider unlocks and finds it open. Its own line
            // says the true thing: it's ready, unlock and it plays.
            locked && keyguardSecure -> BlockedLine.WaitingForUnlock
            else -> BlockedLine.NoSession
        }

    /**
     * v1.4.4 — a new interaction supersedes an in-flight nudge. The poll lived up to ~16 s
     * after its own interaction and no non-media command cancelled it, so it could re-pause
     * our own radio, CLEAR_TASK-restart YouTube over a seek, or QUEUE_FLUSH a call
     * confirmation with "เปิดไม่สำเร็จ" (review findings). The pipeline calls this at the top
     * of every interaction; the cancel is logged into the superseded launch's own entry.
     */
    fun supersedePendingNudge(reason: String) {
        if (pendingNudge != null) Log.d(TAG, "pending nudge cancelled: $reason")
        cancelPendingNudge(reason)
    }

    private fun cancelPendingNudge(reason: String = "newOp") {
        pendingNudge?.let {
            handler.removeCallbacks(it)
            // Rule #3 — the superseded launch's entry records that nobody watched it to the
            // end, so a missing nudge→confirmed / launchBlocked is explained, not a mystery.
            pendingEntry?.let { e -> logOp(e, "nudge→cancelled($reason)", MediaSessions.YOUTUBE_PKG) }
        }
        pendingNudge = null
        pendingEntry = null
        // Drop any stale FSI breadcrumb so a later non-FSI (unlocked) open can't be
        // stamped with a previous locked launch's trampoline result. Every op calls
        // this at its top; the FSI branch re-arms a fresh crumb when it fires.
        trampolineCrumb = null
    }

    /**
     * Rule #3 — append this op + target to [DebugEntry.mediaOperations] so a field
     * log can reconstruct the sequence of media calls without ambiguity.
     */
    private fun logOp(entry: DebugEntry, op: String, target: String?) {
        entry.mediaTargetPkg = target
        val existing = entry.mediaOperations.orEmpty()
        val fragment = if (target != null) "$op[$target]" else op
        entry.mediaOperations = if (existing.isEmpty()) fragment else "$existing;$fragment"
    }

    /**
     * Spawn a short-lived [ThaiTTS] to speak a line AFTER the pipeline's own scope
     * is dead. Used by the nudge polling task which runs via [Handler] post-finish.
     */
    private fun speakOutOfPipeline(appCtx: Context, text: String) {
        val tts = ThaiTTS(appCtx)
        // v1.3.36 — speakUnlogged: this line belongs to the nudge, not to the interaction
        // whose DebugEntry is still at the head of the log. Stamping it there overwrote the
        // interaction's own ttsEngine/cacheHit/azureError (field log 1786104958601).
        tts.speakUnlogged(text) { runCatching { tts.stop() } }
    }

    /**
     * v1.3.11 approval note — never speak MEDIA_PLAY_CONFIRMED while the audio route
     * is mid-switch (SCO tearing down, A2DP taking over). MODE_NORMAL is the
     * "settled" signal — if we're still in a call/comm mode, TTS would collide with
     * the routing transition and either duck the media start or come out on the
     * wrong device.
     */
    private fun audioIsSettled(appCtx: Context): Boolean {
        val am = appCtx.getSystemService(AudioManager::class.java) ?: return true
        return am.mode == AudioManager.MODE_NORMAL
    }

    // ─── Constants used across the app ────────────────────────────────────────

    /** Spotify Android package. Referenced by webhook `action=spotify_play` (v1.3.20+). */
    const val SPOTIFY_PKG = "com.spotify.music"

    /** Test hook — clears the pending-nudge handler between tests. */
    internal fun resetForTest() {
        cancelPendingNudge()
    }
}
