# Technical notes

## NO SPEAKER source review

Baseline: [upstream commit 390da3e](https://github.com/os6/nospeaker/tree/390da3e7cc395727fb02870267dc661ba08bd0f3). The original application lives in [nospeaker.swift](../nospeaker.swift). The original [build script](../build.sh) produces signed Apple Silicon and Intel binaries. The separate [launcher](../play.sh) downloads upstream's macOS release.

| Swift section | Original behavior | Android treatment |
| --- | --- | --- |
| Run state, clock and app entry | Uses a Mach monotonic clock with short spin waits, POSIX signals, flags and TTY checks. | Coroutines schedule finite batches against Android's monotonic clock. The activity and service tie output to their lifecycle. |
| Haptic motor and touch | Loads private MultitouchSupport symbols through `dlopen`, matches trackpads by ID, and opens an actuator. The actuation dictionary mixes sine tones in kHz with normalized strengths. Touch callbacks map finger position to pitch, pressure cues and vibrato. | Public Android vibrator services expose bounded ramps or an amplitude waveform. The Android generator uses explicit controls. |
| Speakers and synthesis | Reads default-device mute/volume through CoreAudio. Runs `/usr/bin/say` to render 16 kHz float WAV and reads it through AVFoundation. | Android TTS and file decoders feed PCM directly into HAD. Local previews never initiate an audio output stream. |
| Speech analysis | Uses 25 ms windows with 10 ms hops, RMS, zero crossings, and normalized autocorrelation to estimate pitch and voicing. Pre-emphasis and a Hamming window feed regularized order-18 Levinson–Durbin LPC. Polynomial roots give formant frequencies, filtered by bandwidth and tracked across frames. The frame levels are normalized and compressed, and formants and pitch are median-smoothed. | HAD adapts LPC, pre-emphasis and windowing, finds response peaks on a frequency grid and maps the strongest tracked formant to one carrier. An FFT path supplies a second spectral representation and a display. |
| Sweep, talk, music and touch scenes | Sweeps exponentially from about 100 Hz to 4 kHz, retriggers F1 and F2 together at the detected pitch period for voiced speech, and substitutes randomized high tones for fricatives. Melody uses musical intervals, glides and vibrato. The groove layers drums and bass with speech ducking. | HAD maps to the actual motor band and schedules one carrier per frame. It reuses sweep spacing, musical intervals, amplitude shaping and resonance-based mapping. Audio-rate retriggering and simultaneous tone mixing require hardware capabilities outside this backend. |
| Shared state, terminal and show | An ANSI cell buffer renders the 80×24 demo. An input worker handles scene skips, text entry and trackpad interaction. The show uses synchronized snapshots to render captions, meters and state; the CLI also exposes a sweep and speech directly. | Compose exposes independent functions and uses the analyzed input spectrum for its monitor. |

The Mac frequency range and original listening observations remain upstream results. The Android motor's achievable acoustic bandwidth depends on its resonances and enclosure. When an envelope control point takes 20 ms, frequency and amplitude updates can occur at up to 50 points per second between pauses. A carrier can oscillate faster, but fine glottal timing and multiple simultaneous formants remain out of reach for this command model.

## Android interface decisions

- **Vibrator and VibratorManager** expose per-device capabilities and playback. The API 36 builders require the motor's envelope support and reported size/duration limits. HAD uses an explicit zero-amplitude endpoint for each envelope and constrains carrier frequency to the reported band. [Vibrator API](https://developer.android.com/reference/android/os/Vibrator) · [Envelope limits](https://developer.android.com/reference/android/os/vibrator/VibratorEnvelopeEffectInfo)
- **VibratorFrequencyProfile** reports actuator acceleration against frequency. HAD uses nearby high-response frequencies as candidates for improving drive efficiency. Valid microphone measurements can bias the chosen center. [Frequency profile](https://developer.android.com/reference/android/os/vibrator/VibratorFrequencyProfile)
- **HapticGenerator** derives haptic channels from an audio session if the device supports audio-coupled playback. The diagnostic probes availability. The synthesis and file paths use direct vibrator output to keep speaker routing out of their audio pipeline. [HapticGenerator](https://developer.android.com/reference/android/media/audiofx/HapticGenerator)
- **Vibrator HAL** exposes vendor hardware acceleration data and PWLE composition to the Android framework. HAD goes through the framework so vendor limits and Android policy govern playback. [Android 16 AIDL IVibrator](https://android.googlesource.com/platform/hardware/interfaces/+/refs/heads/android16-release/vibrator/aidl/android/hardware/vibrator/IVibrator.aidl)
- **OnePlus** documents O-HAPTICS preferences and 4D vibration as system features. The official specifications and manual reviewed for this prototype supplied no developer interface for arbitrary carrier control or a phone-specific acoustic profile. [OxygenOS manual](https://service.oneplus.com/content/dam/support/user-manuals/common/OxygenOS_14.0_User_Manual.pdf#page=82) · [OnePlus 12 specifications](https://www.oneplus.com/uk/12/specs)

## Mapping experiments

All modes estimate signal level from windowed source energy, gate weak noise and use a soft amplitude curve to preserve quiet transients. The software applies a 32 ms analysis window; the actuator backend selects the frame hop. The FFT uses a Hann window and interpolates its strongest bin. These are exploratory psychoacoustic choices, and the shaping and resonance adaptation are bounded by the same output cap.

| Mapping | Expected effect | Main limitation |
| --- | --- | --- |
| Amplitude only | Preserves rhythm and gross envelope on a fixed carrier. | Erases pitch and formant information. |
| FFT frequency compression | Log-compresses the dominant input frequency into the supported actuator band. | Drops other simultaneous components and compresses intervals. |
| FFT frequency shift | Shifts one dominant component relative to a 650 Hz source center. | Saturates at the band edges for many inputs. |
| LPC formants | Searches the LPC response for a vocal-tract resonance and favors continuity across frames. | One rendered resonance loses many vowel and consonant cues. |

The JVM test suite covers FFT peak accuracy, LPC response on seeded synthetic audio, pitch mapping, bounded timing and output, cancellation, and duty limits. In one Windows/JDK 17 run, `benchmarkMappingOnIdenticalSyntheticInput` processed the same three-second synthetic signal into a simulated 115–230 Hz band at 24 ms per frame. The four input fundamentals were 220, 500, 1050 and 2300 Hz.

| Mapping | Commanded frequency at each input segment | Median DSP time for 3 s of input |
| --- | --- | --- |
| Amplitude only | 165, 165, 165, 165 Hz | 6.71 ms |
| FFT frequency compression | 135, 157, 180, 208 Hz | 6.61 ms |
| FFT frequency shift | 115, 115, 230, 230 Hz | 6.63 ms |
| LPC formants | 154, 157, 204, 208 Hz | 8.67 ms |

These are simulated commands and desktop CPU timings. A capture chunk spans up to ten control points. AudioRecord buffering, chunk accumulation, Android scheduling, mechanical onset and cooldown all affect end-to-end latency.

### Device validation

The OnePlus 12 was absent from the ADB device list for this build. Acoustic calibration, actual motor output, file and TTS playback on Android, and cross-app capture are implemented and await on-device validation. Loudness, sound quality and speech intelligibility are unmeasured.

After approval for physical tests, start with single short tones at the default amplitude. Log the firmware version, OS profile, microphone placement and phone support. Repeat acoustic readings on the same fixture and with an external microphone isolated from that fixture. Compare each mapping at fixed amplitude with the same phrases and melodies, randomize their order, and record word identification and pitch recognition. Measure sound pressure with a calibrated mic and onset lag with a synchronized independent recording. Check for harmonics, clipping, room noise, chassis coupling, automatic gain control and the motor's effect on the microphone itself. Keep Android's reported acceleration separate from those measurements. The app stores the measurement series only in memory and shows a candidate only if its tone exceeds the quiet baseline by at least 6 dB without clipping.
