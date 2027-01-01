/* Remote folders: binds whose source is the cache of a folder on another
 * machine (notes/remote-folders.md). TAWC's app keeps that cache in step
 * with the other machine and answers on a socket here. Before a path in
 * such a bind is used the app brings the cache up to date; what changes
 * the folder is done by the app, over there and in the cache. Open files
 * are the cache's own, or for large ones a stream of the app's. */
#pragma once

#include <stddef.h>
#include <stdint.h>
#include <ucontext.h>

#include "dispatch.h"

/* A bind is remote when its source lies below a directory of this name;
 * only the app makes one. */
#define TAWC_REMOTE_MARK "/tawc-remote/"
/* Abstract socket of the app: this plus the uid. */
#define TAWC_REMOTE_SOCK "tawc-remote-"

/* A cached file without its contents yet, only as long as it is there:
 * the nanoseconds of its last access. folders/FolderDisk.kt sets them. */
#define TAWC_REMOTE_HOLLOW_NS 246813579

/* Internal result of a handler: the answer isn't there yet. The call
 * waits in guest context and runs again. */
#define TAWC_REMOTE_WAIT (-5000L)

enum {
	TAWC_ROP_PREPARE = 1, TAWC_ROP_OPEN, TAWC_ROP_UNLINK, TAWC_ROP_MKDIR,
	TAWC_ROP_RENAME, TAWC_ROP_SYMLINK, TAWC_ROP_CHMOD, TAWC_ROP_UTIMES,
	TAWC_ROP_TRUNCATE, TAWC_ROP_STATFS, TAWC_ROP_FDPATH, TAWC_ROP_CREATE,
	TAWC_ROP_READLINK, TAWC_ROP_WATCH,
};

/* Wire format, native endian: header, then the bind's source, path 1 and
 * path 2, each NUL-terminated. The app's side: folders/FolderServer.kt. */
struct tawc_remote_req {
	uint32_t op, flags;
	int64_t  a, b, c, d;
};
struct tawc_remote_rep {
	int64_t  rv;
	uint32_t has_fd, len;
	char     data[4096];
};

/* Any remote bind at all? Everything below costs nothing without one. */
extern int tawcroot_remote_on;

/* Called for every bind: the minor of its device number, 0 when it is
 * not remote. Every remote folder is a file system of its own, so that
 * `find -xdev` and the like stay out. */
uint32_t tawcroot_remote_add(const char *src);

/* That minor for the bind whose source is `base_fd`, or 0. */
uint32_t tawcroot_remote_fd(int base_fd);

/* An open file below a remote bind: the bind's source fd, with the path
 * in it in `suffix` (TAWCROOT_PATH_SCRATCH_SIZE), or -1. */
int tawcroot_remote_below(int fd, char *suffix);

/* One question to the app: its rv, -errno, or TAWC_REMOTE_WAIT. `rep`
 * (may be NULL) gets its data; an fd comes back as rv (O_CLOEXEC). */
long tawcroot_remote_call(int op, int base_fd, const char *p1, const char *p2,
			  uint32_t flags, const int64_t arg[4],
			  const struct tawc_remote_rep **rep);

/* Asks for the file `name` of a remote bind and opens it as `dirfd`, `p`:
 * an fd (the cache's file or a stream of the app's), -errno or
 * TAWC_REMOTE_WAIT. `whole`: no stream. */
long tawcroot_remote_open(int base_fd, const char *name, int dirfd,
			  const char *p, int flags, int mode, int whole);

/* The same for a name that leads to this process's own fd `n`, as in
 * /proc/self/fd/<n>; TAWC_ENOSYS when that is no remote file. */
long tawcroot_remote_reopen(int n, int dirfd, const char *p, int flags,
			    int mode);

/* Bring `suffix` up to date: 0, -errno or TAWC_REMOTE_WAIT. */
long tawcroot_remote_prepare(int base_fd, const char *suffix, int mode);

/* A change through an open file (`op` with `arg`): TAWC_ENOSYS when the
 * file is not in a remote bind or has lost its name there. */
long tawcroot_remote_by_fd(int op, int fd, const int64_t arg[4]);

/* fd is one of the app's streams (SELinux: no lock, no open; a stat of
 * its own): `link` gets its /proc name. */
int tawcroot_remote_proxy_link(int fd, char *link, size_t cap);

/* tawcroot_dispatch_call, waiting for the app where a handler has to. */
long tawcroot_remote_dispatch(const tawcroot_syscall_args *args, ucontext_t *uc);

/* In a fork child: what `parent_tid` asked is this thread's now, the
 * other threads' questions go. */
void tawcroot_remote_after_fork(int parent_tid);

void tawcroot_remote_register(void);
