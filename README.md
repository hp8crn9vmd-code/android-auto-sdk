# Android Auto SDK

Standalone Kotlin/JVM implementation of the phone side of Android Auto
Projection (AAP), extracted from AARE. The `:aap` module targets JVM 17 and
includes AAP framing, TLS session setup, service discovery, channel management,
Protobuf definitions, and handlers for media, input, sensors, and navigation.

## Build and test

Install JDK 17 or newer and run:

```sh
./gradlew :aap:build
```

The build generates the Java Lite Protobuf classes and packages
`aap/build/libs/aap.jar`. The test suite includes a virtual head unit that
exercises the phone-side session over loopback TCP.

## Integrate with an Android application

Include `aap/` as a Gradle subproject, carrying over its Kotlin, Protobuf, and
version catalog configuration. Add `implementation(project(":aap"))` to
the Android app. Start with these entry points in `net.prototux.aare.aap`:

1. Use `SocketTransport` for an existing TCP connection or implement
   `Transport` over the Android USB accessory streams. The `wireless` package
   contains the Wi-Fi Projection Protocol bootstrap. Android Bluetooth and
   Wi-Fi connection management belongs to the application.
2. Create an `AapSession` with the transport, a `PhoneIdentity`, a
   `PhoneDescription`, and your `Callbacks`. Call `start()` to establish the
   session and `stop()` to request orderly teardown.
3. In `onServiceDiscovery`, select the supported services. Use
   `VideoChannel` to send encoded video and `InputChannel` to receive
   touch and button events. Screen rendering, display capture, and encoding
   belong to the application.

The integration supplies the phone's TLS identity. Peer authentication uses
platform trust by default, or the certificate pins supplied through
`SessionOptions`. Application messages received in plaintext after TLS is
established are discarded. Older head units that send service discovery in
plaintext will therefore time out during discovery.

## Source and license

The module and Gradle wrapper were extracted from [AARE at
`9a82bb0`](https://github.com/prototux/AARE/tree/9a82bb056faf87413f98d423982bdc592669ccd6).
The standalone build and peer-authentication behavior were adapted for this
SDK. The project is distributed under the [GNU GPL v3](LICENSE).
See the [schema notice](aap/src/main/proto/NOTICE.md) for AASDK attribution.
