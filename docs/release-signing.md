# Release signing — one-time setup

Stow's release APKs are signed with a single, stable keystore so that updates install **in place**. This page is the one-time setup the maintainer performs; after it, releases are one click (Actions → *Build and Release APK* → *Run workflow*).

## Why this exists

Before v2.5 the release workflow ran `./gradlew assembleDebug` on a fresh GitHub runner. Runners have no `~/.android/debug.keystore`, so the Android Gradle Plugin generated a **new random debug key on every run**. Consequences:

- Android refused every in-place upgrade with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`, so the in-app updater could never actually install anything.
- Upgrading meant uninstalling first, which **deletes all local transcription history**.

A fixed keystore fixes both, permanently.

## Step 1 — Create the keystore (once, on your machine)

Requires a JDK (`keytool` ships with it).

```bash
keytool -genkeypair -v -keystore stow-release.keystore -alias stow -keyalg RSA -keysize 2048 -validity 10950
```

You will be prompted for a keystore password, a key password, and some identity fields (name, organisation, country — any sensible values are fine for a sideloaded app). `-validity 10950` is 30 years; a key that expires would strand you in exactly this situation again.

> **Back this file up somewhere safe and private** — a password manager attachment, an encrypted drive, wherever you keep things you cannot regenerate. If you lose it, you cannot ship an upgradable release again without another forced uninstall, and every user loses their history a second time. Do **not** commit it; `.gitignore` already excludes `*.keystore` and `*.jks`.

## Step 2 — Encode it for GitHub

```bash
base64 -w0 stow-release.keystore > stow-release.keystore.b64
```

On Windows PowerShell:

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("stow-release.keystore")) | Set-Content stow-release.keystore.b64 -NoNewline
```

## Step 3 — Add four repository secrets

On GitHub: **Settings → Secrets and variables → Actions → New repository secret**.

| Secret | Value |
|---|---|
| `STOW_KEYSTORE_BASE64` | the entire contents of `stow-release.keystore.b64` |
| `STOW_KEYSTORE_PASSWORD` | the keystore password from step 1 |
| `STOW_KEY_ALIAS` | `stow` (or whatever `-alias` you used) |
| `STOW_KEY_PASSWORD` | the key password from step 1 |

Delete the `.b64` file afterwards; it is as sensitive as the keystore itself.

## Step 4 — Release as usual

First bump `versionName` and `versionCode` together in `app/build.gradle.kts`, `wear/build.gradle.kts` and `watchface/build.gradle.kts` and commit. Then Actions → **Build and Release APK** → *Run workflow*. There is no version box: the tag is `v<versionName>`, and the run stops before building if the three modules disagree or that tag already exists. The run summary shows the tag and the last one.

The workflow decodes the keystore into the runner's temp directory, builds `assembleRelease` for `:app`, `:wear` and `:watchface`, runs `apksigner verify --print-certs` on all three APKs and compares each against the pinned certificate fingerprint so a mis-signed APK fails the build rather than reaching users, publishes the three APKs to the Release, and deletes the keystore from the runner.

The Release is created with the phone APK alone, and the two watch APKs are added in a second step. That order is deliberate. Stow 2.8.9 and earlier install the first `.apk` they find in a release, and the watch app shares the phone app's ID and signing key, so Android would install it over the phone app. GitHub lists a release's assets by name, and `stow-app` sorts before `stow-watchface` and `stow-wear`, so the phone APK is first. Creating the release with it alone covers the moment before the other two arrive. Keep the phone APK first by name if an asset is ever renamed, and check after a release with `gh api repos/mds08011/stow/releases/latest --jq '.assets[0].name'`. If the second step fails, a rerun stops at "tag already exists": add the two watch APKs by hand with `gh release upload`. From 2.9.0 the updater also picks the phone APK by name and refuses to install a downloaded APK that declares the watch feature. If `STOW_KEYSTORE_BASE64` is missing the workflow fails immediately with a pointer back here, rather than silently shipping an unsignable build.

## The signing identity

The keystore was created on 2026-07-30 and first used for **v2.5**. Every release from then on must report this certificate — if a future release shows anything different, the wrong keystore was used and the APK will not install over an existing Stow.

```
DN:              CN=Malcolm Smith, OU=Unknown, O=Unknown, L=San Diego, ST=California, C=CA
SHA-256 digest:  2d28da3d41bc1507e7cf60b9ae2deddc41ea70e03792cc94bc730a4d77c812ed
```

The release workflow prints this on every run via `apksigner verify --print-certs`; compare it against the value above when something looks off.

## The one unavoidable migration

Any device running a build released **before** this change is signed with a throwaway key, so the first signed release cannot install over it.

For that upgrade only:

1. In Stow, open **History → Export or import → Save a backup file** and save it somewhere off-device. On a build before 2.9.0, use **History → Export all**.
2. Uninstall Stow.
3. Install the new release APK.

Every release after that installs in place and keeps its history.

## How local builds behave

`app/build.gradle.kts` reads the signing config from environment variables:

| Variable | Meaning |
|---|---|
| `STOW_KEYSTORE_FILE` | absolute path to the keystore |
| `STOW_KEYSTORE_PASSWORD` | keystore password |
| `STOW_KEY_ALIAS` | key alias |
| `STOW_KEY_PASSWORD` | key password |

If `STOW_KEYSTORE_FILE` is unset, the release build type simply has no signing config and produces an unsigned APK — no error, and `assembleDebug` is entirely unaffected. Nothing about day-to-day development changes.
