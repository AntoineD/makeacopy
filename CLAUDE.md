# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project

MakeACopy: offline Android document scanner (camera → crop/perspective → OCR → searchable PDF/JPEG). Single Gradle module `:app`, Java 21 (Lombok, Hilt, Room), package `de.schliweb.makeacopy`, minSdk 29 / targetSdk 36. No network use at runtime: everything (models, fonts) is bundled.

This checkout is a personal fork (`origin` = AntoineD/makeacopy, `upstream` = egdels/makeacopy) that adds a **voice-controlled batch scan mode** (branch `feature/voice-batch-scan`). The debug build type gets `applicationIdSuffix ".voice"` and the label "MakeACopy Voice" on purpose, so it installs next to the F-Droid app.

## Build environment

- Toolchain is project-local and gitignored: `source .toolchain/env.sh` before any Gradle or native build (JDK 21, SDK/NDK 28.0.13004108, CMake 3.31.6, `GRADLE_USER_HOME`/`ANDROID_USER_HOME` under `.toolchain/`).
- Gradle needs network access, which the Claude Code sandbox blocks: run Gradle commands with the sandbox disabled.
- Native lib `app/src/main/jniLibs/<ABI>/libmakeacopy_ncnn.so` is gitignored and must be built (or extracted from a release APK) before the app runs: `ABIS="arm64-v8a" ./scripts/build_ncnn_android.sh` (submodule `external/ncnn`, `git submodule update --init external/ncnn`). Target device is arm64 (Pixel 8a).
- The French Vosk model is gitignored: `./scripts/download_vosk_model_fr.sh` puts it in `app/src/main/assets/vosk-model-fr/`. Without it the build still succeeds; the batch-scan entry is hidden.

## Commands

```bash
./gradlew --no-daemon :app:assembleDebug                    # → app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
./gradlew :app:assembleDebug -PenableAbiSplits=false        # single universal APK
ABIS=arm64-v8a ./gradlew :app:assembleDebug                 # limit ABI splits
./gradlew :app:assembleRelease -Pedition=light              # Light edition (Latin OCR only, `.light` app id)

./gradlew :app:testDebugUnitTest                            # JVM unit tests
./gradlew :app:testDebugUnitTest --tests "de.schliweb.makeacopy.batch.BatchScanStateMachineTest"
./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments=class=<fqcn>

./gradlew :app:spotlessApply                                # google-java-format 1.17 + HEADER license header; CI runs spotlessCheck
./gradlew :app:lintDebug
./gradlew :app:verifyModelAssetSha256 :app:verifyNoTestDataInApk   # release guards run by CI
```

Unit tests use `unitTests.returnDefaultValues = true` (Android stubs return defaults, no Robolectric), so keep logic testable as plain Java. Error Prone runs on every Java compile (warnings only). New Java files under `src/main/java/de/schliweb/` need the Apache header from `HEADER` (Spotless adds it).

## Architecture

Single activity (`MainActivity`) + Navigation Component (`res/navigation/mobile_navigation.xml`): camera → crop → ocr → export, plus library, collections, OCR review, and the fork's `navigation_batch_scan` / `navigation_batch_framing`. Fragments share state through **activity-scoped ViewModels** (`CameraViewModel`, `CropViewModel`, `OCRViewModel`, `ExportViewModel` obtained via `new ViewModelProvider(requireActivity())`), not through nav arguments. `CameraFragment` and `CropFragment` are very large; read only the region you need.

- `ml/`: document corner detection. `ml/ncnn/NcnnNet` is the only JNI entry (`System.loadLibrary("makeacopy_ncnn")`, bridge in `app/src/main/cpp/ncnn_jni.cpp`). `ml/docquad` runs the custom DocQuad model (assets `docquad/`); `ml/corners` wraps it (rotation TTA, edge-snap refinement, throttled live detection, smoothing) behind `CornerDetector`/`CornerDetectorFactory`.
- `utils/image`: perspective warp, dewarp, cleanup modes (Original/Enhanced, color/gray/BW) — plain Java, no OpenCV.
- `utils/ocr`: PaddleOCR v5/v6 on NCNN (`OCRHelper`, `OcrRecognitionPipeline`, `paddle/`), post-processing, bidi/vertical/multi-column layout. Models and dictionaries live in `assets/paddleocr/v5` and are pinned by `SHA256SUMS`. `OCRHelper` is stateful: Hilt provides a new instance per injection (`di/OcrModule`).
- `utils/export`: `PdfCreator`/`PdfWriter` with an invisible glyphless text layer, JPEG export, `InboxExporter` (auto-save to a user-chosen SAF folder), `ScanPersister`.
- `data/`: JSON-file persistence with atomic writes (`CompletedScansRegistry`, `DocumentSessionRepository`) plus a Room DB for the scans library (`data/library`, `di/DatabaseModule`).
- `jobs/`: background OCR for multi-page documents.
- `framing/`: live framing/accessibility guidance (spoken + haptic hints).
- Feature gating: `BuildConfig.FEATURE_*` fields in `app/build.gradle`, read via `utils/infra/FeatureFlags`. Prefer default-off for experimental features.

### Voice batch scan (fork)

- `voice/VoiceCommandListener`: Vosk with a restricted French grammar (+`[unk]`); commands in `VoiceCommand` (scan, annule, refais, pause/reprends, terminé), accepted only when said alone with confidence >= 0.90. Callbacks on main thread.
- `batch/BatchScanStateMachine`: pure decision logic (main thread only); capture is exclusive, processing of earlier pages continues in background. A missed pre-capture focus is retried once, then announced (`ui/batch/PreCaptureFocus`).
- `batch/BatchScanPipeline`: blocking per-page pipeline run on a single-thread queue — decode → crop (AUTO detection, or FIXED memorized framing; AUTO reuses the last good corners when a page fails) → warp → optional OCR → registry → inbox export (one file per page, PDF or JPEG) → library index.
- Recovery after a process death: `batch/BatchExportJournal` (documents not exported yet, open document) and `batch/BatchCaptureStore` (photos waiting in the queue, with their command, crop settings and place: the page they follow, so a late page never lands in another document; a document with a photo still waiting is not exported yet), both under `filesDir/batch` (excluded from backups) and replayed at the next start of the batch screen (`batch/BatchRecovery`). When a photo may be deleted is decided in one place, `batch/BatchSessionLedger` (executor thread, plain Java, unit tested). A photo is deleted only once its page is in the journal or no document is found in it (or no framing was memorized); photos whose processing failed for a passing reason, or saved while the screen was going away, are kept for the next start. After 5 failed starts it moves to `captures/set_aside` (not shown in the app). An unreadable journal is set aside as `*.unreadable` and merged back once readable.
- `ui/batch`: `BatchScanFragment` (camera + voice + queue; its use cases are in `ui/camera/ScanUseCases`, mirroring `CameraFragment`), `FramingEditorFragment` (memorize a fixed crop), `LiveCornerAnalyzer`/`DetectionPreviewView` (live detection overlay).
- Where batch mode overlaps the normal flow (camera config, crop, cleanup, OCR, export), it reuses the original app's code and mirrors its behavior instead of reimplementing it.

#### Known limitations (accepted, do not fix or re-report in reviews unless asked)

- **Open document split when Android recreates the activity** (noted 2026-12-29). `BatchScanFragment#onDestroy` closes and exports the open document even on a configuration change not listed in `configChanges` (e.g. the automatic dark theme, `uiMode`); the new instance starts with an empty stack, so "suite" begins a new document with the success tone. No page is lost, but the document ends up in two files. Possible fix: keep the session (document stack, pipeline, state machine) in a ViewModel and close it in `onCleared`; needs testing on the phone.
- **Incomplete file left in the inbox when the app is killed during an export** (noted 2026-12-29). The created files are only known to the in-memory `ExportBuilder` of `BatchScanPipeline`, so nothing removes a half-written file. The next start of the batch screen recovers the document from the journal and exports it in full under a `_2` name; no page is lost. Not fixed on purpose: deleting by a saved Uri at the next start could remove a good file that has taken the same name since.
- **Devices with a limited camera** (noted 2026-12-30). `BatchScanFragment#bindUseCases` tries preview + analysis + capture once and only logs a failure, without the fallback tiers of `CameraFragment#bindWithTier`: on a device that cannot run the three together, the batch screen stays black. Does not affect the Pixel 8a.
- **Tablets and unfolded foldables turned to landscape** (noted 2026-12-30). Android 16 ignores the portrait lock on large screens. The batch screen reads the rotation once at bind time, so pages scanned after a turn are saved sideways; and a memorized framing stores no orientation, so one made in portrait crops landscape photos wrongly without a warning. Does not affect phones, which stay locked in portrait.

## Other material

- `training/`: Python training/eval for the corner model (`training/EVALUATION.md`); on-device eval via `CornerPipelineEvalTest` with `-PcornerEvalDir=<dir>`.
- `scripts/`: NCNN build, model conversion/download, ORT/ScanCode compliance.
- CI: `.github/workflows/build-release.yml` (pins tool versions; keep local versions aligned) and `ort-compliance.yml`.
