# Stow

A lightweight, highly accurate Android dictation app built for speed, privacy, and battery efficiency.

Unlike heavy offline apps that drain battery and overheat your phone by running massive AI models locally, **Stow** acts as a lightning-fast API wrapper. It records your audio and offloads the heavy lifting to the [Groq API](https://groq.com/), utilizing the `whisper-large-v3-turbo` model for near-instant, desktop-grade transcriptions directly on your mobile device, and `whisper-large-v3` when turbo is at its limit.

**Current version: 2.9.0**

## Features
* **Massive AI Models, Zero Hardware Tax:** Uses Whisper Large-v3-Turbo without competing with Android's system processes for memory.
* **Background Recording (Foreground Service):** Safely minimize the app, turn off your screen, or use other apps like Google Maps while Stow continues to record completely uninterrupted in the background. Stop recording directly from the persistent notification.
* **Nothing Is Lost If You Walk Away:** The transcription is saved to history the moment it arrives, even if Stow is not on screen. Lock your phone or switch apps while the upload finishes and you get a **Transcription ready** notification with a one-tap **Copy** action that copies the note without pulling you out of your current app; tapping the notification itself (or reopening Stow) opens the result screen with the text copied.
* **Wear OS Companion (Bluetooth + Standalone LTE/Wi-Fi):** Launch recording from a circular watch screen, Wear OS Tile, or watch-face Complication (with haptics and double-pinch focus on the record button). When your phone is nearby, audio streams over Bluetooth to Phone Stow for raw transcription (`Watch mic`) with ACK-gated offline queuing and background clipboard auto-copy before the watch completion haptic. When your phone is out of range, the watch transcribes directly via Groq over LTE/Wi-Fi using the API key and Jargon Dictionary synced from Phone Stow, shows the full transcript on your wrist, and syncs the note back to Phone Stow History (`Watch mic (LTE/Wi-Fi)`) on reconnect. Optional **Webhook & Wrist Bridge** settings (off by default) forward watch notes to a private HTTPS webhook / Vikunja project and mirror `RemoteInput` voice-reply prompts to the watch; see [docs/wrist-bridge-protocol.md](docs/wrist-bridge-protocol.md).
* **Optional Stow Field Watch Face (WFF v2):** Declarative Watch Face Format APK (`stow-watchface-v2.9.0.apk`, zero runtime code) built for outdoor legibility on Wear OS 5+: centered `hh:mm` hero clock (24h/12h), top battery arc + percentage, date paired with Sunrise/Sunset, left Weather slot with High/Low temperature bar, discreet 3-bar center Stow trigger, muted unread notifications slot, daily steps count + bottom progress arc, left UV bezel rim bar, and an optional right bezel rim bar.
* **No Artificial Limits:** Record as long as you need without hardcoded 30-second cutoffs. Audio is captured at 16 kHz mono (what Whisper uses anyway), so an hour of dictation is roughly 14 MB — well inside Groq's upload limit and quick to send on patchy site data.
* **Pause & Resume:** Interrupted mid-note? Pause from the notification or the main screen and pick up where you left off. Paused time is excluded from the note's duration and your daily usage.
* **Automatic Model Fallback:** Groq's Free tier limits each Whisper model to 30 minutes of audio an hour and 2 hours a day, from 2026-12-14. A note normally goes to `whisper-large-v3-turbo`. If Stow's own count says that note would take turbo past either limit, it goes to `whisper-large-v3` instead, with no prompt, and the other way round when large is the one that's out. If Groq refuses the model with a rate-limit error anyway, Stow sends the same recording to the other model once before keeping it for **Retry**, and avoids the refused model until Groq's wait runs out. Both models get the same Jargon Dictionary prompt. The result screen, History and exports say which model transcribed each note. **Re-transcribe** never switches: the model you pick there is the one used.
* **Upload Retry:** A dropped connection retries once automatically. If it still fails, the audio is kept and a **Retry last upload** button appears on the main screen — a lost note becomes one tap instead of a re-dictation. Every failed recording waits its turn: dictate three notes in a dead zone and the button reads **Retry 3 uploads**, sending them oldest first. When Groq rate-limits both Whisper models the button counts down until the first of them frees up, rather than letting you burn another slot. **With Stow on screen, waiting notes go out by themselves when signal comes back**, or when you open Stow with signal. They land in History with a toast, and the result on screen and the clipboard are left alone. With Stow closed they wait for the next open or the next recording. A rejected key or a file too large still waits for a tap.
* **Survives Being Killed:** Every recording is checkpointed the moment it stops, before the upload starts. If Stow is closed or killed mid-upload, the next launch offers the recording back rather than stranding it.
* **UI Timer & Usage Tracker:** Keep track of your current recording duration with a live on-screen Chronometer. The main screen shows Groq Free usage with a line for each Whisper model and one for requests, for example `Turbo hour 84% · day 21% · drops 6:02 PM`, `Large hour 0% · day 3%`, `Requests: Polish 8% · Turbo 8%`. A model Groq refused reads `out until` a time. Tap the block for the counts and where each figure comes from. Audio figures are Stow's own count, so they miss other apps on the same key.
* **Tap-to-Toggle Interface:** Simple UI. Tap to start recording, tap to stop. No annoying "push-to-hold" mechanics.
* **Honest Microphone Indicator:** The main screen reports the microphone the recorder is **actually** using, read back from the recorder after it starts — e.g. *Mic: Phone mic · 16 kHz*. Every note stores its microphone and sample rate, visible in history detail and included in exports.

  > **Stow currently records from the phone's microphone.** It does not yet route audio to a Bluetooth headset mic, even when one is connected — a connected headset is used for playback only. Earlier versions displayed "Bluetooth Mic" whenever a headset was merely paired, which was misleading; see [docs/audio-investigation-2026-07.md](docs/audio-investigation-2026-07.md). For best results, keep the phone within arm's reach and out of a pocket while dictating.

* **Quick Settings Tile:** Add Stow to your quick settings and start or stop a recording straight from the notification shade — no app launch, works with gloves on. Add it via the pencil/edit button in your quick settings panel.
* **Editable Result Screen:** After you choose raw or polished (or when transcription finishes without polish), Stow **immediately copies** the selected text to the clipboard and opens an editable multi-line result field so you can fix typos if needed. The field is labelled **Result — raw (editable)** or **Result — polished (editable)** so you always know which version you are looking at. The bottom action is **Copy** only (refresh the clipboard after edits). A **Start** button at the top (same style and position as the main recording screen) begins a brand-new recording and clears the current editable text.
* **Optional Post-Transcription Polish:** One-tap **Polish** button or optional auto-polish in Settings; choose **Use Raw** or **Use Polished** to copy that text and open the editable result screen. Uses a free-tier-friendly Groq chat model (`openai/gpt-oss-20b` by default) and applies Jargon Dictionary terms for project names and technical vocabulary. See [docs/polishing-prompt.md](docs/polishing-prompt.md) for the prompt design and message structure.
* **Polish Model You Can Change:** Groq retires chat models on its own schedule — it retired the one Stow used in August 2026. **Settings → Polish model** is a plain text field prefilled with the current default, so the next retirement is a paste from `console.groq.com/docs/models` rather than an app update. Leave it empty to go back to the default. Transcription is unaffected and has no such field. If a polish call fails for any reason, Stow says why in a dialog and keeps the raw transcript — it never shows partial or empty polish output as a result.
* **Polish Presets:** Polish behavior is driven by named, editable presets. One ships built in:
  * **Clean prose** — the original light cleanup: removes fillers, fixes spelling/grammar/punctuation, applies only very light rephrasing. Does not rewrite, expand, or change the speaker’s voice.

  A second built-in, **Task capture**, was retired in 2.8.7 because it went unused. Its prompt is in [docs/polishing-prompt.md](docs/polishing-prompt.md) at tag `v2.8.6` if it is ever wanted back as a custom preset.

  Pick the preset from the compact selector next to **Polish**; the choice is remembered and is what auto-polish uses. With auto-polish on there is **no confirmation step** — you land straight on the editable result with the polished text already copied, and a **Show raw / Show polished** toggle in the result header if you want the other version. Add your own presets, edit any prompt, rename, and delete custom ones under **Settings → Polish presets…**. The built-in can be reset to its shipped text but never deleted.
* **Battery Friendly:** Your phone simply records audio and waits; all processing happens in the cloud.
* **Your Own API Key:** Keys are never hardcoded. You manage your key inside the app, stored in app-private `SharedPreferences` on your device. It is not encrypted at rest, and it never leaves the phone except in calls to Groq.
* **Dynamic Version Display:** Always know exactly which build you are running with a clean, dynamically generated version label (shows **v2.9.0** for this release).
* **Editable Jargon Dictionary:** Save custom vocabulary to ensure highly accurate transcriptions for industry-specific terms. Accessed via its own dedicated button on the main screen.
* **Full Local History:** Structured on-device history for each note (timestamp, duration when available, the Whisper model that transcribed it, raw text, and polished text when polished). Browse a words-first list grouped by day (`Today`, `Yesterday`, date), **search by keyword** (off the UI thread with rotation state preserved), filter **All / Watch**, copy any row in one tap, or enter **Select** mode for chronological multi-note copy. Open any row to copy, share, re-polish, edit/save, delete, or export a single note. **Export or import** shares the entire history as text through the system share sheet, saves a backup file, or imports one. Storage is local only (JSON under app Documents; legacy plain-text logs are migrated automatically).
* **Material Design Icon:** Minimal adaptive vector launcher icon, correctly centred inside the circular mask, with a monochrome layer for Android 13+ themed icons.

## Screenshots

_Captures pending — see [screenshots/README.md](screenshots/README.md) for the shot list. The table below starts rendering as soon as the files are added._

| Main | Result | History | Detail |
|------|--------|---------|--------|
| ![Main](screenshots/main.png) | ![Result](screenshots/result.png) | ![History](screenshots/history.png) | ![Detail](screenshots/detail.png) |

## Documentation

| Doc | Contents |
|-----|----------|
| [docs/ui-flow.md](docs/ui-flow.md) | How a recording becomes text: state diagram, who owns each transition, error branches |
| [docs/polishing-prompt.md](docs/polishing-prompt.md) | Polish preset system, the built-in prompt verbatim, request parameters, failure behaviour |
| [docs/release-signing.md](docs/release-signing.md) | One-time keystore and GitHub Secrets setup for releases |
| [docs/wrist-bridge-protocol.md](docs/wrist-bridge-protocol.md) | Optional HTTPS Webhook Drop and Wear OS Wrist Reply Bridge protocol |
| [docs/roadmap.md](docs/roadmap.md) | Principles, what is planned, and what has been deliberately declined |
| [docs/parity.md](docs/parity.md) | What this app shares with [Stow Web](https://github.com/mds08011/stow-web), where they deliberately differ, and how drift is caught |
| [docs/assessment-2026-07.md](docs/assessment-2026-07.md) | Full codebase review the current work plan came from |
| [docs/audio-investigation-2026-07.md](docs/audio-investigation-2026-07.md) | Why dictations garbled in July 2026 — audio routing findings and fix plan |
| [CHANGELOG.md](CHANGELOG.md) | Release history |

## Prerequisites
* A [Groq Console](https://console.groq.com/) account (Free Tier provides extensive usage).
* Your unique Groq API Key. **Note:** When you open Stow for the first time, you will be prompted to paste your free Groq API key to use the app.

## Installation

### Download the APK (recommended for most users)

1. Open the [Stow Releases](https://github.com/mds08011/stow/releases) page on GitHub.
2. Download the latest phone `.apk` asset (`stow-app-v2.9.0.apk`). If you also use a Wear OS watch, download `stow-wear-v2.9.0.apk` (and optionally the `Stow Field` watch face `stow-watchface-v2.9.0.apk`) and sideload them to the watch over ADB (`adb install -r stow-wear-v2.9.0.apk` and `adb install -r stow-watchface-v2.9.0.apk`). Only `stow-app-…apk` goes on the phone. The watch app has the same app ID as the phone app, so Android would install it over the phone app if asked to. From 2.9.0 the in-app updater refuses a watch APK.
3. On your Android device, open the downloaded file (from Chrome Downloads, Files, or your email client).
4. If prompted, allow installation from that source:
   * **Android 8+:** Tap **Settings** when asked to allow installs from this app, enable **Allow from this source**, then return and install.
   * Or go to **Settings → Apps → Special app access → Install unknown apps** and enable it for your browser/file manager.
5. Confirm the install and open **Stow**.
6. On first launch, paste your Groq API key when prompted.

Stow is not distributed on the Play Store by default; sideloading from GitHub Releases is the normal install path.

### Build from source

Open the project in Android Studio and build normally, or from a terminal:

```bash
./gradlew testDebugUnitTest    # the unit tests
./gradlew assembleDebug        # app/build/outputs/apk/debug/
```

Install the result with `adb install` or by copying it to the device.

#### Toolchain

**JDK 17** and the **Android SDK** (platform 34, build-tools 34). Android Studio supplies
both. On a headless machine with neither — and without root — this is enough:

```bash
# JDK 17
mkdir -p ~/.local/jdk && cd ~/.local/jdk
curl -sSL -o jdk.tar.gz "https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jdk/hotspot/normal/eclipse"
tar xzf jdk.tar.gz && rm jdk.tar.gz
export JAVA_HOME=$(ls -d ~/.local/jdk/jdk-*)

# Android SDK
export ANDROID_HOME=~/Android/Sdk
mkdir -p "$ANDROID_HOME/cmdline-tools" && cd "$ANDROID_HOME/cmdline-tools"
curl -sSL -o clt.zip https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip
python3 -m zipfile -e clt.zip . && rm clt.zip && mv cmdline-tools latest && chmod +x latest/bin/*
yes | latest/bin/sdkmanager --sdk_root="$ANDROID_HOME" --licenses
latest/bin/sdkmanager --sdk_root="$ANDROID_HOME" "platform-tools" "platforms;android-34" "build-tools;34.0.0"

# Point Gradle at it (local.properties is gitignored — it is machine-specific)
cd /path/to/stow && echo "sdk.dir=$ANDROID_HOME" > local.properties
```

`python3 -m zipfile` rather than `unzip`, which is often absent and needs root to install.
[`.github/workflows/build.yml`](.github/workflows/build.yml) is the authoritative version of
all this — it is what every push is verified against.

#### Building on a small machine

**With less than about 3 GB of free RAM, override the heap:**

```bash
./gradlew :app:testDebugUnitTest --no-daemon -Dorg.gradle.jvmargs=-Xmx768m
```

`gradle.properties` requests a 2 GB heap, which is right for a development machine and too
much for a small VPS. Override it on the command line rather than editing the file, which is
committed and shared.

The failure when it does not fit is worth recognising, because it names neither memory nor
the process that died:

```
> Task :app:testDebugUnitTest FAILED
  Process 'Gradle Test Executor 1' finished with non-zero exit value 1
  This problem might be caused by incorrect test process configuration.
```

...preceded by a `TcpOutgoingConnector` stack trace. That is the test worker being killed —
by the OOM killer, or by something like `earlyoom` — and Gradle only seeing the socket drop.
Every compile task succeeds first, so it reads like a test-harness misconfiguration rather
than the machine running out of memory. Reducing the heap fixes it; so does not building
here.

## How to Trigger a New Release

This project uses a GitHub Actions workflow to automatically compile and publish the Android APK.

You can trigger a new release directly from the GitHub web interface:

1. Go to the GitHub repository in a web browser.
2. Click the 'Actions' tab.
3. Click 'Build and Release APK' on the left sidebar.
4. Click the 'Run workflow' dropdown button on the right side and click the green 'Run workflow' button.

There is no version input box: the workflow reads `versionName` and `versionCode` from `app/build.gradle.kts`, verifies `wear/build.gradle.kts` and `watchface/build.gradle.kts` match, builds **signed** phone, watch, and watch-face release APKs, verifies all three signatures against the pinned certificate fingerprint, renames them dynamically (e.g., `stow-app-v2.9.0.apk`, `stow-wear-v2.9.0.apk`, and `stow-watchface-v2.9.0.apk`), and attaches all three to a GitHub Release pinned to the built commit SHA.

Releasing requires four repository secrets holding the signing keystore. This is a one-time setup — see [docs/release-signing.md](docs/release-signing.md). Without them the workflow fails immediately rather than publishing an APK that cannot be upgraded in place.

## Upgrading & data safety

History lives in app-specific storage on your device. It is **not** backed up to any server, and **uninstalling Stow deletes it**. Before any upgrade that requires an uninstall, open **History → Export or import → Save a backup file** and save it outside Stow, in Downloads or Drive. After the reinstall, **Import a backup file** puts the notes back. Import only adds notes that are not there already, so importing the same file twice is safe. The backup carries the notes, the Jargon Dictionary and custom presets. It carries no API key.

Stow also keeps the history file from before its last change as `stow_history.json.bak`. If the history file cannot be read, Stow keeps it as `stow_history.unreadable-<date>.json`, falls back to that previous copy, and says so the next time it is opened. It never writes over a file it could not read.

From v2.5 onward every release is signed with the same key, so updates install in place and history survives. Upgrading *from* a pre-v2.5 build is the one exception and needs a single uninstall/reinstall — export first.

## Privacy & Permissions Explained

Stow requires a few permissions to function smoothly and securely:

* **RECORD_AUDIO:** Essential for capturing your dictation.
* **INTERNET:** Required to securely transmit your audio to the Groq API for transcription (and optionally to polish text via chat completions).
* **POST_NOTIFICATIONS & FOREGROUND_SERVICE:** Android requires these to allow the app to continue recording in the background. This ensures your dictation isn't interrupted even if you minimize Stow, turn off your screen, or use other apps like Google Maps. The persistent notification lets you know Stow is actively recording and gives you a quick way to stop it, and a second notification tells you when a transcription finished while you were in another app.

History and notes stay on your device, in app-specific storage (`Android/data/io.github.mds08011.stow/files/Documents`). Other apps cannot read it, but it is **not** backed up anywhere and **clearing app data or uninstalling deletes it** — use **History → Export or import → Save a backup file** to keep a copy. Stow does not upload history to any server beyond the transcription and polish API calls you initiate.

## Troubleshooting

### Microphone or notification permission denied
Stow needs **Microphone** access to record and (on Android 13+) **Notifications** for the foreground recording service. If recording fails with a permission toast, open **Settings → Apps → Stow → Permissions** and grant Microphone and Notifications, then try again.

### Recording stops when the screen is off or another app is open
Stow asks once on first launch whether to run unrestricted, which handles this on most devices — if you tapped **Not now**, or your OEM needs more, work through the steps below.

Aggressive battery savers can kill background work. While recording, keep Stow's notification visible and:
1. Open **Settings → Apps → Stow → Battery** (wording varies by OEM).
2. Set battery usage to **Unrestricted** / disable battery optimization for Stow.
3. On some devices (Xiaomi, Huawei, Samsung, OnePlus), also allow **Autostart** or exclude Stow from "sleeping apps" lists.
4. Do not swipe Stow away from Recents if your OEM treats that as force-stop.

### API key errors or empty transcriptions
* Confirm the key in Stow **Settings** matches a valid key from [console.groq.com](https://console.groq.com/).
* Ensure the key has not been revoked and that your Groq account still has quota.
* HTTP 401 usually means an invalid or missing key; regenerate the key and paste it again.
* HTTP 429 means rate or daily limits were hit. Stow has already tried the other Whisper model by then, so both are out. Wait for the Retry countdown, or tap the usage block on the main screen for the details.

### Network / upload errors
* **Your audio is not lost.** When an upload fails the recording stays on the device and a **Retry last upload** button appears on the main screen. Stow also retries once by itself before giving up, and with Stow open it sends the note by itself when signal comes back. Otherwise reconnect and tap Retry.
* "No active internet connection" means Wi‑Fi or mobile data is unavailable—reconnect and use **Retry last upload**.
* Corporate or captive portals that block `api.groq.com` will prevent transcription and polish.
* A recording over 20 minutes or 20 MB goes to Groq in pieces of 10 minutes or less, cut at a pause where there is one, and comes back as one note. Groq's Free tier allows each model 30 minutes of audio an hour, so a long recording can stop part way at a rate limit. The pieces already done are kept, and **Retry** carries on from the next one. The recording stays in the queue until the whole note is saved.
* A stretch Groq heard nothing in is marked in the note, as `[No speech heard from 10:00 to 20:05]`. The recording is kept with the note, so the stretch can be played or shared from History.
* "Groq refused this recording as too large" is Groq's answer, with Groq's own sentence under it. Stow tries such a recording again in pieces of half its length or less before it gives up. The audio is kept.
* Long-press **Retry** to share a waiting recording's audio to another app, or to discard the waiting uploads. Sharing leaves the recording in the queue. It works while Retry is counting down.
* Every failed upload waits in a queue, and **Retry** sends them all, oldest first. Each note lands in History as it is transcribed, and the last one opens on the result screen. If one fails, the run stops there and the rest stay queued.
* To drop recordings that are waiting, press and hold the **Retry** button, choose **Discard waiting uploads** and confirm. Nothing else deletes them.
* You can start the next recording while the last one is still uploading. It joins the queue behind it and is sent in the same run.
* Recordings that have not been transcribed are stored in the app's private storage, which Android does not clear when the phone runs low on space. **Clear saved audio** in Settings leaves them alone.
* A long note can take a few minutes to upload and transcribe. Stow waits up to five minutes for Groq's answer.

### Permissions and notifications
* **POST_NOTIFICATIONS** is required for the recording notification, the pause/resume controls, and the "Transcription ready" hand-off. Denying it on Android 13+ blocks recording entirely.

### Transcription is garbled, repetitive, or contains phrases you never said
Stow now flags this itself: when the transcription model reports poor decoding, the result screen shows **"Transcription may be unreliable"** with a reason, and the note is marked ⚠ in history. The reasons map to what went wrong:

| Warning | Meaning |
|---|---|
| **repetitive output** | The model looped — a classic response to low-quality audio |
| **mostly silence or noise** | It heard little actual speech; the mic was too far away or the environment too loud |
| **low confidence** | It was unsure throughout, usually distance or background noise |

The usual cause is microphone distance.

**To investigate a bad note:** open it in **View History → More…**. While the recording is still on device you get **Share audio** (pull the .m4a off the phone) and **Re-transcribe…** (re-run it through `whisper-large-v3`, the slower non-turbo model, and compare side by side before deciding whether to replace). Stow keeps the last 5 recordings for a week; clear them any time from Settings.

* **Check the mic line** on the main screen or in the note's history detail. If it says *Phone mic*, the audio came from the handset — a connected Bluetooth headset is **not** used for recording.
* Keep the phone out of a pocket and within arm's reach. A phone recording from a jacket pocket in a moving car produces exactly this failure.
* Repetition ("and then add that in, and then add that in"), fluent-but-wrong words, and phrases from nowhere are all signatures of degraded input rather than a bug in the transcription request.
* Add project vocabulary to the Jargon Dictionary — it will not rescue bad audio, but it helps borderline recordings.

### Jargon dictionary not improving accuracy enough
* Add terms as a **comma-separated** list (e.g. `MGD, influent, clarifier, RAS, headworks, DI main, invert, SCADA, P2-141`).
* Your terms are the **only** thing sent as the Whisper prompt — Stow no longer prepends a generic word list, so nothing competes with your vocabulary for the prompt's limited budget.
* Prefer exact spellings, project names, and job numbers you use often; jargon is sent as a Whisper prompt and reused when polishing.
* Extremely noisy audio or heavy accents may still need a second pass—use **Polish** after transcription for light filler, spelling, and grammar cleanup.
* Very long jargon lists can dilute the prompt; keep the list focused on high-value terms.

### Polish fails or seems unchanged
* Polish requires the same Groq API key and network access as transcription and is designed to stay within Groq free-tier limits.
* **"Groq will not serve the polish model …"** means Groq has retired that model — it does this on a published schedule. Open **Settings → Polish model**, paste a current id from [console.groq.com/docs/models](https://console.groq.com/docs/models), and save. Clearing the field restores the version's default. Transcription keeps working throughout; only polish uses a chat model.
* Polish behavior depends on the selected preset. **Clean prose** only does light cleanup (fillers, spelling/grammar/punctuation, minimal rephrasing) and will not heavily rewrite or expand short notes; a custom preset does whatever its prompt says. Check the preset name next to the **Polish** button if the output is not what you expected. See [docs/polishing-prompt.md](docs/polishing-prompt.md).
* If polish fails, the raw transcript is still copied and offered on the editable result screen, and a dialog explains what went wrong. Polish never returns partial, truncated, or empty text as a result — if it cannot produce a clean answer it fails and the raw transcript stands.
* Disable **Auto-polish** in Settings if you prefer to go straight from transcription to the editable result screen with the raw text (still auto-copied).

### History search, export, or re-polish
* History is local only. Clearing app data removes notes.
* **Export or import → Share all notes as text** and **Export note** use the Android share sheet (save to Files, email, messaging, etc.).
* **Save a backup file** and **Import a backup file** use Android's file picker. The backup is a JSON file that Import reads back. Use it to move History to another install.
* "No speech heard. Nothing was saved." means Groq transcribed the recording and found no words in it. The recording is not sent again. On the watch, a blank recording longer than 10 seconds is kept and tried once more on the phone.
* A line that reads **No speech recorded** marks a recording with no audio in it, such as a tap and an instant stop. Groq refuses such a file every time, so Stow takes it out of Retry and leaves this line where the note would have been. This happens only to a file of 16 KB or less, about four seconds. A larger one stays under Retry whatever Groq says. If the file holds anything at all, it can be shared from the line for as long as Stow keeps that recording.
* **Re-polish** uses the same light polish prompt as the main **Polish** button and needs network access.
* Older installs that only had a plain-text log are migrated into structured history on first open of the new history UI.

### App will not install (sideload)
* Enable install from unknown sources for the app you used to open the APK.
* Download the full APK again if the file was truncated.
* **Upgrading from a pre-v2.5 build needs a manual uninstall.** Releases before v2.5 were each signed with a throwaway key, and the app's package ID changed from `com.example.stow` to `io.github.mds08011.stow` — so Android sees v2.5 as a different app rather than an update, and may leave both installed. Open **History → Export all** and save the export (those builds have no backup file), then uninstall the old Stow, install the new APK, and re-enter your API key and jargon terms. One-time only: v2.5 and later install over each other normally. See [docs/release-signing.md](docs/release-signing.md).
