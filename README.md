# AndroidEmbedded

Collection of Android utilities and integration modules for communicating with and testing embedded devices (Inertia, UartInterface, VirtualPad, BLE/USB serial, and OpticalOutput).

## Projects

This repository contains two independent Gradle projects:

- `library/` (`com.dogecoding:android-embedded`) — Standalone reusable Android library project (`minSdk 28`, `compileSdk 36`, Java/Kotlin JVM 11).
- `sample/` (`com.dogecoding.android_embedded.sample`) — Standalone showcase & firmware validation app that consumes `../library` via Gradle composite build (just like external consumer apps), featuring the generic **OpticalOutput Scanner** bench pairing with `Inertia`'s `OpticalOutputLed` and `IntegerRay`'s `OpticalOutputStrip`.

## Consuming `library/` via Gradle Composite Build

`library/` owns its own Gradle wrapper and `gradle/libs.versions.toml`. Consuming apps include it directly via `includeBuild(...)` in their `settings.gradle.kts` without duplicating library dependencies into their own version catalogs:

```kotlin
// settings.gradle.kts
includeBuild("C:/Git/AndroidEmbedded/library") {
    dependencySubstitution {
        substitute(module("com.dogecoding:android-embedded")).using(project(":"))
    }
}
```

```kotlin
// app/build.gradle.kts
dependencies {
    implementation("com.dogecoding:android-embedded")
}
```

## Embedded Integrations

### Inertia

Embedded Library: https://github.com/GitMoDu/Inertia

- **OpticalOutput (`inertia.components.optical_output`)**:
  - CameraX high-FPS capture (`CameraCaptureController`, `OpticalFrameAnalyzer`, `GyroMotionTracker`)
  - Discovery v1 (`1 0 1 0 1 1 0` + 5-cell balanced 4B/5B profile + 100 ms handover) + generalized `N`-lane Direct-NRZ DC-balanced 4B/5B monochrome (`0x00..0x06`) and RGB color-laned (`0x08..0x0E`) protocol decoders (`FourBFiveB`, `FourBFiveBDecoder`, `ParallelLaneDecoder`, `RgbPrototypeDemapper`, `PacketFramer`, `OpticalOutputPacket`, `OpticalReceiverPipeline`)
  - Strip tracking, ROI sampling, and viewfinder overlay (`OpticalStripTracker`, `RoiBlobSampler`, `BlobOverlayView`)
- **Odometry & Versioned Records (`inertia.components.odometry`, `inertia.components.storage.versioned_record`, `inertia.core.checksum`)**:
  - `Fletcher16`, `Fletcher32`, `VersionedRecordCodec`, `OdometryBase`, `OdometryRecordParser`, `TextDate`
- **Logging, Replay & Surfaces (`inertia.components.log`, `inertia.components.replay`, `inertia.components.surface`)**:
  - Structured log models, formatters, Room log storage, `LogView`, replay recording, and payload surfaces

### Uart Interface

Embedded Library: https://github.com/GitMoDu/UartInterface

- Interface ViewModel with configurable messenger parameters
- Hardware serial (UART) connection management and async request/reply helpers

### VirtualPad

Embedded Library: https://github.com/GitMoDu/VirtualPad

- Android native gamepad/controller mapping and scheduled task updater utilities

## Android-Side Support Components

- **BLE & USB Serial (`serial`)**: Nordic BLE scanner/connection dialog/ViewModel and USB serial transport helpers
- **Cloud Storage (`android_components.cloud`)**: Google Drive and Microsoft OneDrive file sync abstractions, plus `CloudConfigChecker` runtime OAuth config validation & diagnostics
- **Secure Local Storage (`android_core.shared_preferences`)**: Tink-backed encrypted SharedPreferences
- **Haptics & Custom Views (`android_core.haptic`, `android_components.custom_views`)**: Haptic engine helpers and 3D `OrientationVisualizerView`

## Building & Testing Standalone

Open either `library/` or `sample/` directly in Android Studio, or run from their directories:

```powershell
# Library unit tests
cd library
.\gradlew testDebugUnitTest

# Sample app (consumes ../library via composite build)
cd sample
.\gradlew assembleDebug testDebugUnitTest
```
