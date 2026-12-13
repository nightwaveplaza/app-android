# AGENTS.md

Guidance for AI coding agents working in the **Nightwave Plaza** Android repository.

## Overview

Android wrapper (Kotlin) for **Nightwave Plaza** ([https://plaza.one](https://plaza.one)), a 24/7 vaporwave online radio station. The UI is a **web app rendered in a WebView** (from the separate `nightwaveplaza/plaza` repository); native code handles audio playback (Media3/ExoPlayer, HLS live stream), media session/notification, background artwork, and OTA updates for the web UI bundle.

Single Gradle module `:app`, package `one.plaza.nightwaveplaza`. `minSdk = 24`, `compileSdk = 37`, `targetSdk = 37`, JDK 17 toolchain (AGP 9.3, Kotlin 2.3).

## Commands

```bash
# Windows: use .\gradlew.bat
./gradlew assembleDebug            # Debug APK
./gradlew lint                     # Android Lint checks
./gradlew assembleRelease          # Release APK (requires app/keystore/NightwavePlaza.jks + signing env vars)
./gradlew bundleRelease            # Release AAB
./gradlew fetchAndEmbedView        # Download production web UI bundle into app/src/main/assets/www
./gradlew fetchAndEmbedView -Pdev    # Download dev snapshot bundle instead
./gradlew printVersionName         # Prints e.g. 26.8.2-b255
./gradlew createReleaseTag         # Creates git tag v<version> (-Pdev for -dev tag)
```

- **Verification:** There are no unit or instrumented tests in the project. After making changes, verify with `./gradlew assembleDebug` and `./gradlew lint`.
- **Release signing env vars:** `KEYSTORE_PASSWORD`, `RELEASE_SIGN_KEY_ALIAS`, `RELEASE_SIGN_KEY_PASSWORD`.

## Configuration & Build Types

Local config `plaza.properties` (repo root, gitignored):
- `PLAZA_API` — backend API base URL (e.g. `https://api.plaza.one/v2`).
- `PLAZA_URL_OVERRIDE` — optional URL loaded directly by the WebView instead of embedded/OTA assets (useful for pointing at a local web-UI dev server).
- `SENTRY_DSN` — Sentry DSN injected into `AndroidManifest.xml`.

Build types (`app/build.gradle.kts`):
- `debug` — OTA updates disabled (`VIEW_MANIFEST_URL` is empty), WebView debugging enabled, `shouldOverrideUrlLoading` allows any URL.
- `release` — R8 minification and resource shrinking enabled (`app/proguard-rules.pro` sets `-dontobfuscate`).
- `beta` — inherits `release` config, OTA disabled.

## Architecture

### WebView UI & JS bridge (`view/`, `MainActivity`)
- `MainActivity` — the only activity (`launchMode="singleTop"`), hosting the `WebView` over a Glide-managed background `ImageView` (`bg_view`). Connects to `PlayerService` via `MediaController` (`onStart`/`onStop`) and schedules the periodic web-UI update worker.
- `WebViewManager` — WebView setup (`WebViewAssetLoader`), lifecycle observer (`app:start` / `app:stop`), external link handling, and `emitEvent(action, payload)` for native → web `CustomEvent` dispatch on `window` (`player:playing`, `player:buffering`, `player:sleeptime`, `app:start`, `app:stop`).
- `WebAppInterface` — JS bridge exposed as `window.AndroidInterface` (`@JavascriptInterface`: `playAudio`, `stopAudio`, `setBackground`, `toggleFullscreen`, `getUserAgent`, `setAudioQuality`, `setSleepTimer`, `getAuthToken`/`setAuthToken`, `getAppVersion`, `setLanguage`, `onReady`, `setThemeColor`), forwarding UI actions through `WebViewCallback` to `MainActivity`.

### Player layer (`PlayerService`, `player/`)
`PlayerService` is a `MediaLibraryService` running ExoPlayer with `HlsMediaSource` (`https://radio.plaza.one/hls.m3u8`) and an aggressive retry policy. Because the stream is live while notifications/clients display per-song position and duration:
- `LiveStreamWrapper` (`ForwardingPlayer`) — masks the live stream as a static seekable item (overrides duration/position/timeline, strips seek commands).
- `PositionTracker` — extrapolates current song position from the last API sync.
- `MetadataSyncManager` — polls `/status` via `ApiClient` on playback start and stream metadata changes, updates media item metadata/artwork, and refreshes the session.
- `SleepTimerManager` — persists sleep target timestamp in `Settings` and handles the custom `Keys.SET_TIMER` session command (`MediaControllerExt.setSleepTimer`).
- `CustomButtonReceiver` — suppresses restarting playback on `MEDIA_BUTTON` intents when the app is closed.

### Web app update system (`updater/`, `buildSrc/`)
Two delivery paths for the web UI bundle (matching `app-plaza` mobile OTA builds):
1. **Build time:** `FetchAppViewTask` (`buildSrc`) downloads the compatible bundle from `https://assets.plaza.one/app/manifest-android.json` (filtered by `min_android <= versionCode`, SHA-256 verified) into `app/src/main/assets/www/` (or `https://assets.plaza.one/app/dev-manifest.json` with `-Pdev`).
2. **Runtime OTA:** `WebAppUpdateWorker` (WorkManager, every 12h) checks the same manifest and extracts newer compatible versions into `filesDir/updates/v<N>/`.

`WebAppAssetResolver` picks `max(downloaded version, bundled www/version.txt)`, cleans stale update dirs, and serves assets via `WebViewAssetLoader` under `https://appassets.androidplatform.net/assets/` or `/updates/`.

### Settings & API (`Settings.kt`, `api/`)
- `Settings` — property delegates persisting shared state (`isPlaying`, `sleepTargetTime`, `userToken`, `fullScreen`, `lowQualityAudio`, `language`, `themeColor`) to `SharedPreferences` via `StorageHelper`.
- `ApiClient` — OkHttp + `kotlinx.serialization` (`ignoreUnknownKeys = true`), using `BuildConfig.PLAZA_API` and `Utils.getUserAgent()`.

## Conventions

- **Kotlin & Android:** Follow `kotlin.code.style=official` (`gradle.properties`). Keep `@UnstableApi` consistent on Media3 callers. ViewBinding and `nonTransitiveRClass` are enabled.
- **Bridge compatibility:** Keep `WebAppInterface` and `emitEvent` names/payloads compatible with `src/mobile/bridge/native.ts` in `app-plaza` (older app builds or older cached web bundles may interact across versions).
- **Translations:** Managed externally via Crowdin (`crowdin.yml`). Edit only `app/src/main/res/values/strings.xml`; never hand-edit translated `values-*/strings.xml` files.
- **Generated / secret files:** Never commit `plaza.properties`, `local.properties`, keystore files (`*.jks`), or `app/src/main/assets/www/`.

### Comments
- Comment only non-obvious logic — do not comment self-explanatory code.
- Write brief, plain English comments without flowery language.
- Start comments with a capital letter and omit trailing periods.
- Describe the code as it is now (e.g., `// Done this way because...`), never the editing history or diff (`// Changed A to B...`).

### Commits
- Follow Conventional Commits (`type(scope): short summary` or `type: short summary`, e.g., `fix(player): avoid duplicate metadata sync`, `feat(webview): handle missing provider`).
- Use imperative mood, lowercase summary after the colon, and no trailing period.

## CI / Release

`.github/workflows/android.yml` triggers on `v*` tags: sets up JDK 21, verifies the tag matches `printVersionName` (`v<version>` or `v<version>-dev` prerelease), checks out the keystore repo into `app/keystore`, writes `plaza.properties` from secrets, runs `fetchAndEmbedView`, `assembleRelease`, and `bundleRelease`, and publishes `NightwavePlaza-<version>.apk` to GitHub Releases. Version bumps are made in `app/build.gradle.kts` (`versionCode` / `versionName`).
