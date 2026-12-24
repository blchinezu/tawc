/*
 * Keeps a buffer between two clocks at a small, steady level by playing
 * it very slightly faster or slower (notes/audio.md "Clocks").
 *
 * What counts is the lowest level seen, right before new frames arrive:
 * that is how late they may be without a gap. It is steered to a margin,
 * which grows after a gap and shrinks again once there is enough room.
 */
#pragma once
#include <stdbool.h>

#define CONTROL_RATE 48000.0
#define CONTROL_MAX (1.0 / 256) /* fastest correction: 0.4%, under a tenth of a semitone */
#define CONTROL_MAX_DRIFT 0.002
#define CONTROL_SECONDS 5.0 /* time constant */
#define CONTROL_SECONDS_SHORT 2.0 /* the same with less than the margin left */
#define CONTROL_MARGIN 480.0 /* 10 ms */
#define CONTROL_MARGIN_STEP 480.0
#define CONTROL_MARGIN_MAX 1920.0 /* 40 ms: with a long cycle's 43 ms still less than the app's buffer */
#define CONTROL_NEAR_MISS 240.0
#define CONTROL_CALM_SECONDS 60.0

struct control {
    double rate;   /* frames taken from the buffer per frame of time; > 1 empties it */
    double drift;  /* the clocks' own difference, learned */
    double margin; /* frames */
    double calm;   /* seconds without a gap or a near miss */
};

static inline double control_clamp(double x, double limit) {
    return x > limit ? limit : x < -limit ? -limit : x;
}

static inline void control_init(struct control *c) {
    *c = (struct control){.rate = 1.0, .margin = CONTROL_MARGIN};
}

/* `lowest` frames were left at worst in the last `seconds`, or there was a gap. */
static inline void control_update(struct control *c, double lowest, bool gap, double seconds) {
    if (gap) {
        c->margin += CONTROL_MARGIN_STEP;
        if (c->margin > CONTROL_MARGIN_MAX) c->margin = CONTROL_MARGIN_MAX;
    }
    if (gap || lowest < CONTROL_NEAR_MISS) c->calm = 0;
    else c->calm += seconds;
    if (c->calm >= CONTROL_CALM_SECONDS && c->margin > CONTROL_MARGIN) {
        c->calm = 0;
        c->margin -= CONTROL_RATE / 1000;
        if (c->margin < CONTROL_MARGIN) c->margin = CONTROL_MARGIN;
    }
    double error = (lowest - c->margin) / CONTROL_RATE; /* seconds */
    /* Learn only from small errors: a big one is a stall, not a clock. */
    if (error < 0.01 && error > -0.01)
        c->drift = control_clamp(c->drift + error * seconds / (4 * CONTROL_SECONDS * CONTROL_SECONDS), CONTROL_MAX_DRIFT);
    c->rate = 1.0 + control_clamp(error / (error < 0 ? CONTROL_SECONDS_SHORT : CONTROL_SECONDS) + c->drift, CONTROL_MAX);
}
