# v1.4.15: one restart per switch, a second plain launch for a stopped YouTube, two seek false-positives

Branch: `claude/busy-dijkstra-h4yi7e` · versionCode 64 · versionName 1.4.15 · **awaiting rider validation**

Field log 1797909160842, `appVersion 1.4.14 (63)`, 17 entries, 22 Dec 2026 08:18–08:41, helmet
SCO, cellular, phone locked behind a secure keyguard on every YouTube open. What the rider said:
"only the first command worked (เรื่องเล่าเช้านี้), after that nothing worked", and "today Spotify
opened by itself when the helmet connected".

## What happened, in order

| time | entry | said | result |
|---|---|---|---|
| 08:19:31 | 1797902371402 | "ปิด spotify ไปก่อน" | close: `sessionStill(paused)`, notification dismissed |
| 08:19:47 | 1797902387157 | "เปิด YouTube รายการเรื่องเล่าเช้านี้" | **cold open, `confirmed`** (live show) |
| 08:27:35 | 1797902855020 | "เปิดเพลงพวกแอโรบิคแจ๊ส" | prior **playing** (the live show) → `refireSwitch(clearTask)` → `restartSettling(stopped)` → `wakeRestart(plain)@13082ms` → `launchBlocked(stillPrior)` |
| 08:28:14 | 1797902894451 | "เปิดเพลงอะไรก็ได้…" | prior stopped → `switchNeedsUnlock` at 3338 ms |
| 08:29:00 | 1797902940286 | "ปิด YouTube ปิด spotify เริ่มต้นใหม่หมดเลย" | close both: both `sessionStill` |
| 08:31:19 | 1797903079984 | "เปิด YouTube กรรมกรข่าวคุยนอกกรอบ" | **caught as Seek +10 s** |
| 08:31:48 | 1797903108303 | "เปิดเพลงสากล" | prior paused → `switchNeedsUnlock` at 3346 ms |
| 08:32:17 | 1797903137320 | "กดเล่นต่อให้ที" | `playContinue` → play() on the paused old show; nothing played |
| 08:34:03 | 1797903243227 | "เปลี่ยนรายการ" | prior **error** → `switchNeedsUnlock` at 3339 ms |
| 08:34:38 | 1797903278934 | "(ก)ดเล่นต่อแล้วก็ไม่เห็นมีอะไรเกิดขึ้นเลย" | `playContinue` again, state error |
| 08:37:36 | 1797903456298 | "เปิดเพลงสากล" | prior error → `switchNeedsUnlock` at 3344 ms |
| 08:38:06 | 1797903486845 | "ขี่รถอยู่จะไปปลดล็อคจอได้ยังไง…" | **caught as Seek −10 s** |
| 08:38:39 / 08:38:53 | 1797903519653 / 1797903533403 | "ปิด YouTube" / "ปิด app youtube" | close: `sessionStill(stopped)` both times |
| 08:40:55 | 1797903655986 | "เปิดกรรมกรข่าวคุยนอกจอ" | prior stopped → `switchNeedsUnlock` at 3340 ms |

`mediaTvHint` was `session=local` on every open, and he was on cellular, away from home. The
home TV played no part this morning.

## Finding 1: the switch away from the live show tore YouTube down twice

Every locked switch from a **playing** YouTube since v1.4.11 (28 of them, field logs
1794968515443, 1795045364488, 1797900533372, 1797909160842) fires its first delivery with
CLEAR_TASK (v1.4.6). In 27 of the 28, no `refireSwitch` ran: the old session was `stopped` or the new clip was
playing before `refireAt`. Entry 1797902855020 is the only one where the old title still
reported `playing` at 2.5 s. It was a LIVE show, and it kept reporting `playing` until about
13 s. So the stillPrior escalation fired a **second** CLEAR_TASK on top of the first. The
late wake then had 5.6 s left before the window closed.

The rider got silence, and YouTube was left `stopped` on the old show. The five opens after
it all found that stuck session.

## Finding 2: a stopped/paused YouTube is now 0 for 11, and the app gives up at 3.3 s

Five more here (1797902894451, 1797903108303, 1797903243227, 1797903456298, 1797903655986) on
top of the six in field log 1797900533372. Every one gave up at `refireAt` (`mediaResolvedMs`
3338–3346), by the v1.4.8 rule that a plain delivery to a paused task "is a known no-op".

It is not a no-op. It waits, the same way v1.4.13 found our own restart waiting:

* 1797900533372 / 1796952589629 asked for "Best English Songs 2023…" with YouTube stopped and
  gave up. The rider's next open (1796952740928) asked for a different clip. What YouTube
  started was "Best English Songs 2023…" (`launchBlocked(wrongVideo)`).
* 1797900533372 / 1797471766628 asked for "Happy Relaxing Music - Jazz For Kids" with YouTube
  paused and gave up. By 1797507805311 that clip was YouTube's session title.

## Finding 3: "ปิดแอป" cannot make YouTube or Spotify let go

Five app closes over four commands (YouTube ×3, Spotify ×2): the notification was dismissed
every time (`found=1` or already gone, `notifLeft=0` after), and the session was still listed
every time (`closeApp→sessionStill(...)`). v1.4.14 assumed a media app releases its session
once its notification is gone. This log disproves that. The command still stops both apps and
says honestly that it could not close them (`closeAppsPartial`). A real cold start needs the
rider to swipe the app away or Force stop it.

## Finding 4: two sentences that were not seek commands fired one

Thai has no spaces, and SeekParser matched its verbs as bare substrings:

* "…คุยนอก**กรอ**บ" → `กรอ` → seek +10 s (1797903079984). He asked for a show.
* "ขี่ร**ถอย**ู่…" → `ถอย` → seek −10 s (1797903486845). He was complaining.

## Finding 5: Spotify on helmet connect is not Moto Voice

`HelmetGreeter.onConnected` shows a notification, speaks the greeting and warms the LLM. It sends
no media command. The same behaviour is in the code comments from field logs 1784173407858
(v1.3.25) and 1784768501667 (v1.3.31): the helmet's connect starts Spotify, the last music app.
`prepauseForeign`/`repauseForeign` already pause it before every YouTube open. Not changed here.

## Change

* **One CLEAR_TASK per launch.** `escalationSpentAtFire(firstFireRestarted)`: when the first
  delivery already carried CLEAR_TASK, `refired` starts true, so the stillPrior branch never
  fires a second one (and neither does the noSession branch, as v1.4.5 intended).
* **That launch is judged on the cold window from the first tick.**
  `firstWindowMsFor(priorTitle, firstFireRestarted)` returns 15 s instead of 9 s, so a live show
  that takes ~13 s to stop is still being watched when it does.
* **A wake always leaves 8 s to verify.** `windowAfterWake` = max(window end, wake + `WAKE_VERIFY_MS`).
  The wakes that worked in field log 1797900533372 fired with ~8 s left and confirmed
  1.5–2.0 s later. Applied to the v1.4.13 restart wake and to the new one below.
* **A stopped/paused/error prior gets one plain re-send.** `PausedPriorAction.WakePaused`: at
  `refireAt`, instead of `switchNeedsUnlock`, fire the SAME link once more, plain (no
  CLEAR_TASK, nothing torn down), logged `nudge→wakePaused(plain)@<ms>`, then keep polling for
  `WAKE_VERIFY_MS`. Only then comes the old paused-clip line. It counts as the launch's
  escalation: if it resumes the old clip instead, the rider hears that clip and "ลองสั่ง
  เปลี่ยนอีกครั้ง", never a CLEAR_TASK on top. With no link to re-send, the old early answer stays.
* **SeekParser:** `กรอ` not followed by บ/ก/ง (กรอบ, กรอก, กรอง); `ถอย` not preceded by ร (รถ).
  "รถถอยหลัง", "กรอไป 30 วิ", "ถอยหลัง 20 วิ" still seek.
* `CloseApps` KDoc records Finding 3. Behaviour unchanged.

## Iron rules

* **#1** No media key added. Both wakes are deep links to `com.google.android.youtube`, the
  explicit target.
* **#2** Unchanged: the wake re-sends the link the rider asked for in this launch.
* **#3** New ops `nudge→wakePaused(plain)@<ms>`, and the existing `wakeRestart` now
  extends the window, so the next log shows when each wake fired and what came of it.
  Failures still end in `launchBlocked(...)` with a spoken line, never silent.

## Not changed on purpose

* **"เล่นต่อ" on a paused/error session** only sends `play()` and returns. In this log both
  attempts hit the old live show that our own double restart had left behind (paused → error).
  With Finding 1 fixed that session should not exist. If a rider-paused clip also ignores
  `play()`, the next log will show it.
* **"ปิดแอป"** keeps its stop + dismiss + check. It is the only thing telling us whether a
  session lets go, and its line is already honest.
* **Spotify on connect** (Finding 5). Auto-pausing it on connect would be a new feature, and
  this is a stabilization sprint.
* **The `switchNeedsUnlock` line still says to unlock.** He can't while riding ("ขี่รถอยู่จะไป
  ปลดล็อคจอได้ยังไง"), but it is true. Rewording it is for him to decide.

## What the next log should show

* A switch from a playing YouTube: **no `refireSwitch`** after a CLEAR_TASK first delivery.
  `restartSettling` / `wakeRestart` as before, `mediaResolvedMs` up to ~21 s on a slow live show.
* A stopped/paused YouTube: `sessionSeen(stopped|paused)` → `nudge→wakePaused(plain)@~3300ms`
  → then either the new title (`play#n` → `confirmed`) or `switchNeedsUnlock` at ~11 s instead
  of ~3.3 s. A `wrongVideo` here means the wake started an older queued clip.
* "นอกกรอบ" / "รถอยู่" sentences reaching the webhook, not `[intercepted: Seek]`.

## Validation

* `gradle testDebugUnitTest assembleDebug`: BUILD SUCCESSFUL, 82 suites, 797 tests, 0
  failures/errors/skipped (783 before; +14). New/changed: `SeekParserTest` (+6),
  `LocalInterceptTest` (+2), `SelfInflictedStopTest` (rider-paused rows rewritten for the
  wake, +3), `SettlingRestartWakeTest` (+3).
* APK `aapt`: versionCode 64, versionName 1.4.15.
* **Claude could NOT run the Acceptance Suite** (ACCEPTANCE.md A–I): no device access. Whether
  the plain re-send starts the clip behind the keyguard, and whether a single restart lets the
  live show switch, can only be proven on the S24 Ultra + V11X. Two clean rounds needed before merge.
