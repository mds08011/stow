# Roadmap

What Stow is for, what is planned, and — most usefully — what has been deliberately turned down.

## Principles

These are the constraints the app is built around. A change that conflicts with one of them should be rejected in review even if it is individually appealing.

1. **Low friction above all.** The path from speech to clean text on the clipboard is the product. Every added tap needs to earn itself.
2. **Free tier only.** Groq's free tier is a hard constraint, not a starting point. No paid APIs, no subscriptions, no usage that assumes a credit card.
3. **Light-touch polish.** Polish removes fillers and fixes spelling, grammar and punctuation, with minimal rephrasing. It never expands, summarises, formalises, or invents. Custom presets that restructure still never add content that was not spoken.
4. **Field-first.** Gloves, sunlight, marginal LTE, a phone in a pocket mid-upload. Reliability under those conditions beats features.
5. **Simple enough to maintain.** One activity, plain `SharedPreferences`, hand-built JSON, no architecture frameworks. The app is maintained by a non-professional developer working with AI tools; the code has to stay legible to that workflow.

## Next steps — read this first if picking the project back up

### 1. A.4 (Bluetooth routing) — resolved, not building it

**Settled on 2026-07-30.** The gating test was run on v2.7 and came back clean:

> Recorded a normal note with the phone at arm's reach. The indicator read **`Mic: Phone mic · 16 kHz`** and the transcription was good.

That confirms the investigation's central finding on hardware — the app was recording from the phone the whole time while the old indicator claimed Bluetooth — and it resolves the cause. **The July failure was microphone distance, not routing.** Nothing about the audio path needs changing.

A.4 is therefore **declined unless a concrete hands-free need appears**, e.g. "I want to dictate while driving without touching the phone." Reasons, in order of weight:

1. **SCO audio is likely worse, not better.** A headset mic runs over HFP — a telephony path, 8 kHz narrowband or 16 kHz wideband depending on what the phone and buds negotiate, and heavily processed with noise suppression and AGC tuned for call intelligibility rather than transcription fidelity. The phone mic already measures 16 kHz and transcribes well. This is a plausible downgrade.
2. **It reintroduces the exact bug just escaped.** A.4's most likely failure is SCO not connecting and the recorder silently falling back to the internal mic — July's bug, with more moving parts.
3. **It changes the capture path.** Everything since v2.5 has been additive or diagnostic. This is the one part of the app whose failure cannot be seen without listening.
4. **`MODE_IN_COMMUNICATION` has device-wide side effects** — ducking other audio, altering volume behaviour, and leaving the phone in call-audio mode if any code path misses the release.
5. **Another runtime permission** (`BLUETOOTH_CONNECT` on Android 12+) and its denial path.

**If it is ever revisited:** [audio-implementation-prompts.md](audio-implementation-prompts.md) § A.4 is written and ready. It defaults to the phone mic behind an explicit setting, so it is opt-in and reversible. One useful property — the experiment is self-measuring: A.1 already reports route and sample rate per note, and A.3 can re-transcribe the same audio, so the same content can be A/B'd both ways and judged on evidence.

### 2. Device testing owed from v2.5, v2.6, v2.7 and v2.8

None of this is verifiable in CI. A general "record, transcribe, read the result" pass was done on v2.7 on 2026-07-30 and looked good, which covers the happy path; the items below need specific circumstances that ordinary use will not produce.

| What | Why it matters | State |
|---|---|---|
| Record → transcribe → result, phone at arm's reach | The happy path, and the mic indicator | ✅ 2026-07-30, v2.7 |
| Background the app during upload → notification → reopen | The A-1 data-loss fix; the highest-consequence unverified change | ⬜ |
| Exactly one history entry per recording | A duplicate would be quiet and easy to miss | ⬜ |
| Pause 30 s mid-recording → stored duration excludes it | Feeds the daily free-tier counter | ⬜ |
| Airplane-mode → **Retry last upload** | Recovers a note instead of losing it | ⬜ |
| Kill Stow mid-upload → relaunch offers the recording back | v2.7 crash recovery | ⬜ |
| A real 429 → Retry counts down and stays disabled | v2.7 rate-limit handling | ⬜ |
| Polish a real note on `openai/gpt-oss-20b` | v2.8's whole point. Confirm the output still reads like Clean prose and does not arrive truncated — a reasoning model spends part of the token budget thinking | ⬜ |
| Put a junk id in **Settings → Polish model** | The failure dialog should name the junk id and the raw transcript should survive | ⬜ |
| Quick Settings tile start/stop | Never exercised on a device. Android 14 restricts starting a microphone service from the background, and whether a tile tap is exempt is unconfirmed | ⬜ |
| A note of 30 minutes or more uploads and transcribes | v2.8.4's timeout fix. The reason for the release. From v2.9.0 it goes in pieces: one note in History, no words lost or doubled where the pieces meet, no `[No speech heard ...]` line where there was speech, and the recording still plays from History | ⬜ |
| Record 25 minutes with Groq's hourly audio nearly used up | v2.9.0: the run stops with "N of M pieces of this recording are transcribed and kept", and Retry after the wait finishes the note without sending the finished pieces again | ⬜ |
| Long-press Retry with a recording waiting, then Share the audio | v2.9.0: the recording opens in the app chosen, and is still behind Retry afterwards | ⬜ |
| Record, lock the screen, stop from the notification, unlock | v2.8.4: the result screen opens with the text copied and the button reads Start Recording | ⬜ |
| Start from the tile, then open Stow | v2.8.4: the screen shows Stop Recording and a timer at the right elapsed time | ⬜ |
| Rotate the phone mid-recording | v2.8.4: the timer and Stop Recording survive | ⬜ |
| Airplane mode, record two notes, reconnect, **Retry 2 uploads** | v2.8.4: both reach History, the second opens on screen | ⬜ |
| Upgrade from 2.8.3 with a failed upload waiting | v2.8.4: Retry still offers it | ⬜ |
| **Share audio** on a note recorded with 2.8.4 | Recordings moved folders, and sharing goes through a new FileProvider path | ⬜ |
| A note when Turbo's hour is past 25 minutes goes to Large | v2.8.8: the result label and History say **Whisper large**, the usage block shows both models | ⬜ |
| A real 429 on Turbo sends the note to Large without a prompt | v2.8.8. Only a real refusal shows it. Check the History row says large and the usage block reads `Turbo … out until` | ⬜ |
| Jargon terms come through on a Large note | v2.8.8: same prompt on both models | ⬜ |
| Airplane mode, record a note, keep Stow on its result screen, turn airplane mode off | v2.8.9: the note goes out within seconds, a toast says it's in History, and the screen and clipboard are unchanged | ⬜ |
| Same, with Stow closed, then open it | v2.8.9: opening sends it | ⬜ |
| Launch watch recording from Tile and Complication | v2.9.0: foreground mic service starts cleanly with Wear Ongoing Activity and haptics | ⬜ |
| Double-pinch on watch main screen | v2.9.0: `btnRecord` default focus starts and stops recording | ⬜ |
| Watch BT handoff -> phone notification **Copy** action from another app | v2.9.0: raw transcript lands in History as `Watch mic`, copies by entry ID without pulling focus from the active app, and status snippet returns to watch | ⬜ |
| Save/edit API key and Jargon in Phone Stow -> watch receives config | v2.9.0: `WearConfigSync` pushes key and Jargon to watch automatically | ⬜ |
| Disconnect phone / BT off -> dictate on watch over LTE -> reconnect | v2.9.0: watch transcribes directly via Groq, opens full transcript on tap, and syncs back to Phone Stow History (`Watch mic (LTE/Wi-Fi)`) with original timestamp | ⬜ |
| **History → Export or import → Save a backup file**, then **Import a backup file** on the same phone | v2.9.0: the file lands where it was saved, and the import says every note is already here | ⬜ |
| Save a backup in a debug install, import it in the release install | v2.9.0: the notes and custom presets arrive, the Jargon Dictionary arrives only if the release install has none, and no API key does | ⬜ |
| Tap the watch Tile and stop at once without speaking, phone out of range | v2.9.0: the next note goes through. Groq refuses an instant stop as too short (400 `audio_too_short`, seen 2026-12-17), so the watch parks it for the phone, and back in range the phone puts a **No speech recorded** line in History. A longer silent clip should come back as an empty transcript and show **No speech heard**, which is untested | ⬜ |
| The History notice: put one broken entry in a debug install's `stow_history.json`, open Stow | v2.9.0: a dialog names the kept file, the other notes are all there, and the dialog does not come back | ⬜ |
| Same blank note with the phone in range | v2.9.0: the phone shows **No speech heard. Nothing was saved.** and no Retry button | ⬜ |
| An empty recording under Retry (a tap and an instant stop): tap Retry | v2.9.0: the count on Retry drops by one, the notes behind it are sent, and History has a **No speech recorded** line with the right time, and the Watch tag for a watch note. The screen says **No speech recorded** when the empty one was the last of the run | ⬜ |
| A recording Groq refuses with an "API error 400" and good ones waiting behind it: tap Retry. Hard to stage, so check it when one turns up | v2.9.0: the notes behind it land in History, the count on Retry ends at 1, and a toast says Groq refused 1 recording. Long-press Retry still offers its audio | ⬜ |
| Tap the usage block after a few notes, some from the watch on LTE | v2.9.0: each model shows Groq's count and `Stow sent N in 24 h`, with the watch's share | ⬜ |
| Right after the first three-APK release: `gh api repos/mds08011/stow/releases/latest --jq '.assets[0].name'` | v2.9.0: prints `stow-app-v2.9.0.apk`. A phone on 2.8.9 installs whatever is first, so this is what keeps the watch app off it | ⬜ |
| Launcher icon against other home-screen icons | Geometry is correct; visual weight is a judgement call | ⬜ |

### 3. Tune the quality thresholds against real recordings

`LOGPROB_LIMIT`, `NO_SPEECH_LIMIT` and `COMPRESSION_RATIO_LIMIT` in `TranscriptionHistory` are Whisper's own defaults, **not** validated against this user's audio. Wait for a real note to be misflagged — or a bad one to slip through unflagged — rather than tuning speculatively. They are named constants for exactly this reason.

### A note on audience

Stow has one user: its author. That is not a placeholder for growth, and it should be used to sort this list. Work that makes dictation better in the field earns its place; work that exists to present the project to strangers generally does not. It is why screenshots are deprioritised below, why encrypted key storage was declined in favour of correcting the README, and why the thresholds above should be tuned against evidence instead of ahead of it.

**Standing direction, 2026-12-02.** Stow is now the author's everyday dictation tool, used more than Moshi's built-in transcription, for its speed and auto-copy. Keep tailoring it to his own use, not to wide distribution. Keep changes light. A session working here should notice small improvements and tweaks as it goes, and offer them as a short numbered list, suggestion first, for his OK. Nothing is committed without that OK.

## Planned / open

Roughly in value order. See [assessment-2026-07.md](assessment-2026-07.md) for the reasoning behind each.

| Item | Notes |
|---|---|
| Screenshots in the README | **Deprioritised 2026-07-30** — documentation for prospective users, and there are none. Shot list ready in `screenshots/` if that changes |
| Encrypted API key storage | Judged not worth the dependency; README wording corrected instead |

### 4. Changing anything shared with Stow Web

[Stow Web](https://github.com/mds08011/stow-web) duplicates the built-in polish prompts, the preset ids and names, the jargon placeholder, and both model ids. Change any of those here and the web app silently stops matching — same preset name, different output.

CI catches it from both sides now, but the cheap move is to change both repos in the same sitting. See [parity.md](parity.md) for the full contract and for the July 2026 incident that prompted it.

> **Done in v2.8:** the polish model moved to `openai/gpt-oss-20b` in both repos in the same sitting, which is the cheap move described above — the check went red on the Android push and green once Web followed the same day.
>
> Two **pre-existing** divergences surfaced while doing it, both Android-only and neither machine-checked: the transport note and transcript markers that defend against prompt injection, and the Clean prose length guard. Recorded in [parity.md](parity.md); the transport note is the one worth porting.

## Deliberately declined

Each of these has been considered and turned down. Reopening one means arguing against a principle above, not just proposing a feature.

| Not doing | Why |
|---|---|
| **On-device transcription** (Whisper tiny, Vosk) | Contradicts the whole premise — the app exists so the phone does not run a model. Adds 40–100 MB to the APK and drains battery. |
| **Summarisation, expansion, action-item extraction** | Violates light-touch polish. A "summarise" button would be the first feature to break principle 3. |
| **Speaker diarisation** | Needs a larger model and a paid tier; solves a problem single-speaker field notes do not have. |
| **Cloud sync / accounts / multi-device history** | Requires a backend and an account system. **Export or import** already covers cross-device access for free: text through the share sheet, or a backup file that another install imports. |
| **Paid Groq tier or alternate paid providers** | Breaks principle 2 outright. |
| **Play Store distribution** | Sideloading from GitHub Releases is the intended path. Play policy would force changes to the battery-optimisation prompt and the in-app updater. |
| **Bluetooth headset mic routing (A.4)** | Declined 2026-07-30 after the phone mic tested well at 16 kHz. HFP audio is telephony-processed and likely transcribes worse, and the most probable bug is a silent fallback to the internal mic — July's failure again. Reopen only if hands-free capture becomes a real need; see §1 above. |

## Release gates

Before cutting a release:

1. Build check green (`assembleDebug`, `assembleRelease`, unit tests).
2. Signing secrets configured — see [release-signing.md](release-signing.md).
3. Version bumped together in `app/build.gradle.kts`, `wear/build.gradle.kts`, `watchface/build.gradle.kts`, and the README.
4. `CHANGELOG.md` updated.
5. Device-tested: background during upload, pause/resume duration, upload retry.
