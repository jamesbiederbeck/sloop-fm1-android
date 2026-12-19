/* SPDX-License-Identifier: GPL-3.0-only */
/* SLOOP's firmware, compiled natively (sloop_core.c). One thread calls all of these. */
#pragma once
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
#define SLOOP_RATE 44100
#define SLOOP_W 240
#define SLOOP_H 240
enum { SLOOP_NBTN = 14, SLOOP_NENC = 7, SLOOP_NKEY = 27 };
/* buttons, by label (panel.c B_*): */
enum { SB_FX, SB_SEL, SB_ENV, SB_LFO, SB_EDIT, SB_GLO, SB_HOME, SB_SAVE, SB_ARP, SB_SEQ, SB_PLAY, SB_REC, SB_OCTDN, SB_OCTUP };
/* knobs, by role (panel.c EN_*): */
enum { SE_SELECT, SE_ALGO, SE_PRESET, SE_K1, SE_K2, SE_K3, SE_K4 };

int sloop_init(const char *flash_path);      /* 0: the flash file is open (else the projects stay in RAM) */
void sloop_render(float *out, uint32_t frames); /* stereo, interleaved, 44.1 kHz; runs the UI between blocks */
void sloop_button(uint32_t label, int down);
void sloop_key(uint32_t key, int down);        /* 0 = F3 .. 26 = G5 */
void sloop_knob(uint32_t role, int32_t detents); /* + = clockwise */
void sloop_master(uint32_t level);             /* 0..1023 */
/* the web editor's protocol (editor.c), in memory: frames in; replies and pushes out as whole F0..F7 frames */
int sloop_sysex_in(const uint8_t *frame, uint32_t n);   /* 0 taken, 1 busy (retry next block), 2 bad */
uint32_t sloop_sysex_out(uint8_t *out, uint32_t max);   /* bytes written (whole frames), 0 = none */
void sloop_midi(const uint8_t *bytes, uint32_t n);
uint32_t sloop_screen(uint16_t *rgb565);       /* copies the screen (native byte order); returns its revision */
/* the light of each key id (0..13 matrix buttons, 14..40 keys): 0 off, 1 backlight, 2 glow, 3 lit */
void sloop_leds(uint8_t *out41);
uint32_t sloop_button_id(uint32_t label);      /* the matrix id of a label (for sloop_leds) */
int sloop_preset_put(int slot, uint32_t engine, const char *name, const int16_t *p, uint32_t np,
                     const uint8_t *notes, const uint8_t *flags); /* user preset: slot or first free; -1 full, -2 bad, -3 flash */
void sloop_flush(void);                        /* the working project and settings to the flash file now */
void sloop_shutdown(void);
uint32_t sloop_ms(void);
uint32_t sloop_ui_passes(void);              /* UI passes so far (the firmware reads the panel once a pass) */
#ifdef __cplusplus
}
#endif
