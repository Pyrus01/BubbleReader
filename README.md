<div align="center">

# BubbleReader

**An on-device AI comic, manga, and webtoon reader for Android with automatic speech-bubble detection, smart reading-order sorting, and pop-out bubble zoom.**

[![Platform](https://img.shields.io/badge/Platform-Android%208.0%2B%20(API%2026)-3DDC84?style=flat-square&logo=android&logoColor=white)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.0.21-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Jetpack Compose](https://img.shields.io/badge/Jetpack%20Compose-Material%203%20Expressive-4285F4?style=flat-square&logo=jetpackcompose&logoColor=white)](https://developer.android.com/jetpack/compose)
[![TensorFlow Lite](https://img.shields.io/badge/TensorFlow%20Lite-On--Device%20AI-FF6F00?style=flat-square&logo=tensorflow&logoColor=white)](https://www.tensorflow.org/lite)
[![Release](https://img.shields.io/github/v/release/Pyrus01/BubbleReader?style=flat-square&color=blue)](https://github.com/Pyrus01/BubbleReader/releases)

</div>

---

## Overview

Reading dense comics and manga on a phone usually means constantly pinching, zooming, and panning across tiny speech bubbles. **BubbleReader** solves this completely on-device:

1. **Detects speech bubbles** on every page using a bundled YOLO-based TensorFlow Lite model (with automatic GPU acceleration and CPU/XNNPACK fallback).
2. **Segments comic panels** and computes the natural **reading order** for both Western comics (LTR) and Manga (RTL).
3. **Pops out each speech bubble** into a crisp, zoomed cutout overlay—step through dialogue effortlessly with taps or your phone's **volume buttons**.

Everything runs **100% locally on your device**—no cloud uploads, no accounts, no tracking.

---

## Features

- **On-Device Speech Bubble Detection**
  - Bundled `bubble_detector.tflite` YOLO model with letterbox preprocessing, NMS filtering, automatic GPU delegate detection, and multi-threaded CPU/XNNPACK fallback.
  - Classical connected-component computer-vision fallback (`ClassicalBubbleDetector`) if a TFLite model is unavailable.
  - Built-in **Model Manager** dialog to inspect or swap custom `.tflite` models at runtime.
- **Intelligent Panel & Reading-Order Pipeline**
  - Recursive XY-cut, dark-gutter, and island panel segmentation (`ComicPanelDetector`).
  - Dialogue-cluster and tier-based bubble ordering (`BubbleSorter`) supporting **Left-to-Right (LTR)** and **Right-to-Left (RTL)** reading directions—switch directions mid-comic and re-sort instantly.
- **Pop-Out Bubble Zoom Overlay**
  - Extracts tight speech-bubble cutouts (`BubbleCutoutExtractor`) and presents them in a smooth, spring-animated floating overlay (`BubbleZoomOverlay`).
  - Navigate bubble-by-bubble with screen taps or **hardware volume keys** (`VolumeKeyController`).
- **Dual Reading Modes**
  - **Page-by-Page Mode**: Classic paginated reading with adaptive ambient edge colors sampled from each page (`PageEdgeColorExtractor`).
  - **Webtoon Mode**: Continuous vertical strip scrolling (`WebtoonReaderView` + `WebtoonStripPlanner`) with region-based slice decoding, pinch-to-zoom, double-tap zoom, and bubble beat stepping.
- **Multi-Format Support & Smart Library**
  - Opens **CBZ** (ZIP), **CBR** (RAR4/RAR5 via native `libarchive` with `junrar` & ZIP fallback), and **PDF** (`PdfRenderer`) with natural page sorting.
  - Batch import single comics or entire folders via Android's Storage Access Framework.
  - Automatically groups multi-issue series into clean runs (`ComicRunGrouper`), tracks reading progress, and indexes pages asynchronously in the background via WorkManager.
- **Material 3 Expressive Design**
  - Built with Jetpack Compose and Material 3 Expressive (`MaterialExpressiveTheme`, `MotionScheme.expressive()`, `LargeFlexibleTopAppBar`, `HorizontalFloatingToolbar`, `LinearWavyProgressIndicator`).
  - Dynamic Material You theming on Android 12+ and custom variable typography (`Bricolage Grotesque`, `Google Sans Flex`, `Google Sans Code`).

---

## How the Detection & Reading Pipeline Works

```mermaid
flowchart LR
    A["Comic File<br/>CBZ / CBR / PDF"] --> B["ComicPageSource<br/>Decode & Cache"]
    B --> C["TfliteBubbleDetector<br/>YOLO TFLite (GPU / CPU)"]
    B --> D["ComicPanelDetector<br/>XY-Cut & Island Segmentation"]
    C --> E["YoloOutputParser<br/>NMS & Box Unletterboxing"]
    E --> F["BubbleSorter<br/>Panel Tree + LTR / RTL Order"]
    D --> F
    F --> G["Room DB<br/>Indexed Bubbles per Page"]
    G --> H["BubbleCutoutExtractor<br/>& BubbleZoomOverlay"]
```

---

## Project Structure

```text
app/src/main/
├── assets/
│   └── bubble_detector.tflite          # Bundled YOLO speech-bubble detection model
├── res/
│   ├── drawable/                       # Adaptive launcher icon layers & gradients
│   ├── font/                           # Bricolage Grotesque, Google Sans Flex & Code
│   ├── mipmap-anydpi-v26/              # Adaptive icon definitions
│   └── values/                         # App strings & theme
└── java/com/bubblereader/
    ├── BubbleReaderApplication.kt      # App container, Room DB, WorkManager resume
    ├── MainActivity.kt                 # Edge-to-edge host & volume key dispatch
    ├── VolumeKeyController.kt          # Hardware volume-button navigation hook
    ├── comic/                          # CBZ, CBR (libarchive/junrar), PDF page sources
    ├── data/
    │   ├── db/                         # Room v4 entities, DAOs, converters, database
    │   ├── model/                      # ProcessingStatus, ReadingDirection, ReadingMode
    │   └── repository/                 # ComicRepository & ModelRepository
    ├── detection/                      # TFLite & classical detectors, YOLO parser, panel & bubble sorters
    ├── worker/                         # ComicImportManager, BubbleIndexWorker, queue planner
    └── ui/
        ├── library/                    # LibraryScreen, ComicRunGrouper, import & model dialogs
        ├── navigation/                 # Compose NavHost & routes
        ├── reader/                     # ReaderScreen, WebtoonReaderView, BubbleZoomOverlay, cutouts & cache
        └── theme/                      # Material 3 Expressive theme, typography, spacing
```

---

## Tech Stack

| Layer | Technologies |
| :--- | :--- |
| **Language & Build** | Kotlin 2.0.21, Gradle 8.9 (KTS), KSP, Android SDK 35 (minSdk 26) |
| **UI & Design** | Jetpack Compose (`1.11.0-beta02`), Material 3 Expressive (`1.5.0-alpha18`), Navigation Compose, Coil |
| **On-Device ML** | TensorFlow Lite (`2.16.1`), TFLite GPU Delegate, TFLite Support |
| **Persistence & Background** | Room (`2.6.1`), WorkManager (`2.10.0`), Kotlin Coroutines & Flow |
| **Archive & Document Parsing** | `me.zhanghai.android.libarchive`, `junrar`, `java.util.zip`, Android `PdfRenderer` |

---

## Getting Started

### Install the APK
Download the latest signed release APK from the [**GitHub Releases**](https://github.com/Pyrus01/BubbleReader/releases) page and sideload it onto any Android 8.0+ device.

### Build from Source

**Prerequisites:**
- JDK 17
- Android SDK with Platform 35 & Build Tools 35.0.0

```bash
git clone https://github.com/Pyrus01/BubbleReader.git
cd BubbleReader

# Build a debug APK
./gradlew assembleDebug
```

The debug APK will be generated at `app/build/outputs/apk/debug/app-debug.apk`.

### Building a Signed Release APK

Create a gitignored `keystore.properties` file in the project root:

```properties
storeFile=/path/to/your-release.jks
storePassword=your_store_password
keyAlias=your_key_alias
keyPassword=your_key_password
```

Then run:

```bash
./gradlew assembleRelease
```

The signed release APK will be generated at `app/build/outputs/apk/release/app-release.apk`.

---

## License

This project is maintained by [@Pyrus01](https://github.com/Pyrus01).
