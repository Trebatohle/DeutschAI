# Němčina na jistotu

**Offline-first German learning for Czech-speaking learners.**

Němčina na jistotu is an Android app built around structured German learning from A1 to B2. The interface and explanations are designed for Czech-speaking learners.

## Current learning features

- Structured sentence courses for A1–B2, with additional thematic practice.
- Vocabulary and noun-article drills, including spaced repetition.
- Grammar practice with level-aware examples.
- German reading articles with comprehension questions.
- An optional on-device German-to-Czech translation model for words outside the bundled dictionary.
- Listening practice with meaning, missing-word, dictation and context exercises.
- Shadowing practice: listen to a sentence, repeat it aloud and self-rate confidence. The app does not record the learner's voice or claim to score pronunciation automatically.
- Guided dialogues with selectable responses; no microphone permission is required.
- Local learning history, daily goals and personalized review.

## Offline behavior

Core courses, bundled vocabulary, reading texts, exercises and learning progress are available locally.

The optional ML Kit German-to-Czech model is approximately 30 MB. It is downloaded only after the learner explicitly chooses **Stáhnout offline model** in the reading library. Once prepared, translation runs on-device. The bundled dictionary does not require this download.

German audio playback uses an installed offline German (Germany, de-DE) text-to-speech voice supplied by the device. Voice quality and availability depend on the Android TTS engine and installed language data.

## Data and privacy

- Learning progress is always stored locally first; the app does not require an account.
- An optional Google account enables automatic cloud backup and restore across devices. The app uses Google only for sign-in; it does not request Gmail or Google Drive access.
- Cloud synchronization runs through Android WorkManager only on an unmetered connection (normally Wi-Fi).
- If local and cloud progress differ, the app asks which version to keep instead of silently overwriting either one.
- Firestore security rules restrict each account to its own data.
- Guided dialogues do not request microphone access.
- Android device backup is disabled. Uninstalling the app or clearing its storage removes the local copy; cloud data remains linked to the Google account.

## Technology

- Kotlin and Android Jetpack Compose
- Android Gradle Plugin 8.13.2
- Kotlin 2.4.21
- JDK 17 / Gradle 8.13
- Google ML Kit Translation (optional on-device model)
- Firebase Authentication, Cloud Firestore and Android Credential Manager (optional cloud backup)
- Android WorkManager (unmetered-network synchronization)

Learning state is stored in Android local preferences and JSON-backed stores; the app does not use Room. The same whitelisted learning stores are packaged into a versioned, checksummed cloud snapshot when the user has connected a Google account.

See [FIREBASE_SETUP.md](FIREBASE_SETUP.md) for Firebase project setup, Google sign-in configuration, Firestore rules and CI configuration. Cloud sign-in remains disabled until the project-specific `google-services.json` is supplied.

## Build and verification

The GitHub Actions workflow runs content-quality unit tests, creates a phone-focused debug APK, and compiles an optimized release APK and Google Play App Bundle.

- Minimum Android version: Android 8.0 (API 26).
- Target Android version: Android 16 (API 36).
- Phone APK ABIs: ARM64 and ARMv7. x86 ABIs are excluded from the phone APK to avoid bundling emulator-only native libraries.
- Release builds use R8 code shrinking and resource shrinking.
- A stable release keystore is required to produce signed release APK/AAB artifacts. Without the release-signing secrets, CI still compiles unsigned release outputs for verification but does not publish them as installable release artifacts.

## Development status

The app is in active beta testing. A successful CI build is not a substitute for testing on physical phones, including:

- first launch and the placement flow;
- offline use before and after the optional translation model is downloaded;
- TTS playback with and without an installed offline de-DE voice;
- progress persistence after force-close and app update;
- light and dark themes, system-bar insets and predictive back;
- installation and update behavior with a stable signing key.

## Product principles

- No advertisements.
- No forced gamification.
- No mandatory online AI subscription.
- Clear separation between guided scripted dialogues and any future AI features.
- Practical German and measurable long-term learning.

---

*Němčina — krok za krokem, s jistotou.*
