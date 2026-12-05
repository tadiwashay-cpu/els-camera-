# ELS Camera roadmap

Working notes for ELS Camera (built on Open Camera, GPL v3+). The full plan is the
"ELS Camera: Developer Brief" (Oct 19, 2026).

## Phases

| # | Phase | Status |
|---|-------|--------|
| 1 | Setup: source in repo, Build APK workflow | Done |
| 2 | Capability report (Settings > ELS capability report) | Done, run on Redmi 12C |
| 3 | Image quality: sharpening off, noise reduction, colour presets | Done except live preview of the look |
| 4 | Full resolution: 2K in, 1080p out, Quality/Performance switch, HUD | Done, needs testing on the 12C |
| 5 | Stabilization core: frame analysis, rotation estimate, smoothing, GPU warp | |
| 6 | Rolling-shutter mesh warp and horizon lock | |
| 7 | Walk, Pan and Super Steady modes | |
| 8 | Polish: thermal tuning, post-record pass, Auto mode | |

## Phase 4 notes

- Quality capture (default): the camera writes the largest same-aspect size above the recording
  size, up to 2560 wide and 1.5x the output, that it can deliver at the recording frame rate
  (2560x1440 for 1080p on the 12C). The GPU stage scales it down. Only on FULL or LEVEL_3
  cameras; if a session still fails to configure, ELS switches to Performance and says so.
- Performance: the camera writes the recording size; the GPU stage runs only for a look.
- Recording HUD (Settings > Video > ELS recording HUD): capture -> output size, fps, dropped
  frames, frame time in the GPU stage, file size, battery temperature. Yellow means fps is below
  90% of the target or frames take longer than the frame interval.

## Redmi 12C findings (capability report, Dec 2026)

- No gyroscope. Accelerometer up to 200 Hz, plus virtual rotation vector sensors derived from it.
- Back camera is FULL level. 2560x1440 at 30 fps is exposed to apps, for recording, GPU and
  YUV analysis; 3840x2160 at 30 fps is exposed too.
- Sharpening off (EDGE_MODE_OFF) and noise reduction off/minimal are supported.
- No EIS or OIS in the camera.
- Timestamp source is "unknown", so camera frame times can't be matched exactly to sensor
  readings. Fine for horizon levelling; another reason stabilization must be vision-based.
- Encoders: hardware H.264 handles 2560x1440@30; HEVC reports it can't do 1440p30, so use
  H.264. The encoder check says "1920x1080@30: no", most likely an MTK alignment quirk
  (1088 rows); the camcorder profile records 1080p30 at 20 Mbps, so 1080p works.

## Requested for after the main goals work

- Lighting: research how professional cameras and the human eye handle light in software
  (for example local tone mapping, highlight roll-off, adaptation to brightness changes) and
  add a version of it to the ELS pipeline.
- Simplify the UI: hide Open Camera options that ELS doesn't need.
