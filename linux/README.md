# HAD for Linux

HAD creates a selectable **Haptic-Audio-Driver** output in a user PipeWire session. The virtual sink is named `had_output`. HAD reads that sink's monitor, converts stereo PCM to actuator commands with the shared signal engine, and sends short effects to an explicitly selected Linux evdev device. The sink has no physical speaker attached. Applications have to be routed to it through the desktop audio settings or another PipeWire routing tool.

## Requirements

- Linux on x86-64 or ARM64, with a running PipeWire session, WirePlumber and the `pipewire-pulse` compatibility server.
- JRE 17 or newer, `pactl` from the PulseAudio client tools and `pw-cat` with `--raw` support. Use `pactl info` and `pw-cat --help` to check availability.
- For motor playback, read and write access to one compatible evdev device. Use the normal desktop-session access rules for the specific device. Run HAD as your desktop user. The read-only device probe and the dry run work independently of write access.

## Run

Unpack the Linux archive for your architecture and enter the extracted `had-linux-0.1.2` directory. First run the sink with motor output disabled.

```sh
bin/had-linux --dry-run
```

Select **Haptic-Audio-Driver** as the output in the desktop audio settings, then play audio. The terminal prints the monitor's RMS level about once per second. It should rise above zero when the selected app sends audio to that output. Ctrl+C removes the sink and stops monitor capture. On abrupt termination such as `SIGKILL`, inspect `pactl list short modules` for the `module-null-sink` entry with `sink_name=had_output` and remove that entry using `pactl unload-module MODULE_ID`. When the sink is removed, the desktop may move playing application streams to its normal fallback output.

For motor output, first list evdev device capabilities. This command queries kernel metadata without uploading an effect.

```sh
bin/had-linux --list-devices
```

After approval for physical testing, choose the path of a known compatible small actuator, preferably a stable path under `/dev/input/by-id/`. The examples assume the shell variable `ACTUATOR` holds that path.

```sh
bin/had-linux --device "$ACTUATOR"
bin/had-linux --device "$ACTUATOR" --sine-band 110:200
```

The default mode uses `FF_RUMBLE` and follows audio intensity. The optional sine mode requires both `FF_PERIODIC` and `FF_SINE`. Supply a frequency range supported by your specific device. The range in the example is illustrative. The prototype allows 50–250 Hz and quantizes requests to integer milliseconds per period. Some force-feedback drivers emulate these requests. A capability bit is not proof of accurate or audible output. Ordinary trackpads whose drivers expose only click haptics need a separate backend. [Linux force-feedback API](https://docs.kernel.org/input/ff.html)

Playback starts at 8% normalized gain. Use `--gain` to adjust it within 0.001–0.20. HAD requests at most 96 ms per effect and waits at least 350 ms before the next request. The motor session ends within 14 seconds of its first request, and the engine also applies its rolling drive budget. Saturation, acoustic output and thermal behavior depend on the hardware. This experimental backend does not read motor temperature. The effects are deliberately intermittent.

## Build from source

Install JDK 17, a C compiler and Linux userspace/kernel API headers. The Android SDK is unnecessary for these tasks.

```sh
sh ./gradlew :engine:test :linux:test :linux:installDist :linux:distTar
```

The launcher is in `linux/build/install/had-linux/bin/had-linux` and the archive is in `linux/build/distributions/had-linux-0.1.2.tar.gz`. By default Gradle uses `cc` to compile the evdev helper. `CC` can select another native compiler. To package a Linux helper cross-compiled for the target architecture, use `-PhadEvdevBinary=/absolute/path/to/had-evdev`.

The JVM test suite covers PCM decoding, actuator mode selection, period quantization, burst limits, and the PipeWire module command lifecycle with simulated command responses. The x86-64 and ARM64 helpers are cross-compiled on Windows. The desktop routing, live PipeWire capture and acoustic playback await validation on Linux.

## Interfaces

`pactl` manages a PipeWire Pulse null sink. `pw-cat` captures the selected sink's monitor at 48 kHz. Its stream properties bind it to that target and disable fallback, reconnection and stream moves through WirePlumber policy. The JVM process downmixes and analyzes PCM in bounded chunks. A small C helper validates evdev capabilities, uploads one bounded effect at a time, and removes its effect when the session closes.

- [PipeWire null sink](https://docs.pipewire.org/page_pulse_module_null_sink.html)
- [PipeWire recording tool](https://docs.pipewire.org/page_man_pw-cat_1.html)
- [WirePlumber linking policy](https://pipewire.pages.freedesktop.org/wireplumber/policies/linking.html)
