# v1.4.16 — Javis remembers the conversation and answers at length when asked

Date: 22 Dec 2026 · Branch: `claude/busy-dijkstra-h4yi7e` · versionCode 65 · versionName 1.4.16 ·
Builds on v1.4.15 (bcbe0af) · **awaiting rider validation**

Design: `.claude/design-2026-12-22-javis-conversation.md` (Thai, approved by the owner).
Plan: `.claude/plan-2026-12-22-javis-conversation.md`.

## Why

The owner wants to talk with a smart assistant. Javis already runs on Claude Sonnet 5.5, but every
command went out alone (the body had only `text` and `llm`), so a follow-up like
"แล้วเพลงไหนของเขาดังสุด" had nothing to refer to. Chat answers were also capped at 2 sentences.

This is a new feature during the stabilization sprint, on the owner's explicit decision
(22 Dec 2026).

## What changed in the app

- `data/ConversationMemory.kt` (new): the last 6 exchanges that reached the workflow, oldest
  first, in RAM only. More than 15 minutes since the last exchange starts a new conversation.
  A media turn (youtube_play / spotify_play / seek) reads `ok` when the history is sent, so a
  `launchBlocked` stamped later by the nudge still reaches Claude as failed. Every other turn
  freezes `ok` when it is recorded (`outcomeOf`): a follow-up shares the debug entry, and its own
  launch failure must not mark the turn before it failed (review I2; v1.4.10 log entries
  1794222523994 and 1794222637676 had a follow-up music request end `launch_blocked`).
- `network/WebhookClient.kt`: `call(text, history, onProgress)`; the body gains `history` only
  when there is one (`requestBodyJson`). Warm-up ping, settings test, onboarding and SystemStatus
  send the old body.
- `pipeline/VoiceCommandPipeline.kt` `processText`: reads the history with
  `SystemClock.elapsedRealtime()`, sends it on the first call and on the MusicSourceRule retry,
  and records the rider's own sentence plus Claude's action, query and speak after the action
  runs. Nothing is recorded when the webhook fails.
- `pipeline/InteractionDeadline.kt` (new): the interaction watchdog's deadline (review I1). It
  still starts at 45 s and still stops a wedged pipeline, but a reply about to be spoken adds
  150 ms per character + 10 s, and the follow-up window opens with a fresh 45 s. It never moves
  in. Field logs speak chat replies at 10.5–11.1 Thai chars/s (84 chars → 7.6 s, 115 chars →
  10.9 s, a 115-char interaction took 22.4 s end to end), so the old fixed 45 s would cut a
  5-sentence answer or the follow-up after a long one. `speakAndRemember` and the "ทวนอีกที"
  repeat go through `speakWithinDeadline`.
- `debug/DebugLog.kt`: `DebugEntry.conversationTurns` = how many earlier exchanges went along.
- Media code is not touched. Iron rules #1–#3 are unaffected: no new media operation, target
  package or media key.

## Wire contract

```json
{"text": "แล้วเพลงไหนของเขาดังสุด", "llm": "api",
 "history": [{"user": "เปิดเพลง coldplay", "action": "youtube_play", "query": "Coldplay",
              "speak": "เปิดเพลงของ Coldplay ค่ะ", "ok": true}]}
```

Either side can ship first: an old workflow ignores `history`, an old app never sends it.

## What changed in n8n (workflow 6iiSeoaoV35wNBA3)

**Published 22 Dec 2026 as version `5940c71c-fdbe-477f-ae5e-bdb415c0b246`** after the owner said
"บันทึกและ publish". Local files and checks:
`.claude/n8n-chat/new/` and `node .claude/n8n-chat/check_chat.js` (18 checks pass;
`node .claude/n8n-music/test_extract.js .claude/n8n-chat/new/Extract_Intent.js` 21/21).

- Build Prompt: reads `history` from the Webhook node (Parse Request untouched), validates it
  (6 turns, user 300 / query 200 / speak 600 chars, unknown action → none), and puts it before
  the latest sentence. New rule 7 (1–2 sentences normally, up to 5 when asked to explain), a
  "บทสนทนาต่อเนื่อง" section (decide the action from the latest sentence only; Spotify only from
  the latest sentence), one longer example. `MAX_HISTORY = 0` turns the memory off without an
  app release.
- Build Claude Body: sends every non-system message; `max_tokens` 400 → 1000.
- Extract Intent (review I3): a follow-up with no music word ("ไม่ใช่อันนั้น", "เอาอีกอัน") right
  after a music request still counts as music when Claude gives `music_lang`, so it is not
  searched as a recent Thai show. `music_lang` alone still never turns a show into music.
- Rollback target: version `f853fc7b-4ae1-49a3-852c-b7f1fc0658dd`.

## Validation

- `gradle testDebugUnitTest assembleDebug`: BUILD SUCCESSFUL, 85 suites, 825 tests, 0 failures
  (797 before; +14 ConversationMemoryTest, +9 InteractionDeadlineTest, +4 WebhookRequestBodyTest,
  +1 MusicSourceRuleTest).
- Fresh whole-change review (Opus 5.5): 0 critical, 3 important (all fixed test-first above),
  6 minor (deferred, listed below).
- APK `aapt`: versionCode 65, versionName 1.4.16 (suite re-run after the bump: same 825, 0 failures).
- v1.4.15 was committed first on its own (bcbe0af) and tested alone: 82 suites, 797 tests, 0 failures.
- n8n, after the save: all three nodes byte-equal to `.claude/n8n-chat/new/`; the other 19
  nodes, the connections and the settings unchanged.
- n8n pinned run 303125 (Webhook, Parse Request `authorized: true`, Call Claude and YouTube
  pinned; no token, no external calls): a 2-turn history gave Claude 5 messages in order, the
  failed song turn carried `"result":"failed"`, `max_tokens` 1000, and "ไม่ใช่อันนั้น เอาของ Ed
  Sheeran" came out `_isMusic: true`, `en`.
- n8n pinned run 303126, the old app's request (no `history`): "เปิดเรื่องเล่าเช้านี้" still went
  to the channel and the live clip. So the installed v1.4.14-rc1 (same request shape as v1.4.15)
  keeps working on the new workflow.
- Not verified: Claude's real answers with history, and how long a 5-sentence answer takes.
  Call Claude times out at 20 s and the app waits 15 s by default; read `webhookTimeMs` on long
  answers in the next log. Parse Request was never read (it holds the auth token).
- **Claude could NOT run the Acceptance Suite** (no device access) — awaiting rider validation.

## Road checklist for the next log

1. "เปิดเพลง coldplay", then "แล้วเพลงไหนของเขาดังสุด": the answer is about Coldplay.
2. "อธิบายหน่อยว่าทำไมต้องเปลี่ยนน้ำมันเครื่อง": 3–5 spoken sentences, no lists.
3. "โทรหา <someone>", hang up, then "ขอบคุณนะ": a chat reply, no second call.
4. "เปิด spotify", then "เอาเพลงอื่น": YouTube.
5. In the debug log, `conversationTurns` counts up within a ride and is 0 after 15 quiet minutes.
   In n8n, Call Claude's `messages` hold the history, `usage.cache_read_input_tokens > 0` after
   the first call, and each call stays near the 2.4–3.1 s baseline.
6. A long explanation, then a spoken follow-up question in the 4 s window: no `watchdog_reset`,
   nothing cut mid-sentence, and the follow-up answer is back to 1–2 sentences.
7. "เปิดเพลง coldplay", then "ไม่ใช่อันนั้น": an English Coldplay song, not a Thai clip (in n8n,
   Extract Intent shows `_isMusic: true`, `_relLang: "en"`).
8. Right after a call, "โอเค" or "ได้เลย": a chat reply, never a second call.
9. "เปิดเรื่องเล่าเช้านี้" right after a song: the news channel, as before.

## Deferred minor findings (not fixed)

- `ConversationTurn` has no `@SerializedName` / keep rule: a minified release build would rename
  the history fields. Only the debug APK ships today.
- `ok` covers only `launchBlocked`: give-up, a cancelled call, or contact-not-found reach Claude
  as success.
- The local LLM (Ollama) might copy the shorter history JSON and drop `contact`. Try `llm=local`
  once.
- `max_tokens` 1000 may be tight for a long Thai answer plus thinking. Check
  `usage.output_tokens` and `stop_reason` on the road.
- `conversationTurns` is overwritten when a follow-up re-enters `processText`.
