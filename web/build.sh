#!/bin/sh
# Build web/sloop.wasm: the same firmware core as the Android app, freestanding wasm32 (clang + rust-lld, no emscripten).
set -e
cd "$(dirname "$0")"
C=../app/src/main/cpp
O=${TMPDIR:-/tmp}/sloop-wasm.$$
mkdir -p $O
LLD=${WASM_LD:-$(ls ~/.rustup/toolchains/*/lib/rustlib/*/bin/rust-lld | head -1)}
clang --target=wasm32 -O2 -ffreestanding -fno-builtin -nostdlib -DSLOOP_WASM -w -fno-strict-aliasing -fwrapv \
  -I$C/sloop/gen -I$C/sloop/firmware/src -I$C/port -c $C/port/sloop_core.c -o $O/core.o 2>$O/cc.log || { cat $O/cc.log; exit 1; }
clang --target=wasm32 -O2 -ffreestanding -fno-builtin -nostdlib -c libc_wasm.c -o $O/libc.o
EXP=""
for f in init render button key knob master midi screen leds button_id flush shutdown ms ui_passes flash_ptr flash_writes \
         web_audio web_screen web_leds web_midi web_preset web_preset_put web_sysex sysex_in sysex_out; do EXP="$EXP --export=sloop_$f"; done
$LLD -flavor wasm --no-entry $EXP -z stack-size=262144 --initial-memory=8388608 -o sloop.wasm $O/core.o $O/libc.o
rm -rf $O
ls -l sloop.wasm
