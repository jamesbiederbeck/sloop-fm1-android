# SLOOP FM-1, native for Android

SLOOP 2.8.5 (isod89's firmware for the M-VAVE FM-1, based on Felucca by Leo Kuroshita / Hügelton Instruments)
compiled to run on an Android phone or tablet as ordinary native code, behind a drawn FM-1 panel.
Nothing is emulated: there is no CPU, no chip and no firmware image. The synth engines, the sequencer,
the arranger, the effects and the 240 x 240 screens are SLOOP's own C sources, built by the NDK into
`libsloop.so`, and the phone plays what they render.

The `main` branch of this repository keeps the earlier emulator port (fm1-emu, which runs the real
firmware image on an emulated RP2040); this branch replaces it.

## How it fits together

```
app/src/main/cpp/
  sloop/            SLOOP's sources, unchanged (firmware/src, firmware/hal) at upstream commit bac9c05
    gen/            the tables, fonts, icons and drum kits that SLOOP's tools/gen_*.py generate
  port/sloop_core.c the port: includes the firmware's .c files into one unit (as the firmware itself
                    does) with the FM-1's hardware layer replaced:
                      screen     -> a 240x240 RGB565 framebuffer
                      keys, buttons, knobs, MASTER -> the same input words the firmware's scanner fills
                      LEDs       -> an array the panel reads
                      SPI flash  -> a 1 MiB file (filesDir/sloop-flash.bin), same layout, so projects,
                                    presets and settings save exactly as on the device
                      core 1     -> run inline (the FM-1 splits voices across its two cores)
                      the main loop -> one UI pass every 15 ms of rendered audio, between audio blocks
  port/sloop_android.c  AAudio output (44.1 kHz, resampled if the device insists on another rate),
                    an event queue from the touch thread, and the JNI for dev.sloopnative.Native
app/src/main/java/dev/sloopnative/
  PanelView.kt      the FM-1 panel on a Canvas: screen, 8 knobs, 12 buttons + OCT-/OCT+, 27 keys, LEDs
  MainActivity.kt   lifecycle, menu (audio buffer, status line, MIDI devices, backup/restore, erase, about)
  MidiInput.kt      USB MIDI keyboards and controllers into SLOOP's MIDI input
host/smoke.c        a host test of the native core (boots, plays a key, runs the sequencer, saves, reloads)
```

All firmware code runs on one thread, the audio thread, as it does on the FM-1 between its interrupt and
its main loop, so none of SLOOP's code needed locking. Touches are queued and applied between audio
blocks; a release is held back until the UI pass after the press has seen it, so quick taps register.

## Build

Requirements: Android SDK with platform 35, the NDK (25.2 or later), CMake 3.22 from the SDK manager
(Gradle offers to install it), JDK 17+.

```
make            # debug APK, arm64 only, NDK 25.2.9519653
make run        # build, install and launch on the adb device
make test       # the host test of the native core with your cc (no Android needed)
```

Or `./gradlew assembleDebug` (both arm64-v8a and x86_64; `-PfmAbis=arm64-v8a -PndkVer=...` to change).

On this machine's x86-64 host, the core renders at about 600x real time with keys held, so a phone has a
very large margin; the emulator port ran at about half real time on the same phone.

## Playing it

- Tap keys and buttons. Hold a button and play keys or turn knobs, as on the FM-1 (SLOOP's layers).
- Slide across keys for a glissando.
- Drag a knob up or to the right to turn it clockwise, down or left for counter-clockwise.
- Drag MASTER for the volume.
- The three dots at the top right open the menu.

## What is and isn't there

- Samples: SLOOP's bundled sample set is what its generator makes without the optional CC0 downloads
  (tools/fetch_cc0.py upstream), the same as a build of the firmware from a fresh clone.
- USB MIDI out, the FM-1's USB audio and firmware update mode are not part of this port.
- Projects saved here use the FM-1's flash layout but are kept inside the app (Back up / Restore in the
  menu copy the whole 1 MiB file).

## Licence

GPL-3.0-only (LICENSE), as SLOOP is. SLOOP's own licensing notes are in app/src/main/cpp/sloop
(LICENSING.md, LICENSES/: its FM operator code derives from MSFA, Apache-2.0). Not affiliated with
M-VAVE; FM-1 is M-VAVE's product name.

Upstream: https://github.com/isod89/sloop-fm1 (commit bac9c05, v2.8.5).
