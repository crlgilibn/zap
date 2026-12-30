# ZAP Open Core


<p align="center">
  <img src="doc/screenshot_s8_monaco.png" alt="ZAP on Samsung Galaxy S8 (Monaco Offline Demo)" width="320" />
</p>

**Offline 868 MHz LoRa Line-of-Sight & 1st Fresnel Zone Engine, Zero-Dependency BLE Radio Reader, Offline Map Styling, and Companion Bridge to [`crlgilibn/btc`](https://github.com/crlgilibn/btc).**

ZAP is an offline-first terrain, navigation, and off-grid radio toolkit built on a portable C++20 core (Android, Linux PC, iOS-ready) with zero cloud dependencies, zero tracking, and offline vector maps (`PMTiles` + MapLibre GL JS).

This repository publishes the **MIT-licensed Open-Source Core** components for the off-grid radio, terrain analysis, and self-sovereign Bitcoin mesh community.

---

## Included Open-Source Components

| Component | Path | Purpose |
| --- | --- | --- |
| **Offline Terrain & LoRa LOS / Fresnel Engine** | `core/zap_elevation.hpp` | Bilinear 30 m DEM sampling, earth-curvature refraction ($k = 4/3$, $R_e \approx 8\,495\text{ km}$), 1st Fresnel zone clearance ($r_1 = \sqrt{\lambda d_1 d_2 / D}$), and free-space path loss (FSPL). |
| **Standalone LoRa LOS CLI** | `tools/zap_los_cli.cpp` | Zero-dependency C++20 CLI emitting JSON terrain & 868 MHz Fresnel profiles from offline DEM binaries. |
| **Portable C-ABI Boundary** | `core/zap_c_api.h` | Minimal C header boundary for JNI (Android) and Swift/ObjC++ (iOS). |
| **Zero-Dependency BLE Radio Reader** | `android/MeshtasticBleReader.java` | Dependency-free Android BLE GATT reader with compact Protobuf decoding for off-grid LoRa nodes. |
| **High-Contrast Offline Map Style** | `web/meshtastic_dark_flavor.js` | High-contrast dark vector tile flavor for offline MapLibre GL JS + Protomaps PMTiles. |
| **UI State Machine Specification** | `docs/SRS.dot`, `docs/SRS_state.png` | Graphviz state diagram of the offline map, air/LOS, and navigation interface. |

---

## Companion Project: [`crlgilibn/btc`](https://github.com/crlgilibn/btc) (100% Open Source)

To keep driving navigation strictly distraction-free, off-grid radio messaging and Bitcoin tooling live in the companion Android app **`btc`** (`github.com/crlgilibn/btc`):

- **MeshCore Companion Radio (BLE + USB-OTG):** Direct phone-powered USB-OTG (Heltec V4 / T-Beam) & BLE connection with E2E-encrypted peer-to-peer messages (zero public channel bloat).
- **Signed Mutual-Credit IOU Receipts & Raw Bitcoin TX Broadcast:** Compact ECDSA receipts (~145 bytes = 1 LoRa frame) and chunked offline Bitcoin Raw-TX mesh relay.
- **Embedded Bitcoin Core Full Node (`arm64-v8a`, pruned):** Local offline `getblockchaininfo`, `verifychain`, `scantxoutset`, and `testmempoolaccept` directly on Android.
- **Shared Offline Maps:** `btc` visualizes received MeshCore repeaters on its built-in 100% offline radar and optionally consumes ZAP's local offline vector tile server (`http://127.0.0.1:8092`).

---

## Quick Build (Standalone LoRa LOS CLI)

```bash
g++ -std=c++20 -O3 -Icore tools/zap_los_cli.cpp -lm -o zap_los_cli
./zap_los_cli /path/to/dach_dem.bin 48.75735 8.88195 10 48.80130 9.01500 30 868
```

---

## UI State Machine

![ZAP UI State Machine](docs/SRS_state.png)

---

## Minimum Hardware & Storage Requirements (Android Beta)

| Profile | Min. RAM | Min. Free Flash | Android / ABI |
| --- | ---: | ---: | --- |
| **ZAP App + Single Regional Tile + DEM** (e.g. Southwest Germany) | **3 GB** (4 GB recommended) | **~2.5 GB** | Android 8.0+ (API 26+), `arm64-v8a` |
| **ZAP Full DACH Offline** (16 tiles + Europe z13 PMTiles + DEM + 2.65M POIs) | **4 GB** (6 GB+ recommended) | **~13 GB** | Android 8.0+ (API 26+), `arm64-v8a` |

- Devices with **2–3 GB RAM** or `< 16 GB` free storage should load only 1–2 regional tiles instead of the full DACH bundle.
- **Offline Data Hosting:** GitHub Releases caps single release assets at **2 GB**. Practical GitHub assets are the APK (~8.5 MB) and compact regional DEM/POI demo packs (< 200 MB); multi-GB vector tile and region packs are distributed externally (CDN / R2 / BitTorrent).

---

## Quickstart: Installing the Monaco Offline Demo (`4.2 MB`)

Download **`zap-v0.1.0-beta-arm64.apk`** and **`zap-demo-monaco.zip`** from [Releases](https://github.com/crlgilibn/zap/releases/tag/v0.1.0-beta).

### Android (`adb` or file manager)
1. Install the APK (`adb install -r zap-v0.1.0-beta-arm64.apk`) and launch ZAP once so Android creates its app folder.
2. Extract **`zap-demo-monaco.zip`** directly into:
   ```text
   /sdcard/Android/data/de.ibz.zap/files/
   ```
   *(Via `adb`:)*
   ```bash
   unzip zap-demo-monaco.zip -d monaco_demo
   adb shell mkdir -p /sdcard/Android/data/de.ibz.zap/files
   adb push monaco_demo/. /sdcard/Android/data/de.ibz.zap/files/
   ```
   Files placed in `/sdcard/Android/data/de.ibz.zap/files/`:
   - `europe_z13.pmtiles` — Monaco z0–z15 offline vector map
   - `dach_r0_c0.*` — Monaco offline routing graph
   - `dach_dem.bin` — 30 m Copernicus elevation model (Port Hercule 2 m → Tête de Chien 534 m)
   - `dach_pois.bin` — 494 POIs (Port Hercule, ferries, pharmacies, hotels, restaurants)
   - `dach_places.tsv` — Monaco & Côte d'Azur place index
3. Reopen ZAP. For a regional demo (or when GPS is outside the loaded area), ZAP automatically disables GPS lock and zooms straight to **Monaco**.

---

## Data Attribution & License

- Map data: © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors
- Vector tiles: [Protomaps](https://protomaps.com/)
- Elevation: Copernicus GLO-30 DEM
- Code in this repository: **MIT License** (see `LICENSE`).
