# Signed updates and diagnostics

GOSTEX Android and Linux use the same JVM17 `release-runtime`. `version.properties` owns the build version/code. Android retains `tv.orbit.shield`, its existing signing identity and `SharedPreferences("orbit")`; desktop preferences remain in the existing desktop store.

## User behavior

Settings → Updates and diagnostics contains a release feed URL, manual check, automatic checking/download toggles, a saved 1/6/24-hour interval, debug mode, diagnostic export and log clearing. Current development defaults enable checks/downloads/debug. Android uses the owner-approved public GOSTEX release channel when no channel preference exists; saved custom and explicitly empty values remain unchanged, and an empty feed performs no network access. The launcher checks when it becomes visible and the interval is due, with no background polling timer. Checks stop when hidden or a tracked game runs. An available release has a persistent in-launcher action that does not take focus.

Android 11 downloads and verifies automatically, then uses native PackageInstaller after an explicit Install action. The owner may need to allow this app to install packages. Installation confirmation belongs to Android; no silent-install/root/device-owner claim is made. Package name, newer version code, signing certificate set, exact size and SHA256 are rechecked immediately before installation. See [PackageInstaller](https://developer.android.com/reference/android/content/pm/PackageInstaller.SessionParams).

If consent was interrupted by Home, process recreation or reboot, another explicit Install action abandons the app's previous pending session and starts a fresh verified attempt. Resume alone never requests installation or reopens an old confirmation. Stale/completed session markers are reconciled, and a visible-Activity handoff gate prevents duplicate or delayed background consent. Pure recovery/preference checks run in CI; actual Android installer behavior still requires device verification.

Installed Linux builds stage verified ZIPs and `pending.properties`; the stable `gostex-launch` bootstrap applies them at the next launcher start. It retains the previous image for fallback/rollback. It never replaces a running image during gameplay. Desktop development runs on macOS expose diagnostics/settings but do not pretend to install Linux packages.

## Feed protocol

A UTF-8 properties file has exactly these fields:

```properties
schema.version=1
platform=android-arm64
versionCode=100011
versionName=0.33.1
url=https://distribution.example/releases/gostex-android-arm64-0.33.1.apk
sha256=FULL_LOWERCASE_SHA256
size=EXACT_BYTE_COUNT
```

Linux uses `platform=linux-x64` and a ZIP. A detached binary SHA256withRSA signature is served at the feed URL plus `.sig`. The client verifies the exact feed bytes before parsing using its pinned public key. HTTPS redirects remain HTTPS and are bounded. Wrong platform, downgrade, malformed fields, oversized/truncated downloads, bad signature and hash mismatch are rejected. An interrupted download retains the old file; atomic staging is used. The publisher's private key is never in the APK/ZIP/source repository.

Prepare an artifact and signed feed with `tools/release/publish_feed.py --help`. Linux packaging starts from `:desktop:createDistributable` on Linux; `tools/release/package_linux.py` dereferences internal links, rejects cycles/external links and preserves executable file modes in the ZIP. Installation instructions: [Steam Deck](steam-deck.md).

## GitHub pipeline

The repository's `GOSTEX continuous releases` workflow runs the Pi SDK checks and builds and verifies Android on Ubuntu. Matching pushes to `main` run checks only. Publication requires a manual workflow run with `publish` enabled. The workflow restores the existing Android identity from an encrypted repository secret to a temporary keystore path supplied to Gradle through `GOSTEX_ANDROID_KEYSTORE`. Before publishing, `apksigner` must verify the APK and match the certificate fingerprint of the existing SHIELD installation. The separate feed signer is also an encrypted secret. No private key values appear in source or output.

Each Android workflow build uses `versionCode = 100010 + GITHUB_RUN_NUMBER` and `versionName = 0.33.<run number>`. Published tags are `build-<run number>`. On either platform the updater offers a release only when its signed `versionCode` strictly exceeds the installed code. A local preview with an equal or higher code therefore receives no update from that release.

Linux has its own version sequence. By default publication verifies and carries forward the previous release's Linux ZIP, signed feed and installer files unchanged. To publish a new Linux build, run the workflow manually on `main` with publication enabled and supply the reviewed ZIP's repository asset ID, SHA-256, embedded version code and version name. The workflow validates the supplied ZIP and checks the new signed feed against the previous Linux version.

The owner made the source/release repository public and renamed it to `sevakode/gostex-ui`. Android's default channel is `https://github.com/sevakode/gostex-ui/releases/latest/download/android-arm64.properties`; it can be changed or cleared in settings without rebuilding. Published artifacts and detached feed signatures can be retrieved without GitHub credentials; the client still verifies its pinned publisher key. No GitHub token is embedded in the application. Existing desktop configurations can select the corresponding `linux-x64.properties` channel in settings.

## Diagnostic report

Debug mode records bounded app-only technical events, lifecycle/launch/update errors and sanitized exception stacks. Four 128KiB files rotate locally. No logcat, complete preferences, cookies, tokens, URLs, ROM lists, filenames, screenshots, saves or memory dumps are collected. Call sites use fixed event codes; arbitrary user content must not be logged.

The explicit ZIP export includes `metadata.txt`, `events.log` and `threads.txt` (up to32 threads/16 frames, no thread names, max64KiB). The whole ZIP is capped at2MiB. URLs, credentials, personal paths and token patterns are redacted. Export captures threads only on demand; disabling debug stops ongoing events and there is no telemetry timer. Review the archive before sharing it and choose its recipient explicitly; the source repository and its issues are now public. Export does not send anything automatically.

## Verification boundaries

Local tests cover signature/transport/hash failures, direct process lifecycle, preference persistence, UI focus/Back, redaction/log bounds, thread export, safe ZIP paths/limits, atomic pointers and fallback/rollback. Android release/lint and source-level regressions are separate. GitHub Linux build success is Linux host evidence, not physical Deck/Steam Input/Gaming Mode evidence. Unknown-source consent, real self-update installation, return focus, sleep/wake and hardware performance need target-device checks.
