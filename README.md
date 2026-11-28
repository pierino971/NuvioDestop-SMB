<div align="center">

  <img src="https://nuvio.tv/assets/nuvio-app-logo-wordmark.webp" alt="Nuvio" width="320" />

  <p>
    A free, open-source media app for Windows, macOS, and Linux.
    <br />
    Bring your own sources. Nuvio turns them into a library with artwork, ratings, subtitles, and your place saved on every screen.
  </p>

  [Website](https://nuvio.tv) · [GitHub releases](https://github.com/NuvioMedia/NuvioDesktop/releases/latest) · [Support Nuvio](https://nuvio.tv/support)

</div>

## ⚠️ Alpha Software - Slow Development - Testers Only

Nuvio Desktop is currently in alpha and is intended only for testers. It is under development and is not suitable for daily use.

Expect breaking changes with every update. Features, settings, stored data, and compatibility may change or stop working without notice. Do not rely on this build as your primary media app, and report any issues you encounter during testing.

## Get Nuvio Desktop

Download the latest build from [GitHub Releases](https://github.com/NuvioMedia/NuvioDesktop/releases/latest).

- Windows: MSI installer
- macOS: DMG installer
- Linux: DEB, RPM, Flatpak, or AppImage

## SMB Network Share Indexing (Desktop & Android)

This fork adds native SMB 2.0.2–3.1.1 library indexing and direct playback on Windows, macOS, Linux, and Android, so you can index NAS/Samba folders directly in Nuvio without Kodi or an external server bridge.

### Features

- **Direct SMB2/SMB3 & DFS support:** Connects via `smb://192.168.1.10/Media`, `cifs://...`, Windows UNC (`\\192.168.1.10\Media`), IPv6 (`smb://[host]:port/Share`), or `host/Share`, using NTLM (with optional domain/workgroup) or Guest/Anonymous authentication.
- **Kodi-compatible library scanning:** Recursively indexes movies and TV shows with support for Kodi `.nfo` metadata (`movie.nfo`, `tvshow.nfo`, per-file `.nfo`, plain-URL `.nfo`), local artwork (`poster.jpg`, `fanart.jpg`, `clearlogo.png`, or per-file `-poster`/`-fanart`/`-clearlogo`), inline `{tmdb-...}` / `{tvdb-...}` / `tt...` IDs, multi-version movies, and multi-episode TV files (`S01E01-E02`, `1x02`, `Season XX`, `Specials`, anime, and date-based naming).
- **Sidecar subtitles:** Automatically matches sibling subtitles and `Subs/` / `Subtitles/` folders (including language tags like `en`, `pt-br`, `zh-tw`, `forced`, and `sdh`).
- **TMDB enrichment & offline mode:** Fetches artwork, descriptions, cast, and episode details from TMDB when an API key is configured, and falls back cleanly to `.nfo` + local artwork + filename metadata when offline.
- **Incremental caching & loopback streaming:** Persists per-connection indexes locally on disk for fast startup and incremental re-indexing, and streams video/subtitles/artwork through a local `127.0.0.1` HTTP Range proxy for direct playback and seeking.
- **Device-local credentials:** SMB connections and credentials remain strictly on-device and are excluded from Nuvio cloud account sync.

### Setup

1. Open **Settings → Media servers → Add Server → SMB**.
2. Enter your share address (e.g., `smb://192.168.1.10/Media`) and optional display name, username, password, and domain/workgroup (leave username and password blank for Guest access).
3. Select the folders to index (use **Browse** / **Up** to pick nested subfolders), set each folder's content type (`Auto`, `Movies`, or `TV Shows`), and click **Connect & index**.
4. Use **Re-index library** on the server's settings page anytime you add or remove files on the share.

Example Kodi-style share layout:

```text
Media/
├── Movies/
│   └── The Matrix (1999)/
│       ├── The.Matrix.1999.2160p.REMUX.mkv
│       ├── The.Matrix.1999.2160p.REMUX.en.srt
│       ├── movie.nfo
│       └── poster.jpg
└── TV Shows/
    └── Breaking Bad (2008)/
        ├── tvshow.nfo
        └── Season 01/
            └── Breaking.Bad.S01E01-E02.mkv
```

## Build from source

```bash
git clone https://github.com/NuvioMedia/NuvioDesktop.git
cd NuvioDesktop
```

### Run the app

```bash
./gradlew :composeApp:run
```

On Windows PowerShell:

```powershell
.\gradlew.bat :composeApp:run
```

### Package the app

Build a release package for the current host:

```bash
./gradlew :composeApp:packageReleaseDistributionForCurrentOS
```

For platform-specific packaging:

Windows PowerShell:

```powershell
.\gradlew.bat :composeApp:packageReleaseMsi --rerun-tasks
```

macOS:

```bash
./scripts/build-macos-release-dmgs.sh --package-only
```

Linux:

```bash
./gradlew :composeApp:packageReleaseDeb
```

The shared app is built with Kotlin Multiplatform and Compose Multiplatform.

## License

[GNU General Public License v3.0](./LICENSE)
