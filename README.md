# Open Motion Console

An open-source, subscription-free motion-game console for Android, in the spirit of camera-based
family consoles. A phone or tablet camera tracks your body with MediaPipe Pose; no extra sensors,
no accounts, no cloud.

## Status

**Milestone 1: tracker proof of concept**
- Widest available camera, upright and mirrored
- MediaPipe Pose Landmarker (1-4 players), GPU with CPU fallback
- One Euro smoothing with stable player slots
- Skeleton overlay plus stats (fps, inference time, camera-to-pose latency)
- Menu via touch or gamepad (PS controller: Options opens, Cross selects, Circle closes)
- Crash screen and "Share logs", so no PC or ADB is needed

## Install

1. On the device, open the latest release: **Releases -> Build N -> OpenMotion-N.apk**.
2. Allow installs from your browser when Android asks, then install.
3. For updates, install the newer APK over the old one, or track this repo with
   [Obtainium](https://github.com/ImranR98/Obtainium).

Every push to `main` builds a new APK with GitHub Actions.

## Roadmap

1. Tracker proof of concept (this)
2. Slicing game: wrist trails, hit detection, latency tuning
3. Launcher plus more games: target smash, goalkeeper, rhythm, pose match
4. Calibration, difficulty levels, home-screen (console) mode
5. TV output: Samsung DeX, or a Wi-Fi game-state link to a TV-side renderer

## Notes

- Builds are signed with a **development-only** key kept in the GitHub Actions cache, so new builds
  install over old ones. If the cache expires, uninstall once and reinstall.
- The pose model is downloaded during the build and is not committed.

## License

MIT. The MediaPipe model and library are Apache 2.0 (Google).
