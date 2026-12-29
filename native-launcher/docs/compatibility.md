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

- **0.33.282-rc.1** — On an Android 12 / API 31 ARM64 AOSP emulator, the signed APK installed over public 282 and preserved the app UID and a favorite. The [D-pad test](../checks/check_launcher_remote.py) covered 20 checkpoints, including focus after dismissing a notice in an empty library and Back from both assistant setup paths. Separate checks covered hiding the active Media tab, changing the language and retaining the built-in torrent engine selection across a restart.
- **Direct OpenAI API** — Android 12 / API 31 ARM64 emulator. The local build was installed over 282. Synthetic responses exercised key storage, replacement, cancellation, confirmation and rejection, D-pad focus, app opening and playback controls with a test media session.
- **Pi through Termux** — With a fresh Termux 0.118.3 on the API 31 emulator, the tester enabled external commands in Termux and granted GOSTEX permission in Android. The rc.1 menu launched both installation steps for Node.js 26.15.1 with npm and Pi 1.12.0. Termux prompted for package confirmation. Offline, the catalog went from empty to showing models after entry of a synthetic API key in Pi. An earlier candidate also retained the selection across restart, switched providers and removed one while preserving another. See [Pi setup](../tools/pi/README.md) and the [local transport check](../checks/check_pi_agent.py).

## Coverage still needed

- Physical SHIELD testing of 0.33.282 and the local assistant builds, other TV models, USB disconnect and recovery, hardware remote and gamepad use, and sustained playback during downloads.
- Real provider sign-in and live model responses. The emulator checks used no paid requests.
- Device-specific combinations of Android System WebView, file picker, emulator, firmware and player. A successful import only confirms that GOSTEX found the game files.
