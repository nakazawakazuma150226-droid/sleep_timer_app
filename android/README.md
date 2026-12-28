# Android app

This folder contains the Google Play version scaffold.

## Current architecture

- `sleep_timer.html` remains the main UI and keeps browser-based sleep detection as a fallback.
- `MainActivity` loads the web app in an Android `WebView`.
- `SleepTimerAndroid.scheduleAlarm(minutes, triggerAtMillis)` is exposed to JavaScript.
- Native detection asks for a small reaction to gentle cues and treats missed reactions as sleep onset. See `docs/reaction-check-design.md`.
- An insurance alarm is scheduled when detection starts and is replaced once sleep onset is found.
- When the native alarm fires, `AlarmRingService` plays the selected device alarm tone and shows an alarm notification with a full-screen intent.
- `NativeAlarmPlayer` uses Android's alarm ringtone URI through `MediaPlayer`; the app does not ship custom generated alarm tones.
- `SleepTimerAndroid.startSleepDetection(...)` starts native sleep detection from an explicit user action.
- `SleepOnsetDetector` holds the decision logic in plain Java and is covered by unit tests (`./gradlew :android:app:testDebugUnitTest`).
- `SleepDetectionService` connects the accelerometer, cues, and alarm. The microphone is only a level meter that postpones cues while it is noisy; audio is never saved or sent.
- `SessionStore` keeps the current phase and alarm time in app-private `SharedPreferences` so the screen can catch up after being in the background.
- The browser build keeps its original sound and motion based detection.

## Open in Android Studio

1. Open the repository root as a Gradle project.
2. Let Android Studio sync Gradle.
3. Run the `android:app` module on a device.

The Gradle task `syncWebAssets` copies these root files into Android assets at build time:

- `sleep_timer.html`
- `manifest.json`
- `service-worker.js`
- `icon-192.png`
- `icon-512.png`

## Permissions to test

- Microphone permission before detection starts.
- Foreground service microphone behavior while detection is running.
- Notification permission on Android 13+.
- Exact alarm permission on Android 12. Android 13+ uses `USE_EXACT_ALARM`, which is granted on install.
- Full-screen alarm display on Android 14+.
- Native alarm tone preview from the app settings screen.

## Privacy behavior to verify

- Detection starts only after the user taps the start button.
- A persistent foreground notification is visible during native detection.
- No recording files are created.
- No network request is needed for sleep detection.
- Only the current nap is saved locally: phase, start time, sleep time, alarm time, and duration.
- Detection stops once sleep is detected or the user cancels.

## Play Console notes

The app's core user-facing feature is a sleep timer/alarm. If exact alarm permission is used in the final build, the Play Console declaration should describe that the app must wake the user at the selected alarm time after sleep detection.
