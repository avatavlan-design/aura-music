# Aura Music

Aura Music is an offline, gapless Android music player by anmon.org, developed by weyllk. Built with Jetpack Compose and AndroidX Media3 ExoPlayer, it provides sample-accurate zero-delay track transitions, cached local folder and MediaStore scanning, embedded ID3/Vorbis tag and artwork extraction, listening statistics, multi-disc album sorting, Bluetooth/call-aware playback recovery, home screen widgets, and lock-screen media controls.

> **New to the codebase or looking to contribute?** Read [DEVELOPER_README.md](DEVELOPER_README.md) for a full architecture walkthrough, file-by-file layout, persistence map, performance invariants, and contribution guidelines.

---

## What the App Does

- **Sample-Accurate Gapless Playback**: Loads the entire active queue into Media3 ExoPlayer with tuned pre-buffering (15s–60s) and local wake-lock support so track transitions within an album happen seamlessly with 0ms delay, even with the screen off.
- **Universal Offline Audio Support**: Plays local audio files directly from device storage without requiring network access or cloud services. Supported formats include MP3, FLAC (including 24-bit/96kHz), AAC, WAV, OGG, Opus, M4A, ALAC, and AIFF.
- **Smart Library Caching & SAF Folder Management**:
  - Scans device MediaStore volumes and user-selected Storage Access Framework (SAF) folders on internal storage or SD cards.
  - Persists discovered tracks and extracted tags to disk with an order-independent storage fingerprint so cold launches open instantly and only rescan when files or folders actually change.
  - Includes four built-in synthesized demo tracks when the library is empty, which are automatically hidden and deleted from disk (~9 MB freed) as soon as real music is scanned.
- **Multi-Disc Album Sorting**: Parses disc and track numbers from MediaStore columns, ID3/Vorbis tags, disc subfolders (`Disc 1`, `CD2`), and filenames (`2-01`) so multi-disc albums play in true disc-then-track order.
- **Embedded Artwork & Procedural Covers**: Downsamples embedded album art off the UI thread into a byte-bounded, album-keyed LRU cache (`THUMB` and `LARGE` buckets) to keep RAM usage low, falling back to deterministic procedural vinyl artwork when no cover art is embedded.
- **Smart Bluetooth & Call Interruption Handling**:
  - Automatically pauses and resumes reliably across phone calls, third-party VoIP calls (such as Snapchat), and car Bluetooth head-unit disconnects/reconnects.
  - Tracks output provenance so if Bluetooth disconnects during an ongoing call, playback stays safely paused when the call ends instead of playing out of the phone speakers.
- **Listening Stats & Analytics**: Built-in `Stats` tab tracking total listening time (`Xh Ym Zs`), total plays, and ranked leaderboards for Songs, Artists, Albums, and Genres—styled dynamically to match the active theme.
- **Smooth Browsing & Fast Scrolling**:
  - Tabs for **Songs**, **Albums**, **Artists**, **Playlists**, **Favorites**, **Folders**, and **Stats**.
  - Remembers scroll positions when navigating into an album or artist and pressing back.
  - Right-edge alphabetical fast scroller with an interactive letter popup bubble.
  - Swipe right on any song to queue it next; swipe left to add it to a playlist.
- **Persistent Mini-Player & Full Now Playing Screen**:
  - Compact bottom mini-player with static artwork, isolated progress bar, track info, and quick playback controls.
  - Expandable full-screen Now Playing sheet featuring the continuous spinning vinyl animation (when playing), audio format badges, scrubbable timeline, live Up Next queue management, shuffle, and repeat modes.
- **Home Screen Widgets**:
  - **Large (4x2)**: Album art, track title, artist, genre badge, and playback controls.
  - **Medium (4x1 & 3x1)**: Album art, track title, artist name, and controls.
  - **Small (2x1)**: Compact card with album art and play/pause toggle.
  - **Tiny (1x1)**: Dedicated dynamic play/pause button.
- **Lock Screen & Notification Controls**: Foreground `MediaPlaybackService` with `MediaSessionCompat` integrating with Android's Quick Settings media player, Bluetooth AVRCP controls, and lock-screen controls.
- **8 Switchable Color Themes** (persisted across sessions):
  - **Green & Black** *(Default)*
  - **Orange & Black**
  - **Pink & Light Blue**
  - **Red & White**
  - **Midnight Gold**
  - **Cyber Cyan**
  - **Obsidian Purple**
  - **Clean Light**
- **M3U / M3U8 Playlist Import & Discovery**: Automatically discovers local `.m3u`/`.m3u8` playlists and lets users import playlist files from device storage.

---

## How to Build

### Prerequisites

- **JDK**: Java Development Kit 17 or higher
- **Android SDK**: Android 16 (API Level 36), `minSdk = 24`
- **Build System**: Gradle (AGP 9.1.1, Kotlin 2.2.10)

### Build & Test Instructions

1. **Clone the repository**:
   ```bash
   git clone <repository-url>
   cd <project-directory>
   ```

2. **Run Unit & Robolectric Tests**:
   ```bash
   gradle :app:testDebugUnitTest
   ```

3. **Build the Debug APK**:
   ```bash
   gradle assembleDebug
   ```
   Output: `app/build/outputs/apk/debug/app-debug.apk`

4. **Build the Release APK**:
   ```bash
   gradle assembleRelease
   ```
   Output: `app/build/outputs/apk/release/app-release.apk` (or unsigned if release signing environment variables are not set).
