/* SPDX-License-Identifier: GPL-3.0-only */
/* SLOOP on Android (and any POSIX host), natively: the firmware's own sources (synth engines, voices, FX,
 * sequencer, arranger, every screen and the panel logic, projects and presets) compiled for the phone's CPU,
 * one compilation unit as the firmware is (sloop/firmware/src/felucca.c), with the FM-1's hardware layer
 * replaced by this file:
 *   LCD        a 240x240 RGB565 framebuffer (sloop_screen)
 *   keys       sloop_key / sloop_button set the debounced matrix state the UI reads (fm1_in)
 *   knobs      sloop_knob adds detents (fm1_enc_take)
 *   MASTER     sloop_master (the ADC's reading)
 *   flash      a 1 MiB image in RAM, written through to a file (the same layout as the FM-1's NOR)
 *   audio      sloop_render pulls stereo blocks from mix_block (the firmware's audio interrupt)
 *   core 1     inline (the render's split runs on this thread)
 *   MIDI IN    sloop_midi feeds the firmware's TRS MIDI parser
 * Everything runs on one thread (sloop_port.c's machine thread): audio blocks, then a UI pass every ~15 ms,
 * as the FM-1's audio interrupt and main loop take turns. Nothing of the firmware changes. */
#include <stdint.h>
#ifdef SLOOP_WASM                                     /* freestanding: the flash image is kept by the page (web/) */
typedef long ssize_t;
#else
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <fcntl.h>
#include <unistd.h>
#include <time.h>
#endif
#include "sloop_core.h"

#define __attribute__(x)
#define memset felucca_memset
#define memcpy felucca_memcpy
#define memcmp felucca_memcmp
#include "felucca_tables.h"
#include "libc.c"
#undef memset
#undef memcpy
#undef memcmp

/* ---------------------------------------------------------------- input (hal/fm1_input.h) --- */
static struct { volatile uint32_t notes, buttons; } fm1_in;
static volatile uint32_t fm1_remote_btn;
static void fm1_irq_off(void) {}
static void fm1_irq_on(void) {}
static uint32_t irq_save(void) { return 0; }
static void irq_restore(uint32_t f) { (void)f; }

#include "core.h"
#include "cpu1.h"
/* core 1: inline. cpu1_run hands a job, cpu1_wait runs it (the render's split, fx.c, runs whole on this thread) */
static struct { cpu1_job_t fn; uint32_t arg; int pending; } c1;
static int cpu1_run(cpu1_job_t fn, uint32_t arg) { c1.fn = fn, c1.arg = arg, c1.pending = 1; return 1; }
static int cpu1_wait(void) { if (c1.pending) { c1.pending = 0; c1.fn(c1.arg); } return 0; }
static int cpu1_on(void) { return 1; }
static uint32_t cpu1_ticks(void) { return 0; }

/* the flash, read in place (the FM-1's XIP window): the SAMPLE engine's user slots, presets, the FM6 bank */
#define FLASH_SIZE 0x100000u
static uint8_t flash_img[FLASH_SIZE];
static const uint8_t *port_xip(uint32_t off) { return off < FLASH_SIZE ? flash_img + off : flash_img; }
#include "../hal/fm1_xip.h"
#define fm1_xip_ptr(off) port_xip(off)
#include "engines.c"
#include "drums.c"
#include "params.c"
#include "voice.c"
#include "slicer.c"
#include "fx.c"
static void fm1_delay_ms(uint32_t ms) { (void)ms; }
#include "usb.c"                                      /* (its state only: nothing on this side calls the USB device) */
#include "midi_uart.c"                                /* the TRS MIDI parser (um_byte): MIDI IN from the phone's USB / BLE MIDI */
#define FELUCCA_ARRANGER 1
#include "arranger.c"
#include "seq.c"

/* ---------------------------------------------------------------- LCD --- */
static uint16_t screen[240 * 240];                   /* as the panel takes it: RGB565, high byte first */
static uint32_t screen_rev;
static void lcd_sync(void) {}
static void lcd_blit(uint32_t x, uint32_t y, uint32_t w, uint32_t h, const uint16_t *p)
{
    uint32_t i, j;
    if (x >= 240u || y >= 240u) return;
    if (x + w > 240u) w = 240u - x;
    if (y + h > 240u) h = 240u - y;
    for (j = 0; j < h; j++)
        for (i = 0; i < w; i++)
            screen[(y + j) * 240u + x + i] = p[j * w + i];
    screen_rev++;
}
#include "gfx.c"
static void lcd_fill(uint32_t x, uint32_t y, uint32_t w, uint32_t h, uint16_t c)
{
    uint32_t i, j;
    if (x >= 240u || y >= 240u) return;
    if (x + w > 240u) w = 240u - x;
    if (y + h > 240u) h = 240u - y;
    for (j = 0; j < h; j++)
        for (i = 0; i < w; i++)
            screen[(y + j) * 240u + x + i] = swap16(c);
    screen_rev++;
}

/* ---------------------------------------------------------------- panel I/O --- */
static int32_t encs[7];
static uint32_t fm1_ticks(void) { return fm1_ms * 1000u * 24u; }
#define FM1_TICKS_PER_US 24u
static int32_t fm1_enc_take(uint32_t e) { int32_t s = encs[e]; encs[e] = 0; return s; }
/* the LEDs, laid out as on the FM-1: 11 columns, each a byte of packed row bits (bit r = row r, rows 1..4), so
 * ui_input.c's led_pos[] ((col << 3) | row) fits its byte. (A column per key id, 41 of them, overflowed it: the keys
 * with an id of 32 or more lit the button of id - 32 instead of themselves.) sloop_leds unpacks them by id. */
#define FM1_NCOL 11u
static const int8_t FM1_KEYMAP[6][FM1_NCOL] = {      /* key id at (column, row), -1 = none: fm1_input.h */
    {-1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1},
    { 5, 11,  4, 10,  3,  9,  2,  8, -1, -1, -1},
    {34, 35, 36, 37, 38, 40, 39, 13,  7,  6, 12},
    {23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33},
    { 0,  1, 15, 14, 17, 16, 19, 18, 20, 21, 22},
    {-1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1},
};
static uint8_t fm1_led[FM1_NCOL], fm1_led_dim[FM1_NCOL], fm1_led_bg[FM1_NCOL];
static volatile uint16_t fm1_led_bg_ns;
static int led_slot(uint32_t id, uint32_t *col, uint32_t *row)     /* where the LED of a key id sits */
{
    uint32_t p, r;
    for (r = 1; r < 5u; r++)
        for (p = 0; p < FM1_NCOL; p++)
            if (FM1_KEYMAP[r][p] == (int8_t)id) { *col = p; *row = r; return 1; }
    return 0;
}
static void fm1_led_key(uint32_t id, int on)
{
    uint32_t c, r;
    if (!led_slot(id, &c, &r)) return;
    if (on) fm1_led[c] |= (uint8_t)(1u << r); else fm1_led[c] &= (uint8_t)~(1u << r);
}
static uint32_t edges_btn, notes_seen;
static uint32_t fm1_input_edges(int x) { uint32_t e = edges_btn; (void)x; edges_btn = 0; return e; }
static uint32_t fm1_input_note_edges(void) { uint32_t e = fm1_in.notes & ~notes_seen; notes_seen = fm1_in.notes; return e; }
static void fm1_wdt_feed(void) {}
static int32_t master_adc = 900;                      /* the MASTER pot (0..1023): ~3/4 up */
#define FM1_ADC_MASTER_ID 4
static int32_t fm1_adc_read(int c) { return c == FM1_ADC_MASTER_ID ? master_adc : -1; }
static struct { uint32_t magic, stage, page, home, ui_frames; } felucca_dbg;
#define FELUCCA_ICONS 1
#define SCOPE_N 512u
static int16_t scope_buf[SCOPE_N], scope_bufr[SCOPE_N];
static uint32_t scope_w;
#include "panel.c"
#include "ui.c"

/* ---------------------------------------------------------------- flash --- */
/* The FM-1's 1 MiB NOR as an image in RAM (erased: 0xFF), written through to a file. storage.c, upreset.c,
 * project.c, fm6_bank.c and the SAMPLE engine's user slots use it exactly as on the FM-1. */
static int flash_fd = -1;
static uint8_t flash_ok = 1;
#define FELUCCA_FLASH 1
#define FL_FAR(fn) fn
#define FL_JEDEC_OK(id) ((id) != 0u)
static uint32_t fl_jedec_ram(void) { return 0x856014u; }   /* (a P25Q80: what persist_boot asks before it trusts the flash) */
static void fl_plain_window_init(void) {}
static uint32_t flash_writes;
#define FL_DATA_LO 0x00097000u
#define FL_DATA_HI 0x000E0000u
#define FL_GLOB_LO 0x000FC000u
#define FL_GLOB_HI 0x000FF000u
#define FL_FM6_LO 0x000E5000u
#define FL_FM6_HI 0x000E7000u
#define FL_USR4_LO 0x000E7000u
#define FL_USR4_HI 0x000FB000u
#define FL_IN(off, n, lo, hi) ((uint32_t)(off) >= (lo) && (uint32_t)(off) <= (hi) && (uint32_t)(n) <= (hi) - (uint32_t)(off))
#define FL_STORE_OK(off, n) (FL_IN(off, n, FL_DATA_LO, FL_DATA_HI) || FL_IN(off, n, FL_GLOB_LO, FL_GLOB_HI) || \
                             FL_IN(off, n, FL_FM6_LO, FL_FM6_HI) || FL_IN(off, n, FL_USR4_LO, FL_USR4_HI))
static void flash_put(uint32_t off, uint32_t n)
{
    flash_writes++;
#ifndef SLOOP_WASM
    if (flash_fd >= 0 && pwrite(flash_fd, flash_img + off, n, (off_t)off) != (ssize_t)n)
        flash_ok = flash_ok;                       /* (kept in RAM: the next write tries again) */
#else
    (void)off; (void)n;
#endif
}
static int st_read(uint32_t off, void *dst, uint32_t n)
{
    if (off >= FLASH_SIZE || n > FLASH_SIZE - off) return -1;
    memcpy(dst, flash_img + off, n);
    return 0;
}
static int st_erase(uint32_t off)
{
    if (!FL_STORE_OK(off, 0x1000u) || (off & 0xFFFu)) return -8;
    memset(flash_img + off, 0xFF, 0x1000u);
    flash_put(off, 0x1000u);
    return 0;
}
static int st_prog(uint32_t off, const void *src, uint32_t n)
{
    const uint8_t *s = src;
    uint32_t i;
    if (!FL_STORE_OK(off, n)) return -8;
    for (i = 0; i < n; i++) flash_img[off + i] &= s[i];   /* NOR: programming only clears bits */
    flash_put(off, n);
    return 0;
}
#define ST_XIP_PTR(off) fm1_xip_ptr(off)
#include "storage.c"
#include "upreset.c"
#include "project.c"
#include "ui_song.c"
#include "ui_studio.c"
#include "icons.c"
#include "ui_draw.c"
#include "ui_vis.c"
#include "ui_layers.c"
#include "ui_menu.c"
#include "ui_input.c"
#include "splash.c"

/* ---------------------------------------------------------------- the editor's SysEx (editor.c) --- */
/* The firmware's web-editor protocol (web/EDITOR_PROTOCOL.md), carried in memory instead of over USB: the host
 * hands a frame in (sloop_sysex_in), the main loop (render_block) runs ed_service, and the replies and pushes
 * come out as whole F0..F7 frames (sloop_sysex_out). One frame in at a time, as the device's own buffer. */
/* the editor's sample uploads write the user sample slots (SMP_USER_OFF) straight into the flash image */
static int fl_smp_ok(uint32_t off, uint32_t n)
{
    uint32_t k;
    for (k = 0; k < SMP_USER_SLOTS; k++)
        if (off >= SMP_USER_OFF(k) && n <= SMP_USER_SIZE && off - SMP_USER_OFF(k) <= SMP_USER_SIZE - n) return 1;
    return 0;
}
static void fl_inval(uint32_t off, uint32_t len) { (void)off; (void)len; }
static int fl_erase4k_quiet(uint32_t off, uint32_t *took)
{
    *took = 0;
    if ((off & 0xFFFu) || !fl_smp_ok(off, 0x1000u)) return -8;
    memset(flash_img + off, 0xFF, 0x1000u);
    flash_put(off, 0x1000u);
    return 0;
}
static int fl_write(uint32_t off, const uint8_t *src, uint32_t n)
{
    uint32_t i;
    if (!fl_smp_ok(off, n)) return -8;
    for (i = 0; i < n; i++) flash_img[off + i] &= src[i];   /* NOR */
    flash_put(off, n);
    return 0;
}
static uint8_t sx_in[640];
static uint32_t sx_in_len;
static volatile uint8_t sx_in_ready;
static uint8_t sx_outq[4096];
static uint32_t sx_out_w, sx_out_r;                   /* byte counters (a frame is never split: whole or dropped) */
#define SXQ sizeof sx_outq / 2                       /* (ed_room: the push queue is less than half full) */
#define so_w sx_out_w
#define so_r sx_out_r
static uint32_t ota_now_ms(void) { return fm1_ms; }
static void ota_idle(void) {}
static int ota_frame_get(const uint8_t **p, uint32_t *n)
{
    if (!sx_in_ready) return 0;
    *p = sx_in; *n = sx_in_len;
    return 1;
}
static void ota_frame_done(void) { sx_in_ready = 0; }
static int ota_wire_send(const uint8_t *p, uint32_t n)   /* F0 .. F7 */
{
    uint32_t i;
    if (sizeof sx_outq - (sx_out_w - sx_out_r) < n) return -1;
    for (i = 0; i < n; i++) sx_outq[(sx_out_w + i) % sizeof sx_outq] = p[i];
    sx_out_w += n;
    return 0;
}
#include "editor.c"

/* ================================================================ the port's API (sloop_core.h) === */
static uint32_t ui_due;
static uint8_t splash_on;                               /* fm1_ms of the next UI pass */
static int32_t knob_iir = 900 * 16;

/* the parts of main.c's loop that are not hardware: MASTER, then input, LEDs, the screen, autosave */
static uint32_t ui_passes;
static void ui_pass(void)
{
    ui_passes++;
    int32_t a = fm1_adc_read(FM1_ADC_MASTER_ID);
    uint32_t k10;
    knob_iir += (a * 16 - knob_iir) / 8;
    k10 = (uint32_t)(knob_iir / 16);
    if (ed_master) {
        if (ed_master_k == 0xFFFFu) ed_master_k = (uint16_t)k10;
        if (k10 + 48u < ed_master_k || k10 > ed_master_k + 48u) ed_master = 0;
        else k10 = (ed_master - 1u) * 1023u / 126u;
    }
    song.master_q12 = (k10 * k10) >> 8;
    ui_input();
    ui_leds();
    ui_draw();
    autosave_tick();
    sections_flush();
}

static void felucca_init(void)                        /* main.c felucca_init */
{
    uint32_t i;
    for (i = 0; i < G_COUNT; i++) song.g[i] = GP[i].def;
    fm6_init();
    for (i = 0; i < NTRK; i++) {
        track_t *t = &trk[i];
        track_defaults(t);
        if (i < NPART) {
            set_engine_of(t, TRK_DEF[i][0]);
            apply_preset_to(t, TRK_DEF[i][1]);
            t->engine = t->eng_req;
        }
        track_defaults_steps(t);
    }
    TDRUM->p[P_E0] = DRUM_DEFAULT_KIT;
    song.sel = 0;
    song.master_q12 = 2048;
    autosave_resume();
    song.g[G_SYNC] = (int16_t)lights_sync;
    song.g[G_MIDI] = (int16_t)lights_mout;
    song.g[G_ROUTE] = (int16_t)lights_min;
    song.g[G_CH1] = midi_set[0], song.g[G_CH2] = midi_set[1], song.g[G_CH3] = midi_set[2];
    song.g[G_DRCH] = midi_set[3], song.g[G_CHOTH] = midi_set[4], song.g[G_BEND] = midi_set[5];
    song.g[G_FXCH] = midi_set[6];
    song.g[G_DRMAP] = midi_set[7];
    song.g[G_CLKOUT] = midi_set[9];
    song.g[G_RMCH] = midi_set[8];
    song.g[G_FXFADE] = fxfade;
    layers_init();
    go_home();
    ui.force = 1;
}

int sloop_init(const char *flash_path)
{
    uint32_t i;
#ifdef SLOOP_WASM
    (void)flash_path;                                 /* the page has already filled flash_img (sloop_flash_ptr) */
    flash_fd = -1;
#else
    memset(flash_img, 0xFF, sizeof flash_img);
    if (flash_path) {
        flash_fd = open(flash_path, O_RDWR | O_CREAT, 0600);
        if (flash_fd >= 0) {
            ssize_t got = pread(flash_fd, flash_img, FLASH_SIZE, 0);
            if (got != (ssize_t)FLASH_SIZE) {           /* new (or short): the rest stays erased, written out whole */
                if (got < 0) got = 0;
                memset(flash_img + got, 0xFF, FLASH_SIZE - (uint32_t)got);
                if (pwrite(flash_fd, flash_img, FLASH_SIZE, 0) != (ssize_t)FLASH_SIZE) { /* RAM only */ }
            }
        }
    }
#endif
    usb.config = 1;                                   /* (the editor's WATCH pushes need a 'connected host') */
    panel = PANEL_DEFAULT;
    persist_boot();                                   /* settings, the panel, the lights (project.c) */
    panel_init();
    settings_init();
    felucca_init();
    sloop_splash();
    splash_on = 1;
    ui_due = fm1_ms + 900u;                          /* the logo stays a moment, as on the FM-1 */
    return flash_fd >= 0 ? 0 : 1;
}

void sloop_shutdown(void)
{
    persist_flush_now();
#ifndef SLOOP_WASM
    if (flash_fd >= 0) { fsync(flash_fd); close(flash_fd); flash_fd = -1; }
#endif
}

void sloop_flush(void)
{
    persist_flush_now();
#ifndef SLOOP_WASM
    if (flash_fd >= 0) fsync(flash_fd);
#endif
}
#ifdef SLOOP_WASM
uint8_t *sloop_flash_ptr(void) { return flash_img; }
uint32_t sloop_flash_writes(void) { return flash_writes; }   /* the page saves the image when this moves */
/* buffers the page reads and writes in place (wasm memory): audio (<= 1024 frames), the screen, the key lights, MIDI in */
static float web_audio[2 * 1024];
static uint16_t web_screen[240 * 240];
static uint8_t web_leds[41], web_midi[256];
float *sloop_web_audio(void) { return web_audio; }
uint16_t *sloop_web_screen(void) { return web_screen; }
uint8_t *sloop_web_leds(void) { return web_leds; }
uint8_t *sloop_web_midi(void) { return web_midi; }
static uint8_t web_sysex[4096];
uint8_t *sloop_web_sysex(void) { return web_sysex; }
/* a library preset staged by the page: name (NUL-terminated, 16), 72 values, notes 16, flags 16 */
static struct { char name[16]; int16_t p[72]; uint8_t note[16], flags[16]; } web_preset;
void *sloop_web_preset(void) { return &web_preset; }
int sloop_web_preset_put(int slot, uint32_t engine, uint32_t np, int has_pattern)
{
    return sloop_preset_put(slot, engine, web_preset.name, web_preset.p, np,
                            has_pattern ? web_preset.note : 0, has_pattern ? web_preset.flags : 0);
}
#endif

/* n stereo frames (interleaved, float, -1..1). The firmware's audio is Q15 with a 6 dB ceiling on the FM-1's
 * codec (audio.c OUT_SHIFT): the same level here. The firmware renders CTL (32) frames at a time; a UI pass runs
 * between blocks every 15 ms of audio, as the FM-1's main loop runs between its audio interrupts. */
static int32_t blk[CTL * 2];
static uint32_t blk_pos = CTL;
static uint32_t ms_acc;
static void render_block(void)
{
    uint32_t i;
    if ((int32_t)(fm1_ms - ui_due) >= 0) {
        if (splash_on) { lcd_fill(0, 0, 240, 240, C_BLACK); splash_on = 0; }
        ui_pass();
        ui_due = fm1_ms + 15u;
    }
    ed_service();                                     /* the editor's frames and pushes, as the FM-1's main loop runs them */
    mix_block(blk, CTL);
    for (i = 1; i < CTL; i += 2u) {                   /* the scope (the visualiser), as audio.c fills it */
        scope_bufr[scope_w & (SCOPE_N - 1u)] = vis_tap[2u * i + 1u];
        scope_buf[scope_w++ & (SCOPE_N - 1u)] = vis_tap[2u * i];
    }
    ms_acc += CTL * 1000u;
    while (ms_acc >= FS) { ms_acc -= FS; fm1_ms++; }
    blk_pos = 0;
}

void sloop_render(float *out, uint32_t n)
{
    while (n--) {
        if (blk_pos == CTL) render_block();
        *out++ = (float)blk[2u * blk_pos] * (1.0f / 65536.0f);
        *out++ = (float)blk[2u * blk_pos + 1u] * (1.0f / 65536.0f);
        blk_pos++;
    }
}

/* A preset from a library file (the "felucca-library" JSON: engine, name, one value per parameter, an optional
 * 16-step pattern) into user slot `slot` (0..31), or the first free one when slot < 0. np values; the count may
 * differ from this build's P_COUNT (upreset.c maps by count and clamps on use). notes / flags: 16 each, or NULL.
 * Returns the slot (0..31), or -1 no free slot, -2 bad arguments, -3 the flash did not take it. */
int sloop_preset_put(int slot, uint32_t engine, const char *name, const int16_t *p, uint32_t np,
                     const uint8_t *notes, const uint8_t *flags)
{
    up_rec_t r;
    uint32_t i, k;
    if (engine >= NENGINES || np < 8u || np > UP_PMAX || !p) return -2;
    if (slot < 0) {
        for (k = 0; k < UP_SLOTS && up_used(k); k++) ;
        if (k == UP_SLOTS) return -1;
    } else if ((uint32_t)slot >= UP_SLOTS) return -2;
    else k = (uint32_t)slot;
    memset(&r, 0, sizeof r);
    r.used = UP_USED; r.ver = UP_VER; r.engine = (uint8_t)engine; r.np = (uint8_t)np;
    for (i = 0; name && name[i] && i < 12u; i++) r.name[i] = (name[i] >= 32 && name[i] <= 126) ? name[i] : '?';
    if (!r.name[0]) { r.name[0] = 'I'; r.name[1] = 'M'; r.name[2] = 'P'; }
    for (i = 0; i < np; i++) r.p[i] = p[i];
    if (notes)
        for (i = 0; i < 16u; i++) {
            r.note[i] = notes[i];
            r.flags[i] = flags ? flags[i] : 0u;
            up_pat_norm(&r.note[i], &r.flags[i]);
        }
    return up_put(k, &r) == 0 ? (int)k : -3;
}

void sloop_button(uint32_t label, int down)
{
    uint32_t bit;
    if (label >= NB) return;
    bit = 1u << panel.btn[label];
    if (down) {
        if (!(fm1_in.buttons & bit)) edges_btn |= bit;
        fm1_in.buttons |= bit;
    } else
        fm1_in.buttons &= ~bit;
    ui_input_ms = fm1_ms;
}
void sloop_key(uint32_t key, int down)
{
    if (key >= 27u) return;
    if (down) fm1_in.notes |= 1u << key;
    else fm1_in.notes &= ~(1u << key);
}
void sloop_knob(uint32_t role, int32_t detents)
{
    if (role >= NE) return;
    encs[panel.enc[role]] += detents * panel.dir[role];
}
void sloop_master(uint32_t level) { master_adc = (int32_t)(level > 1023u ? 1023u : level); }
/* The editor protocol (a SysEx frame in, replies and pushes out). in: a frame, with or without its F0 / F7;
 * 0 taken, 1 the previous frame is not handled yet (try again after a block), 2 too long / not a frame.
 * out: the next whole F0..F7 frames that fit in max bytes; the count of bytes (0 = none). */
int sloop_sysex_in(const uint8_t *f, uint32_t n)
{
    if (n && f[0] == 0xF0) f++, n--;
    if (n && f[n - 1] == 0xF7) n--;
    if (n < 4u || n > sizeof sx_in) return 2;
    if (sx_in_ready) return 1;
    memcpy(sx_in, f, n);
    sx_in_len = n;
    sx_in_ready = 1;
    return 0;
}
uint32_t sloop_sysex_out(uint8_t *out, uint32_t max)
{
    uint32_t n = 0, i, end;
    while (sx_out_r != sx_out_w) {
        for (i = sx_out_r; sx_outq[i % sizeof sx_outq] != 0xF7 && i != sx_out_w; i++) ;
        if (i == sx_out_w) break;                     /* (a frame is queued whole, so this does not happen) */
        end = i + 1u;
        if (n + (end - sx_out_r) > max) break;
        for (i = sx_out_r; i != end; i++) out[n++] = sx_outq[i % sizeof sx_outq];
        sx_out_r = end;
    }
    return n;
}
void sloop_midi(const uint8_t *b, uint32_t n) { while (n--) um_byte(*b++); }
uint32_t sloop_screen(uint16_t *rgb565)
{
    uint32_t i;
    for (i = 0; i < 240u * 240u; i++) rgb565[i] = swap16(screen[i]);
    return screen_rev;
}
void sloop_leds(uint8_t *out)
{
    uint32_t i, c, r;
    for (i = 0; i < 41u; i++) {
        out[i] = 0;
        if (!led_slot(i, &c, &r)) continue;
        out[i] = (fm1_led[c] >> r) & 1u ? 3u : (fm1_led_dim[c] >> r) & 1u ? 2u
               : ((fm1_led_bg[c] >> r) & 1u && fm1_led_bg_ns) ? 1u : 0u;
    }
}
uint32_t sloop_button_id(uint32_t label) { return label < NB ? panel.btn[label] : 0xFFu; }
uint32_t sloop_ms(void) { return fm1_ms; }
uint32_t sloop_ui_passes(void) { return ui_passes; }
