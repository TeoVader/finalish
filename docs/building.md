# Building Final(ish)

## Requirements and commands

Requirements: JDK 21, Android SDK (API 37). Gradle 9, AGP 9, Kotlin 2.4.

```bash
./gradlew assembleDebug        # app/build/outputs/apk/debug/
./gradlew assembleRelease      # minified, ~3.5 MB
./gradlew :app:testDebugUnitTest
./gradlew :app:generateReleaseBaselineProfile   # with a signed-in device connected
```

Release signing reads `finalish.keystore`, `finalish.keystorePassword`, `finalish.keyAlias` and `finalish.keyPassword` from the matching `FINALISH_*` environment variables or, when those are unset, from Gradle properties or `local.properties` (the same order applies to every `finalish.*` setting). Without a key `assembleRelease` stops with an error; `-Pfinalish.allowDebugSignedRelease=true` builds a debug-signed one for a local test. The CI workflow in `.github/workflows/android.yml` builds the debug APK on every run, pull requests included, without any signing secret; only `v*` tags and manual runs decode the release key, build the signed APK and App Bundle, and tags attach the APK to a GitHub release.

## Signing in

Frame.io V4 uses **Adobe IMS OAuth 2.0**. The committed `gradle.properties` holds the maintainer's *OAuth Native App* client ID and redirect URI, so any checkout (a developer machine, a build server, a cloud session) builds an app that signs in without setup. A native-app client ID is not a secret: it ships inside every APK.

If you maintain a fork or distribute your own build, register your own (free) Adobe credential instead of reusing the maintainer's:

1. Open the [Adobe Developer Console](https://developer.adobe.com/console), create a project and add the **Frame.io API**.
2. Choose **User Authentication → OAuth Native App**. Adobe gives you a *Client ID* and a redirect URI like `adobe+abc123://callback`.
3. Either:
   - **Build-time (recommended):** put the values in `~/.gradle/gradle.properties` (or pass them with `-P`) and build:
     ```properties
     finalish.imsClientId=YOUR_CLIENT_ID
     finalish.redirectUri=adobe+abc123://callback
     ```
     The `FINALISH_IMSCLIENTID` and `FINALISH_REDIRECTURI` environment variables take precedence over every Gradle property (CI passes them from secrets to tagged releases). `local.properties` is read only for settings no Gradle property sets, so it cannot override the committed values; edit `gradle.properties` in your fork if you prefer to keep them there.
   - **Runtime:** in the app, open **Advanced sign-in**, enter the Client ID and a loopback redirect such as `http://127.0.0.1:8765/callback` (register it on the credential), then tap **Continue with Adobe**.

The app only talks to the current Frame.io API (V4); legacy V2 developer tokens aren't supported.

Tokens are stored encrypted with an Android Keystore key.

## Architecture

```
app/src/main/java/dev/finalish
├── core
│   ├── auth        Adobe IMS PKCE flow, loopback receiver, encrypted token store
│   ├── network     Retrofit API (V4), auth/refresh/rate-limit interceptors, demo backend
│   ├── data        Repository with stale-while-revalidate memory + disk cache, settings
│   ├── model       Tolerant kotlinx.serialization models
│   ├── transfer    WorkManager uploads/downloads (resumable), offline comment sync
│   ├── notify      Server-less activity notifications
│   └── feedback    Bug/feature reporter → GitHub issues via the relay (docs/feedback.md)
└── ui              Jetpack Compose (Material 3, custom dark design system)
    ├── home        Projects, floating tab bar, account switcher
    ├── browser     Folder grid/list, selection, move/copy, scrub thumbnails
    ├── viewer      Player, timeline, annotations, comments, info, versions, compare
    ├── search, transfers, shares, settings, login
```

There is no DI framework, just a small `AppContainer`. Playback uses a 768 MB LRU media cache keyed on stable URLs (Frame.io links are signed), so re-opening a clip is instant. Frame.io asks clients not to store its signed `media_links`, so they live in memory only: the disk copy of API responses (`JsonCache`, through `DiskScrub`) keeps which links exist but not the links, and images are cached under stable keys (asset id + rendition, `ImageRef`), so covers and thumbnails still show offline after a restart.
