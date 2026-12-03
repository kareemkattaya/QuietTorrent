# Quiet Torrent

A lightweight Android torrent downloader that runs quietly in the background.
Built with Kotlin, Jetpack Compose (Material 3) and [libtorrent4j](https://github.com/aldenml/libtorrent4j).

> Arabic / English interface · Light / Dark / System theme · Download queue · Asks where to save before each download

---

## Features

| Area | What it does |
|---|---|
| **Background** | Foreground service with a silent, low-priority notification. Stops itself when nothing is queued or downloading. |
| **Queue** | Choose how many torrents download at the same time (1 = one after another). Reorder: move to top / up / down. |
| **Save location** | Asks for a folder before each torrent is queued (or reuse the last folder from Settings). |
| **Per-torrent actions** | Tap a torrent: start / pause, force re-announce, force re-check, move in queue, add tracker URL, remove (keep or delete files). |
| **Adding** | Paste a magnet link, pick a `.torrent` file, or open any `magnet:` link from the browser. |
| **Speed** | Live download speed, peers, ETA, total speed. Download / upload speed limits. |
| **Network** | Optional "Wi-Fi only" mode. |
| **Resume** | Fast-resume data is saved while downloading, so the app does not re-check every file after a restart. |
| **UI** | Arabic and English (instant switch, RTL aware), light / dark / system theme, filters (All / Active / Completed), splash screen and logo. |
| **Permissions** | First launch explains and requests notifications + "All files access". |
| **Diagnostics** | Settings → Connection log: tracker answers, listen/DHT events, connection counters, previous app exits and last crash. |

---

## Requirements

- Android 11 (API 30) or newer, arm64 or arm (32-bit).
- "All files access" permission (needed so the engine can write into the folder you choose).
  Because of this permission the app is meant for sideloading (APK), not Google Play.

---

## Build the APK with GitHub Actions (no Android Studio needed)

The repository contains `.github/workflows/build.yml`. Every push to `main` builds a debug APK.

1. Push the project to GitHub.
2. Open the repository → **Actions** → latest **Build APK** run.
3. When it is green, download **QuietTorrent-debug-apk** from *Artifacts*, unzip, install `app-debug.apk`.

### Update workflow from a phone (Termux)

```bash
# one-time
pkg update -y && pkg install -y git unzip
termux-setup-storage
git config --global credential.helper store

# every update: unzip the new project over the old one, then push
cd ~
unzip -o "$(ls -t ~/storage/downloads/QuietTorrent*.zip | head -1)" -d ~
cd ~/QuietTorrent
git add . && git commit -m "update" && git push
```

- Username: your GitHub user name. Password: a **Personal access token** (classic) with `repo` + `workflow` scopes.
- If the push is rejected with *fetch first*: `git pull --rebase origin main && git push`.
- If you get *Could not resolve host*: toggle airplane mode / switch Wi-Fi ↔ mobile data and retry.

---

## Project structure

```
app/src/main/java/com/kareem/quiettorrent/
├── MainActivity.kt      # entry point, splash, navigation (list / settings / log)
├── ListScreen.kt        # torrent list, add flow, torrent actions, first-launch dialog
├── SettingsScreen.kt    # language, theme, queue, limits, permissions, diagnostics
├── LogScreen.kt         # connection log, previous exits, last crash
├── Ui.kt                # theme, translation helper t("en","ar"), permissions, formatting
├── Repo.kt              # shared state, settings, queue operations, persistence
├── TorrentService.kt    # foreground service: libtorrent session, queue, resume data, alerts
├── Bencode.kt           # reads tracker URLs from a .torrent file
└── App.kt               # saves the last crash stack trace
```

How it fits together:

- `Repo` holds everything the UI shows (`StateFlow`s) and is shared with the service (same process).
- `TorrentService` owns the libtorrent `SessionManager`. Every 1.5 s it applies speed limits and network policy,
  starts queued torrents (up to *Simultaneous downloads*), polls progress, saves resume data, and updates the notification.
- **Pause** removes the torrent from the session after saving its resume data (files stay on disk). **Start** queues it again.
- Torrents are added running and *not* auto-managed, because the app runs its own queue.

---

## Settings

| Setting | Notes |
|---|---|
| Language | العربية / English |
| Theme | Follow system / Light / Dark |
| Simultaneous downloads | 1–8. `1` = one after another |
| Wi-Fi only | Pauses the engine when the connection is metered |
| Ask where to save each time | Off = reuse the last folder |
| Compatible disk mode | Off by default = fast memory-mapped I/O with multi-threaded hashing. On = POSIX I/O (safest, much slower file checks). It switches on automatically after a native crash. Changing it restarts the engine. |
| Download / upload limit | Unlimited, 100 KB/s … 10 MB/s |
| Permissions | Storage (all files), notifications, battery optimization |
| Connection log | Diagnostics, see below |

---

## Troubleshooting

### Shows `0 peers` and "Looking for peers…"
Open **Settings → Connection log** and read the line `torrent ready: … trackers=…`, and the tracker lines under the torrent.

- **Private torrent without a tracker**: private torrents disable DHT and peer exchange, so peers only come from the tracker.
  Re-download the `.torrent` from the site while logged in, or tap the torrent → **Add tracker URL** and paste the announce URL.
  The announce URL contains your personal passkey: keep it secret.
- The log line `LISTEN_FAILED … enum_route … Operation not supported on transport endpoint` is harmless on Android.

### "Checking files…" is slow
- The first start of a torrent checks all existing data. After that, saved resume data makes later starts fast.
- Compatible (POSIX) disk mode is single-threaded and slower for checking large files. Turn it off in Settings for a faster check if the app is stable on your phone.
- Hybrid v1/v2 torrents are hashed twice, so big ones take longer.
- The percentage shown while checking is the *check* progress, not the download progress.

### The app crashes or closes
Open **Settings → Connection log → Previous app exits**. It shows why the last process ended
(`CRASH`, `CRASH_NATIVE`, `LOW_MEMORY`, …) and the stack trace of the last Java crash.
Keep **Compatible disk mode** on if native crashes appear.

### Download restarts from the beginning
That is the full file check after a restart without resume data (see above). Resume data is saved every ~30 s while
downloading and when you pause. Look for `resuming from saved state` in the log.

### Nothing downloads in the background
Allow notifications, and exempt the app from battery optimization (Settings → Battery optimization → Open).

---

## Customize

- **Logo / icon**: PNGs in `app/src/main/res/drawable-nodpi/` (`ic_launcher_foreground.png`, `ic_launcher_mono.png`, `splash_icon.png`, `ic_logo.png`), color `ic_launcher_background` in `values/colors.xml`.
- **Splash**: `values/themes.xml` (`Theme.App.Starting`), colors `splash_bg` (light) and `values-night/colors.xml` (dark).
- **Public trackers added to magnet links**: `PUBLIC_TRACKERS` in `Repo.kt`.
- **Engine options** (connections, upload cap, …): the `SettingsPack` in `TorrentService.run()`.
- **Library version**: `app/build.gradle.kts` (`val jlt = "2.1.0-38"`).

---

## Notes

- Use it only for content you are allowed to download.
- The APK built by the workflow is signed with the debug key. For a release build, add your own signing config.
- Tested by building against the real libtorrent4j sources; behaviour on every device is not guaranteed.
