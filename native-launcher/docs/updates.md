# Signed updates and diagnostics

GOSTEX Android and Linux share the JVM 17 `release-runtime`. The shared `version.properties` supplies defaults. Android retains `tv.orbit.shield`, its existing signing identity and `SharedPreferences("orbit")`. Desktop preferences remain in the existing desktop store.

## User behavior

Settings → Updates and diagnostics contains a release feed URL, manual check, automatic checking/download toggles, a saved 1/6/24-hour interval, debug mode, diagnostic export and log clearing. Current development defaults enable checks/downloads/debug. Android uses the owner-approved public GOSTEX release channel when no channel preference exists; saved custom and explicitly empty values remain unchanged, and an empty feed performs no network access. The launcher checks when it becomes visible and the interval is due, with no background polling timer. Checks stop when hidden or a tracked game runs. An available release has a persistent in-launcher action that does not take focus.

Android 11 downloads and verifies automatically, then uses native PackageInstaller after an explicit Install action. The owner may need to allow this app to install packages. Installation confirmation belongs to Android; no silent-install/root/device-owner claim is made. Package name, newer version code, signing certificate set, exact size and SHA256 are rechecked immediately before installation. See [PackageInstaller](https://developer.android.com/reference/android/content/pm/PackageInstaller.SessionParams).

If consent was interrupted by Home, process recreation or reboot, another explicit Install action abandons the app's previous pending session and starts a fresh verified attempt. Resume alone never requests installation or reopens an old confirmation. Stale/completed session markers are reconciled, and a visible-Activity handoff gate prevents duplicate or delayed background consent. Pure recovery/preference checks run in CI; actual Android installer behavior still requires device verification.

Installed Linux builds stage verified ZIPs and `pending.properties`; the stable `gostex-launch` bootstrap applies them at the next launcher start. It retains the previous image for fallback/rollback. It never replaces a running image during gameplay. Desktop development runs on macOS expose diagnostics/settings but do not pretend to install Linux packages.

## Android TV release rehearsal

Use a fresh, disposable emulator and confirm the running build has a lower code than the signed target. If a candidate is newer than the public channel, its normal response is that no newer version is available. A local test build can use `-Pgostex.androidVersionFile` to point to a separate properties file for this check. Keep the trust key, feed URL, package and signing identity unchanged. Exclude the test APK from distribution and restore the candidate output after the check.

Start offline, add a favorite and change a playback setting. Disable automatic download, reconnect and check manually. Download the verified update. Return once without allowing the source, then grant permission. Check that GOSTEX waits for another OK. Cancel the system dialog and retry using the remote. After accepting, verify the installed APK digest against the target, the launcher as installer, UID continuity and both saved choices. See [tested builds and limitations](compatibility.md#local-candidates).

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

Starting at Android `0.33.282` (code `100292`), each workflow run adds 100. For `build-<run>`, the version name is `0.33.<run>` and the code is `100292 + 100 × (run − 282)`. This reserves offsets 1–99 for local candidates. Both updaters require a strictly higher signed code.

CI uses `version_for` for both the Android build and the post-signing check. Before signing the feed, CI checks the APK package, version code and version name with `aapt2 dump badging`.

For a local test APK, use the latest workflow run and the next unused RC suffix. Run the following example from the repository root with those values.

```sh
python3 native-launcher/tools/release/android_version.py --run 282 --rc 24 --output /path/to/local-android.properties
```

Pass `-Pgostex.androidVersionFile=/path/to/local-android.properties` to Gradle. Keep the APK local and leave the shared `version.properties` and Linux version unchanged.

In this example, `0.33.282-rc.24` gets `100316` and `build-283` would get `100392`. Earlier RC codes were assigned manually and stay unchanged, including `100302` for `0.33.282-rc.23`.

Linux has its own version sequence. By default publication verifies and carries forward the previous release's Linux ZIP, signed feed and installer files unchanged. To publish a new Linux build, run the workflow manually on `main` with publication enabled and supply the reviewed ZIP's repository asset ID, SHA-256, embedded version code and version name. The workflow validates the supplied ZIP and checks the new signed feed against the previous Linux version.

The owner made the source/release repository public and renamed it to `sevakode/gostex-ui`. Android's default channel is `https://github.com/sevakode/gostex-ui/releases/latest/download/android-arm64.properties`; it can be changed or cleared in settings without rebuilding. Published artifacts and detached feed signatures can be retrieved without GitHub credentials; the client still verifies its pinned publisher key. No GitHub token is embedded in the application. Existing desktop configurations can select the corresponding `linux-x64.properties` channel in settings.

## Diagnostic report

On Android, **Settings → Updates and diagnostics → Debug mode** is on by default. GOSTEX keeps up to four rotating 128 KiB files on the device. They contain timestamps, technical events such as app launches and update results, and filtered error messages and stack traces. Turn off debug mode to stop new entries. **Clear debug logs** deletes the local logs. Neither action deletes copies you already exported.

**Export diagnostic ZIP** saves up to 2 MiB to a destination you choose. The Android report contains three files.

- `metadata.txt` lists the package, app version and version code, Android API level, manufacturer and device model.
- `events.log` contains the retained events. Filters redact recognized URLs, credentials, token patterns and personal paths.
- `threads.txt` captures thread IDs, states and stack frames at export time, even with debug mode off. It omits thread names and includes up to 32 threads and 16 frames per thread, capped at 64 KiB.

GOSTEX does not automatically send the report to the developers. A cloud destination may sync the ZIP. Review the contents before sharing, especially error messages and device details. GitHub issues are public. See [Your data in GOSTEX](privacy.md) for other local copies and network requests.

## Verification boundaries

Local tests cover signature/transport/hash failures, direct process lifecycle, preference persistence, UI focus/Back, redaction/log bounds, thread export, safe ZIP paths/limits, atomic pointers and fallback/rollback. Android release/lint and source-level regressions are separate. GitHub Linux build success is Linux host evidence, not physical Deck/Steam Input/Gaming Mode evidence. Unknown-source consent, real self-update installation, return focus, sleep/wake and hardware performance need target-device checks.
