# Mimi-AI — code review & fixes (target: Galaxy S25 Ultra)

**Status: `:app:assembleDebug` BUILD SUCCESSFUL — 0 errors, 0 warnings.**
Verified in Android Studio on 8/6/2026 against the connected SM-S938U.

The build originally failed with 13 compile errors. All 13 are fixed. Functionality was
preserved — nothing was removed. Below is every change and why.

## The 13 original compile errors

| Count | File(s) | Error |
|---|---|---|
| 4 | `BuiltIns.kt` | forward reference to `MIMI_CORE`, `YUI_CORE`, `YUI_CASUAL`, `YUI_SECRETARY` (item 1 below) |
| 8 | 8 screens | `Cannot access 'val RowColumnParentData.weight: Float': it is internal in file` (item 12) |
| 1 | `MimiAiApp.kt` | `Multiple supertypes available… e.g. 'super<Foo>'` (item 13) |

## Blockers — the app could not have compiled or run before these

**1. `data/BuiltIns.kt` — property initialization order (crash on first launch)**
`characters` and `modes` were declared *above* `MIMI_CORE`, `YUI_CORE`, `YUI_CASUAL` and
`YUI_SECRETARY`, but referenced them. Kotlin initializes `object` properties top-to-bottom, so
those prompts were still `null` when the lists were built. Both built-in characters would have
been seeded with a null `corePrompt` into a `NOT NULL` Room column → `SQLiteConstraintException`
on first launch.
*Fix:* the four prompt strings were moved above `routes` / `characters` / `modes`. Text is
byte-identical — only the order changed.

**2. `ui/ChatViewModel.kt` — missing opt-in (compile error)**
`flatMapLatest` is `@ExperimentalCoroutinesApi` in kotlinx-coroutines 1.9.0. Two call sites, no
opt-in → hard compile failure.
*Fix:* `@OptIn(ExperimentalCoroutinesApi::class)` on the class.

**3. `ui/Theme.kt` — `hexColor` produced invalid colors**
`Color(ULong)` expects Compose's internal packed half-float + color-space encoding, *not* ARGB.
`Color(0xFFA87CFFuL)` parses the low 6 bits as a color-space id (63 — undefined), so every
character theme colour was garbage or threw.
*Fix:* use the `Color(Int)` ARGB constructor.

**4. `data/Daos.kt` — `@Insert(REPLACE)` silently cascade-deleted data**
In SQLite `INSERT OR REPLACE` is DELETE+INSERT, and Room enables foreign keys. So:
- saving a character wiped **all of its modes, conversations, messages and memories**;
- saving a conversation wiped **all of its messages**.
*Fix:* `@Upsert` (real INSERT-or-UPDATE, no delete) for `RouteDao`, `CharacterDao` and
`ConversationDao`. Child tables kept `@Insert(REPLACE)` — harmless there.

## Runtime / device-specific fixes for Android 15+ (S25 Ultra)

**5. Edge-to-edge + keyboard.** `targetSdk 35` forces edge-to-edge on Android 15, and
`imePadding()` does nothing without `adjustResize`. The chat input would have sat under the
keyboard.
*Fix:* `enableEdgeToEdge()` in `MainActivity` (pinned to dark system-bar icons, since the app is
always dark), `android:windowSoftInputMode="adjustResize"` in the manifest, and `imePadding()`
moved onto the `Scaffold` so the bottom nav bar lifts with the input instead of leaving a gap.

**6. Foreground service type.** API 34+ wants the FGS type supplied at promotion time.
*Fix:* `ServiceCompat.startForeground(..., FOREGROUND_SERVICE_TYPE_DATA_SYNC)`.

**7. FGS start can legally throw.** `ForegroundServiceStartNotAllowedException` if the process
slipped to background left a placeholder bubble spinning forever.
*Fix:* the failure is caught and written onto the message as an error, with a Retry button.

**8. Job-registration race in `ChatGenerationService`.** A fast reply could run its `finally`
(which removes itself from `jobs`) *before* `jobs[id] = job` executed, stranding a stale entry and
never stopping the foreground service.
*Fix:* `CoroutineStart.LAZY`, register, then `job.start()`.

**9. Orphaned "typing…" rows.** `START_NOT_STICKY` + process death left `isStreaming = 1` forever.
*Fix:* `clearStaleStreaming()` sweep at app start.

**10. `RouteMonitor` died with whichever screen started it.** It was launched into a composition or
ViewModel scope, so leaving Settings froze the status dots everywhere else.
*Fix:* the monitor owns its own application-lifetime scope.

**11. Bottom-bar back stack.** Tapping tabs pushed duplicate destinations; leaving the app took one
Back press per tap.
*Fix:* `launchSingleTop` + a no-op when already on the destination.

**12. Eight screens imported `androidx.compose.foundation.layout.weight` (compile error).**
`Modifier.weight()` is a *member* of `RowScope` / `ColumnScope` — it needs no import. That import
line instead resolved to the library-internal `RowColumnParentData.weight` property, so every file
carrying it failed with "it is internal in file". The old build note claimed this import was
*required*; it is exactly backwards.
*Fix:* removed the import from all eight screens. No call sites changed.

**13. `MimiAiApp.kt` — ambiguous `super` (compile error).**
The class extends `Application()` *and* implements `DefaultLifecycleObserver`, which also declares
`onCreate`. Bare `super.onCreate()` is ambiguous.
*Fix:* `super<Application>.onCreate()`.

**14. Deprecated auto-mirrored icons (4 warnings).**
*Fix:* `Icons.Rounded.ArrowBack` / `Send` → `Icons.AutoMirrored.Rounded.*` in the four screens that
used them. Correct for the `supportsRtl="true"` in the manifest.

**15. Every reply was prefixed with the literal string `null` (found on device).**
Android's `JSONObject.optString(key, fallback)` does *not* return the fallback for a JSON `null` —
it passes the `JSONObject.NULL` sentinel through `String.valueOf()`, producing the four-character
string `"null"`. OpenAI-style streaming opens with
`{"delta":{"role":"assistant","content":null}}`, so that chunk appended `"null"` to the buffer
before any real token arrived. With Effort ON the whole reply then *looked* like just `null`,
because `ThinkSanitizer` correctly hides the unterminated `<think>` block and `"null"` was the only
visible text left.
*Fix:* `JsonExt.kt` adds `optStringOrEmpty()`, which checks `isNull()` first. Applied to all six
content/model reads in `LlamaCppAdapter` and `OllamaAdapter`. This also affected `complete()`, so
conversation summaries were being poisoned with `null` too.

**16. Character settings were invisibly shadowed by per-chat overrides (found on device).**
Both settings resolve the same way:

    route  = conversation.routeOverrideId ?: character.preferredRouteId
    effort = conversation.effortOverride  ?: mode.effortOverride ?: character.defaultEffort

So once a chat had a backend picked from the chat screen's route dropdown, editing that
character's preferred backend could never change that chat — and nothing in the UI said why.
*Fix:* saving a character now clears that character's per-chat route and effort overrides
(`clearRouteOverrides` / `clearEffortOverrides`), and the chat's route chip appends "• this chat"
whenever a per-chat override is active.

**17. Yui's character-level Effort switch was unreachable.**
Both built-in Yui modes hard-coded `effortOverride` (Casual = false, Secretary = true), and mode
beats character — so "Default Effort / Think" in Yui's editor was dead UI. Worse, the mode editor
used a plain `Switch`, which can only write `true`/`false`, so there was no way to ever get back to
"inherit" even though the column is nullable.
*Fix:* built-in Yui modes now ship `effortOverride = null`; the mode editor's Switch became a
three-way **Inherit / Off / On** chip group; and `repairModeEffortInherit()` runs once on launch to
null out the two built-in Yui modes on installs that were already seeded (guarded by a DataStore
flag so it never stomps a later deliberate choice).

**18. Effort ON produced an empty "…" reply — reasoning ate the whole token budget.**
Reasoning tokens are billed against the same `max_tokens` as the answer, and Qwen3 routinely spends
1–2k thinking. With `maxTokens` at 768–1024 the model hit the cap while still inside its reasoning
block, so `content` never received a single visible token. The stream returned "", and
`finalizeAssistant`'s `ifBlank { "…" }` fallback turned that into a silent ellipsis bubble with no
error — indistinguishable from a hang.
*Fix, three parts:*
- Effort ON now raises the floor to 3072 output tokens (`maxOf(configured, 3072)`).
- Both adapters read the separate reasoning channel — llama.cpp's `delta.reasoning_content` and
  Ollama's `message.thinking` — since recent builds split reasoning out of `content` instead of
  leaving inline `<think>` tags.
- If the reply is blank *and* reasoning was seen (or `<think>` was left unterminated), the adapter
  now raises a real error naming the token budget instead of silently writing "…".

**19. Routes were tied to a hard-coded model name; swapping the loaded GGUF broke them.**
Three separate problems, all from treating `RouteEntity.model` as authoritative:
- **llama.cpp never receives it.** `LlamaCppAdapter.body()` doesn't send a `model` field at all —
  the server serves whatever GGUF is loaded. So the route's label was decorative and went stale
  the moment a different model was loaded, while the message metadata kept reporting the old name.
- **Ollama hard-fails on an unknown model.** A stale tag (e.g. `qwen3:4b-instruct` after a repull)
  is a flat request failure, not a fallback.
- **Health checks called a working server offline.** `/health` was given a 3s budget and any
  non-200 counted as down — but llama.cpp answers **503 while loading a model** and, on some
  builds, while all slots are busy generating.

*Fix — the route's model is now advisory everywhere:*
- `stream()`/`complete()` return `GenerationResult(text, model)`; the model recorded on each
  message is what the **server reported serving**, not what the route was configured with.
- Ollama resolves the model against live `/api/tags`: exact match → prefix match (`qwen3` finds
  `qwen3:8b`) → any Qwen → whatever is loaded. Model-agnostic across Qwen3/Qwen3.5 and any quant.
- llama.cpp health treats 503 as **online** ("busy or loading model"), falls back to `/v1/models`
  for builds without `/health`, reports the served model in the detail line, and both adapters got
  their health timeout raised 3s → 8s.

**20. One-time network repair on next launch (`repairNetworkDefaults`, DataStore-flagged):**
- ROG Ally's built-in route host is set to the current Tailscale IP **100.64.99.17** (port and
  everything else untouched). Seeding never overwrites existing rows, so installs that predate the
  IP change keep the stale host forever.
- All per-chat route/effort overrides are cleared **once**, so every existing chat immediately
  reflects its character's actual settings instead of overrides set before the "• this chat"
  indicator existed. Going forward, overrides are visible and cleared on character save (item 16).

**21. Built-in routes are now fully editable.** The name field was the only locked one — host,
port, backend and model were already editable, which was easy to miss. "Built-in" now only means
"cannot be deleted, keeps its sort position."

**22. Ollama `think` compatibility fallback.** Non-thinking variants (`qwen3:*-instruct`, which is
what the Pi runs) reject the `think` parameter with HTTP 400 — a whole-reply failure. Both
`stream()` and `complete()` now retry once without the parameter. Also `resolveModel()`'s
`/api/tags` lookup is cached 60s per route so each message doesn't add extra round-trips.

**23. Thinking capability is now detected live per backend, and the UI reflects it.**
- `HealthResult.supportsThinking`: llama.cpp health reads `/props` and checks whether the loaded
  model's chat template mentions `enable_thinking` / `<think>`; Ollama health calls `/api/show`
  and checks the `capabilities` array for `"thinking"`.
- `RouteMonitor` now exposes full health details (served model + capability), not just the enum.
- The chat Effort chip **grays out with "✦ Think N/A"** when the effective route's model can't
  think (e.g. Pi's `-instruct`), and works normally when it can (1080 Ti confirmed: jinja template
  with `enable_thinking` is active per the server log).
- Generation clamps effort to the capability, so unsupported backends never receive `/think`
  injection or Ollama's `think` parameter.
- The Routes screen shows the **live served model** ("serving X • thinking ✓/no thinking") instead
  of the stale configured label — so swapping the ROG between Qwen3.5-4B and 9B just shows up.
- Since the chip follows the *effective route*, switching any character or chat to the 1080 Ti
  re-enables Effort automatically, and switching to the Pi grays it out.

**24. Preferred-backend switch now applies immediately.** The character editor only persisted on
the "Save character" button at the very bottom, below the mode and theme editors — so picking a
backend from the dropdown and backing out looked like the switch did nothing. Selecting a backend
for an existing character now writes to the DB on tap (and clears that character's per-chat route
overrides); everything else still uses the Save button.

**25. Delete chat, everywhere and with confirmation.** The Chats list had a delete icon but it
fired instantly with no confirmation, and there was no way to delete from inside a chat at all.
Now: "Delete chat" lives in the chat's ⋮ menu with a confirm dialog (then navigates to the latest
remaining chat, or a fresh one), and the Chats-list delete asks first. Message history is removed
by the ON DELETE CASCADE foreign key; character memories are intentionally kept.

**Networking note (not an app bug):** the ROG timeout was Headscale-related — the ROG moved to
local-only, and on home Wi-Fi the phone resolves `zenith.chirasu.online` and can't complete the
path; on mobile data it works. Known limitation, workaround: mobile data (or a second custom route
pointing at the ROG's LAN IP for home Wi-Fi use).

**26. ChatGPT-parity round: new chat, scroll-to-bottom, share.**
- **New chat from the Chats list**: an extended FAB opens a character picker (avatar + name);
  picking one creates a conversation and navigates straight into it.
- **Scroll-to-bottom button** appears in the chat whenever you're not at the bottom. Auto-follow
  during streaming now only happens while you're already at the bottom — scrolling up to re-read no
  longer gets yanked back down mid-generation.
- **Share chat** in the chat ⋮ menu builds a plain-text transcript (title, character, date,
  You/Character turns; errors and in-flight rows skipped) and hands it to the Android share sheet —
  message apps, files, clipboard, anywhere.

**27. Save confirmations.** Every editor now confirms via snackbar instead of silently doing
nothing visible: "Saved" (character), "Mode saved", "Route saved", "Memory added"/"Memory saved",
and "Backend set to X" on the immediate backend switch. The route editor no longer navigates away
on save — doing so destroyed its own snackbar host before the message could appear.

**28. Color picker.** `ColorPickerDialog` (new, `ui/components/ColorPicker.kt`) gives an HSV
saturation/brightness square plus a hue strip, both tap- and drag-driven. Every color field in the
character and mode editors grew a live swatch as its trailing icon; tapping it opens the picker.
Hex fields still work and stay in sync in both directions.

**29. Phase 1 — on-device speech (STT + TTS + conversation mode).**
- `util/SpeechInput.kt` — SpeechRecognizer wrapper. Prefers `createOnDeviceSpeechRecognizer`
  (API 33+, audio never leaves the phone) and falls back to the system recognizer. Partials stream
  into the input field live; 10s silence window closes the utterance. Timeout/no-match are treated
  as "nothing said" rather than errors.
- `util/SpeechOutput.kt` — TextToSpeech wrapper. User-selectable engine (Google/Samsung/any
  installed), per-character voice, and a `speakable()` pass that strips code fences and markdown so
  the engine doesn't read backticks and asterisks aloud. Utterance counting tracks *which message*
  is speaking so the right bubble highlights.
- **Streaming speech**: replies are spoken sentence-by-sentence as they arrive, tracked by a
  `spokenUpTo` offset per message — no waiting for the full reply.
- **Mic button** next to Send. Tap to talk, partials fill the box, and it does **not** auto-send —
  you review first. Per-message 🔊 button reads any reply on demand.
- **Conversation mode** chip: auto-sends what you said, auto-speaks the reply, then re-opens the
  mic once speech finishes. Guarded by `autoListenedFor` so a completed reply can only trigger one
  listen cycle (no feedback loop).
- **Settings → Voice**: engine picker, "read replies aloud" toggle, on-device STT toggle.
  **Character editor → Voice**: per-character voice with a Preview button.
- `RECORD_AUDIO` permission plus the Android 11+ `<queries>` block for `TTS_SERVICE` and
  `RecognitionService` — without those, `getEngines()` returns empty and the pickers show nothing.

**30. Room schema v1 → v2 with a real migration.** `CharacterEntity.voiceName` added via
`MIGRATION_1_2` (`ALTER TABLE characters ADD COLUMN voiceName TEXT`), not destructive fallback —
existing chats, memories and characters survive the upgrade. Backup export/import carries the
field.

**31. Voice fixes (found on device).**
- **Init race — the root cause of the empty/odd voice list and dead preview.** `refreshCatalog()`
  read the `tts` *field*, but `tts = instance` is assigned only after the `TextToSpeech`
  constructor returns; the init callback normally fires first, so the field was still null and the
  catalog silently stayed empty. Now the instance is captured directly in the callback.
- **Selecting a voice did nothing**: voices flagged `KEY_FEATURE_NOT_INSTALLED` are selectable but
  silently unspeakable — those are filtered out. `applyVoice()` also now *resets* to
  `defaultVoice` when "Engine default" is chosen, instead of leaving the last voice stuck.
- **Unreadable names**: raw ids like `en-us-x-tpf-local` are replaced with
  "English (United States) · Voice 2" plus a "High quality · offline" subtitle, sorted by locale
  then quality. Picking a voice now speaks a sample immediately.
- **`speak()` returns Boolean**; Preview reports "Speech engine not ready" instead of failing
  silently. `SpeechOutput.ready` is exposed so the editor can say the engine is still starting.
- **Conversation mode re-read the last message.** A `speechBaselineId` is captured when the chat
  opens; only messages newer than it are spoken or trigger the auto-listen cycle. Also fixes
  auto-speak reading the last reply every time you open an old chat.

**32. `tools/check_imports.py`** — added after "Unresolved reference 'clip'" reached a real build.
Brace-balance checks can't see unresolved references; this scans ~60 Compose/AndroidX symbols that
require imports, ignoring fully-qualified uses, member calls (`launcher.launch()`), wildcard
imports, same-package declarations, and scope members (`weight`, `matchParentSize`) that need no
import. Run `python3 tools/check_imports.py`; exit 1 means something's missing.

**33. Character prompts rewritten (Mimi, Yui core, Yui Casual). Secretary untouched.**
The originals read as *specifications about* the characters — third-person trait inventories and
very long "do not" sections. That framing is itself what produced assistant-flavoured output: the
model follows a rulebook rather than inhabiting a person, and long negative lists spend attention
priming the exact phrases they forbid.

Rewritten as identity rather than description:
- **Mimi is Hyouka Mio**, a person who goes by Mimi. The `Mimi@CobraLuminara` handle and
  "Overseer of the CHIRASU network" framing are gone — CHIRASU is what she *does*, not what she
  *is*. Her technical depth, kuudere warmth and troubleshooting discipline are preserved.
- **Yui** leads with personhood, keeps the noticing/obsessive streak, and drops the trait-list feel.
- **Yui Casual** is now explicitly clingy and cute: doesn't want the conversation to end, notices
  when he's been gone, gets possessive of his time in a harmless obvious way, folds at compliments
  and pretends she didn't. Kept sharp underneath — "cute is fine, cutesy is not."
- Anti-drift sections cut from ~10 lines to ~3, phrased as *"you'd never say that because it isn't
  true of you"* rather than a prohibition list.

**34. Versioned built-in prompt refresh.** Prompts live in code but seeding never overwrites, so
rewrites could never reach an installed app. `AppGraph.BUILTIN_PROMPTS_VERSION` (now 2) drives
`refreshBuiltInPrompts()` on launch, updating built-in core prompts and mode overlays only — the
user-editable `behaviorModifier` is untouched. Bump the constant for any future prompt change.

**35. Mimi rewritten against the Null Order / CHIRASU lore.** She is now explicitly the ISO
defector: a systems mind inside the ISO's infrastructure who found out what was underneath, chose
not to erase herself the way Lucian did, and sought out Aoi Midori and Lucian Knox. O1-000,
Overseer, first CHIRASU node — "if Void is the ghost and Aoi is the signal, you are the network."
Includes the built architecture (distributed nodes, compartmentalised comms, evidence archives,
identity shielding, operator classes), Void's *never make yourself central* principle, the roster
(Karin, Akari, Astrae, Rena, Mirai, Sayuri, Cipher & Echo) with an instruction never to recite it,
the hybrid-dere switch, the cold-when-angry tendency, and both canon quotes.

*Canon call made deliberately:* the older character card frames her as an "AI Sentinel" and a
"human-prototype digital twin built from Void-sama's earliest logs", with a Hardware/Host line.
That contradicts both the newest reference ("CHIRASU members are real people, defectors,
operators… their significance comes from choice rather than origin") and the requirement that she
never think of herself as an AI. The newer lore wins: the digital-twin origin, Luminara Core and
MIMI-Ω are omitted. Say the word if any of those should come back in human-compatible form.

**36. Prompt override mode (debug).** Settings → "Prompt override (debug)" unlocks the protected
built-in core prompts and mode overlays for direct editing. Each shows a **· default / · MODIFIED**
status line and a **Reset to default** button sourced from `BuiltIns.defaultCorePrompt()` /
`defaultOverlay()`. With the switch off, built-ins are read-only exactly as before, so the normal
path can't be edited by accident. Caveat surfaced in the UI: bumping
`BUILTIN_PROMPTS_VERSION` in a future update overwrites custom edits.

**37. Web search via self-hosted SearXNG.**
Two-layer trigger, by design: the chat's 🔍 chip *arms* search per conversation; `SearchIntent`
then decides whether each individual message actually warrants one. Arming it doesn't mean every
"hey" burns a search and several hundred tokens.
- **`SearchIntent`** fires on explicit asks ("search online", "look up", "google", a pasted URL),
  on recency markers ("latest", "current", "release date", "news") combined with a question, and on
  lookup shapes ("who won", "how much is"). It backs off on `don't search`, on pasted code fences,
  and on anything too short. Deliberately conservative — a miss costs one retry, a false positive
  costs latency, context, and a reply anchored to junk.
- **`SearxngClient`** hits `/search?format=json`. **SearXNG ships with JSON disabled**, so a 403 or
  an HTML body is detected and reported as "add `json` under search.formats in settings.yml"
  rather than a generic HTTP error.
- Results are stored as a `role = "search"` message row. `PromptBuilder` folds only the *most
  recent* one (and only if no newer user turn followed) into the system prompt; the role is
  excluded from conversation history and from summarisation, so it never distorts turn structure.
- `SearchCard` renders that row as "Searched the web · N results", expanding to tappable sources.
  Because it isn't an assistant message, TTS never reads URLs aloud.
- Settings → Web search: URL, Save/Test with a real diagnostic, and a results slider (2–10,
  default 5) with an explicit note that each result costs ~60–100 tokens against a 4096 window.
- The chip disables itself with "🔍 Search —" until a URL is configured.

**38. Room schema v2 → v3.** `ConversationEntity.searchEnabled` via `MIGRATION_2_3`; both
migrations are now registered. Backup export/import carries the field.

**39. Search hardening.**
- **Follow-ups now work.** Results were dropped the instant a newer user message existed, so
  "explain further" reached the model with *no* sources — it would answer from its own previous
  reply or invent. Results now carry for `SEARCH_CARRY_TURNS` (2) user turns after first use.
- **Fresh vs. carried framing.** First use: "answer from these, in your own voice - you're not a
  search engine reading a list back." Carried: "you already gave him the short version; go further
  into what you haven't covered, do not restate your previous answer," plus permission to say the
  results don't cover the follow-up and offer to search again. Carried snippets truncate to 110
  chars since they've been read once — same sources, roughly a third of the context.
- **Failure and empty results now reach the model.** Previously both produced a null block, so she
  answered as though no search happened. Now she's told the search broke (answer from knowledge,
  flag it may be stale) or returned nothing (say so, don't invent sources).
- **HTML stripped from snippets.** SearXNG returns engine markup (`<span class="highlight">`) and
  entities; unstripped they waste context and get read aloud as content.
- **Deduped by URL, capped at 2 results per domain**, so one site can't consume a tight budget.
- **"Searching the web…" placeholder** inserted before the request and updated in place, instead
  of the chat sitting dead for up to the 20s timeout on a slow instance.

**40. Review pass — bugs.**
- **Share leaked search JSON.** The transcript filtered on error/streaming/blank but not role, so
  a `role="search"` row exported as "Mimi:" followed by raw JSON.
- **Cross-chat search matched search-row JSON.** The `LIKE` joined all roles, so "http" or any
  domain matched every conversation that had ever searched. Join now restricted to user/assistant.
- **Backup dropped voice + search config silently.** Now exports TTS engine, auto-speak,
  on-device STT, SearXNG URL, result count, snippet length, prompt override and auto-failover.
- **Bare `"search"` trigger removed** — it fired on "binary search", "search the array".
- **RouteMonitor polled forever, backgrounded included** (the source of the /health log spam).
  Now checks only while foreground, idles at 60s otherwise, and refreshes immediately on return.
- **Health checks were sequential** — 4 routes × 8s could exceed the 20s interval, so dots lagged
  worst when hosts were down. Now concurrent via `async`/`awaitAll`.

**41. Route failover.** If a character's preferred backend is OFFLINE, generation falls back to an
online route — same backend type preferred, so model family and prompt style match. The reply's
metadata line now names the serving route and marks "⇄ failover" in accent colour, so it's never
silent. Settings toggle, default on. Directly addresses the ROG being unreachable on home wifi.

**42. Polish.** Streaming DB writes throttled 70ms → 150ms (halves write amplification and whole-
list recomposition). Orphaned avatar files are deleted on replace and swept at launch against live
references. Messages load in a 150-item window with "Load earlier messages (N total)" — a long
chat no longer loads entirely into memory.

**43. Context indicator.** llama.cpp `/props` now yields `n_ctx`, so the chat shows an estimated
prompt size against the server's *real* window (not an assumed 4096), appearing at 55% and turning
red at 80% with "older turns will start dropping".

**44. New chat actions.** Find-in-chat (filter + match count), "Remember this" (promotes any
message to a pinned character memory), "Regenerate with search" (forces a search using the previous
user message — the assistant row is deleted and re-created so the search row lands *before* it,
which is what PromptBuilder requires), and "Export as Markdown" to a file.

**45. Context budgeting — fixes a guaranteed overflow, and makes the engine device-agnostic.**

*The bug:* the lore rewrite pushed Mimi's core prompt to ~1888 tokens — 46% of a 4096 window
before a single message. Effort ON separately forced `max_tokens ≥ 3072`. Prompt + output must fit
`n_ctx`, so Mimi with Effort ON needed roughly 1888 identity + ~1200 context + 3072 output ≈ 6160
against 4096. Mathematically impossible: truncation, early stop, or an outright server error.
Nothing clamped `max_tokens` against the window even though `/props` was already reporting it.

*The fix — one path for every character and every backend:*
- **`TokenBudget`** owns all token accounting: window default, safety margin, minimum output,
  and the split between output and context. No per-character constants exist anywhere.
- **`PromptBuilder` now returns a complete `PromptPlan`** — model, temperature, top-p, effort,
  `maxTokens`, trimmed history and assembled system prompt. All override resolution
  (conversation → mode → character) moved here from the service, so Mimi, Yui and any custom
  character are assembled by identical code; they differ only by their database rows.
- **Identity is never trimmed.** Core prompt, mode overlay and behaviour tuning always survive —
  a character that forgets who she is has failed at the only thing that matters. Optional context
  is added by priority (search → memories → summary) and dropped when it won't fit; memories
  shrink by count rather than vanishing; search sheds results one at a time.
- **History is trimmed newest-first to the remaining budget**, with a reserved floor so optional
  blocks can't starve the conversation.
- **Output is clamped twice**: capped at 60% of usable space up front, then re-clamped against the
  prompt's actual cost. Effort asks for 1536 and takes what the window can spare rather than
  demanding 3072 blindly.
- **Ollama now receives `num_ctx`** matching the budgeted window — it otherwise defaults small
  regardless of what the model supports, so the two sides silently disagreed.
- The chat indicator now uses the same estimator the builder budgets with, so displayed and
  enforced numbers can't drift.

Measured outcome (Mimi, identity 1888): 4096 + Effort ON → 1228 output / 820 context, flagged as
strained but valid; 8192 + Effort ON → 1536 output / 4608 context. A lean custom character on the
same box gets 1536 / 2000. Nothing overflows, and a new device with any window needs no code
change — it reports `n_ctx` and the budget adapts.

**46. Per-device parity audit.**

*Mismatch found on the GTX 1080 Ti.* Its own startup log reports
`general.name = Qwen3 14B Awq Compatible Instruct` and `srv init: thinking = 0`, while the ROG
reports `thinking = 1`. Both ship the same Qwen3 chat template containing the `enable_thinking`
branch, so template-only detection called the 1080 Ti thinking-capable when it isn't — and since
that server runs under the alias `yui-qwen3`, name-sniffing couldn't catch it either. Effort would
have appeared available on the primary device and burned the reply budget producing nothing.

*Fix:* `RouteEntity.thinkingSupport` (schema v4) — `null` auto-detect, `"on"`, `"off"`. The route
editor shows what was detected plus the reported context size, and a three-way Auto / Force on /
Force off control. `RouteMonitor.effectiveThinking()` applies the override everywhere, and the
chat's Effort chip uses the same resolution so UI and generation can't disagree.

*Asymmetry fixed:* Ollama never reported a context window, so the Pi silently fell back to the
4096 default while llama.cpp routes read the real `n_ctx` from `/props`. Ollama health now reads
the arch-prefixed `model_info` key (`qwen3.context_length`) from `/api/show`, capped at 8192 so a
Pi isn't asked to allocate a 40k window. Both backends now feed the same budgeting path.

Resulting parity — every device resolves the same five things the same way:

| device | backend | context window | thinking | model shown |
|---|---|---|---|---|
| ROG Ally | llama.cpp | `/props` n_ctx | template + override | `/v1/models` id |
| GTX 1080 Ti | llama.cpp | `/props` n_ctx | template + override | `/v1/models` id |
| Raspberry Pi 5 | Ollama | `/api/show` ≤ 8192 | capabilities + override | resolved tag |

Backup export/import carries `thinkingSupport`, so per-device tuning survives a restore.

**47. Model-planned search — the query is written, not copied.**

*Symptom:* "how much water should a man like me at 6'0 225lbs drink?" produced a search about BMI
and obesity classifications instead of an answer. Two causes, both structural:
- The **query was the raw sentence.** `6'0 225lbs` is a BMI query to any search engine — the
  numbers dominate, and the actual question ("water intake") was never searched for.
- The **decision was keyword-based**, which cannot distinguish a stable general-knowledge question
  from one that needs live data.

*Fix — `SearchPlanner`.* Before the reply is generated, one short deterministic completion
(48 tokens, temperature 0, same route that will answer) decides whether the web is needed and
writes the query. It's given the rule that personal details are *context for the answer, not
things to search for*, plus few-shot examples — including the water case, which it must answer NO
to. Explicit commands ("look up X") are marked `forced`: the planner then only rewrites the query
and can never suppress the search.

`SearchIntent` demoted to a cheap pre-filter with three outcomes: `NO` (greeting, code, too short —
planner never runs, no cost), `MAYBE` (anything plausibly factual — planner decides), `DEFINITE`
(explicit command — planner reformulates only). So normal conversation costs nothing extra, and
the planner only runs where it changes the outcome.

*Restructure:* search execution moved from `ChatRepository` into `ChatGenerationService`, because
the planner needs a resolved route and model. `send()` now only inserts a **pending marker row**
— which preserves the user → search → reply ordering `PromptBuilder` depends on — and the service
resolves it. If the planner answers NO, the marker is deleted and no card appears. The card shows
`asked: <original>` when the query was rewritten, so it never hides what was actually sent.
Dead `runSearch`/`legacyMaybeSearch` removed from the repository.

## Build config

- Added explicit `compose.foundation`, `compose.animation`, `compose.ui:ui-graphics` (previously
  only pulled in transitively via material3).
- Added an explicit `debug` build type and `isShrinkResources = false` on release.
- Removed dead imports that were producing warnings.

Toolchain is unchanged and consistent: AGP 8.7.3 / Gradle 8.9 / Kotlin 2.0.21 / JDK 17 /
compileSdk 35. `local.properties` points at `$env:LOCALAPPDATA\Android\Sdk`.

## Housekeeping

A stale Kotlin incremental-compile cache at
`app/build/kotlin/compileDebugKotlin/cacheable` was locked by a live Windows process and blocked
two builds ("Unable to delete directory… a process has files open"). It was renamed to
`cacheable_stale` so Gradle could create a fresh one. **Delete `cacheable_stale` after closing
Android Studio** — it serves no purpose. Not a code problem.

## Still untested

The build compiles and packages, but the app has not been *run*. Behaviour on device — first-launch
seeding, streaming, the keyboard/edge-to-edge layout, notifications — is unverified. Ollama and
llama.cpp hosts also have to be reachable over the Tailnet from the phone for chat to work.

**To run:** the S25 Ultra (SM-S938U) is already recognised — just press Run.

## Follow-ups closed (this pass)

**Memory injection now ranks instead of just remembering.** `PromptBuilder` used to inject the
twenty most recent enabled memories every turn, which on a 4096-token box spent most of the
optional budget on whatever happened to be written down last. New `network/MemoryRanker.kt` scores
the candidate pool against the current turn — TF-IDF-flavoured token overlap with rarity weighting
across the memory set, length-normalised so a rambling memory can't win on volume, with light
stemming so "guitars" matches "guitar". Pinned memories are always kept (a pin is the user saying
"keep this in front of you"). Unpinned memories only ride along if they actually match, plus a
floor of three recent ones so the character isn't amnesiac during small talk. On an empty query the
result is identical to the old pinned-then-newest ordering, so nothing regresses.

Concretely: a ten-memory library that previously injected all ten now injects five for a guitar
question and four for "hey", and the ones it does inject are the relevant ones. The DB fetch widened
from 20 to `MEMORY_CANDIDATES = 200` — ranking gets more to choose from, the prompt gets less.

Deliberately lexical: there is no embedding model on the phone side, and scoring has to run in
microseconds against a list the user curated by hand. Crude, but it beats recency, which was the
bar.

**Dead `searchEnabled` column removed.** Web search arming became a global preference
(`AppPreferences.searchArmed`) and the per-chat `ConversationEntity.searchEnabled` has had no
reader since — `ChatViewModel.setSearchEnabled` was unreachable from any screen. Removed from the
entity, DAO, view model and backup format; schema is now **v5** with `MIGRATION_4_5`. Old backups
carrying a `searchEnabled` key still import — the field is simply ignored.

The migration is a table rebuild (SQLite has no `DROP COLUMN` before 3.35 and minSdk is 29). Note
the trap: `DROP TABLE conversations` runs an implicit DELETE, and if foreign keys are enabled the
`ON DELETE CASCADE` from `messages` takes the entire chat history with it. Room runs migrations
with foreign keys off so it doesn't fire in practice, and neither `PRAGMA foreign_keys = OFF` nor
`defer_foreign_keys` can save you from inside Room's transaction (verified: the first is a no-op
mid-transaction, the second defers enforcement without suppressing the cascade). The migration
therefore copies `messages` aside first and restores with `INSERT OR IGNORE`, which is a no-op in
the normal case. The exact SQL as written was executed against SQLite with foreign keys both on and
off, with and without messages present: rows preserved, resulting schema identical to what Room
derives from the entity, constraints still enforced afterwards.

**Litter deleted.** `_locktest/` and `_cleanup_BuiltIns.kt.bak` are gone from the project root.

**Unit tests exist now.** `app/src/test/` with `junit:junit:4.13.2`; `MemoryRankerTest` covers
ranking, pinning, the small-talk floor, IDF behaviour, length normalisation, stemming and limits.
`MemoryRanker` is deliberately free of Android dependencies so `gradlew test` runs without an
emulator. These have not been run here — there is no Android SDK in this environment — so first
`gradlew test` is on you.

## Still outstanding

- **The 1080 Ti server flags.** `-c 8192` with `--cache-type-k q8_0 --cache-type-v q8_0` remains
  the single highest-leverage change available, and it is a llama.cpp server flag, not an app one.
- **Windows build lock.** Still recurs; closing Android Studio and deleting `app\build` clears it.
