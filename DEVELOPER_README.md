# Aura Music — Developer & Contributor Guide

This guide explains how **Aura Music** (`org.anmon`) works under the hood, how the codebase is organized, why key architectural and performance decisions exist, and how to contribute safely while following the project's established conventions.

For a user-facing feature summary and quick build commands, see [README.md](README.md).

---

## 1. High-Level Architecture

Aura Music is a **100% offline, single-module Android application** built with **Kotlin**, **Jetpack Compose (Material 3)**, **Coroutines / StateFlow**, and **AndroidX Media3 ExoPlayer**. There is no cloud backend, no network client, and no external database dependency—persistence uses atomic internal JSON files and `SharedPreferences`.

### Architectural Pattern: MVVM + Process-Level Singletons

Because audio playback, lock-screen controls, and home-screen widgets must outlive `MainActivity`, the core domain managers live as **process-level singletons** anchored to `applicationContext`:

```
┌─────────────────────────────────────────────────────────────────────────┐
│                             UI Layer (Compose)                          │
│  MainActivity ─► MainViewModel ─► MainScreen ─► Library Screens / Sheet │
└───────────────────────┬──────────────────────────┬──────────────────────┘
                        │ observes StateFlows      │ sends user intents
        ┌───────────────▼──────────────┐  ┌────────▼──────────────────────┐
        │   MusicRepositoryProvider    │  │    PlaybackManagerProvider    │
        │       MusicRepository        │  │        PlaybackManager        │
        │  - tracks, albums, artists   │  │  - ExoPlayer (gapless queue)  │
        │  - playlists, folders, favs  │  │  - playbackState (structural) │
        │  - atomic disk cache & scan  │  │  - playbackPositionMs (ticks) │
        └───────────────┬──────────────┘  └────────┬───────────┬──────────┘
                        │                          │           │
        ┌───────────────▼──────────────┐  ┌────────▼───────┐ ┌─▼────────────────────┐
        │  Scanners & Cache Helpers    │  │ MediaPlayback  │ │ ListeningStatsManager│
        │  - MediaStoreScanner         │  │ Service        │ │ (singleton)          │
        │  - SafFolderScanner          │  │ - MediaSession │ │ - play counts & time │
        │  - StorageFingerprintCalc    │  │ - Notification │ └──────────────────────┘
        │  - LibraryCacheStore         │  │ - WidgetUpdater│
        │  - TrackMetadataParser       │  └────────────────┘
        └──────────────────────────────┘
```

### Core Design Principles

1. **Never compromise gapless playback**: Every track in the active album/playlist is queued into ExoPlayer's native timeline at once.
2. **Offline-first & instant cold start**: Cached library tracks and the last playback session hydrate synchronously on app launch before background verification runs.
3. **Battery, RAM, and IPC discipline**: High-frequency playback position ticks are isolated from structural UI state, Binder IPC is deduplicated, artwork is downsampled off-thread, and background work is gated cleanly.
4. **Pure Kotlin / Robolectric testability**: Core logic (multi-disc sorting, deduplication, caching, fingerprinting, Bluetooth interruption rules, artwork downsampling, listening stats) is testable on the local JVM without an emulator.

---

## 2. Codebase Layout

All application Kotlin code lives under `app/src/main/java/org/anmon/` (the Gradle `namespace` is `org.anmon`; the installable `applicationId` is `com.aistudio.auramusic.kpxmjq`).

### Root Entry Point
| File | Responsibility |
|---|---|
| `MainActivity.kt` | Single-activity Compose host with `enableEdgeToEdge()`, runtime permission requests (`READ_MEDIA_AUDIO` / `READ_EXTERNAL_STORAGE`, `POST_NOTIFICATIONS`), `MediaPlaybackService` startup, and lifecycle hooks (`onStart`/`onResume` toggle foreground tick rate; `onStop` flushes playback session, listening stats, and library cache synchronously). |

### `model/` — Immutable Domain Models
| File | Responsibility |
|---|---|
| `MusicModels.kt` | Pure Kotlin data classes and enums: `Track`, `Album`, `Artist`, `Playlist`, `LibraryTab`, `RepeatMode`. Contains derived helpers like formatted duration and audio quality badges. |

### `data/` — Library Scanning, Caching, Artwork & Stats
| File | Responsibility |
|---|---|
| `MusicRepositoryProvider.kt` | Process-level singleton provider for `MusicRepository`. |
| `MusicRepository.kt` | Public facade exposing `tracks`, `albums`, `artists`, `playlists`, `favoriteTracks`, `includedFolders`, and `isScanning` `StateFlow`s. Coordinates cache hydration, fingerprint verification, serialized scans (`Mutex`), conditional sample audio cleanup, and playlist/favorite mutations. |
| `MediaStoreScanner.kt` | Queries all external Android `MediaStore.Audio` volumes (internal + SD card) with OEM-safe column projection fallbacks across API 24–36. |
| `SafFolderScanner.kt` | Traverses user-selected SAF/local folders via a 4-strategy fallback chain (`DocumentsContract` tree query → `DocumentFile` → `java.io.File` → `MediaStore` path prefix) and runs two-phase indexing (instant Phase 1 + bounded 4-worker `MediaMetadataRetriever` Phase 2). |
| `StorageFingerprintCalculator.kt` | Computes deterministic, order-independent storage signatures using SplitMix64 commutative XOR + SUM aggregation over MediaStore rows and included folders so unchanged libraries skip full rescans. |
| `LibraryCacheStore.kt` | Atomic temp-file-and-rename JSON persistence for `aura_library_cache_v1.json` and `aura_tag_cache_v1.json`. |
| `TrackJsonCodec.kt` | Canonical `Track` JSON serializer/deserializer shared by `LibraryCacheStore` and `PlaybackSessionStore` so fields never drift. |
| `TrackMetadataParser.kt` | Pure helpers for audio MIME/extension detection, system sound filtering, SAF URI/path resolution, SAF-safe track deduplication (`isSameTrack` never treats `null == null` file paths as equal), filename cleanup, multi-disc/track parsing, and `sortAlbumTracks()`. |
| `M3uParser.kt` | Parses `#EXTM3U` / `#EXTINF` playlist files and matches entries against discovered library tracks. |
| `M3uPlaylistCoordinator.kt` | Discovers `.m3u` / `.m3u8` playlists across internal storage, MediaStore, SAF folders, and public Music directories, and handles user M3U imports. |
| `SampleAudioGenerator.kt` | Synthesizes 4 fallback WAV demo tracks into `filesDir/sample_music/` *only* when the real library is empty, and exposes `deleteSampleTracksIfPresent()` to reclaim ~9 MB once real user music exists. |
| `ArtworkCache.kt` | Memory-bounded byte-tracked `LruCache` (`min(maxHeap / 8, 24 MB)`) with `THUMB` (160px) and `LARGE` (600px) buckets, album-level key deduplication, 2-pass `BitmapFactory` `inSampleSize` + `RGB_565` downsampling, hardware-to-software thumbnail conversion, and a bounded `LruCache<String, Boolean>(512)` negative cache. |
| `ProceduralArtworkRenderer.kt` | Shared rounded-square monogram bitmap renderer and rounded-corner clipper used by `MediaNotificationManager` and `WidgetUpdater`. |
| `ListeningStatsManager.kt` | Singleton tracking play counts and listening duration across Songs, Artists, Albums, and Genres. Throttles UI leaderboard sorting to 1Hz and batches periodic disk writes onto `Dispatchers.IO` every 30 seconds, flushing immediately on track changes, pause, and `onStop()`. |

### `playback/` — Gapless Engine, Interruptions & System Media Integration
| File | Responsibility |
|---|---|
| `PlaybackState.kt` | Immutable structural playback state (`currentTrack`, `isPlaying`, `queue`, `currentIndex`, `durationMs`, `currentPositionMs`, `isShuffleEnabled`, `repeatMode`, `isPreloaded`). |
| `PlaybackManagerProvider.kt` | Process-level singleton exposing both structural `playbackState` and high-frequency `playbackPositionMs` `StateFlow`s. |
| `PlaybackManager.kt` | Core Media3 `ExoPlayer` wrapper configured for gapless playback (`DefaultLoadControl` 15s–60s buffer, `C.WAKE_MODE_LOCAL`). Manages queue mutations, adaptive 250ms/1000ms progress ticks, 10s lightweight position checkpoints, and session restoration. |
| `PlaybackSessionStore.kt` | Splits heavy queue JSON persistence (only on queue/shuffle/repeat changes) from lightweight 2-primitive position checkpoints (`current_index`, `current_position_ms`). |
| `AudioInterruptionController.kt` | Tracks external audio output provenance (Bluetooth A2DP/BLE, USB/wired headsets), listens to `AudioDeviceCallback` and `ACTION_AUDIO_BECOMING_NOISY`, holds bounded partial wake locks during recovery, and enforces the Bluetooth-loss call safety guard. |
| `MediaPlaybackService.kt` | Foreground Android `Service` hosting `MediaSessionCompat`, lock-screen metadata, and hardware/Bluetooth media button callbacks. Uses `ServiceSyncSignature(trackId, isPlaying)` so notifications and widgets never rebuild on position-only ticks. |
| `MediaNotificationManager.kt` | Builds and posts the persistent `MediaStyle` playback notification with downsampled `LARGE` artwork or procedural fallback. |

### `ui/` — Jetpack Compose Interface
| File | Responsibility |
|---|---|
| `ui/MainViewModel.kt` | Bridges `MusicRepository`, `PlaybackManager`, `ListeningStatsManager`, theme preferences, tab selection, search filtering, and snackbar feedback. |
| `ui/MainScreen.kt` | Top-level `Scaffold` with `CategoryTopBar`, tab switching (`when (selectedTab)`), hoisted `rememberSaveable` scroll states, layered `BackHandler` logic, `PersistentMiniPlayer`, and `NowPlayingModalSheet`. |
| `ui/theme/AppTheme.kt` | Defines the 8 `AppTheme` entries and `AppTheme.DEFAULT` (`EMERALD_BLACK` / "Green & Black"). |
| `ui/theme/Theme.kt` | Material 3 `ColorScheme` definitions for every `AppTheme` and the `AuraMusicTheme` composable. |
| `ui/theme/Color.kt` & `Type.kt` | Shared color tokens and typography scale. |
| `ui/components/AlbumArtwork.kt` | Synchronous cache check + off-thread `ArtworkCache` decode + procedural vinyl fallback. Runs 60fps rotation *only* when `isRotatingVinyl && isPlaying` (fullscreen Now Playing only). |
| `ui/components/MiniPlayer.kt` | Bottom playback bar with static 46dp artwork and an isolated `MiniPlayerProgressBar` composable that collects `playbackPositionMs`. |
| `ui/components/NowPlayingSheet.kt` | Full-screen modal playback sheet with rotating vinyl artwork, isolated `NowPlayingScrubber`, audio quality badges, and interactive Up Next queue sheet. |
| `ui/components/AlphabetFastScroller.kt` | Reusable right-edge vertical drag fast scroller with floating alphabet bubble for both `LazyListState` and `LazyGridState`. |
| `ui/components/CategoryTopBar.kt` | Scrollable tab bar, live search input, theme cycler button, and manual rescan trigger. |
| `ui/components/SwipeToQueueItem.kt` | Reusable song row supporting swipe-right (Add to Queue) and swipe-left (Add to Playlist). |
| `ui/screens/SongsScreen.kt` | Alphabetically browsable track list with Play All / Shuffle All header and fast scroller. |
| `ui/screens/AlbumsScreen.kt` | 2-column album grid + inline album detail view with multi-disc headers (`Disc 1`, `Disc 2`), `BackHandler`, and preserved grid scroll position. |
| `ui/screens/ArtistsScreen.kt` | Artist list + inline artist detail view with `BackHandler` and preserved scroll position. |
| `ui/screens/PlaylistsScreen.kt` | User playlists + discovered/imported M3U playlists + create/import/delete controls. |
| `ui/screens/FavoritesScreen.kt` | Favorited tracks list with preserved scroll state. |
| `ui/screens/FoldersScreen.kt` | SAF folder picker (`OpenDocumentTree` with persistent URI permissions), folder management, and per-folder track browsing. |
| `ui/screens/StatsScreen.kt` | Listening stats tab coordinator, category filter chips, and reset dialog. |
| `ui/screens/StatsOverviewCards.kt` | Hero total listening duration card (`Xh Ym Zs`), quick KPI summary row, and empty-state illustration. |
| `ui/screens/StatsLeaderboardSection.kt` | Ranked Song/Artist/Album/Genre leaderboard cards with relative progress bars and tap-to-play. |

### `widget/` — Home Screen Widgets
| File | Responsibility |
|---|---|
| `AuraMusicWidgets.kt` | Four `AppWidgetProvider` subclasses (`Large`, `Medium`, `Small`, `Tiny`). |
| `WidgetUpdater.kt` | Updates all placed widgets on a shared `Dispatchers.IO` scope; **early-exits with zero allocations** if no Aura Music widgets are placed on the user's launcher. |
| `WidgetActionReceiver.kt` | Handles Play/Pause, Next, and Previous `PendingIntent` broadcasts from widgets and notifications. |

### `test/` — Automated Verification
| File | Responsibility |
|---|---|
| `app/src/test/java/org/anmon/ExampleRobolectricTest.kt` | Fast JVM Robolectric test suite covering playback persistence, theme defaults & cycling, Bluetooth/Snapchat call interruption safety, multi-disc parsing & sorting, listening stats, SAF folder scanning & caching, conditional sample WAV cleanup, `ServiceSyncSignature`, and `ArtworkCache` downsampling/negative caching. |

---

## 3. Deep Dive: How Key Subsystems Work

### 3.1 Gapless Playback Engine
- When the user plays an album or track list, `PlaybackManager.playQueue(tracks, startIndex)` maps the entire list to Media3 `MediaItem`s and calls `exoPlayer.setMediaItems(mediaItems, startIndex, 0L)` once.
- `DefaultLoadControl` pre-buffers 15–60 seconds of local audio (`setPrioritizeTimeOverSizeThresholds(true)`), and `setWakeMode(C.WAKE_MODE_LOCAL)` keeps the CPU awake just enough for smooth off-screen track transitions.
- **Rule for contributors**: Never replace the whole playlist on track completion or trigger track transitions manually via `STATE_ENDED` listeners—let ExoPlayer's native timeline advance tracks so transitions remain 0ms gapless.

### 3.2 Audio Interruption & Bluetooth Call Safety
`AudioInterruptionController` enforces one critical real-world safety invariant:
- If playback was started on an external output (`TYPE_BLUETOOTH_A2DP`, `TYPE_BLE_HEADSET`, wired/USB headphones, etc.) and that output disconnects while a cellular or third-party VoIP call (e.g., Snapchat) is active, **playback MUST stay paused when the call ends** instead of resuming through the phone speakers.
- It tracks `wasPlayingOnExternalOutput` and `externalOutputDisconnectedDuringInterruption`, keeps `ACTION_AUDIO_BECOMING_NOISY` registered even while ExoPlayer is focus-suppressed, and checks `canAutoResumeAfterCallEnded()` before any automatic resume.
- **Explicit user actions** (`playQueue`, tapping Play in UI) always reset interruption flags and respect the user's immediate intent.

### 3.3 Library Scanning, Caching & Fingerprinting
1. **Cold Launch (`MusicRepository.init`)**:
   - Synchronously loads `aura_tag_cache_v1.json` and `aura_library_cache_v1.json` so the UI displays the full library on frame 1.
   - Launches `ensureLibraryUpToDate()` on `Dispatchers.IO`.
2. **Fingerprint Check (`StorageFingerprintCalculator`)**:
   - Computes an order-independent hash over audio permission state, sorted included folder URIs, MediaStore metadata (`_ID`, `SIZE`, `DATE_MODIFIED`), and each included folder's tree.
   - If the fingerprint matches the cached snapshot, **zero rescans occur** (`fullScanCount == 0`). If `tagsComplete == false` (the app was previously killed mid-scan), only the remaining untagged tracks finish extracting in the background.
3. **Two-Phase SAF Scan (`SafFolderScanner`)**:
   - *Phase 1*: Instant zero-IPC track list from MediaStore path matches, cached tags, or folder/filename inference—published and saved to disk immediately.
   - *Phase 2*: Bounded 4-worker `MediaMetadataRetriever` pass in 24-track checkpoints with an 800ms per-file safety timeout.
4. **Conditional Built-In Sample Tracks**:
   - Sample WAVs (`sample_*`) are only generated when zero real tracks exist. As soon as any real track is discovered, `stripSamplesIfRealMusicExists()` hides sample tracks and `SampleAudioGenerator.deleteSampleTracksIfPresent()` deletes `filesDir/sample_music/` (~9.2 MB).

### 3.4 Performance, RAM & Battery Invariants (Do Not Break These!)
| Area | Invariant | Why It Matters |
|---|---|---|
| **Compose recomposition** | `MainScreen` collects `viewModel.playbackState` (structural only) and passes `viewModel.playbackPositionMs` *down* without collecting it. Only `MiniPlayerProgressBar` and `NowPlayingScrubber` collect `playbackPositionMs`. | Prevents the entire screen tree from recomposing 4 times per second during playback. |
| **Adaptive ticker** | `PlaybackManager` ticks every **250ms** when `MainActivity` is foregrounded and slows to **1000ms** in the background. | Cuts background CPU wakeups by 4× while keeping listening-time tracking accurate. |
| **IPC deduplication** | `MediaPlaybackService` gates foreground notifications and widget updates behind `ServiceSyncSignature(trackId, isPlaying)`. | Avoids rebuilding notifications/widgets on progress ticks. |
| **Widget early-exit** | `WidgetUpdater.updateAllWidgets` checks `getAppWidgetIds` across all 4 providers first and returns immediately if none are placed. | Zero coroutine or bitmap work for users without widgets. |
| **Spinning vinyl** | `isRotatingVinyl = true` is used **only** inside `NowPlayingModalSheet`. `PersistentMiniPlayer` uses `isRotatingVinyl = false`. | Avoids continuous 60fps GPU frames while browsing the library. |
| **Artwork cache** | `ArtworkCache` uses a byte-bounded `LruCache` (`min(maxHeap/8, 24 MB)`), `LruCache<String, Boolean>(512)` for negative lookups (never `LinkedHashMap.keys`, which throws `UnsupportedOperationException` on `.add()`), and converts `Bitmap.Config.HARDWARE` thumbnails to software `RGB_565`. | Prevents OOMs, hardware-bitmap canvas crashes, and UI-thread stalls. |
| **Session checkpoints** | Periodic 10s saves call `PlaybackSessionStore.savePlaybackPosition` (2 numeric primitives). Full queue JSON only writes when queue/shuffle/repeat changes or on `onStop()`. | Avoids re-serializing hundreds of tracks to JSON on the main thread every few seconds. |

---

## 4. Persistence Map

All persistent app state lives strictly in internal app storage:

| Store | Type | Owner | Contents |
|---|---|---|---|
| `aura_music_prefs` | `SharedPreferences` | `MusicRepository` | `favorite_ids`, `included_folders` (written with `.commit()` to survive immediate kills), `user_playlists`. |
| `aura_library_cache_v1.json` | Internal JSON file | `LibraryCacheStore` | Storage `fingerprint`, `tagsComplete`, `includedFolders`, serialized `tracks`, `m3uPlaylists`. |
| `aura_tag_cache_v1.json` | Internal JSON file | `LibraryCacheStore` | Map of `uri -> CachedTagMetadata` (ID3/Vorbis tags extracted from SAF files). |
| `aura_playback_session_prefs` | `SharedPreferences` | `PlaybackSessionStore` | `queue_json`, `current_index`, `current_position_ms`, `is_shuffle_enabled`, `repeat_mode`. |
| `aura_listening_stats_prefs` | `SharedPreferences` | `ListeningStatsManager` | Lifetime `total_listening_time_ms`, `total_track_plays`, and JSON leaderboards for songs, artists, albums, and genres. |
| `aura_theme_prefs` | `SharedPreferences` | `MainViewModel` | `selected_app_theme` (`AppTheme.id`, defaults to `"emerald_black"`). |

---

## 5. Coding Standards & Contributor Guidelines

### Code Style & Structure
- **Kotlin + Jetpack Compose only** for all app UI (XML layouts are reserved solely for `RemoteViews` home-screen widgets in `res/layout/widget_*.xml`).
- **Keep files focused and modular**: Aim to keep files under ~500–600 lines. When adding a distinct responsibility, extract a focused collaborator rather than growing `MusicRepository` or `PlaybackManager`.
- **Documentation**: Add concise KDoc headers on classes and public functions, and use `// === Section Name ===` banners to organize logical blocks inside larger files.
- **Material 3 Theming**: Never hardcode hex colors inside screen/component composables—always reference `MaterialTheme.colorScheme` so every screen adapts seamlessly across all 8 themes.
- **Back Navigation**: Because `MainScreen` uses `when (selectedTab)` state switching, any sub-screen or modal overlay MUST register an `androidx.activity.compose.BackHandler` so the system back gesture returns to the parent screen cleanly.
- **Accessibility & Testability**:
  - Add `Modifier.testTag("snake_case_name")` to primary interactive controls.
  - Provide meaningful `contentDescription` values for icons and images (or `null` only when purely decorative).
  - Ensure interactive targets meet the **48dp minimum touch target** (`minimumInteractiveComponentSize()`).

### Build & Dependency Guardrails
- **Use `gradle`**, not `./gradlew`, when running commands in the AI Studio build container.
- **Do NOT modify** `debug.keystore`, `debug.keystore.base64`, `signingConfigs`, `namespace`, or `applicationId` in `app/build.gradle.kts`.
- **Keep APK size lean**: Unused template libraries (Firebase, Room, Coil, Retrofit/OkHttp) are intentionally commented out in `app/build.gradle.kts`. Only uncomment a library if a new feature genuinely requires it.
- **Exception hygiene in background coroutines**: Always propagate `CancellationException` (`catch (ce: CancellationException) { throw ce }`) while catching `Throwable` around device-specific Android IPC (`ContentResolver`, `MediaMetadataRetriever`, `AppWidgetManager`, `NotificationManager`).

### Testing Practice
- Write fast **JVM unit and Robolectric tests** in `app/src/test/java/org/anmon/ExampleRobolectricTest.kt` (or a dedicated `*Test.kt` file under `app/src/test/java/org/anmon/`).
- **Do not add `androidTest/` instrumented tests** requiring ADB or a live emulator.
- Isolate `SharedPreferences` and `filesDir` state in tests that touch `MusicRepository`, `ListeningStatsManager`, or `MainViewModel` so test order never affects determinism.
- Run the full suite before finishing any change:
  ```bash
  gradle :app:testDebugUnitTest
  gradle assembleDebug
  ```

---

## 6. Common Contribution Recipes

### Adding a New Color Theme
1. Add a new enum entry in `app/src/main/java/org/anmon/ui/theme/AppTheme.kt` with a unique `id`, `displayName`, `isDark`, `primaryColor`, and `secondaryColor`.
2. Define its `darkColorScheme(...)` or `lightColorScheme(...)` in `app/src/main/java/org/anmon/ui/theme/Theme.kt` and map it inside `getColorSchemeForTheme()`.
3. `MainViewModel.cycleTheme()` automatically picks up all `AppTheme.values()`. Update `README.md` if you want the theme documented for users.

### Adding a New Library Tab
1. Add the enum value to `LibraryTab` in `app/src/main/java/org/anmon/model/MusicModels.kt`.
2. Add its tab label/icon mapping in `ui/components/CategoryTopBar.kt`.
3. Create the screen composable in `ui/screens/`, hoist its `LazyListState` / `LazyGridState` in `MainScreen.kt` via `rememberSaveable` if scroll persistence is desired, and wire it into `when (selectedTab)` in `MainScreen.kt`.

### Modifying Scanning or Track Metadata
1. If you add a new field to `Track` in `MusicModels.kt`, update `TrackJsonCodec.kt` (`toJson` and `fromJson`) so both `LibraryCacheStore` and `PlaybackSessionStore` persist the new field automatically.
2. Put pure parsing/sorting logic in `TrackMetadataParser.kt` so it can be unit-tested directly without mocking Android cursors.
3. Add a regression test in `ExampleRobolectricTest.kt` and run `gradle :app:testDebugUnitTest`.
