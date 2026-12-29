# Your data in GOSTEX for Android TV

Open **Settings** in the right panel. Update checks, update downloads and local debug logs are on by default.

Starting with local rc.28, **System → About GOSTEX → Your data** gives a short offline overview. Its companion pages show the licenses and source notices in your installed app.

## Updates, diagnostics and apps

When the launcher becomes visible, it checks GitHub Releases if due (every six hours by default). It compares the signed feed with your version locally and downloads newer APKs. You approve installation. Change the feed or disable both automatic options in **Updates and diagnostics**.

Turn off **Debug mode** to stop recording events in the GOSTEX debug log. **Clear debug logs** deletes the local logs. Android keeps its own system logs separately. Clearing the GOSTEX logs leaves exported reports in place.

GOSTEX saves a [diagnostic ZIP](updates.md#diagnostic-report) only when you choose a destination. It includes the launcher version, Android API level, device manufacturer and model, technical events and a snapshot of thread stacks. It excludes Android system logs, settings backups and library files. GOSTEX does not upload reports automatically. Review the ZIP before sharing it.

When you choose a direct app install, GOSTEX contacts GitHub or, for Termux, F-Droid. Android asks for approval.

## Assistant and Remote

**System → GOSTEX assistant** is optional. Anyone with the remote can use a connected account and incur charges.

- **Direct OpenAI API** sends your key and model ID to OpenAI for verification before saving the encrypted key. **Disconnect** deletes the local key and chat. Revoke the key at OpenAI to invalidate it.
- **Pi** runs in a separate Termux app. The GOSTEX wizard helps install Termux, Node.js and Pi. Setup downloads packages from Termux repositories and npm. Sign in through Termux. Pi keeps its own credentials. Switching providers or resetting the Pi selection leaves accounts connected. Use **Set up Pi and sign in → Sign out of a provider** to remove a login from this TV.

The chosen provider receives your question and up to six previous messages. **TV data access** applies to both connections.

- **Chat only** disables TV tools.
- **Ask each time** (default) asks before each read.
- **Allow reads** lets the provider receive TV data automatically.

A read can share the player name and state, or up to 12 entries per request (app names with Android games marked, game titles and platforms, video titles, or download names, sizes and progress). TV controls require confirmation. Changing modes, closing the panel or choosing **Clear chat on TV** clears only local history.

Starting with local rc.25, [Set up with remote](../README.md#optional-assistant) sends only the displayed command as text and a suggested filename directly to Termux. GOSTEX grants no file URI access. Termux 0.118.3 adds `.txt` to `gx` plus six digits. Local rc.23 and rc.24 used no extension. Cancel if the full name differs from the wizard or already exists. Only run the file you just saved. It contains no secrets and stays in `~/downloads` until you delete it. The alternative copies the command to the Android clipboard.

Both methods require you to run the command yourself. It enables external commands for every app with Android’s Termux command permission and reloads the settings. Deleting the file leaves the setting in effect.

**System → Remote auto-start** can launch a separate Termux script at boot or launcher startup. It defaults to off on fresh installs. Disable it to prevent future starts. Revoking the Termux permission for GOSTEX in Android also affects Pi.

## Library, playback and downloads

Under **Media & library**, two cover options are on by default.

- **Automatically load media covers** can request a missing poster from `images.metahub.space` when a saved film appears on screen.
- **Downloads → Automatically find covers** can send a cleaned-up title to Cinemeta when you add a torrent file or magnet link. If you enable SteamGridDB and supply a key, it can receive the title too. Turn this off before adding a torrent to avoid the lookup. In local preview rc.28, turning it off during a lookup also stops subsequent searches. Services may already have received earlier requests.

Cinemeta receives film searches and title IDs for details and episodes. Stream requests send video type and ID to enabled add-ons.

In local preview rc.32, opening **Add to media library** prepares the proposed search title on this TV. **Create a media card** saves a local entry. Select **Search online catalog** to submit the proposed title or use **Search** to edit it first. The two automatic cover settings above apply separately.

Opening online game-cover search can send titles to SteamGridDB with your key. GOSTEX matches Libretro titles locally, then requests images from `thumbnails.libretro.com` by platform and filename. In **Game library → Game covers**, choose sources or save a blank key to remove it. Disabling SteamGridDB still allows Cinemeta torrent lookups if automatic torrent covers are on.

Checking a download link contacts its server before saving. Browser downloads can send session cookies to the same HTTPS origin. Resume after interruption is off by default under **Downloads**.

On TVs without a folder picker, local preview rc.30 offers **GOSTEX storage** after confirmation. Files stay in the app’s private storage. When you open a completed video, the [document provider](https://developer.android.com/guide/topics/providers/create-document-provider) grants the selected player read access to that file. The player can keep its own history. **Stop using** changes the destination for future downloads. To remove a stored file, select the bin next to it in **Downloads → Completed** and confirm. Clearing GOSTEX data or uninstalling the launcher deletes all files in this storage. Files in external folders stay where they are.

Magnets and torrent files go to the selected local TorrServer. Torrent transfers can expose your IP address to trackers and peers. Choose the external server (default) or bundled engine under **System → Services and app installers**.

## Browser and Grafana

Searches go to DuckDuckGo by default. Under **System**, choose the search engine or enable **Reopen last page** for new browser sessions. This requires **Save browser history**, which is on by default and stores up to 300 addresses, titles and visit times locally. Turning history off keeps earlier visits. **Clear history** removes visits and the address saved for reopening. Bookmarks, cookies and site logins remain.

Android can restore an existing browser window, including its page and unfinished address, even when history or reopening is off. To close the window, press **Back** through any previous pages until you return to GOSTEX. Sign out on the site to end a login.

The default screensaver uses local artwork. **Appearance → Grafana** loads your chosen page at the selected refresh interval. Dashboard discovery uses that server’s session cookies to request your organization and dashboard list.

## Copies you create

**System → Settings backup** saves selected preferences such as language, time zones and layout in JSON. It can include identifiers for hidden apps and their display order. Credentials, browsing history, bookmarks and cookies stay out of the JSON.

**Media & library → Game library → Portable library copy** adds game files, titles, covers, home sections and favorites. Cover credits can include the author and a source URL without query parameters or fragments. The copy excludes game saves and installed apps.

In **local preview rc.27** on Android 10 or later, **Save to Downloads** uses Android’s MediaStore to create a separate JSON file in `Download/GOSTEX/` each time. Anyone with access to shared Downloads may be able to read these copies. Delete unwanted files manually from that folder. **Restore latest backup** previews the latest available copy from this installation and waits for your confirmation.

Starting with rc.27, settings backups also include your search engine, visibility choices and video playback preferences. If a restore changes **Save browser history** or **Reopen last page**, GOSTEX forgets the address saved for automatic reopening. Earlier visits remain in your history.

Starting with rc.28, backups also include both automatic cover switches when explicitly saved. Before applying a JSON import, review each changed switch. Enabling it can allow poster requests or torrent title searches on the receiving TV. If a switch is missing from an older file, its current value stays in place. A SteamGridDB key already on that TV stays there.

Cloud storage may sync exported files. Delete reports, backups and partial copies at their destination. Clearing GOSTEX data on the TV leaves those files in place.
