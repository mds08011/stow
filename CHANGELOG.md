# Changelog

All notable changes to Stow. Format loosely follows [Keep a Changelog](https://keepachangelog.com/).

Versions before 2.5 are reconstructed from git history and are less detailed.

## [2.9.0] — 2026-12-12

Adds the Wear OS companion app (`stow-wear-v2.9.0.apk`), the optional declarative WFF v2 **Stow Field** watch face (`stow-watchface-v2.9.0.apk`), background clipboard auto-copy for watch dictations, a redesigned History browser, History backup and import, and optional HTTPS Webhook Drop / Wrist Reply Bridge support alongside the phone app. Remaining device checks on phone and watch are listed in [docs/roadmap.md](docs/roadmap.md).

### Added
- **Wear OS companion app (`:wear` and `:wear-common`).** Shares `applicationId` (`io.github.mds08011.stow`) and the release signing keystore with the phone app so Wear OS Data Layer pairs automatically. Includes a circular recording screen, foreground recording service with Wear Ongoing Activity, a Wear OS Tile, and a discreet 3-bar watch-face Complication that start recording in one tap.
- **Bluetooth handoff to Phone Stow with background auto-copy.** When the paired phone is nearby, the watch records 16 kHz mono AAC (32 kbps) locally, keeps an offline retry queue with ACK-gated deletion, and streams audio over Wearable `ChannelClient` to Phone Stow. Phone Stow transcribes raw-only (skipping auto-polish for watch audio), saves the note to History as `Watch mic` (deduplicated by `sourceNoteId`), copies it to the phone clipboard on the main thread strictly before sending `STATUS_DONE`, keeps a one-tap **Copy** notification fallback, and retries transient watch status deliveries on reconnect.
- **Standalone LTE/Wi-Fi watch transcription.** When no nearby Bluetooth phone node is present, the watch transcribes directly through Groq (`whisper-large-v3-turbo` with `whisper-large-v3` 429 fallback and transient retry) using the API key and Jargon Dictionary synced automatically from Phone Stow over Wearable `DataClient`. Completed standalone transcripts are queued on the watch and synced back to Phone Stow History (`Watch mic (LTE/Wi-Fi)`) with crash-safe commit ordering (History flush + durable drop-queue commit + seen-ID commit before `STATUS_SYNCED`).
- **Optional `Stow Field` WFF v2 watch face (`:watchface`).** Pure declarative Watch Face Format APK (`hasCode="false"`) featuring a centered `hh:mm` hero clock (24h/12h), top battery arc + percentage, date paired with Sunrise/Sunset, left Weather slot with High/Low temperature range bar, quiet 3-bar center Stow button, muted unread notification counter, daily steps count + bottom progress arc, left UV bezel rim bar, and an optional right bezel rim bar.
- **Redesigned Phone Stow History browser.** Words-first 3-line previews grouped under `Today` / `Yesterday` / date headers, one-tap per-row **Copy**, **All / Watch** filter chips, **Select** mode for chronological multi-note copy, off-main single-snapshot search/grouping with generation cancellation, and rotation state preservation.
- **Optional Webhook Drop, Vikunja task capture, and Wrist Reply Bridge.** Off by default under **Settings -> Webhook & Wrist Bridge…**. Forwards watch notes to a user-configured HTTPS webhook with durable synchronous retry queuing, single-owner Vikunja task creation with `[stow_note_id:<id>]` reconciliation, and an opt-in SSE Wrist Reply Bridge (`75 s` heartbeat read timeout, `Last-Event-ID` replay cursor, and durable offline retry queue for `RemoteInput` replies within expiry). See [docs/wrist-bridge-protocol.md](docs/wrist-bridge-protocol.md).
- **Watch haptics, double-pinch focus, and full transcript view.** Tactile haptics confirm recording start, stop, and completion; the record button takes default focus for Wear OS double-pinch activation; tapping a finished snippet opens a scrollable full-transcript dialog.
- **One-tap Copy action on the phone notification.** Phone Stow's "Transcription ready" notification includes a **Copy** button backed by a translucent `QuickCopyActivity`, copying the specific note by entry ID without pulling you out of the app you are already using.
- **Three-APK release pipeline and side-by-side debug builds.** `.github/workflows/release.yml` checks version parity across `:app`, `:wear`, and `:watchface`, signs and verifies all three APKs against the pinned signing certificate SHA-256, and publishes `stow-app-v*.apk`, `stow-wear-v*.apk`, and `stow-watchface-v*.apk` pinned to `target_commitish: ${{ github.sha }}`. Phone Stow's in-app updater filters out watch APKs (`selectPhoneApkUrl`). Debug builds append `.debug` (`Stow Debug`) so test installs never touch a signed release install or its History.

- **History backup and import.** **History → Export or import** saves every note, the Jargon Dictionary and custom presets to one JSON file, and reads such a file back. Import adds only the notes that are not already there, matched by note and by watch note, and changes nothing that is. The file holds no API key and no token. This is how History moves from one install to another, such as from a debug build to a release build.
- **The usage detail shows Groq's count and Stow's count side by side.** Groq's request figure covers every app on the key. Under it, `Stow sent N in 24 h` is what this phone sent, with how many were refused or failed, how many got no answer, and how many the watch sent on its own.

### Changed
- **A request is counted when it is sent, not when it is answered.** An upload that timed out after Groq had the audio, or an answer lost on the way back, was never counted. Both now show as "no answer".
- **The watch reports the Groq requests it makes on its own.** They ride along with the note when it syncs, and the note's audio counts toward that model's hourly and daily audio.

### Fixed
- **A history file that fails to read is never written over.** Until now a file that failed to read or parse once loaded as an empty History, and the next note replaced the file. Now one entry that will not parse is left out and the rest are kept. A file that will not parse at all is kept as `stow_history.unreadable-<date>.json`, and History falls back to the copy from before the last write, `stow_history.json.bak`, which every write now leaves behind. Stow says so in a dialog the next time it is opened. If the file can be neither read nor set aside, nothing is written until it can.
- **A recording with no speech in it is not sent again.** When Groq answers with an empty transcript, the recording is finished: nothing is saved and nothing goes to Retry. On the watch, a blank recording of 10 seconds or less is deleted. A longer one is kept and gets one more try on the phone over Bluetooth, in case it was speech too quiet to transcribe. On the watch a blank recording used to stay queued, hold up every note behind it, and go to Groq again each time the queue was flushed. On the phone it went to Retry as "Error parsing response" and cost a request on every tap. An answer that cannot be read at all still keeps the audio for a retry.
- **An empty recording leaves Retry.** A tap and an instant stop makes a recording with no audio in it. Groq refuses it as too short with a 400, and the same file gets the same answer every time, so it used to sit under Retry for good and show "API error 400" on every tap. Now it leaves the queue, the notes behind it are sent, and History gets one line for it, **No speech recorded**, with the watch tag and time if it came from the watch. A file of no bytes is caught before it is sent. Groq's word alone is not enough: this applies only to a file of 16 KB or less, about four seconds, and anything larger stays under Retry. On its own connection the watch parks such a recording for the phone, which marks it.
- **One refused recording no longer holds up the rest.** When Groq refuses a recording for what it is, such as a damaged file, the recording keeps its audio and its place under Retry and the run goes on to the ones behind it. Until now the run stopped there, the refused recording was sent first again on the next tap, and nothing behind it was ever sent. When the run ends, a toast or the status line says how many were refused. A rejected key, a retired model, a rate limit, a server error or no signal still stops the run, because the recordings behind would get the same answer. This is for a recording sent in one request. One sent in pieces goes last in a run already, so it holds nothing up. A refused recording is still sent once on each later run, which costs one request.
- **The watch stops sending Groq a recording it turned down for good.** A recording that is too large, or that Groq rejects as a bad request, is parked. It still goes to the phone over Bluetooth. A rejected API key, a missing model or a timeout on Groq's side is no longer treated as a problem with the recording.
- **The updater cannot put the watch app on the phone.** Stow 2.8.9 and earlier install the first APK listed in a release, and the watch app shares the phone app's ID and key. The phone APK is first by name, and the release workflow now creates the release with the phone APK alone and adds the watch APKs after. From this version the phone also checks a downloaded APK and refuses one built for a watch.
- **A debug build no longer offers release updates.** It would have installed the release as a second app.
- **A long recording goes to Groq in pieces.** A recording over 20 minutes or 20 MB is cut into pieces of 10 minutes or less, at a pause where one is close by, and the transcripts are joined into one note. Until now it went whole, and one Groq would not take stayed in Retry until it was discarded. A run that stops at a rate limit keeps the pieces it has done, and Retry carries on from the next one. The recording stays in the queue until the whole note is saved. A shorter recording Groq refuses whole as too large is tried again in pieces of half its length or less.
- **A stretch with no speech is marked in the note**, as `[No speech heard from 10:00 to 20:05]`, so a note sent in pieces never reads as whole when part of it came back empty. If no piece has speech in it, or a recording cannot be cut, it is sent whole as before when it is under 24 MB, and otherwise stays in Retry.
- **Share a waiting recording.** Long-press Retry to share the audio of a recording that has not been transcribed, or to discard the waiting uploads. It works while Retry is counting down too. Until now a waiting recording could not leave the phone.
- **A size refusal shows Groq's own sentence**, so it says which limit was hit.

### Not in this release
- **A long recording on the Free tier can take more than one sitting.** The two models allow 30 minutes of audio an hour each, so a recording over an hour, or a shorter one when part of the hour is already used, stops part way and waits for Retry.
- **Pieces are sent from the phone only.** The watch still hands a long recording to the phone. **Re-transcribe** from History still sends the recording whole.
- **The cutting has not been run on a phone yet.** Unit tests cover the plan, the pause finder, the progress file and the joining. See the device checks in `docs/roadmap.md`.
- **Watch dictations stay raw.** Auto-polish is skipped for watch-originated audio; polish from Phone Stow History if needed.
- **A backup holds no recordings.** It carries text. A note imported from another install cannot be re-transcribed.
- **A request the watch spent on a blank recording** reaches the phone's count with the watch's next synced note, under "refused or failed".

## [2.8.9] — 2026-12-04

Notes recorded with no signal used to wait for a tap on **Retry**. Now they go out when signal comes back, as long as Stow is on screen. The build passes and the unit tests pass. The device checks are listed in [docs/roadmap.md](docs/roadmap.md).

### Added
- **Waiting notes are sent when signal comes back.** While Stow is on screen it watches for a network that Android has confirmed reaches the internet. When one appears, Stow sends the Retry queue by itself, once. Opening Stow with signal counts too. It never starts while you are recording, uploading or polishing, or before Groq's wait has run out. It waits at least a minute between tries, so a connection that keeps dropping doesn't resend every few seconds. After three failed tries in a row it stops until you tap Retry, since each try on a weak signal can upload a long note twice.
- **It doesn't take over the screen.** The notes go to History, and a toast says how many. The result on screen and the clipboard stay as they were. If a recording stops while those notes are sending, that run becomes an ordinary one, and the new note opens as usual.
- **Only failures that can clear up on their own are retried this way:** no signal, a dropped connection, a rate limit or a server error. A rejected key still waits for you. A recording too large to send is never sent this way, and it no longer holds up the others.

### Not in this release
- **With Stow closed, nothing is sent.** Android 12 and later won't let an app start its upload service from the background. The queue goes out the next time Stow is opened or a recording finishes.
- **A queue left by 2.8.8 or earlier** has no record of why it failed, so it waits for a tap once. Its next failure is recorded.

### Fixed
- **A polish reply with no text no longer reads as the word "null".** Android's JSON reader turns a JSON null into the four letters "null", so a reasoning model that spent its whole budget thinking was reported as "cut off" instead of as thinking, and on a short note or a custom preset the polished text could come back as "null". Both the reply and Groq's error message are now read as empty when null. Found while porting polish to Stow for iOS.
- **Android 7 gets a launcher icon.** The only icon was the adaptive one, which needs Android 8, so Android 7.0 and 7.1 found none. A plain stack of the same two vectors now covers them. Android 8 and later are unchanged. Done without PNGs and without raising `minSdk`, which 2.8.2 kept at 24 on purpose.

## [2.8.8] — 2026-12-04

Groq's Free limits start on 12/14, at 30 minutes of audio an hour and 2 hours a day per Whisper model. On 12/3 Stow sent 82 minutes to turbo and almost nothing to large. This release spends large's allowance when turbo's runs out. The build passes and the unit tests pass, and the device checks are listed in [docs/roadmap.md](docs/roadmap.md).

### Added
- **A note goes to Whisper large when turbo is out, with no prompt.** Before each upload Stow adds the note's audio, at Groq's 10-second minimum, to turbo's rolling hour and day. If either would go past its limit and large has room, the note goes to `whisper-large-v3`. The rule works the same the other way round. It applies from install, not from 12/14, so the switch gets tried on the phone before the limits start.
- **A rate-limit error tries the other model once.** If Groq answers 429, the same recording goes straight to the other Whisper model. Only if that fails too does the audio go to the Retry queue. Stow also remembers how long Groq said to wait and keeps notes off that model until then, which catches audio Stow's count can't see, such as other apps on the same key. The Retry countdown runs until the first of the two models frees up.
- **Each note says which model transcribed it.** The result label reads `Result — raw · Whisper large (editable)`. The History row says `turbo` or `large`, and the note detail and exports name the model. Notes from before 2.8.8 show none. **Re-transcribe → Replace** records the model you picked.

### Changed
- **The usage block has a line per Whisper model**, in the same order every time: `Turbo hour 84% · day 21% · drops 6:02 PM`, `Large hour 0% · day 3%`, then `Requests: Polish 8% · Turbo 8%` and `Updated 5:41 PM`. Both model lines show once either model has been used, because together they say where the next note goes. A model Groq refused reads `out until` a time, and the block turns red. 2.8.6 sorted the lines highest first. With two models the fixed order reads faster.
- The Jargon Dictionary is sent as the prompt to both models, through the same request builder, and a test checks that the fallback request carries it unchanged. Polish doesn't depend on the transcription model.

### Not in this release
- **Re-transcribe never switches models.** It is an A/B comparison, and the model you pick is the one used.
- **A note over 30 minutes** is past the hourly limit on either model. It goes to turbo, and Groq decides.
- **Stow Web and Stow for iOS** still send every note to turbo. The shared model id is unchanged, so the parity check is unaffected.

## [2.8.7] — 2026-12-02

### Removed
- **The Task capture preset is retired.** It went unused. Clean prose is now the only built-in. The stored copy is cleared on first launch, and if Task capture was selected, Clean prose takes its place. Custom presets are untouched, and `{{TODAY}}` still works in them. Stow Web drops it at the same time, and the shared-prompt check no longer compares it. The prompt is in `docs/polishing-prompt.md` at tag `v2.8.6`.

## [2.8.6] — 2026-12-02

### Changed
- **The usage block is three short lines.** 2.8.5's block wrapped to six lines on the phone, repeated every figure as a count and a percentage, and named the source and the time on each model. It now reads, highest first: `Audio this hour 84% · today 21% · drops 6:02 PM`, `Polish 8% · Transcribe 8%`, `Updated 5:41 PM`. Percentages only. A line at 75% or more says when its figure next falls, and the block turns amber at 75% and red at 100%. Tap it for the counts and where each comes from.

### Added
- **A failed upload while Stow is in the background now notifies.** "Upload failed", with the reason. The audio is kept, and tapping opens Stow at the Retry button. Until now the failure waited silently for the next time you opened the app.
- **Stow checks for an update once a day when it comes to the front**, and offers it only when there is one. The check used to run only from About, which is why 2.8.5 was never offered. It never interrupts a recording.

## [2.8.5] — 2026-12-01

### Changed
- **The usage line now measures against Groq's new Free limits**, which start on 2026-12-14: 100 requests a day per model, and for Whisper 30 minutes of audio an hour and 2 hours a day. The old line counted Stow's minutes against an 8-hour day. It now shows one line per model for the last 24 hours: requests out of 100, and for Whisper the audio this hour and today, each with a percentage. Audio is counted the way Groq bills it, 10 seconds minimum per request.
- **Where each figure comes from is on the line.** Groq reports no audio usage, so the audio figures are Stow's own and miss the other apps on the same key. For requests, Groq's headers count the whole account. Until 12/14 they still report the old limit, so they are shown as Groq's own "left" count next to Stow's. From 12/14 the header is used for the percentage whenever it is higher. If Whisper responses turn out to carry no request headers, the line says so. Every response's rate-limit headers are also logged under `GroqUsage`.

## [2.8.4] — 2026-11-23

Reliability for long notes and for bad signal. The fixes come from a code review on 2026-11-23 and an independent check of the change itself. None of them has run on a phone yet: the build passes and the unit tests pass, and the device checks are listed in [docs/roadmap.md](docs/roadmap.md).

### Fixed
- **Long notes no longer time out on upload.** The recording path sent audio with a default network client, which gives up after 10 seconds of waiting. Groq sends nothing back until it has decoded the whole file, and that takes longer than 10 seconds once a note runs past twenty minutes or so. The automatic retry then uploaded the whole file again and hit the same limit. A weak connection could trip it on a note of any length, by stalling for 10 seconds mid-upload. The recording path now uses the client **Re-transcribe** already had: 5 minutes for Groq's answer, 2 minutes for a stalled write.
- **Stopping from the notification no longer leaves the app stuck.** The main screen stops listening whenever the phone is locked or another app is in front. If you stopped a recording from the lock-screen notification, the note was transcribed and saved to History, but the screen came back showing **Stop Recording** with the timer still running, the text was never shown or copied, and the button did nothing. The screen now reads what the service is doing each time it comes back. That also fixes three relatives: rotating the phone mid-recording lost the timer and the Stop button, a recording started from the Quick Settings tile showed as not recording in the app, and an upload that failed in the background said nothing until you noticed the Retry button.
- **The Quick Settings tile cannot get stuck on "Recording".** It read a saved flag that outlived a crash. It now asks the service.
- **A second failed upload no longer strands the first.** Stow remembered one failed recording. Dictate two notes in a dead zone and the first one's audio sat on the phone with nothing in the app pointing at it, until it was pruned. Failed uploads now wait in a queue. The button reads **Retry 3 uploads** and sends them oldest first, each note is saved to History as it lands, and the last one opens on the result screen. If one fails, the run stops and the rest stay queued. A retry waiting from 2.8.3 carries over.
- **Recordings waiting for upload are safe from storage cleanup.** They were written to the app's cache folder, which Android may empty when the phone runs low on space. They are now written to the app's private files, and kept out of Android's automatic backup. **Clear saved audio** in Settings no longer deletes a recording that has not been transcribed.

- **Starting a new recording while the last one uploads no longer risks either of them.** The upload finishing used to stop the service under the new recording. That window was 10 seconds and the timeout fix above would have stretched it to minutes, so it is closed in the same release: there is one upload at a time, a recording that stops while another is uploading joins the queue behind it, and the service stops only when it is neither recording nor uploading.
- **Reopening Stow during an upload no longer offers that same recording as "unfinished".** Accepting the offer uploaded it twice. Declining deleted it mid-upload.
- **A dropped connection while reading Groq's answer is now a failed upload**, with the audio kept. It used to leave the "Uploading" notification up for good.

### Added
- **Press and hold Retry to discard what is waiting.** It asks first. It is the only way to drop a recording that can never be sent, since **Clear saved audio** now leaves the queue alone.

### Not in this release
- **A recording is still lost if Stow dies while recording.** The audio file only becomes playable when recording stops. Fixing it changes how audio is captured, which cannot be judged without listening to the result on a phone, so it waits for a session with the phone in hand.
- **Recordings over about 1 hour 45 minutes** still exceed Groq's 25 MB limit and cannot be split in the app. They no longer block the queue behind them.
- **Retries still wait for a tap.** Nothing sends the queue on its own when signal returns.

### Notes
- **[Stow Web](https://github.com/mds08011/stow-web) received the v2.8.1 polish fix in the same sitting.** It had the `max_tokens` floor and not the 2048-token reasoning allowance, and it tested for empty output before the token cap, so a web polish could still fail on a note over about a minute and report it as "no content". The v2.8.1 note below says Stow Web sends no `max_tokens`. That was not true of the code then deployed.
- **A third app has been started: Stow for iOS**, a scaffold in its own repository. It was built with the upload queue and safe storage from the start.

## [2.8.3] — 2026-10-05

Dark mode is readable again. Light mode is unchanged.

### Fixed
- **The transcript box follows the theme.** It was drawn with Android's old light-grey text-field image, which ignores dark mode, while the text in it turns white at night — white on near-white, 1.1:1. The box now has a dark fill and grey border at night and a white fill by day, and its border turns purple while you are editing.
- **Purple text is legible on dark backgrounds.** Text buttons — **Show raw**, the preset selector, **Pause** — and every dialog's buttons drew the brand purple `#6200EE` as text, which is 2.5:1 on the dark screen and 1.3:1 on a dialog's grey. At night they now use a lighter purple, `#CF9FFF`, which clears 4.5:1 on both. Filled buttons such as **Start Recording** keep the full-strength purple, because white on it is already 7.6:1.

## [2.8.2] — 2026-09-22

Dictated deadlines become real dates, and a crash that shipped with them is closed before anyone could hit it.

### Added
- **Spoken deadlines resolve to real dates.** A model has no clock, so "order check valves by Friday" could only ever be echoed back as prose. Presets gain a second placeholder, **`{{TODAY}}`**, substituted with the device's own date in ISO form — the device's, because a capture dictated at 11pm belongs to the day the speaker is living in. **Task capture** now spends it: a resolved deadline is appended as `📅 YYYY-MM-DD`, which is the form the Obsidian Tasks plugin reads a due date from, so a dictated task arrives with a real due date instead of a phrase buried in its title. A weekday name means the next such day, never one already past; a timeframe that will not resolve to a single day stays in the text as spoken; nothing is guessed when no deadline was spoken. Presets that do not ask for the date never see one.

### Fixed
- **Polish no longer crashes on Android 7.** Resolving `{{TODAY}}` uses `java.time.LocalDate`, which is API 26, while Stow's `minSdk` is 24 — and the date is read on *every* polish with *every* preset, not just Task capture. On Android 7.0 and 7.1 that would have been an immediate crash. Core library desugaring now back-ports `java.time` to API 24, so device support is unchanged. Nothing in CI would have caught this: the app compiles against API 34, unit tests run on a desktop JVM where `java.time` simply exists, and neither lint nor an instrumented test runs on a build.

### Notes
- **[Stow Web](https://github.com/mds08011/stow-web) shipped the same change in the same sitting**, which is what the parity contract asks for. The prompt text is generated from `PolishPresets.kt` rather than retyped, so the two copies are identical by construction, and `{{TODAY}}` is now a machine-compared identifier in the drift check alongside `{{JARGON_LIST}}`. Stow Web formats the date in the browser's timezone and deliberately not with `toISOString()`, which is UTC and would land an evening task a day late.

## [2.8.1] — 2026-09-21

A bugfix for v2.8. Polish was failing in the field with *"Polish returned empty text"*, most often on notes longer than about a minute.

### Fixed
- **Polish has room to think.** `max_tokens` is one allowance covering everything the model emits, and `openai/gpt-oss-20b` writes its reasoning first, out of that same allowance, before any cleaned text. v2.8 raised the floor from 256 to 1024 to cover this, but the floor only binds below about 1,500 characters — a minute of speech. Past that the estimate decided the budget, and the estimate had no thinking in it. Requests to a `gpt-oss` model now add a flat **2048-token allowance** on top of the output estimate. The thinking cannot simply be turned off: `reasoning_effort` is already `low`, and gpt-oss does not accept `none`.
- **A polish that ran out of budget says so.** When the allowance is spent during the thinking, Groq returns `finish_reason: length` with no content at all — and v2.8 tested content for emptiness first, so that case reported *"Polish returned empty text"* and the truncation check behind it was unreachable in exactly the situation it was added for. The token cap is now checked first, and names which happened: nothing written at all, or output cut off mid-sentence.

### Added
- **Rate-limit headers are recorded.** Every polish response logs Groq's `x-ratelimit-limit-tokens`, `x-ratelimit-remaining-tokens` and `retry-after` beside the `max_tokens` the request asked for, under the `TranscriptionPolisher` tag. On a 429 that line is shown to you, since *"try again shortly"* is otherwise the whole answer. Read together they settle what the documentation does not: whether the per-minute budget is charged for `max_tokens` as requested, or only for tokens actually generated.

### Notes
- **[Stow Web](https://github.com/mds08011/stow-web) sends no `max_tokens` on its polish call at all**, so it can hit neither fault and needs no matching change. The comment there claims this matches Android, which has never been true — a third divergence beyond the two recorded in [docs/parity.md](docs/parity.md), and left for that repo.

## [2.8] — 2026-08-20

Groq retired the Llama chat models Stow used for polish. This release moves to a current model and makes sure the next retirement is a settings change rather than a release.

### Fixed
- **Polish works again.** Groq deprecated its Llama chat models on 2026-06-17 and stopped serving them in August 2026, so every polish request had started failing with `The model llama-3.1-8b-instant has been decommissioned`. The default polish model is now **`openai/gpt-oss-20b`** — Groq's own recommended replacement for the model Stow was using. Transcription was never affected: Whisper is not part of the chat deprecations and is unchanged.

### Added
- **The polish model is a setting.** **Settings → Polish model** is a plain text field prefilled with the default; empty restores it. When Groq next retires a model, paste a current id from `console.groq.com/docs/models` and carry on. Deliberately a free-form string and not a dropdown — a list of models is a list that goes stale exactly when you need it.

### Changed
- **A failed polish now explains itself and never degrades quietly.** Previously a decommissioned model produced a three-second toast containing a status code and a JSON blob. Now failures raise a dialog — *"Polish failed — showing the raw transcription"* — that names the model actually sent, quotes Groq's own message, and offers a **Settings…** button. Rejected keys, rate limits and server errors get the same treatment, matching what transcription errors have done since v2.7.
- **Truncated polish output is treated as a failure, not a result.** A generation that stops on the token cap comes back as ordinary-looking text that ends mid-sentence, and nothing downstream would have caught it. Stow now rejects it and keeps the raw transcript, along with an error envelope arriving on a `200`, or a missing message body.
- **The `max_tokens` floor rose from 256 to 1024.** `openai/gpt-oss-20b` is a reasoning model: it spends tokens thinking before writing, out of the same budget. On a short note the old floor could be spent entirely on reasoning, arriving as an empty or truncated polish. Requests to `openai/gpt-oss` models also now set `reasoning_effort: low` and `include_reasoning: false` — the reasoning is not wanted, and on a field connection not worth downloading. Both are omitted for any other model, since they would be rejected.
- Settings scrolls, so the buttons stay reachable on a short screen.

### Notes
- Both built-in polish prompts were re-read against the new model and **neither needed changing** — nothing in them was ever Llama-specific. See the review in [docs/polishing-prompt.md](docs/polishing-prompt.md). Because presets are stored per-install, your saved copies are untouched either way.
- **[Stow Web](https://github.com/mds08011/stow-web) has been updated to match** — same default, same `max_tokens` floor, same conditional reasoning parameters, same editable field, and the same rejection of truncated or empty polish output. The cross-app parity check passes on both sides. See [docs/parity.md](docs/parity.md).

## [2.7] — 2026-07-30

Two behaviours ported from [Stow Web](https://github.com/mds08011/stow-web), which hit both problems first.

### Added
- **Rate-limit countdown.** A 429 now disables **Retry last upload** and counts down until a retry could actually succeed, rather than letting you burn another slot immediately. Groq reports the wait both as a `Retry-After` header and as prose in the error body (`try again in 2m59.56s`) and neither is reliable alone, so Stow takes whichever is larger.
- **Unfinished recordings are offered back.** The recording is checkpointed the moment it stops, *before* the first upload attempt. If Stow is killed mid-upload — the one window where audio existed on disk with nothing pointing at it — the next launch offers it with **Transcribe it** / **Discard**.

### Changed
- API errors now explain themselves (rejected key, file too large, rate limit, server error) instead of showing a status code and a JSON blob.

## [2.6] — 2026-07-30

Diagnostics for the July transcription-quality investigation. Installs straight over v2.5 — no uninstall, history preserved.

### Fixed
- **The microphone indicator no longer lies.** It previously enumerated *connected* input devices, so it displayed "Bluetooth Mic" whenever a headset was merely paired — while the phone's built-in microphone did the recording. It now reports the device the recorder is actually routed to, read back via `getRoutedDevice()` after start, and says "unknown" rather than guessing. This mislabel caused two days of unusable dictation before the audio path was suspected; see [docs/audio-investigation-2026-07.md](docs/audio-investigation-2026-07.md).

### Added
- Every note records which microphone and sample rate produced it, shown in history detail and included in exports — so a bad transcription can be attributed rather than guessed at.
- **Unreliable transcriptions are flagged.** Requests now use `verbose_json`, and the per-segment decoding statistics are checked against Whisper's own decode-failure thresholds. A note that looped, heard mostly silence, or decoded with low confidence is marked on the result screen and with ⚠ in history. Nothing is blocked or retried automatically — it just stops bad output from reading as fine.
- The raw API response for the last 20 transcriptions is kept under `Documents/responses/`, so a bad one can be inspected or compared against another model.
- **Recordings are kept instead of deleted on success** — the last 5, for a week. History detail gains **Share audio** and **Re-transcribe…**, the latter re-running the stored audio through `whisper-large-v3` (non-turbo) and showing it side by side before you decide whether to replace. A bad transcription is now reproducible rather than gone. Settings shows the space used and can clear it.

### Known limitation
- Stow records from the phone microphone only. A connected Bluetooth headset is **not** used for input; that work is tracked as A.4 in [docs/audio-implementation-prompts.md](docs/audio-implementation-prompts.md).

## [2.5] — 2026-07-30

The largest release so far: user-editable polish presets, a set of correctness fixes around losing data, and a working release pipeline.

> **Upgrading from 2.4 or earlier requires one uninstall.** Two things force it: releases before 2.5 were each signed with a throwaway key, and the application ID changed from the placeholder `com.example.stow` to `io.github.mds08011.stow`. Android treats the new ID as a different app, so 2.5 installs alongside the old one rather than over it.
>
> **Open History → Export all and save the export before upgrading**, then uninstall the old Stow, install 2.5, and re-enter your Groq API key and jargon terms. From 2.5 onward updates install normally and history persists.

### Added
- **Polish presets** — named, editable prompts replacing the single hardcoded one. Two ship built in: **Clean prose** (the previous light-cleanup behaviour, unchanged) and **Task capture** (splits a dictated capture into Markdown checkboxes grouped by job). Add, rename, edit and delete your own; built-ins can be reset but not deleted.
- **Show raw / Show polished toggle** on the result screen, keeping edits to each version separately.
- **Quick Settings tile** — start or stop a recording from the notification shade without opening the app.
- **Pause and resume**, from the notification or the main screen. Paused time is excluded from the note's duration and daily usage.
- **Retry last upload** — a failed upload keeps its audio and offers a one-tap retry. Network failures also retry once automatically.
- **Transcription ready notification** when a transcription finishes while the app is backgrounded.
- One-time **battery optimisation prompt** on first launch.
- Unit tests for history serialisation, legacy migration, search, and prompt assembly.
- A compile-only **Build check** workflow, separate from releases.
- `docs/ui-flow.md`, `docs/roadmap.md`, `docs/release-signing.md`, and this changelog.

### Changed
- **Application ID is now `io.github.mds08011.stow`**, replacing the `com.example.stow` placeholder that Android Studio generates. `com.example` is reserved for samples and is not a namespace anyone owns. Bundled into this release deliberately, since it forces the same uninstall the signing change already required.
- **Auto-polish no longer shows a confirmation dialog** — it goes straight to the editable result with the text copied. Manual **Polish** keeps the comparison dialog, now two buttons instead of three.
- **Release APKs are signed with a stable key**, so updates install in place. Previously every release used a freshly generated debug key.
- Audio is captured at **16 kHz mono, 32 kbps** — what Whisper uses anyway — cutting an hour of dictation to roughly 14 MB.
- Transcription requests send **only your jargon dictionary**. A hardcoded `CAD, HVAC, structural load, thermodynamic, schematic` seed was competing with your own terms for Whisper's limited prompt budget. Also sends `language=en` and `temperature=0`.
- The polish request sends the preset as the system message and the transcript, delimited, as the user message.
- **Clean prose** gained a rule against converting, rounding or reformatting numbers, units and identifiers, and its filler rule now distinguishes always-remove from remove-only-when-filler.
- Result label names the variant on screen: *Result — raw (editable)* / *Result — polished (editable)*.
- History reads come from an in-memory cache and writes happen off the UI thread; search is debounced.
- Status messages moved out of the transcript field into their own line.
- Dedicated mic icon for the notification and tile, replacing framework icons.

### Fixed
- **A transcription was lost entirely if the app was backgrounded during upload.** History is now written by the service the moment the transcription arrives.
- **The launcher icon's microphone was off-centre and undersized** — about 13 dp up and left of centre at roughly half the intended size, from a pivot that assumed the glyph's ink centre was (12, 12) when it is (12, 11.5). Also adds a monochrome layer for themed icons.
- Update checks compared versions as decimals, so 2.10 read as lower than 2.4 and three-part tags threw.
- Denying the microphone permission no longer wipes the result already on screen.
- The result screen survives rotation.
- A failed upload's audio is no longer overwritten by the next recording.
- Repo no longer tracks 581 generated build files.

## [2.4]
- Auto-copy the selected text and restore **Start** on the result screen.
- Remove Share and New from the result action row.

## [2.3]
- Editable result screen with an improved, searchable history browser.
- Structured local history storage (JSON) with search and export, migrating the legacy plain-text log.
- Broadcast recording duration so history can store it.

## [2.2]
- Optional post-transcription polish via Groq chat completions, with a conservative light-cleanup prompt.
- Auto-polish setting.
- `docs/polishing-prompt.md` established as the source of truth for polish behaviour.

## [2.1]
- Fix transcription field scroll-position retention.

## [2.0]
- In-app update checker using the GitHub releases API, with download and install.
- FileProvider configuration for installing downloaded APKs.

## [1.9]
- Scrollable transcription field.
- Adaptive launcher icon gravity fix (superseded in 2.5).
- Migrate the log file to `getExternalFilesDir` to fix a scoped-storage crash.

## [1.8 and earlier]
- Jargon Dictionary in its own dialog with a dedicated button.
- Transcript history viewer.
- Background recording via a foreground service, live chronometer, daily usage tracker, and Groq Whisper transcription.
