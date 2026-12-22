# System log

Running record of builds, device tests and decisions. Newest entry at the bottom.
Each session appends: what changed, build number and CI result, device results, decisions, open issues.

---

## 2026-12-20: Project start and milestone 1

**Decisions**
- Goal: open-source, no-subscription motion console for under $50, inspired by camera-based
  family consoles. Reverse engineering or unlocking the commercial console's paid content is out of scope.
- Platform: native Android (Kotlin) instead of a web app, for camera lens control and a console-style launch.
- Display path: Samsung DeX over USB-C HDMI on a used Galaxy flagship. Devices without video out
  (e.g. Tab S6 Lite) play on their own screen; a Wi-Fi game-state link to a TV renderer is the later fallback.
- No custom ROM: it would remove DeX, trip Knox and degrade the camera. Stock One UI is locked down instead.
- Delivery: GitHub Actions builds every push to main and publishes `build-N` releases; installs happen on-device.

**Devices evaluated**
- Maxwest Nitro G55: rejected (no DeX or video out, low-end chip, swollen battery; battery removed and disposed).
- Galaxy A10e (SM-A102U) and Cloud Mobile phone: rejected (no DeX or video out, too slow).
- iPhone: workable hardware, but sideloading needs a Mac or a paid developer account; not pursued.
- Galaxy Tab S6 Lite: no video out over USB-C; kept as an on-screen test device.
- Galaxy S8 (SM-G950W): selected as the primary device. Wired DeX works.
  Touchscreen dead, one display corner black; controlled with a mouse, keyboard and PS controller.

**Changes**
- Milestone 1 app: camera, pose tracking (1-4 players), smoothing, skeleton overlay, stats HUD,
  gamepad/touch menu, crash screen, share logs.
- CI workflow with model download, cached dev signing key and automatic releases.

**Builds**
- Build 1: CI passed, release `build-1` published.

**Open issues**
- No device performance numbers yet (HUD values from the S8 needed).
- DeX full-screen and controller focus behaviour not yet verified on the S8.

---

## 2026-12-21: Device setup and handoff

**Device**
- S8 running DeX on the TV. Factory reset skipped: reset protection asks for accounts the user
  can't access, and a forced reset would lock the phone. Photos backed up and personal data removed instead.

**Changes**
- Added `CLAUDE.md` (agent handoff) and this system log.

**Next**
- Install the latest build on the S8 via DeX, report HUD numbers, then start milestone 2 (slicing game).

---

## 2026-12-21: Milestone 2, Lantern Slash

**Changes**
- `SliceGame.kt`: original slicing game. Lanterns arc up, wrist segments between pose frames slice them
  (swipe speed threshold 1.2 heights/s, hit radius + 0.02 pad), thunder orbs cost 25 points and reset combo,
  per-player combo multiplier (x1..x5), multi-slice bonus, 60/75/90 s rounds, difficulty ramps over the round.
  1-4 players, each scored by tracked slot.
- `GameRenderer.kt`: lanterns, split halves, wrist trails, popups, scoreboard, timer, ready/result overlays.
- Controls: Cross/A or mouse click starts/restarts when idle; Options/Start opens the menu (game pauses);
  mouse click during a round opens the menu. Menu gained "Round length" and "Start / restart game";
  d-pad left/right cycles Players and Round length.
- `PoseFrame.timestampNanos` added so swipe speed uses real frame timing.

**Build**
- Compiles locally (`compileDebugKotlin`). CI build number pending push to main.

**Open issues**
- Still need S8 HUD numbers (fps, inference, camera-to-pose, GPU/CPU) before tuning One Euro or hit thresholds.
- Swipe threshold, lantern size, gravity are untested on device; expect tuning after first play test.
- DeX fullscreen/focus behaviour still unverified.
- Workflow "unpack uploaded source zip" step is still a no-op leftover.

---

## 2026-12-21: Tracking efficiency, full-screen rendering, DeX window

**Changes**
- Camera: frames are dropped before any pixel work while the tracker is busy; upright frames are copied
  into 3 reused bitmaps (no per-frame allocation, no mirror copy); front-camera mirroring moved to
  landmark x and the draw call; camera thread at urgent-display priority; AE fps range of 30+ requested
  (shorter exposure, fresher frames); render thread at display priority.
- Tracking: wrists and hands use a much more responsive One Euro filter (min cutoff 2.5, beta 12);
  presence/tracking confidence 0.4 so the fast landmark tracker stays locked during swipes.
- Rendering: camera and game now cover the whole screen (center crop) instead of a 4:3 letterbox; pose and
  game coordinates use the same mapping. HUD "Camera fps" renamed "Frames used" (it now counts only frames
  handed to the tracker).
- DeX: manifest `resizeableActivity=true` and `<layout>` default size 100% x 100%; cutout mode short edges.

**Build**
- Compiles locally. CI result pending merge to main.

**Open issues**
- None of this is measured on the S8 yet. Need HUD numbers before and after (Tracking fps, Inference ms,
  Camera-to-pose ms, GPU/CPU).
- DeX maximize behaviour is a best-effort manifest fix; confirm on device. If the window still opens small,
  report its size and I will add a maximize path.
- Multi-pose (Players > 1) disables MediaPipe's fast tracker path; keep Players at 1 on the S8 if fps is low.

---

## 2026-12-21: Tracking engine rewrite (MediaPipe -> MoveNet on TFLite)

**Why**: device performance from build 4 was not acceptable. MediaPipe's two-stage BlazePose pipeline,
Bitmap input and async hand-off cost too much on the S8's Snapdragon 835.

**Changes**
- Removed MediaPipe. `MoveNetTracker`: TFLite interpreter run synchronously on the camera analysis
  thread. Single-pose Lightning (192 px) or Thunder (256 px), re-cropped around the body every frame
  (`MoveNetCrop`, reference algorithm); MultiPose (192x256) when Players > 1.
- `FrameSampler`: bilinear crop-and-resize straight from the camera's RGBA buffer into the model input;
  no per-frame Bitmap, no extra copies. Display bitmap copied only when the camera feed is shown.
- Processor Auto benchmarks CPU (4 threads, XNNPACK) vs GPU delegate once per model and keeps the faster.
- Camera-to-pose latency now uses the sensor timestamp when its clock is realtime.
- Menu rebuilt as a data-driven list; new "Model: Fast/Accurate" and "Processor: Auto/Cpu/Gpu".
- APK limited to arm64-v8a and armeabi-v7a; MediaPipe removed (APK much smaller, faster install).
- Unit tests for crop logic and the sampler (`./gradlew :app:testDebugUnitTest`).

**Build**: compiles and unit tests pass locally; CI result recorded in the next entry.

**Open issues**
- Nothing measured on the S8 yet. Need HUD: Camera fps, Tracking fps, Prep ms, Inference ms,
  Camera-to-pose ms, and which processor Auto picked (also in Share logs).
- Accuracy of wrist keypoints (MoveNet scores) vs thresholds (0.3) untested; tune after device report.
- Multiple players are not tested at all.

---

## 2026-12-21: Review pass and camera mirroring

**Changes**
- Mirroring: the back camera was shown unmirrored while the front was mirrored, so one setup looked
  inverted. Both cameras are now mirrored (landmark x flipped and the image drawn flipped), so either
  one behaves like a mirror. Unit test covers the landmark flip.
- Review fixes in `MoveNetTracker`: the second "refine" pass now runs only right after a body is found
  (previously every frame with nobody in view cost two inferences); Auto processor builds only the
  chosen interpreter once its benchmark result is cached (previously built both on every rebuild).
- `toJoints` moved to `MoveNetKeypoints` so it is testable.

**Build**: build 5 (MoveNet rewrite) CI passed. This change is in the next build; result below once pushed.

**Open issues**
- Still no device HUD numbers for builds 4 or 5. Camera-to-pose latency falls back to frame-arrival time
  (excludes camera pipeline) if the sensor clock is not realtime.

---

## 2026-12-21: Efficiency refactor

**Changes**
- Tracker tuning: on first run per model and app version, CPU is timed at 2, 3 and 4 threads and the GPU once;
  the fastest is stored (`TrackerTuning`, SharedPreferences) so later launches skip the benchmark. Menu
  "Re-measure tracker speed" clears it. HUD shows the chosen processor, e.g. "CPU x3 (auto)".
- `FrameSampler` is now an instance with reused column tables (no per-frame arrays); 8.8 fixed-point blend in Int.
- Tracker: no per-frame `CropRegion` for the full frame, cached float view of the output buffer, multipose
  ranking by insertion sort into a fixed array (no list allocations).
- `PlayerSmoother`: no list copies or sorting for one player.
- Game: player and hand state in fixed arrays (no boxing, no per-frame sort), sqrt instead of Math.hypot.
- Renderer: scoreboard, timer and results text cached until their values change; spike trig precomputed;
  HUD measured only when its lines change; menu row rectangles reused.
- HUD adds "Pose-to-draw" (landmarks ready -> first frame that draws them) and moves render fps to the
  activity's 4 Hz HUD update.

**Build**: unit tests pass locally; CI result below once pushed.

**Open issues**
- Still no device numbers. The real bottleneck on the S8 (inference vs camera conversion vs render) is unknown;
  the HUD now shows each stage separately so the next report can pinpoint it.

---

## 2026-12-21: Console UI, five games, display path rework

**Device results reported (build 7, S8 in DeX, back camera)**
- Render 60 fps, Camera 30 fps, Tracking 29 fps; Prep 2 ms, Inference 15 ms (GPU chosen by auto
  tuning), Camera-to-pose 26 ms, Pose-to-draw 12 ms. Lantern Slash round: 350 pts, 45 sliced.
- Conclusion: tracking already runs at camera rate; the model is no longer the bottleneck.

**Decisions**
- Camera image now goes through CameraX Preview into PreviewView (GPU composited) instead of copying
  every analysis frame into a Bitmap; the overlay SurfaceView is transparent and on top.
- Analysis 640x360 (16:9, same field of view as the preview and the TV) instead of 640x480.
- Camera asks for its highest steady frame-rate range (60 fps if offered; falls back if binding fails).
- Hands predicted 35 ms ahead in the smoother and extrapolated per 60 fps render frame.
- All audio synthesized at runtime (no asset licensing).

**Changes**
- New UI shell: home/game picker with animated cards and best scores, settings, high-score screen
  (top 10 per game, kept on device), pause menu, results with "NEW BEST" ranks. Controller, mouse,
  touch and hand-dwell selection.
- Games: Pulse Blades (rhythm block cutting, hand colors and cut directions, generated music sets the
  beat clock), Lantern Slash (ported), Keeper (goalkeeper), Pop Pads (reaction targets), Shape Shift
  (pose-matching walls). Shared `MotionGame` loop: countdown, timer, combos, popups, trails, HUD.
- New settings: Sound, Reset all scores (press twice).
- Unit tests: synthesizer, combo multiplier, segment distance (plus existing tracker tests).

**Build**: compiles and unit tests pass locally; CI result in the next entry.

**Open issues**
- Not run on a device yet: check DeX overlay (transparent SurfaceView over PreviewView), audio over HDMI,
  and whether the camera now reports 60 fps (HUD shows "asked a-b").
- Audio output latency over HDMI is not compensated in Pulse Blades; if cuts feel early or late, add an offset.
- Game difficulty and hit windows untuned.


---

## 2026-12-21: Two-player rework, latency, lobby, game fixes

**Build 8**: CI passed. User report (no HUD numbers): games are good; still some latency; two players far
too slow; a second player appears in one-player mode; goal and rhythm games too hard; wants a player
selection screen and more polish.

**Causes found**
- Phantom player: `PlayerSmoother` opened slot 2 whenever the body center jumped > 25% of the screen.
- Slow two-player mode: MultiPose was barred from the GPU and ran on the CPU only.
- Every release so far was the debuggable variant, which Android runs with optimizations disabled.
- The render loop drew unpaced, so finished frames could queue in front of the display.
- Hand prediction used a heavily lagged velocity (1 Hz cutoff) and ready time instead of capture time.

**Decisions**
- Maximum players cut from 4 to 2; MultiPose model removed. Two cropped Lightning passes instead.
- Release variant (no R8, to avoid breaking TFLite JNI without a device to test on) plus baseline profile.
- GPU delegate: sustained-speed preference, compiled programs cached on disk. Preview 1080p -> 720p.
- Difficulty Easy/Normal/Hard; Hard is close to the old tuning.

**Changes**
- Lobby with player count, named players (renamable), difficulty and live "camera sees you" status.
- Rounds wait for all players, freeze when nobody is in view, resume with a countdown.
- Keeper: landing circle turns green when covered, hold-to-save, slower, own goal per player.
- Pulse Blades: closing-frame timing cue, wrong hand ignored, wrong direction still scores below Hard,
  arrows introduced gradually, own lanes per player, smooth music clock, Beat sync setting.
- Fixed: bombs overlapping blocks, music ignoring Sound off, music thread spinning while paused, free Pop
  Pads points on resting hands, misses charged to the wrong player, Lantern combos never breaking, Shape
  Shift judging on stale arms, ties showing two winners, zero scores on the scoreboard.

**Build**: 31 unit tests pass and the release APK builds locally (29.6 MB, was 40 MB). CI result in the next entry.

**Open issues**
- Not run on a device. Unverified: two-player frame rate on the S8, telling apart two real people
  (especially when they cross), GPU program cache on Adreno, real camera timestamps.
- Camera-to-pose may read higher than before: it now counts from the real capture time.

---

## 2026-12-21: Code review of the two-player rework, easier Pulse Blades, two-player load

**Build 9**: CI passed (started by hand on the working branch, not merged to main). User report: Pulse Blades
blocks extremely difficult to hit; two-player believed very laggy and still needs testing. No HUD numbers.

**Review findings, fixed**
- One blurred frame during a fast swing threw the whole swing away. Swings now bridge up to 0.25 s.
- Hits were measured at the wrist (MoveNet's last keypoint). Now at the hand, extended from the forearm.
- Low-confidence keypoints fed the smoothing filters and corrupted hand velocity.
- Beat timing ignored camera and TV delay, so natural cuts counted as late.
- Two back-to-back GPU passes (~30 of every 33 ms on the S8, from build 7's 15 ms) starved drawing. The
  parallel CPU engine is now preferred even if up to 30% slower, and `Pace` alternates players if overloaded.
- Someone already in view could end up as player 1 on the right side. Newcomers are now seated by side.

**Pulse Blades**: Easy and Normal use one big lane per hand, any movement through a block cuts it, late cuts
get more time than early ones, hands mostly alternate, bombs are Hard only.

**Checks**: a simulated imperfect player (random timing and aim error, 80 ms late, 25% of swing frames lost)
cuts all blocks on Easy and Normal. The real MoveNet model with this tracking logic (Python port, photos of two
people moved around a 640x360 frame) kept both apart side by side, swaying, leaving and returning, and gave
each their own slot back after crossing. Overlapping people drop to one player for about 10 frames.

**Open issues**
- Two-player frame rate on the S8 is still unmeasured. Needed: the stats lines during a two-player round,
  which name the mode ("GPU + CPU x2", "x2 in turn" or "taking turns").

---

## 2026-12-21: Two-player speed, hand ownership, alignment, game feedback

**User report (build 11, no HUD numbers)**: two-player lag still very high; hands sometimes do not line
up with the right person's hands; Pulse Blades too hard because blocks must be hit exactly where they
line up; Shape Shift needs more pose variety.

**Changes**
- Tracking engines: CPU engines now run int8 MoveNet (Lightning and Thunder, from TF Hub), GPU keeps
  float16. The second player's engine is always CPU, so two-player mode gets the int8 speed-up. Engine
  accepts uint8/int8/float32 tensors; an int8 model that fails to load or self-test falls back to float16.
  HUD labels say "CPU int8".
- CI: downloads the int8 models (optional) and `tools/check_models.py` loads every model and runs a
  blank frame before building. A broken float16 model fails the build; a broken int8 one is removed.
- Two players: each pass greys out the other player's torso (unless the torsos overlap), and
  `SubjectTracking.resolveLimbs` drops elbows/wrists out of a person's reach and gives a spot both
  passes claim to the person whose shoulder is nearer.
- Alignment: Preview and ImageAnalysis bound in one `UseCaseGroup` with the PreviewView's `ViewPort`;
  landmarks are normalized to the analysis crop rect, so overlay and camera image share one field of view.
  Camera rebinds after layout and when a DeX window is resized.
- Prediction cut back so hands do not run ahead of the camera picture: smoother lead 45 -> 30 ms;
  render extrapolation only bridges time since the last pose (no extra display lead), max 40 ms.
- Pulse Blades: blocks can be cut anywhere along their flight (where drawn or at their target) from
  ~55-60% of the flight (0.45 s on Hard) until just after the beat; closing-frame cue removed; cutting
  near the beat gives PERFECT (100) instead of NICE (80).
- Shape Shift: segment-based poses (straight arms, upper arm + forearm, torso lean, thighs), 23 poses in
  three tiers unlocked over the round; leg segments are only judged while the camera sees the legs;
  no repeats among the last four.
- Removed a stray `.kotlin/errors` log from the repo.

**Builds**
- Build 12: failed at the new model check (Thunder float16 gives points slightly outside 0..1 on a blank frame).
- Build 14: check loosened to -0.5..1.5; CI passed (tests + release), int8 models shipped. APK 39.6 MB.

**Open issues**
- Not measured on the S8: two-player fps with int8 (HUD should read "GPU + CPU int8 x2"), and whether
  int8 accuracy is good enough for slicing. If hands jitter more, the second engine can go back to float16.
- Viewport binding unverified in DeX; if the camera fails to start, the fallback binds without it.
- New Shape Shift poses (hands on head/hips, leans) have guessed angles; tune tolerances from play tests.

---

## 2026-12-21: Hardware pass: camera shutter, drawing size, heat

**Builds 10 and 11**: CI passed. Build 11 is `main` after PR #7 (same code as 10). User asked for the fast model by
default (it already was) and for more efficient use of the hardware. No device numbers yet.

**Changed**
- Camera exposure was automatic, which can hold the shutter open for up to 33 ms at 30 fps and blur fast hands.
  `MotionExposure` now asks for 8.3 ms with matching gain where the camera allows manual control.
- Overlay drawing is capped at 1080 lines and drops to 720 after 4 slow seconds in a game (`RenderScale`).
- Menus track every other camera frame: less heat before and between rounds.
- Stats overlay shows the real shutter time, ISO and drawing height.

**Checked and left alone**: camera preview stays on TextureView (the back camera must be mirrored, which SurfaceView
cannot do on Android 9); 32-bit libraries stay (3.5 MB, needed by cheap phones).

**Checks**: 43 unit tests pass, including a simulated camera in normal, dim, dark, changing and 50 Hz light and one
that ignores manual requests. Not tried on a real camera.

**Open issues**
- Does the S8 rear camera accept manual exposure, and is the picture bright enough? The "Shutter" stat answers it.
- Two-player frame rate on the S8 is still unmeasured.

---

## 2026-12-21: Minified release APK

**Build 13** (hardware pass): CI passed; no device results yet. There is no build 12 from this branch.

**Changed**: the user's request arrived in two fragments ("Put min for apk if", "Ci"), read as "minify the APK in CI".
Release builds now use R8 and resource shrinking. App code 7.5 MB -> 1.1 MB, APK 29.6 MB -> 27.2 MB. Names are not
obfuscated, so shared crash reports stay readable.

**Checks**: 43 unit tests pass (they run the unminified variant). In the minified APK, all TensorFlow Lite classes,
all 69 native methods and every class named in the manifest are still present. Not run on a device.

**Open issues**: the two pose models are 17.3 MB of the 27.2 MB. Removing Thunder ("Accurate") would save 12.6 MB;
waiting for the user's answer.

---

## 2026-12-21: Both lines of work combined

**Build 16**: CI passed, but it holds only the working branch and lacks the changes in builds 14 and 15 (pushed to
main by another session meanwhile). Superseded: do not test it.

**Changed**: merged main (int8 CPU engines, hand ownership, shared viewport, new Pulse Blades and Shape Shift rules)
into `claude/awesome-shannon-ie6oep` with the short camera shutter, drawing size, cooler menus and minified APK.
Fixed: after a camera restart the old manual exposure could stay on; every bind now starts from automatic.

**Checks**: 43 unit tests pass; all four models load and run. Not run on a device. Local APK 37.2 MB: the two int8
models added about 10 MB, more than minifying saved.

---

## 2026-12-21: Accurate tracking option removed

**Build 17**: CI passed. **Changed**: at the user's request, removed MoveNet Thunder and the "One-player tracking"
setting; Lightning (float16 on GPU, int8 on CPU) is the only model. APK 37.2 MB -> 17.5 MB. 43 unit tests pass.

---

## 2026-12-22: Pose model fine-tuned for fast hands and dim light

**Build 18** (Accurate option removed): CI passed. User asked to fine-tune the fast model and make it better all round.

**Changed**: both MoveNet Lightning files now come from `models/` in the repo instead of a download. They were fine-tuned
on 13,529 COCO people (about 70 minutes, 4 CPU cores) with simulated swing blur. Same graph and size as before.

**Test** (2,336 people from COCO val2017, never used in training). Joints within 20% of torso length, stock -> new:

| | wrists, GPU file | all joints, GPU file | wrists, CPU file | all joints, CPU file |
|---|---|---|---|---|
| sharp | 70.7 -> 70.9 | 79.3 -> 81.4 | 66.7 -> 65.9 | 77.2 -> 78.9 |
| smeared | 34.8 -> 66.8 | 70.1 -> 78.9 | 33.4 -> 62.3 | 68.4 -> 76.8 |
| swung around the elbow (not trained on) | 39.4 -> 62.8 | 70.7 -> 78.3 | 37.0 -> 59.2 | 69.1 -> 75.8 |
| dim and grainy | 38.6 -> 56.8 | 54.1 -> 72.9 | 35.6 -> 50.5 | 51.5 -> 69.1 |

**Open issues**: blur and dim light in that test are simulated; not tried on the S8. A second training stage on about
50,000 people is running.

---

## 2026-12-22: Crash at launch in builds 9 to 19

**Build 19** (fine-tuned model): CI passed. **User report**: build 11 crashes at launch.

**Cause**: `MainActivity` had `override var players by settings::players`. Kotlin reads `settings` for that while the
activity is being constructed, before `onCreate` sets it, so the activity could never be created. Introduced with the
player lobby (build 9); found in the released APKs of 9, 11 and 19, not in 7 or 8. The crash came before the report
dialog could be shown, and no test launched the activity.

**Changed**
- Plain getters and setters instead. New `StartupTest` launches, recreates, pauses and closes the real activity.
- `StartupGuard`: unfinished starts step down to safer modes and show the previous startup log.
- Compiled GPU programs are no longer stored on disk (suspected first, not shown to be at fault; starts may be slower).

**Checks**: 48 unit tests pass; the constructor in the new release APK no longer touches `settings`.

**Open issues**: since builds 9 to 19 could not open, nothing added in them has been seen working on a device. Earlier
notes that treat reports as coming from builds 9 to 11 are doubtful. `main` still has the bug until this is merged.

---

## 2026-12-22: Second stage of pose model training

**Builds 20 and 21** (launch fix; 21 is the same code from `main` after PR #8): CI passed. No device report yet.

**Changed**: both files in `models/` replaced by the second training stage: 51,340 people, with dim, grainy and
low-resolution pictures added, starting from the first stage. Planned for 105 minutes; a container restart ended it after
90. The shipped weights are the best checkpoint, from minute 80; scores were flat after it.

**Test** (same 2,336 unseen people, joints within 20% of torso length), stock -> first stage -> second stage:

| | wrists, GPU file | all joints, GPU file | wrists, CPU file | all joints, CPU file |
|---|---|---|---|---|
| sharp | 70.7 -> 70.9 -> 71.1 | 79.3 -> 81.4 -> 81.9 | 66.7 -> 65.9 -> 65.1 | 77.2 -> 78.9 -> 78.8 |
| smeared | 34.8 -> 66.8 -> 69.9 | 70.1 -> 78.9 -> 80.2 | 33.4 -> 62.3 -> 63.8 | 68.4 -> 76.8 -> 77.3 |
| swung around the elbow | 39.4 -> 62.8 -> 65.2 | 70.7 -> 78.3 -> 79.3 | 37.0 -> 59.2 -> 59.3 | 69.1 -> 75.8 -> 76.3 |
| dim and grainy | 38.6 -> 56.8 -> 61.8 | 54.1 -> 72.9 -> 76.5 | 35.6 -> 50.5 -> 54.2 | 51.5 -> 69.1 -> 72.1 |

**Open issues**: the CPU file loses 1.6 points on wrists in sharp pictures against stock; its 8-bit rounding is the
likely limit, not the training. Blur and dim light are simulated; nothing here has been tried on the S8.

---

## 2026-12-22: Two-player tracking setting

**Build 22** (second training stage): CI passed. No device report yet.

**User ideas**: load one model on the GPU and feed it the players alternately; keep the GPU for video work and move the
rest to the CPU. The first already existed as a fallback. Game logic, crop resizing, smoothing and sound already run on
the CPU; player 2's pose pass is the only sizeable tracking work that can move between the two.

**Changed**: "Two-player tracking" setting: Auto (as before), GPU + CPU, GPU only, GPU taking turns. The fixed choices
skip the benchmark and never switch by themselves.

**Next**: make the best one the default from play tests on the S8. GPU only gives player 2 the more accurate model
(wrists in sharp pictures 71.1 against 65.1).

---

## 2026-12-22: Three new games, hand pointer for every button

**Build 23** (two-player tracking setting): CI passed. No device report yet.

**Research**: an agent triaged competitors' motion games against this hardware. Built its top three, original names and art:
- **Rooftop Courier** (from dodge runners): lean and duck past obstacles seen 3 s ahead, grab parcels. Shoulders only.
- **Fog Painters** (from window wiping): forearms wipe fog off a picture; no timing windows.
- **Updraft** (from flap-to-fly): downstrokes lift, arms out glide, leaning steers.
Next on that list: Patch Crew (hold several spots at once), Longbow Fair (draw a bow). Ruled out: boxing, tennis, bowling,
licensed-song dancing.

**Changed**
- Home screen is a grid of four columns; score tabs likewise.
- Hand hover: the pointer used to sit on the hand in the camera picture and needed a hand above mid-torso, so low buttons
  (START, Play again, the last settings) could not be reached. `HandPointer` fixes that. A press now needs the hand to
  leave the button before it can press again.

**Language question**: no rewrite. Tracking already runs in native TensorFlow Lite and on the GPU; Kotlin only does the
light work around it. Move single hot spots to C++ only if device timings show one.

**Checks**: simulated players dodge, wipe, fly and press every button on six screens by hand. Difficulty and feel on the
S8 are unknown.

---

## 2026-12-22: First device log of build 25, fixes for what it showed

**Builds 24 and 25** (hand pointer for every button; pull request #9 merged into `main`): CI passed.

**Device report** (S8, build 25, 22 minutes): starts and runs, no errors. GPU pass 11.7 ms at first, about 18 ms later (heat is
likely, not proven). Two players on the GPU 25.6 to 35.5 ms per frame. CPU 39 ms with 2, 3 or 4 threads alike; GPU + CPU together
69 ms, so Auto refused it. Overlay dropped to 720 lines once (46 fps). Camera reported 50 Hz lamps. Every tracking setting
change reloaded the model for 4-6 s.

**Changed**
- CPU tracking really uses its threads. Cause: TensorFlow Lite's library creates its CPU delegate with default options, so one
  thread (read from its machine code; LiteRT 1.0.1 to 1.4.1 are the same). `CpuDelegate` creates it with the count we ask for.
  Run in an Android 9 x86 runtime on the build machine: 10 ms on one thread, 7-10 on two, 5-7 on three. S8 gain unknown.
- Tracking settings change without reloading the GPU model.
- In countries with only 60 Hz mains (by time zone) the shutter is 8.3 ms whatever the camera reports.
- The log gets a line every 5 s of play, the settings, and round scores. Shutter brightness steps no longer fill it.
- Fixed modes no longer log "taking turns" while both players are tracked. Unneeded phone and storage permissions removed.
- Updraft's flailing-player test failed at random (it cannot steer); its steering test covers scoring.

**Open**: whether GPU + CPU now wins on the S8; heat; difficulty.

---

## 2026-12-22: Updates from inside the app

**Build 26** (CPU threads, no model reloads, play log): CI passed. No device report yet.

**Changed**
- The app finds, downloads (checked against GitHub's SHA-256 and our signing key) and installs newer builds. The user approved
  the internet and install permissions this needs. Metered connections only get a notice.
- Builds from other branches are now prereleases, so the app follows `main` only.
- The signing key cannot be moved to repository secrets from the agent's environment (blocked). Instead a workflow reads the
  cached key three times a week, and a build without the key stops instead of silently making a new one. The schedule only runs once
  it is on `main`, and GitHub pauses schedules after 60 days without repository activity.

**Not tested**: a real install from inside the app needs a device and two builds that have the updater.

---

## 2026-12-22: Games review, GPU check, last tuning

**Build 27** (updater): CI passed, published as a prerelease. No device report.

**Games** (reviewed and changed by an agent with simulated players: competent, clumsy, idle, flailing)
- Fixed: Pulse Blades and Rooftop Courier crashed in narrow windows; Keeper counted late camera pictures as goals; Fog Painters
  windows could be out of reach; a pause in Courier spoiled later dodges; absent players were charged misses; hanging arms passed
  a Shape Shift pose.
- Standing still now earns almost nothing and waving earns less in most games. New: red X traps in Pop Pads, gold lanterns, a moth and three
  pictures in Fog Painters. Pulse Blades wants a real swipe (gentler on Easy). Old high scores are not comparable.
- Still open: waving scores well in Fog Painters on Easy; Courier has only three dodges; two-player balance was not re-measured.

**GPU check** (Android 9 x86 runtime on the build machine, no real GPU)
- Our options reach the GPU library (read from its machine code), unlike the CPU's thread count.
- It accepts every convolution. What stays on the CPU costs little, so the model was not cut differently.
- Unknown: whether the S8 uses OpenCL or OpenGL. The log now says so ("GPU setup").

**Tuning**: the app now also measures float16 against int8 on the CPU, and 2 against 3 threads beside the GPU.
