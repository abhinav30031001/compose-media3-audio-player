# 🎵 YouTube Music Android Client (v7.73)

An ultra-lightweight (~2.2 MB), privacy-hardened Android music client built with **Kotlin**, **Jetpack Compose**, and **AndroidX Media3 (ExoPlayer)**. Featuring a 100% on-device multi-client extraction engine, a research-backed on-device recommendation engine, hardware-backed Keystore AEAD encryption, strict SSRF defenses, zero telemetry, zero backend accounts, and deep audio DSP control.

- **Version**: `7.73` (`versionCode = 102`)
- **Android SDK**: `minSdk = 26`, `targetSdk = 34`, `compileSdk = 34`
- **Data Storage**: Strictly on-device (`SharedPreferences` + AES-256-GCM encrypted JSON in `filesDir`, zero Room DB, zero cloud sync)

---

## 🧠 On-Device Recommendation & Personalization Engine (v7.73)

Everything runs locally with zero accounts, zero telemetry, and zero third-party music APIs:

### Signal Quality & Privacy-Safe Tracking
- **True Listen-Time & Replay Window**: Distinguishes real replays (30-minute session gap window) from accidental restarts, closes the `65–75%` completion dead zone with a gentle positive listen credit, and keeps likes from overwriting `lastPlayedMs` (preventing false cooldowns in Rediscover).
- **Sleep Timer Dampening**: Tracks played under the Sleep Timer get `0.5×` positive listen credit, are excluded from replay bursts, and skip session transition/fatigue counters so bedtime loops do not skew daytime picks.
- **Label-Channel Cleanup**: Filters generic label/distributor channels (`T-Series`, `Sony Music India`, `Zee Music Company`, `YRF`, `VEVO`, etc.) with title fallbacks so artist taste accumulates on the real artist instead of the upload label.
- **Burnout & Block Hygiene**: Soft logarithmic curve (`ln(1 + completes) * 2.0`) prevents one favorite from hijacking rankings, skip-only auto-blocks automatically forgive after **30 days** (manual "Not interested" stays permanent unless you like the track), and `notInterested` entries are protected when trimming the `400`-track history cap.
- **Backup & Restore Taste Profile**: One-tap JSON export and import directly in **Settings** (`AppSettingsDialog.kt`) using Android's Storage Access Framework (`CreateDocument` / `OpenDocument`).

### Session Flow, Fatigue & Bias Controls (Phases 1–2)
- **Inverted-U Fatigue & Nostalgia Bounce**: Tracks up to 5 meaningful recent plays per track (`recentPlaysMs`), applies a clamped fatigue multiplier (`[0.40, 1.10]`) scaled by duration (`SHORT` slightly faster fatigue, `EXTENDED`/`LONG` slower), and gives a **`1.10×` nostalgia bounce** after 21 days away.
- **Soft Early-Session Skips & Vibe Pivot**: First 2 tracks of a session carry `0.5×` softer skip penalties; **3 consecutive skips** trigger an automatic vibe pivot (`pivotEpoch++` + 30-minute artist cooldown).
- **Batched Impression & Slot-Bias Tracking**: Separate `songImpressions` (capped at `300`) and `slotStats` (`TOP` `0–2`, `MID` `3–6`, `DEEP` `7+`) stored in `rec_metrics.json` (`rankerVersion = 3`), batched once per Home load with 48-hour ignored-streak resets and empirical-Bayes position calibration (`[0.80, 1.35]`).
- **Freshness Bump**: Unplayed candidates with strong affinity (`auth >= 0.65`) get a gentle 7-day freshness boost (`+0.06` max), and impression penalties apply across the 5 Home discovery shelves.

### Dual-Head Ranker, Context & Mood Lift (Phases 3–4)
- **Dual-Head Engage vs. Satisfy Scoring**: Computes separate clamped `[0, 1]` heads for **Engage** (play likelihood) and **Satisfy** (completion quality minus smoothed artist skip risk `[0.0, 0.60]`), blended differently across 4 listening modes (`RecMode`): `QUICK_PICKS`, `ENDLESS_RADIO`, `DISCOVERY`, and `COMFORT`.
- **Safe Wildcard Interleaving**: Injects mode-tuned exploratory picks guarded against `dedupKey` collisions and never placed in slot #1.
- **Zero-Permission Context Signals**: Nullable `routeBuckets` (`HEADPHONES` / `SPEAKER`) via `AudioManager.getDevices(GET_DEVICES_OUTPUTS)` and `dayTypeBuckets` (`WEEKDAY` / `WEEKEND`) with **14-day decay** and a strict **`[0.0, 0.15]` additive cap**.
- **Multilingual Energy Hint & Anti-Whiplash Guard**: Word-boundary English + transliterated regional keyword cues estimate track energy (`estimateEnergyHint`), reset `lastCompletedEnergy` after a 30-minute session gap, and apply a cautious **`Happy → Sad` guard (`-0.12`)** (skipped in `COMFORT` mode and calm searches).
- **5-Track Mood Lift Helper (`buildMoodLiftQueue`)**: Ready-to-wire energy bridge (`0.25..0.85`) deduplicated by track `id` and `dedupKey` (wired to the Home screen as the **Lift Your Mood** 5-track card alongside **Jump Back In**, a compact 2-row **Listen again** grid + airy 1-row carousels, **More like `<Song>`**, now-playing red highlights, and long-press quick menus).

---

## 🛡️ Security & Privacy Architecture

The app is engineered around defensive threat modeling to ensure zero identity leakage and strict isolation from third-party tracking:

1. **Hardware-Backed Keystore AEAD Encryption**:
   - Local playlists, liked tracks, listening history, taste profile, and player state are encrypted at rest using AES-256-GCM via the Android Keystore.
   - Each data store binds unique Additional Authenticated Data (`AAD`) to prevent cross-database splicing attacks.
   - Atomic file writes via `SafeAtomicFile` protect against corruption during unexpected app termination.

2. **Network SSRF & DNS Rebinding Defenses**:
   - All network traffic routes through centralized `SecureHttp` clients configured with strict `UrlPolicy` scope allowlists.
   - Custom `SafeDns` resolves IP addresses prior to connection and strictly drops:
     - Loopback (`127.0.0.0/8`, `::1`)
     - Private networks (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`)
     - Carrier-Grade NAT (`100.64.0.0/10`)
     - Link-Local and multicast (`169.254.0.0/16`, `224.0.0.0/4`, `fe80::/10`)
     - Benchmark and documentation ranges (`198.18.0.0/15`, `192.0.2.0/24`)
     - IPv4-mapped IPv6 representations (`::ffff:0:0/96`).

3. **IPC & Controller Authorization**:
   - `MusicPlayerService` enforces caller package verification via `PackageValidator`.
   - Distinguishes trusted system controllers (System UI lockscreen media controls, Android Auto) from third-party applications, rejecting unauthorized background control commands.

4. **Cryptographically Signed Remote Configuration**:
   - Dynamic client version updates are authenticated with Ed25519 digital signatures.
   - Replay and rollback protection rejects configurations with timestamps older than active parameters or exceeding a 30-day forward drift.
   - Payloads are strictly capped at 16 KB to protect against heap exhaustion.

5. **Diagnostic & Logging Sanitization**:
   - `DiagnosticSanitizer` scrubs logcat outputs, crash traces, and UI diagnostics of session tokens, `visitorData`, authorization headers, and query parameters (`sig`, `lsig`, `pot`).
   - Release builds are non-debuggable with ProGuard logging rule stripping and R8 full-mode optimization.

6. **Backup & Data Extraction Lockdown**:
   - `data_extraction_rules.xml` excludes app storage, databases, and preferences from ADB backups and cloud migration agents, keeping listening data strictly on-device.

7. **Zero-Permission Secure Audio Export (SAF)**:
   - Export downloaded tracks directly to device shared storage (`Music/`, `Downloads/`) via Android's Storage Access Framework with zero broad storage permissions.
   - Enforces a 6-layer defense pipeline: deep 64-byte container magic number verification (Opus `OggS`+`OpusHead`, AAC `ftyp` brands), instant blocking of ELF, APK/ZIP, PE executables, shell scripts, and HTML injection, filename sanitization (Unicode Bidi RTLO stripping, DOS device name protection, extension lock), scheme and DocumentsProvider authority verification, canonical sandbox containment checks, 150 MB safety cap, 32 KB chunked streaming with POSIX `fsync()`, byte-for-byte count verification, and atomic rollback on error.

---

## ✨ Features

### Playback & DSP Audio Engine
- **Decoupled Scrubbing & Haptics**: Seekbar decouples continuous drag from audio stream requests to eliminate network jitter; displays live scrub time and delta pills (`+0:15s`), accompanied by gentle haptic ticks on minute crossings.
- **Synchronized Karaoke Lyrics**: Millisecond-precision LRC parsing via LRCLIB with search fallback; active lines feature dynamic font scaling (`1.04f`) and opacity emphasis, auto-scroll centering, and interactive tap-to-seek.
- **Optimized 5-Band Equalizer**: Interactive frequency sliders (60Hz, 230Hz, 910Hz, 3.6kHz, 14kHz), customizable presets, rotary Bass Boost (0–100%), and 3D Virtualizer (0–100%). Drag gestures update hardware DSP in real-time with zero audio pops, debouncing disk writes until drag completion (`onValueChangeFinished`), with tactile snaps at unity gain (`0 dB`) and a dedicated header "Reset Flat" button.
- **Pitch & Speed Studio**: Variable playback speed (0.5x to 2.0x) and independent semitone pitch shifting (-6 to +6 semitones) powered by Media3's `SonicAudioProcessor`, featuring tactile snap at 1.0x/0 st and persistent audio parameters across track advancements.
- **Volume Normalization (Sound Check)**: Integrated `LoudnessEnhancer` audio effect normalizes perceived loudness differences across tracks.
- **Fade Transitions**: Configurable fade between tracks (Off, 3s, 5s, 8s, 12s) — the outgoing track fades down, the next fades in at its own normalized loudness (not an overlapping crossfade). The next track's first ~25 s are pre-buffered into the audio cache so track changes start almost instantly. 250ms micro-fades on manual skip eliminate digital clicks.
- **Sleep Timer with Fade-Out**: Duration presets (5m to 120m), "End of Track" pausing, and gentle 3-second volume fade-out.
- **Output Switcher (Cast / MediaRouter2)**: Seamless routing to Bluetooth, Google Cast, and system audio endpoints using `MediaRouter2.showSystemOutputSwitcher()` on Android 14+/15/17, System UI panel on Android 11–13, and in-app fallback.

### Official Music Video Mode
- **Strict Official Video Matching (`OfficialVideoMatcher`)**: Uses YouTube Music metadata (`MUSIC_VIDEO_TYPE_OMV` / `counterpart`), verified artist/VEVO channels, whole-word variant/lyric/cover filtering, asymmetric official-video duration windows, per-candidate rejection logging, and a persistent 200-entry `ExtractorPrefs` lookup cache. Titles like `Song - From "Movie"` / `- Remastered 2011` match cleanly, and unit tests live in `OfficialVideoMatcherTest`.
- **Audio-Parity Video Streaming (`MergingMediaSource` + `VideoCodecPolicy`)**: Pairs `1080p`/`720p`/`480p`/`360p` hardware-decodable video (`H.264/AVC1` > `VP9` > `AV1`) with **Opus 160 kbps** non-DRC audio and identical `-14 LUFS` loudness normalization, with `VISIONOS_HLS` and progressive MP4 fallbacks.
- **Edge-to-Edge Fullscreen & Gestures**: Root-window landscape fullscreen with display-cutout support, **Fit / Fill** + pinch-to-zoom, symmetric **10s** seek controls, double-tap `±10s`, live quality switching, and race-safe rapid **Song ↔ Video** toggling.

### Queue & Library Management
- **Fluid Floating Drag-and-Drop Queue**: Grab the handle and the row lifts under your finger (haptic pick-up, slight scale and shadow) and tracks it exactly; rows slide out of the way smoothly, the list auto-scrolls near the edges, and the row settles softly into its slot on release. The handle takes priority over list scrolling and row taps.
- **Playlist-Bounded Shuffle & Repeat**: True 0ms-gap `Player.REPEAT_MODE_ONE`, and clean shuffle that restores original playlist order when toggled off with zero external queue pollution.
- **Infinite Autoplay & Quick Actions**: Extends queue when approaching completion; swipe right to "Play next", swipe left to "Add to queue".
- **Offline Library Search & Active Downloads**: Instant in-memory search filter with zero network calls, plus live active download cards with spinning progress indicators.
- **Hardened Backup & Restore v2**: Authenticated v2 envelope with SHA-256 cryptographic content digest, 15 MB streaming guardrail, pre-parse JSON magic header verification, deep field sanitization (Unicode Bidi RTLO stripping, string length clamping, thumbnail domain filtering, absolute path stripping), and interactive user choice (Merge vs. Clean Replace) via Storage Access Framework.
- **Secure Audio Export (SAF)**: Export downloaded tracks to device storage with zero broad permissions via system file picker (`CreateDocument`), accessible via the three-dot menu on any downloaded song.
- **Lockscreen & Notification Controls**: Custom MediaSession command buttons for Favorite/Like and Repeat mode toggling from the system lockscreen and notification card.

### UI & Motion Architecture
- **Single-Sheet Morphing Architecture**: The player sheet follows vertical drags 1:1, smoothly morphing the MiniPlayer into the FullPlayer with dynamic corner radius interpolation.
- **Animated Liquid Mesh Backdrop**: Apple Music-inspired fluid canvas extracting dominant and complementary color accents from album artwork.
- **Modular Component Architecture**: Decoupled player components (`LyricsPanel.kt`, `QueuePanel.kt`, `AnimatedLiquidArtworkBackground.kt`, `PitchSpeedStudioDialog.kt`, `EqualizerSheet.kt`, `SleepTimerSheet.kt`).
- **Android Hierarchical Back Navigation**: "Press back again to exit" with 2-second confirmation window to prevent accidental exits.

### Audio Fidelity Notes
- Format picker skips DRC (dynamic-range-compressed) variants and non-default/dubbed audio tracks, and ranks by codec then average bitrate.
- Audio cache keys include the format, so Opus/AAC/HLS bytes of the same song never mix.
- HLS fallback forces the highest audio rendition.
- If the device cannot decode Opus, the track is retried as AAC automatically.
- Search keeps YouTube Music's own result order (user uploads are only moved to the bottom).
- Thumbnails fall back from `maxresdefault` to `sddefault`/`hqdefault` when the large image does not exist.

---

## 🛠️ Tech Stack & Dependencies

- **Language**: Kotlin 2.0.0
- **UI Framework**: Jetpack Compose (Material 3)
- **Audio Engine**: AndroidX Media3 1.3.1 (ExoPlayer, HLS, OkHttp DataSource, Session)
- **Image Loading**: Coil 2.6.0
- **Cryptography**: BouncyCastle (`bcprov-jdk18on:1.78.1`), Android Keystore (AES-256-GCM)
- **Networking**: OkHttp 4.12.0
- **JSON Serialization**: Gson 2.10.1

---

## 🔨 Building the Project

### Building via GitHub Actions
- Release workflow is included at `github/workflows/release.yml` (move/rename it to `.github/workflows/release.yml` with the leading dot if pushing fresh to GitHub so Actions picks it up automatically).

### Building in Google Colab
1. Upload `ytmusic-v772.zip` to your Colab session.
2. Run the provided builder script to compile with R8 minification and sign with your release key.

### Building Locally via Gradle
Ensure you have Android SDK 34+ installed. Run:
```bash
# Run unit tests
./gradlew testReleaseUnitTest

# Assemble signed release APK
export YT_KEYSTORE_PATH="/path/to/keystore.jks"
export YT_KEYSTORE_PASSWORD="your_password"
export YT_KEY_ALIAS="your_alias"
export YT_KEY_PASSWORD="your_key_password"

./gradlew assembleRelease
```
The output APK is generated at `app/build/outputs/apk/release/app-release.apk` (~2.2 MB).

---

## 📚 Research Foundations

The v7.73 on-device recommendation architecture draws from six peer-reviewed papers, adapted for zero-backend privacy:

- Covington et al. (2016) — Deep Neural Networks for YouTube Recommendations: [PDF](https://research.google.com/pubs/archive/45530.pdf)
- Brost et al. (2019) — The Music Streaming Sessions Dataset (session flow & skips): [PDF](https://arxiv.org/pdf/1901.09851)
- Chmiel & Schubert (2017) — Inverted-U relationship for music preference & repetition fatigue: [Link](https://www.researchgate.net/publication/316051697_Back_to_the_inverted-U_for_music_preference_A_review_of_the_literature)
- Starcke et al. (2021) — Emotional transitions & mood-regulation sequencing: [PMC](https://pmc.ncbi.nlm.nih.gov/articles/PMC8656869/)
- Lozano Murciego et al. (2021) — Context-Aware Recommender Systems in Music: [Link](https://www.researchgate.net/publication/352792887_Context-Aware_Recommender_Systems_in_the_Music_Domain_A_Systematic_Literature_Review)
- Zhao et al. (2019) — Recommending What Video to Watch Next (multi-task Engage vs. Satisfy & position bias): [PDF](https://daiwk.github.io/assets/youtube-multitask.pdf)

---

## 📄 License

This project is licensed under the MIT License - see the [LICENSE](LICENSE) file for details.
