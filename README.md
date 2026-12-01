# Quiet Torrent
Open this folder in Android Studio (Ladybug or newer) -> Sync -> Run on a device (arm64 / arm).
- minSdk 30. First launch: allow notifications, "All files access", and (optional) battery exemption.
- Sequential mode toggle + Wi-Fi only toggle on the main screen.
- Every torrent asks for a save folder before it is queued.
- Tune in TorrentService.kt: connectionsLimit, uploadRateLimit.
