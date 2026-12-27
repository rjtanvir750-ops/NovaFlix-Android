# NovaFlix — Complete Android Studio Source Project

## Included
- Kotlin + Jetpack Compose dark UI
- Built-in WebView browser
- Multiple tab records with tab switching and closing
- Desktop mode toggle (desktop User-Agent + wide viewport)
- Browser file-download listener backed by Android DownloadManager
- Download list/status screen
- Persistent bookmarks (SharedPreferences)
- Media3 ExoPlayer for direct MP4/HLS URLs
- Optional external SRT/VTT subtitle URL
- Home, Browser, Player, Downloads, Bookmarks screens

## Build an APK
1. Extract this ZIP.
2. Open the extracted `NovaFlix_Complete_Project` folder in Android Studio.
3. Install Android SDK Platform 35 if Android Studio requests it.
4. Wait for Gradle Sync.
5. Select Build > Build Bundle(s) / APK(s) > Build APK(s).
6. The debug APK will normally be at `app/build/outputs/apk/debug/app-debug.apk`.

## Important limitations
- This is a source project; an APK has not been built or device-tested in this environment.
- Browser tabs preserve their URLs and separate WebView instances while the Browser screen remains active. They are a starter implementation, not a full Chrome-grade browser with complete per-tab lifecycle/session restoration.
- Download support works only when a site exposes a normal downloadable file URL. It does not bypass DRM, paywalls, login restrictions, or platform protections.
- Player supports direct HTTP(S) MP4/HLS URLs. Subtitle support expects a direct SRT or WebVTT URL; embedded/other subtitle formats depend on the stream.
- Desktop mode changes User-Agent and viewport. Some websites may still force mobile layouts.
- JavaScript and DOM storage are enabled for modern sites. Avoid entering sensitive credentials on untrusted websites.
- VPN, ad-blocking filter lists, auto-updater/signing, full incognito isolation, and social-platform-specific extraction are intentionally not included; they require separate security, policy, and backend work.
