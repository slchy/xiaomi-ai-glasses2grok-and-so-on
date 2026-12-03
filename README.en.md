<p align="center">
  <img src="docs/assets/banner.jpg" alt="miMoe" width="100%">
</p>

# xiaomi-ai-glasses2grok-and-so-on

Open Bluetooth SPP protocol specs, a modular Android Kotlin SDK, and the miMoe companion app for Xiaomi AI Glasses (`M2442G1`).

[中文](README.md) · [Demo](https://www.bilibili.com/video/BV1jn456gEeQ/) · [SDK Architecture](docs/SDK-ARCHITECTURE.md) · [Capability Matrix](docs/CAPABILITY-MATRIX.md) · [Cloud Repo](https://github.com/slchy/dsh-pet-wearable)

[![CI](https://github.com/slchy/xiaomi-ai-glasses2grok-and-so-on/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/slchy/xiaomi-ai-glasses2grok-and-so-on/actions/workflows/ci.yml)
![SDK](https://img.shields.io/badge/SDK-v0.2.3-blue)
![Android](https://img.shields.io/badge/Android-API%2024%2B-3DDC84?logo=android&logoColor=white)
![License](https://img.shields.io/badge/Docs-CC0%201.0-lightgrey)

---

Use the glasses' audio channels (A2DP playback and HFP mic) to send the raw mSBC voice stream straight to your own backend.

## Architecture: Device vs. Cloud

The glasses protocol only changes when new firmware commands are uncovered, while ASR, turn endpointing, and prompts evolve daily. Keeping them in separate repositories avoids coupling those two release cycles. They share zero code and talk solely over a bidirectional **v2** TCP/TLS wire protocol:

```text
Xiaomi AI Glasses (M2442G1)
  │  SPP (A5A5 / AES-CTR): gestures, shutter, wear/battery events, mSBC audio, capture JPEGs
  │  Wi-Fi Direct (:8080) media sync · RTMP first-person push
  ▼
miMoe App (sdk/sample)
  │  v2 TCP/TLS (5-byte header: Hello → Welcome · Call / Event / CaptureImage)
  │  Forwards mSBC, captures, and presence up · Plays 24 kHz PCM and calls down
  ▼
dsh-pet-wearable
     Live / Cascade pipelines · VAD + turn judge · Full-duplex barge-in · Tool calls
```

- **This repo (Device Side)**: Protocol specs, 7-module Kotlin SDK, Python frame reference, and the Android sample app.
- **[`dsh-pet-wearable`](https://github.com/slchy/dsh-pet-wearable) (Cloud Side)**: Full-duplex cloud voice backend. [`cloud/README.md`](cloud/README.md) here remains only as a signpost.

> [!NOTE]
> Both sides have dropped legacy v1 fallbacks. Connections negotiate capabilities via `Hello → Welcome` and run exclusively on 5-byte-header **v2** frames (`Call`, `Event`, and `CaptureImage`).

---

## Sample App: miMoe (`sdk/sample/`)

> [!IMPORTANT]
> The core SDK is currently at `v0.2.3`. `sdk/sample/` (`st.moe.mimoe`) has dropped the legacy dashboard and v1 fallback logic, folding everything into the Compose UI of a single `PetMainActivity`. It is still being tested on real hardware and will ship with the next release.

<p align="center"><sub>Bluetooth MACs, tokens, server addresses, certificates, and personal gallery photos in the screenshots are redacted.</sub></p>

<table>
  <tr>
    <td align="center" width="20%"><img src="docs/assets/screenshot-home.jpg" alt="Companion" width="180"></td>
    <td align="center" width="20%"><img src="docs/assets/screenshot-live.jpg" alt="Live" width="180"></td>
    <td align="center" width="20%"><img src="docs/assets/screenshot-gallery.jpg" alt="Gallery" width="180"></td>
    <td align="center" width="20%"><img src="docs/assets/screenshot-settings.jpg" alt="Settings" width="180"></td>
    <td align="center" width="20%"><img src="docs/assets/screenshot-probe.jpg" alt="Probe" width="180"></td>
  </tr>
  <tr>
    <td align="center"><b>Companion</b><br><sub>Status capsule & pet aura</sub></td>
    <td align="center"><b>Live</b><br><sub>RTMP push & on-phone decode</sub></td>
    <td align="center"><b>Gallery</b><br><sub>Wi-Fi Direct media sync</sub></td>
    <td align="center"><b>Settings</b><br><sub>Credentials, TLS & logs</sub></td>
    <td align="center"><b>Probe</b><br><sub>adb-launched command deck</sub></td>
  </tr>
</table>

Four bottom tabs plus one hidden debug deck:

- **Companion (`PetHomeScreen`)**: Top hardware capsule tracking SPP link state, battery, wear status, and cloud connection. An animated aura reflects idle, listening, and speaking phases above live transcripts, offline announcements, and quick reconnect/disconnect actions.
- **Live (`LiveStreamScreen`)**: Pick resolution (`480p` / `720p` / `1080p`) and frame rate (`15` / `24` / `30` fps) to make the glasses push an RTMP stream straight into the app's built-in `RtmpServer` and `MediaCodec` preview surface.
- **Gallery (`GalleryScreen`)**: On Android 10+, forms a Wi-Fi Direct group with zero system popups and pulls original photos, videos, and audio clips over `:8080`. Also handles the two-step shutter handshake (`PhotoFsm`) for high-res captures.
- **Settings (`SettingsScreen`)**: Get the 16-byte binding token on-device either by signing directly into your Xiaomi account (SMS/email 2FA and an RC4-signed device query, no relay server) or via Bluetooth scan + manual entry. Configure the cloud link in one paste (`dshpet://pair?...`), set fail-closed TLS (custom PEM CA, `assets/local-ca.pem`, SPKI pins in `assets/server-pin.txt`, or an explicit system-CA toggle), and manage foreground keep-alive, Android 13+ CDM association, link counters, and logs.
- **Probe (`ProbeScreen`)**: Deliberately hidden from normal navigation. Launch it over adb when testing individual SDK verbs (capture, recording, gestures, Wi-Fi, wake-up, volume): `adb shell am start -n st.moe.mimoe/.ui.PetMainActivity --ez probe true`.

---

## Docs & Specs

| Topic | Docs | What Is Inside |
|---|---|---|
| L1 & SAR protocol | [a5a5.en.md](docs/a5a5.en.md) · [中文](docs/a5a5.md) | `A5 A5` framing, CRC16-ARC, magic-byte resync, and sliding window |
| Formal invariants | [FORMAL.en.md](docs/FORMAL.en.md) · [中文](docs/FORMAL.md) | L1/L2 boundary checks paired with 14 deterministic Python tests |
| Capability matrix | [CAPABILITY-MATRIX.md](docs/CAPABILITY-MATRIX.md) | All 58 mapped capabilities: 43 wrapped ✅, 15 intentionally left out ❌ |
| SDK architecture | [SDK-ARCHITECTURE.md](docs/SDK-ARCHITECTURE.md) | 7-module layering, single-pump threading, lane quotas, error model |
| Python L1 codec | [a5a5.py](python/a5a5.py) | Zero-dependency reference codec tested by [test_frame.py](tests/test_frame.py) |
| Cloud backend | [cloud/README.md](cloud/README.md) | Signpost to `dsh-pet-wearable` and its cloud architecture docs |

---

## Android SDK (`sdk/`)

### Modules

The protocol engine (`:core`) and Bluetooth I/O (`:transport`) live behind `:facade` as `implementation` dependencies. Callers only see `:core-api` contracts and `GlassesSession`, so accidentally driving internal state machines out of order fails at compile time.

| Module | Type | Coordinate / Package | Role |
|---|---|---|---|
| `:core-proto` | JVM | Internal | Varint (`Pb`), Hex, CRC16-ARC, minimal JSON |
| `:core-api` | JVM | Public contracts | `SessionState`, `GlassesEvent`, query DTOs, constants, `ErrorCode` |
| `:core` | JVM | Internal engine | L1 parsing, L2 mux, SAR engine, 3-step handshake, AES-CTR |
| `:transport` | Android | Internal transport | SPP socket I/O, reconnect `SessionDriver`, engine pump |
| `:facade` | Android | `io.github.slchy.glasses2grok:sdk` | Public AAR (`explicitApi()`, exposes `GlassesSession`) |
| `:ktx` | Android | `io.github.slchy.glasses2grok:sdk-ktx` | Optional Coroutines/Flow AAR (`awaitReady()`, `events()`, `audio()`) |
| `:sample` | Android | `st.moe.mimoe` | miMoe companion app (MIT licensed) |

### Gradle Dependency

Artifacts sit at **`0.2.3`** and are not on Maven Central yet. Publish them locally first:

```bash
cd sdk
./gradlew publishToMavenLocal        # Windows: .\gradlew.bat publishToMavenLocal
```

Then enable `mavenLocal()` in your Android project:

```kotlin
repositories {
    mavenLocal()
    mavenCentral()
    google()
}

dependencies {
    implementation("io.github.slchy.glasses2grok:sdk:0.2.3")
    implementation("io.github.slchy.glasses2grok:sdk-ktx:0.2.3") // optional Flow helpers
}
```

### Quick Start (Kotlin)

```kotlin
import io.github.slchy.glasses2grok.core.query.QueryResult
import io.github.slchy.glasses2grok.core.session.GlassesEvent
import io.github.slchy.glasses2grok.core.session.SessionState
import io.github.slchy.glasses2grok.sdk.GlassesSession

// 1. Open asynchronously (accepts either a 16-byte ByteArray or a 32-hex String)
val device = bluetoothAdapter.getRemoteDevice(address)
val session = GlassesSession.open(context, device, token16)

// 2. Listen for events
session.addListener { event ->
    when (event) {
        is GlassesEvent.StateChanged   -> if (event.state == SessionState.READY) session.requestWearStatus()
        is GlassesEvent.WearChanged    -> println("Worn: ${event.status.isWorn}")
        is GlassesEvent.BatteryChanged -> println("Battery: ${event.status.batteryPercent}%")
        is GlassesEvent.Image          -> println("Preview JPEG: ${event.jpeg.size} bytes")
        is GlassesEvent.Audio          -> { /* raw mSBC frame: event.data */ }
        is GlassesEvent.Error          -> println("Error ${event.code}: ${event.message}")
        else -> Unit
    }
}

// 3. Fire-and-forget verbs (enqueue only, safe on the main thread)
session.capturePhoto()
session.syncTime()

// 4. Blocking queries (wait 3–8 s for a device reply, background thread only)
lifecycleScope.launch(Dispatchers.IO) {
    when (val info = session.deviceInfo()) {
        is QueryResult.Ok     -> println(info.value)
        is QueryResult.Failed -> println("Query failed: ${info.reason}")
    }
}

// 5. Optional -ktx Coroutines & Flow style
// lifecycleScope.launch {
//     session.awaitReady()
//     session.events().collect { ... }
// }

session.close() // returns immediately; use closeAndWait() to block until quiet
```

### Things That Bite on Real Devices

> [!WARNING]
> 1. **Blocking calls on the main thread throw `IllegalStateException`**: `SessionOptions.threadGuards` rejects `QueryResult` and `SettingWriteResult` calls on the UI thread before they can cause an ANR.
> 2. **TLS fails closed**: Enabling TLS in `Tls.kt` without a hand-entered PEM CA, `assets/local-ca.pem`, or the explicit system-CA toggle causes immediate refusal instead of falling back to system roots. Leaf SPKI pinning via `assets/server-pin.txt` is optional on top.
> 3. **Gallery needs cleartext HTTP**: Once Wi-Fi Direct connects (API 29+, `NEARBY_WIFI_DEVICES` on Android 13+), media downloads talk HTTP to `http://192.168.43.1:8080`.
> 4. **Runtime permissions**: Android 12+ requires `BLUETOOTH_CONNECT` and `BLUETOOTH_SCAN`; Bluetooth discovery on some devices also requires location permission.

Useful `ErrorCode` values: `108` bad token, `201` SPP transport error, `202` protocol/crypto error, `203` timeout, `204` session not ready, `207` send queue full, `208` transient handshake timeout (worth retrying).

### Building & Running Tests

Requires **JDK 17** and an Android SDK (`compileSdk 34`, `minSdk 24` via `ANDROID_HOME` or `sdk.dir` in `sdk/local.properties`):

```bash
cd sdk
./gradlew test                            # pure-JVM unit tests across all 7 modules
./gradlew assemble :sample:assembleDebug  # build JARs, AARs, and the sample debug APK
./gradlew build                           # full build + Android Lint
```

---

## Companion Cloud & Python Quick Check

Pair the app with [`dsh-pet-wearable`](https://github.com/slchy/dsh-pet-wearable) (MIT) if you want the full voice loop:

- Runs on **Node.js >= 22.18.0** (plus `ffmpeg` when decoding real hardware mSBC).
- Pick one pipeline at startup via `VOICE_PIPELINE=live` (Omni foreground voice + async `dsh` background tools) or `cascade` (Silero v5 VAD + in-process ONNX Smart Turn v3.2 + streaming ASR/TTS).
- Needs zero hardware or API keys to test locally (`--stt canned --tts silent --agent echo` + `tools/fake-phone.ts`, or `npm run sim`), and prints `dshpet://pair?...` URIs you can paste straight into miMoe Settings.

If you just want to verify L1 `A5A5` framing and CRC16-ARC offline:

```bash
python tests/test_frame.py     # runs 14 deterministic checks, zero extra packages
```

```python
# Add python/ to PYTHONPATH before importing
from a5a5 import build, parse

raw = build(b"hi", ftype=3, seq=0)
frames, bad_crc, resync, dropped = parse(raw)
```

---

## Licensing & Disclaimer

Different layers carry different licenses (see [LICENSE.md](LICENSE.md)):

| Scope | License | Notes |
|---|---|---|
| `docs/`, `python/`, `tests/test_frame.py` | [CC0 1.0 Universal](LICENSES/CC0-1.0.txt) | Protocol specs and frame reference in the public domain |
| `sdk/core-proto/`, `core-api/`, `core/`, `transport/`, `facade/`, `ktx/` | [PolyForm Noncommercial 1.0.0](LICENSES/PolyForm-Noncommercial-1.0.0.txt) | Core SDK engine and Bluetooth drivers, noncommercial research only |
| `sdk/sample/`, `cloud/`, README snippets | [MIT License](LICENSES/MIT.txt) | Sample app, cloud signpost, and integration glue |

1. **Non-Affiliation**: Independent third-party open-source project, not affiliated with, endorsed by, or sponsored by Xiaomi Inc. or Superhexa Technology.
2. **Trademarks**: Product and brand names belong to their respective owners and appear strictly to identify hardware compatibility.
3. **Bring Your Own Credentials (BYOD)**: Nothing here bundles, distributes, relays through a third-party server, or stores device tokens in the cloud. Credentials must come from hardware you lawfully own, either typed offline or fetched directly on your own phone from the vendor account API via a read-only query. Make sure you own or have permission to access any connected hardware.
