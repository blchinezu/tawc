/* Remote folders' handlers (include/remote.h) against a stand-in for the
 * app: what is asked, what is answered here, and what a folder that isn't
 * mounted says. */

#include <cleat/test.h>

#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <sys/un.h>
#include <sys/vfs.h>
#include <unistd.h>

#include "hosted.h"
#include "../integration/remote_app.h"
#include "../integration/rootfs_helpers.h"

#include "errno_neg.h"
#include "path.h"
#include "sysnr.h"

static char g_src[4400];

static void remote_bind(TestCtx *test_ctx, th_view *v, const char *dst, int ro)
{
	snprintf(g_src, sizeof g_src, "%s-bind-0", v->root);   /* teardown's */
	test_true(rh_mkdir_p(g_src, 0755));
	strcat(g_src, TAWC_REMOTE_MARK "f/tree");
	test_true(rh_mkdir_p(g_src, 0755));
	char p[4500];
	snprintf(p, sizeof p, "%s/probe.txt", g_src);
	test_true(rh_write_text(p, "from-there\n"));
	snprintf(p, sizeof p, "%s/stream", g_src);
	test_true(rh_write_text(p, "large\n"));
	snprintf(p, sizeof p, "%s/link", g_src);
	test_int_eq(symlink("probe.txt", p), 0);
	test_int_eq(tawcroot_path_add_bind(g_src, dst, ro), 0);
	test_int_eq(tawcroot_remote_on, 1);
	tawcroot_remote_register();
}

test(remote_not_mounted)
{
	th_view v;
	th_setup(&v, "remote-off");
	remote_bind(test_ctx, &v, "/mnt/r", 0);
	struct stat st;
	/* The place is there, what is in it is not. */
	test_int_eq(th_sys(TAWC_SYS_fstatat, AT_FDCWD, "/mnt/r", &st, 0, 0, 0), 0);
	test_int_eq(th_sys(TAWC_SYS_openat, AT_FDCWD, "/mnt/r", O_RDONLY | O_DIRECTORY, 0, 0, 0), TAWC_ENOTCONN);
	test_int_eq(th_sys(TAWC_SYS_fstatat, AT_FDCWD, "/mnt/r/probe.txt", &st, 0, 0, 0), TAWC_ENOTCONN);
	test_int_eq(th_sys(TAWC_SYS_mkdirat, AT_FDCWD, "/mnt/r/new", 0755, 0, 0, 0), TAWC_ENOTCONN);
	/* Nothing else is asked about. */
	test_int_eq(th_sys(TAWC_SYS_fstatat, AT_FDCWD, "/etc/probe", &st, 0, 0, 0), 0);
	th_teardown(&v);
}

test(remote_reads)
{
	th_view v;
	th_setup(&v, "remote-rd");
	remote_bind(test_ctx, &v, "/mnt/r", 0);
	struct remote_app a = { .delay_ms = 1 };
	test_true(remote_app_start(&a, g_src));

	struct stat st, in;
	test_int_eq(th_sys(TAWC_SYS_fstatat, AT_FDCWD, "/mnt/r/probe.txt", &st, 0, 0, 0), 0);
	test_int_eq(st.st_size, 11);
	test_int_eq(st.st_blocks, 1);
	test_int_eq(major(st.st_dev), 0);
	test_true(minor(st.st_dev) >= 0x80000);
	test_int_eq(th_sys(TAWC_SYS_fstatat, AT_FDCWD, "/mnt/r", &in, 0, 0, 0), 0);
	test_true(in.st_dev == st.st_dev);
	test_int_eq(th_sys(TAWC_SYS_fstatat, AT_FDCWD, "/mnt", &in, 0, 0, 0), TAWC_ENOENT);
	test_int_eq(th_sys(TAWC_SYS_fstatat, AT_FDCWD, "/etc", &in, 0, 0, 0), 0);
	test_true(in.st_dev != st.st_dev);

	long fd = th_sys(TAWC_SYS_openat, AT_FDCWD, "/mnt/r/probe.txt", O_RDONLY, 0, 0, 0);
	test_true(fd >= 0);
	test_int_eq(a.asked[TAWC_ROP_OPEN], 1);
	test_int_eq(a.last.a, O_RDONLY);
	char b[32] = { 0 };
	test_int_eq(read((int)fd, b, sizeof b), 11);
	test_int_eq(th_sys(TAWC_SYS_fstat, fd, &in, 0, 0, 0, 0), 0);
	test_true(in.st_dev == st.st_dev && in.st_ino == st.st_ino);
	close((int)fd);

	/* The app's own file, with and without O_CLOEXEC. */
	fd = th_sys(TAWC_SYS_openat, AT_FDCWD, "/mnt/r/stream", O_RDONLY, 0, 0, 0);
	test_true(fd >= 0);
	test_int_eq(fcntl((int)fd, F_GETFD), 0);
	close((int)fd);
	fd = th_sys(TAWC_SYS_openat, AT_FDCWD, "/mnt/r/stream", O_RDONLY | O_CLOEXEC, 0, 0, 0);
	test_int_eq(fcntl((int)fd, F_GETFD), FD_CLOEXEC);
	close((int)fd);

	memset(b, 0, sizeof b);
	test_int_eq(th_sys(TAWC_SYS_readlinkat, AT_FDCWD, "/mnt/r/link", b, sizeof b, 0, 0), 14);
	test_str_eq(b, "/as/over/there");
	test_int_eq(th_sys(TAWC_SYS_readlinkat, AT_FDCWD, "/mnt/r/link", b, 3, 0, 0), 3);

	struct statfs f;
	test_int_eq(th_sys(TAWC_SYS_statfs, "/mnt/r/probe.txt", &f, 0, 0, 0, 0), 0);
	test_int_eq(f.f_blocks, 1000);

	/* While the app vouches for a folder nothing is asked. */
	a.lease_ms = 60000;
	char p[4500];
	snprintf(p, sizeof p, "%s/sub", g_src);
	test_int_eq(mkdir(p, 0755), 0);
	test_int_eq(th_sys(TAWC_SYS_fstatat, AT_FDCWD, "/mnt/r/sub/a", &st, 0, 0, 0), TAWC_ENOENT);
	int n = a.asked[TAWC_ROP_PREPARE];
	test_int_eq(th_sys(TAWC_SYS_fstatat, AT_FDCWD, "/mnt/r/sub/b", &st, 0, 0, 0), TAWC_ENOENT);
	test_int_eq(a.asked[TAWC_ROP_PREPARE], n);

	remote_app_stop(&a);
	th_teardown(&v);
}

test(remote_changes)
{
	th_view v;
	th_setup(&v, "remote-wr");
	remote_bind(test_ctx, &v, "/mnt/r", 0);
	struct remote_app a = { .delay_ms = 1 };
	test_true(remote_app_start(&a, g_src));

	test_int_eq(th_sys(TAWC_SYS_mkdirat, AT_FDCWD, "/mnt/r/d", 0750, 0, 0, 0), 0);
	test_str_eq(a.p1, "d");
	test_int_eq(a.last.a, 0750);
	test_int_eq(th_sys(TAWC_SYS_mkdirat, AT_FDCWD, "/mnt/r/d", 0750, 0, 0, 0), TAWC_EEXIST);
	test_int_eq(th_sys(TAWC_SYS_renameat, AT_FDCWD, "/mnt/r/d", AT_FDCWD, "/mnt/r/e", 0, 0), 0);
	test_str_eq(a.p2, "e");
	test_int_eq(th_sys(TAWC_SYS_unlinkat, AT_FDCWD, "/mnt/r/e", AT_REMOVEDIR, 0, 0, 0), 0);
	test_int_eq(a.asked[TAWC_ROP_UNLINK], 1);
	test_int_eq(th_sys(TAWC_SYS_symlinkat, "/else/where", AT_FDCWD, "/mnt/r/l", 0, 0, 0), 0);
	test_str_eq(a.p2, "/else/where");
	test_int_eq(th_sys(TAWC_SYS_mknodat, AT_FDCWD, "/mnt/r/n", S_IFREG | 0644, 0, 0, 0), 0);
	test_int_eq(th_sys(TAWC_SYS_mknodat, AT_FDCWD, "/mnt/r/p", S_IFIFO | 0644, 0, 0, 0), TAWC_EPERM);

	/* Between here and there programs copy. */
	test_int_eq(th_sys(TAWC_SYS_renameat, AT_FDCWD, "/etc/probe", AT_FDCWD, "/mnt/r/x", 0, 0), TAWC_EXDEV);
	test_int_eq(th_sys(TAWC_SYS_renameat, AT_FDCWD, "/mnt/r/n", AT_FDCWD, "/etc/x", 0, 0), TAWC_EXDEV);
	test_int_eq(th_sys(TAWC_SYS_linkat, AT_FDCWD, "/etc/probe", AT_FDCWD, "/mnt/r/x", 0, 0), TAWC_EXDEV);
	test_int_eq(th_sys(TAWC_SYS_linkat, AT_FDCWD, "/mnt/r/n", AT_FDCWD, "/mnt/r/x", 0, 0), TAWC_EPERM);

	/* By name and through an open file. */
	test_int_eq(th_sys(TAWC_SYS_fchmodat, AT_FDCWD, "/mnt/r/n", 0600, 0, 0, 0), 0);
	test_int_eq(a.last.op, TAWC_ROP_CHMOD);
	struct timespec ts[2] = { { 11, 1 }, { 22, 2 } };
	test_int_eq(th_sys(TAWC_SYS_utimensat, AT_FDCWD, "/mnt/r/n", ts, 0, 0, 0), 0);
	test_true(a.last.op == TAWC_ROP_UTIMES && a.last.a == 11 && a.last.c == 22 && a.last.d == 2);
	test_int_eq(th_sys(TAWC_SYS_fchownat, AT_FDCWD, "/mnt/r/n", 5, 5, 0, 0), 0);
	long fd = th_sys(TAWC_SYS_openat, AT_FDCWD, "/mnt/r/n", O_RDWR, 0, 0, 0);
	test_true(fd >= 0);
	a.p1[0] = 0;
	test_int_eq(th_sys(TAWC_SYS_fchmod, fd, 0640, 0, 0, 0, 0), 0);
	test_true(a.last.op == TAWC_ROP_CHMOD && a.last.a == 0640);
	test_str_eq(a.p1, "n");
	test_int_eq(th_sys(TAWC_SYS_utimensat, fd, 0, ts, 0, 0, 0), 0);
	test_true(a.last.op == TAWC_ROP_UTIMES && a.last.a == 11);
	close((int)fd);
	fd = th_sys(TAWC_SYS_openat, AT_FDCWD, "/etc/probe", O_RDWR, 0, 0, 0);
	int n = a.asked[TAWC_ROP_CHMOD];
	test_int_eq(th_sys(TAWC_SYS_fchmod, fd, 0640, 0, 0, 0, 0), 0);
	test_int_eq(a.asked[TAWC_ROP_CHMOD], n);
	close((int)fd);
	test_int_eq(th_sys(TAWC_SYS_truncate, "/mnt/r/n", 7, 0, 0, 0, 0), 0);

	/* What there is no way to keep over there. */
	test_int_eq(th_sys(TAWC_SYS_setxattr, "/mnt/r/n", "user.a", "b", 1, 0, 0), TAWC_EOPNOTSUPP);
	test_int_eq(th_sys(TAWC_SYS_openat, AT_FDCWD, "/mnt/r", O_TMPFILE | O_RDWR, 0600, 0, 0), TAWC_EOPNOTSUPP);
	struct sockaddr_un sa = { .sun_family = AF_UNIX, .sun_path = "/mnt/r/s" };
	int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
	test_int_eq(th_sys(TAWC_SYS_bind, s, &sa, sizeof sa, 0, 0, 0), TAWC_EPERM);
	close(s);

	remote_app_stop(&a);
	th_teardown(&v);
}

static void make_hollow(TestCtx *test_ctx)
{
	char p[4500];
	snprintf(p, sizeof p, "%s/hollow", g_src);
	int fd = open(p, O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
	test_int_eq(ftruncate(fd, 8), 0);
	struct timespec ts[2] = { { 5, TAWC_REMOTE_HOLLOW_NS }, { 6, 0 } };
	test_int_eq(futimens(fd, ts), 0);
	close(fd);
}

static void has_contents(TestCtx *test_ctx, long fd)
{
	char b[16] = { 0 };
	test_true(fd >= 0);
	test_int_eq(read((int)fd, b, sizeof b), 8);
	test_str_eq(b, "contents");
	close((int)fd);
}

/* Zeros in the place of contents reach no program. */
test(remote_hollow)
{
	th_view v;
	th_setup(&v, "remote-hol");
	remote_bind(test_ctx, &v, "/mnt/r", 0);
	test_int_eq(tawcroot_path_add_bind("/proc", "/proc", 0), 0);
	struct remote_app a = { .delay_ms = 1, .fills = 2 };
	test_true(remote_app_start(&a, g_src));

	make_hollow(test_ctx);
	has_contents(test_ctx, th_sys(TAWC_SYS_openat, AT_FDCWD, "/mnt/r/hollow", O_RDONLY, 0, 0, 0));
	test_int_eq(a.asked[TAWC_ROP_OPEN], 3);
	test_int_eq(a.last.c, 2);
	/* A program to run. */
	make_hollow(test_ctx);
	a.fills = 0;
	long xfd;
	while ((xfd = tawcroot_open_in_view("/mnt/r/hollow")) == TAWC_REMOTE_WAIT) usleep(1000);
	has_contents(test_ctx, xfd);

	/* It doesn't come. */
	a.fills = 9;
	make_hollow(test_ctx);
	test_int_eq(th_sys(TAWC_SYS_openat, AT_FDCWD, "/mnt/r/hollow", O_RDWR, 0, 0, 0), TAWC_EIO);
	/* Nobody wants it. */
	int n = a.asked[TAWC_ROP_OPEN];
	long pfd = th_sys(TAWC_SYS_openat, AT_FDCWD, "/mnt/r/hollow", O_PATH, 0, 0, 0);
	test_true(pfd >= 0);
	test_int_eq(a.asked[TAWC_ROP_OPEN], n + 1);

	/* By the name of an open file. */
	a.fills = 0;
	char p[64];
	snprintf(p, sizeof p, "/proc/self/fd/%ld", pfd);
	has_contents(test_ctx, th_sys(TAWC_SYS_openat, AT_FDCWD, p, O_RDONLY, 0, 0, 0));
	test_str_eq(a.p1, "hollow");
	n = a.asked[TAWC_ROP_OPEN];
	long fd = th_sys(TAWC_SYS_openat, AT_FDCWD, p, O_WRONLY | O_TRUNC, 0, 0, 0);
	test_true(fd >= 0);
	test_int_eq(a.asked[TAWC_ROP_OPEN], n + 1);
	test_int_eq(a.last.a & (O_ACCMODE | O_TRUNC), (O_WRONLY | O_TRUNC));
	close((int)fd);
	close((int)pfd);
	/* Files of anywhere else aren't asked about. */
	fd = th_sys(TAWC_SYS_openat, AT_FDCWD, "/etc/probe", O_RDONLY, 0, 0, 0);
	snprintf(p, sizeof p, "/proc/self/fd/%ld", fd);
	long again = th_sys(TAWC_SYS_openat, AT_FDCWD, p, O_RDWR, 0, 0, 0);
	test_true(again >= 0);
	test_int_eq(a.asked[TAWC_ROP_OPEN], n + 1);
	close((int)again);
	close((int)fd);

	remote_app_stop(&a);
	th_teardown(&v);
}

test(remote_read_only)
{
	th_view v;
	th_setup(&v, "remote-ro");
	remote_bind(test_ctx, &v, "/mnt/r", 1);
	struct remote_app a = { 0 };
	test_true(remote_app_start(&a, g_src));
	test_int_eq(th_sys(TAWC_SYS_mkdirat, AT_FDCWD, "/mnt/r/d", 0750, 0, 0, 0), TAWC_EROFS);
	test_int_eq(th_sys(TAWC_SYS_unlinkat, AT_FDCWD, "/mnt/r/probe.txt", 0, 0, 0, 0), TAWC_EROFS);
	test_int_eq(th_sys(TAWC_SYS_openat, AT_FDCWD, "/mnt/r/probe.txt", O_RDWR, 0, 0, 0), TAWC_EROFS);
	test_int_eq(a.asked[TAWC_ROP_UNLINK] + a.asked[TAWC_ROP_MKDIR] + a.asked[TAWC_ROP_OPEN], 0);
	struct statfs f;
	test_int_eq(th_sys(TAWC_SYS_statfs, "/mnt/r", &f, 0, 0, 0, 0), 0);
	test_true(f.f_flags & 1);
	remote_app_stop(&a);
	th_teardown(&v);
}

test(remote_mount_table)
{
	th_view v;
	th_setup(&v, "remote-mnt");
	remote_bind(test_ctx, &v, "/mnt/my files", 0);
	static const char *const T[] = { "/proc/self/mountinfo", "/proc/self/mounts" };
	static const char *const WANT[] = { " - fuse.sshfs ssh:/mnt/my\\040files rw\n",
					    "ssh:/mnt/my\\040files /mnt/my\\040files fuse.sshfs rw," };
	test_int_eq(tawcroot_path_add_bind("/proc", "/proc", 0), 0);
	for (int i = 0; i < 2; i++) {
		long fd = th_sys(TAWC_SYS_openat, AT_FDCWD, T[i], O_RDONLY, 0, 0, 0);
		test_true(fd >= 0);
		static char b[65536];
		ssize_t n = read((int)fd, b, sizeof b - 1);
		test_true(n > 0);
		b[n] = 0;
		test_nonnull(strstr(b, WANT[i]));
		if (i == 0) {
			char want[64];
			snprintf(want, sizeof want, " 0:%u /folder /mnt/my\\040files rw,", tawcroot_binds[0].remote);
			test_nonnull(strstr(b, want));
		}
		close((int)fd);
	}
	th_teardown(&v);
}
