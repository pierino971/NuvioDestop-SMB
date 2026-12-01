<div align="center">

  <img src="https://nuvio.tv/assets/nuvio-app-logo-wordmark.webp" alt="Nuvio" width="320" />

  <p>
    A free, open-source media app for Windows, macOS, and Linux.
    <br />
    Bring your own sources. Nuvio turns them into a library with artwork, ratings, subtitles, and your place saved on every screen.
  </p>

  [Website](https://nuvio.tv) · [GitHub releases](https://github.com/pierino971/NuvioDestop-SMB/releases/latest) · [Support Nuvio](https://nuvio.tv/support)

</div>

## ⚠️ Alpha Software - Slow Development - Testers Only

Nuvio Desktop is currently in alpha and is intended only for testers. It is under development and is not suitable for daily use.

Expect breaking changes with every update. Features, settings, stored data, and compatibility may change or stop working without notice. Do not rely on this build as your primary media app, and report any issues you encounter during testing.

## Get Nuvio (SMB Fork)

Download the latest build from [GitHub Releases](https://github.com/pierino971/NuvioDestop-SMB/releases/latest).

- Windows: MSI installer
- macOS: DMG installer
- Linux: DEB, RPM, Flatpak, or AppImage

## SMB Network Share Indexing & Built-in Tailscale (Desktop, Android, iOS/iPadOS)

This fork adds native SMB 2.0.2–3.1.1 library indexing, automatic LAN/share discovery, Library bulk actions (`Update all`, `Clean`, right-aligned `Sort`), and **client-only Built-in Tailscale (`tsnet`)** across Windows, macOS, Linux, Android, and iOS/iPadOS—with zero router port-forwarding and zero Apple developer fees (unsigned macOS `.dmg` & iOS/iPadOS `.ipa`).

### Features

- **Automatic LAN & Share Detection:** Scans your local network via mDNS (`_smb._tcp.local.`), NetBIOS `NBSTAT`, and TCP port `445`, and lists available shares via DCE/RPC `srvsvc` (or enter `smb://host` and tap **Continue**).
- **Direct SMB2/SMB3 & DFS support:** Connects via `smb://192.168.1.10/Media`, `cifs://...`, Windows UNC (`\\192.168.1.10\Media`), IPv6 (`smb://[host]:port/Share`), or `host/Share`, using NTLM or Guest/Anonymous authentication.
- **Built-in Client-Only Tailscale (`tsnet`):** Sign in to your own Tailscale account under **Settings → Media servers → Remote Access (Tailscale)** without installing a system VPN or exposing your home LAN. All local bridge/streaming sockets bind strictly to `127.0.0.1` with per-session token auth, never advertise routes, and never accept inbound connections. Online Tailscale peers appear automatically in **Add Server → SMB**.
- **Auto-Added to Saved & Library Controls:** Indexed SMB titles automatically sync to your device-local **Saved** library (configurable per share), alongside **Update all**, **Clean**, and per-tab **Sort** controls.
- **Kodi-compatible library scanning & TMDB enrichment:** Supports `.nfo` metadata, local artwork (`poster.jpg`, `fanart.jpg`, `clearlogo.png`), sidecar subtitles, incremental caching, and HTTP Range playback.

### Setup

1. Open **Settings → Media servers**.
2. *(Optional, for outside your LAN)* Under **Remote Access (Tailscale)**, tap **Connect with Tailscale** and approve sign-in in your browser.
3. Tap **Add Server → SMB**, pick an auto-detected LAN or Tailscale device and share (or enter `smb://192.168.1.10/Media`), configure folders, and tap **Connect & index**.
4. *(Free Apple install notes)* macOS `.dmg` and iOS/iPadOS `.ipa` builds are unsigned to avoid the Apple Developer Program fee: on macOS open once via **Right-click → Open** (or `xattr -cr /Applications/Nuvio.app`); on iPhone/iPad sideload the `.ipa` with AltStore, SideStore, or Sideloadly.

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
git clone https://github.com/pierino971/NuvioDestop-SMB.git
cd NuvioDestop-SMB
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
