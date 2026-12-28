# Android Auto SDK

Implement phone-side Android Auto Projection (AAP) in an Android app. The
SDK exposes media channels and car input to the app, or captures video from
an Android screen with the user's MediaProjection consent.

## Modules

| Module | Artifact | Purpose |
| --- | --- | --- |
| [`:aap`](aap) | `auto.phone:aap:0.1.0` | Pure Kotlin/JVM protocol engine. AAP framing, TLS, service discovery, media and input channels, WPP bootstrap and Protobuf definitions. |
| [`:sdk`](sdk) | `auto.phone:android-auto-sdk:0.1.0` | Android AAR. USB accessory, TCP and native wireless routes, session lifecycle, AVC/PCM APIs, screen capture, input reports, guidance and media status for the car's displays, and optional car sensors/mic. |

[`example`](example) is a small app that projects the phone's screen and sound
to a head unit on the desktop. [`tools/emulator`](tools/emulator) tests it on
an Android emulator. Neither is published.

## Build

Use JDK 17+, Android SDK 35, and Android Build Tools 36.0.0. The Android
library targets devices on Android 10 (API 29) or later.

```sh
./gradlew :aap:test :sdk:test :sdk:assembleRelease
./gradlew :aap:publishToMavenLocal :sdk:publishToMavenLocal
```

The outputs are `sdk/build/outputs/aar/sdk-release.aar` and
`aap/build/libs/aap-0.1.0.jar`. Prefer the Maven artifacts so Gradle can
resolve their transitive dependencies automatically.

## Integrate

Start with the [integration guide](docs/INTEGRATION.md) for the SDK API,
permissions, certificate trust, and NewEra-style encoded-frame integration.
Video is H.264. The application can supply PCM audio and receive car
microphone PCM on supported head units. The built-in screen-capture helper
captures video and, if asked, the sound of the phone's apps. The host
controls video content and input dispatch.

The protocol and SDK test suites use a simulated head unit. CI also runs the
example app on Android 10 and Android 15 emulators, and checks consent, the
encoded picture, touch, sound, a layout change and a reconnect:

```sh
./gradlew :emulator:installDist :example:assembleDebug
tools/emulator/run.sh   # needs a running pixel_2 emulator, adb and ffmpeg
```

No test here uses a real car. USB accessory
and native wireless routes require validation on the Android device and
head unit you intend to support. The host supplies an authorized phone
identity. Head units that only accept partner-issued identities or require
plaintext service discovery after TLS can refuse a session.

## Source and license

The protocol engine and Gradle wrapper were extracted from [AARE at
`9a82bb0`](https://github.com/prototux/AARE/tree/9a82bb056faf87413f98d423982bdc592669ccd6).
The standalone build and peer-authentication behavior were adapted for this
SDK. The project is distributed under the [GNU GPL v3](LICENSE).
The margin and touch rules (`VideoLayout`, `CarTouch`), the timing of
captured sound (`PlaybackFeed`), the guidance messages (`Guidance`) and the
bitrate control (`AdaptiveBitrate`) are adapted from
[AARE at `56ffb52`](https://github.com/prototux/AARE), and the GL drawing in
`FrameCompositor` from DroidCar, Copyright (C) 2026 ezn24. Both are under the
GPL.
See the [schema notice](aap/src/main/proto/NOTICE.md) for AASDK attribution.
