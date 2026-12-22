# Open Motion Console: agent handoff

Repo: smit03super/open-motion-console (public, MIT, branch: main)

## Goal
Open-source, subscription-free motion-game console for Android: a phone's camera tracks the
player's body (MoveNet on TensorFlow Lite) and drives simple active games on a TV. Total hardware budget
under $50 USD. No accounts, no cloud, no subscriptions. The only network use is the updater, which reads GitHub releases.

## System log (required)
`docs/SYSTEM_LOG.md` is the project's running record. At the end of every session, append a
dated entry (newest at the bottom) with: what changed, the build number and whether CI passed,
device test results the user reported, decisions made, and open issues. Read it before starting.

## Current state (milestones 1-3 done)
- Kotlin single-module app `dev.openmotion.console`, minSdk 26, compile/target 35,
  AGP 8.7.3, Kotlin 2.0.21, CameraX 1.4.1, TensorFlow Lite 2.16.1 (MoveNet).
- Camera: CameraX Preview (720p, 16:9) shown by PreviewView (GPU composited, no CPU copy;
  back camera mirrored with scaleX) + ImageAnalysis RGBA 640x360 16:9 for tracking.
- `MotionExposure`: short manual shutter (8.3 ms, or 10 ms under 50 Hz lamps) with matching ISO so fast hands
  do not blur; falls back to automatic when too dark or unsupported ("Sharp motion" setting).
- `RenderScale`: overlay drawn at up to 1080 lines, 720 if a game keeps missing refreshes. Menus track every
  other camera frame to keep the phone cool.
- Analysis -> `MoveNetTracker`, run synchronously on the camera thread. Single-pose Lightning
  only, max 2 players. Each player is a `Subject` with a fixed slot and own body crop (P1 searches
  screen left, P2 right; `SubjectTracking` drops duplicates). Two players = two Lightning passes per
  frame; a second CPU engine runs one in parallel unless a one-time benchmark says it is clearly slower
  (it frees the GPU for drawing), and `Pace` makes players take turns when tracking is still too heavy.
  The "Two-player tracking" setting (`TwoPlayerMode`) fixes the arrangement for comparisons on the device.
  CPU threads vs GPU also chosen by benchmark. CPU engines use int8 MoveNet, the GPU float16
  (`PoseModel.cpuAsset`, falls back to float16). Each two-player pass greys out the other player's torso,
  and `SubjectTracking.resolveLimbs` keeps arms on the right person. The number of players is set by the lobby
  (`Shell.Host.trackPlayers`), menus track one person. MoveNet's 17 keypoints map into 33 points.
- `CpuDelegate` + `app/src/main/cpp/cpu_delegate.c`: TensorFlow Lite's Java library ignores the thread count on its fast CPU
  path (2.16.1 to at least LiteRT 1.4.1), so we create that delegate ourselves. Needs the NDK and CMake versions in `app/build.gradle.kts`.
- The GPU takes 97 of the model's 145 real steps, every convolution among them; the CPU turns the heatmaps into joints (about 0.35 ms
  on a PC core). `TfliteLog` copies TensorFlow Lite's own report (OpenCL or slower OpenGL) into the shared log.
- Measured once per version: CPU threads, int8 or float16 on the CPU, and 2 or 3 threads for the second player's engine.
- Changing tracking settings keeps the loaded GPU model (`MoveNetTracker.reconfigure`); reloading it takes 4-6 s on the S8.
- `PlayLog` writes fps, model time, delays, battery temperature and free RAM to the shared log every 5 s of play.
- Games aim with `LEFT_HAND`/`RIGHT_HAND` (estimated beyond the wrist from the forearm), not the wrist.
  Timing is judged minus `inputLag` (camera and TV delay).
- `PlayerSmoother`: One Euro per slot; hands predicted up to 30 ms (camera-to-pose latency) and
  extrapolated only across the time since the last pose, so they stay on the camera picture. It never assigns slots.
- Preview and analysis share the PreviewView's `ViewPort`; landmarks are normalized to the visible crop.
- `ConsoleView`: transparent SurfaceView overlay drawn once per vsync (Choreographer on its own thread).
- UI (`Shell`): home, lobby (1/2 players, named `Profiles`, difficulty), rename, settings, scores,
  pause, results. Buttons register as they draw; d-pad focus is spatial, so new screens need no
  navigation code. `HandPointer` maps a box in front of the chest to the whole screen, so a raised hand reaches every
  button; holding for 1.2 s presses it once. Hands never press anything during a round.
- Games (`games/`, shared loop `MotionGame`): Pulse Blades, Rooftop Courier, Updraft, Fog Painters, Lantern Slash,
  Keeper, Pop Pads, Shape Shift. `Stance` measures leaning and ducking against how the player normally stands. Rounds take a `Setup` (names, level, seconds); every target has an owner; rounds wait for all
  players to be in view and freeze when nobody is. Sound and music are synthesized (`Audio`, `Synth`).
- `StartupGuard`: a start that never finishes (e.g. a driver crash) makes the next launch use a safer `StartMode`
  (no GPU, basic, camera off) and shows what it was doing. `StartupTest` launches the real activity: keep it passing,
  a crash there means the app does not open at all.
- `Updater`: at start, checks the latest GitHub release, downloads a newer build and offers it on the home screen and in settings.
  Android asks before each install; `UpdateRestart` reopens the app after it (Android 9 and older). Only builds from `main` are
  "latest"; other branches publish prereleases, which the app ignores. The signing key exists only in the Actions cache:
  `keep-signing-key.yml` keeps it alive, and a build without it fails rather than making a new one.
- Crash report saved to disk and shown on next launch; "Share logs" from an in-memory ring buffer.
- CI: `.github/workflows/build.yml` builds on every push to main, checks
  the pose models in `models/` (float16 + int8 MoveNet Lightning, fine-tuned for blur and dim light; see
  `tools/finetune/README.md`) with `tools/check_models.py`, runs the unit
  tests, builds the **release** variant (not debuggable: debuggable APKs run much slower; R8 removes unused code but
  keeps names, see `app/proguard-rules.pro`: anything native code or reflection looks up by name needs a keep rule
  there), signs with a dev key kept in the Actions cache,
  and publishes a GitHub Release `build-N` with `OpenMotion-N.apk`.

- Tests: `ScreensTest` plays every game with simulated bodies and draws all screens with real Skia
  (Robolectric); screenshots land in `app/build/screens`. Look at them after UI changes.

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
2-3. Done (slicing game; launcher and eight games). Tune difficulty from device play tests.
4. Calibration (play-area and body-size check),
   optional home-screen/console mode, and a menu item that opens Android's uninstall prompt.
5. Later: Wi-Fi game-state link to a TV-side renderer for devices without video out.
