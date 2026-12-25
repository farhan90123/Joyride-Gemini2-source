# Joyride Gemini Edition

An independent community fork of [Joyride by fun.inc](https://github.com/fundotinc/joyride), maintained here by [farhan90123](https://github.com/farhan90123). This edition replaces the original OpenAI/Skydive backend with Google's Gemini API and supports multiple Gemini API keys.

This project is not affiliated with or endorsed by fun.inc, Google, or OpenAI. Original Joyride copyright notices and license terms are retained; see [LICENSE](LICENSE).

## Download

Get this edition's releases from the [Joyride Gemini releases page](https://github.com/farhan90123/Joyride-Gemini2-source/releases). The latest release does not currently have an APK attached. No APK download is available from this repository until a signed build is uploaded here.

Current source version: **1.0.1-gemini** (version code **30**).

## What it does

- Uses the Google Gemini API; no ChatGPT account or OpenAI subscription is required.
- Allows multiple Gemini API keys and routes requests across eligible keys, with bounded retries and backoff for rate limits and transient errors.
- Uses Android Accessibility to observe and control the screen, with semantic UI tools and screenshot analysis.
- Supports voice sessions, a home-screen widget, and a Quick Settings tile.
- Encrypts saved API keys on-device with Android Keystore.

Joyride can send screen content and microphone audio to Google when a session is active. Review Google's terms and privacy settings, and avoid sharing sensitive information.

## Requirements and setup

- Android 13 or later on an ARM 32-bit or 64-bit device.
- One or more Gemini API keys from [Google AI Studio](https://aistudio.google.com/apikey).
- Android Accessibility and screen-capture permissions; microphone permission is needed for voice input.

1. Install the APK from this repository's Releases page when one is available.
2. Add a Gemini API key in Joyride's onboarding or settings. Keys are stored encrypted on-device.
3. Enable **Joyride Controls** in Android's Accessibility settings.
4. Start Joyride and approve screen capture. Grant microphone access if you want to speak to the agent.

## Build from source

Use JDK 21, Android SDK 37, and Android Build Tools 37.0.0 (36.0.0 is also supported by the release script). Set `JAVA_HOME` and `ANDROID_HOME`.

```sh
bash ./gradlew assembleDebug
bash ./gradlew testDebugUnitTest lintRelease
node --test tests/*.test.mjs
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Release builds

To create a signed release APK, place `release.p12` and a one-line `password` file in `~/.local/share/skydroid`, or set `SKYDROID_KEY_DIR` to another directory. The keystore alias is `skydroid`. Run:

```sh
bash ./scripts/release.sh
```

Attach `joyride.apk` and `joyride.apk.sha256` from `app/build/outputs/apk/release/` to a release in this repository. Do not commit keystores, passwords, or API keys.

## Attribution

Joyride Gemini Edition builds on the open-source Android project [fundotinc/joyride](https://github.com/fundotinc/joyride). The original project and its contributors retain their respective copyrights; this fork's changes and Gemini integration are maintained in this repository under the applicable license terms.
