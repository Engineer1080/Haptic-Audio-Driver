# Haptic Audio Driver

*Turning haptic actuators into audio output devices.*

Haptic Audio Driver (HAD) is a project to build a cross-platform audio driver for devices with haptic actuators. Its goal is to make vibration motors, haptic trackpads, and other compatible actuators available as audio outputs. A shared signal engine converts PCM audio into actuator commands. Platform and device backends handle audio routing, hardware capabilities, and safe playback.

## Platform roadmap

| Platform | Status |
| --- | --- |
| Android | First implementation. The prototype is a native app for ARM64 phones, with the OnePlus 12 as the initial hardware target. A system-selectable audio output is a later integration. |
| macOS | NO SPEAKER provides the original trackpad implementation. A HAD backend and system audio output are future work. |
| Linux | User-space PipeWire virtual output with an experimental evdev force-feedback backend. See the [Linux setup and build guide](linux/README.md). |
| Windows | Planned actuator backend and virtual audio output. |

## Android prototype

On hardware that exposes frequency control, HAD asks the motor to produce tones, melodies, and experimental speech. Imported audio and synthesized speech go straight to the shared signal engine for actuator-only output. The Android app currently exposes playback and capture through its own interface.

The ARM64 debug build targets Android 16 and requires Android 8.0 or later. HAD probes the installed firmware for actuator capabilities. Frequency range, loudness, speech intelligibility, and end-to-end latency on the OnePlus 12 still need device measurements. [OnePlus 12 specifications](https://www.oneplus.com/uk/12/specs)

## Build and install on Android

Use JDK 17, Android SDK Platform 36, Build Tools 35.0.0 and Android SDK Platform Tools. Set `ANDROID_HOME` to the SDK root or configure `sdk.dir` in `local.properties`. The repository includes the Gradle wrapper.

```powershell
.\gradlew.bat :engine:test :app:assembleDebug :app:lintDebug
```

On macOS or Linux, use `sh ./gradlew` with the same tasks. The signed debug package is generated at `app/build/outputs/apk/debug/app-debug.apk` for `arm64-v8a`.

1. Enable Developer options and USB debugging on the Android phone. Connect it with a USB data cable, unlock it and accept the debugging authorization prompt.
2. Run `adb devices -l` and check that the phone shows up as `device`. If multiple devices are connected, use `adb -s SERIAL` in place of `adb`.
3. Install and launch HAD. The application opens in its idle state. Expand **Hardware capabilities** for the values reported by Android.

```powershell
adb shell getprop ro.product.model
adb shell getprop ro.build.version.sdk
adb shell getprop ro.product.cpu.abilist
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n io.github.engineer1080.had/had.android.MainActivity
adb logcat -d -s HAD:I
```

The optional commands `adb shell service list` and `adb shell dumpsys vibrator_manager` can expose vibrator service data on firmware that supports the dump. Some builds use `adb shell dumpsys vibrator` instead. The in-app capability readout is the reference for the features available to HAD. See the [official ADB guide](https://developer.android.com/tools/adb).

## Android features

- **Generator.** Choose amplitude and, on supported hardware, a carrier frequency. Play a short tone, a seven-step frequency sweep or an ascending and descending melody.
- **Audio conversion.** Analyze the first six seconds of a PCM WAV or MP3. Choose a mapping and play a motor preview. Text to speech uses the installed Android synthesis engine to render a temporary WAV in the app cache. The signal monitor displays the source's peak-per-band spectrum on a logarithmic frequency axis.
- **Calibration.** With recording permission, use the built-in mic to compare a quiet baseline with a burst at each frequency. The app shows tone level above baseline, broadband level in dBFS and clipping. A strong unclipped result can guide resonance adaptation for this app session.
- **Live audio.** Capture eligible app audio in a short session that Android authorizes. HAD outputs the latest analyzed chunk between mandatory cooling pauses. Source sound follows its original route.
- **Stop.** The bottom bar cancels analysis and motor output. Leaving the app stops local previews. A live capture session can also be stopped from its foreground service notification or through Android's projection controls.

### Output by device capability

| Android capability | HAD output |
| --- | --- |
| API 36+ with frequency profile and usable envelope limits | `WaveformEnvelopeBuilder` commands one carrier and a normalized amplitude at a time. |
| API 26+ with amplitude control and no usable frequency envelope | `VibrationEffect.createWaveform` drives amplitude at the device-selected carrier. Melodies become rhythms. |
| API 36+ with envelopes and no usable frequency or amplitude waveform | `BasicEnvelopeBuilder` controls intensity with fixed sharpness. |
| Vibrator with neither amplitude nor envelope controls | One explicitly selected 18 ms pulse at Android's default strength. |
| No vibrator | File analysis and the spectrum are available. |

On Android 12 and later, HAD uses `VibratorManager` to enumerate actuators and targets the first available vibrator ID. It uses `Vibrator` directly on older systems. Hardware diagnostics include Android's reported frequency and resonance data, amplitude and pattern support, the frequency-to-acceleration map in g, and minimum and maximum envelope control-point durations and limits. The scheduled preview step is a software choice. The acceleration map describes actuator capability, and the calibration panel shows relative microphone readings. The latter can include chassis vibration, surface coupling, ambient noise or microphone processing. It provides neither calibrated sound pressure nor a direct measurement of motor resonance. [Android haptics APIs](https://developer.android.com/develop/ui/views/haptics/haptics-apis) · [PWLE implementation](https://source.android.com/docs/core/interaction/haptics/haptics-pwle)

## Architecture

| Layer | Responsibility |
| --- | --- |
| [Signal engine](engine/) | Platform-independent Kotlin/JVM module. Bounded mono PCM resampling, RMS and spectral analysis, LPC formant extraction and conversion to a timeline of frequency, level and duration. |
| [Android app](app/) | Kotlin and Jetpack Compose, Android TTS, MediaExtractor and MediaCodec, AudioRecord, MediaProjection, and a vibrator backend with cancellation and duty limits. |
| [Linux driver](linux/) | Selectable PipeWire output, bounded PCM monitor capture, and evdev rumble or periodic force feedback. |
| [Original macOS implementation](docs/NO-SPEAKER.md) | The Swift command-line project and shell build scripts from NO SPEAKER. Build on a compatible Mac with `./build.sh`. |

A single-carrier timeline lets the engine target narrow-band actuators that expose only one instantaneous frequency. New backends can translate the PCM/cue contract to their device APIs. The original Mac program continues to use its own synthesis pipeline. See the [upstream code analysis and experiment notes](docs/technical-notes.md).

## Drive limits

Previews start at 8% normalized amplitude with a 20% ceiling. A burst lasts at most 440 ms and is followed by at least 350 ms of cooldown. HAD budgets at most 4.4 seconds of commanded motor time in a rolling 30-second window within the running app process. The session stops after 14 seconds at most. Android 10 and later also report system thermal status. HAD halts at moderate throttling or above. These settings are conservative software limits. Motor temperature and manufacturer endurance limits are unknown. Physical load testing requires explicit approval.

## Capture and virtual output

The live experiment uses Android 10+ `AudioPlaybackCapture`, `AudioRecord` and an explicitly authorized `MediaProjection` in a foreground service. The source must allow capture, run in the same user profile and use media, game or unknown audio usage. Spotify, YouTube, games and speech vary by app, content and policy. Protected or ineligible playback can produce silence. System alerts, call audio and other excluded stream types remain outside the experiment. Source playback and volume follow Android's existing routing. [Android capture documentation](https://developer.android.com/media/platform/av-capture)

Linux uses a selectable PipeWire sink that feeds the shared signal engine. On Android, audio policy and the Audio HAL govern system output ports, and a stock Android app has no public API to publish an arbitrary global output port. A separate OEM/AOSP integration could provide a PCM sink. Future desktop integrations could use a macOS Core Audio Audio Server plug-in and a Windows SysVAD-style endpoint. [Android audio policy](https://source.android.com/docs/core/audio/implement-policy) · [Apple Core Audio](https://developer.apple.com/documentation/coreaudio/creating-an-audio-server-driver-plug-in) · [Windows SysVAD](https://learn.microsoft.com/en-us/samples/microsoft/windows-driver-samples/sysvad-virtual-audio-device-driver-sample/)

## Credits and license

HAD is forked from [NO SPEAKER](https://github.com/os6/nospeaker) by Cody Collier ([a90.com](https://a90.com)). The original project is under the [MIT License](LICENSE), copyright © 2026 Cody Collier. This repository retains the upstream history and license notice. The debug APK includes a copy of that notice.

See the [changelog](CHANGELOG.md) for version history.
