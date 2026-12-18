/* Host smoke test of the native SLOOP core: boots, draws, plays a key, saves to a flash file, boots again. */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <time.h>
#include "sloop_core.h"
static uint16_t scr[240 * 240];
static void ppm(const char *path)
{
    FILE *f = fopen(path, "wb");
    unsigned i;
    sloop_screen(scr);
    fprintf(f, "P6\n240 240\n255\n");
    for (i = 0; i < 240 * 240; i++) {
        uint16_t p = scr[i];
        unsigned char rgb[3] = {(p >> 11) * 255 / 31, ((p >> 5) & 63) * 255 / 63, (p & 31) * 255 / 31};
        fwrite(rgb, 1, 3, f);
    }
    fclose(f);
}
static float buf[2 * 44100];
static float run(double secs)
{
    unsigned n = (unsigned)(secs * 44100), i;
    float peak = 0;
    while (n) {
        unsigned k = n > 441 ? 441 : n;
        sloop_render(buf, k);
        for (i = 0; i < 2 * k; i++) if (fabsf(buf[i]) > peak) peak = fabsf(buf[i]);
        n -= k;
    }
    return peak;
}
static int lit(void)
{
    int i, n = 0;
    sloop_screen(scr);
    for (i = 0; i < 240 * 240; i++) n += scr[i] != 0;
    return n;
}
int main(int argc, char **argv)
{
    const char *dir = argc > 1 ? argv[1] : "/tmp";
    char fl[512], p[512];
    int fails = 0;
    float pk;
    struct timespec t0, t1;
    snprintf(fl, sizeof fl, "%s/flash.bin", dir);
    if (argc > 2 && !strcmp(argv[2], "reload")) {   /* a second boot on the same flash file */
        sloop_init(fl); run(2.0);
        snprintf(p, sizeof p, "%s/reload.ppm", dir); ppm(p);
        return 0;
    }
    remove(fl);
    if (sloop_init(fl)) { printf("flash file not opened\n"); fails++; }
    snprintf(p, sizeof p, "%s/boot.ppm", dir); run(0.3); ppm(p);
    pk = run(2.0);
    printf("silence at idle: peak %.4f\n", pk); fails += pk > 0.01f;
    snprintf(p, sizeof p, "%s/home.ppm", dir); ppm(p);
    printf("screen lit pixels: %d\n", lit()); fails += lit() < 3000;
    sloop_key(7, 1); pk = run(0.4); sloop_key(7, 0); run(0.5);
    printf("key C4: peak %.4f\n", pk); fails += pk < 0.02f;
    {   /* a held key lights its own LED (14 + key) and no button's (regression: ids >= 32 lit button id - 32) */
        uint8_t base[41], now[41]; int k, i, bad = 0;
        run(0.3); sloop_leds(base);
        for (k = 0; k < 27; k++) {
            sloop_key((uint32_t)k, 1); run(0.15); sloop_leds(now); sloop_key((uint32_t)k, 0); run(0.3);
            if (now[14 + k] != 3) { printf("key %d: its LED is %d, not lit\n", k, now[14 + k]); bad++; }
            for (i = 0; i < 14; i++)
                if (now[i] != base[i]) { printf("key %d lit button id %d\n", k, i); bad++; }
        }
        printf("key LEDs: %s\n", bad ? "WRONG" : "ok"); fails += bad != 0;
    }
    clock_gettime(CLOCK_MONOTONIC, &t0);
    sloop_button(SB_PLAY, 1); run(0.05); sloop_button(SB_PLAY, 0);
    pk = run(10.0);
    clock_gettime(CLOCK_MONOTONIC, &t1);
    printf("10 s playing: peak %.4f, %.0fx real time\n", pk, 10.0 / ((t1.tv_sec - t0.tv_sec) + (t1.tv_nsec - t0.tv_nsec) / 1e9));
    snprintf(p, sizeof p, "%s/playing.ppm", dir); ppm(p);
    sloop_button(SB_PLAY, 1); run(0.05); sloop_button(SB_PLAY, 0); run(0.5);
    /* a change that is saved: BPM up with SELECT on the TRACKS screen? turn KNOB? just change tempo via GLO */
    sloop_button(SB_FX, 1); run(0.05); sloop_button(SB_FX, 0); run(0.3);
    snprintf(p, sizeof p, "%s/fx.ppm", dir); ppm(p);
    sloop_button(SB_HOME, 1); run(0.05); sloop_button(SB_HOME, 0); run(0.3);
    sloop_knob(SE_SELECT, 3); run(0.3);
    snprintf(p, sizeof p, "%s/select.ppm", dir); ppm(p);
    run(5.0);
    sloop_flush();
    {
        uint8_t leds[41]; int i, on = 0;
        sloop_leds(leds);
        for (i = 0; i < 41; i++) on += leds[i] == 3;
        printf("lit LEDs: %d\n", on);
    }
    printf("%s\n", fails ? "FAIL" : "ok");
    return fails != 0;
}
