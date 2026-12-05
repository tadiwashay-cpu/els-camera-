# ELS Camera roadmap

Working notes for ELS Camera (built on Open Camera, GPL v3+). The full plan is the
"ELS Camera: Developer Brief" (Oct 19, 2026).

## Phases

| # | Phase | Status |
|---|-------|--------|
| 1 | Setup: source in repo, Build APK workflow | Done |
| 2 | Capability report (Settings > ELS capability report) | Done, run on Redmi 12C |
| 3 | Image quality: sharpening off, noise reduction, colour presets | Done except live preview of the look |
| 4 | Full resolution: 2K in, 1080p out, Quality/Performance switch, HUD | Done: 29.4 fps at 2K, 30 fps Performance on the 12C |
| 5 | Stabilization core: frame analysis, rotation estimate, smoothing, GPU warp | Done, needs testing on the 12C |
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

## Phase 5 notes (stabilization core)

Pipeline per frame, all in the GPU stage (ElsRenderer) during recording:

1. The camera frame is copied into a ring of stored frames on the GPU.
2. A 640x360 grey copy is read back and analysed on its own thread (ElsMotionEstimator):
   up to 144 points spread over a 16x9 grid, tracked with pyramidal Lucas-Kanade starting
   from the predicted motion; a 3D rotation (yaw, pitch, roll) fitted with RANSAC so moving
   people and cars are ignored, then refined on the agreeing points. If tracking is lost the
   last motion carries on, fading out.
3. ElsPathSmoother averages the camera path over the frames on both sides (Gaussian, lookahead
   of 4 frames at 2K30, 5 in Performance): no lag on steady pans, tremor removed. If the
   correction would show the frame's edge it is eased down a few frames ahead.
4. The stored frame is drawn through a 16x16 mesh warp (ElsWarp) with the colour look in the
   same pass. Crop: 1.2x with 2K capture (2133x1200 of 2560x1440, still more pixels than
   1080p), 1.1x when the camera writes only the recording size.

- The recording runs about 0.2 s behind the camera; frames keep their timestamps, and the
  held-back frames are flushed when recording stops.
- Settings > Video > ELS stabilization (on by default), and a one-tap button on the camera
  screen. Corner marks on the preview show the recorded area. The HUD's third line shows
  tracking status, points, analysis time, "N late" if the analysis fell behind, and "at edge"
  when the margin limits the correction.
- Not stabilized: the live preview (comes with the preview work), 4K (frames too large to
  hold), high-speed video, and when the camera's own video stabilization is on.
- Unit tests (app/src/test/.../ElsStabilizationTest) check it on synthetic shaky footage
  with known motion; CI runs them after building the APK.
- Frame rate (first 12C test: very good stabilization, but about 21 fps): the GL thread no
  longer waits for anything. The grey copy comes back through OpenGL ES 3 pixel buffers with
  a fence (OpenGL ES 2 phones still read it back directly), the analysis always takes the
  newest finished copy, and if it falls behind, the oldest frame is recorded with the motion
  known so far instead of waiting. One more stored frame covers the readback delay (7 at 2K).
  The HUD shows "N late" if frames had to go out before their lookahead was ready.
- Phase 6 gives each mesh row its own rotation (rolling shutter) and adds horizon lock.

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
