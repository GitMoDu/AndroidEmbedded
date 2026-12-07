# AndroidEmbedded Sample App

Standalone demo catalog and hardware validation bench showcasing the components provided by `com.dogecoding:android-embedded`.

## Included Demos

1. **OpticalOutput Scanner** (`OpticalScannerActivity`) — CameraX + OpticalOutput v1 receiver supporting 1–64× monochrome (`0x00–0x06`) and 1–64× RGB (`0x08–0x0E`) strips, live byte counter, rolling hex preview, and generic payload / `OdometryBase` inspection.
2. **OpticalOutput Flash Transmitter** (`OpticalTransmitterActivity`) — 1-Lane (`0x00`, 16 bps) OpticalOutput v1 transmitter using the phone's rear Camera2 torch. Point a second phone running *OpticalOutput Scanner* at the flash.
3. **OpticalOutput Screen Strip Tx** (`OpticalScreenTransmitterActivity`) — Multi-lane monochrome (1–64×) and RGB color-laned (1–64×, up to 3,072 bps) high-contrast on-screen LED strip emitter.
4. **3D Orientation & Replay Recorder** (`OrientationDemoActivity`) — OpenGL ES 3 `OrientationVisualizerView` driven by live phone IMU (`TYPE_ROTATION_VECTOR`) or manual Euler sliders, paired with Room-backed `ReplayRecorder` and JSON / standalone offline HTML `ReplayExporter`.
5. **Haptic DAC Playground** (`HapticDemoActivity`) — Interactive tester for `HapticEngine` / `HapticDAC` vibration primitives and multi-step sequences.
6. **VirtualPad & Gamepad Inspector** (`VirtualPadDemoActivity`) — `VirtualPadView` live renderer, `GamepadManager` + `VirtualPadViewModel` HID controller support, `WriteVirtualPad` on-screen simulator, and raw bitmask/axis readout.
7. **Serial & COBS UART Console** (`SerialConsoleActivity`) — Virtual Loopback (zero hardware needed), USB OTG (`UsbSerial`), and BLE UART (`BleConnectDialog` / NUS / Vollgo6328) paired with `SerialDebugView` and `UartMessenger` (COBS + Fletcher-16 framing).
8. **Cloud Sync Status & Setup** (`CloudDemoActivity`) — Out-of-the-box `CloudStatusView` animation preview, runtime config diagnostics with automatic signing fingerprints, and live Google Drive / Microsoft OneDrive sign-in & quota check via `CloudStorageViewModel`.

---

## Configuring Cloud Sync (Google Drive & OneDrive)

The `Cloud Sync Status & Setup` screen works out-of-the-box for previewing `CloudStatusView` states and inspecting missing credentials. It also displays your installed APK's **package name**, **SHA-1 fingerprint**, and **MSAL Base64 signature hash** with one-tap copy buttons.

To enable live OAuth sign-in, override the library's placeholder config files in `sample/` (do **not** commit personal credentials):

### Option A: Google Drive (`assets/google-services.json`)

1. Open [Google Cloud Console](https://console.cloud.google.com/) and enable the **Google Drive API**.
2. Create an **OAuth 2.0 Client ID (Android)** using:
   - Package name: `com.dogecoding.android_embedded.sample`
   - SHA-1 certificate fingerprint: copy directly from the *Cloud Sync Status & Setup* screen in the app (or run `./gradlew signingReport`).
3. Create an **OAuth 2.0 Client ID (Web application)** in the same GCP project — Credential Manager uses this Web Client ID.
4. Create `sample/src/main/assets/google-services.json`:

```json
{
  "web": {
    "client_id": "PASTE_YOUR_WEB_OAUTH_CLIENT_ID.apps.googleusercontent.com"
  }
}
```

### Option B: Microsoft OneDrive (`res/raw/auth_config_single_account.json` + Manifest)

1. Open [Microsoft Entra Admin Center](https://entra.microsoft.com/) → **App registrations** → **New registration** (*Accounts in any organizational directory and personal Microsoft accounts*).
2. Under **Authentication** → **Add a platform** → **Android**, enter:
   - Package name: `com.dogecoding.android_embedded.sample`
   - Signature hash (Base64): copy directly from the *Cloud Sync Status & Setup* screen in the app.
3. Under **API permissions**, add delegated Microsoft Graph permission **`Files.ReadWrite`**.
4. Create `sample/src/main/res/raw/auth_config_single_account.json`:

```json
{
  "client_id": "PASTE_YOUR_ENTRA_APPLICATION_CLIENT_ID",
  "authorization_user_agent": "DEFAULT",
  "account_mode": "SINGLE",
  "redirect_uri": "msauth://com.dogecoding.android_embedded.sample/YOUR_BASE64_SIGNATURE_HASH",
  "authorities": [
    {
      "type": "AAD",
      "audience": {
        "type": "AzureADandPersonalMicrosoftAccount",
        "tenant_id": "common"
      },
      "default": true
    }
  ]
}
```

5. Register MSAL's redirect activity inside `<application>` in `sample/src/main/AndroidManifest.xml`:

```xml
<activity
    android:name="com.microsoft.identity.client.BrowserTabActivity"
    android:exported="true">
    <intent-filter>
        <action android:name="android.intent.action.VIEW" />
        <category android:name="android.intent.category.DEFAULT" />
        <category android:name="android.intent.category.BROWSABLE" />
        <data
            android:scheme="msauth"
            android:host="com.dogecoding.android_embedded.sample"
            android:path="/YOUR_BASE64_SIGNATURE_HASH" />
    </intent-filter>
</activity>
```

Rebuild and install the sample app — the on-app diagnostics card will automatically flip from `PLACEHOLDER` / `INVALID` to `CONFIGURED`.
