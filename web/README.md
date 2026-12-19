# SLOOP on the web

`index.html` is the panel (screen, buttons, knobs, keys); `worklet.js` runs the firmware core (`sloop.wasm`, built
by `build.sh` from `../app/src/main/cpp/port/sloop_core.c`) in an AudioWorklet. Serve this directory over
https or `localhost` (AudioWorklet needs a secure context): `make web-serve`.

**Editor.** `editor.html` is SLOOP's own web editor (github.com/isod89/sloop-fm1, GPL-3.0-only), vendored with one
patch (`vendor/sync-editor.py`, re-run it on an updated checkout): a *transport* menu. The editor talks to the
FM-1 through a WebMIDI-like `access` object, so it has two:

- **Built-in SLOOP**: when embedded in `index.html` (the Editor button) it gets `window.parent.sloopMidi`, whose
  output posts SysEx to the worklet; the firmware's own `editor.c` answers (`sloop_sysex_in` / `sloop_sysex_out`).
- **USB device (FM-1)**: unchanged `navigator.requestMIDIAccess({sysex: true})`, for a real FM-1. Opened on its own
  (not embedded) the editor offers only this one.

Fonts: `fukiai.ttf` (see `FUKIAI-LICENSE.txt`).
