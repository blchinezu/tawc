/* The fds an exec hands to the next tawcroot image (fdtab.h): that they
 * are used, and that everything still works when they can't be.
 *
 * The first half drives `--exec-child` with a hand-built exec_state. A
 * low RLIMIT_NOFILE is the probe: no fd >= 1000 can be opened under it,
 * so a run only gets through with the fds it was handed. The second half
 * is real guests under `tawcroot -r`. */

#include <cleat/test.h>

#include <dirent.h>
#include <fcntl.h>
#include <limits.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

#include "exec_state.h"
#include "fdtab.h"
#include "../unit/exec_state_write.h"
#include "rootfs_helpers.h"

#ifndef TAWCROOT_TEST_TMPDIR
# define TAWCROOT_TEST_TMPDIR "/tmp"
#endif

#define ROOT   TAWCROOT_TEST_TMPDIR "/tawcroot-handover-root"
#define BIND   TAWCROOT_TEST_TMPDIR "/tawcroot-handover-bind"
#define BIND2  TAWCROOT_TEST_TMPDIR "/tawcroot-handover-bind2"
#define STORE  TAWCROOT_TEST_TMPDIR "/tawcroot-handover-store"

/* Canonical, as the exec handler writes them. */
static char g_root[PATH_MAX], g_bind[PATH_MAX], g_store_dir[PATH_MAX];

static void setup(TestCtx *test_ctx)
{
	static const char *const bins[] = {
		TAWCROOT_STATIC_HIGH_FDS_BIN,
		TAWCROOT_STATIC_EXIT42_BIN,
		TAWCROOT_STATIC_FORK_EXEC_ARGV1_BIN,
		TAWCROOT_STATIC_CHROOT_EXEC_ARGV12_BIN, NULL,
	};
	rh_rmrf(ROOT);
	rh_rmrf(BIND);
	rh_rmrf(BIND2);
	rh_rmrf(STORE);
	test_true(rh_build_rootfs(ROOT, bins));
	test_true(rh_mkdir_p(BIND, 0755));
	test_true(rh_mkdir_p(BIND2, 0755));
	test_true(rh_write_text(ROOT "/etc/in-root", "r"));
	test_true(rh_write_text(BIND "/in-bind", "b"));
	test_true(rh_write_text(BIND2 "/in-bind2", "b"));
	test_nonnull(realpath(ROOT, g_root));
	test_nonnull(realpath(BIND, g_bind));
	snprintf(g_store_dir, sizeof g_store_dir, "%.*s/tawcroot-handover-store",
		 (int)(strrchr(g_root, '/') - g_root), g_root);
}

static void teardown(void)
{
	rh_rmrf(ROOT);
	rh_rmrf(BIND);
	rh_rmrf(BIND2);
	rh_rmrf(STORE);
}

/* `path` as an inheritable reserved fd. */
static int high_fd(const char *path)
{
	int fd = open(path, O_PATH | O_DIRECTORY | O_CLOEXEC);
	if (fd < 0) return -1;
	int high = fcntl(fd, F_DUPFD, TAWCROOT_RESERVED_FD_BASE);
	close(fd);
	return high;
}

/* Run static_high_fds, given `fds`, in the view ROOT + BIND at /b and
 * with the store at `store`; under a low fd limit if `low`. Nothing
 * installs the filter here, so it reports the fds as they are: into
 * `out`, one path per line. 0, or tawcroot's exit code (9x: the view
 * couldn't be set up). */
static int run_child(const tawcroot_exec_fds *fds, const char *store, int low,
		     char *out, size_t cap)
{
	const char *guest = "/bin/static_high_fds";
	const char *argv[] = { guest, NULL };
	const char *envp[] = { NULL };
	const char *src[] = { g_bind }, *dst[] = { "/b" };
	const unsigned char ro[] = { 0 };
	int mfd = (int)syscall(SYS_memfd_create, "state", 0);
	int cfd = (int)syscall(SYS_memfd_create, "out", 0);
	tawcroot_exec_state_extras ex = {
		.exec_fd = open(ROOT "/bin/static_high_fds", O_RDONLY),
		.rootfs_host = g_root, .store_host = store,
		.n_binds = 1, .bind_src = src, .bind_dst = dst, .bind_ro = ro,
		.ipc_fd = -1, .fds = fds,
	};
	size_t need = tawcroot_exec_state_estimate_bytes(guest, 1, argv, envp,
							 &ex);
	uint8_t *buf = malloc(need);
	long w = tawcroot_exec_state_write(buf, need, guest, 1, argv, envp, &ex);
	int rv = -1, st;
	out[0] = 0;
	if (mfd < 0 || cfd < 0 || ex.exec_fd < 0 || w < 0 ||
	    write(mfd, buf, (size_t)w) != w)
		goto done;
	pid_t pid = fork();
	if (pid == 0) {
		dup2(cfd, 1);
		if (low) {
			struct rlimit rl = { 64, 64 };
			setrlimit(RLIMIT_NOFILE, &rl);
		}
		char fdstr[16];
		snprintf(fdstr, sizeof fdstr, "%d", mfd);
		execl(TAWCROOT_PROD_BIN, "tawcroot", "--exec-child", fdstr,
		      (char *)NULL);
		_exit(127);
	}
	if (pid > 0 && waitpid(pid, &st, 0) == pid)
		rv = WIFEXITED(st) ? WEXITSTATUS(st) : -WTERMSIG(st);
	ssize_t n = pread(cfd, out, cap - 1, 0);
	out[n > 0 ? n : 0] = 0;
done:
	free(buf);
	if (ex.exec_fd >= 0) close(ex.exec_fd);
	if (cfd >= 0) close(cfd);
	if (mfd >= 0) close(mfd);
	return rv;
}

/* Is `out` exactly the root, the bind and, with `store`, its four
 * directories, whatever the order? */
static bool is_view(const char *out, const char *store)
{
	static const char *const sub[] = { "", "/link", "/work", "/tmp" };
	static char padded[16384], want[PATH_MAX + 16];
	snprintf(padded, sizeof padded, "\n%s", out);
	int lines = 0, n = store ? 6 : 2;
	for (const char *p = out; *p; p++) lines += *p == '\n';
	bool ok = lines == n;
	for (int i = 0; i < n; i++) {
		snprintf(want, sizeof want, "\n%s%s\n",
			 i == 0 ? g_root : i == 1 ? g_bind : store,
			 i < 2 ? "" : sub[i - 2]);
		if (!strstr(padded, want)) ok = false;
	}
	if (!ok) printf("    fds of the view:\n%s", out);
	return ok;
}

static void drop_fds(const tawcroot_exec_fds *f)
{
	if (f->rootfs >= 0) close(f->rootfs);
	if (f->bind[0] >= 0) close(f->bind[0]);
	for (int i = 0; i < TAWCROOT_EXEC_STORE_FDS; i++)
		if (f->store[i] >= 0) close(f->store[i]);
}

static char g_out[8192];

test(handover_fds_are_used)
{
	setup(test_ctx);
	tawcroot_exec_fds f;
	tawcroot_exec_fds_init(&f);
	/* The probe itself: nothing handed over, nothing can be opened. */
	test_int_eq(run_child(&f, NULL, 1, g_out, sizeof g_out), 91);

	f.rootfs = high_fd(ROOT);
	f.bind[0] = high_fd(BIND);
	test_true(f.rootfs >= TAWCROOT_RESERVED_FD_BASE);
	test_true(f.bind[0] >= TAWCROOT_RESERVED_FD_BASE);
	test_int_eq(run_child(&f, NULL, 1, g_out, sizeof g_out), 0);
	test_true(is_view(g_out, NULL));
	drop_fds(&f);
	teardown();
}

/* Each way an entry can be wrong: the view must come out right anyway,
 * without what was inherited in vain. */
test(handover_falls_back_to_paths)
{
	setup(test_ctx);
	enum { NONE, SWAPPED, CLOSED, LOW_FD, A_FILE, NOSTAT, N_CASES };
	for (int c = 0; c < N_CASES; c++) {
		tawcroot_exec_fds f;
		tawcroot_exec_fds_init(&f);
		int extra = -1;
		switch (c) {
		case SWAPPED:
			f.rootfs = high_fd(BIND);
			f.bind[0] = high_fd(ROOT);
			break;
		case CLOSED:
			f.rootfs = 1900;
			f.bind[0] = 1901;
			break;
		case LOW_FD:
			/* The guest's own fds, however they look. */
			extra = open(ROOT, O_PATH | O_DIRECTORY);
			f.rootfs = extra;
			f.bind[0] = 0;
			break;
		case A_FILE:
			extra = open(ROOT "/etc/in-root", O_RDONLY);
			f.rootfs = fcntl(extra, F_DUPFD, 1000);
			break;
		case NOSTAT:
			f.rootfs = f.bind[0] = TAWCROOT_FD_NOSTAT;
			break;
		}
		int rv = run_child(&f, NULL, 0, g_out, sizeof g_out);
		bool ok = is_view(g_out, NULL);
		if (rv || !ok) printf("    case %d: %d\n", c, rv);
		test_int_eq(rv, 0);
		test_true(ok);
		if (c != CLOSED && c != LOW_FD) drop_fds(&f);
		if (extra >= 0) close(extra);
	}
	teardown();
}

/* A block of another version: its fds mean nothing to this reader, so it
 * can't close them either, but it takes none of them. */
test(handover_unknown_version_is_ignored)
{
	setup(test_ctx);
	tawcroot_exec_fds f;
	tawcroot_exec_fds_init(&f);
	f.rootfs = high_fd(ROOT);
	f.bind[0] = high_fd(BIND);
	f.version = TAWCROOT_EXEC_FDS_VERSION + 1;
	test_int_eq(run_child(&f, NULL, 1, g_out, sizeof g_out), 91);
	test_int_eq(run_child(&f, NULL, 0, g_out, sizeof g_out), 0);
	drop_fds(&f);
	teardown();
}

/* A bind's directory replaced while programs run (an app update does
 * that to the shared libraries): the next exec has the new one. */
test(handover_replaced_directory_is_reopened)
{
	setup(test_ctx);
	tawcroot_exec_fds f;
	tawcroot_exec_fds_init(&f);
	f.rootfs = high_fd(ROOT);
	f.bind[0] = high_fd(BIND);
	rh_rmrf(BIND);
	test_int_eq(rename(BIND2, BIND), 0);
	/* The old one would show as "... (deleted)". */
	test_int_eq(run_child(&f, NULL, 0, g_out, sizeof g_out), 0);
	test_true(is_view(g_out, NULL));
	/* Gone for good: the same failure as without the fd. */
	rh_rmrf(BIND);
	int with = run_child(&f, NULL, 0, g_out, sizeof g_out);
	drop_fds(&f);
	tawcroot_exec_fds_init(&f);
	test_int_eq(run_child(&f, NULL, 0, g_out, sizeof g_out), with);
	test_true(with != 0);
	teardown();
}

/* The store is taken over whole or opened by path, which makes a
 * missing work/ again. */
test(handover_store_falls_back_whole)
{
	setup(test_ctx);
	static const char *const sub[] = { "", "/link", "/work", "/tmp" };
	char p[PATH_MAX + 8], version[PATH_MAX + 16];
	snprintf(version, sizeof version, "%s/version", g_store_dir);
	tawcroot_exec_fds f;
	tawcroot_exec_fds_init(&f);
	for (int i = 0; i < 4; i++) {
		snprintf(p, sizeof p, "%s%s", g_store_dir, sub[i]);
		test_true(rh_mkdir_p(p, 0700));
		f.store[i] = high_fd(p);
	}
	f.rootfs = high_fd(ROOT);
	f.bind[0] = high_fd(BIND);
	test_int_eq(run_child(&f, g_store_dir, 1, g_out, sizeof g_out), 0);
	test_true(is_view(g_out, g_store_dir));
	/* Opening it by path stamps a version; this didn't. */
	test_int_eq(access(version, F_OK), -1);

	snprintf(p, sizeof p, "%s/work", g_store_dir);
	test_int_eq(rmdir(p), 0);
	test_int_eq(run_child(&f, g_store_dir, 0, g_out, sizeof g_out), 0);
	test_true(is_view(g_out, g_store_dir));
	test_int_eq(access(p, F_OK), 0);
	test_int_eq(access(version, F_OK), 0);

	/* One fd missing: none is used. */
	close(f.store[2]);
	f.store[2] = TAWCROOT_FD_OPEN;
	test_int_eq(run_child(&f, g_store_dir, 0, g_out, sizeof g_out), 0);
	test_true(is_view(g_out, g_store_dir));
	drop_fds(&f);
	teardown();
}

/* chroot, then two execs: from the new root by path, then handed over. */
test(handover_after_chroot)
{
	setup(test_ctx);
	test_true(rh_mkdir_p(ROOT "/sub/bin", 0755));
	test_true(rh_copy_file(TAWCROOT_STATIC_FORK_EXEC_ARGV1_BIN,
			       ROOT "/sub/bin/again", 0755));
	test_true(rh_copy_file(TAWCROOT_STATIC_EXIT42_BIN,
			       BIND "/only-here", 0755));
	/* The bind inside the new root stays, the other one goes. */
	const char *keep[] = {
		"-r", ROOT, "-b", BIND ":/sub/b", "-b", BIND2 ":/x", "--",
		"/bin/static_chroot_exec_argv12", "/sub",
		"/bin/again", "/bin/again", "/b/only-here", NULL
	};
	test_int_eq(rh_run(TAWCROOT_PROD_BIN, keep), 42);
	const char *gone[] = {
		"-r", ROOT, "-b", BIND ":/x", "--",
		"/bin/static_chroot_exec_argv12", "/sub",
		"/bin/again", "/bin/again", "/x/only-here", NULL
	};
	test_int_eq(rh_run(TAWCROOT_PROD_BIN, gone), 90 + 2 /* ENOENT */);
	teardown();
}

#if !defined(__ANDROID__)
static int run_guest(const char *mode)
{
	const char *args[] = { "-r", "/", "--", TAWCROOT_DYNAMIC_EXEC_HANDOVER_BIN,
			       mode, "3", NULL };
	return rh_run(TAWCROOT_PROD_BIN, args);
}
#endif

/* Host-only: `-r /` gives a guest with a libc. */
test(handover_guest_chains)
{
#if defined(__ANDROID__)
	printf("    skipping (host-only: -r / with host binaries)\n");
#else
	test_int_eq(run_guest("nest"), 42);
	test_int_eq(run_guest("low"), 42);
	test_int_eq(run_guest("closefrom"), 42);
	test_int_eq(run_guest("mixed"), 42);
#endif
}

#if !defined(__ANDROID__)
/* The open fds of `tawcroot -r / -b BIND:/b -- fixture nest N pause`
 * once it waits, as "fd target" lines; -1 if it never did. */
static int fds_after(const char *n, char *out, size_t cap)
{
	int in[2], ready[2];
	if (pipe2(in, O_CLOEXEC) || pipe2(ready, O_CLOEXEC)) return -1;
	pid_t pid = fork();
	if (pid == 0) {
		dup2(in[0], 0);
		dup2(ready[1], 1);
		execl(TAWCROOT_PROD_BIN, "tawcroot", "-r", "/", "-b", BIND ":/b",
		      "--", TAWCROOT_DYNAMIC_EXEC_HANDOVER_BIN, "nest", n,
		      "pause", (char *)NULL);
		_exit(127);
	}
	close(in[0]);
	close(ready[1]);
	char b[8];
	int count = -1;
	size_t len = 0;
	out[0] = 0;
	if (pid > 0 && read(ready[0], b, sizeof b) == 5) {
		char dir[64], p[128], t[PATH_MAX];
		snprintf(dir, sizeof dir, "/proc/%d/fd", (int)pid);
		count = 0;
		for (int fd = 0; fd < 1200; fd++) {
			snprintf(p, sizeof p, "%s/%d", dir, fd);
			ssize_t k = readlink(p, t, sizeof t - 1);
			if (k < 0) continue;
			t[k] = 0;
			/* The pipes differ from run to run. */
			if (!strncmp(t, "pipe:", 5)) t[5] = 0;
			len += (size_t)snprintf(out + len, cap - len, "%d %s\n",
						fd, t);
			count++;
		}
	}
	close(in[1]);
	close(ready[0]);
	if (pid > 0) waitpid(pid, NULL, 0);
	return count;
}
#endif

/* Nothing piles up along a chain, and nothing goes missing. */
test(handover_same_fds_after_many_execs)
{
#if defined(__ANDROID__)
	printf("    skipping (host-only: -r / with host binaries)\n");
#else
	setup(test_ctx);
	static char one[8192], many[8192];
	int n1 = fds_after("1", one, sizeof one);
	int n9 = fds_after("9", many, sizeof many);
	test_true(n1 >= 5);  /* 0..2, the root and the bind */
	test_int_eq(n9, n1);
	test_str_eq(many, one);
	teardown();
#endif
}
