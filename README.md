# AudioCompanion for Spigen Audio

A lightweight, bug-free Android companion app and **2×4 Home Screen Widget** for Spigen Audio headphones and earbuds — built to solve the disconnects, broken reconnects, and disappearing EQ tabs in the official app, while adding instant one-tap ANC, EQ, and Gaming Mode controls right on your home screen.

---

## Download the App (Android)

You do **not** need to build any code or use developer tools. Just download and install the APK directly on your Android phone:

### [**Download AudioCompanion v1.0.0 (APK)**](https://github.com/jatin04-boop/spigen-audio-companion/releases/latest/download/AudioCompanion-v1.0.0.apk)

> *(Direct 2.3 MB Android APK • Android 8.0+ / API 26+ • Also listed on the [Releases page](https://github.com/jatin04-boop/spigen-audio-companion/releases))*

**Quick 3-Step Install:**
1. Tap the **Download AudioCompanion v1.0.0 (APK)** link above on your phone.
2. Open the downloaded `.apk` file and tap **Install** (if Android asks, enable *"Install unknown apps"* for your browser).
3. Open **AudioCompanion**, allow Bluetooth permissions, and turn your Spigen headphones on — it will detect your model and connect automatically.

---

> [!CAUTION]
> **Important Things to Know Before Using This App**
>
> - **Close the official Spigen Audio app before connecting:** Bluetooth Low Energy (BLE) headphones only hold **one active control link** cleanly at a time. If the official Spigen Audio app is running in the background, swipe it away from Recent Apps so connections do not collide. *(Keep the official app installed only if you ever need firmware OTA updates.)*
> - **Supported Spigen headsets only:** This app intentionally blocks non-Spigen Bluetooth devices. It only connects to the 4 official Spigen Audio models (`SA-HP P10`, `SA-TW S10`, `SA-TW P20`, `SA-TW P10`).
> - **Hardware testing status:** Tested live on physical **`SA-HP P10`** headphones. The three earbud models (`SA-TW S10`, `SA-TW P20`, `SA-TW P10`) are mapped from the protocol specs and remain in **Beta**.
> - **Permissions needed:** Allow **Nearby Devices / Bluetooth** (and Location on Android 8–11) so Android lets the app scan and keep your widget linked cleanly.
> - **Disclaimer:** This is an independent, unofficial open-source project and is **not affiliated with, endorsed by, or maintained by Spigen Inc.**

---

## 2×4 Home Screen Widget

Switch ANC modes, switch EQs, toggle Low-Latency Gaming Mode, and import your headset's active EQ without even opening the app. The widget automatically adapts to your phone's **System Dark & Light Mode**.

![2x4 Home Screen Widget Dark and Light Showcase](docs/images/widget-showcase.png)

![How Every Control on the Widget Works](docs/images/widget-anatomy.png)

- **Dynamic Battery Indicator:** Both the headset silhouette icon (Over-Ear Headphones or TWS Earbuds) and battery percentage automatically change color based on charge level (**Green** `60–100%`, **Amber** `21–59%`, **Red** `≤ 20%`).
- **Customizable Quick Slots (Zero Clutter):** Inside the app, tap **Customize ANC & EQ** (or configure right when placing the widget) to pick your favorite **4 ANC modes** and **4 EQs**. No horizontal swipe fights with your launcher and no cut-off labels.
- **Tap-to-Cycle Strength:** On models with multi-level ANC scenes (**Noisy**, **Commuting**, **Indoor**), tapping an already active circle cycles **Low (`L`) → Mid (`M`) → High (`H`)**.

---

## How the App Works

1. **Automatic Headset Detection (`Status` tab):**  
   When opened, the app scans active GATT links, paired Bluetooth devices, and Spigen BLE advertisements (`CompanyID = 21036`), automatically recognizes your exact model, and connects cleanly.
2. **Sound & Noise Control (`Sound` tab):**  
   Switch between **Music mode** and **Game mode**, tap any built-in or custom EQ tile (`Default`, `Pop`, `Bass`, `Rock`, `Soft`, `Classic`, or your saved profiles), tune all 10 bands under **Customization**, and switch **Multi-Mode ANC**, **Transparency**, **Normal**, and deep environment scenes (`Adaptive`, `Noisy`, `Commuting`, `Indoor`, `Anti-wind noise`).
3. **1-Tap EQ Import (No JSON Files Needed):**  
   If you tuned a custom EQ in the official app (or already have one loaded on your headphones), disconnect the official app, connect here, and tap **Import** (or the **`↓`** icon on the widget). AudioCompanion reads the exact 10-band curve straight out of your headphones' chip memory and saves it locally — pinning it straight to your widget too.
4. **Customize Your Widget (`Widget` / `Status` tab):**  
   Tap **Customize ANC & EQ** to choose which 4 ANC modes and 4 EQs appear on your 2×4 Home Screen Widget, then tap **+ Add Widget** to pin it to your launcher.

---

## What Was Broken in the Official App — and How We Fixed It

While inspecting the official `com.spigen.earphone` (v3.0.15) Android app, we found several code-level bugs that caused daily disconnects, frozen controls, and blank EQ screens for users:

| Problem in Official App | Root Cause Found | How AudioCompanion Solves It |
|---|---|---|
| **Headphones stop auto-reconnecting** | Unexpected BLE drops called `userDisconnectMap.put(mac, true)` in `QCYConnectManager`, marking system drops as intentional user disconnects and permanently blocking reconnects. | Separate `userInitiatedDisconnect` flag (set **only** when you explicitly tap Disconnect) paired with bounded exponential backoff retries. |
| **GATT command drops & connection corruption** | Duplicate `JLDeviceImpl` creation/teardown plus concurrent unserialized MTU, notify, and write calls collided on Android's `BluetoothGatt`. | Every `connectGatt`, MTU request, descriptor write, characteristic read, and write runs behind a strict coroutine `Mutex` (`gattIoMutex` & `connectMutex`) with clean `gatt.close()`. |
| **Blank EQ tab / missing controls** | Background `analyseJSON()` cleared `musicEQJson` / `ancSenceJson` lists mid-read while `JLDeviceImpl.getVersion()` returned `"0.0.0"`, hiding presets and `+` Custom buttons. | Hardware-first state sync: reads active EQ & ANC directly from headset memory (`CMD 32` / `CMD 34` on `0000A002` and `000B` on `0000A001`) backed by local persistent storage. |
| **No quick control outside the app** | Users had to launch the full app every time just to toggle ANC or change EQ. | Runs a lightweight `connectedDevice` Foreground Service backing a native `AppWidgetProvider` (`EqWidgetProvider`), keeping BLE ready for instant home-screen taps. |

AudioCompanion also applies a biquad peak-gain pre-amp calculation (`RcspCodec.computeSafeMasterGain`) when writing custom 10-band curves so heavy bass or treble boosts do not clip or distort headphone drivers.

---

## Supported Spigen Audio Models

| Model | Vendor ID | BLE Protocol | Deep ANC Scenes | Status |
|---|---|---|---|---|
| **SA-HP P10** | `16762` | JieLi RCSP (`0000A002`) | Adaptive, Noisy, Commuting, Indoor, Anti-wind | Hardware Verified |
| **SA-TW S10** | `18297` | JieLi RCSP (`0000A002`) | ANC, Transparency, Normal | Protocol Mapped (Beta) |
| **SA-TW P20** | `19788` | QCY / WuQi (`0000A001`) | Noisy, Commuting, Indoor | Protocol Mapped (Beta) |
| **SA-TW P10** | `19789` | QCY / WuQi (`0000A001`) | Noisy, Commuting, Indoor, Anti-wind | Protocol Mapped (Beta) |

---

## For Developers: Build & Test From Source

No proprietary Spigen APKs, decompiled sources, or trademarked bitmap assets are included in this repository.

```bash
./gradlew clean testDebugUnitTest assembleDebug
```

- Protocol & device-filter unit tests: [ProtocolAndFilterTest.kt](app/src/test/java/dev/spigenaudio/companion/ProtocolAndFilterTest.kt)
- Core BLE companion service: [HeadphoneBleService.kt](app/src/main/java/dev/spigenaudio/companion/ble/HeadphoneBleService.kt)
- Home Screen Widget provider: [EqWidgetProvider.kt](app/src/main/java/dev/spigenaudio/companion/widget/EqWidgetProvider.kt)
