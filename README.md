# ALPR Vision AI

Android WebView wrapper for the recovered ALPR Vision AI HTML application.

## Build

Requires JDK 17 and Gradle 8.7:

```bash
gradle assembleDebug
```

APK output: `app/build/outputs/apk/debug/app-debug.apk`.

GitHub Actions also builds the debug APK on every push to `main`. Download it from the workflow run's **Artifacts** section.

## Important: Gemini API key

The recovered HTML source has an empty `apiKey` value in `app/src/main/assets/index.html`. AI frame analysis will not work until a valid Gemini API key is configured. Do not commit a real API key to a public GitHub repository. For a production release, place API access behind a secure backend rather than embedding a secret in the APK.

The video selection control is handled by the Android WebView file chooser.
