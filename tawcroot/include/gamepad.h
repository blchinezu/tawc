/* Virtual evdev game controllers (/dev/input/event0..3) served by the
 * TAWC app's gamepad broker. See gamepad.c and notes/gamepads.md. */

#pragma once

struct statx;

#define TAWCROOT_GAMEPAD_SLOTS 4

/* Guest dir of the app's marker bind; without that bind the feature is
 * off and nothing here costs a syscall. */
#define TAWCROOT_GAMEPAD_DIR "dev/input"

/* Apparent size of the app's (sparse) marker files, so an fd on one is
 * told apart from other regular files without a readlink. */
#define TAWCROOT_GAMEPAD_MARKER_SIZE 0x54415743ULL

/* Whether the bind was there at dispatch init (tawcroot_gamepad_register):
 * the one load every open, stat and ioctl hook pays first. Hosted tests
 * set it after adding the bind. */
extern int tawcroot_gamepad_on;

/* Abstract socket name prefix: the broker for slot N listens on
 * "<prefix><uid>-<N>". Hosted tests repoint it. */
extern const char *tawcroot_gamepad_prefix;

/* 1 when the fetched guest `path` may name a controller node: its last
 * component is event0..3 and the bind is up. No syscalls. */
int tawcroot_gamepad_candidate(const char *path);

/* The slot a translated path (base fd + suffix) names, else -1. */
int tawcroot_gamepad_slot_at(int base_fd, const char *suffix);

/* open() of controller `slot` with the guest's flags: the device fd,
 * -errno, or -ENOSYS when the open should resolve as before (no
 * controller in the slot, no broker, O_PATH, O_DIRECTORY). */
long tawcroot_gamepad_open(int slot, int flags);

/* Stat fixups: a regular marker file reached by path, or a device fd
 * (or an O_PATH fd on a marker), reads as the char device. Return 1
 * when `sx` was rewritten. */
int tawcroot_gamepad_statx_at(int base_fd, const char *suffix,
			      struct statx *sx);
int tawcroot_gamepad_statx_fd(int fd, struct statx *sx);

/* An evdev ('E') or joydev ('j') ioctl on `fd`: 1 with *ret set when
 * `fd` is a controller, else 0 (forward it). */
int tawcroot_gamepad_ioctl(int fd, unsigned int cmd, long arg, long *ret);

/* Set tawcroot_gamepad_on and, only with the bind, trap the 'E' and
 * 'j' ioctls. Called from tawcroot_dispatch_init after the binds are
 * added and the ioctl handler is installed. */
void tawcroot_gamepad_register(void);
