# Integrate the Android Auto phone SDK

The [example app](../example) puts these steps together for screen capture.

## Add the artifacts

Build with JDK 17 or newer, Android platform 35, and Build Tools 36.0.0. The
runtime requires Android 10 (API 29) or newer.

```sh
./gradlew :aap:publishToMavenLocal :sdk:publishToMavenLocal
```

Put `mavenLocal()`, `google()`, and `mavenCentral()` in the host's
`dependencyResolutionManagement.repositories`. Then add this to the app:

```kotlin
dependencies {
    implementation("auto.phone:android-auto-sdk:0.1.0")
}
```

The AAR resolves the protocol engine JAR and its dependencies via Maven
metadata. See the [module layout](../README.md#modules) for source builds.

Minified apps need no extra keep rules: the protocol engine JAR carries the R8
rule its Protobuf messages need.

## Choose a route

| Route | What the app provides |
| --- | --- |
| `Routes.usb(manager, accessory)` | An Android Auto USB accessory and permission from `UsbManager`. |
| `Routes.tcp(host, port)` | A reachable test receiver or an existing Android Auto TCP network. Optionally pass the Android `Network` to use. |
| `Routes.wireless(context, device, options)` | A paired Bluetooth device, route permissions, and Android's approval to join its local Wi-Fi. |
| `Routes.custom { ... }` | A fresh `Transport` on each invocation. The factory runs on an I/O worker and should respect interruption and use bounded waits. |

For USB, list matching accessories with `Routes.usbAccessories(usbManager)`.
Use `UsbManager.requestPermission` before starting the route, or register your
activity to receive `android.hardware.usb.action.USB_ACCESSORY_ATTACHED` with
`@xml/aa_accessory_filter` as its metadata. Handle accessory detach in the
host if you want to close a session immediately.

For TCP, declare `android.permission.INTERNET`. The SDK dials the receiver in
this route. For a receiver that dials the phone's debug server, open a
`ServerSocket` reachable over the approved development connection and pass a
fresh accepted socket through `Routes.custom { SocketTransport(...) }`.
Set a timeout on accept.

For wireless, request the permissions appropriate for your Android versions.
Declare `INTERNET`, `ACCESS_NETWORK_STATE`, `CHANGE_NETWORK_STATE`,
`ACCESS_WIFI_STATE`, and `CHANGE_WIFI_STATE`. On Android 12 or later, request
`BLUETOOTH_CONNECT`; for older versions declare the legacy Bluetooth
permissions. For local Wi-Fi connections, request `NEARBY_WIFI_DEVICES` on
Android 13 or later and use the location permission and Wi-Fi settings
required by Android 10–12 on those versions. Keep the host visible while
Android prompts to join the car's access point. `Routes.bondedWirelessHeadUnits`
lists paired devices whose cached service UUID identifies Android Auto, and
a device selected directly by the user can also be passed to the route.
For WPP, the SDK uses a private per-installation identifier and the Android
device model. You can pass your app's stable `instanceId` and display name in
`WirelessBootstrap.Options` to control this identity. The SDK routes only its
AAP socket through the car's network.

## Supply session identity

Pass your authorized TLS certificate and private key in `PhoneIdentity`.
The default verifies the peer using the platform trust store. For a bench
receiver with an independently verified leaf certificate, store its
SHA-256 fingerprint in an `AndroidPinStore` and pass the same store and
peer identifier in `ProjectionConfig`. A changed pin closes the session
with `AUTHENTICATION` and is never trusted automatically. Fingerprints are
app-private preferences. Handle their retention and backup in your app's
data policy.

```kotlin
val route = Routes.usb(usbManager, permittedAccessory)
val config = ProjectionConfig(
    identity = phoneIdentity,
    phone = PhoneDescription("My phone", "My app", instanceId = installId),
    retries = 2,
)
val session = ProjectionSession.start(route, config, object : ProjectionListener {
    override fun onEvent(event: ProjectionEvent) {
        // Connecting, Connected, Retrying, or Closed.
    }

    override fun onVideoFormat(session: ProjectionSession, format: VideoFormat) {
        // Configure your encoder. Send AVC parameter sets with sendVideoConfig.
    }

    override fun onKeyFrameNeeded() {
        // Ask your encoder for a key frame after congestion.
    }

    override fun onInput(report: InputReport) {
        // Forward permitted touch and keys to your own UI.
    }
})
```

The listener runs on an SDK worker, in order. Post UI operations to the
main thread and return quickly. The host owns gesture state and should
cancel active gestures on focus loss, retry, and close. The SDK delivers
raw input reports.

### Margins and touch

A car can show less than the whole video frame. A 1920x720 screen, for
example, can ask for 1920x1080 frames with 360 rows of margin.
`VideoFormat.layout` gives the part the car shows (`visible`) and the part
that also stays clear of what the car draws on top (`content`). Encode the
whole frame and keep your UI inside `content`. `onVideoLayout` reports a
change during the stream.

`onCarTouch` supplies the matching touch mapper after each format and
layout. Pass it the raw coordinates from an input report. `toFrame` returns
a point in the video frame. `toScreen` returns a point on a phone screen
shown by `ScreenCapture`, or null beside it:

```kotlin
override fun onCarTouch(touch: CarTouch) { carTouch = touch }

override fun onInput(report: InputReport) {
    val pointer = report.touchEvent.pointerDataList.firstOrNull() ?: return
    val point = carTouch.toScreen(pointer.x, pointer.y, screenWidth, screenHeight) ?: return
    // Dispatch it to your UI.
}
```

For an app with an existing encoder, send Annex B AVC access units with
`sendVideo(data, presentationTimeUs, keyFrame)`. Honor the chosen dimensions
and frame rate, and request a fresh key frame when focus returns.
`sendVideo` copies the payload, and the engine bounds its media backlog.
`diagnostics()` provides the current event and video queue/ACK counters.
To follow the speed of the link, create an `AdaptiveBitrate` in each
`onVideoFormat`, call its `onFrame(session)` after every `sendVideo`, and give
your encoder the bitrates it applies. `ScreenCapture` does this by itself,
below a maximum that you can set with `bitRate`.
Enable audio streams explicitly in `ProjectionConfig`. Feed PCM in the
reported format after the stream and focus are ready. Use the car microphone
only after enabling the channel and asking for it with `requestMicrophone`.
Other low-level channel handlers are available in `:aap`.

### Guidance and media on the car's own displays

Set `carNavigation` or `carNowPlaying` in `ProjectionConfig` to open those
channels on cars that have them. Then, from any thread:

```kotlin
session.showGuidance(Guidance(
    NavigationType.TURN_NORMAL_LEFT, road = "Main Street", instruction = "Turn left",
    distance = TravelDistance(350.0, DistanceUnits.METERS), secondsToTurn = 25,
))
session.endGuidance()

session.showNowPlaying(NowPlaying("Song", "Artist", "Album", durationSeconds = 200))
session.showPlayback(PlaybackState(MediaPlaybackStatus.State.PLAYING, positionSeconds = 42))
```

The SDK keeps to the car's rate limit, converts guidance for older cars, and
sends the last state again after a reconnect. `onNavigationDisplay` gives the
size of turn image a cluster wants, if any. Images must be PNG.

## Optional Android screen capture

Start and promote the host's foreground service with Android's
`mediaProjection` service type, request screen capture via
`MediaProjectionManager`, and obtain the consented `MediaProjection`.
Declare the platform foreground service permissions required by your
target version. Then use:

```kotlin
val session = ScreenCapture.start(
    consentedProjection,
    resources.displayMetrics.densityDpi,
    route,
    config,
    listener,
    onCaptureError = { error -> showCaptureFailure(error) },
)
```

`ScreenCapture` owns that consented projection and its AVC encoder. It
reuses one virtual display across retries to honor Android 14+ consent
rules. The screen is drawn into the layout's `content` area, so margins do
not cut it. If your app already owns its desktop surface, as NewEra does,
use the encoded-frame API. Application input dispatch remains in the host.

To send what the phone's apps play as well, pass `playbackAudio = true`,
include `AUDIO_STREAM_MEDIA` in `ProjectionConfig.audioStreams`, and hold the
`RECORD_AUDIO` permission. The SDK then opens the car's media stream when
sound starts and gives audio focus back after three seconds of silence, so
do not control that stream or its focus yourself. Android leaves out calls
and apps that forbid capture, and the phone's own speaker keeps playing. An
audio failure is reported to `onCaptureError` without ending the video.

Call `session.close()` to finish. It is idempotent and sends an orderly
goodbye for an established session. Retry is opt-in and applies to link
loss or timeout, with fresh route resources and capped backoff. Permission
refusals, rejected authentication, and orderly remote closure are final.
