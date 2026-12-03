# Changelog

## 0.1.2 — 2026-12-03

- Added a Linux user-space driver with a selectable PipeWire sink, a dry run for routing checks, and an evdev backend for rumble and experimental periodic force feedback.
- Added Linux x86-64 and ARM64 packaging, routing and hardware setup instructions, and automated backend tests.
- Applied the project version to the Linux distribution and Android APK. The Android version code is now `3`.
- Cross-compiled both Linux packages and passed the JVM tests. Live PipeWire routing and actuator output still require validation on Linux.

## 0.1.1 — 2026-12-03

- Renamed the GitHub repository to `Haptic-Audio-Driver` and the Gradle project to **Haptic Audio Driver**.
- Revised the README to describe the cross-platform audio driver goal, with Android as the first implementation and macOS, Linux, and Windows on the roadmap.
- Increased the Android app version to `0.1.1` and its version code to `2`. The app keeps the same Android package ID for in-place upgrades.
- Added the initial Android prototype and supporting documentation to the GitHub fork.

## 0.1.0 — local prototype

- Added the Android app, shared PCM analysis engine, ARM64 debug build, and automated signal-processing and drive-budget tests.
- Preserved the NO SPEAKER macOS implementation, Git history, and MIT license.
