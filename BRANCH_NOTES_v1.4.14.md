# v1.4.14 — "ปิดแอป" really closes, and the TV theory gets a log field

Branch: `claude/busy-dijkstra-h4yi7e` · versionCode 63 · versionName 1.4.14 · **awaiting rider validation**

Field log 1797900533372, `appVersion 1.4.13 (62)`, 36 entries, 11–21 Dec 2026, helmet SCO,
phone locked behind a secure keyguard on every YouTube open. Rider: "still can't open while the
screen is locked, mostly in the evening. I want a voice command that closes YouTube and Spotify
so I can start fresh. Maybe the TV at home is on YouTube and the app asks to connect to it."

## Scorecard: what YouTube was doing when we fired decides the result

| prior session at fire time | opens | result |
|---|---|---|
| **playing** | 8 | 7 `confirmed`; 1 right clip loaded but `giveUp` (1796952102322) |
| **none** (cold) | 5 | 3 `confirmed` (1796951843247, 1797382832936, 1797469547792, all on home Wi-Fi, morning); 2 `noSession` (1796989204584, 1796989277147, evening, cellular) |
| **stopped / paused / error** | 6 | **0** — five `switchNeedsUnlock` → `launchBlocked(stillPriorPaused)`, one `wrongVideo` |

The six: 1796952589629 (stopped), 1796952740928 (error), 1797471766628 (paused),
1797507805311 (stopped), 1797507860159 (stopped), 1797816522265 (stopped). Morning and evening
alike, so this row is not the evening problem.

* ✅ **v1.4.13's wake works.** Three warm switches from a playing target logged
  `restartSettling(stopped);nudge→wakeRestart(plain)@~6900ms;…` and two ended `confirmed`
  (1796953662557, 1797469741574), the third loaded the right clip but never started
  (1796952102322, `giveUp`). Four more landed on their own after `restartSettling`, one
  without it (1797471679127, `sessionSeen(playing)` → `confirmed`).
* ❌ **A stopped/paused target never switches**, and we give up fast: `mediaResolvedMs`
  3329–3353 on all five `stillPriorPaused`, i.e. at `refireAt`, by the v1.4.8 rule.
* ❌ **Two evening cold opens never got a session** (11 Dec 18:40–18:42), followed by a
  `playContinue→refireDeeplink` that also ended `noSession` (1796989319238). Spotify had been
  playing; only Spotify was listed at block time.

## The rider already tried his fix by voice, and we lied to him

Entry 1796990070128 "ปิด app youtube" and entry 1797507978177 "ปิด spotify" both went to the
webhook, came back `action=stop`, and were executed as `pauseTarget` on both apps — while Javis
said "ปิดยูทูบให้แล้วค่ะ" / "ปิดสปอติฟายให้แล้วค่ะ". Nothing was closed.

His idea fits the scorecard: a stopped target is 0 for 6, a cold one 3 for 5. Turning the first
into the second is exactly "close the app and start again".

## What "close" can mean on Android 14+

There is no public way for one app to force-stop another. `ActivityManager.killBackgroundProcesses`
only reaches the caller's own processes since API 34, so it is not used. What the rider does with
his thumb is the closest thing we can do: **stop the player and dismiss its media notification**,
after which a media app normally releases its session. Whether YouTube really lets go, and whether
the next locked open then behaves like the cold opens that landed, is what the next log answers.

## Change

* **`LocalIntercept.Intercept.CloseApps(targets)`** — caught before the webhook (and before Stop):
  * an app named right after the verb: "ปิด app youtube", "ปิด spotify", "ปิดยูทูบ",
    "ปิด YouTube กับ Spotify", "ปิดทั้ง youtube และ spotify", "ออกจาก youtube" → the apps named;
  * "ปิดแอป" alone or with a filler ("ปิดแอปเพลง", "ปิดแอปทั้งหมด", "ช่วยปิดแอปให้หน่อย") → both;
  * not a close: anything that also says เปิด/เล่น ("ปิดยูทูบแล้วเปิดเพลงใหม่" stays with the
    webhook), "ปิดเพลง" / "ปิดวิทยุ" (still Stop), "ปิดแอปไลน์" (not our app). The verb must not
    be the tail of "เปิด".
* **`MediaOrchestrator.closeApps`** — after the normal stop sequence (permanent focus, so
  Spotify gets a LOSS it does not auto-resume from): per target `pause()` + `stop()` on its own
  controller, dismiss its media notification twice 600 ms apart through
  `MotoMediaNotificationListener` (which now keeps its bound instance), wait 1.2 s, then look:
  session gone → `Gone`, still listed → `StillThere`. About 2.5 s in all.
* **Spoken line says what is true** (`CloseApps.lineFor`): "ปิดยูทูบกับสปอติฟายแล้ว สั่งเปิดใหม่
  ได้เลย" only when every session is gone; "หยุดยูทูบแล้ว แต่ปิดแอปให้ไม่ได้" when one is still
  there; "ไม่มีแอปเพลงเปิดค้างอยู่" when there was nothing; a permission line without
  notification access.
* **`DebugEntry.mediaTvHint`** — stamped whenever a YouTube launch resolves:
  `session=<local|remote|none>;notifs=<channel:title|…>`. YouTube's Sep 2026 update lets the phone
  detect a TV signed in to the same account without shared Wi-Fi and bring up a companion panel
  on its own. If that is what eats the evening cold opens, the failing entries will show a
  `remote` session or a TV-looking YouTube notification and the good ones will not.

Iron rules: #1 only targeted controllers and the target's own media notification, no media key
(the permission-less pause is the existing stop sequence); #2 unchanged, `lastVideoId` is kept so
"เล่นต่อ" after a close reopens the last clip cold; #3 every step and the per-app result are in
the op log: `closeApp:stop(<state>)`, `closeApp→dismiss#<n>(found=<k>|listenerUnbound)`,
`closeApp→sessionGone|sessionStill(<state>)|notRunning(notifLeft=<k>)`.

## Not changed, on purpose

* **The 0-for-6 stopped/paused switch.** There is a lead: the plain launch is not the no-op
  v1.4.8 took it for. 1796952589629 asked for "Best English Songs…" and was declared
  `stillPriorPaused` at 3.3 s; the next launch (1796952740928, a different clip) started
  "Best English Songs…" (`wrongVideo`). And 1797471766628's clip is the prior title of
  1797507805311 ten hours later. So the clip gets loaded and waits, like the v1.4.13 restart did.
  A v1.4.13-style plain wake on this branch is the obvious next fix, but it is a second change to
  the same path; this build keeps one change per symptom so the close command can be read cleanly.
* The evening `noSession` cold opens. No fix until `mediaTvHint` says what they are.

## What the next log should show

* "ปิดแอป" / "ปิด YouTube": `finishReason: intercepted`,
  `webhookRequest: [intercepted: CloseApps]`, ops ending `closeApp→sessionGone` for each app, and
  the next open with **no** `mediaPriorTitle` (a cold start). If YouTube's line says
  `sessionStill(stopped)` the close did not work on this phone: send the log, the `notifLeft` and
  `dismiss#` counts say whether the notification went.
* The open after a close: `sessionSeen(none)` → `play#…` → `confirmed`, like the morning cold opens.
* `mediaTvHint` on every resolved YouTube open, good and bad, so the evening entries can be
  compared with the morning ones.

## Claude could NOT run

Acceptance A–I — no device. The close path (does YouTube release its session after stop +
dismiss?) is instrumented behaviour for the road test. Locally: `testDebugUnitTest` (82 suites,
783 tests, 0 failures; new: `LocalInterceptCloseAppsTest` 15, `CloseAppsTest` 11) and
`assembleDebug` (`versionCode 63`, `versionName 1.4.14`).
