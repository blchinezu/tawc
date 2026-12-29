/*
 * Messages between the app (audio/AudioLink.kt) and tawc-audio, one per
 * SOCK_SEQPACKET packet, little-endian. Each direction of sound has its
 * own connection, opened by tawc-audio. See notes/audio.md.
 */
#pragma once
#include <stdint.h>

#define AUDIO_MAGIC 0x55415754u /* "TWAU" */
#define AUDIO_VERSION 1u

#define AUDIO_RATE 48000
#define AUDIO_OUT_CHANNELS 2 /* s16, to the speaker */
#define AUDIO_IN_CHANNELS 1  /* s16, from the microphone */
/* More frames than this go in several packets. */
#define AUDIO_MAX_FRAMES 2048

enum audio_op {
    AUDIO_HELLO = 1, /* tawc-audio: a magic, b version, c 0 output or 1 microphone */

    /* Output. tawc-audio: */
    AUDIO_PLAY = 2,   /* PCM follows; a time, b margin in frames, c 1 all zeros */
    AUDIO_SILENT = 3, /* zeros only for a while; none are sent until there is sound */
    /* The app, about once per second of sound: */
    AUDIO_LEVEL = 4, /* a lowest number of frames left just before new ones came, b gaps, c us until a new frame is heard */

    /* The app, when that changes: */
    AUDIO_CYCLE = 8, /* a longest cycle of the graph in frames, 0 as PipeWire likes */

    /* Microphone. tawc-audio: */
    AUDIO_RECORD = 5, /* a program records; a number of this recording */
    AUDIO_END = 6,    /* none does any more */
    /* The app: */
    AUDIO_CAPTURED = 7, /* PCM follows; a number of the recording, b time the last frame was recorded */
};
/* Times are CLOCK_MONOTONIC in us, the low 32 bits. */

struct audio_msg {
    uint32_t op;
    uint32_t a, b, c;
};
