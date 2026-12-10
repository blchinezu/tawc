/* Virtual V4L2 capture devices (/dev/video<N>) served by the TAWC
 * app's camera server over an AF_UNIX stream socket. See v4l2_emu.c
 * and notes/camera.md. */

#pragma once

#include <stdint.h>
#include <ucontext.h>

/* /dev/video0 .. /dev/video<N-1> are ours; higher numbers resolve
 * through the rootfs view as before. */
#define TAWCROOT_V4L2_MAX_DEVICES 8

/* Guest path of the camera server's socket. Hosted tests repoint it. */
extern const char *tawcroot_v4l2_socket;

/* `path` (a fetched guest path) is "/dev/video<N>" with N below the
 * max: N, else -1. */
int tawcroot_v4l2_match(const char *path);

/* open() of /dev/video<index> with the guest's open flags. Returns the
 * device fd (at or above TAWCROOT_RESERVED_FD_BASE) or -errno; -ENOENT
 * when the server isn't running or has no such camera. */
long tawcroot_v4l2_open(int index, int flags);

/* A V4L2 ioctl ('V' type) on `fd`. Returns 1 with *ret set when `fd`
 * is one of this process's devices, else 0 (forward it). */
int tawcroot_v4l2_ioctl(int fd, unsigned int cmd, long arg, ucontext_t *uc,
			long *ret);

/* The guest is closing `fd`: drop our state if it is a device. */
void tawcroot_v4l2_closing(int fd);

/* Install the mmap handler and the ioctl/mmap trap predicates. Called
 * from tawcroot_dispatch_init. */
void tawcroot_v4l2_register(void);

/* Forget every device and release its buffers. Test teardown only. */
void tawcroot_v4l2_reset(void);
