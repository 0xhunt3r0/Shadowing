# Shadowing (Android, Gradle)

Clone of the Shadowing section of Catlangu. No ads, no other sections.

## Build with GitHub Actions (no local setup)
1. Create a GitHub repo and upload the *contents* of this folder (so `.github/`, `app/`, `settings.gradle.kts` are at the repo root).
2. Push to `main` (or open the Actions tab > Build APK > Run workflow).
3. When it finishes, open the run and download the `Shadowing-debug-apk` artifact, unzip it, install `app-debug.apk`.

## Build locally
Option A (easiest): open this folder in Android Studio (Koala or newer, JDK 17) -> Sync -> Build > Build APK(s).
Option B (command line): install Gradle 8.7+ and the Android SDK (platform 34), then
    gradle wrapper --gradle-version 8.7
    ./gradlew assembleDebug
APK: app/build/outputs/apk/debug/app-debug.apk   (install it, or run `adb install` on it)

## How it is built
- app/src/main/assets/www/   the Shadowing screens (HTML/JS), served inside a WebView from https://appassets.androidplatform.net
- Transcript.kt              YouTube caption fetch (same ANDROID-client player API call the original used) + translation
- MainActivity.kt            WebView, mic permission, Android SpeechRecognizer (English, 4 s silence), back button
Package: com.shadowing.app, minSdk 24, targetSdk 34. Permissions: INTERNET, RECORD_AUDIO.
# Shadowing
# Shadowing
