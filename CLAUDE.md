# Open Motion Console: agent handoff

Repo: smit03super/open-motion-console (public, MIT, branch: main)

## Goal
Open-source, subscription-free motion-game console for Android: a phone's camera tracks the
player's body (MoveNet on TensorFlow Lite) and drives simple active games on a TV. Total hardware budget
under $50 USD. No accounts, no cloud, no subscriptions.

## System log (required)
`docs/SYSTEM_LOG.md` is the project's running record. At the end of every session, append a
dated entry (newest at the bottom) with: what changed, the build number and whether CI passed,
device test results the user reported, decisions made, and open issues. Read it before starting.

## Current state (milestones 1-3 done)
- Kotlin single-module app `dev.openmotion.console`, minSdk 26, compile/target 35,
  AGP 8.7.3, Kotlin 2.0.21, CameraX 1.4.1, TensorFlow Lite 2.16.1 (MoveNet).
- Camera: CameraX Preview (up to 1080p, 16:9) shown by PreviewView (GPU composited, no CPU copy;
  back camera mirrored with scaleX) + ImageAnalysis RGBA 640x360 16:9 for tracking.
- Analysis -> MoveNetTracker, run synchronously on the camera thread
  (single-pose Lightning/Thunder with per-frame body re-crop; MultiPose model when players > 1;
  CPU x4 vs GPU chosen by a startup benchmark) -> One Euro smoothing + stable player slots ->
  transparent SurfaceView overlay (z-order on top) drawing skeleton, UI shell and games at display
  rate. Hands are predicted 35 ms ahead and extrapolated per render frame.
  MoveNet's 17 keypoints are mapped into the 33-point layout.
- UI (`Shell`): game picker, settings, lasting scoreboard (`Scoreboard`, on-device top 10 per game),
  pause and results. Controller: d-pad/stick move, Cross select, Circle back, Triangle scores,
  Options menu/pause. Mouse/touch click. Raised hand held on a button for 1.2 s presses it.
- Games (`games/`, shared loop `MotionGame`): Pulse Blades (rhythm block cutting, music clock),
  Lantern Slash, Keeper, Pop Pads, Shape Shift. Sound and music are synthesized (`Audio`, `Synth`).
- Crash report saved to disk and shown on next launch; "Share logs" from an in-memory ring buffer.
- CI: `.github/workflows/build.yml` builds on every push to main, downloads
  the three MoveNet `.tflite` models into assets, signs with a dev key kept in the Actions cache,
  and publishes a GitHub Release `build-N` with `OpenMotion-N.apk`.

## Target hardware
- Primary: Samsung Galaxy S8 (SM-G950W, Snapdragon 835, 4 GB, Android 9, no ultrawide)
  running wired Samsung DeX to a TV over a USB-C HDMI hub.
  Its TOUCHSCREEN IS DEAD and the display is partly black: every screen must be fully usable
  with a PS controller (Bluetooth) and with a USB mouse. Never require touch.
- Secondary: Galaxy Tab S6 Lite, played on its own screen with the front camera.
- The user has no PC. They test by installing release APKs on the device and send back
  screenshots or shared logs from an iPad. Do not assume ADB.

## Working rules
- CI is the source of truth for builds. Every push to main must compile; check the Actions run
  and the new release after each push.
- Production quality: typed, proper error handling, no placeholder TODOs.
- Original game names and art only. No Nex, Fruit Ninja or other third-party IP.
- Keep latency low: no frame queuing; measure camera-to-pose and pose-to-screen time in the HUD.
- The user prefers concise updates: what changed, what to test, what to report back.

## Open items to verify first
1. Ask the user for HUD numbers from the latest build on the S8 (Tracking fps, Inference ms,
   Camera-to-pose ms; GPU vs CPU) before tuning anything.
2. DeX behaviour: the app should open full-screen on the TV, keep landscape, and keep the camera
   running. Check window resizing and fullscreen in DeX, and that focus and controller input work.
3. Use the S8's rear camera for TV play (the phone faces the room). Confirm the menu's camera
   toggle works without touch.

## Next milestones
2-3. Done (slicing game; launcher and five games). Tune difficulty from device play tests.
4. Calibration (play-area and body-size check), difficulty levels, player count per device,
   optional home-screen/console mode, and a menu item that opens Android's uninstall prompt.
5. Later: Wi-Fi game-state link to a TV-side renderer for devices without video out.
