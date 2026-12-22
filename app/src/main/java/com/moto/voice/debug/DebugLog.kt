package com.moto.voice.debug

import android.content.Context
import com.google.gson.GsonBuilder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

data class DebugEntry(
    /**
     * v1.4.5 — "1.4.4 (53)": which build produced this entry. Set by [DebugLog.new] from
     * [DebugLog.appVersion]; null in pure-JVM tests, which never boot the Application.
     *
     * Field log 1789561893967 is why. Reviewing it, the single most important question —
     * did the rider run the build whose fixes we are checking? — could not be answered:
     * the export carried no version anywhere, and every field in it had existed since
     * v1.4.2. It is stamped PER ENTRY on purpose. Entries get excerpted one at a time
     * into branch notes and chat messages, and a version that only lives in a file header
     * is gone the moment someone pastes the entry that matters.
     */
    var appVersion: String? = null,
    val timestamp: Long = System.currentTimeMillis(),
    var sttPartial: String = "",
    var sttFinal: String = "",
    var webhookRequest: String? = null,
    var webhookResponse: String? = null,
    /**
     * v1.4.0 — "api" or "local": which brain this command was routed to. Without it a slow
     * `webhookTimeMs` can't be attributed (cold local model vs. cloud hiccup vs. n8n itself).
     */
    var llmProvider: String? = null,
    /**
     * v1.4.16 — how many earlier exchanges went along with this command as `history`
     * (see [com.moto.voice.data.ConversationMemory]). 0 = a fresh conversation.
     */
    var conversationTurns: Int = 0,
    var scoTimeMs: Long = 0,
    var sttTimeMs: Long = 0,
    var webhookTimeMs: Long = 0,
    var actionTimeMs: Long = 0,
    var error: String? = null,
    /** How the pipeline finished. See [FinishReason]. Populated near the end of runPipeline. */
    var finishReason: String? = null,
    /** STT confidence of the top result (0..1). -1f = engine didn't provide any. Spec §4.4. */
    var sttConfidence: Float = -1f,
    /** How many extra listen attempts the main STT used (0 or 1). Spec §4.1. */
    var sttRetryCount: Int = 0,
    /** Which mic actually recorded ("sco" = helmet, "phone" = built-in). Spec §9.1. */
    var audioRoute: String? = null,
    /**
     * Distinguishes "SCO didn't come up because no headset was paired" from
     * "SCO tried and failed" — audioRoute=phone alone can't tell them apart.
     * Values: [ScoState].
     */
    var scoState: String? = null,

    /**
     * v1.3.32 — the audio route active at the instant [com.moto.voice.audio.Earcon.ready]
     * fired ("sco" = helmet, "phone" = phone speaker). Field log 1784863894811: rider
     * reported the first-press ready cue was inaudible, but the earcon path was
     * uninstrumented so the log couldn't show WHERE the tone went. Null on non-main-STT
     * paths that don't play the ready cue.
     */
    var readyEarconRoute: String? = null,

    /**
     * v1.3.32 — true when this interaction's SCO bring-up took the cold-start path (first
     * connect since process start, which uses the longer cold settle). Correlates the
     * rider's "กดครั้งแรก" (first press) symptom with the connect that was cold.
     */
    var scoColdConnect: Boolean? = null,

    // ─── TTS instrumentation (Sprint I §6) ───────────────────────────────────
    /**
     * Which engine delivered the audio. v1.4.0: always "android" — kept so old and new logs
     * grep the same way (pre-1.4.0 values: azure / android / android_fallback).
     */
    var ttsEngine: String? = null,
    /** Why the TTS router picked the engine it did. See [EngineChoiceReason]. */
    var engineChoiceReason: String? = null,
    /**
     * v1.4.12 — why a spoken line failed or was suspect, and whether rebuilding the engine
     * fixed it (`speakReturnedError→rebind→ok`). Null = every line was spoken normally.
     * Field log 1794968515443 had four silent days with nothing in the entry to say so.
     */
    var ttsError: String? = null,

    // ─── SCO lifecycle (bug from log 1783477052378) ──────────────────────────
    /**
     * Milliseconds the pipeline spent releasing SCO + waiting for A2DP to become the
     * primary output before starting media (YouTube / FM). Populated by
     * [com.moto.voice.pipeline.VoiceCommandPipeline.releaseScoBeforeMedia]. 0 for
     * non-media actions (call / stop / help / repeat / none) where the release happens
     * in cleanup() instead.
     */
    var scoTeardownMs: Long = 0,
    /**
     * `audioManager.mode` value at the moment media was about to start, converted to
     * a human name (normal / in_call / in_comm / ringtone). Verifies the SCO teardown
     * left the platform in MODE_NORMAL so A2DP can carry STREAM_MUSIC.
     */
    var audioMode: String? = null,

    /**
     * True when the pipeline dispatched KEYCODE_MEDIA_PLAY 3s after opening YouTube
     * because [android.media.AudioManager.isMusicActive] was still false — the video
     * was open but paused (common when the deep-linked video was already loaded).
     * Field-test evidence: sttFinal="มันยังไม่เปิดเลยเงียบอยู่" in log 1783581952116.
     * Only set to true when the nudge actually fires; false includes both "no need"
     * and "not a media action" — grep for `true` to find real nudges in exports.
     */
    var youtubeNudged: Boolean = false,

    /**
     * The `EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS` value actually used
     * for the main-STT listen this interaction. Configurable via Settings §"จังหวะรอฟัง"
     * (spec v1.3.6 §1). Recorded so field logs can prove which value the recognizer
     * was actually given, though the platform is free to honor it or not.
     */
    var completeSilenceMs: Long = 0,

    /**
     * True when the pipeline detected a bare command opener ("โทรหา" / "เปิด youtube" /
     * "เปิดวิทยุ" with no payload) and asked one follow-up before running the pipeline
     * with the combined sentence. Spec v1.3.6 §2. Finished with FinishReason.SLOT_FILLED
     * at the moment of combination — a later stage may overwrite finishReason (e.g. OK
     * after a successful call), so this boolean is the durable marker.
     */
    var slotFilled: Boolean = false,

    /**
     * True when [com.moto.voice.pipeline.VoiceCommandPipeline.openYoutube] observed
     * audio playing at intent-fire time and pre-paused the previous stream (spec
     * v1.3.8 A1) so the 3-second nudge check has a clean baseline. Field log
     * 1783611077863 showed 3 back-to-back YouTube swaps of the same title where
     * only the first ever nudged — root cause was `isMusicActive` still returning
     * true from the previous video still decoding, so the nudge skipped for the
     * new one.
     */
    var youtubePrepaused: Boolean = false,

    /**
     * True when the pipeline observed ≥2 consecutive non-NO_MATCH STT errors and
     * inserted an extra 400ms breather before the next listen to let the platform
     * SpeechRecognizer service recycle (spec v1.3.8 A2). Long sessions on the S24
     * were reported to degrade — the recognizer would start returning ERROR 7 / 8
     * back-to-back until the app was force-stopped.
     */
    var sttRecreated: Boolean = false,

    /**
     * True when the v1.3.8 B2 follow-up window (soft earcon → 4s listen after a
     * finish-eligible action) actually captured text that got re-entered into the
     * pipeline. Durable marker because [finishReason] may be overwritten by the
     * follow-up command's downstream action.
     */
    var followupUsed: Boolean = false,

    /**
     * Spec v1.3.9 §2.2.จ — the rider's answer to a question prompt landed BEFORE
     * TTS finished speaking, and the pipeline stopped TTS mid-sentence + processed
     * the answer. Only possible on SCO (helmet mic + separate speaker channel);
     * phone-mic mode is not eligible for barge-in and stays false there.
     */
    var bargeInAnswer: Boolean = false,

    /**
     * v1.3.11 §3.3 — true when this interaction used a MediaController from
     * [com.moto.voice.media.MediaSessions] instead of falling back to
     * KEYCODE_MEDIA_* dispatch. Set by the YouTube nudge (playback confirmation),
     * the stop path (controller.pause), and the seek path (controller.seekTo).
     * Requires the rider to have granted Notification listener access.
     */
    var mediaCtrlUsed: Boolean = false,

    /**
     * v1.3.11 §3.3 — human-readable [android.media.session.PlaybackState.getState]
     * of the controller the pipeline observed (playing / paused / buffering / etc).
     * Populated by the nudge upgrade and the stop path. Null when no controller
     * was available (no permission, no active session).
     */
    var playbackState: String? = null,

    /**
     * v1.3.11 §1 — when the nudge upgrade wanted YouTube's MediaController but
     * couldn't find one, this lists the packages that DID have active sessions.
     * Helps future field logs surface variants (com.google.android.apps.youtube.music,
     * side-loaded Vanced, etc) so we can add them to [MediaSessions.YOUTUBE_PKG]
     * matching over time.
     */
    var mediaCtrlPkgMiss: String? = null,

    /**
     * v1.4.7 — the LIVE keyguard state at the moment a launch was declared blocked, as
     * "locked=<b>,secure=<b>". [screenLocked] is stamped when the intent fires; this is what
     * was true ~16 s later when we gave up, which is the state the spoken line is advice
     * about. Field log 1789649814596 is the reason it matters: three noSession blocks, the
     * rider unlocked, and YouTube started playing by itself.
     */
    var mediaBlockedKeyguard: String? = null,

    /**
     * v1.4.13 — ms from the launch to the nudge's verdict (confirmed, blocked or gave up).
     * [mediaOperations] records the order of events but not when they happened; field log
     * 1795045364488 needed exactly that to tell a restart that lands in 3 s from one that
     * lands in 14 s. Null when no nudge resolved (superseded, or not a launch).
     */
    var mediaResolvedMs: Long? = null,

    /**
     * v1.4.14 — what YouTube looked like when a launch resolved (confirmed, gave up or
     * blocked): "session=<local|remote|none>;notifs=<…>" where notifs is every notification
     * YouTube had in the shade as "[media ]<channel>:<title>", "0", or "unbound".
     *
     * The rider's theory for the evening failures: the home TV is on YouTube under the same
     * account, and since YouTube's Sep 2026 update the phone app shows a TV companion panel
     * even off the home Wi-Fi — so a cold open behind the lock screen may land in that panel
     * instead of starting playback. Field log 1797900533372 cannot test it: both evening cold
     * opens (1796989204584, 1796989277147) ended `noSession` with only Spotify listed, and the
     * three morning cold opens on home Wi-Fi all landed. A `remote` session or a TV-looking
     * notification on the failing entries, and none on the good ones, would prove it; nothing
     * of the sort on either would retire it.
     */
    var mediaTvHint: String? = null,

    /**
     * v1.4.7 — result of a probe connect to the target's MediaBrowserService on the
     * noSession path: connected(token) / connected(noToken) / refused / noService / …
     *
     * [mediaBrowserAvail] has said `yt=true` since v1.4.2 and nobody had checked whether
     * that service will actually talk to US — YouTube's is built for Android Auto and may
     * well refuse an unknown caller. It is the only route left to starting playback without
     * YouTube's Activity being resumed, so this measures whether the route exists at all.
     * Probe only: it connects, records, and disconnects. Nothing is dispatched through it.
     */
    var mediaBrowserConnect: String? = null,

    /**
     * v1.3.20 sprint rule #3 — the package name each media operation targeted.
     * Populated by [com.moto.voice.media.MediaOrchestrator] on every op so the debug
     * log can answer "who did we command, and what happened" without ambiguity.
     */
    var mediaTargetPkg: String? = null,

    /**
     * v1.3.20 sprint rule #3 — semicolon-separated list of operations MediaOrchestrator
     * performed this interaction (e.g. "openYoutube→VID123;pauseTarget→com.spotify.music").
     * Reads chronologically left→right so field logs can trace what actually happened.
     */
    var mediaOperations: String? = null,

    /**
     * v1.3.20 sprint part 2 — set true when the pipeline deep-linked into a target app
     * but the app's MediaSession never appeared within the poll window (field log
     * 1784028862496: mediaCtrlPkgMiss=com.spotify.music on every youtube_play, YouTube
     * session never created — deep-link likely Background-Activity-Launch blocked while
     * screen was locked). See FinishReason.LAUNCH_BLOCKED.
     */
    var launchBlocked: Boolean = false,

    /**
     * v1.3.21 — was the phone screen locked (KeyguardManager.isKeyguardLocked) at the
     * moment we fired a media deep-link? Field log 1784074856214 proved YouTube "change
     * video" silently failed ONLY when locked (Background Activity Launch block) — every
     * entry still logged nudge→confirmed / ok. Logging lock state lets a field log
     * correlate the failure directly instead of guessing. Null for non-media actions.
     */
    var screenLocked: Boolean? = null,

    /**
     * v1.3.21 — the title the target MediaSession actually reported during the nudge.
     * YouTube does NOT populate a usable METADATA_KEY_MEDIA_ID (the old isCorrectVideo
     * check escape-hatched to "true" and confirmed the WRONG video), so title is our
     * only reliable verification signal. Compared against [mediaExpectedTitle] and the
     * title playing before we fired the intent to prove the switch really happened.
     */
    var mediaActualTitle: String? = null,

    /** v1.3.21 — the video title we asked the target app to open (from the webhook). */
    var mediaExpectedTitle: String? = null,

    /**
     * v1.4.1 — what YouTube's session was showing at the instant we fired the launch, or
     * null when YouTube had no session at all (a COLD launch). Field logs 1789440952407 and
     * 1789483749397 line up as: every `launchBlocked(noSession)` was a cold launch, every
     * success had a prior session (`refireSwitch` / direct confirm). This makes that split
     * explicit instead of inferred from which ops appear.
     */
    var mediaPriorTitle: String? = null,
    /**
     * v1.4.8 — the target's playback state at fire time, next to [mediaPriorTitle]. Field log
     * 1789697284287: the four blocked switches all began from a PAUSED/STOPPED YouTube (the
     * rider had pressed the helmet's play/pause), the two that landed began from PLAYING —
     * that state is the whole difference, and until now it was only visible mid-window.
     */
    var mediaPriorState: String? = null,

    /**
     * v1.4.1 — active network transport at launch ("wifi" / "cellular" / "other" / "none").
     * The Wi‑Fi / cast-prompt hypothesis this was added for died the same day — the rider
     * was riding, no Wi‑Fi (16 Sep 2026) — but the field stays: it is cheap and rules things
     * out.
     */
    var netTransport: String? = null,

    /**
     * v1.4.2 — `KeyguardManager.isDeviceSecure` at launch. The surviving hypothesis for
     * `launchBlocked(noSession)` on a COLD launch: an activity started from our trampoline
     * lands BEHIND a secure keyguard, never becomes visible, and YouTube does not begin
     * playback (= no MediaSession) until it is seen. A warm YouTube already has its playback
     * service running, so the new video is delivered to that instead — which is why every
     * warm switch lands (logs 1789440952407, 1789483749397).
     */
    var keyguardSecure: Boolean? = null,

    /** v1.4.2 — `PowerManager.isInteractive` at launch (screen on/off). */
    var screenInteractive: Boolean? = null,

    /**
     * v1.4.2 — whether YouTube / YouTube Music expose a `MediaBrowserService`, e.g.
     * "yt=false,ytm=true". If one does, playback can be started through
     * `MediaBrowser.connect()` + `playFromSearch()` with no activity at all — the route
     * around the keyguard entirely. Probed once per launch; requires the manifest
     * `<queries>` block.
     */
    var mediaBrowserAvail: String? = null,

    /**
     * v1.3.25 — any OTHER app's session that was PLAYING when we fired the YouTube
     * intent and that we pre-paused to free audio focus (e.g. "com.spotify.music=playing").
     * Field log 1784173407858 morning session: every youtube_play failed with
     * mediaCtrlPkgMiss=com.spotify.music — the helmet auto-resumed Spotify on BT
     * reconnect, and Spotify holding focus is the leading suspect for YouTube never
     * registering a session (noSession). Null when nothing foreign was playing.
     */
    var mediaForeignPaused: String? = null,

    /**
     * v1.3.25 diagnostic — when the locked-screen full-screen-intent path was used,
     * did [com.moto.voice.media.LockLaunchActivity] (the FSI trampoline) actually run?
     * `false` after the poll window = the OS demoted the FSI to a tap-only heads-up
     * notification and never launched our activity. `true` = FSI honored. Null = the
     * FSI path wasn't taken (screen unlocked, or no USE_FULL_SCREEN_INTENT permission).
     * Closes the blind spot where a working night session and a failing morning session
     * both logged an identical `launch→fullScreenIntent`.
     */
    var fsiTrampolineRan: Boolean? = null,

    /**
     * v1.3.25 diagnostic — if [fsiTrampolineRan] is true, did the trampoline's
     * startActivity(youtube deep link) succeed? Distinguishes "FSI honored but the
     * YouTube deep link was Background-Activity-Launch dropped" from "FSI demoted".
     * Null when the FSI path wasn't taken.
     */
    var fsiTrampolineLaunchOk: Boolean? = null,
) {
    fun time(): String = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()).format(Date(timestamp))

    /**
     * v1.4.5 — the predicate behind the Debug Log screen's "Errors only" chip, and the one
     * definition of "this entry is worth the rider's attention". It used to be written out
     * twice: once inline in [com.moto.voice.debug.DebugLogActivity] and once, separately, in
     * ErrorFilterTest — so the tested rule and the shipped rule were free to drift.
     *
     * A dropped FOLLOW-UP listen is deliberately NOT error-like. The follow-up window writes
     * into the interaction's own entry, so a rider who simply had nothing more to say after a
     * chat reply left `error: "STT 11"` on a completed, successful interaction: in field log
     * 1789561893967, five `finishReason=ok` entries with correct `sttFinal` all read as
     * failures. The breadcrumb is kept — the entry just stops claiming the interaction broke.
     */
    fun isErrorlike(): Boolean {
        val err = error
        val realError = err != null && !err.startsWith(FOLLOWUP_STT_ERROR_PREFIX)
        val badFinish = finishReason != null &&
            finishReason != FinishReason.OK &&
            finishReason != FinishReason.INTERCEPTED
        return realError || badFinish
    }

    fun summary(): String = buildString {
        append("[${time()}]")
        // v1.4.5 — the in-app Debug Log screen shows the build too, so the rider can read
        // it off the phone without exporting.
        if (appVersion != null) append("  v${appVersion}")
        if (sttFinal.isNotBlank()) append("  STT: \"$sttFinal\"")
        if (audioRoute != null) append("  route:${audioRoute}")
        if (scoState != null) append("  sco:${scoState}")
        if (readyEarconRoute != null) append("  ready→${readyEarconRoute}")
        if (scoColdConnect == true) append("  sco:cold")
        if (scoTimeMs > 0) append("  SCO:${scoTimeMs}ms")
        if (scoTeardownMs > 0) append("  SCO⇩:${scoTeardownMs}ms")
        if (audioMode != null) append("  mode:${audioMode}")
        if (sttTimeMs > 0) append("  STT:${sttTimeMs}ms")
        if (webhookTimeMs > 0) append("  WH:${webhookTimeMs}ms")
        if (actionTimeMs > 0) append("  ACT:${actionTimeMs}ms")
        if (engineChoiceReason != null) append("  tts:${engineChoiceReason}")
        if (ttsError != null) append("  ttsErr:${ttsError}")
        if (completeSilenceMs > 0) append("  silHint:${completeSilenceMs}ms")
        if (youtubePrepaused) append("  yt:prepaused")
        if (youtubeNudged) append("  yt:nudged")
        if (sttRecreated) append("  stt:recreated")
        if (slotFilled) append("  slot:filled")
        if (followupUsed) append("  followup:used")
        if (bargeInAnswer) append("  bargeIn:answer")
        if (mediaCtrlUsed) append("  mediaCtrl:used")
        if (playbackState != null) append("  playback:${playbackState}")
        if (mediaCtrlPkgMiss != null) append("  pkgMiss:${mediaCtrlPkgMiss}")
        if (mediaBlockedKeyguard != null) append("  kg:${mediaBlockedKeyguard}")
        if (mediaResolvedMs != null) append("  resolved:${mediaResolvedMs}ms")
        if (mediaTvHint != null) append("  tv:${mediaTvHint}")
        if (mediaBrowserConnect != null) append("  browser:${mediaBrowserConnect}")
        if (mediaTargetPkg != null) append("  target:${mediaTargetPkg}")
        if (mediaOperations != null) append("  ops:${mediaOperations}")
        if (screenLocked == true) append("  🔒locked")
        if (mediaExpectedTitle != null) append("  want:\"${mediaExpectedTitle}\"")
        if (mediaActualTitle != null) append("  got:\"${mediaActualTitle}\"")
        if (mediaPriorState != null) append("  priorState:${mediaPriorState}")
        if (mediaForeignPaused != null) append("  fgPaused:${mediaForeignPaused}")
        if (fsiTrampolineRan != null) append("  fsiRan:${fsiTrampolineRan}")
        if (fsiTrampolineLaunchOk != null) append("  fsiLaunch:${fsiTrampolineLaunchOk}")
        if (launchBlocked) append("  launch:blocked")
        if (finishReason != null) append("  end:${finishReason}")
        if (error != null) append("  ⚠️ $error")
    }
}

/** Constants for [DebugEntry.audioRoute]. Kept as strings so JSON export is human-readable. */
object AudioRoute {
    /** SCO connection to the helmet HFP is up — mic is the helmet. */
    const val SCO = "sco"
    /** Falling back to the built-in phone microphone. */
    const val PHONE = "phone"
}

/**
 * Constants for [DebugEntry.scoState] — granular explanation of why audioRoute
 * ended up SCO or PHONE. Populated by the pipeline right after connectSco returns.
 */
object ScoState {
    /** SCO link established successfully; mic + speaker on the helmet. */
    const val CONNECTED = "connected"
    /** A Bluetooth HFP headset IS connected but the SCO handshake failed within timeout. */
    const val FAILED = "failed"
    /** No paired/connected HFP device — normal for testing without a helmet. */
    const val NO_HEADSET = "no_headset"
    /** BLUETOOTH_CONNECT permission missing — we can't probe. */
    const val NO_PERMISSION = "no_permission"
}

/**
 * Constants for [DebugEntry.engineChoiceReason].
 *
 * v1.4.0 — the router only has one engine, so the only value it writes is [ANDROID_ONLY].
 * The pre-1.4.0 constants stay defined so tests and log tooling that grep the historic
 * values (`azure_used`, `android_azure_401`, …) keep compiling and keep matching old exports.
 */
object EngineChoiceReason {
    /** v1.4.0+ — the only engine there is. */
    const val ANDROID_ONLY = "android"

    // ── Historic (≤ v1.3.42, Azure era) — never written by current code ──────
    const val AZURE_USED = "azure_used"
    const val AZURE_FAILED_FALLBACK = "azure_failed_fallback"
    const val ANDROID_NO_KEY = "android_no_key"
    const val ANDROID_NO_REGION = "android_no_region"
    const val ANDROID_OFFLINE = "android_offline"
    const val ANDROID_AZURE_401 = "android_azure_401"
}

/**
 * Constants for [DebugEntry.audioMode]. Values map directly from AudioManager.getMode()
 * ints so we don't have to grep for magic numbers in the exported JSON.
 */
object AudioModeName {
    const val NORMAL = "normal"
    const val RINGTONE = "ringtone"
    const val IN_CALL = "in_call"
    const val IN_COMMUNICATION = "in_communication"
    const val UNKNOWN = "unknown"

    /** Convert an AudioManager.MODE_* int to the corresponding constant above. */
    fun of(mode: Int): String = when (mode) {
        android.media.AudioManager.MODE_NORMAL -> NORMAL
        android.media.AudioManager.MODE_RINGTONE -> RINGTONE
        android.media.AudioManager.MODE_IN_CALL -> IN_CALL
        android.media.AudioManager.MODE_IN_COMMUNICATION -> IN_COMMUNICATION
        else -> UNKNOWN
    }
}

/**
 * String constants for [DebugEntry.finishReason] — kept as plain strings (not an enum)
 * so the JSON export stays human-readable and stable across refactors.
 */
object FinishReason {
    const val OK = "ok"
    const val TIMEOUT_FALLBACK = "timeout_fallback"
    const val HTTP_401 = "http_401"
    const val HTTP_OTHER = "http_other"
    const val NETWORK = "network"
    const val OFFLINE_RULE = "offline_rule"
    const val NO_SPEECH = "no_speech"
    const val PHONE_UNAVAILABLE = "phone_unavailable"
    const val INTERCEPTED = "intercepted"
    const val LLM_OFF = "llm_off"
    const val PARSE_ERROR = "parse_error"
    /** Rider double-tapped BVRA during an active interaction (spec §3.1). */
    const val BARGE_IN = "barge_in_cancel"
    /** STT captured the assistant's own TTS (via [com.moto.voice.tts.TtsRecentSpeech]). */
    const val SELF_ECHO = "self_echo"
    /**
     * Rider spoke a bare command opener ("โทรหา" / "เปิด youtube" / "เปิดวิทยุ" with
     * no payload) and the local slot-filler asked one follow-up question, then
     * combined the answer into a full sentence before re-entering the pipeline.
     * Spec v1.3.6 §2.
     */
    const val SLOT_FILLED = "slot_filled"
    /**
     * Interaction exceeded the 45s hard watchdog (spec v1.3.8 A3). The pipeline was
     * force-cancelled to guarantee a clean idle state — SCO torn down, focus abandoned,
     * TTS stopped. The next BVRA press starts a fresh interaction with no lingering state.
     */
    const val WATCHDOG_RESET = "watchdog_reset"
    /**
     * The rider repeated the same action within [com.moto.voice.pipeline.DedupeGuard.WINDOW_MS]
     * (spec v1.3.8 A5). Second occurrence is answered with a short "กำลังทำอยู่ค่ะ"
     * instead of re-executing — protects against double-dial / double-open.
     */
    const val DUPLICATE_ACTION = "duplicate_action"
    /**
     * A command captured during the v1.3.8 follow-up window (chat, none, cancelled
     * call, or stop → soft earcon → 4s listen) produced actionable text and was
     * re-entered into the pipeline. Set at the moment the follow-up captures text;
     * later stages may overwrite as they process the follow-up command.
     */
    const val FOLLOWUP_COMMAND = "followup_command"
    /**
     * v1.3.20 sprint part 2 — the pipeline fired a deep-link intent (typically
     * YouTube) but the target app's MediaSession never appeared within the poll
     * window. Field log 1784028862496 evidence: mediaCtrlPkgMiss=com.spotify.music
     * on every youtube_play attempt. Most likely Background Activity Launch
     * restriction while the screen was locked. Pipeline speaks
     * [com.moto.voice.nlu.ErrorSpeech.LAUNCH_BLOCKED_LOCKED] so the rider hears
     * an honest answer instead of silence + a wrong-app nudge.
     */
    const val LAUNCH_BLOCKED = "launch_blocked"
}

/**
 * v1.4.5 — prefix [DebugEntry.error] carries when it was the passive follow-up listen that
 * dropped, not the interaction's own. Mirrors STT_ERROR_LABEL_FOLLOWUP in the pipeline, which
 * is what writes it; kept here because reading the schema is this file's job.
 */
const val FOLLOWUP_STT_ERROR_PREFIX = "followup_stt"

/**
 * v1.4.6 — format an STT failure for [DebugEntry.error] as `label code@elapsedms`.
 *
 * The elapsed time is the diagnostic. Across field logs 1789561893967 and 1789637279880 the
 * 4 s follow-up window has dropped with error 11 on EVERY chat it opened after — 8 for 8,
 * `followupUsed: false` every time — so spec v1.3.8 B2's passive window has never once
 * worked for the rider. Nothing in the log says whether the recognizer died instantly or
 * sat open for the full window first, and those point at different causes. Measure before
 * fixing (ห้ามแก้ก่อนพิสูจน์); this is the measurement.
 *
 * It also makes [com.moto.voice.pipeline.VoiceCommandPipeline]'s "errored inside 800ms so it
 * never really listened" transient rule auditable from the export instead of inferred.
 */
fun sttErrorStamp(label: String, code: Int, elapsedMs: Long): String = "$label $code@${elapsedMs}ms"

object DebugLog {
    private const val MAX = 50  // spec §9
    private val list = CopyOnWriteArrayList<DebugEntry>()
    private val gson = GsonBuilder().setPrettyPrinting().create()

    /**
     * v1.4.5 — "versionName (versionCode)" of the running build, stamped onto every entry.
     * Set once by [com.moto.voice.MotoVoiceApplication.onCreate] via [bindAppVersion];
     * stays null in pure-JVM tests, which never construct an Application.
     */
    @Volatile
    var appVersion: String? = null
        private set

    /** Read the running build's version straight off the package — no BuildConfig needed. */
    @Suppress("DEPRECATION")  // versionCode, for the API < 28 branch
    fun bindAppVersion(context: Context) {
        appVersion = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val code =
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) info.longVersionCode
                else info.versionCode.toLong()
            "${info.versionName} ($code)"
        }.getOrNull()
    }

    fun new(): DebugEntry {
        val e = DebugEntry(appVersion = appVersion)
        list.add(0, e)
        while (list.size > MAX) list.removeAt(list.size - 1)
        return e
    }

    fun entries(): List<DebugEntry> = list.toList()

    fun clear() = list.clear()

    /**
     * Field-test bug 3: the exported file was reported to contain "garbage bytes"
     * before the JSON in one session. The current file this reviewer inspected is
     * clean (`0x5B 0x0A 0x20 ...` — `[\n  {`), but we harden the write path anyway:
     *
     *   - **Explicit UTF-8** (default, but explicit for review clarity).
     *   - **Delete-if-exists** so we can never append onto a stale file with the
     *     same timestamped name (paranoia — the timestamp is unique per session).
     *   - **Buffered write via FileOutputStream** — single atomic write, no
     *     intermediate reader that could leave the file partially flushed.
     *   - **No BOM** (Kotlin's Charsets.UTF_8 never emits one; documented so future
     *     maintainers don't add one thinking it "helps" some viewer).
     */
    fun exportToFile(context: Context): File {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        // v1.4.5 — the version rides in the filename as well as in every entry, so a log
        // can be triaged from the file listing alone.
        if (appVersion == null) bindAppVersion(context)
        val tag = appVersion?.substringBefore(' ')?.replace('.', '_')?.let { "v${it}_" } ?: ""
        val file = File(dir, "moto_voice_debug_${tag}${System.currentTimeMillis()}.json")
        if (file.exists()) file.delete()

        val json = gson.toJson(list.toList())
        file.outputStream().buffered().use { out ->
            out.write(json.toByteArray(Charsets.UTF_8))
            out.flush()
        }
        return file
    }
}
