# Android Copilot

Android Copilot is a Kotlin assistant for Android with a floating overlay, voice
interaction, and tools for common device actions.

## Features

- Floating assistant bubble and chat interface.
- Voice input via Android `SpeechRecognizer` and text-to-speech responses;
  Gemini Live sessions are not enabled.
- All assistant inference uses Gemini 4 Hydrogen in the cloud, including
  streamed chat, one-shot responses, grounded search, and screen interaction.
  Screen interaction and screenshot interpretation use the app's existing
  accessibility tools and their confirmation safeguards.
- Device actions such as launching apps, interacting with the focused text field,
  controlling supported settings, and managing notifications.
- Contact, call, SMS, and media actions where supported and permitted.
- Device-admin capabilities: screen lock for any user-granted device admin,
  and reboot/shutdown/wipe when the app is provisioned as device/profile owner
  or the Shizuku bridge is running.
- Saved workflows, memory, and a configurable Privacy Shield.
- Confirmation before app launches, settings changes, and other sensitive actions.

Android limits what ordinary apps can control. Copilot opens system settings
panels when Android restricts a direct change, and can start or stop only its own
background service—not services owned by other apps.

## Requirements

- Android Studio or another Android development environment with JDK 17.
- Android SDK 36 (the app compiles with SDK 36, targets SDK 35, and supports
  Android 8.0 / API 26 and later).
- A Firebase project configured for Firebase AI Logic with the Agent Platform
  Gemini API backend (formerly Vertex AI), not the Gemini Developer API through
  Google AI Studio.

## Configure and run

1. Register an Android app with application ID `com.copilot.android` in your
   Firebase project and enable Firebase AI Logic with the Agent Platform Gemini
   API backend (formerly Vertex AI).
2. Download that app's `google-services.json` into `app/google-services.json`.
   This file is ignored by Git; do not commit it.
3. Build and install a debug APK:

   ```sh
   ./gradlew assembleDebug
   ./gradlew installDebug
   ```

On first launch, follow onboarding and grant only the permissions needed for the
features you want. Accessibility, notification-listener, and display-over-other-
apps access are enabled through Android settings. Microphone, contacts, calling,
and SMS use Android runtime permissions. Device admin is an optional grant that
enables screen locking; full reboot, shutdown, and wipe require device-owner
provisioning or Shizuku.

## Permissions and privacy

The Accessibility Service can inspect visible UI text and interact with controls
in other apps, including entering text into the currently focused field. The
Notification Listener can read and manage notifications. Enable these system
privileges only if you are comfortable with their access.

The Privacy Shield blocks screen inspection and UI automation for built-in
sensitive apps and apps you add to the protected list. It also excludes
notifications from protected apps and redacts detected one-time verification
codes. Screens marked secure by Android are not captured or inspected.

Assistant prompts and screenshots may be sent to Gemini 4 Hydrogen in the cloud;
web search and URL reading use cloud services. Avoid sending credentials or
other sensitive information to the assistant.

## Background reliability

The overlay runs in a sticky foreground service and is requested again after
device boot when overlay access is available. Voice capture uses a separate
microphone foreground service only while processing a user-requested voice
command, so the boot-started overlay service does not claim microphone access.
Android may still stop an app under memory pressure, and users' force-stop or
device-specific battery controls cannot be overridden by an ordinary app.

## Tests and CI

Run unit tests with:

```sh
./gradlew testDebugUnitTest
```

The **Android APK** GitHub Actions workflow runs tests and builds ABI-specific
debug APKs for pull requests. It uploads the APKs as workflow artifacts.
Release builds require repository secrets for Firebase configuration and
Android signing; see `.github/workflows/android-apk.yml` for the expected secret
names and workflow details.

## License

See [LICENSE](LICENSE).
