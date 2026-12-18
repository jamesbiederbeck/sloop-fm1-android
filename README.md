# FM1 Emulator for Android (SLOOP on your phone)

A native Android port of [fm1-emu](https://github.com/joakimeriksson/fm1-emu), Joakim Eriksson's
emulator of the M-VAVE FM-1, with [SLOOP 2.8.5](https://github.com/isod89/sloop-fm1) bundled. The
FM-1's two pi32v2 cores, its screen, keys, knobs, flash and audio are emulated, and hot code is
compiled to ARM64 at run time, so the firmware runs unchanged: the same `.fwsc` package you would
install on a real FM-1. Any other FM-1 firmware package opens too.

## How it is built

| Layer | What | Where |
| --- | --- | --- |
| Emulator | fm1-emu's `fm1-isa`, `fm1-core` (CPU, AArch64 / x86-64 JITs), `fm1-soc` (chip and board), vendored unchanged | `third_party/fm1-emu` |
| Engine | the machine on its own thread; AAudio's blocking write paces it to the device clock (the wall clock until the firmware's DMA starts); input over a channel; flash saved per firmware | `native/src/engine.rs` |
| Audio | AAudio, shared low-latency stream at 44.1 kHz (linear resampling if a device refuses that rate); reopens on a device change | `native/src/aaudio.rs` |
| Panel | upstream's panel drawing and hit-testing (the same code as its desktop window and web page), driven by multi-touch | `native/src/ui.rs` |
| JNI | `dev.fm1port.Native` | `native/src/jni_api.rs` |
| App | one Activity, a View that blits the panel at vsync, USB MIDI in, a small menu | `app/src/main/java/dev/fm1port` |

No Android Jetpack libraries: the app uses only the platform SDK and the Kotlin standard library.
The Rust side has one dependency beyond fm1-emu, the `jni` crate.

### Why emulate rather than recompile SLOOP

SLOOP is C on a hardware layer for the FM-1's JieLi chip. Recompiling it for Android would mean
writing an Android version of that layer: screen, key matrix, encoders, flash, the second core,
USB and the audio DMA. SLOOP's own browser preview (`firmware/host/preview.c`) shows how far that
goes cleanly: only the DSP and the sequencer. That route would also be SLOOP-only, would need
redoing for each SLOOP release, and would make the whole app GPL. The emulator runs SLOOP's release
packages, and every other FM-1 firmware, as they are. It follows upstream when you re-vendor it
(`scripts/update-fm1-emu.sh`) and stays MIT. It costs CPU: upstream reports real time at 240 MHz on
a Tensor G2 (Pixel 7) with its JIT.

## Build

You need Android Studio (or the command-line SDK) with **NDK 27.2.12479018**, **Rust** with
the Android targets, and JDK 17 or later:

```sh
rustup target add aarch64-linux-android x86_64-linux-android
./gradlew assembleDebug            # app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleDebug -PfmAbis=arm64-v8a   # phones only, faster
```

Gradle runs `cargo build --release --target …` for each ABI with the NDK's clang as the linker
(`app/build.gradle.kts`). If Gradle can't find cargo, pass `-PcargoBin=/path/to/cargo`.
`arm64-v8a` is for phones; `x86_64` is for Android Studio's emulator, where the x86-64 JIT runs.

Host tests (no Android needed): `cd native && cargo test --release`. `tests/sloop.rs` boots the
bundled SLOOP package, checks that it draws its screen, plays a note from a key and saves its flash.

## Using it

- **Keys and buttons:** tap. Lower on a key is harder (velocity). Slide across keys for a glissando,
  and up or down on a held key for aftertouch. Several fingers work.
- **Knobs (SELECT, PRESETS, ALGORITHM, K1–K4):** drag up or right to turn clockwise.
- **MASTER:** drag up or down.
- **MIDI:** a USB MIDI keyboard or controller plays into the FM-1's MIDI IN jack, as on the hardware.
  SLOOP reads notes, CCs and clock there.
- **Menu (⋮, top right):** open another `.fwsc`, go back to the bundled SLOOP, pick a panel theme,
  set the audio buffer (10–80 ms), show a status line (speed versus real time, underruns), list
  MIDI devices, or erase a firmware's saved flash.

Each firmware package keeps its own flash, which holds its projects, presets and settings. The flash
is saved in app storage, keyed by the package's SHA-256, whenever the firmware writes it and when
the app goes to the background. The save file is upstream's record format (a 4-byte little-endian
offset and a 4 KiB sector per record).

## Not done yet

- The SMK-37 board: its packages boot, but the app draws only the FM-1's panel.
- USB device mode (the FM-1 as a USB MIDI device or audio interface to a computer) and MIDI out.
- Exporting or importing save files and DX7 `.syx` banks.
- Audio keeps playing only while the app is in front (no background service).

## Licences

- This app's own code (`native/`, `app/`, scripts): MIT, `LICENSE`.
- fm1-emu (vendored): MIT, `third_party/fm1-emu/LICENSE`.
- The bundled SLOOP 2.8.5 package, `app/src/main/assets/firmware/sloop-2.8.5.fwsc` (SHA-256
  `b0446effb840740a3aa5c386ce004e79334e4f833d48d82a9eb5edbfde92ae67`, from the repository's
  `docs/firmware/` at tag v2.8.5): GPL-3.0-only, by isod89, based on Felucca by Leo Kuroshita /
  Hügelton Instruments. Its complete source is at https://github.com/isod89/sloop-fm1 (tag
  `v2.8.5`). The licence text and its licensing notes are beside it in the assets. The emulator
  runs the firmware as data, the way a real FM-1 does, so the app and the firmware are separate
  works shipped together. If you distribute the APK, give the same source offer for SLOOP.
- Not affiliated with M-VAVE.
