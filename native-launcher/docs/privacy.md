# Your data in GOSTEX for Android TV

Open **Settings** in the right panel. Update checks, update downloads and local debug logs are on by default.

## Updates, diagnostics and apps

When the launcher becomes visible, it checks GitHub Releases if due (every six hours by default). It compares the signed feed with your version locally and downloads newer APKs. You approve installation. Change the feed or disable both automatic options in **Updates and diagnostics**.

Turn off **Debug mode** to stop recording technical events and errors. **Clear debug logs** removes existing logs. Review [diagnostic ZIPs](updates.md#diagnostic-report) before sharing. They include your device model.

When you choose a direct app install, GOSTEX contacts GitHub or, for Termux, F-Droid. Android asks for approval.

## Assistant and Remote

**System → GOSTEX assistant** is optional. Anyone with the remote can use a connected account and incur charges.

- **Direct OpenAI API** sends your key and model ID to OpenAI for verification before saving the encrypted key. **Disconnect** deletes the local key and chat. Revoke the key at OpenAI to invalidate it.
- **Pi** setup downloads packages from Termux repositories and npm. Sign in through Termux. Pi keeps its own credentials. Switching providers or resetting the Pi selection leaves accounts connected. Use **Set up Pi and sign in → Sign out of a provider** to remove a login from this TV.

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

- **Automatically load media covers** fetches the poster URL when a saved film appears.
- **Downloads → Automatically find covers** sends a cleaned-up torrent title to Cinemeta when you add a torrent, and to SteamGridDB if enabled with a key.

Cinemeta receives film searches and title IDs for details and episodes. Stream requests send video type and ID to enabled add-ons.

Opening online game-cover search can send titles to SteamGridDB with your key. Libretro matches locally and requests images by platform and filename. In **Game library → Game covers**, choose sources or save a blank key to remove it.

Checking a download link contacts its server before saving. Browser downloads can send session cookies to the same HTTPS origin. Resume after interruption is off by default under **Downloads**.

Magnets and torrent files go to the selected local TorrServer. Torrent transfers can expose your IP address to trackers and peers. Choose the external server (default) or bundled engine under **System → Services and app installers**.

## Browser and Grafana

Searches go to DuckDuckGo by default. Under **System**, choose the search engine or enable reopening the last page. **Save browser history** is on by default and stores up to 300 addresses, titles and visit times locally. Turning it off keeps earlier visits. **Clear history** removes visits, leaving bookmarks and site sessions intact.

The default screensaver uses local artwork. **Appearance → Grafana** loads your chosen page at the selected refresh interval. Dashboard discovery uses that server’s session cookies to request your organization and dashboard list.

## Copies you create

**System → Settings backup** saves selected preferences such as language, time zones and layout in JSON. It excludes credentials, browser history and cookies. **Media & library → Game library → Portable library copy** adds game files, covers, home sections and favorites. It excludes game saves and installed apps.

In **local preview rc.27** on Android 10 or later, **Save to Downloads** uses Android’s MediaStore to create a separate JSON file in `Download/GOSTEX/` each time. Anyone with access to shared Downloads may be able to read these copies. Delete unwanted files manually from that folder. **Restore latest backup** previews the latest available copy from this installation and waits for your confirmation.

Settings backups in this preview also include your search engine, visibility choices and video playback preferences. Review the affected groups before applying a JSON import. If the import turns off **Save browser history** or **Reopen last page**, GOSTEX forgets the address saved for automatic reopening. Earlier visits remain in your history.

Cloud storage may sync exported files. Delete reports, backups and partial copies at their destination. Clearing GOSTEX data on the TV leaves those files in place.
