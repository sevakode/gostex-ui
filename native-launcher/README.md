# GOSTEX UI for Android TV

GOSTEX UI is a TV launcher for apps, a local game library, downloads, and web browsing. The Android application requires Android 9 or later. Public development builds are available for ARM64. See [Android compatibility and tested workflows](docs/compatibility.md).

## First launch with a remote

1. Download the Android ARM64 APK from [GitHub Releases](https://github.com/sevakode/gostex-ui/releases/latest). Open it in Android's installer and approve the installation source if prompted. Launch GOSTEX from Apps.
2. Move with the D-pad, press **OK** to select, and press **Back** to return one level. Hold **OK** on a game or app tile for more actions. Select the gear in the top bar to open **Settings** on the right.
3. Open **System → Initial setup** to choose a download folder and review apps and permissions. TVs without a compatible folder picker need one for external folders. In the local preview you can also use [GOSTEX storage](#downloads-and-video). If you see **Torrent engine for downloads** here, choose the built-in engine to skip external server setup. Access to other apps' media sessions is optional.
4. To make Home open GOSTEX, choose **Settings → System → Default launcher** and select GOSTEX on the Android screen. Some devices restrict the Home app choice.

## Games and storage

Choose **Library → ＋ Games**, select a system and pick a game file or folder in Android. For multi-file discs choose the folder containing all companion files. Open the game card and select Play. Install a compatible emulator and supply any required firmware separately. Adding a source leaves the original files in place.

If the Library tab is hidden, open **Settings → Media & library → Game library**. You can add games here or turn **Library tab** back on. To find new files on one drive, choose **Folders**, select the source and choose **Scan this folder again**. For lost access, reconnect the drive and choose **Restore folder access** for the same folder on the same drive.

In the local rc.11 candidate, a saved game stays in the library if the storage app reports that it is still loading or could not read the file. Reconnect the drive and choose **Settings → Media & library → Game library → Refresh game library**. If you leave GOSTEX while it checks a newly selected file, return to the same session to resume the check. GOSTEX keeps read access only after the check succeeds.

Cover selection and provider order are configurable. Some online providers require their own API key. A manual cover choice takes priority over automatic updates. For a custom image use PNG, JPEG or WebP up to 10 MiB, 32–8192 pixels per side and at most 33,554,432 pixels in total. GOSTEX limits managed cover storage to 128 MiB.

## Downloads and video

Open **Downloads** in the top bar. If the shortcut is hidden, enable **Settings → Home sections → Downloads icon**. The queue and its preferences are separate. For folder and resume options, open **Settings → Media & library → Downloads**.

**Local preview rc.30** — On a TV without a folder picker, select **Choose download folder → GOSTEX storage** in Initial setup and confirm **Use storage**. This uses space on the device. **Uninstalling GOSTEX or clearing its data deletes those files.** Choosing **Stop using** later leaves existing transfers and files in place. You can also approve storage for a single direct download without changing the default.

Under **Downloads → Completed**, press Down to select a file, then OK to open it. For files in GOSTEX storage, move right to the bin and confirm to delete the file. Cancel is selected first. For external folders the × action only removes the entry from this list.

**Local preview rc.39** — Completed video downloads from direct links also use the GOSTEX player picker. If you have a default player, the video opens there. Playback uses the verified local file and does not reopen the original link. With VLC · GOSTEX, stop partway through and reopen the same entry to continue or start from the beginning.

**Local preview rc.38** — If covers and downloads share a folder, disconnecting or changing the cover folder keeps access for the library, the default download folder and existing queue entries, including completed files saved to an earlier destination. If an older version already lost access, use **Restore folder access** on the affected download and select its original folder. To restore the default destination, open **System → Initial setup → Choose download folder** and select it again.

- **Direct file** — Choose **Add download link**, enter a URL and select **Check link**. Alternatively, choose **Browse the web**, select a file and review the download. If the site requires a session, use the same link in the browser and explicitly approve session use over HTTPS.
- **Torrent** — In **Settings → System → Services and app installers → Torrent engine for downloads**, choose **Built into GOSTEX** to use the bundled TorrServer (MatriX.151-gostex.1 in the 0.33.282 ARM64 release). **External TorrServe** is the initial selection and requires a separate app and server. The server status in **Services and app installers** checks only the external server. Builds without the bundled engine can omit the selector. Return to **Downloads** and choose **Add torrent file**. For a magnet, choose **Add via magnet link**, paste the link and select **Add magnet**. Select the files and destination. Existing jobs keep their original engine.
- **Playback and transfer controls** — Press **OK** on an active torrent video to watch the file being downloaded. If playback catches up with the download, the player may have to wait for more data. On a paused video, **OK** opens the preparation dialog and leaves the transfer paused. Move right to **Pause** or **Resume** to control the transfer. Manual pauses persist even when **Continue downloads when GOSTEX opens** is enabled. If folder access expires, reconnect the drive and restore access before resuming.

In **0.33.282-rc.14**, **Play** and **Save for offline** in Media use the selected torrent engine for standalone magnets and torrent files. A source linked from a server keeps its original engine. Open an episode’s download row to play that exact copy.

**Local preview rc.32** — In **Downloads**, open a torrent and choose **Add to media library → Create a media card** to save it offline as a library entry. The launcher suggests **Series** when it recognizes consecutive episodes in a listing of up to 256 files. Check the type before selecting **Add**. This saves a reference to the torrent. To keep the video itself, use **Save for offline**. You can also select a saved title, search the online catalog with the suggested title or use **Search** to edit the query first.

**Local preview rc.33** — For a series on External TorrServe, selecting a paused episode in Media opens **Resume download**. The next episode waits for confirmation before it joins the queue. If you change the download folder, Media can still use a finished manual download when it finds one matching, readable copy. The torrent listing must be available to identify the episode. You can also open the file from **Downloads → Completed**.

**Settings → Media & library → Video playback → Recover video** is on by default in the local preview. With VLC · GOSTEX 3.7.2-gostex.5 or later, the player can retry an unfinished download once if the picture freezes after a break in delivery while audio continues. It switches to software decoding near the last moving frame of the same file. A few seconds may repeat. Turn the option off to keep the original decoder. The choice is saved and included in a settings backup.

When **Choose player** lists **Update VLC · GOSTEX**, you can still select the installed player directly. Updating leaves the default player unchanged. The installer currently offers the published .3 player. Install the separate .8 APK supplied with the preview for recovery and the fix for episodes closing during the switch between videos. Return to playback settings to refresh the version hint. Your recovery preference stays selected.

**Local preview rc.45** — If a torrent video finishes downloading while you choose a player or install VLC, continue from the same window. GOSTEX keeps the original file open for up to 30 minutes while you choose the player and decide where to resume. If that time runs out, select the video again in **Downloads**.

**Local preview rc.46** — In **App catalog**, the main VLC row opens an installed player. To update it, choose the separate **Update VLC · GOSTEX** row. If the app was installed or removed while the catalog was open, check the refreshed row and press OK again. Cancelling the Android update leaves the installed player available.

**Local preview rc.44** — Select a title from Home or Media. If its only source is a TorrServer entry with saved videos, the launcher checks the server's cached list. When available, the list includes episodes you have yet to download. If the list is missing, GOSTEX offers saved videos for that title, torrent and server type. Confirm the episode even if there is only one. Press Back to see the source and its options.

GOSTEX keeps the episode order during playback. If the server goes away, the player can still advance to a saved episode. With only local records it advances automatically only when file numbers and episode numbers are consecutive within one season. The automatic playback setting still applies.

In local rc.41, **Settings → System → Initial setup → App catalog** shows the download percentage and the APK verification step. You can also follow VLC installation in the player chooser or under **Services and app installers**. Press OK on the active download to cancel. If Android is still waiting for permission and you return via Home, selecting the waiting app cancels its request. Finish or close the Android permission screen before starting another installation. Android asks for final confirmation. If the app has already been installed while GOSTEX was waiting or downloading, check its new status in the catalog before trying again.

If you prefer software decoding from the start, enable **Settings → Media & library → Video playback → Software decoding in VLC · GOSTEX** and reopen the unfinished episode. This option takes precedence over recovery and is off by default. Finished files and other players keep their usual decoding settings. Turn it off again if high-resolution video stutters.

Playback and picture-in-picture depend on Android and the chosen player. The optional Grafana screensaver needs access to the configured server.

## Updating and restoring

Open **Settings → Updates and diagnostics → Check now**. Choose **Download update** if needed, then **Install verified update**. If Android requests permission to install apps, grant it to GOSTEX, return and choose Install again. Confirm in Android. If the prompt was interrupted, reopen the update screen and repeat the install step. Keep the installed app and use a newer APK with the same signing certificate. See [updates and diagnostics](docs/updates.md) for channel and verification details.

| Goal | Steps |
| --- | --- |
| Move launcher preferences | **Settings → System → Settings backup → Export JSON**. On the other installation choose **Import JSON**, review and apply. |
| Copy games and selected settings | **Settings → Media & library → Game library → Portable library copy → Choose destination**. Keep the originals until you have verified the copy. Back up emulator saves separately and reinstall apps separately. |
| Restore a portable copy | Under **Portable library copy**, choose **Check a portable copy → Choose copy folder**. Select the copy, review conflicts and choose **Keep current** or **Use copy** for each group. Only **Restore library** and its confirmation apply the changes. Keep the copy drive connected because games remain in the selected folder. |

**Local preview rc.27.** On Android 10 or later, **Settings → System → Settings backup → Save to Downloads** creates a new JSON file in `Download/GOSTEX/` each time, even on TVs without a system file picker. **Restore latest backup** previews the most recent available copy saved there by this installation. Review the changes and choose **Apply** to confirm. To select a different file, use **Import JSON** on a device with a working system file picker.

Settings backups include your search engine and your choices about showing the Media tab, Downloads icon, battery level and Android games in the library. They also include autoplay after buffering, automatic playback of the next episode in VLC, restarting nearly finished videos and software decoding during downloads in VLC · GOSTEX.

In this preview, **Import JSON** shows which groups will change before you choose **Apply**. Settings missing from the file keep their current values. If the file contains invalid clock settings or a time zone the device does not support, GOSTEX rejects the entire import before making any changes.

Both exports can reveal personal choices such as hidden apps, their order and time zones. A portable copy also includes game files and selected artwork. Keep copies private and remove unwanted exports from the destination separately. See [what GOSTEX stores and shares](docs/privacy.md) for the contents of each export and the controls for network access.

## Optional assistant

In **Settings → GOSTEX assistant**, use **Connect AI** to choose a direct OpenAI API key or [Pi through Termux](tools/pi/README.md) (setup guide in Russian). The launcher also works without an account.

**Speak** shows the active recognizer. In ARM64 builds with the voice bundle, a configured Pi model (including ChatGPT) or direct API connection selects local multilingual Whisper. Audio stays on this device. Review a dictated question before sending its text. With no connection, GOSTEX opens Android voice input. The system recognizer can use online services. If Whisper fails, starting Android voice input takes a separate press and a new recording.

In the assistant's **Settings**, you can override automatic input, enable spoken replies with a local Android voice, change TV data access or hide the Home microphone. Android asks for microphone access the first time GOSTEX records speech itself.

Pi and Node.js run in a separate Termux app. GOSTEX supplies the TV menu and device controls. If Termux is missing, open **Subscriptions and API keys via Pi → Install Termux**. This downloads [Termux 0.118.3 from F-Droid](https://f-droid.org/en/packages/com.termux/) (114 MB). Android asks for confirmation. The installer checks the file size, SHA-256, package, version and signer. It skips existing installations. Keep Termux and its plugins [from the same source](https://github.com/termux/termux-app#installation). The QR code and guide are available for manual installation.

Pi needs the [Termux command service](https://github.com/termux/termux-app/wiki/RUN_COMMAND-Intent). [Google Play 2026.10.09](https://github.com/termux-play-store/termux-apps/blob/termux-app-googleplay.2026.10.09/termux-app/src/main/AndroidManifest.xml) lacks that service. GOSTEX checks for the service separately from the app. Back up your Termux files before switching distributions. **Connect AI → Direct OpenAI API** works without Termux and has separate API billing.

Choose **Open Termux**. Wait for a shell prompt, return to GOSTEX and choose **Continue to setup**. Starting with local rc.36, the wizard remembers this step across launcher restarts for the same Termux installation. Open an existing Termux installation once before setup. If you agree, grant GOSTEX the [Android permission to run Termux commands](https://github.com/termux/termux-app/wiki/RUN_COMMAND-Intent). Open **Set up Pi and sign in → Set up Pi in Termux → Command access in Termux**. If external commands already work, skip to **Check access**.

The setup command enables external commands for **all apps with that permission** and reloads Termux settings. The permission covers all of GOSTEX, including Remote auto-start if enabled.

**With a TV remote** (local rc.25 and later, Termux 0.118.3). Focus and keyboard behavior may vary on physical TVs.

1. Choose **Set up with remote**. Review the command and note the filename shown in the wizard.
2. Choose **Send file to Termux**. GOSTEX sends only the displayed command as text and a suggested name (`gx` plus six digits). Termux adds `.txt`. Compare the full name with the wizard. If it differs or already exists, cancel. Never overwrite or run another file.
3. In Termux, press **Back** to hide Gboard if visible, then **↓ → →**. Check that **Open directory** has focus and press **OK** to save. Saving the file does not run it.
4. Back in GOSTEX, choose **Open Termux**. At a new, empty prompt in `~/downloads`, use the on-screen keyboard to type `sh gxNNNNNN.txt` with your six digits, including the space and `.txt`. Check the name, hide Gboard with **Back** and press **OK** once to run it. The script contains no secrets and remains in `~/downloads`.

Local rc.23 and rc.24 used `sh gxNNNNNN` without `.txt`. Always use the exact filename shown in both the wizard and Termux.

**With a pointer** (also available on earlier builds). Review the command and choose **Copy command and open Termux**. At an empty prompt, hold the mouse button over terminal text and choose **Paste**. Check the line and press **Enter**, or hide Gboard with **Back** and press **OK** once.

After either method, wait for the prompt to return. In GOSTEX choose **Check access**. It runs only the local `true` command.

Choose **Check installation**. The launcher checks command access, the Node.js version, the npm executable, the Pi CLI file and the pinned SDKs. Follow the highlighted step. After each installation, wait for Termux to finish before checking again. After an interruption, first choose **Open Termux** in the wizard. Check whether a prompt is waiting for **OK** before retrying the installation. A successful check takes you to sign-in. You can also add an API key or choose a model for an existing account.

Pi checks the selected model locally. If Pi asks you to sign in again, press **OK** on **Set up Pi and sign in**. For providers that only support API keys in this menu, the wizard highlights **Add an API key**. Where both methods are available, choose the method used for your account. Check the highlighted provider before replacing its login. If only the model is unavailable, use **Pi · choose provider and model**. GOSTEX keeps the previous selection until a new one passes the local check.

With a direct OpenAI connection, saving a key, changing the model with a saved key or checking the connection sends OpenAI the API key and model ID, even before the first question. This check excludes chat messages.

Anyone with the remote can use a connected account. Charges may apply. One question can trigger up to four tool calls and five model requests. GOSTEX can send up to six earlier messages and resend the conversation with tool results, including playback and download control requests.

When you approve opening a screen, app, game or movie, GOSTEX ends the current exchange as soon as it submits the launch request. The confirmation is generated locally. You may still need to choose a player, an emulator or a permission in Android.

**TV data access** applies to both Pi and the direct API. Set it in the assistant’s Settings before or after connecting. The choice persists on this TV. Changing it clears the local conversation so earlier results stay out of the next question.

- **Ask each time** is the default. Each read shows the provider and the data requested. Cancel or Back stops the exchange before that read.
- **Chat only** sends the conversation without TV tools. The model cannot inspect the library, see download progress or control the TV through this chat.
- **Allow reads** lets the provider receive app, game, movie and download names, download sizes and progress, and the active player and playback state without another prompt. A search can return up to 12 matches per page, including game platforms or Android game labels.

Opening a screen, launching a game or app, and controlling transfers or playback always require confirmation on the TV. Declining a launch leaves any search results already sent with the provider.

Keep credentials out of chat. Clearing the chat removes local conversation history only. To switch from Pi to a saved direct OpenAI key, confirm the switch on the TV. That key is billed separately from a ChatGPT subscription. Disconnecting a local account does not revoke a provider key or cancel a subscription. To remove command access, revoke the Termux permission for GOSTEX in Android.

GOSTEX keeps the last four questions and answers in memory. Selecting the same model again keeps the chat. Leaving the assistant section or switching connections or models clears it. If you return to an open Pi chat after GOSTEX was in the background, you can still read the previous replies. Your next question starts a new conversation because the Pi account may have changed in Termux.

Settings exports and portable library copies exclude assistant credentials, chat history and the selected model. Sign in again on a new device.

Before handing over a TV, sign out of each Pi provider and check the result in Termux. Removing GOSTEX leaves the separate Termux profile intact. Disconnect any direct OpenAI key in GOSTEX and revoke command access in Android. Clearing Termux data also removes files for other Termux projects.

## Build

The Android app is in `app/`, with shared update code in `release-runtime/`. Use JDK 21, Gradle 9.8.2, and the Android SDK packages required by the project. There is no Gradle wrapper checked into this repository.

```sh
gradle -p native-launcher :app:assembleDebug :app:lintDebug
```

The basic build uses Android speech recognition. For the same local Whisper support as the ARM64 release workflow, install NDK 28.2.13676358 and CMake 3.31.6 from the Android SDK and run the following from the repository root. The preparation step verifies the source archive and multilingual model by SHA-256 before use.

```sh
voice_dir="$(mktemp -d)"
python3 native-launcher/tools/release/prepare_whisper.py --sdk "$ANDROID_HOME" \
  --work "$voice_dir/work" --bundle "$voice_dir/bundle"
gradle -p native-launcher "-Pgostex.whisperBundle=$voice_dir/bundle" :app:assembleDebug
```

Release builds require the intended signing configuration and release checks. Install a debug build over an existing installation only if its signing identity matches.

### Check navigation with a remote

Start the ARM64 candidate on a disposable English API 31 emulator at 1280×720 and 160 dpi. Use the default tabs, empty game and media collections, at least one launchable app and no Termux. Leave the launcher on Home. From the repository root, substitute the serial of that emulator below.

```sh
python3 native-launcher/checks/check_launcher_remote.py --serial emulator-5554
```

The script sends D-pad and Back events and checks focus, empty collections, downloads, initial setup and both assistant entry points. It opens the empty key field, tests **Back → Cancel**, reopens the field and exits without submitting.

- Add `--check-ime` on an Android TV emulator with the software keyboard enabled to check that it opens, closes and reopens.
- Add `--languages` to switch the app from English to Russian, Spanish and back to English. This option saves the app language on the test emulator. It checks that Android retains its locale and that closing the drawer restores focus to Settings.

See [device coverage](docs/compatibility.md) for the remaining checks.

## Scope and limitations

The built-in browser uses Android System WebView. Game and archive support varies by emulator and platform. Linux and Steam Deck development has its own [setup guide](docs/steam-deck.md).

The application source code is available under the [MIT License](../LICENSE). See [description credits](app/src/main/assets/DESCRIPTION-LICENSE.txt), the [artwork inventory](release/ARTWORK-REVIEW.md) and [bundled notices](release/README.md) for other material.
