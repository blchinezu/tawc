/*
 * Evens out the two clocks (control.h) by whole frames. Most blocks are
 * copied as they are; when a frame is due, STRETCH_FRAMES frames are
 * played that much faster or slower, from one whole position to another,
 * so nothing jumps. PipeWire's own resampler would filter every single
 * frame for the same, which cost ten times all the rest of tawc-audio.
 */
#pragma once
#include <math.h>
#include <stdint.h>
#include <string.h>
#ifdef __aarch64__
#include <arm_neon.h>
#endif

#define STRETCH_TAPS 16
#define STRETCH_BEFORE (STRETCH_TAPS / 2 - 1) /* frames needed before a position */
#define STRETCH_AFTER (STRETCH_TAPS / 2)      /* and after it */
#define STRETCH_PHASES 256
#define STRETCH_FRAMES 256 /* at most one frame in so many, see CONTROL_MAX */
#define STRETCH_BITS 14

static int16_t stretch_taps[STRETCH_PHASES + 1][STRETCH_TAPS];

static inline void stretch_init(void) {
    for (int p = 0; p <= STRETCH_PHASES; p++) {
        double sum = 0, taps[STRETCH_TAPS];
        for (int t = 0; t < STRETCH_TAPS; t++) {
            double x = t - STRETCH_BEFORE - (double)p / STRETCH_PHASES, w = cos(M_PI * x / (STRETCH_TAPS + 1));
            taps[t] = (fabs(x) < 1e-9 ? 1.0 : sin(M_PI * x) / (M_PI * x)) * w * w;
            sum += taps[t];
        }
        int left = 1 << STRETCH_BITS;
        for (int t = 0; t < STRETCH_TAPS; t++) {
            stretch_taps[p][t] = floor(taps[t] / sum * (1 << STRETCH_BITS) + 0.5);
            left -= stretch_taps[p][t];
        }
        stretch_taps[p][p < STRETCH_PHASES / 2 ? STRETCH_BEFORE : STRETCH_BEFORE + 1] += left;
    }
}

/* How many frames to take beyond `n` in this block; `owed` keeps the rest. */
static inline int stretch_due(double *owed, double rate, uint32_t n) {
    int most = n / STRETCH_FRAMES > 1 ? n / STRETCH_FRAMES : 1;
    *owed += (rate - 1.0) * n;
    if (*owed > most + 1) *owed = most + 1;
    if (*owed < -most - 1) *owed = -most - 1;
    int k = *owed;
    k = k > most ? most : k < -most ? -most : k;
    *owed -= k;
    return k;
}

static inline int16_t stretch_round(int32_t v) {
    v = (v + (1 << (STRETCH_BITS - 1))) >> STRETCH_BITS;
    return v > 32767 ? 32767 : v < -32768 ? -32768 : v;
}

/* One frame at `s`, by the 16 taps. */
static inline void stretch_frame(const int16_t *s, const int16_t *taps, int16_t *out, int channels) {
    if (channels == 2) {
#ifdef __aarch64__
        int16x8x2_t x = vld2q_s16(s), y = vld2q_s16(s + 16);
        int16x8_t h = vld1q_s16(taps), g = vld1q_s16(taps + 8);
        for (int c = 0; c < 2; c++) {
            int32x4_t v = vmull_s16(vget_low_s16(x.val[c]), vget_low_s16(h));
            v = vmlal_s16(v, vget_high_s16(x.val[c]), vget_high_s16(h));
            v = vmlal_s16(v, vget_low_s16(y.val[c]), vget_low_s16(g));
            v = vmlal_s16(v, vget_high_s16(y.val[c]), vget_high_s16(g));
            out[c] = stretch_round(vaddvq_s32(v));
        }
#else
        int32_t a = 0, b = 0;
        for (int t = 0; t < STRETCH_TAPS; t++) {
            a += s[2 * t] * taps[t];
            b += s[2 * t + 1] * taps[t];
        }
        out[0] = stretch_round(a);
        out[1] = stretch_round(b);
#endif
    } else {
        int32_t a = 0;
        for (int t = 0; t < STRETCH_TAPS; t++) a += s[t] * taps[t];
        out[0] = stretch_round(a);
    }
}

/* `taken` frames from `in` as `made` frames. STRETCH_BEFORE frames before
 * `in` and STRETCH_AFTER behind the last one are read too. */
static inline void stretch(const int16_t *in, uint32_t taken, int16_t *out, uint32_t made, int channels) {
    int extra = (int)taken - (int)made;
    int span = (extra < 0 ? -extra : extra) * STRETCH_FRAMES; /* the frames made at another speed */
    if (span > (int)made) span = made;
    const int16_t *s = in - STRETCH_BEFORE * channels;
    for (int i = 0, rest = 0; i < span; i++) {
        stretch_frame(s, stretch_taps[(rest * STRETCH_PHASES + span / 2) / span], out, channels);
        out += channels;
        /* On by one frame and extra / span of another. */
        s += channels;
        rest += extra;
        if (rest >= span) { rest -= span; s += channels; }
        if (rest < 0) { rest += span; s -= channels; }
    }
    memcpy(out, in + (span + extra) * channels, (size_t)(made - span) * channels * sizeof *out);
}
