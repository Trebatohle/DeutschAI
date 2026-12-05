# Firebase setup for Google-account cloud backup

The app remains fully usable without an account. Google sign-in and cloud backup are enabled only after a Firebase project is connected.

## 1. Create and configure the Firebase project

1. Open the [Firebase Console](https://console.firebase.google.com/) and create a project for Němčina na jistotu.
2. Add an Android app with the exact package name `com.deutschai.app`.
3. In the Firebase project settings, add the SHA-1 signing certificate fingerprint for the build you intend to test. For a local Android Studio debug build, run `gradle :app:signingReport` and copy the SHA-1 value from the `debug` variant.
4. In **Authentication → Sign-in method**, enable **Google** and choose a support email.
5. In **Firestore Database**, create a database. Choose a production-mode configuration; the rules in this repository are intended to protect the data.

Google sign-in uses Firebase Authentication and Android Credential Manager. The app uses the Google account only to authenticate the user; it does not request Gmail or Google Drive access.

## 2. Install the Firebase client configuration

1. In Firebase project settings, open the registered Android app and download the updated `google-services.json` after enabling Google sign-in.
2. Place the file at `app/google-services.json` in a local checkout. The file is deliberately ignored by Git and must not be committed to this public repository.
3. For GitHub Actions builds, add a repository Actions secret named `FIREBASE_GOOGLE_SERVICES_JSON` and paste the complete contents of that JSON file into the secret. CI writes it into the app module only for the duration of the build.

Without this file, the project still compiles and the app stays local-only; the Google sign-in UI explains that cloud setup is not yet connected.

### Important note about beta APK signing

GitHub-hosted CI creates a temporary Android debug signing key unless a stable key is configured. Its SHA-1 can therefore change between CI runs. A Google sign-in configuration tied to one CI debug APK may not authenticate a later debug APK. For repeatable beta testing, use a stable local debug keystore or configure a stable signing key; before a public release, register the release certificate SHA-1 in Firebase as well.

## 3. Deploy the Firestore security rules

The app stores data only below these per-user paths:

- `users/{uid}/backup/current` — metadata for the active snapshot.
- `users/{uid}/backup_chunks/{generation}-{index}` — snapshot chunks.

The client receives access only when the authenticated Firebase UID matches the UID in the document path. The rules also validate the snapshot metadata and chunk payload shape.

Deploy the checked-in rules from the repository root with the Firebase CLI:

```bash
firebase deploy --only firestore:rules --project <FIREBASE_PROJECT_ID>
```

Replace `<FIREBASE_PROJECT_ID>` with the project ID shown in Firebase project settings. Alternatively, copy `firestore.rules` into **Firestore Database → Rules** in the Firebase Console and publish it. Do not use open test-mode rules.

## 4. How automatic synchronization behaves

- Progress continues to be stored locally first. No sign-in is required for studying.
- Once a Google account is signed in, local changes queue a WorkManager job.
- The job runs only on an **unmetered** connection (normally Wi-Fi). A Wi-Fi network marked as metered by Android will not be used.
- The first device uploads its current progress if the cloud is empty.
- A clean new installation with no saved learning entries restores the existing cloud snapshot automatically after sign-in.
- If both the phone and cloud contain learning data that differs, the app asks whether to restore the cloud snapshot or upload local progress. It never silently overwrites existing progress.
- Every snapshot is validated and split into bounded chunks. A SHA-256 checksum is checked before restoring it.
- Firestore access is restricted by the rules above to the signed-in user's own UID.

The emergency JSON export/import remains available inside the cloud backup screen as a fallback.
