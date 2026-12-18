/*
 * Messages between the compositor (compositor/src/screenshare.rs) and
 * tawc-share, one per SOCK_SEQPACKET packet, little-endian.
 * See notes/screen-sharing.md.
 */
#pragma once
#include <stdint.h>

#define SHARE_MAGIC 0x48535754u /* "TWSH" */
#define SHARE_VERSION 1u

enum share_op {
    /* tawc-share to the compositor */
    SHARE_HELLO = 1,  /* a magic, b version, c token */
    SHARE_BUFFER = 2, /* a id, b stride, c size, d width, e height; fd: the memory */
    SHARE_GONE = 3,   /* a id */
    SHARE_FREE = 4,   /* a id: may be drawn into */
    SHARE_STATE = 5,  /* a 1 an app is watching, 0 nobody is */
    SHARE_REMOTE = 6, /* answer to SHARE_OPEN; fd: a connection to PipeWire, none if it failed */
    /* the compositor to tawc-share */
    SHARE_FORMAT = 16, /* a width, b height, c highest frame rate */
    SHARE_FRAME = 17,  /* a id: holds a new picture */
    SHARE_OPEN = 18,   /* connect to PipeWire for the app that watches */
};

struct share_msg {
    uint32_t op;
    uint32_t a, b, c, d, e;
};
