package com.moto.voice.nlu

/**
 * Central vocabulary of TTS lines spoken by the pipeline. Every line has TWO variants —
 * feminine (ค่ะ / นะคะ) and masculine (ครับ / นะครับ) — and the getter picks the right
 * one from the current [PersonaHolder].
 *
 * Kept as an `object` with `val get()` properties (not `const val`) so existing call sites
 * like `ErrorSpeech.THINKING` still compile unchanged and produce persona-correct output.
 */
object ErrorSpeech {

    // ─── Webhook progress (§1.2, §1.3) ────────────────────────────────────────
    val THINKING: String get() = pick("กำลังคิดค่ะ รอสักครู่นะคะ", "กำลังคิดครับ รอสักครู่นะครับ")
    val ONE_MORE_MOMENT: String get() = pick("อีกนิดนะคะ", "อีกนิดนะครับ")

    // ─── Webhook failure categories (§1.4, §6) ────────────────────────────────
    val OFFLINE_LIMITED: String get() = pick(
        "โหมดออฟไลน์ค่ะ ทำได้เฉพาะโทรกับหยุดเล่นนะคะ",
        "โหมดออฟไลน์ครับ ทำได้เฉพาะโทรกับหยุดเล่นนะครับ",
    )
    val TIMEOUT_WITH_FALLBACK: String get() = pick(
        "ระบบหลักช้า ทำแบบออฟไลน์ให้ค่ะ",
        "ระบบหลักช้า ทำแบบออฟไลน์ให้ครับ",
    )
    val TIMEOUT_NO_FALLBACK: String get() = pick(
        "ระบบช้ามากตอนนี้ ทำได้เฉพาะโทรกับหยุดเล่นค่ะ",
        "ระบบช้ามากตอนนี้ ทำได้เฉพาะโทรกับหยุดเล่นครับ",
    )
    val HTTP_401: String get() = pick(
        "ระบบปฏิเสธการเชื่อมต่อค่ะ ตรวจสอบโทเค็นในแอปนะคะ",
        "ระบบปฏิเสธการเชื่อมต่อครับ ตรวจสอบโทเค็นในแอปนะครับ",
    )
    val HTTP_OTHER: String get() = pick(
        "เซิร์ฟเวอร์มีปัญหาชั่วคราวค่ะ ลองใหม่อีกครั้งนะคะ",
        "เซิร์ฟเวอร์มีปัญหาชั่วคราวครับ ลองใหม่อีกครั้งนะครับ",
    )

    // ─── Feature-specific errors (§6.4, §6.5, §6.7) ───────────────────────────
    val YOUTUBE_NOT_FOUND: String get() = pick(
        "ค้นหาไม่ได้ชั่วคราวค่ะ ลองพูดชื่อเจาะจงกว่านี้แล้วลองอีกครั้งนะคะ",
        "ค้นหาไม่ได้ชั่วคราวครับ ลองพูดชื่อเจาะจงกว่านี้แล้วลองอีกครั้งนะครับ",
    )
    val FM_STREAM_FAILED: String get() = pick(
        "เปิดสถานีไม่สำเร็จค่ะ สถานีอาจมีปัญหาชั่วคราว",
        "เปิดสถานีไม่สำเร็จครับ สถานีอาจมีปัญหาชั่วคราว",
    )
    val NO_CELL_SIGNAL: String get() = pick(
        "ตอนนี้ไม่มีสัญญาณโทรศัพท์ค่ะ ลองใหม่อีกครั้งนะคะ",
        "ตอนนี้ไม่มีสัญญาณโทรศัพท์ครับ ลองใหม่อีกครั้งนะครับ",
    )

    // ─── STT input problems (§4) ──────────────────────────────────────────────
    val NOT_HEARD_RETRY: String get() = pick("ไม่ได้ยินค่ะ พูดอีกครั้งนะคะ", "ไม่ได้ยินครับ พูดอีกครั้งนะครับ")
    val NOT_HEARD_GIVING_UP: String get() = pick(
        "ยังไม่ได้ยินค่ะ ลองใหม่อีกครั้งนะคะ",
        "ยังไม่ได้ยินครับ ลองใหม่อีกครั้งนะครับ",
    )

    /**
     * v1.3.41 — the listen died on a recognizer/server error, not on silence.
     *
     * Field log 1787294052224: every entry carrying `error: "STT 11"`
     * (`ERROR_SERVER_DISCONNECTED`) fails instantly, so the rider heard [NOT_HEARD_RETRY] and
     * then [NOT_HEARD_GIVING_UP] back to back with no real chance to speak in between —
     * *"ยังไม่ทันรอฟังก็พูดขึ้นมาว่า ยังไม่ได้ยิน อีกครั้ง"*. Blaming him for not speaking is
     * also simply wrong: Google's recognizer dropped the connection. Different wording, and
     * it tells him the useful thing — press the button again rather than talk louder.
     */
    val STT_SERVER_TROUBLE: String get() = pick(
        "ระบบฟังเสียงขัดข้องค่ะ กดปุ่มลองใหม่นะคะ",
        "ระบบฟังเสียงขัดข้องครับ กดปุ่มลองใหม่นะครับ",
    )

    // ─── Barge-in (§3) ────────────────────────────────────────────────────────
    val CANCELLED: String get() = pick("ยกเลิกแล้วค่ะ", "ยกเลิกแล้วครับ")

    // ─── Preflight / self-check (§5.1) — spoken from VoiceCommandService ─────
    val PREFLIGHT_NOT_DEFAULT: String get() = pick(
        "แอปนี้ยังไม่ได้เป็น Default Assistant ค่ะ เปิดแอปเพื่อแก้ไขนะคะ",
        "แอปนี้ยังไม่ได้เป็น Default Assistant ครับ เปิดแอปเพื่อแก้ไขนะครับ",
    )
    val PREFLIGHT_MISSING_MIC: String get() = pick(
        "สิทธิ์ไมโครโฟนหายไปค่ะ เปิดแอปเพื่อแก้ไขนะคะ",
        "สิทธิ์ไมโครโฟนหายไปครับ เปิดแอปเพื่อแก้ไขนะครับ",
    )
    val PREFLIGHT_MISSING_CONTACTS: String get() = pick(
        "สิทธิ์รายชื่อหายไปค่ะ เปิดแอปเพื่อแก้ไขนะคะ",
        "สิทธิ์รายชื่อหายไปครับ เปิดแอปเพื่อแก้ไขนะครับ",
    )
    val PREFLIGHT_MISSING_CALL: String get() = pick(
        "สิทธิ์โทรออกหายไปค่ะ เปิดแอปเพื่อแก้ไขนะคะ",
        "สิทธิ์โทรออกหายไปครับ เปิดแอปเพื่อแก้ไขนะครับ",
    )

    // ─── Interaction utility lines (previously hardcoded) ────────────────────
    /** HelmetGreeter says this the moment the helmet connects. */
    val HELMET_READY: String get() = pick("พร้อมใช้งานค่ะ", "พร้อมใช้งานครับ")

    /** YouTube picker fallback when the rider doesn't pick after 2 rounds — spec §4.1. */
    val YT_PICKER_DEFAULT_FIRST: String get() = pick("เปิดอันแรกให้นะคะ", "เปิดอันแรกให้นะครับ")

    /** YouTube picker second-round retry lead-in. */
    val YT_PICKER_UNCLEAR_PREFIX: String get() = pick("ไม่ชัดค่ะ ลองอีกที ", "ไม่ชัดครับ ลองอีกที ")

    /** Settings "ทดลองฟัง" preview line — synthesized on demand, so intentionally short. */
    val PREVIEW_SAMPLE: String get() = pick(
        "สวัสดีค่ะ ทดสอบความเร็วเสียงพูด",
        "สวัสดีครับ ทดสอบความเร็วเสียงพูด",
    )

    /**
     * Spec v1.3.8 A5 — spoken when the pipeline detects the SAME action + payload
     * within [com.moto.voice.pipeline.DedupeGuard.WINDOW_MS] of the previous execution.
     * Keeps the answer short so the rider isn't punished for a stutter or a helmet
     * button double-press: just a 1-word acknowledgment that we've got it.
     */
    val ACTION_IN_PROGRESS: String get() = pick("กำลังทำอยู่ค่ะ", "กำลังทำอยู่ครับ")

    // ─── Spec v1.3.8 B3 — random pre-action openers ──────────────────────────
    // Prepended to webhook "speak" fields that start with "กำลัง" so the assistant
    // doesn't sound robotically identical every time. Weighted so the "no prefix"
    // path is most common (RandomOpener) and total audio stays ≤ 1s.

    /** "ได้เลยค่ะ " / "ได้เลยครับ " — pre-action acknowledgment, feminine/masculine variant. */
    val OPENER_DAI_LEUY: String get() = pick("ได้เลยค่ะ ", "ได้เลยครับ ")
    /** "จัดให้ค่ะ " / "จัดให้ครับ " — pre-action acknowledgment, casual/warm variant. */
    val OPENER_JAT_HAI: String get() = pick("จัดให้ค่ะ ", "จัดให้ครับ ")

    // ─── Spec v1.3.8 B4 — time-based helmet-connect greetings ────────────────
    // Replace the old flat HELMET_READY. Rider hears one of three based on hour;
    // all ≤ 1.5s and all pre-synthesized so the greet is instant off SCO connect.

    /** 05:00–10:59 wake-up energy. */
    val GREET_MORNING: String get() = pick("อรุณสวัสดิ์ค่ะ", "อรุณสวัสดิ์ครับ")
    /** 11:00–18:59 midday travel. */
    val GREET_MIDDAY: String get() = pick("พร้อมเดินทางแล้วค่ะ", "พร้อมเดินทางแล้วครับ")
    /** 19:00–04:59 evening safety wish. */
    val GREET_EVENING: String get() = pick("ขี่ปลอดภัยนะคะ", "ขี่ปลอดภัยนะครับ")

    // ─── Spec v1.3.8 B5 — media-context intercept responses ──────────────────

    /** After "อันต่อไป" but the videos list has no next entry. */
    val NEXT_VIDEO_EXHAUSTED: String get() = pick(
        "หมดตัวเลือกแล้วค่ะ ลองค้นใหม่นะคะ",
        "หมดตัวเลือกแล้วครับ ลองค้นใหม่นะครับ",
    )
    /** After "เมื่อกี้อะไร" but no media has been opened yet this session. */
    val WHAT_IS_PLAYING_NONE: String get() = pick(
        "ยังไม่ได้เปิดอะไรค่ะ",
        "ยังไม่ได้เปิดอะไรครับ",
    )

    /**
     * Spec v1.3.9 §2.3 — appended to confirm/disambig/slot-fill prompts for the
     * first [com.moto.voice.data.AppSettings.TEACHING_MODE_BUDGET] uses after install.
     * After the budget is spent the hint auto-suppresses so returning riders don't
     * hear it repeatedly. Persona-aware.
     */
    val TEACHING_HINT: String get() = pick(" ตอบหลังเสียงติ๊งนะคะ", " ตอบหลังเสียงติ๊งนะครับ")

    /**
     * v1.3.10 — spoken when slot-fill or another prompt-answer window couldn't
     * even reach Google's speech server (STT ERROR_SERVER_DISCONNECTED / NETWORK /
     * NETWORK_TIMEOUT / SERVER). Field report: the rider said "เปิด YouTube",
     * heard "เปิดอะไรดีคะ", then heard "ยกเลิกแล้ว" — leaving them confused
     * because from the outside it looked like they were told to cancel. This
     * line makes it clear it's a server hiccup, not a rejection.
     */
    val SERVER_UNAVAILABLE: String get() = pick(
        "ระบบไม่ตอบชั่วคราวค่ะ ลองใหม่นะคะ",
        "ระบบไม่ตอบชั่วคราวครับ ลองใหม่นะครับ",
    )

    // ─── v1.3.11 §2 / §3 — MediaController control feedback ─────────────────

    /**
     * §2.2 fallback speech — spoken when we dispatched KEYCODE_MEDIA_FAST_FORWARD/REWIND
     * because we have no MediaController to confirm the seek actually took. Non-
     * committal per approval note: "without a controller we can't verify success,
     * so the fallback TTS must be non-committal ('ลองเลื่อนให้แล้วค่ะ') instead of
     * asserting the seek happened."
     */
    val SEEK_ATTEMPTED: String get() = pick(
        "ลองเลื่อนให้แล้วค่ะ",
        "ลองเลื่อนให้แล้วครับ",
    )

    /**
     * §3.1 confirmed-play speech — spoken ONLY after the YouTube MediaController's
     * PlaybackState observed STATE_PLAYING. Shortest possible line per spec so it
     * doesn't stack on top of the media audio the rider just wanted to hear.
     * Pre-synthesized.
     */
    /**
     * v1.4.4 — `action=seek` arrived without an amount. `frequency=0` means "resume" by
     * contract, but a NULL amount was read as 0 and restarted the video from the top while
     * the rider was told it had rewound (review finding). Ask instead of guessing.
     */
    val SEEK_AMOUNT_UNKNOWN: String get() = pick(
        "ไม่แน่ใจว่าจะเลื่อนไปเท่าไหร่ค่ะ ลองบอกเป็นวินาทีหรือนาทีนะคะ",
        "ไม่แน่ใจว่าจะเลื่อนไปเท่าไหร่ครับ ลองบอกเป็นวินาทีหรือนาทีนะครับ",
    )

    val MEDIA_PLAY_CONFIRMED: String get() = pick("เล่นแล้วค่ะ", "เล่นแล้วครับ")

    /**
     * §3.1 fallback speech — YouTube deep-link succeeded (the app opened) but the
     * MediaController still wasn't in STATE_PLAYING after the poll + one play()
     * attempt. Tells the rider what actually happened.
     */
    val MEDIA_OPENED_NOT_PLAYING: String get() = pick(
        "เปิดหน้าวิดีโอให้แล้ว แต่ยังไม่เล่นค่ะ",
        "เปิดหน้าวิดีโอให้แล้ว แต่ยังไม่เล่นครับ",
    )

    /**
     * v1.3.20 sprint part 2 — the deep-link intent was fired but the target app's
     * MediaSession NEVER registered (not even in "opened not playing" state).
     * Almost certainly a Background Activity Launch block while the screen was
     * locked. Honest report to the rider so they know to unlock the phone rather
     * than assume the assistant is broken.
     */
    val LAUNCH_BLOCKED_LOCKED: String get() = pick(
        "เปิดไม่ได้ตอนจอล็อคค่ะ ลองปลดล็อคก่อนนะคะ",
        "เปิดไม่ได้ตอนจอล็อคครับ ลองปลดล็อคก่อนนะครับ",
    )

    /**
     * v1.3.34 — the `noSession` block while the screen is UNLOCKED. Field log
     * 1786018272868 (entry 1786016733912): screenLocked=false, the deep link fired
     * but YouTube's MediaSession never registered in the poll window (the clip never
     * loaded — weak signal during the test). declareLaunchBlocked spoke
     * LAUNCH_BLOCKED_LOCKED ("unlock first") — a wrong instruction the rider could SEE
     * was false because the screen was unlocked in front of him. This is the honest
     * unlocked line: it just didn't start, try again — never tell an unlocked rider to
     * unlock.
     */
    val LAUNCH_FAILED_NO_SESSION: String get() = pick(
        "เปิดยูทูบไม่สำเร็จค่ะ ลองสั่งใหม่อีกครั้งนะคะ",
        "เปิดยูทูบไม่สำเร็จครับ ลองสั่งใหม่อีกครั้งนะครับ",
    )

    /**
     * v1.4.2 — the `sessionLost` variant: YouTube DID start the requested video and then
     * stopped within the window (field log 1789518388540). Telling the rider it "couldn't
     * open" was false — he unlocked and found it open. Say what happened and the one thing
     * that is known to make it play: looking at it.
     */
    val MEDIA_STOPPED_AFTER_OPEN: String get() = pick(
        "เปิดยูทูบแล้วแต่วิดีโอหยุดเองค่ะ ลองปลดล็อคจอดูนะคะ",
        "เปิดยูทูบแล้วแต่วิดีโอหยุดเองครับ ลองปลดล็อคจอดูนะครับ",
    )

    /**
     * v1.3.30 — the `stillPrior` variant of a blocked switch. Field log 1784551582120:
     * every launch_blocked entry was a locked YouTube→YouTube switch where YouTube was
     * ALREADY open and playing the previous clip — the new clip just didn't navigate
     * inside the 9s window (it landed a bit later; the next command's prior-title proves
     * it). Speaking LAUNCH_BLOCKED_LOCKED ("can't open, unlock first") there contradicts
     * what the rider hears (audio IS playing) — the reported "confusing" TTS. This is the
     * honest line: it's still on the old clip, say it again (the manual retry lands it).
     */
    val SWITCH_NOT_LANDED: String get() = pick(
        "ยังเปลี่ยนคลิปไม่ทันค่ะ ลองสั่งเปลี่ยนอีกครั้งนะคะ",
        "ยังเปลี่ยนคลิปไม่ทันครับ ลองสั่งเปลี่ยนอีกครั้งนะครับ",
    )

    /** Every system line, in a stable order — used by the pre-synthesize cache warmer. */
    /**
     * v1.4.5 — `action=spotify_play` resumed Spotify but Spotify had no session, so all we
     * could do was launch the app; it comes up paused. Never claim playback we can't see.
     */
    val SPOTIFY_OPENED_NOT_PLAYING: String get() = pick(
        "เปิดสปอติฟายให้แล้ว แต่ยังไม่เล่นค่ะ",
        "เปิดสปอติฟายให้แล้ว แต่ยังไม่เล่นครับ",
    )

    /**
     * v1.4.12 — the workflow chose Spotify for a sentence that never named it, and asking
     * again for YouTube did not produce a video. See [MusicSourceRule].
     */
    val YOUTUBE_DEFAULT_FAILED: String get() = pick(
        "ยังหาเพลงจากยูทูบไม่ได้ค่ะ ลองสั่งใหม่อีกครั้งนะคะ",
        "ยังหาเพลงจากยูทูบไม่ได้ครับ ลองสั่งใหม่อีกครั้งนะครับ",
    )

    /** v1.4.5 — `action=spotify_play` could not even get Spotify open (not installed?). */
    val SPOTIFY_LAUNCH_FAILED: String get() = pick(
        "เปิดสปอติฟายไม่สำเร็จค่ะ ลองสั่งใหม่อีกครั้งนะคะ",
        "เปิดสปอติฟายไม่สำเร็จครับ ลองสั่งใหม่อีกครั้งนะครับ",
    )

    /**
     * v1.4.7 — the deep link fired, YouTube is open with the video loaded, and it simply will
     * not start playing while the Activity is held behind a secure keyguard.
     *
     * Field log 1789649814596 plus the rider's own report: three `noSession` blocks with
     * `fsiTrampolineLaunchOk=true`, and **unlocking the screen made YouTube play by itself**.
     * So neither of the older lines is true here — [LAUNCH_BLOCKED_LOCKED] ("เปิดไม่ได้") is
     * false because it did open, and [LAUNCH_FAILED_NO_SESSION] ("ลองสั่งใหม่อีกครั้ง") asks for
     * something that provably cannot work: three for three, saying it again reproduced the
     * same block. This says the true thing, and the true thing is also the useful thing.
     */
    val MEDIA_WAITING_FOR_UNLOCK: String get() = pick(
        "เปิดยูทูบไว้ให้แล้ว แต่ยังเล่นไม่ได้ตอนจอล็อคค่ะ ปลดล็อคจอแล้วจะเล่นเลยนะคะ",
        "เปิดยูทูบไว้ให้แล้ว แต่ยังเล่นไม่ได้ตอนจอล็อคครับ ปลดล็อคจอแล้วจะเล่นเลยนะครับ",
    )

    /**
     * v1.4.8 — the rider paused YouTube from the helmet, then asked for a different clip
     * while the screen was locked. Behind a secure keyguard a paused YouTube cannot take the
     * switch (the restarted task never resumes — v1.4.7), so [SWITCH_NOT_LANDED]'s
     * "ลองสั่งเปลี่ยนอีกครั้ง" is advice that provably cannot work: four for four in field
     * log 1789697284287. What does work: the helmet's play button resumes the clip he paused
     * (we no longer destroy that session), or an unlock lets the switch land.
     */
    val SWITCH_NEEDS_UNLOCK: String get() = pick(
        "คลิปที่หยุดไว้เปลี่ยนตอนจอล็อคไม่ได้ค่ะ กดเล่นต่อได้เลย หรือปลดล็อคจอแล้วสั่งใหม่นะคะ",
        "คลิปที่หยุดไว้เปลี่ยนตอนจอล็อคไม่ได้ครับ กดเล่นต่อได้เลย หรือปลดล็อคจอแล้วสั่งใหม่นะครับ",
    )

    // ─── v1.4.14 — "ปิดแอป" (see com.moto.voice.media.CloseApps) ─────────────────
    /**
     * The named apps stopped AND their session is gone, so the next open starts cold.
     * [names] is the Thai list from CloseApps.spokenNames, e.g. "ยูทูบกับสปอติฟาย".
     */
    fun closeAppsDone(names: String): String = pick(
        "ปิด${names}แล้วค่ะ สั่งเปิดใหม่ได้เลยนะคะ",
        "ปิด${names}แล้วครับ สั่งเปิดใหม่ได้เลยนะครับ",
    )

    /**
     * Stopped, but [names] still holds a media session after stop + dismiss, so it is NOT
     * closed and the next open will still be a warm switch. Say exactly that — the webhook
     * path this replaces said "ปิดแล้ว" over a mere pause (field log 1797900533372).
     */
    fun closeAppsPartial(names: String): String = pick(
        "หยุด${names}แล้ว แต่ปิดแอปให้ไม่ได้ค่ะ",
        "หยุด${names}แล้ว แต่ปิดแอปให้ไม่ได้ครับ",
    )

    /** Neither app had a session to begin with — nothing to close, a fresh open is ready. */
    val CLOSE_APPS_NOTHING_OPEN: String get() = pick(
        "ไม่มีแอปเพลงเปิดค้างอยู่ค่ะ สั่งเปิดใหม่ได้เลยนะคะ",
        "ไม่มีแอปเพลงเปิดค้างอยู่ครับ สั่งเปิดใหม่ได้เลยนะครับ",
    )

    /** No notification access: we paused through the stop sequence but can see no session. */
    val CLOSE_APPS_NO_PERMISSION: String get() = pick(
        "หยุดเพลงแล้วค่ะ แต่ปิดแอปไม่ได้ ต้องเปิดสิทธิ์เข้าถึงการแจ้งเตือนก่อนนะคะ",
        "หยุดเพลงแล้วครับ แต่ปิดแอปไม่ได้ ต้องเปิดสิทธิ์เข้าถึงการแจ้งเตือนก่อนนะครับ",
    )

    fun allSystemLines(): List<String> = listOf(
        THINKING, ONE_MORE_MOMENT,
        OFFLINE_LIMITED, TIMEOUT_WITH_FALLBACK, TIMEOUT_NO_FALLBACK,
        HTTP_401, HTTP_OTHER,
        YOUTUBE_NOT_FOUND, FM_STREAM_FAILED, NO_CELL_SIGNAL,
        NOT_HEARD_RETRY, NOT_HEARD_GIVING_UP, STT_SERVER_TROUBLE,
        CANCELLED,
        PREFLIGHT_NOT_DEFAULT, PREFLIGHT_MISSING_MIC,
        PREFLIGHT_MISSING_CONTACTS, PREFLIGHT_MISSING_CALL,
        HELMET_READY, YT_PICKER_DEFAULT_FIRST, YT_PICKER_UNCLEAR_PREFIX,
        PREVIEW_SAMPLE,
        ACTION_IN_PROGRESS,
        // v1.3.8 additions — RandomOpener prefixes, time-based greetings, media-context lines
        OPENER_DAI_LEUY, OPENER_JAT_HAI,
        GREET_MORNING, GREET_MIDDAY, GREET_EVENING,
        NEXT_VIDEO_EXHAUSTED, WHAT_IS_PLAYING_NONE,
        TEACHING_HINT,
        SERVER_UNAVAILABLE,
        SEEK_ATTEMPTED, MEDIA_PLAY_CONFIRMED, MEDIA_OPENED_NOT_PLAYING,
        LAUNCH_BLOCKED_LOCKED, LAUNCH_FAILED_NO_SESSION, SWITCH_NOT_LANDED,
        MEDIA_STOPPED_AFTER_OPEN, SEEK_AMOUNT_UNKNOWN,
        SPOTIFY_OPENED_NOT_PLAYING, SPOTIFY_LAUNCH_FAILED, YOUTUBE_DEFAULT_FAILED,
        MEDIA_WAITING_FOR_UNLOCK, SWITCH_NEEDS_UNLOCK,
        closeAppsDone("ยูทูบกับสปอติฟาย"), closeAppsPartial("ยูทูบ"),
        CLOSE_APPS_NOTHING_OPEN, CLOSE_APPS_NO_PERMISSION,
    )

    private fun pick(feminine: String, masculine: String): String =
        when (PersonaHolder.get()) {
            Persona.Feminine -> feminine
            Persona.Masculine -> masculine
        }
}
