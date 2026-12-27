# NovaFlix (v1.2.1)

Kotlin + Jetpack Compose Android app: smart built-in browser with stream
detection (mp4 / m3u8 / mpd / mp3), Media3 ExoPlayer video & music player,
equalizer, Shorts feed, downloads, library (bookmarks/history), private PIN
vault, tools (thumbnail saver, status saver, video trimmer, audio extractor),
DNS choices and GitHub update check.

Package: `com.novaflix.app` · minSdk 24 · targetSdk 35

## Build

Open in Android Studio (install SDK Platform 35), then:

- **Debug APK:** Build → Build APK(s) → `app/build/outputs/apk/debug/app-debug.apk`
- Or from terminal: `./gradlew assembleDebug`
- **Release (signed):** put your keystore at `keystore/novaflix.jks` and set
  env vars `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`, then
  `./gradlew assembleRelease`. Never commit a keystore.

## CI

Pushing to `main` (or running the workflow manually) builds the APKs with
GitHub Actions — see the **Actions** tab → *Build APK* → artifacts
`NovaFlix-debug-apk` / `NovaFlix-release-apk`. Add secrets
`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` to also
produce a signed release APK in CI.

Use only media and websites you are authorized to access. DRM/paywall
bypassing is not included.
