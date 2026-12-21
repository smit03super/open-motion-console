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
