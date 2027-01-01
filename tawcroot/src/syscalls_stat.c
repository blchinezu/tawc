/* stat-family handlers: newfstatat, fstat, statx (+ STATX_MNT_ID
 * emulation). Results are decorated root-owned; emulated hardlink
 * names report their link object. */

#include <stddef.h>
#include <stdint.h>

#include <sys/stat.h>

#include "dispatch.h"
#include "errno_neg.h"
#include "fdtab.h"
#include "gamepad.h"
#include "io.h"
#include "linkstore.h"
#include "path_scratch.h"
#include "proc_shadow.h"
#include "remote.h"
#include "raw_sys.h"
#include "rescue.h"
#include "shm.h"
#include "syscalls_fs.h"
#include "syscalls_fs_internal.h"
#include "sysnr.h"
#include "tawc_string.h"
#include "tawc_uapi.h"
#include "usercopy.h"

int tawcroot_no_statx;

void tawcroot_stat_to_statx(const struct stat *st, struct statx *sx)
{
	memset(sx, 0, sizeof *sx);
	sx->stx_mask = STATX_BASIC_STATS;
	sx->stx_blksize = (__u32)st->st_blksize;
	sx->stx_nlink = (__u32)st->st_nlink;
	sx->stx_uid = (__u32)st->st_uid;
	sx->stx_gid = (__u32)st->st_gid;
	sx->stx_mode = (__u16)st->st_mode;
	sx->stx_ino = (__u64)st->st_ino;
	sx->stx_size = (__u64)st->st_size;
	sx->stx_blocks = (__u64)st->st_blocks;
	sx->stx_atime.tv_sec = st->st_atim.tv_sec;
	sx->stx_atime.tv_nsec = (__u32)st->st_atim.tv_nsec;
	sx->stx_mtime.tv_sec = st->st_mtim.tv_sec;
	sx->stx_mtime.tv_nsec = (__u32)st->st_mtim.tv_nsec;
	sx->stx_ctime.tv_sec = st->st_ctim.tv_sec;
	sx->stx_ctime.tv_nsec = (__u32)st->st_ctim.tv_nsec;
	/* Inverse of TAWC_MKDEV (new_encode_dev), widened like glibc's
	 * major()/minor() for a 64-bit dev_t. */
	unsigned long long d = (unsigned long long)st->st_dev;
	unsigned long long r = (unsigned long long)st->st_rdev;
	sx->stx_dev_major = (__u32)(((d >> 8) & 0xfff) | ((d >> 32) & ~0xfffULL));
	sx->stx_dev_minor = (__u32)((d & 0xff) | ((d >> 12) & ~0xffULL));
	sx->stx_rdev_major = (__u32)(((r >> 8) & 0xfff) | ((r >> 32) & ~0xfffULL));
	sx->stx_rdev_minor = (__u32)((r & 0xff) | ((r >> 12) & ~0xffULL));
}

long tawc_statx(int dirfd, const char *path, int flags,
		unsigned int mask, struct statx *out)
{
	if (!__atomic_load_n(&tawcroot_no_statx, __ATOMIC_RELAXED)) {
		long rv = TAWC_RAW(TAWC_SYS_statx, dirfd, (long)path, flags,
				   mask, (long)out, 0);
		if (rv != TAWC_ENOSYS) return rv;
		__atomic_store_n(&tawcroot_no_statx, 1, __ATOMIC_RELAXED);
	}
	/* fs/stat.c statx's own argument checks, then the flags
	 * newfstatat shares. Sync-type bits are a hint only. */
	if (flags & ~(AT_SYMLINK_NOFOLLOW | AT_NO_AUTOMOUNT |
		      AT_EMPTY_PATH | AT_STATX_SYNC_TYPE))
		return TAWC_EINVAL;
	if ((flags & AT_STATX_SYNC_TYPE) == AT_STATX_SYNC_TYPE)
		return TAWC_EINVAL;
	if (mask & STATX__RESERVED) return TAWC_EINVAL;
	struct stat st;
	long rv = TAWC_RAW(TAWC_SYS_fstatat, dirfd, (long)path, (long)&st,
			   flags & ~AT_STATX_SYNC_TYPE, 0, 0);
	if (rv != 0) return rv;
	tawcroot_stat_to_statx(&st, out);
	return 0;
}

/* STATX_MNT_ID for pre-5.8 kernels: systemd >= 260 hard-fails
 * (EUNATCH) without it. Parse `mnt_id:` from /proc/self/fdinfo of an fd
 * on the target — the number statx would have returned. Best-effort;
 * 5.8+ kernels never get here. */
static void statx_mnt_id_from_fdinfo(int fd, struct statx *sx)
{
	char path[40];
	size_t pos = 0;
	if (tawc_str_append(path, sizeof path, &pos, "/proc/self/fdinfo/"))
		return;
	if (tawc_str_append_dec(path, sizeof path, &pos, fd))
		return;
	long ifd = TAWC_RAW(TAWC_SYS_openat, AT_FDCWD, (long)path,
			    O_RDONLY | O_CLOEXEC, 0, 0, 0);
	if (ifd < 0) return;
	/* mnt_id sits in the kernel's fixed generic header (pos/flags/
	 * mnt_id) ahead of any ->show_fdinfo extras; one short read
	 * always covers it. */
	char buf[256];
	long n = TAWC_RAW(TAWC_SYS_read, ifd, (long)buf,
			  (long)(sizeof buf - 1), 0, 0, 0);
	TAWC_RAW(TAWC_SYS_close, ifd, 0, 0, 0, 0, 0);
	if (n <= 0) return;
	buf[n] = 0;
	const char *p = buf;
	while (*p) {
		if (tawc_starts_with(p, "mnt_id:")) {
			p += 7;
			while (*p == ' ' || *p == '\t') p++;
			if (*p < '0' || *p > '9') return;
			sx->stx_mnt_id = (__u64)tawc_parse_long(p);
			sx->stx_mask |= STATX_MNT_ID;
			return;
		}
		while (*p && *p != '\n') p++;
		if (*p) p++;
	}
}

/* Empty/NULL `path` means `dirfd` itself (AT_FDCWD: the cwd, which
 * fdinfo has no entry for). The leaf open is O_NOFOLLOW: the
 * translator already resolved a FOLLOW leaf, so a symlink here is a
 * racing swap; with the dev/ino guard the id is adopted only from the
 * object `sx` describes. */
void tawcroot_statx_fill_mnt_id(int dirfd, const char *path,
				unsigned int req_mask, struct statx *sx)
{
	if (!(req_mask & (STATX_MNT_ID | STATX_MNT_ID_UNIQUE))) return;
	if (sx->stx_mask & (STATX_MNT_ID | STATX_MNT_ID_UNIQUE)) return;
	if (!path || !path[0]) {
		if (dirfd != AT_FDCWD) {
			statx_mnt_id_from_fdinfo(dirfd, sx);
			return;
		}
		long cfd = TAWC_RAW(TAWC_SYS_openat, AT_FDCWD, (long)".",
				    O_PATH | O_CLOEXEC, 0, 0, 0);
		if (cfd < 0) return;
		statx_mnt_id_from_fdinfo((int)cfd, sx);
		TAWC_RAW(TAWC_SYS_close, cfd, 0, 0, 0, 0, 0);
		return;
	}
	long fd = TAWC_RAW(TAWC_SYS_openat, dirfd, (long)path,
			   O_PATH | O_CLOEXEC | O_NOFOLLOW, 0, 0, 0);
	if (fd < 0) return;
	struct statx chk;
	long crv = tawc_statx((int)fd, "", AT_EMPTY_PATH, STATX_INO, &chk);
	if (crv == 0 &&
	    chk.stx_ino == sx->stx_ino &&
	    chk.stx_dev_major == sx->stx_dev_major &&
	    chk.stx_dev_minor == sx->stx_dev_minor)
		statx_mnt_id_from_fdinfo((int)fd, sx);
	TAWC_RAW(TAWC_SYS_close, fd, 0, 0, 0, 0, 0);
}


/* newfstatat → struct stat, the inverse of tawcroot_stat_to_statx. */
static void statx_to_stat(const struct statx *sx, struct stat *st)
{
	memset(st, 0, sizeof *st);
	st->st_dev = TAWC_MKDEV(sx->stx_dev_major, sx->stx_dev_minor);
	st->st_rdev = TAWC_MKDEV(sx->stx_rdev_major, sx->stx_rdev_minor);
	st->st_ino = sx->stx_ino;
	st->st_mode = sx->stx_mode;
	st->st_nlink = sx->stx_nlink;
	st->st_uid = sx->stx_uid;
	st->st_gid = sx->stx_gid;
	st->st_size = (long)sx->stx_size;
	st->st_blksize = sx->stx_blksize;
	st->st_blocks = (long)sx->stx_blocks;
	st->st_atim.tv_sec = sx->stx_atime.tv_sec;
	st->st_atim.tv_nsec = sx->stx_atime.tv_nsec;
	st->st_mtim.tv_sec = sx->stx_mtime.tv_sec;
	st->st_mtim.tv_nsec = sx->stx_mtime.tv_nsec;
	st->st_ctim.tv_sec = sx->stx_ctime.tv_sec;
	st->st_ctim.tv_nsec = sx->stx_ctime.tv_nsec;
}

/* The kernel stat call for one pipeline. newfstatat callers (`sx_mode`
 * 0) keep issuing fstatat — or fstat for a NULL path — and convert, so
 * stat() never depends on statx being allowed. */
static long stat_raw(int fd, const char *p, int flags, unsigned int mask,
		     struct statx *sx, int sx_mode)
{
	if (sx_mode) return tawc_statx(fd, p ? p : "", flags, mask, sx);
	struct stat st;
	long rv = p ? TAWC_RAW(TAWC_SYS_fstatat, fd, (long)p, (long)&st,
			       flags, 0, 0)
		    : TAWC_RAW(TAWC_SYS_fstat, fd, (long)&st, 0, 0, 0, 0);
	if (rv == 0) tawcroot_stat_to_statx(&st, sx);
	return rv;
}

long tawcroot_leaf_ask(struct tawcroot_leaf *l, int fd, const char *name)
{
	long rv = stat_raw(fd, name, l->flags | AT_SYMLINK_NOFOLLOW, l->mask,
			   l->sx, l->use_statx);
	if (rv == TAWC_ENOENT) return l->rv = rv;
	if (rv != 0 || !(l->sx->stx_mask & STATX_TYPE) ||
	    S_ISLNK(l->sx->stx_mode))
		return 0;
	l->rv = 0;
	return TAWC_EINVAL;
}

long tawcroot_leaf_stat(struct tawcroot_leaf *l, int fd, const char *path)
{
	if (l->rv > 0)
		l->rv = stat_raw(fd, path, l->flags, l->mask, l->sx,
				 l->use_statx);
	return l->rv;
}

static void set_nlink(struct statx *sx, unsigned long n)
{
	sx->stx_nlink = (__u32)n;
	sx->stx_mask |= STATX_NLINK;
}


/* What a file of a remote folder shows of the one on the other machine: a
 * file system of its own, and room taken that the cache doesn't take. A
 * change of the cache's (contents that arrived) is none of the file's. */
static void remote_numbers(uint32_t minor, struct statx *sx)
{
	sx->stx_dev_major = 0;
	sx->stx_dev_minor = minor;
	if (S_ISREG(sx->stx_mode))
		sx->stx_blocks = (sx->stx_size + 511) / 512;
	sx->stx_ctime = sx->stx_mtime;
}

/* After an fstat of `fd`: 1 when it has nothing to do with a remote
 * folder, else the finished answer. A stream of the app's gets the
 * numbers of the file it reads. */
static long remote_stat_fd(int fd, unsigned int mask, struct statx *sx,
			   int sx_mode)
{
	TAWCROOT_PATH_SCRATCH_AUTO(s);
	char *p = s->buf[0];
	if (sx->stx_nlink == 0 && S_ISREG(sx->stx_mode) &&
	    tawcroot_remote_proxy_link(fd, p, 64)) {
		const struct tawc_remote_rep *rep;
		long r = tawcroot_remote_call(TAWC_ROP_FDPATH, -1, p, 0, 0, 0, &rep);
		if (r < 0) return r;
		r = stat_raw(AT_FDCWD, rep->data, AT_SYMLINK_NOFOLLOW, mask, sx, sx_mode);
		if (r < 0) return r;
		for (size_t i = 0; i < tawcroot_n_binds; i++) {
			const struct tawcroot_bind *b = &tawcroot_binds[i];
			if (b->remote && tawcroot_host_path_under(
				    rep->data, rep->len, b->src, b->src_len))
				remote_numbers(b->remote, sx);
		}
		return 0;
	}
	if (!S_ISREG(sx->stx_mode) && !S_ISDIR(sx->stx_mode)) return 1;
	int base = tawcroot_remote_below(fd, p);
	if (base < 0) return 1;
	remote_numbers(tawcroot_remote_fd(base), sx);
	return 0;
}

/* fd-based stats of an open link OBJECT report the sidecar count too:
 * GNU tar registers hardlinks from the fstat of the fd it opened. Only
 * S_ISREG/S_ISLNK fds with kernel nlink 1 on the store's fs pay the
 * /proc/self/fd readlink. */
static long stat_fd(int fd, const char *p, int flags, unsigned int mask,
		    struct statx *sx, int sx_mode)
{
	if (tawcroot_fd_is_reserved(fd)) return TAWC_EBADF;
	long rv = stat_raw(fd, p, flags, mask, sx, sx_mode);
	if (rv) return rv;
	if (tawcroot_remote_on) {
		long r = remote_stat_fd(fd, mask, sx, sx_mode);
		if (r <= 0) return r;
	}
	char tok[TAWCROOT_LINK_TOKEN_MAX];
	/* A game controller (a socket, or an fd on its marker) is a char
	 * device; only sockets and marker-sized files pay a syscall. */
	if (!tawcroot_gamepad_statx_fd(fd, sx) &&
	    tawcroot_store_link_fd >= 0 && sx->stx_nlink == 1 &&
	    TAWC_MKDEV(sx->stx_dev_major, sx->stx_dev_minor) ==
		    tawcroot_store_dev &&
	    (S_ISREG(sx->stx_mode) || S_ISLNK(sx->stx_mode))) {
		TAWCROOT_PATH_SCRATCH_AUTO(scratch);
		char *hostp = scratch->buf[0];
		if (tawcroot_proc_fd_to_host_path(
			    fd, hostp, TAWCROOT_PATH_SCRATCH_SIZE) > 0 &&
		    tawcroot_link_host_path_token(hostp, tok, sizeof tok))
			set_nlink(sx, tawcroot_link_count_for_stat(tok));
	}
	tawcroot_statx_fill_mnt_id(fd, NULL, mask, sx);
	return 0;
}

/* The one newfstatat/statx pipeline: AT_EMPTY_PATH fd stat, /dev/shm,
 * /proc shadows, then the translated path with the hardlink fixups. */
static long stat_core(int dirfd, const char *gpath, int flags,
		      unsigned int mask, struct statx *sx, int sx_mode)
{
	if (flags & AT_EMPTY_PATH) {
		long empty = tawcroot_fs_path_is_empty(gpath);
		if (empty < 0) return empty;
		if (empty) return stat_fd(dirfd, "", flags, mask, sx, sx_mode);
	}

	TAWCROOT_PATH_SCRATCH_AUTO(scratch);
	int nofollow = flags & AT_SYMLINK_NOFOLLOW;
	struct fs_path t;
	struct tawcroot_leaf leaf = {
		.sx = sx, .mask = mask, .flags = flags, .use_statx = sx_mode,
	};
	long e = tawcroot_fs_fetch_path(scratch, 0, gpath);
	if (!e) e = tawcroot_fs_translate_leaf(scratch, 0, dirfd,
					       nofollow ? TAWCROOT_PATH_NOFOLLOW
							: TAWCROOT_PATH_FOLLOW,
					       TAWCROOT_PATH_INTENT_READ,
					       &leaf, &t);
	if (e) return e;

	const char *shm_name;
	int kind = tawcroot_fs_classify_shm(&t, &shm_name);
	if (kind == SHM_PEEK_DIR) {
		tawcroot_shm_statx_dir(sx, mask);
		return 0;
	}
	if (kind == SHM_PEEK_NAME) {
		if (sx_mode) return tawcroot_shm_statx_name(shm_name, sx, mask);
		struct stat st;
		e = tawcroot_shm_stat_name(shm_name, &st);
		if (e == 0) tawcroot_stat_to_statx(&st, sx);
		return e;
	}

	/* Shadowed /proc files (SELinux-denied for real) must stat too:
	 * LibreOffice only ever stats /proc/version. All are regular
	 * files, so NOFOLLOW makes no difference, but for the link
	 * /proc/mounts. */
	kind = tawcroot_fs_proc_shadow(&t);
	if (kind == TAWCROOT_PROC_SHADOW_MOUNTS_LINK &&
	    (flags & AT_SYMLINK_NOFOLLOW))
		kind = TAWCROOT_PROC_SHADOW_NONE;
	if (kind != TAWCROOT_PROC_SHADOW_NONE)
		return tawcroot_proc_shadow_statx(kind, mask, sx);

	const char *p = t.path;
	if (t.is_root) leaf.flags |= AT_EMPTY_PATH;
	e = tawcroot_leaf_stat(&leaf, t.fd, p);
	if (e) return e;
	uint32_t remote = tawcroot_remote_fd(t.fd);
	if (remote) remote_numbers(remote, sx);
	/* A game controller's marker reads as its char device. */
	if (tawcroot_gamepad_statx_at(t.fd, p, sx)) {
		tawcroot_statx_fill_mnt_id(t.fd, p, mask, sx);
		return 0;
	}
	sx->stx_mode = (__u16)tawcroot_rescue_guest_mode(
		(unsigned long)TAWC_MKDEV(sx->stx_dev_major, sx->stx_dev_minor),
		(unsigned long)sx->stx_ino, sx->stx_mode);

	char tok[TAWCROOT_LINK_TOKEN_MAX];
	struct statx ox;
	if (nofollow) {
		/* An emulated name reports its object (a dangling one stays
		 * a plain symlink). */
		if (S_ISLNK(sx->stx_mode) &&
		    tawcroot_fs_emulated_leaf(&t, tok) &&
		    stat_raw(tawcroot_store_link_fd, tok, AT_SYMLINK_NOFOLLOW,
			     mask, &ox, sx_mode) == 0) {
			*sx = ox;
			set_nlink(sx, tawcroot_link_count_for_stat(tok));
			tawcroot_statx_fill_mnt_id(tawcroot_store_link_fd, tok,
						   mask, sx);
		}
	} else if (t.fd == tawcroot_store_link_fd && !t.is_root) {
		/* The resolver followed a token into the store. */
		set_nlink(sx, tawcroot_link_count_for_stat(p));
	}
	tawcroot_statx_fill_mnt_id(t.fd, p, mask, sx);
	return 0;
}

static long finish_stat(long rv, const struct statx *sx, void *out)
{
	if (rv) return rv;
	struct stat st;
	statx_to_stat(sx, &st);
	st.st_uid = 0;
	st.st_gid = 0;
	long ce = tawc_copy_to_guest(out, &st, sizeof st);
	return ce < 0 ? ce : 0;
}

static long handle_newfstatat(const tawcroot_syscall_args *args,
			      ucontext_t *uc)
{
	(void)uc;
	void *out = (void *)(uintptr_t)args->c;
	if (!out) return TAWC_EFAULT;
	struct statx sx;
	long rv = stat_core((int)args->a, (const char *)(uintptr_t)args->b,
			    (int)args->d, STATX_BASIC_STATS, &sx, 0);
	return finish_stat(rv, &sx, out);
}

/* Reserved fds answer EBADF (stat_fd, fdtab.h), before the EFAULT of
 * a bad buffer, like the kernel. */
static long handle_fstat(const tawcroot_syscall_args *args, ucontext_t *uc)
{
	(void)uc;
	void *out = (void *)(uintptr_t)args->b;
	struct statx sx;
	long rv = stat_fd((int)args->a, NULL, 0, STATX_BASIC_STATS, &sx, 0);
	return finish_stat(rv, &sx, out);
}

/* uid/gid are faked 0 and their mask bits set, so the guest sees them
 * as populated even when it didn't ask. */
static long handle_statx(const tawcroot_syscall_args *args, ucontext_t *uc)
{
	(void)uc;
	void *out = (void *)(uintptr_t)args->e;
	if (!out) return TAWC_EFAULT;
	unsigned int mask = (unsigned int)args->d;
	struct statx sx;
	long rv = stat_core((int)args->a, (const char *)(uintptr_t)args->b,
			    (int)args->c, mask, &sx, 1);
	if (rv) return rv;
	sx.stx_uid = 0;
	sx.stx_gid = 0;
	sx.stx_mask |= STATX_UID | STATX_GID;
	long ce = tawc_copy_to_guest(out, &sx, sizeof sx);
	return ce < 0 ? ce : 0;
}

void tawcroot_fs_stat_register(void)
{
	tawcroot_dispatch_install(TAWC_SYS_fstatat,     handle_newfstatat);
	tawcroot_dispatch_install(TAWC_SYS_fstat,       handle_fstat);
	tawcroot_dispatch_install(TAWC_SYS_statx,       handle_statx);
}
