# AndroidEmbedded

Collection of Android utilities and integration modules for communicating with and testing embedded devices (Inertia, UartInterface, VirtualPad, BLE/USB serial, and SmokeSignals).

## Projects

This repository contains two independent Gradle projects:

- `library/` (`com.dogecoding:android-embedded`) — Standalone reusable Android library project (`minSdk 28`, `compileSdk 36`, Java/Kotlin JVM 11).
- `sample/` (`com.dogecoding.android_embedded.sample`) — Standalone showcase & firmware validation app that consumes `../library` via Gradle composite build (just like external consumer apps), featuring the generic **SmokeSignals Optical Scanner** bench pairing with `Inertia::Components::SmokeSignals::Optical` transmitters.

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

### MicroPrimitive

Embedded Library: https://github.com/GitMoDu/MicroPrimitive

- **Checksums (`micro_primitive.checksum`)**: `Fletcher16` (`Calculator16`) and `Fletcher32` (`Calculator32`) with streaming updates, saved state, and non-destructive digests
- **Encoding (`micro_primitive.encoding`)**: `Cobs` (Consistent Overhead Byte Stuffing), `Uleb128`, and `Sleb128`
- **Line Coding (`micro_primitive.line_coding`)**: `FourBFiveBCodebook`, `StandardFourBFiveBCodebook`, and `FourBFiveBCodec`

### Inertia

Embedded Library: https://github.com/GitMoDu/Inertia

- **CompactFieldStream (`inertia.components.compact_field_stream`)**:
  - Streaming encoder/decoder (`CompactFieldStreamEncoder`, `CompactFieldStreamDecoder`), provisional vocabulary (`CfsConcept`, `CfsNumeric`, `CfsMeta`), and immutable tree parser & pretty formatter (`CompactFieldStreamDocument`) mirroring `Inertia/src/Components/CompactFieldStream/`
- **SmokeSignals (`inertia.components.smoke_signals`, `inertia.components.smoke_signals.optical`)**:
  - Transport-agnostic Layer 1 packet & receiver lifecycle contracts (`SmokeSignalMedium`, `SmokeSignalPacket`, `ReceiverStatus`, `ScannerEventKind`, `ScannerNotificationEvent`) leaving room for future `smoke_signals.acoustic` transports
  - Optical CameraX high-FPS capture (`CameraCaptureController`, `OpticalFrameAnalyzer`, `GyroMotionTracker`)
  - Discovery v1 (`1 0 1 0 1 1 0` + 5-cell balanced 4B/5B profile + 100 ms handover) + generalized `N`-lane Direct-NRZ DC-balanced 4B/5B monochrome (`0x00..0x06`) and RGB color-laned (`0x08..0x0E`) protocol decoders (`FourBFiveB`, `FourBFiveBDecoder`, `ParallelLaneDecoder`, `RgbPrototypeDemapper`, `PacketFramer`, `OpticalProtocol`, `CapturedOpticalPacket`, `OpticalReceiverPipeline`)
  - Strip tracking, ROI sampling, and viewfinder overlay (`OpticalStripTracker`, `RoiBlobSampler`, `BlobOverlayView`)
- **Odometry & Versioned Records (`inertia.components.odometry`, `inertia.components.storage.versioned_record`)**:
  - `VersionedRecordCodec`, `OdometryBase`, `OdometryRecordParser`, `TextDate`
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
