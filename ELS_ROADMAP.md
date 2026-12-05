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
| 5 | Stabilization core: frame analysis, rotation estimate, smoothing, GPU warp | Done: very good on the 12C, 27+ fps at 2K (after the readback fix, phone at 22% battery) |
| 6 | Rolling-shutter mesh warp and horizon lock | Done, needs testing on the 12C |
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

## Phase 6 notes (rolling shutter, horizon lock)

- Rolling shutter: the sensor reads rows top to bottom over its readout time, so shake makes
  the picture wobble ("jello") and pans lean. Each mesh vertex now gets the rotation of the
  moment its input row was read: the frame's correction turned on by (row time offset x the
  camera's rotation rate), the rate taken from the vision path either side of the frame. The
  vertex's row depends on its own rotation, so it is solved in two rounds. Readout time comes
  from the camera's capture results (SENSOR_ROLLING_SHUTTER_SKEW); if the camera doesn't
  report it, half the frame interval is assumed (the HUD says "rs guessed"). The margin check
  includes the bent outline.
- Horizon lock: the accelerometer (read at 200 Hz, kept with timestamps so each frame gets the
  readings from when it was captured) gives gravity in the camera's axes (from
  SENSOR_ORIENTATION and facing). Gravity is averaged in world coordinates, two stages of 1.5 s:
  vision gives the quick changes, the accelerometer removes slow drift, and walking sway
  averages out. The steady camera is then rolled so gravity points straight down the picture
  (or across it, for portrait clips: the axis is chosen at the start). It may add up to half
  the roll the margin allows alone (about 3.3 degrees with 2K capture, less in Performance),
  eased in softly, so the shake keeps most of the margin. Off when looking straight up/down.
- Settings > Video: "ELS rolling-shutter correction" and "ELS horizon lock", both on by default.
- HUD third line adds "rs N ms" (readout time used) and "level +N.N°" (roll added).
- Tests: a synthetic rolling-shutter camera in a fast shaky pan (corrected frames match a steady
  global-shutter view: 0.8 vs 5.3 grey levels uncorrected), the bent outline staying inside the
  frame, horizon levelling (small tilts within 0.15 degrees even with exaggerated sensor noise;
  10 degrees levelled by the allowed 3.3), and the accelerometer-to-camera axes.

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
