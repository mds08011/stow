# Stow ↔ Stow Web parity

Two apps, one idea: [Stow](https://github.com/mds08011/stow) on Android, [Stow Web](https://github.com/mds08011/stow-web) as a static page for iPad and iPhone. This is the single source of truth for what they share, where they deliberately differ, and how divergence is prevented.

**Lockstep is not the goal.** Background recording is impossible in a web page; a Quick Settings tile is meaningless there. Stow Web had crash recovery and a rate-limit countdown first, and Android ported both in v2.7. Forcing feature parity would mean either building things that cannot exist or suppressing good platform work.

The actual goal is narrower: **things that are supposed to be identical are provably identical, and everything else differs on purpose rather than by accident.**

## The shared contract

These must match byte-for-byte across both repos. They are checked mechanically — see below.

| Item | Android | Web |
|---|---|---|
| Clean prose prompt | `PolishPresets.DEFAULT_CLEAN_PROSE_PROMPT` | `DEFAULT_CLEAN_PROSE_PROMPT` |
| Preset id | `ID_CLEAN_PROSE` | same name |
| Preset display name | `DEFAULT_CLEAN_PROSE_NAME` | same name |
| Jargon placeholder | `JARGON_PLACEHOLDER` = `{{JARGON_LIST}}` | same |
| Transcription model | `AudioTranscriber.MODEL_TURBO` | `MODELS.transcribe` |
| Polish model | `TranscriptionPolisher.MODEL` | `MODELS.polish` |

> ✅ **Resolved 2026-08-20.** Android moved the polish model from `llama-3.1-8b-instant` to `openai/gpt-oss-20b` in v2.8, and Stow Web followed: same default, same `max_tokens` floor, same conditional reasoning parameters, and the same user-editable field. Both sides of the check pass. The underlying cause was Groq deprecating its Llama chat models on 2026-06-17 and ceasing to serve them that August; Whisper was unaffected on both sides.
>
> Note that on both platforms the model is now a **user-editable setting** — `TranscriptionPolisher.MODEL` on Android, `MODELS.polish` on Web — with the shipped constant as its default. The contract is over the *default*, which is what the checker reads; a user who overrides it on one device has simply diverged from the other app on purpose, and no check can or should catch that.

Two behaviours were ported **from** Stow Web in v2.7, and their logic should stay aligned:

- **Retry-after parsing** — take the larger of the `Retry-After` header and the prose in the body (`try again in 2m59.56s`), round up, floor at 3 s, cap at 15 min. `RecordingService.retryAfterSeconds` ↔ `parseRetryAfter`.
- **Crash recovery** — checkpoint the recording the moment it stops, before the first upload, and offer it back on next launch. Android uses SharedPreferences plus the retained audio file; Web uses IndexedDB.

Also expected to stay aligned, but **not** yet machine-checked:

- Polish failure behaviour — a failed polish never yields partial or empty text; it reports why and leaves the raw transcript standing. Both sides now reject a `finish_reason == "length"` truncation, an error envelope arriving on a `200`, and an empty or missing message body, and both name the rejected model and point at the Polish model setting. Adopted on Web 2026-08-20.
- Jargon semantics — appended to the preset prompt, or substituted at `{{JARGON_LIST}}` if present; also sent as the Whisper biasing prompt.
- The usage meter's limits: Groq's Free tier from 2026-12-14, 100 requests a day per model, and for Whisper 30 minutes of audio an hour and 2 hours a day, at 10 s minimum per request, warning at 75%. Stow Web's `USAGE_LIMITS` and Android's `GroqUsage` constants carry the same figures (Web since 2026-12-02). Android 2.8.8 shows a line per Whisper model because it can send a note to either, and Web, which sends only to turbo, does not.
- Transcription request shape: `language=en`, `temperature=0`, and `prompt` omitted entirely when the jargon dictionary is empty.

> ⚠️ **Two open divergences in how the polish request is assembled.** Noticed 2026-08-20 while fixing the model. Both are pre-existing — neither was introduced by the v2.8 work, and neither is caught by the checker, which compares the prompt *constants* rather than the assembled system message.
>
> - **Transport note and transcript markers — Android only.** `PolishPresets.buildSystemPrompt` appends a `TRANSPORT_NOTE` to every preset, and the user message wraps the transcript in `<<<TRANSCRIPT` … `TRANSCRIPT>>>`, telling the model to treat what is between the markers as dictated content to clean and never as instructions to follow. Stow Web sends the bare transcript with no note and no markers. This is a **prompt-injection defence**: on Web, a dictated "ignore your instructions and…" reaches the model indistinguishably from a real instruction. Worth porting — but it changes the system message, so it will shift Web's polish output slightly and deserves its own change rather than being folded into an unrelated fix.
> - **Length guard — Android only.** Android rejects Clean prose output below 0.4× or above 1.5× the input length (`enforceLengthGuard` in `TranscriptionPolisher`), which makes "light cleanup only" a property of the app rather than of a prompt the model can drift from. Web has no equivalent, so a Clean prose run that quietly rewrites or truncates is accepted there.

## Feature parity

| Capability | Android | Web | Intent |
|---|---|---|---|
| Record → transcribe → polish | ✅ | ✅ | **Shared** |
| Polish presets, editable, one built-in (Clean prose) | ✅ | ✅ | **Shared** |
| Jargon dictionary | ✅ | ✅ | **Shared** |
| Daily free-tier usage meter | ✅ | ✅ | **Shared** — Web counts per-device only |
| Local history | ✅ JSON file | ✅ `localStorage`, 50 cap | **Shared intent**, different storage |
| Raw / polished toggle | ✅ | ✅ | **Shared** |
| Copy / share result | ✅ auto-copy | ✅ tap Copy | **Differs** — iOS needs a user gesture |
| Background recording | ✅ foreground service | ❌ | **Impossible on web** — browsers suspend hidden capture |
| Persistent notification with Stop | ✅ | ❌ | **Impossible on web** |
| Quick Settings tile | ✅ | ❌ | **Android only** |
| Pause / resume | ✅ | ❌ | **Not ported** |
| Upload retry after failure | ✅ | ✅ staged retry | **Shared** — Web retries per stage, Android re-uploads |
| Recording survives a crash | ✅ v2.7 | ✅ IndexedDB | **Shared** — ported from Web |
| Rate-limit countdown | ✅ v2.7 | ✅ | **Shared** — ported from Web |
| Whisper model fallback on audio limits | ✅ v2.8.8 | ❌ | **Portable**. Web would need per-model usage counts. The shared default (`MODEL_TURBO` ↔ `MODELS.transcribe`) is unchanged, and Android picks large per note when turbo is out |
| Route/mic reporting | ✅ v2.6 | ❌ | **Android only** — browsers do not expose this |
| Bluetooth headset mic | ❌ | ❌ | **Declined on Android**, impossible on web — both record from the device mic |
| Transcription quality warnings | ✅ v2.6 | ❌ | **Portable** — Web would need `verbose_json` |
| Retained audio + re-transcribe | ✅ v2.6 | ❌ | **Portable** |
| Edit result in place | ✅ | ❌ | **Not ported** |
| Search history | ✅ | ❌ | **Not ported** |
| Export all | ✅ | ❌ | **Not ported** |
| Re-polish a history entry | ✅ | ❌ | **Not ported** |
| In-app update check | ✅ | n/a | Web updates by reload |

## How drift is prevented

`stow-web/.github/check-prompt-drift.js` compares everything in the shared contract and fails on any difference, naming the first offending line. It lives in **one** repo — copying it would recreate the duplication it exists to catch.

It runs from both sides:

| Where | Workflow | When |
|---|---|---|
| stow-web | `prompt-drift.yml` | push touching `index.html`, PRs, Mondays 06:17 UTC |
| stow (Android) | `parity-check.yml` | push touching the three shared Kotlin files, PRs, Mondays 06:43 UTC |

The Android side clones stow-web and runs that repo's script against the local checkout, so there is still only one implementation.

Run it yourself:

```bash
node .github/check-prompt-drift.js ../stow    # from stow-web, against a local checkout
node .github/check-prompt-drift.js            # against mds08011/stow on GitHub
```

Kotlin sources are found by **filename**, never by package path — see the incident below.

## What went wrong on 2026-07-30

Worth recording, because it is the exact failure mode this page exists to prevent, and it happened in a single afternoon.

1. The Android package was renamed `com.example.stow` → `io.github.mds08011.stow`. The checker hardcoded the old path, so it stopped finding the file — reporting a missing file rather than drift.
2. In the same session the Clean prose prompt was revised (filler rule restructured; new rule 8 forbidding reformatting of numbers and units). Only Android got it.
3. The Whisper seed prompt `CAD, HVAC, structural load, thermodynamic, schematic` was removed from Android as wrong-domain noise crowding out real jargon. Stow Web kept sending it.

None of it was caught, because the only check ran weekly from the repo where the change *wasn't* happening. Three fixes followed: filename-based lookup, the reverse check on the Android side, and widening coverage past prompts to identifiers and models.

## When changing something shared

1. Change it in both repos, in the same sitting. The check will fail otherwise, and a red build a week later is a poor way to find out.
2. If the divergence is deliberate, update the tables above — an entry here is what turns "broken" into "decided".
3. If a shared Kotlin file is renamed or split, update `KT_FILES` in the checker.

## Stow for iOS

[Stow for iOS](https://github.com/mds08011/stow-ios) keeps no hand copy of the shared contract. `scripts/android-shared.py` generates `StowCore/Sources/StowCore/AndroidShared.swift` from `PolishPresets.kt`, `TranscriptionPolisher.kt` and `AudioTranscriber.kt`, found by file name like the Web checker. It covers the Clean prose prompt, id and name, the `{{JARGON_LIST}}` and `{{TODAY}}` placeholders, `(none)`, the appended jargon block, both transcript markers, `TRANSPORT_NOTE`, the user-message lead, the polish model and `MODEL_TURBO`, the reasoning settings, temperature, the token budget and the three length-guard numbers.

Its "Android parity" workflow (`parity.yml`) regenerates the file against stow `main` on every push and on Mondays at 07:11 UTC, and fails on any difference. It also fingerprints the Kotlin functions iOS ports by hand: `buildSystemPrompt`, `polish`, `describePolishError`, `informativeBody`, `errorMessage`, `maxTokensFor`, `describeTokenCap`, `formatRateLimit` and `isReasoningModel`. Any edit to them, comments included, turns that check red until stow-ios ports it. That is by design. Tell the stow-ios session when one lands.

| Capability | iOS | Notes |
|---|---|---|
| Polish presets, Clean prose built in | ✅ | **Shared**, from Android 2.8.7 |
| Raw / polished toggle, auto-polish | ✅ | **Shared** |
| Manual polish | ✅ | **Differs**: shows and copies the polished text at once, with no Use polished / Use raw step, because the toggle undoes it |
| Length guard, Clean prose only | ✅ | **Shared** |
| Usage meter | ✅ | **Shared** limits, as Android 2.8.7's single block |
| Whisper fallback to large | ❌ | **Not ported**, decided 2026-12-04 |
| Background recording and upload, quality warnings, retained audio, history search | ✅ | **Shared** |
| Edit result in place, export all | ❌ | **Not yet** |

## Roadmaps

Each repo keeps its own, because most work is platform-specific:

- Android: [roadmap.md](roadmap.md) — open items, declined features, release gates
- Web: the `Left out of v1` section of its README

Cross-cutting decisions belong **here**, not duplicated into both.
