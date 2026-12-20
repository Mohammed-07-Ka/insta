# Arena for Android

Native-feel Android wrapper for [arena.ai](https://arena.ai): single-Activity Kotlin app with a full-screen WebView. `minSdk 24`, `targetSdk 35`, HTTPS only.

## Download & install

1. Download the latest APK: [app-release.apk](https://github.com/Mohammed-07-Ka/insta/releases/download/latest/app-release.apk)
2. On Android 7.0+, allow "Install unknown apps" for your browser or files app when prompted, then open the APK and install it.
3. One-time: if you installed an older build signed by the earlier rotating key, uninstall it once when Android reports a signature mismatch. CI now reuses one release key, so later updates install in place.
4. Build artifacts are also attached to each [Actions](../../actions) run as `arena-apk`.

## Change the URL

Edit one constant in `app/src/main/java/com/arena/app/MainActivity.kt`:

```kotlin
const val START_URL = "https://arena.ai/"
```

`isAllowedInWebView` keeps `arena.ai` (and subdomains such as `auth.arena.ai`) plus the Google auth domains in the app; all other links open in the system browser. If you point `START_URL` at a different site with its own auth domain, add that domain there.

## What is included

- Google sign-in inside the WebView: Chrome-like User-Agent (no `; wv` / `Version/4.0`), no `X-Requested-With` header, third-party cookies, and popup OAuth windows in a full-screen child WebView overlay (`onCreateWindow` / `onCloseWindow`).
- File uploads through a system chooser: multiple files, accept types, gallery, and camera capture via `FileProvider`; every chooser callback is answered.
- Downloads: `DownloadListener` -> `DownloadManager` (cookies + User-Agent), plus `blob:` / `data:` downloads through an injected JS bridge saved with MediaStore on Android 10+ (no legacy storage permission).
- Edge-to-edge keyboard handling: `adjustResize` plus insets padding on the root view, and a `focusin` scroll-into-view fallback.
- Back navigates WebView history (or closes the auth popup) then exits; rotation does not reload the page.
- Offline/server error page with Retry, mic/camera permission handling, status/navigation bars follow the site's light/dark theme, and WebView debugging only in debug builds.

## Build locally

Requires JDK 17 and Android SDK platform 35. Run `./gradlew assembleRelease` (uses the debug key unless `RELEASE_KEYSTORE_PATH`, `RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS` and `RELEASE_KEY_PASSWORD` are set). CI reads `RELEASE_KEYSTORE_BASE64` and `RELEASE_KEYSTORE_PASSWORD` from repository secrets (alias `arena`); CI is defined in `.github/workflows/build-apk.yml`.