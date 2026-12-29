# VLC for Android: GOSTEX series track patch

The separate [VLC · GOSTEX 3.7.2-gostex.3 release](https://github.com/sevakode/gostex-ui/releases/tag/vlc-gostex-3.7.2-3) includes the signed APK and its corresponding source. The Android TV API 31 emulator was used to verify the update from 3.7.2-gostex.2. The player and launcher have separate signed releases.

The patches here build **3.7.2-gostex.8** (local candidate, universal version code 13070270). The launcher installer still targets the published .3 package.

Android TV can start the next episode before it calls `onStop` for the previous window. In .6 the old window could then disconnect the new video surface from the shared playback service. The next episode appeared briefly and closed. Since .7 each playback service tracks its current window by an opaque token. A late stop from an old window leaves the current video and controls alone. Version .8 tracks the window even on a renderer and releases its token on secondary displays. Surface detachment still depends on the display route.

Version .6 replaces the build machine identity in About with GOSTEX. The build date is the preparation date of this candidate. Both Gradle projects use fixed source revisions so an extracted release can build outside a Git checkout.

When working from upstream, apply `gostex-vlc.patch` in VLC Android and `gostex-libvlcjni.patch` in libvlcjni at `0b8dc65efb203c86a0476bc337ddd99ecf1c0ef6`. The .8 source archive already includes both changes. Follow its `README-GOSTEX.txt` to build. The upstream native recipe starts from VLC `84177b2273abc5c4300234e6e18b55a4d2dd5a03` and applies the bundled patches. The release uses VideoLAN's prebuilt libvlc-all 3.7.7 AAR, which reports `586dd059ac` for the core.

Before distributing a new build, verify the About strings in the final APK as well as its signature and package identity. Run from the repository root with Build Tools 36.0.0.

```sh
python3 native-launcher/checks/check_vlc_policy.py
python3 native-launcher/checks/check_vlc_apk.py --aapt2 "$ANDROID_HOME/build-tools/36.0.0/aapt2" --apk "$APK"
```

For the .8 candidate, set `KIT` to the directory containing the signed APK and its source archive. The first check verifies both files, the Android certificate, package and TV entry, the repository patches and their targets in the source archive. The second runs the launcher installer on the same APK with simulated GitHub responses and Android package information. It substitutes the candidate release descriptor only in the test JVM. The installed .3 fixture uses the certificate from the verified .8 package, checked against the launcher's existing pin.

```sh
BT="$ANDROID_HOME/build-tools/36.0.0"
python3 native-launcher/checks/check_vlc_release.py --kit "$KIT" --aapt2 "$BT/aapt2" --apksigner "$BT/apksigner"
python3 native-launcher/checks/check_official_apk_policy.py --vlc-kit "$KIT" --build-tools "$BT"
```

Keep the public installer on its working tag until the new release serves the exact APK and source archive. Verify the public assets before changing the launcher pin. Repeat the update through Android's installer with an older signed player installed.

On Android TV, the playlist manager used to start a second player task even when a foreground VIEW already had the video surface. Closing the first task could stop the second. Since .4 the player keeps the active window for a matching VIEW URI. PiP, background playback and other media keep the existing routing.

Version .5 keeps the first-play font preparation message visible during a long scan. For unfinished downloads, launcher rc.34 can request a single software decoder retry with `tv.gostex.extra.RECOVER_VIDEO`. The player remembers the original `tv.orbit.shield.growing-video` URI when the internal playback service replaces the launch intent. It only considers a retry after a gap in playback, when previously moving video has stopped decoding for several seconds while both audio and media time advance. A retry uses the same item, window and content grant near the last moving frame. Pausing, seeking and leaving the foreground reset the samples. Forcing software decoding at launch disables the retry.

To check this on TV, open a completed MKV through GOSTEX, watch its timecode advance, press Back, then reopen it and select Continue. Each launch should have one VIEW and no additional PLAY_FROM_VIDEOGRID task. Repeat during an active download. See the [device checks](../../docs/compatibility.md#local-candidates).

This is a separate GPL-2.0-or-later derivative of VLC for Android 3.7.2, not part of the MIT-licensed GOSTEX launcher. Apply `gostex-vlc.patch` to upstream commit `e5740f713d995f6c8e7d92e64134abc3a3b6987d` from https://github.com/videolan/vlc-android. The upstream GPL notice is in COPYING. The original project, sources, build instructions and third-party notices are available from that upstream repository. Publish the complete corresponding source and applicable notices whenever distributing a binary.

The fork uses Android application ID `tv.gostex.vlc` and is signed independently; it cannot update, or be updated by, the official VLC package. It needs its own maintained update and signing process. Do not replace or uninstall official VLC to install it. The launcher passes a series identity in `tv.gostex.extra.SERIES_ID`; the player stores explicit track choices in its own private preferences, separately for each series. Matching is by normalized track name and, when available on both sides, language. Duplicate or absent matches are left unchanged, without guessing. The disabled state is explicit. `tv.gostex.extra.PLAYBACK_FINISHED` reports a natural end to the launcher; it is not sent for Back. GOSTEX can expose previous/next episode buttons when it knows the ordered torrent file list; explicit navigation is returned separately as `tv.gostex.extra.EPISODE_STEP`.

Use the upstream build process and its pinned libvlcjni dependency. `TrackPolicyTest.kt` covers matching, changed IDs, duplicate or missing tracks and disabled subtitles; actual playback and automatic transitions require device tests. Debug package `tv.gostex.vlc.debug` is for development only. Never commit a keystore, signing password, or private user data.

The player also checkpoints the paused position for GOSTEX series and restores it after an interrupted activity result. Explicit playback from the beginning clears that checkpoint. Automatic PiP is attempted only during active playback; a system refusal does not crash the player when the screensaver starts. The source patch and published source archive describe this derivative, independently of the launcher APK.

Player2 protects manual audio/subtitle choices from stale asynchronous track discovery, and opens a distinct explicit VIEW request even when the previous item is paused or the player activity has stopped. Same-media task return preserves pause and position. The lifecycle and track policy checks are in `TrackPolicyTest.kt`, `TrackRaceSequenceTest.kt` and `ViewIntentPolicyTest.kt`; `checks/check_vlc_policy.py` runs them against the policy extracted from this source patch. These tests do not simulate every Android callback or prove PiP on all devices.

Player3 captures the episode URI, position and duration at natural completion before VLC resets the player. The result is sent only for the matching series request. The host checks exercise the production result handler and the Android TV test verifies a real transition between two ordered clips.
