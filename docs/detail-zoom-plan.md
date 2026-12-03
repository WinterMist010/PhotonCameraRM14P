# Detail Zoom (experimental) — implementation plan

Opt-in capture mode that keeps more fine detail at 2x/4x by attaching
`SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW` to the photo stream and stacking N frames taken from the
repeating request instead of the still-capture pipeline. Behaviour with the mode OFF is unchanged.

Validation target: Redmi Note 14 Pro+ 5G, camera id `0` (main), active array 4080x3060,
Android 16 / SDK 36.

## 0. Measured facts taken as given (not re-tested here)

1. Standard zoom is plain digital zoom on a 4080x3060 output; in-sensor zoom is unreachable for
   third-party apps. No vendor tags, no 50MP/200MP modes, no RAW involvement.
2. `SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW` (1) on the YUV_420_888 4080x3060 stream yields
   visibly more detail at 2x/4x (lighter HAL noise reduction). Frames are noisier
   (ISO ~2500-3700 indoors), so stacking is required.
3. Frames can be taken from the repeating request (frame 30 or later) with no still request;
   it worked with and without a preview surface.
4. `VIDEO_RECORD` (3) is rejected by this HAL (-38) at 4080x3060. Never used.
5. `OutputConfiguration.setStreamUseCase` needs API 33 → guard with `Build.VERSION.SDK_INT`;
   verify the value is listed in `SCALER_AVAILABLE_STREAM_USE_CASES`, otherwise silently fall back
   to the existing path.
6. The saved JPEG must decode to 4080x3060; verify by decoding the file, not `Image.getWidth()`.

## 1. Where the session and OutputConfigurations are created

| Location | Fact |
|---|---|
| `camera/Camera2Controller.kt:3831-3914` `createPreviewSession(...)` | PHOTO session builds `surfaces` = preview surface + `reader.surface`, then `SessionConfiguration(operatingMode, outputConfigs, Executor{handler.post(it)}, callback)` → `device.createCaptureSession(config)`. |
| `Camera2Controller.kt:3904-3914` | Stream use case is already applied to the photo stream: `OutputConfiguration.setStreamUseCase(long)` inside `if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)`, currently only from `ultraAttempt?.profile?.captureStreamUseCase`. |
| `Camera2Controller.kt:4354` `createOutputConfiguration(surface)` | Single construction point for every `OutputConfiguration`; also applies `setPhysicalCameraId(activeOutputPhysicalCameraId)`. |
| `Camera2Controller.kt:3072-3081`, fields `:653-654` | Stream-use-case capability probe already exists: `isStreamUseCaseSupported` (`REQUEST_AVAILABLE_CAPABILITIES_STREAM_USE_CASE`) and `availableStreamUseCases` (`SCALER_AVAILABLE_STREAM_USE_CASES`). |
| `Camera2Controller.kt:3381-3407` (`openCameraNow`) | Photo `ImageReader`: `ImageReader.newInstance(captureSize.width, captureSize.height, captureFormat, readerMaxImages)`; `readerMaxImages = resolveImageReaderMaxImages()` = `CAPTURE_READER_MAX_IMAGES = 50` (`:110`, `:1487`). |
| `Camera2Controller.kt:3336-3346` + `camera/CameraUtils.kt:129` `selectCaptureSize` | captureSize = best sensor-ratio match with height ≥ 2160 and largest area → 4080x3060 for 4:3 on this device. `captureFormat` may be P010 (`:3311`) or a RAW format (`:3307-3310`). |
| `Camera2Controller.kt:3539` `attachPhotoImageListener` | Single intake for photo-stream images; currently everything goes through `processOrBufferImageForCaptureResult` (`:1305`), which buffers unknown timestamps and drops them after a 15 s timeout. |
| `Camera2Controller.kt:3804-3819`, `:1848` `addPreviewTargets`, `:4640` `submitRegularPreviewRequest`, `:7036` `updatePreview` | The repeating request only targets the preview surface / RAW preview / Ultra-HD companion. Submission is `session.setRepeatingRequest(request, previewCallback, cameraHandler)`; `previewCallback` is defined at `:1505` (`onCaptureCompleted` at `:1566`). |

## 2. How zoom is applied

- `setZoomRatio` (`Camera2Controller.kt:7081`) clamps the ratio and calls `applyZoomRequestSettings`
  (`:7111`), which sets `CONTROL_ZOOM_RATIO` when available and `SCALER_CROP_REGION` otherwise.
- The effective ratio lives in `CameraState.zoomRatio`.
- `recreateSessionForPhysicalZoomIfNeeded` (`:7143-7165`) is the existing precedent for rebuilding a
  session (`safeCloseCaptureSession` → `createPreviewSession`). Detail Zoom deliberately does **not**
  rebuild sessions on zoom changes (see §7).

## 3. How the existing multi-frame / burst / super-resolution pipeline receives and merges frames

Intake and delivery:

1. `capture()` (`:8579`) → `captureAt` (`:8591`) → `reservePhotoCapture` (`:882`), where
   `expectedFrames = captureImageRequestCount(state, reader)` (`:1489-1496`). That function returns
   `state.activeMultiFrameCount` when `state.requiresMultiFrameCaptureSequence` is true, otherwise 1.
2. `performCapture` (`:9263`) builds `TEMPLATE_STILL_CAPTURE` requests and, for a multi-frame state,
   submits `List(shot.freshFrameCount) { baseRequest }` via `submitPhotoCapture` (`:1138`) →
   `session.captureBurst(requests, callback, cameraHandler)` (`:1279`).
3. Images and `TotalCaptureResult`s are paired by timestamp in `processAndTriggerCapture` (`:9981`)
   and stored in `shot.frames` (`:10145`).
4. `finishPhotoCaptureSequence` (`:1015`) → `deliverPhotoCaptureIfReady` (`:1092`, requires
   `sequenceCompleted` plus `acquiredTimestamps.size == expectedFrames && frames.size ==
   expectedFrames`) → `onPhotoCaptureReady(CapturedPhoto(id, state, frames))` (`camera/CapturedPhoto.kt`).

Processing:

5. `viewmodel/CameraViewModel.kt:1751` receives `CapturedPhoto` → `:3185 processCapturedPhoto`; the
   multi-frame branch is `:3203` (`photo.state.isMultiFrameEnabled`), split by frame format.
6. `:5603 processStacking(...)` → `GalleryManager.preparePhoto(...)` (`:5789`) →
   `GalleryManager.processPhoto` dispatches on `images[0].format` (`:5145-5160`) →
   `:3803 saveYuvStackedPhoto(...)` → **`MultiFrameStacker.processBurst(images, rotation,
   aspectRatio, outputScale, colorSpace)`** (`processor/MultiFrameStacker.kt:171`), which runs
   `GlesYuvStacker(...).process(images)` (`MultiFrameStacker.kt:205`; class
   `processor/GlesYuvStacker.kt:33`).

Answer to the reuse question: **the existing alignment/merge code accepts YUV_420_888 frames**
(`MultiFrameStacker.kt:196` gates on `GlesYuvStacker.supportsImageFormat(inputFormat)`; the YUV path
is `processBurst`, the RAW path is `processBurstRaw`). No new stacking code is required.

Frame count / gating:

- `camera/CameraState.kt:455` `isMultiFrameEnabled`, `:483` `requiresMultiFrameCaptureSequence`,
  `:499` `activeMultiFrameCount` (JPG multi-frame =
  `normalizeDenoiseFrameCount(jpgMultiFrameDenoiseFrameCount)`).
- `multiFrameOutputScale` is non-null only from `viewmodel/CameraViewModel.kt:521
  resolveMultiFrameOutputScale` (`useRawMax` → RAW scale, `useJpgMax` → `jpgMultiFrameDenoiseOutputScale`,
  otherwise `null`), i.e. stacking is a user setting (`data/UserPreferences.kt:409 useJpgMax`,
  key `use_jpg_max`, default false).

## 4. How JPEG encoding and EXIF are done

- `GalleryManager.writeInternalOriginalPhoto` (`:1415`) writes the internal original (HEIC when
  supported, JPEG otherwise) → `exportPhoto` → `writeFinalJpeg(bitmap, outputStream, quality, gainmap)`
  (`:1350`, implemented by `UltraHdrWriter.writeJpeg`).
- Export path `writeExportJpeg` (`:1374`) writes the JPEG and then calls
  `ExifWriter.writeExif(outputFile, captureInfo)` (`:1405`); `ExifWriter.kt:152` always writes
  `TAG_ORIENTATION = ORIENTATION_NORMAL` because the pixels are already rotated.
- Quality comes from `settings.preferences.photoQuality` (`data/UserPreferences.kt:185`, key
  `photo_quality`, default 95).
- YUV captures currently get `sharpening = 0f` and zero denoise from
  `CameraViewModel.processStacking:5624 resolveCaptureSharpening(...)` /
  `:5629 resolveCaptureDenoiseStrengths(...)` (both neutral for non-RAW). `metadata.sharpening` is
  consumed by the JPEG bitmap pipeline at `GalleryManager.kt:1967` + `:1995`.

## 5. Where settings and the UI toggles live

- Storage: `data/UserPreferences.kt` delegate style (`bool/int/float(...)`; e.g.
  `:190 var useP010 by bool("use_p010", false)`).
- Controller sync: `CameraViewModel.kt:1540 syncPreference(...)`; usage list `:1833-1870`
  (e.g. `:1855 syncPreference({ it.useP010 }, cameraController::setUseP010)`).
- Settings UI: `ui/settings/SettingsScreen.kt:392 var useP010 by
  rememberPreference(UserPreferences::useP010)`; `SwitchSettingItem(title, description, checked,
  onCheckedChange)` (example `:2055`, quality section next to `settings_edge_level` / P010 / P3).
  Helpers: `ui/prefs/PrefState.kt:32 preferenceValue`, `:49 rememberPreference`.
- Debug log surface: `utils/PLog.kt:19` (500-entry in-memory ring) rendered by
  `ui/components/LogViewerDialog.kt:42`, opened from `SettingsScreen.kt:2995` (Help & About page).
- Zoom UI: `ui/camera/CameraScreen.kt:1068-1093` (`zoomBar` slot, fixed height
  `CameraControlsLayoutDefaults.ZoomBarHeight = 32.dp`) and `ui/camera/ZoomControlBar.kt:66`
  (root `Box` `:168`, `CenterStart` display-mode button `:231`, `CenterEnd` metering button `:254`).
  The vertical variant is XPAN-only (`CameraScreen.kt:1683`) and is not touched.
- applicationId: `app/build.gradle.kts:14` plus `:54-56` (debug adds `.debug`). The manifest has no
  hardcoded authorities (only custom action strings), so suffixing is safe.

## 6. Amendment verification (answers to the review items)

**A1 — are 1x stills under mode-ON stacked?** No. Multi-frame JPG stacking requires the user's
`useJpgMax` toggle: `CameraViewModel.kt:997-1002` resolves `multiFrameOutputScale` to `null` when
neither `useJpgMax` nor `useRawMax` is set (`:521-533`), and `CameraState.isMultiFrameEnabled`
(`:455-461`) is false when `multiFrameOutputScale == null` — so `captureImageRequestCount` returns 1
and `performCapture` sends a single request.
Therefore mode-ON must force the stacking path at **all** zoom levels. Design: while the mode is ON,
`CameraState` carries `detailZoomEnabled = true`, and the derived properties fold it in
(`isMultiFrameEnabled` → true, `activeMultiFrameCount` → `DETAIL_ZOOM_FRAME_COUNT = 8`). Verified
against every call site of those properties (`Camera2Controller.kt:489, 1492, 5975, 6013, 8508, 8598,
8687, 8935, 9244, 9256, 9331, 9412, 9414`; `CameraViewModel.kt:3203`):
- `< 2x`: the ordinary still path runs and now sends 8 requests (`captureBurst`) → same merge path.
- `>= 2x`: `captureAt` intercepts and the repeating-request collector supplies the 8 frames.
- `shouldUseMultiFrameTorch` (`:9243`) needs flash SINGLE → excluded by the gate (A6).
- `shouldUseJpgMaxHdrCapture` (`:9232`) needs `useJpgMaxHdrComposition`, which is hardcoded `false`
  (`UserPreferences.kt:435`) and is additionally excluded by the gate.
- `canUseRawZsl` (`:8492`) needs `isProfessionalMode` (RAW) → mode-ON never arms it in YUV.
- The user's own `useJpgMax` / `useRawMax` preferences are not modified; only the derived capture-time
  interpretation is.

**A2 — request keys logged and never overridden.** At collection start the collector builds the
repeating request from the current `previewRequestBuilder` and logs, from that exact `CaptureRequest`:
`USE_CASE` (1), `NOISE_REDUCTION_MODE`, `EDGE_MODE`, `TONEMAP_MODE`, `HOT_PIXEL_MODE`,
`DISTORTION_CORRECTION_MODE`, `CONTROL_CAPTURE_INTENT`, `CONTROL_ENABLE_ZSL`, plus
`CONTROL_ZOOM_RATIO` / `SCALER_CROP_REGION`. Those values come from `applyBaseCameraSettings`
(`:4805-4888`: `applyEdgeSettings`, `applyNoiseReductionSettings(isCapture = false)` at `:4875`,
`applyStillPostProcessingSettings` → `applyFastStillPostProcessingSettings` `:6063`; ZSL is only
touched by capture paths, `:4863`). The collector adds exactly one target and never writes any of
these keys.

**A3 — settle frames.** Each of the 30 settle frames is acquired and closed immediately inside the
same listener call; no image is retained for the settle phase. The collector keeps at most
`DETAIL_ZOOM_FRAME_COUNT` retained frames plus a bounded pairing map, and it never acquires a new
image when `openImagesCount + reservedImageCount()` leaves no headroom (`canAcquireImage`, `:1497`),
so this path cannot create an `ImageReader` max-images stall.

**A4 — threading, timeout, teardown.** All collector state is mutated only on `cameraHandler` (the
same dispatch guard `setZoomRatio` uses, `:7082-7088`). A hard timeout
(`DETAIL_ZOOM_CAPTURE_TIMEOUT_MS`) fails the capture and restores the repeating request. Teardown
hooks are the existing `clearCameraSessionState` / `resetPreviewAfterCapture` /
`safeCloseCaptureSession` paths, which close pending frames and reset the collector; `onClosed` /
`onError` / `onDisconnected` already route through those callbacks. The collector never holds a
`CameraDevice` or `CameraCaptureSession` reference — it asks the controller to re-submit, which is a
no-op when `captureSession == null`, so a closed device is never touched.

**A5 — output geometry.** With `outputScale = 1f` (forced for Detail Zoom),
`MultiFrameStacker.processBurst` → `GlesYuvStacker` perform no scaling, and for YUV
`shouldIncludeCropRegionInOutputSize` is `false` (`CameraViewModel.kt:6399`), so the already-zoomed
buffer is not cropped again. Expected JPEG dimensions from
`BitmapUtils.calculateProcessedRect(4080, 3060, 4:3, null, rotation)`:
- landscape device (rotation 0/180): **4080x3060**
- portrait device (rotation 90/270): **3060x4080** — `calculateProcessedRect` swaps the rect and
  `ExifWriter.kt:152` writes `ORIENTATION_NORMAL`, i.e. rotation is baked into the pixels.
Either way the pixel count is the full 12.48MP stream: no crop and no resample. The "decodes to
4080x3060" check therefore has to be done in landscape, or by comparing both edges.

**A6 — additional regime conditions.** Beyond the base gate (PHOTO, no RAW, no Ultra-HD, no P010,
live photo off, YUV_420_888, use case supported), mode-ON also requires
`state.flashMode == CameraMetadata.FLASH_MODE_OFF`, `usesCameraAutoExposure(state)` (`:8561`) and
`state.isAutoExposure` (ISO/shutter/aperture all auto), `!state.useMultipleExposure`,
`!state.isHdrPlusBracketExposureEnabled`, `!state.useJpgMaxHdrComposition`, and no running
`hdrBracketCapturing` / `burstCapturing` sequence. `CameraState` has no night-mode field (only
`flashMode` 0/1/2 and `droMode`), so none is gated. When any condition is unmet, the capture
silently uses the pre-existing path with the detail flag cleared.

**A7 — sharpening.** `metadata.sharpening` is applied to the JPEG bitmap at `GalleryManager.kt:1967`
+ `:1995` (`photoProcessor.processBitmap(..., sharpening = bitmapSharpeningValue)`) for non-RAW
photos, within the `RawSharpeningDefaults` domain 0f..2f (default 1f). Detail Zoom takes it from
`detail_zoom_sharpening`, default **0.5f** (half of the default strength = "low"); `0f` disables it,
which is the A/B knob. Denoise stays at the existing YUV values (0 luma / 0 chroma): no denoising on
top of stacking.

## 7. Approved scope (option 3, as instructed)

- Use case 1 is attached to the photo stream **whenever the mode is ON**; no session is rebuilt when
  zoom crosses 2x (no viewfinder flicker). The collector path itself only runs at `zoomRatio >= 2f`.
- Frame count is fixed at **8** (`DETAIL_ZOOM_FRAME_COUNT`); no frame-count setting.
- UI: settings-page toggle + debug-log toggle only. **No** chip in `ZoomControlBar`, no zoom-bar
  layout changes.
- Accepted consequence: while the mode is ON, still captures at any zoom use the light-NR stream
  (`SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW`), and 1x captures are force-stacked (8 frames) per A1.

## 8. Change set and commit plan (one commit per step)

| Step | Files | Reason |
|---|---|---|
| 1 (this commit) | `docs/detail-zoom-plan.md` | Plan + amendment verification |
| 2 | `data/UserPreferences.kt`, `res/values/strings.xml`, `res/values-zh-rCN/strings.xml`, `ui/settings/SettingsScreen.kt` | `detail_zoom_enabled` (default false) and `detail_zoom_debug_log` (default false) settings + strings |
| 3 | `camera/CameraState.kt`, `camera/Camera2Controller.kt`, `viewmodel/CameraViewModel.kt` (syncPreference only) | Detail flag in state, derived multi-frame interpretation, use case 1 on the photo stream, controller setter |
| 4 | `camera/DetailZoomFrameCollector.kt` (new), `camera/Camera2Controller.kt` (captureAt interception, listener/`previewCallback` routing, delivery, teardown, timeout) | Collector: 30-frame settle, 8 captured frames, delivery through the existing pipeline |
| 5 | `viewmodel/CameraViewModel.kt` (`processStacking`) | Detail sharpening (0.5 default), `outputScale = 1f`, JPEG quality 95, debug line |
| 6 | `app/build.gradle.kts` | `applicationIdSuffix = ".detail"` |

Build check after every step: `./gradlew compileDefaultDebugKotlin`; final check
`./gradlew assembleDefaultDebug` (a flavor dimension exists, so plain `assembleDebug` does not exist).

## 9. Verification plan

Automated:
1. `./gradlew compileDefaultDebugKotlin` after each step; `./gradlew assembleDefaultDebug` at the end.
2. Confirm mode-OFF behaviour is untouched (no changed defaults; new code only reachable behind the
   new flags).

On device (Redmi Note 14 Pro+ 5G, camera `0`, tripod, static target, fixed indoor light):
1. Install both APKs: original `com.hinnka.mycamera.debug` and `com.hinnka.mycamera.detail.debug`.
2. Mode OFF: 1x / 2x / 4x. Mode ON: 2x / 4x (8 frames).
3. Pull the JPEGs and decode them (PIL / `magick identify`); in landscape expect 4080x3060 (portrait:
   3060x4080 per A5).
4. Compare 100% crops of identical framing: ON should retain more detail at 2x/4x, with stacking
   suppressing the extra noise; 1x ON should be at least as good as OFF (both stacked).
5. Enable the debug log → Settings → Help & About → log viewer: one line per Detail Zoom capture with
   the request keys (A2), frame count, ISO and exposure time.
6. Fallback check: with RAW / Ultra-HD / P010 / flash / manual exposure selected, the capture must
   behave exactly as before and log the gate reason.

## 10. Risks and limitations

- Collecting 30 + 8 frames of 12MP YUV takes roughly 2-4 s at typical frame rates, and the preview
  frame rate can dip while the 12MP stream is a target of the repeating request.
- The HAL keeps running its preview pipeline, so NR/EDGE/TONEMAP modes are whatever the preview uses
  (logged, never overridden).
- Portrait captures produce 3060x4080 pixels (rotation baked in) rather than 4080x3060 (A5).
- If `SCALER_AVAILABLE_STREAM_USE_CASES` lacks PREVIEW, the whole feature silently falls back.
- While the mode is ON, non-detail captures also run on the light-NR stream (accepted, §7).