# ELS Camera roadmap

Working notes for ELS Camera (built on Open Camera, GPL v3+). The full plan is the
"ELS Camera: Developer Brief" (Oct 19, 2026).

## Phases

| # | Phase | Status |
|---|-------|--------|
| 1 | Setup: source in repo, Build APK workflow | Done |
| 2 | Capability report (Settings > ELS capability report) | Done, run on Redmi 12C |
| 3 | Image quality: sharpening off, noise reduction, colour presets | Done, with a live preview of the look's colours |
| 4 | Full resolution: 2K in, 1080p out, Quality/Performance switch, HUD | Done: 29.4 fps at 2K, 30 fps Performance on the 12C |
| 5 | Stabilization core: frame analysis, rotation estimate, smoothing, GPU warp | Done: very good on the 12C, 27+ fps at 2K (after the readback fix, phone at 22% battery) |
| 6 | Rolling-shutter mesh warp and horizon lock | Done: wobble gone on the 12C |
| 7 | Walk, Pan, Super Steady and Lock on point modes | Done, tested on the 12C |
| 8 | Polish: thermal tuning, Auto mode (post-record pass not needed) | Done, needs testing on the 12C |
| 9 | Light and colour engine: low-cost iPhone-style processing (plan below) | Done except the experimental and optional items (see the end of the Phase 9 notes) |
| 10 | Night video and notices: night lift, pill notices, private performance stats | Done, needs a night test on the 12C |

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

## Phase 7 notes (stabilization modes, lock on a point)

- Modes (Settings > Video > "ELS stabilization mode", or long-press the stabilization button).
  Smoothing is set per axis (pitch, yaw, roll) in seconds, and the smoothing window is
  symmetric, so steady movement passes through with no lag in every mode:

  | Mode | Lookahead | Smoothing pitch / yaw / roll | Crop (Quality / Performance) |
  |---|---|---|---|
  | Standard | 0.15 s | 0.075 / 0.075 / 0.075 s | 1.2 / 1.1 |
  | Walk | 0.4 s | 0.17 / 0.11 / 0.17 s | 1.2 / 1.1 |
  | Pan | 0.4 s | 0.12 / 0.2 / 0.2 s | 1.2 / 1.1 |
  | Super Steady | 0.5 s | 0.2 / 0.2 / 0.2 s | 1.33 / 1.2 |
  | Lock on point | 0.4 s | 0.17 / 0.17 / 0.17 s | 1.25 / 1.15 |

- Near the edge of the margin a stronger mode eases back to Standard smoothing first (seen
  coming thanks to the lookahead), and only then is the correction itself reduced. So a
  violent shake in Super Steady never looks worse than Standard.
- Lock on point: while recording in that mode, tap the subject; double-tap releases it. The
  analysis follows the point with pyramidal Lucas-Kanade on a 15x15 patch, checks it against
  the patch as it looked when chosen (so it doesn't wander), and where the patch has no
  detail (a plain wall, the sky, along an edge) assumes the point stays still in the scene.
  The steady camera turns just enough to keep the point where it was in the picture, following
  it smoothly (0.1 s) if it moves. A ring on the preview shows the point (dim if lost for now).
- Memory: the longer lookaheads need up to 18 stored frames at 2560x1440. With OpenGL ES 3
  (the 12C has it) frames are now stored as luma at full size plus colour at half size, 1.5
  bytes a pixel instead of 4, within the same 104 MB. The de-ringing and softening of the look
  now work on luma only. With OpenGL ES 2 the lookahead is shortened to what fits (the
  smoothing is weakened to match).
- HUD third line shows the mode and "locked" / "lock: point unclear" / "tap to lock".
- Tests: walking bob (0.71 degrees: Standard leaves 0.47, Walk 0.07, with no lag in the turn),
  Super Steady in a violent random shake (stays inside the frame, smoother than Standard), lock
  on a still and a moving point (held within 0.04 degrees), and point tracking on synthetic
  frames (within 0.18 pixels, for a point on a moving object and for still points on plain
  and detailed areas).

## Phase 8 notes (Auto mode, load and heat)

- Auto mode (a sixth stabilization mode): reads the camera's measured turn over the last 1.5 s
  and picks a mode. Footstep bounce (pitch and roll moving at about 1 to 5 Hz: the rate
  smoothed over 1/6 s, which removes hand tremor, less the rate smoothed over 0.5 s) means
  Walk; a steady turn of over 5 degrees a second means Pan; holding still (under 2 degrees a
  second once tremor is smoothed out) means Super Steady; anything else Standard. A new mode
  must be seen for 0.6 s, a chosen one is kept at least 1.5 s, and the thresholds to leave a
  mode are lower than to enter it, so it doesn't flicker. The smoothing eases to the new
  mode's over about 0.7 s, so a switch never jolts the picture. Auto uses a 0.5 s lookahead and
  a 1.25 crop (Quality) / 1.15 (Performance). The HUD shows "Auto: Walk" and so on.
- Load and heat: a governor watches Android's thermal status (Android 10+) and how long the
  analysis takes against the frame time. When the phone is warm (MODERATE), or the analysis
  takes over 80% of the frame time for 1 s, or frames get recorded before their lookahead is
  known, the analysis follows about half as many points (40% less time, same accuracy in
  tests). If that's not enough, or the phone is hot (SEVERE), only every other frame is
  analysed (the motion is spread over the two frames; just as accurate in tests). It steps
  back one level after 8 s of calm. Recorded frames are never dropped for this. The HUD shows
  "light analysis" / "half-rate analysis", with "warm"/"hot" when it's the temperature.
- Post-record stabilization pass: not needed. The live pipeline holds 27 to 30 fps at 2K with
  the full lookahead, which is what the post-record pass was the fallback for.
- Tests: Auto mode picks the right mode for standing still, walking, panning and moving about,
  switches still -> pan -> still without flicker (pan picked 0.9 s after it starts), and a
  change of smoothing adds no jolt. The governor steps up on heat and on slow analysis, eases
  back after cooling, and doesn't oscillate at half rate. The lighter analysis stays accurate.

## New look (Dec 2026)

- The app is now **ELS Camera**, with app id `com.els.camera`. It installs as a new app next to
  the old build, so uninstall the old one by hand. Settings start fresh, and photos and videos
  now go to DCIM/ELSCamera.
- The launcher icon is made from the ELS logo (`design/logo/els_logo.png`). It's an adaptive
  icon with a themed (monochrome) layer, plus a legacy icon for older Android versions.
- There is a new picture for every button. The pictures are drawn in
  `design/icons/make_icons.py` and rendered to PNG at each screen density. Run the script
  again after changing them; `design/icons/contact_sheet.png` shows them all.
  - White means off, ELS gold (#FFC83D) means on.
  - The shutter is a white ring and disc; record is a red disc.
  - On-screen buttons sit on a round shaded background.
- The quick menu shows the photo modes as pictures (the toast names the mode), and the chosen
  option is shown in gold.
- "Open Camera" is gone from the app's name, settings text, dialogs and translations. The
  online help and online privacy links pointed at the original app's website, so they're gone.
  The privacy policy text is ELS's own.
- New camera screen (`ui/ElsCameraUI.java`), following the iPhone-style design canvas:
  - Top bar: flash; the ELS pill (tap for the next mode, long-press for the controls); the
    output pill (opens the controls sheet). While recording, the pill shows a red timer.
  - Over the preview: a stability meter while recording, zoom pills, a gold dashed ELS crop
    frame ("ELS CROP · LOCKED" while tracking), a gold focus square and the thirds grid.
  - Bottom: ELS mode chips (Off, Auto, Standard, Walk, Pan, Steady, Lock), the VIDEO / PHOTO /
    PRO strip (PRO opens manual exposure), and gallery, shutter and switch camera. While
    recording, these become pause and snapshot.
  - Controls sheet: stabilization on/off and its modes, the video look, camera sharpening,
    noise reduction, Quality/Performance capture, photo size, the quick menu and Settings.
  - The old on-screen buttons still exist but are kept invisible (other code lays things out
    around them).
  - The camera screen is locked to portrait, like the iPhone. Recordings still follow how the
    phone is held.
- **Kept on purpose:** Settings > Open Source licences > "Based on Open Camera". It credits
  Mark Harman and the GPL v3. The GPL requires this notice, so it must stay. The Java package
  names inside the code are also unchanged; users never see them.


### Simpler camera screen and ELS settings (Dec 2026)
- Camera screen redone in a clean, minimal style: black top bar (flash, active feature, ☰ menu),
  a menu that drops from the top (video resolution or photo timer, then Settings, Stabilise,
  Gridlines, Timer, ELS controls), and a Video / Photo / Pro / More strip. More holds the extra
  features (HDR, Night, DRO, Panorama, Burst, exposure and focus stacks, Time-lapse, Slow motion).
- Every settings page now uses the ELS look: back arrow and large title, plain rows with grey
  descriptions, section labels, gold pill switches instead of tick boxes, rounded dark dialogs.
- Camera2 API is the default; existing installs are moved to it once.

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
  add a version of it to the ELS pipeline. Research done (Dec 2026, iPhone pipeline vs Redmi
  12C); the plan is Phase 9 below.
- Tester crash reports (asked Dec 2026, on hold until the user says go): a separate tester
  APK with internet permission (the public build stays offline); testers opt in on first
  launch; after a run that ended badly (crash, freeze, low-memory kill while recording) the
  diagnostics log is sent on the next launch, plus a "Send this log" button. No videos,
  location or accounts; a random tester ID. Destination: Sentry (open-source SDK, groups and
  counts problems) or a Google Form into a Sheet. Needs the user's Sentry DSN.
- Simplify the UI: hide options that ELS doesn't need. Done (Dec 2026): ElsSettingsTrim hides
  24 Open Camera settings (online help, colour effects, the camera's own stabilization,
  sharpening and noise reduction, video restarts, subtitles, force 4K, debugging and camera
  screen extras); they go back to their defaults once. Photo settings are left as they are.

## Phase 9 notes (light and colour engine)

Step 1 done (Dec 2026), each with its own setting in Settings > Video:
- Adaptive brightness (ElsToneAdapter, JVM-tested in ElsToneTest): each analysed grey copy gives
  a histogram; its darkest 1% sets a black point (at most 0.06) and its middle sets a gamma that
  brings a dark scene part of the way (60%) towards normal brightness, limited to gamma 0.72
  (0.85 when the frame is nearly black, where a lift mostly shows noise) and at most 1.08 for
  bright scenes. Eased like the eye: about 0.3 s towards a darker picture, 1.5 s towards a
  brighter one. Needs the grey copy, so it runs only with ELS stabilization on.
- Soft highlights: near clipping, colours fade towards white (no flat cyan or yellow skies).
- Dither before the 8-bit output, always on, so skies and walls don't band.
- Also: Camera2 video at the default frame rate may now drop to 15 fps in low light, so night
  video gets up to twice the exposure per frame.

Dropped frames (Dec 2026): a 2560x1440 Quality capture with the de-sharpen filter was too much
for the 12C's GPU (about 11 of 30 frames a second kept). The frame meter couldn't see it, as
every frame was equally slow. ElsFrameRateGuard (JVM-tested in ElsFrameRateGuardTest) now
compares frames delivered by the camera with frames processed, so a camera that slows down in
low light doesn't count. After 1.5 s below 90% it skips the de-sharpen taps and analyses every
other frame; if that is still not enough, the capture size is remembered as too slow and later
recordings use a smaller one. With stabilization, the capture is now the smallest size with
room for the crop rather than the largest.

Step 2 done (Dec 2026): local brightness (ElsLocalTone, JVM-tested in ElsLocalToneTest), its own
setting in Settings > Video. A 16x9-cell x 8-level brightness grid from the grey copy (under
1 ms); each entry's gain moves its brightness towards the frame's log-average: 35% of the way
for shadows (gain at most 1.7, faded out below about 3% brightness, where it would show noise),
10% for highlights (gain at least 0.8). Each pixel looks up its own brightness level, so there
are no halos at edges. Gains ease over about 0.3 s. The stabilized shaders read it from a 128x9
texture (two reads a pixel); it is skipped when the frame rate guard lightens the work.

Brighter (Dec 2026, after testing at night): adaptive brightness now goes 85% of the way to a
middle grey of 0.45 (was 60% to 0.42), limited to gamma 0.55 (was 0.72). The extra limit for
nearly black frames now eases in between a middle of 0.10 and 0.03 (gamma 0.55 to 0.68)
instead of switching at one value. Local brightness lifts shadows 45% of the way (was 35%),
gain at most 1.8.

Step 3 done (Dec 2026): natural skin and sky (ElsSkinSky, JVM-tested in ElsSkinSkyTest), its own
setting in Settings > Video, applied in every ELS shader. Skin, light or dark, has nearly the
same hue, so the mask is hue (about 124 degrees in Cb/Cr) plus colourfulness relative to
brightness, not too dark or bright. Skin keeps 30% of a saturation change and 40% of a
contrast or tone-curve change, and is warmed very slightly. Sky is a fairly bright blue hue:
10% more colour and 3% deeper. Position isn't used, as which way is up depends on how the
phone is held. The shader code is built from the same Java constants that are tested.

Smoothness, quality and other phones (Dec 2026, after testing):
- Frame rate fell to 24-25 fps indoors: the camera was allowed to slow to 15 fps in low light.
  Now steady 30 fps by default (Settings > Video > Steady frame rate at night); the GPU stage
  brightens dark scenes instead. This also helps fast movement (less blur per frame).
- Lag at the start of each recording on the 12C: the frame rate guard took about 3 s to step
  down each time. Once a capture size has needed the lighter work, later recordings start with
  it.
- More than 1080p: the camera menu shows 16:9 sizes up to four (720P, 1080P, 1440P, 4K; other
  shapes stay in Settings). Sizes between camcorder profiles (1440p) used the bitrate of the
  profile below; every size now gets at least 0.3 bits a pixel (1440p30 about 33 Mbps), capped
  by the H.264 encoder's limit and 100 Mbps.
- 4K60 and OIS phones: a 30 / 60 FPS choice in the menu when the size can record at 60 fps.
  The stored-frame memory now follows the phone's RAM (104 MB under 6 GB, 224 MB at 6 GB,
  320 MB at 8 GB+), so 4K can be stabilized (it was refused at 104 MB) with a usable lookahead.
  With ELS stabilization on, OIS is switched on: the lens removes small fast shake and the blur
  within frames, ELS the larger motion it measures from the picture.
- Phones without 2K capture already capture at the recording size; the guard covers weak GPUs.

Diagnostics (Dec 2026): Settings > ELS diagnostics log. One text file per app run in the app's
own storage (last 10 kept): phone, Android, RAM and ELS settings; photo/video switches;
recording start (size, fps, bitrate, codec) and ELS setup (target fps, stabilization mode,
lookahead, OIS, EIS, noise reduction); one line a second while recording (output and camera
fps, dropped and late frames, GPU and analysis ms, tracking, correction used, load and guard
levels, thermal status, brightness gamma, noise reduction, battery temperature); a summary at
the end; caught errors; crash stack traces. Copy, Share, Save to Downloads/ELS, Clear. Errors
in the camera screen refresh, the photo/video switch and the ELS preview drawing are now caught
and logged rather than closing the app.

Step 4 done (Dec 2026): temporal noise reduction (ElsTemporalNr, JVM-tested in
ElsTemporalNrTest), its own setting in Settings > Video. Each recorded frame is blended with the
next stored frame (always there thanks to the lookahead), lined up with the rotation between
the two from the stabilization (ElsPathSmoother.relative), drawn with a second set of mesh
coordinates. Up to an equal average where the frames agree (differences up to 0.03), fading
out by 0.09 so moving things don't ghost; outside the next frame's edges, nothing. Cuts random
noise to about 70%. Costs 1 (RGBA) or 2 (compact) texture reads a pixel. Skipped when the
frame rate guard lightens the work, at the governor's minimum level, when the next frame's
motion isn't known yet, or when tracking is lost.

First diagnostics log from the 12C (1440p, Standard): fixes (Dec 2026).
- Video -> photo: Preview.getZoomRatio read the zoom while the camera was closed for the switch
  (NullPointerException, caught by the new guard). Now 1.0 while closed.
- About half the frames were recorded "late" (before their motion was known): 5 lookahead + 3
  spare stored frames, and with every-other-frame analysis a frame waits for the next one. Now
  up to 8 spare frames (at least 5, shortening the lookahead if memory is short); 1440p on the
  12C: 13 frames, 72 MB.
- The frame rate guard never acted: when ELS is slow, the camera slows down too (out 27, camera
  27). With a fixed camera frame rate (steady fps) it now also compares with that rate (93%).
- Noise reduction never ran: it was off at the load governor's lowest level, which a slow
  phone sits at (it's about the CPU analysis). Now off when the phone is hot instead.
- The first analyses took 0.4-0.6 s (code not compiled yet): ElsWarmUp runs the analysis on
  made-up frames once when video mode opens.

ELS memory setting (Dec 2026): Settings > Video > ELS memory. Auto (from the RAM, as before)
or 128 MB to 2 GB, at most 45% of the phone's RAM (ElsFrameMemory, tested in
ElsFrameMemoryTest). Each choice says what it is enough for, with the smoothest modes' half
second of lookahead (and a 1440p Quality capture for 1080p): 128 MB up to 1440p 30 fps, 256 MB
1440p 60, 512 MB 4K 60. The best for the biggest recording the camera offers is marked. A
recording only takes what it needs; more only matters for the smooth modes at 1440p/60 fps
and for stabilizing 4K at all. Android 14 doesn't let an app close others, so: choosing more
than Auto asks the user to close background apps, and on opening video mode, if free memory is
short of what ELS expects plus 300 MB, a message says so (once per run). Free memory and the
setting are in the diagnostics header, the memory used in the "ELS setup" line.

Signature look (Dec 2026): after what reviewers describe of the iPhone 13 (warm, leaning
orange-green; rich but not loud colour; lifted shadows; soft highlights; sharpening that spares
smooth areas). A preset (dering 0.8, saturation 1.08, vibrance 0.25, contrast 1.02, warmth
+0.012, tint -0.003, tone +0.08) plus texture-only sharpening (ElsSharpen, tested in
ElsSharpenTest): on brightness, only where the four neighbours' range is above 0.03 (full at
0.08), easing off on strong edges (0.25-0.5), at most 10% past the neighbours' range, 30% on
skin, none on sky. It reuses the halo removal's four texture reads. Skipped when the frame
rate guard lightens the work. In Settings > Video > ELS video look and the camera screen's
look picker; the warmth/tint/saturation/tone adjustments apply on top. Values to be tuned on
the 12C from test clips. Tip: Settings > Processing > Edge mode Off (if the camera honours it)
leaves the sharpening to ELS.

Second set of 12C logs (Dec 2026): two 1440p recordings ended 5-10 s in with no Java crash and
no pause (the process was killed or crashed in native code); GPU 120-180 ms and analysis
80-170 ms a frame, battery at 40 C (hot phone). One was "60 fps": the 12C lists 1440p as 60 fps
capable but no exposure range goes past 30. Fixes:
- The 30/60 FPS pill only shows when an exposure (AE) range reaches 60; a saved 60 the camera
  can't run is put back to the normal rate.
- The diagnostics log now says how earlier runs ended (Android 11+ exit reasons: native crash,
  freeze, low memory, task killer...) with the readable part of a native crash report or the
  frozen main thread, and if a run ended while recording.
- The frame rate guard's findings (lighter work, capture too slow) are saved when it changes
  level, not only when the recording ends: after a kill, the next recording starts lighter.

Third set of logs (Dec 2026, build els.32), 12C and a Redmi Pad 2 (mt6789):
- The Pad at 1080p: 30 fps, nothing dropped or late, tracking good throughout.
- The 12C at 1440p: no late frames any more (275 before) and no deaths mid-recording (the
  earlier runs that ended were low-memory kills in the background, after recording), but the
  camera itself delivered only 22-27 fps (116 dropped in 26 s) even at guard level 2, with
  tracking often lost. Capture was already at the recording size, so nothing was left to cut.
  The Helio G85 is rated for 1080p30 video recording; the encoder is the likely limit.
Changes:
- The recording lines and summary now give the encoder wait (how long handing a frame to the
  encoder takes), and each recording logs what the hardware encoder says it can do at that size
  (supported, measured rate, performance ratings).
- After a recording that stayed well below its frame rate at the lightest work, with capture at
  the recording size, a message suggests a smaller recording size.
- The video recorder's start error is in the log (the Pad's 3264x1840 failed to start).
- Preview: by default it now shows only the part that will be recorded (zoomed in by the
  stabilization crop; focus, lock and overlays follow). Settings > Video > "Show the
  stabilization margin" brings back the whole view with the gold frame.

Fourth set of 12C logs (build els.33):
- The encoder is not the limit: it reports 2560x1440 at 30 supported (measured 31-69 fps) and
  1080p at 55-122; the encoder wait stays 7-30 ms.
- 1440p: the camera gave 15-18 fps and Android closed the app for memory while recording, with
  the screen on (6 s in). 1080p: settles at about 29.6 fps at guard level 2, with brief dips
  (analysis up to 100 ms while tracking is lost).
- The size advice suggested 1920x1080 while recording at 1920x1080.
Changes:
- 24 fps for big sizes the phone can't do at 30: when a recording above 1080p stays well below
  30 fps even with the lightest work (saved during the recording, as these runs may not reach
  the end), or a capture that size was already too slow, later recordings at that size or
  bigger are made at 24 fps (if the camera has a range ending at 24; the camera's ranges are now
  in the log). Only with the normal ("default") frame rate: choosing 30 in Settings keeps 30.
  The resolution menu shows 24FPS for those sizes.
- The size advice is only for sizes above 1080p.
- The recording frame rate and temperature are now under the stability bars (top right),
  not on the preview.
- The camera screen adapts to the screen: controls slightly smaller on small phones and
  bigger on tablets; the shutter row, menu, More panel and ELS sheet keep a comfortable
  maximum width, centred, on wide screens; the sheet's height follows the screen; side
  insets (cutouts, navigation bar) are respected.

Correction: the 24 fps change can't switch on for the 12C. Its exposure ranges are [10,10],
[15,15], [15,20], [20,20], [5,30] and [30,30]: none ends at 24, so the camera can't be held at
24. (The Pad and phones with a 24 range do get it.) Also, 2304x1296 isn't one of the 12C's
sizes (its 16:9 sizes are 3840x2160, 2560x1440, 1920x1088/1080 and 1280x720); making it would
mean capturing 1440p, which is the part that is too slow, or scaling 1080p up, which adds no
detail. So 1920x1080 at 30 fps is the 12C's best size with ELS.

Fifth round (Dec 2026, after "the 12C still crashes"):
- Memory: phones under about 3.4 GB of RAM (3 GB class, like the 12C) get at most 72 MB of
  stored frames on Auto and 128 MB at most if chosen; Android killed the app at 1440p with 100
  MB, not with 68 MB. Settings > Video > ELS memory recommends Auto on such phones.
- Every 12C recording was slow for its first 3-4 s (GPU up to 94 ms a frame, analysis 45 ms),
  then fine. The frame rate guard took that as "this phone is slow" and saved it, so every later
  1080p recording started lighter, with noise reduction and sharpening off. Now:
  - a GPU warm-up before recording uses every stored frame and every shader once (drivers set
    them up on first use);
  - a step down in the first 6 s is taken back, once, if the phone then keeps up well for 3 s;
  - only a step down after the startup, or one still needed 12 s in, is saved for later
    recordings ("frame rate guard: level N is needed" in the log). The saved setting has a new
    name, so phones learn it again. Capture-too-slow and the 24 fps size are judged the same way.
- Sizes this phone proved too slow for, when the camera can't be held at 24 fps (the 12C at
  1440p): the resolution menu shows SLOW, and recording at one says so at the start ("too slow
  for ELS at this size (about N fps): 1920x1080 is smooth").
- Phase 9 highlight protection (Settings > Video > Keep bright skies, on by default, with ELS
  stabilization): ElsHighlightLean, tested in ElsHighlightLeanTest. When at least 2% of the grey
  copy is clipped while its middle (as it would be without the lean) is between 0.15 and 0.6,
  the exposure compensation goes a third of a stop darker, at most two thirds; it comes back a
  step once one step brighter would clip under 0.4%. A reason must last 1 s and changes are at
  least 2.5 s apart, so it doesn't flicker; the adaptive light lifts the middle back up. Not in
  scenes bright or dark all over, never when the user set exposure compensation, manual ISO or
  locked exposure; back to normal when the recording ends. Each change is in the log.
- Phase 3 live preview of the look (Settings > Video > Preview the look, on by default): in video
  mode the camera screen gets the look as a colour matrix (ElsLookPreview, tested in
  ElsLookPreviewTest): warmth, tint, saturation with an average vibrance, contrast with the tone
  curve's mid slope. What depends on the picture (adaptive light, local tone, skin and sky,
  roll-off, sharpening, noise reduction) only shows in the video.

Not done, honestly:
- EDR exposure fusion (HDR video): needs alternate short and long exposures, which halves the
  frame rate unless the sensor gives 60 fps at the capture size. The 12C's exposure ranges stop
  at 30, so on the 12C it would mean 15 fps video: not worth it. Left for a phone with 60 fps.
- ColorChecker calibration: needs a physical 24-patch chart filmed on the phone.

Sixth set of 12C logs (build els.35, at night):
- No low-memory kill, even at 1440p (121 MB of frames, 35 s). 1440p still averaged 23.8 fps.
- 1080p: the start was slow for about 12 s at night (camera 15-27 fps), not 3-4 s, so the guard
  decided the lower level was needed at 12 s and noise reduction stayed off. From 13 s on it
  ran at about 29.6 fps.
- The video was very dark: the Video picture profile had been set to REC709, whose curve is much
  darker in the shadows than the camera's own. Tracking was often lost in the dark.
Changes:
- Every stabilized recording begins with the lighter work (the start is the slowest part) and
  goes to the normal work once, after 8 s, when the phone has kept up well for 3 s (94% of a
  fixed 30, since the 12C's "30" gives 29.6). A lower level is only saved after a step down
  past 8 s or 30 s without keeping up well. The saved setting is renamed again (els.35 saved one
  from the slow night start).
- The ELS message at the start of recording says when the Video picture profile isn't Default.

- New Video picture profile "Auto: REC709 by day, sRGB at dusk, Default at night" (ElsAutoProfile,
  tested in ElsAutoProfileTest): the user found REC709 cleaner in daylight but far too dark at
  night. The light is the camera's exposure time x ISO: up to 2 (e.g. 1/100 s at ISO 200) is
  daylight, from 20 (1/30 s at ISO 600) is night, sRGB (brighter shadows than REC709) in between.
  Chosen when recording starts and while the camera screen is open (at most every 3 s, only when
  clearly past a threshold), never during a recording, as the picture would jump in brightness.
  Each change is in the log.

Next: a 12C log at 1080p (Video picture profile Default): noise reduction should come on after
about 10 s and stay on if the phone keeps up.

## Phase 10 notes (night video, notices)

- Notices: ELS's changes show in a small black pill at the top of the screen (ElsIsland) instead
  of toasts: ELS on and its size, the picture profile Auto picked, the exposure leaned for the
  sky or the night, a size that will record at 24 fps from now on, low memory. One view that is
  hidden when not in use, so it costs nothing while recording.
- Private: how a recording performed (the fps it managed) is only written to the diagnostics
  log, never shown.
- Night lift (Settings > Video > Brighter night video, on by default): while recording with ELS
  stabilization, a dark scene (middle of the picture below 0.15) gets the exposure leaned a whole
  stop brighter, as exposure compensation, so the camera uses more sensor gain. It goes back when
  the scene is bright enough (0.25) or the lift would blow out big lights (street lamps are
  allowed). Only while the exposure is the camera's own (no manual ISO, compensation 0).
- How other apps make night video brighter (research, Dec 2026): LMC 8.4's night sight is a photo
  mode (slow shutter, several frames). Bright night video comes from a longer exposure per frame,
  which means a lower frame rate and more motion blur, or from more gain, which means more grain.
  Android 15's Low Light Boost (CONTROL_AE_MODE_ON_LOW_LIGHT_BOOST_BRIGHTNESS_PRIORITY) does the
  former, down to about 10 fps; the 12C is on Android 14, so it doesn't have it. With ELS's steady
  30 fps the 12C's exposure is capped at 1/30 s, so the lift can only add gain: if the camera is
  already at its highest gain, the lift can't make it brighter. The log shows the ISO.
- Not done: a 3-frame noise reduction (previous and next frame) to clean up the lifted grain.
  First a 12C log needs to show the 2-frame one is affordable at 1080p.

## Hardware check per feature (requested Dec 2026)

Done (first part): ElsDeviceCheck, tested in ElsDeviceCheckTest. No OpenGL ES 3: ELS is off,
plain recording. Under 2.5 GB of RAM or a LEGACY camera: ELS colour looks only, no
stabilization (Settings shows why; a pill says it once). 3 GB class: frame memory limited to
72 MB and slow sizes learned (as before). Still to do from the list below: a first-run speed
benchmark per size, so slow sizes are known before the first recording.

Seventh set of 12C logs (build els.42, at night, picture profile Auto):
- Night lift was off: the user's exposure compensation was +2. The lean now adds to the user's
  compensation (keep skies still only at 0).
- The clip's middle was 40/255 (27 with REC709 before) and its brightest 1% only about 65:
  adaptive light now also stretches dark scenes with nothing near white to a white point (at
  most twice), so a clip like it comes out at about 66.
- 1080p held 28.6-29.6 fps; no low-memory close with the 72 MB cap.

Stripped back (Dec 2026, the user's request): the colour looks and the whole light and colour
engine are off (ElsRenderer.COLOUR_LOOKS = false), to test plain video at 1440p. Left: ELS
stabilization (with rolling shutter and horizon) and the look setting reduced to Auto / Off /
De-sharpen. Off and hidden: Signature/Natural/Vivid/Soft, look preview, adaptive light (and
the white point lift), soft highlights, local tone, skin and sky, ELS noise reduction, keep
skies, night lift, warmth/tint/saturation/tone, and the video picture profiles (back to
Default). What was learned about slow sizes is cleared, so 1440p is measured afresh. The code
is all still there: set COLOUR_LOOKS to true to bring it back.

In-between sizes (Dec 2026): the camera screen's resolution menu also offers the sizes between
1080p and 1440p of other shapes (on the 12C: 1920x1440 4:3 and 2480x1080 wide). On 3 GB phones
Quality capture never goes above 1440p's pixels (it would pick 2560x1920 for 1920x1440).
Plan: if the 12C records these smoothly, 1440p stops being offered on the 12C and phones like
it (to decide from the logs).

Ninth set of 12C logs (build els.48, 1920x1440 4:3 by day): 30 s held about 28 fps (27.4 after
the first second), camera 28-30, analysis about 40-45 ms, about 2 frames dropped a second. The
user rated 4:3 and the wide size as good. Changes from them:
- The "too slow at this size (about 23 fps)" note came from one recording spoiled by Android
  closing the app for memory just before. A slow size is now only learned when the camera
  itself kept its frame rate, and forgotten once a whole recording at it keeps up (>= 88%).
- The tracking copy is the same number of pixels whatever the shape (552x414 for 4:3, was
  640x480): about a quarter less analysis work at 4:3.
- Video looked sharper than photos (bright/dark outlines on edges). With de-sharpen (or Auto) the
  recording now asks the camera for no sharpening at all (EDGE_MODE_OFF, when it offers it); the
  halo removal stays, the softening drops to 0.08. The log says what the camera really used.

Tenth set of 12C logs (build els.49, 1920x1440, Super Steady): 38 s at about 26 fps after the
start, the camera itself dipping to 19-22 fps with analysis spikes to 124 ms. No "camera
sharpening" line appeared, so it's not known yet whether the 12C obeys EDGE_MODE_OFF: the log
now says once a recording what was asked, what the camera lists and what it reported.
User requests from them (done):
- A sharpness slider: a button in the top bar (video) opens it over the zoom pills. 0 none
  (halos out, softened), 1 soft, 2 natural (default, like photos), 3-9 ELS's texture-only
  sharpening 0.15-1.05, 10 the phone's own strongest sharpening (HIGH_QUALITY, else FAST)
  untouched. Below 10 the camera is asked not to sharpen. Replaces the Look and Camera
  sharpening rows in the ELS sheet and the ELS look setting. Applies to the next recording (the
  preview is the camera's own picture).
- The screen no longer turns with the phone (portrait, settings too); videos and photos still
  come out the right way up.
- After a video, no picture flying to the right (it flew to the old hidden gallery button): a
  ring fills around the gallery button until the saved video's thumbnail arrives.
- A slow size is also forgotten when ELS kept up with whatever the camera gave it.

Eighth set of 12C logs (build els.45, night then morning):
- Night: the lift worked: exposure one stop brighter on top of the user's +2, white point lift
  1.0 (the most), middle of the picture 0.04 before.
- Morning (sun): the +2 left on from the night blew out a sunny wall (up to 42% clipped) and
  skin. Keep skies was off because compensation wasn't 0. Now it works with a brighter user
  compensation, and then also leans scenes bright all over that clip.
- One low-memory close while recording at night with 72 MB (22:12): still to watch.
- The morning recordings were slow from the start (camera 12-24 fps, analysis up to 127 ms).

Original request:

Before turning a feature on, check that this phone can run it, and limit phones far below the
need:
- Read once and save: RAM, GPU (OpenGL ES 3.x), camera hardware level (LEGACY/LIMITED/FULL),
  fps ranges (24, 20-20, 15-15), Android version (Low Light Boost needs 15), thermal headroom.
- Measure once: GPU and analysis time per frame at each size (a short benchmark at first run).
- Per feature (stabilization, noise reduction, local tone, Quality capture, sizes above 1080p,
  night options): available, limited (e.g. lighter work, 1080p only), or off, with the reason
  shown in Settings instead of finding out mid-recording.
- Phones far below the need: ELS colour only, or plain recording, with a one-time pill saying why.

## Ideas taken from LMC 8.4 (ideas only, not its code)

LMC is a port of Google Camera, which is closed source, so its code can't go into a GPL app.
What it does can be done our way. Cost on the 12C:
- Stronger shadow lift at night in the tone curve (GCam's bright look): nearly free, in the
  shader ELS already runs.
- Night frame rate: record dark scenes at 20 fps (the 12C has a 20-20 range), so each frame
  can be exposed for 1/20 s instead of 1/30 s, about 0.6 of a stop brighter with less gain.
  Lighter for the phone (fewer frames), but less smooth motion. An option, not the default.
- Gain before brightening afterwards (done: the night lift).
- Merging frames to remove grain (HDR+/Night Sight's idea): ELS's 2-frame noise reduction is
  the cheap version; more frames cost GPU time and memory the 12C may not have.
- Not suitable: Night Sight's long multi-frame photo capture, learned white balance (machine
  learning), per-phone config files (tuning for other sensors).

## Phase 9 plan: light and colour engine (last phase)

Goal: the iPhone look's main ingredients at a cost the Helio G85 can afford in real time.
Apple's own software can't run here (it lives in Apple's ISP and Neural Engine), and a static
LUT can't do it either: a LUT does the same thing to every pixel, so it can't treat faces
differently from walls or bring back clipped highlights. ELS can do better than a LUT because it
already has what most of these stages need:
- a 640x360 grey copy of every frame on the CPU;
- the camera's rotation between frames;
- several frames stored on the GPU (the lookahead);
- a single GPU pass where the colour look already runs.

| iPhone stage | Cheap ELS version | Built on | Rough cost |
|---|---|---|---|
| Multi-frame noise reduction (Deep Fusion, video temporal NR) | Average each frame with the frames before and after it, aligned using the known rotation. Reject pixels that differ, so moving objects don't ghost. The camera's own NR can then be turned down, so it smears less detail | Stored frames + rotations (already there, and the frames after are free thanks to the lookahead) | 2-4 texture reads per pixel |
| Local tone mapping / Gain Table Maps | A small brightness grid built from the grey copy, 16x9 cells x 8 brightness levels. Arranging the cells by brightness as well as position stops halos at edges. The shader looks up each pixel's local brightness and applies a gain: lifts shadowed faces and ground, holds bright skies | The grey copy (CPU, under 1 ms) | 1 extra texture read |
| Per-frame video tone mapping + eye-like adaptation | Tone curve from each frame's histogram, eased over time like the eye adapts: fast toward darker, slower toward brighter (about 0.3-2 s) | The grey copy | 256-entry curve |
| Highlight roll-off | A soft shoulder instead of a hard clip, with highlights losing saturation as they near white. Plus: lean the exposure slightly darker in contrasty scenes, as a clipped highlight can't be brought back | Shader maths, exposure compensation | Negligible |
| Semantic rendering (skin, sky, foliage) | No neural network: soft masks from hue, brightness and position (skin hues; blue and bright toward the top; greens). Keep skin out of saturation and contrast boosts and warm it slightly; deepen skies a little. Kept gentle, so wood or sand mistaken for skin doesn't look wrong | Shader maths + the brightness grid | A few multiply-adds |
| 10-bit / Dolby Vision | Not possible: the 12C's encoder is 8-bit (and HEVC can't do 1440p). Instead, dither before the 8-bit output so grading doesn't band skies | Shader | Negligible |
| Photographic Styles | The existing look settings (warmth, tint, contrast, tone), applied with skin kept protected | Existing look | None |
| EDR exposure fusion (HDR video) | Experimental only: alternate short and long exposures per frame and merge pairs. This halves the frame rate unless the sensor gives 60 fps at the capture size, and risks ghosting | Camera2 repeating burst (FULL level) | Large; try last |

Order and rules:
1. Highlight roll-off, dithering and the adaptive tone curve first (cheap, biggest win for
   "flat" footage).
2. Then local tone mapping (the brightness grid), then skin/sky protection.
3. Then temporal noise reduction, measuring GPU time on the 12C (HUD frame ms).
4. Every stage has its own setting and is measured on the phone. Phase 8's thermal control turns
   the most expensive ones off first if the phone gets hot or frame time goes past the frame
   interval.
5. Optional later: a ColorChecker calibration (film a 24-patch chart, fit a 3x3 colour matrix,
   not a full 3D LUT, which over-fits on 24 patches) to neutralise the sensor's colour before the
   look.

