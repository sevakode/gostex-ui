# Android TV compatibility

GOSTEX requires Android 9 (API 28) or later. The public Android APK targets `arm64-v8a`. An ARM64 processor alone does not establish that the installed Android system can run 64-bit apps. See [build configuration](../app/build.gradle.kts), [setup with a remote](../README.md) and [signed updates](updates.md).

## Published builds

The public reference for this December 28, 2026 snapshot is [Android 0.33.282](https://github.com/sevakode/gostex-ui/releases/tag/build-282). The ARM64 release includes the optional MatriX.151-gostex.1 TorrServer engine. [Release packaging](../tools/release/package_torrserver.py) also prepares its corresponding source. A locally built debug APK can omit the engine.

The rows below identify the environment and scenario tested. A result applies to the indicated versions only.

| Environment | Observed result |
| --- | --- |
| NVIDIA SHIELD TV Pro (2019), Android 11 / API 30, physical device | Signed in-place installations through [0.33.230](https://github.com/sevakode/gostex-ui/releases/tag/build-230). An earlier test retained a media library reference across restart after hiding its completed download from history. |
| Android 9 / API 28, emulator | Launcher startup, selection as Home, a local TorrServer request and cancellation during blocked header and body reads. |
| Android 12 / API 31, emulator | File picker access recovery for paused downloads, direct download, pause, resume, explicit restart and opening completed files. The browser handed off an attachment and filled the magnet form. |
| Android TV API 31, emulator, [0.33.271](https://github.com/sevakode/gostex-ui/releases/tag/build-271) → [0.33.274](https://github.com/sevakode/gostex-ui/releases/tag/build-274) | The public signed update completed through GOSTEX and Android's installer. Settings, built-in server catalog, download queue, folder access and existing file contents survived. VLC opened the earlier file. |
| Android TV API 31, emulator, [0.33.277](https://github.com/sevakode/gostex-ui/releases/tag/build-277) → [0.33.278](https://github.com/sevakode/gostex-ui/releases/tag/build-278) | On 277, the browser offered confirmation for HTTP and magnet links and required explicit consent for a site session. Back returned focus to Browser. The signed update to 278 retained a game card, settings and folder access. Rescanning that folder needed no new grant. |

## Local candidates

The following checks used builds outside the 0.33.282 release. The public 282 APK does not include the assistant.

- **0.33.282-rc.6 on Android TV** — Fresh API 31 ARM64 TV emulator, 1280×720, 160 dpi. Wi-Fi was off, with no active network or Termux. Both cold launches and all 20 [remote checks](../checks/check_launcher_remote.py) passed. The signed APK declares Wi-Fi and touchscreen hardware optional. An Ethernet-only physical TV still needs testing.
- **0.33.282 → rc.5 → rc.6 with Termux** — A separate API 31 ARM64 AOSP emulator retained the app UID and a favorite. With fresh Termux 0.118.3, the rc.5 access test failed before enabling external commands. A tester used a pointer to paste the command shown by GOSTEX and pressed Enter. The next test passed. Setup installed Node.js 26.15.1 and npm 12.2.3. In rc.6 the same access check passed and setup installed Pi 1.12.0. With networking off, a tester used two synthetic provider entries. The empty catalog focused setup, Back restored the second provider and the selected model survived a cold restart. No live account or subscription was used. The [access test](../checks/check_pi_access.py) covers failure, cancellation, timeout and repeat pasting.
- **0.33.282-rc.4** — With VLC · GOSTEX 3.7.2-gostex.3 on API 31 ARM64, **OK** opened the active download. **Back** returned to the same row. **Right → Pause** followed by **OK** left the download paused. **Back** restored focus and **Right → Resume** continued the same file at byte 11,141,120. In a separate check a corrupt Pi preference blocked chat. Cancel kept the recovery screen and a confirmed reset persisted across restart.
- **0.33.282-rc.3 → rc.4** — On the same API 31 ARM64 emulator, the test server interrupted a synthetic episode at 8 MiB and kept the next episode available at a low transfer rate. In rc.3 the next download occupied the only worker. In rc.4 that download waited while VLC was reading the interrupted file. The first moving frame appeared 38.1 seconds after the server recovered in rc.3 and 4.6 seconds after recovery in rc.4. Including the induced outage the picture stopped for 55.2 and 21.5 seconds respectively. Both runs kept the player process and the original document, resumed at byte 8,388,608 and produced the same SHA-256. These timings describe one trial per build.
- **0.33.282-rc.2** — On the API 31 ARM64 emulator, a series added to 282 and its download folder survived an in-place install. VLC · GOSTEX 3.7.2-gostex.3 played a three-minute synthetic MKV from the growing local file. A test server disconnected after 24 MiB. The worker resumed at byte 25,165,824 after 2.04 seconds. The file kept its inode across finalization and matched the source SHA-256. Across 45 sampled frames the video clock advanced through both the interruption and the rename. This run did not measure audio quality or playback on physical storage.
- **0.33.282-rc.1** — On an Android 12 / API 31 ARM64 AOSP emulator, the signed APK installed over public 282 and preserved the app UID and a favorite. The [D-pad test](../checks/check_launcher_remote.py) covered 20 checkpoints, including focus after dismissing a notice in an empty library and Back from both assistant setup paths. Separate checks covered hiding the active Media tab, changing the language and retaining the built-in torrent engine selection across a restart.
- **Direct OpenAI API** — Android 12 / API 31 ARM64 emulator. The local build was installed over 282. Synthetic responses exercised key storage, replacement, cancellation, confirmation and rejection, D-pad focus, app opening and playback controls with a test media session.
- **Pi through Termux** — With a fresh Termux 0.118.3 on the API 31 emulator, the tester enabled external commands in Termux and granted GOSTEX permission in Android. The rc.1 menu launched both installation steps for Node.js 26.15.1 with npm and Pi 1.12.0. Termux prompted for package confirmation. Offline, the catalog went from empty to showing models after entry of a synthetic API key in Pi. An earlier candidate also retained the selection across restart, switched providers and removed one while preserving another. See [Pi setup](../tools/pi/README.md) and the [local transport check](../checks/check_pi_agent.py).

### Checking playback during a server outage

Use an isolated emulator with VLC · GOSTEX and a synthetic two-episode series. Give each episode a visible timecode. Keep automatic next-episode playback, one episode of prefetch and transient retries enabled. The test server must log file IDs, byte ranges, validators and times against one monotonic clock.

1. Open the first episode from Media and confirm VLC is reading a growing local document. Keep the second episode available but slow enough to occupy the worker for longer than a retry interval.
2. Interrupt the first transfer after 8 MiB. Return HTTP 503 for that file until the picture has stopped advancing for at least 16 seconds. Restore the original content and validator.
3. Record when the server becomes available, when it serves the first missing byte and when the picture moves again. Check that the next episode did not take the worker during the interruption. Confirm the original player process, URI, episode, download ID and local file identity. Compare the finished SHA-256 with the source.
4. Separately check **OK** and **Back** from Downloads, then **Right → Pause**, **OK**, **Back** and **Right → Resume**. The paused dialog must leave the job idle. Confirm the next range begins at the saved offset and the same row regains focus.

## Coverage still needed

- Physical SHIELD testing of 0.33.282 and the local assistant builds, other TV models, USB disconnect and recovery, hardware remote and gamepad use, and sustained playback during downloads.
- Real provider sign-in and live model responses. The emulator checks used no paid requests.
- Device-specific combinations of Android System WebView, file picker, emulator, firmware and player. A successful import only confirms that GOSTEX found the game files.
