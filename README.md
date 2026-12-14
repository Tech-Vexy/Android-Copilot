# Android Copilot

Android Copilot is a Kotlin assistant for Android with a floating overlay, voice
interaction, and tools for common device actions.

## Features

- Floating assistant bubble and chat interface.
- Voice input via Android `SpeechRecognizer` and text-to-speech responses;
- All assistant inference uses Koog with a configurable OpenAI-compatible cloud
  provider. NVIDIA NIM is the default endpoint; the provider, model, and API key
  can be changed in Settings → Integrations.
- Streamed chat and device tools use the existing accessibility flow and
  confirmation safeguards. Provider-specific web grounding and code execution
  are not enabled.
- Device actions such as launching apps, interacting with the focused text field,
  controlling supported settings, and managing notifications.
- Contact, call, SMS, and media actions where supported and permitted.
- Device-admin capabilities: screen lock for any user-granted device admin,
  and reboot/shutdown/wipe when the app is provisioned as device/profile owner
  or the Shizuku bridge is running.
- Saved workflows, memory, chat history, workflow run logs, and tool
  reliability stats, plus a configurable Privacy Shield.
- Confirmation before app launches, settings changes, and other sensitive actions.

Android limits what ordinary apps can control. Copilot opens system settings
panels when Android restricts a direct change, and can start or stop only its own
background service—not services owned by other apps.

## Requirements

- Android Studio or another Android development environment with JDK 17.
- Android SDK 36 (the app compiles with SDK 36, targets SDK 35, and supports
  Android 8.0 / API 26 and later).
- An API key and model available from an OpenAI-compatible inference provider.

## Configure and run

1. Build and install a debug APK:

   ```sh
   ./gradlew assembleDebug
   ./gradlew installDebug
   ```

2. Open Settings → Integrations and set your OpenAI-compatible base URL, model
   ID, and API key. NVIDIA NIM defaults to
   `https://integrate.api.nvidia.com/v1`. Chat requests try the configured
   model first, then fall back through the built-in model list
   (`inkling-2-mini`, `inkling-2-small`, `kimi-k3_1-pro`,
   `nemotron-3.5-bolt-e4b`); non-streaming decision calls (memory distillation,
   content tools) prefer `perplexity-ai/pplx-decider-v1-3` with the same
   fallbacks. Fallback only happens before any tokens reach the user.

Crash reporting and agent performance tracing (Sentry) are optional: set the
`SENTRY_DSN` environment variable at build time to enable them. Without a DSN
the SDK stays disabled and all tracing calls are no-ops.

Agent tracing follows Sentry's `gen_ai.*` span conventions: each chat turn is
a `gen_ai.invoke_agent` transaction containing `gen_ai.chat` spans (model,
token usage, time-to-first-token, finish reason, messages) and
`gen_ai.execute_tool` spans (tool name, arguments, result). Spans carry
`gen_ai.conversation.id` (the chat session UUID), so they group into Sentry's
Conversations view. Prompts, responses, and tool payloads are attached to
spans truncated at 8 KB — they are sent only to your own Sentry organization.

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

Assistant prompts are sent directly from the device to the configured provider.
The provider API key is encrypted with Android Keystore at rest. Avoid sending
credentials or other sensitive information to the assistant.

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
Release builds require Android signing secrets; see
`.github/workflows/android-apk.yml` for the expected secret names and workflow
details.

## License

See [LICENSE](LICENSE).
