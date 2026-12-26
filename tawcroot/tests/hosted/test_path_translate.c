/* tawcroot_path_translate against a real tmpdir rootfs: `..`, bind
 * routing, the well-known-symlink memo, the symlink resolver, trailing
 * slashes and the central RO check, as tables of
 * (path, mode, intent) → (err, base, suffix, ro). */

#include <cleat/test.h>

#include <fcntl.h>
#include <linux/stat.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "hosted.h"
#include "../integration/rootfs_helpers.h"

#include "errno_neg.h"
#include "path.h"
#include "syscalls_fs.h"
#include "sysnr.h"

#define F TAWCROOT_PATH_FOLLOW
#define N TAWCROOT_PATH_NOFOLLOW
#define C TAWCROOT_PATH_PARENT_CREATE
#define D TAWCROOT_PATH_PARENT_REMOVE
#define R TAWCROOT_PATH_INTENT_READ
#define W TAWCROOT_PATH_INTENT_WRITE

/* `base`: -1 the rootfs, k >= 0 bind k. */
struct row {
	const char *path;
	tawcroot_path_mode mode;
	tawcroot_path_intent intent;
	long err;
	int base;
	const char *suffix;
	int ro;
};

static void check_rows(TestCtx *test_ctx, const struct row *T, size_t n)
{
	for (size_t i = 0; i < n; i++) {
		char out[4096];
		tawcroot_path_result r = tawcroot_path_translate(
			T[i].path, out, sizeof out, T[i].mode, T[i].intent);
		if (r.err != T[i].err)
			printf("    row %zu: \"%s\"\n", i, T[i].path);
		test_int_eq(r.err, T[i].err);
		if (T[i].err) continue;
		int want_fd = T[i].base < 0 ? tawcroot_rootfs_fd
					    : tawcroot_binds[T[i].base].src_fd;
		if (r.base_fd != want_fd || strcmp(out, T[i].suffix) != 0)
			printf("    row %zu: \"%s\"\n", i, T[i].path);
		test_int_eq(r.base_fd, want_fd);
		test_str_eq(out, T[i].suffix);
		test_int_eq(r.ro, T[i].ro);
	}
}
#define CHECK(T) check_rows(test_ctx, (T), sizeof (T) / sizeof (T)[0])

static void mklink(TestCtx *test_ctx, th_view *v, const char *target,
		   const char *guest)
{
	char p[4300];
	snprintf(p, sizeof p, "%s/%s", v->root, guest);
	test_int_eq(symlink(target, p), 0);
}

static void mkdirs(TestCtx *test_ctx, th_view *v, const char *guest)
{
	char p[4300];
	snprintf(p, sizeof p, "%s/%s", v->root, guest);
	test_true(rh_mkdir_p(p, 0755));
}

test(translate_table)
{
	th_view v;
	th_setup(&v, "xlate");
	th_add_bind(&v, "/sys0");          /* 0 */
	th_add_bind(&v, "/sys0/lib/fw");   /* 1 */
	th_add_bind_ro(&v, "/ro");         /* 2 */
	th_add_bind_ro(&v, "/opt");        /* 3 */
	th_add_bind(&v, "/opt/rw");        /* 4 */
	th_add_bind(&v, "/procb");         /* 5 */
	th_add_bind(&v, "/etc/passwd");    /* 6 */

	mkdirs(test_ctx, &v, "a/b");
	mkdirs(test_ctx, &v, "var");
	mkdirs(test_ctx, &v, "usr/bin");
	mklink(test_ctx, &v, "/etc/passwd", "etc/host-secret");
	mklink(test_ctx, &v, "/etc/probe", "etc/secret2");
	mklink(test_ctx, &v, "/../../host-secret", "etc/sneaky");
	mklink(test_ctx, &v, "sub", "etc/rel");
	mklink(test_ctx, &v, "/ro/probe.txt", "etc/lnk-ro");
	mklink(test_ctx, &v, "/var/target", "etc/lnk-var");
	mklink(test_ctx, &v, "chain2", "chain1");
	mklink(test_ctx, &v, "chain3", "chain2");
	mklink(test_ctx, &v, "etc/probe", "chain3");
	mklink(test_ctx, &v, "loop", "loop");
	mklink(test_ctx, &v, "real", "lnk");
	mklink(test_ctx, &v, "../somewhere", "usr/lib/leaf");
	mklink(test_ctx, &v, "target", "leafsym");
	mklink(test_ctx, &v, "../d", "a/b/c");
	mklink(test_ctx, &v, "/usr/bin", "bin");
	mklink(test_ctx, &v, "bin", "usr/sbin");
	mklink(test_ctx, &v, "../run", "var/run");
	mklink(test_ctx, &v, "/proc", "procesc");
	/* c40 -> etc/probe, c39 -> c40, ...: /c1 is 40 links (the kernel
	 * limit), /c0 is 41. */
	for (int i = 0; i <= 40; i++) {
		char name[8], tgt[8];
		snprintf(name, sizeof name, "c%d", i);
		snprintf(tgt, sizeof tgt, "c%d", i + 1);
		mklink(test_ctx, &v, i == 40 ? "etc/probe" : tgt, name);
	}
	tawcroot_path_memo_init();

	static const struct row T[] = {
		{ "/etc/probe",             F, R, 0, -1, "etc/probe", 0 },
		{ "",                       F, R, TAWC_ENOENT, 0, 0, 0 },
		{ "/usr/../../../etc/probe", F, R, 0, -1, "etc/probe", 0 },
		/* Binds: exact, prefix, component boundary, longest. */
		{ "/sys0",                  F, R, 0, 0, "", 0 },
		{ "/sys0/lib/foo",          F, R, 0, 0, "lib/foo", 0 },
		{ "/sys0_ext/foo",          F, R, 0, -1, "sys0_ext/foo", 0 },
		{ "/sys0/lib/fw/blob",      F, R, 0, 1, "blob", 0 },
		/* Resolver: absolute targets clamp at the rootfs root and
		 * the final route still sees binds. */
		{ "/etc/host-secret",       F, R, 0, 6, "", 0 },
		{ "/etc/secret2",           F, R, 0, -1, "etc/probe", 0 },
		{ "/etc/sneaky",            F, R, 0, -1, "host-secret", 0 },
		{ "/etc/rel/x",             F, R, 0, -1, "etc/sub/x", 0 },
		{ "/a/b/c/leaf",            F, R, 0, -1, "a/d/leaf", 0 },
		{ "/chain1",                F, R, 0, -1, "etc/probe", 0 },
		{ "/c1",                    F, R, 0, -1, "etc/probe", 0 },
		{ "/c0",                    F, R, TAWC_ELOOP, 0, 0, 0 },
		{ "/loop",                  F, R, TAWC_ELOOP, 0, 0, 0 },
		{ "/missing/file",          F, R, 0, -1, "missing/file", 0 },
		{ "/leafsym",               F, R, 0, -1, "target", 0 },
		{ "/lib/leaf",              N, R, 0, -1, "usr/lib/leaf", 0 },
		{ "/lib/newfile",           C, R, 0, -1, "usr/lib/newfile", 0 },
		/* Well-known links (memoized): the sole component is the
		 * link itself under NOFOLLOW. */
		{ "/lib",                   N, R, 0, -1, "lib", 0 },
		{ "/lib",                   F, R, 0, -1, "usr/lib", 0 },
		{ "/lib/foo",               N, R, 0, -1, "usr/lib/foo", 0 },
		{ "/bin/sh",                F, R, 0, -1, "usr/bin/sh", 0 },
		{ "/usr/sbin/pacman",       F, R, 0, -1, "usr/bin/pacman", 0 },
		{ "/var/run/dbus",          F, R, 0, -1, "run/dbus", 0 },
		/* Trailing '/' and '/.' force a directory lookup that
		 * follows the leaf, except for the PARENT modes. */
		{ "/etc/probe/",            F, R, 0, -1, "etc/probe/", 0 },
		{ "/etc/probe//.//",        F, R, 0, -1, "etc/probe/", 0 },
		{ "/lnk/",                  N, R, 0, -1, "real/", 0 },
		{ "/lnk/.",                 N, R, 0, -1, "real/", 0 },
		{ "/lnk",                   N, R, 0, -1, "lnk", 0 },
		{ "/lnk/",                  D, R, 0, -1, "lnk/", 0 },
		{ "/lnk/",                  C, R, 0, -1, "lnk/", 0 },
		{ "/lib/",                  N, R, 0, -1, "usr/lib/", 0 },
		/* The forced leaf follow stays clamped (host /proc exists). */
		{ "/procesc/",              N, R, 0, -1, "proc/", 0 },
		{ "/procb/self/",           N, R, 0, 5, "self/", 0 },
		{ "/procb/",                N, R, 0, 5, "", 0 },
		{ "/",                      N, R, 0, -1, "", 0 },
		{ "//",                     N, R, 0, -1, "", 0 },
		{ "/.",                     N, R, 0, -1, "", 0 },
		{ "/etc/name.",             N, R, 0, -1, "etc/name.", 0 },
		{ "/etc/...",               N, R, 0, -1, "etc/...", 0 },
		/* Read-only binds: the final route decides; the PARENT modes
		 * are writes whatever the declared intent. */
		{ "/ro/probe.txt",          F, W, TAWC_EROFS, 0, 0, 0 },
		/* ...but a missing write target is ENOENT, as on a real RO fs. */
		{ "/ro/file",               F, W, TAWC_ENOENT, 0, 0, 0 },
		{ "/ro/file",               F, R, 0, 2, "file", 1 },
		{ "/ro/newdir",             C, R, TAWC_EROFS, 0, 0, 0 },
		{ "/ro/file",               D, R, TAWC_EROFS, 0, 0, 0 },
		{ "/opt/rw/x",              F, W, 0, 4, "x", 0 },
		{ "/opt/probe.txt",         F, W, TAWC_EROFS, 0, 0, 0 },
		{ "/etc/lnk-ro",            F, W, TAWC_EROFS, 0, 0, 0 },
		{ "/etc/lnk-var",           F, W, 0, -1, "var/target", 0 },
		{ "/sys0/x",                F, W, 0, 0, "x", 0 },
	};
	CHECK(T);

	/* Relative paths resolve through the kernel cwd. */
	char cwd[4300];
	snprintf(cwd, sizeof cwd, "%s/etc", v.root);
	test_int_eq(chdir(cwd), 0);
	static const struct row REL[] = {
		{ "probe",                  F, R, 0, -1, "etc/probe", 0 },
		{ "sub/",                   N, R, 0, -1, "etc/sub/", 0 },
		{ "../sys0/x",              F, R, 0, 0, "x", 0 },
	};
	CHECK(REL);
	/* A cwd outside the view names nothing. */
	test_int_eq(chdir("/"), 0);
	static const struct row OUT[] = {
		{ "x",                      F, R, TAWC_ENOENT, 0, 0, 0 },
	};
	CHECK(OUT);

	th_teardown(&v);
}

/* `..` pops what the path before it resolves to, not a name: gcc finds
 * libstdc++ through lib/gcc/<t>/<v>/../../../../include, lib being a
 * link to usr/lib. Final suffixes never hold a `..`. */
test(translate_dotdot)
{
	th_view v;
	th_setup(&v, "xlate-dotdot");      /* has lib -> usr/lib */
	const char *src = th_add_bind(&v, "/b/mnt");   /* 0 */
	char p[4300];
	snprintf(p, sizeof p, "%s/d/sub", src);
	test_true(rh_mkdir_p(p, 0755));
	snprintf(p, sizeof p, "%s/deep", src);
	test_int_eq(symlink("d/sub", p), 0);
	snprintf(p, sizeof p, "%s/out", src);
	test_int_eq(symlink("/usr", p), 0);
	snprintf(p, sizeof p, "%s/abs", src);
	char in[4300];
	snprintf(in, sizeof in, "%s/d/sub", src);
	test_int_eq(symlink(in, p), 0);
	src = th_add_bind_ro(&v, "/b/mnt/d/ro"); /* 1 */
	snprintf(p, sizeof p, "%s/in", src);
	test_int_eq(mkdir(p, 0755), 0);
	th_add_bind(&v, "/lib/under");     /* 2: dst below a link */

	mkdirs(test_ctx, &v, "b/mnt");
	mkdirs(test_ctx, &v, "x/y/z");
	mkdirs(test_ctx, &v, "usr/lib/gcc/t/v");
	mklink(test_ctx, &v, "y/z", "x/rel");
	mklink(test_ctx, &v, "/x/y/z", "abs");
	mklink(test_ctx, &v, "abs/../../rel/..", "viadots");
	mklink(test_ctx, &v, "missing", "dangling");
	mklink(test_ctx, &v, "etc/probe/.", "asdir");
	mklink(test_ctx, &v, "../x/loop/..", "x/loop");
	mklink(test_ctx, &v, "b/mnt/../../selfish", "selfish");

	static const struct row T[] = {
		{ "/lib/gcc/t/v/../../../../include", F, R, 0, -1, "usr/include", 0 },
		{ "/lib/..",            F, R, 0, -1, "usr", 0 },
		{ "/lib/..",            N, R, 0, -1, "usr", 0 },
		{ "/lib/../",           N, R, 0, -1, "usr/", 0 },
		{ "/x/rel/../f",        F, R, 0, -1, "x/y/f", 0 },
		{ "/x/rel/../../f",     C, R, 0, -1, "x/f", 0 },
		{ "/abs/../f",          D, R, 0, -1, "x/y/f", 0 },
		/* `..` in a target resolves the same way. */
		{ "/viadots/f",         F, R, 0, -1, "x/y/f", 0 },
		/* So does the directory rule of a leaf target's "/.". */
		{ "/asdir",             F, R, 0, -1, "etc/probe/", 0 },
		{ "/asdir",             N, R, 0, -1, "asdir", 0 },
		{ "/asdir/f",           F, R, TAWC_ENOTDIR, 0, 0, 0 },
		/* Clamped at the root, however it is reached. */
		{ "/abs/../../../../../etc/probe", F, R, 0, -1, "etc/probe", 0 },
		{ "/..//.././x/./y/..", F, R, 0, -1, "x", 0 },
		/* Only a directory has a `..`. */
		{ "/missing/../x",      F, R, TAWC_ENOENT, 0, 0, 0 },
		{ "/missing/..",        C, R, TAWC_ENOENT, 0, 0, 0 },
		{ "/dangling/../x",     F, R, TAWC_ENOENT, 0, 0, 0 },
		{ "/etc/probe/../probe", F, R, TAWC_ENOTDIR, 0, 0, 0 },
		{ "/x/loop/../y",       F, R, TAWC_ELOOP, 0, 0, 0 },
		{ "/selfish",           F, R, TAWC_ELOOP, 0, 0, 0 },
		/* Binds: in, out of and back into them. */
		{ "/x/../b/mnt/f",      F, R, 0, 0, "f", 0 },
		{ "/b/mnt/..",          F, R, 0, -1, "b", 0 },
		{ "/b/mnt/../../etc/probe", F, R, 0, -1, "etc/probe", 0 },
		{ "/b/mnt/d/../f",      F, R, 0, 0, "f", 0 },
		{ "/b/mnt/d/../f/",     N, R, 0, 0, "f/", 0 },
		{ "/b/mnt/deep/../f",   F, R, 0, 0, "d/f", 0 },
		{ "/b/mnt/abs/../f",    F, R, 0, 0, "d/f", 0 },
		{ "/b/mnt/deep/../../../f", F, R, 0, -1, "b/f", 0 },
		{ "/b/mnt/deep/../../../mnt/d/sub/../f", F, R, 0, 0, "d/f", 0 },
		{ "/b/mnt/nope/../f",   F, R, TAWC_ENOENT, 0, 0, 0 },
		{ "/b/mnt/probe.txt/../f", F, R, TAWC_ENOTDIR, 0, 0, 0 },
		/* A bind's link out of the view: no guest name to climb to. */
		{ "/b/mnt/out/../f",    F, R, TAWC_ENOENT, 0, 0, 0 },
		/* The final route decides RO, not the one before `..`. */
		{ "/b/mnt/deep/../ro/f", C, R, TAWC_EROFS, 0, 0, 0 },
		{ "/b/mnt/d/ro/../f",   C, R, 0, 0, "d/f", 0 },
		{ "/b/mnt/d/ro/../../../../etc/f", C, R, 0, -1, "etc/f", 0 },
		{ "/b/mnt/d/ro/in/../../f", C, R, 0, 0, "d/f", 0 },
		{ "/b/mnt/d/ro/in/../f", C, R, TAWC_EROFS, 0, 0, 0 },
		{ "/lib/under/f",       F, R, 0, 2, "f", 0 },
		{ "/x/../lib/under/f",  F, R, 0, 2, "f", 0 },
		{ "/lib/under/../../f", F, R, 0, -1, "usr/f", 0 },
	};
	CHECK(T);

	/* `..` still climbs out of a dirfd whose directory is gone. */
	mkdirs(test_ctx, &v, "x/gone");
	snprintf(p, sizeof p, "%s/x/gone", v.root);
	int gone = open(p, O_PATH | O_DIRECTORY | O_CLOEXEC);
	test_true(gone >= 0);
	test_int_eq(rmdir(p), 0);
	struct stat st, want;
	test_int_eq(th_sys(TAWC_SYS_fstatat, gone, ".././/../etc/probe", &st,
			   0, 0, 0), 0);
	snprintf(p, sizeof p, "%s/etc/probe", v.root);
	test_int_eq(stat(p, &want), 0);
	test_true(st.st_ino == want.st_ino && st.st_dev == want.st_dev);
	test_int_eq(close(gone), 0);

	/* ... and of a deleted cwd, where nothing else resolves. */
	mkdirs(test_ctx, &v, "x/gone");
	snprintf(p, sizeof p, "%s/x/gone", v.root);
	test_int_eq(chdir(p), 0);
	test_int_eq(rmdir(p), 0);
	static const struct row GONE[] = {
		{ "..",         F, R, 0, -1, "x", 0 },
		{ ".././/../etc/probe", F, R, 0, -1, "etc/probe", 0 },
		{ "../rel/../f", F, R, 0, -1, "x/y/f", 0 },
		{ "f",          F, R, TAWC_ENOENT, 0, 0, 0 },
	};
	CHECK(GONE);
	test_int_eq(chdir("/"), 0);

	th_teardown(&v);
}

/* No limit on depth below PATH_MAX, with and without `..`. */
test(translate_deep_path)
{
	enum { DEPTH = 700 };
	th_view v;
	th_setup(&v, "xlate-deep");
	char path[4096] = "", up[4096];
	size_t n = 0;
	for (int i = 0; i < DEPTH; i++) n += (size_t)sprintf(path + n, "/d");
	mkdirs(test_ctx, &v, path + 1);
	struct row T[] = {
		{ path, F, R, 0, -1, path + 1, 0 },
		{ up,   F, R, 0, -1, "etc/probe", 0 },
	};
	n = (size_t)sprintf(up, "%s", path);
	for (int i = 0; i < DEPTH; i++) n += (size_t)sprintf(up + n, "/..");
	sprintf(up + n, "/etc/probe");
	CHECK(T);
	th_teardown(&v);
}

/* A path too long once a /proc link is spliced in is an error, not the
 * link's target without the rest. */
test(translate_magic_link_overlong_join)
{
	th_view v;
	th_setup(&v, "xlate-overlong");
	test_int_eq(tawcroot_path_add_bind("/proc", "/proc", 0), 0);
	test_int_eq(chdir(v.root), 0);
	char path[4096] = "/proc/self/cwd/";
	size_t n = strlen(path);
	while (n < sizeof path - 1) {
		path[n] = n % 200 ? 'x' : '/';
		n++;
	}
	path[n] = 0;
	const struct row T[] = {
		{ path, F, R, TAWC_ENAMETOOLONG, 0, 0, 0 },
	};
	CHECK(T);
	test_int_eq(chdir("/"), 0);
	th_teardown(&v);
}

/* The rootfs's own entries under a bind dst are shadowed: a rootfs
 * symlink into the bind must not be steered by the mount point's old
 * contents. */
test(translate_symlink_into_bind_ignores_shadowed_rootfs)
{
	th_view v;
	th_setup(&v, "xlate-shadow");
	th_add_bind(&v, "/dev");
	mkdirs(test_ctx, &v, "dev");
	mklink(test_ctx, &v, "../etc/probe", "dev/x");
	mklink(test_ctx, &v, "/dev/x", "etc/foo");
	mklink(test_ctx, &v, "dev", "devlink");
	static const struct row T[] = {
		{ "/etc/foo",   F, R, 0, 0, "x", 0 },
		{ "/devlink/x", F, R, 0, 0, "x", 0 },
	};
	CHECK(T);
	th_teardown(&v);
}

test(translate_ro_root_view)
{
	th_view v;
	th_setup(&v, "xlate-roroot");
	th_add_bind(&v, "/opt/rw");
	tawcroot_root_ro = 1;
	static const struct row T[] = {
		{ "/etc/probe", F, W, TAWC_EROFS, 0, 0, 0 },
		{ "/etc/f",    F, R, 0, -1, "etc/f", 1 },
		{ "/opt/rw/x", F, W, 0, 0, "x", 0 },
	};
	CHECK(T);
	th_teardown(&v);
}

/* A bind on a well-known link's TARGET still owns paths spelled
 * through the link, and a bind on the link name beats the link. */
test(translate_binds_vs_well_known_links)
{
	th_view v;
	th_setup(&v, "xlate-memo-bind");
	th_add_bind_ro(&v, "/usr/lib");    /* 0; th_setup has lib -> usr/lib */
	static const struct row T[] = {
		{ "/lib/x", F, R, 0, 0, "x", 1 },
		{ "/lib/probe.txt", F, W, TAWC_EROFS, 0, 0, 0 },
	};
	CHECK(T);
	th_teardown(&v);

	th_setup(&v, "xlate-bind-memo");
	th_add_bind(&v, "/lib");           /* 0 */
	static const struct row U[] = {
		{ "/lib/libc.so.6", F, R, 0, 0, "libc.so.6", 0 },
		{ "/lib",           N, R, 0, 0, "", 0 },
	};
	CHECK(U);
	th_teardown(&v);
}

static int g_probes;
static bool count_probe_hook(long nr, const long args[6], long *ret)
{
	(void)args;
	(void)ret;
	if (nr == TAWC_SYS_readlinkat || nr == TAWC_SYS_fstatat) g_probes++;
	return false;
}

/* Calls per translation: after its first read the memo answers a
 * well-known link without a syscall, and a leaf's parent walked once
 * costs one from three levels on, however deep it is. */
test(translate_probe_counts)
{
	th_view v;
	th_setup(&v, "xlate-count");
	mklink(test_ctx, &v, "libfoo.so.1", "usr/lib/libfoo.so");
	mklink(test_ctx, &v, "libfoo.so.1.2", "usr/lib/libfoo.so.1");
	mkdirs(test_ctx, &v, "a/b");
	mkdirs(test_ctx, &v, "a/d/e/f/g/leaf");
	mklink(test_ctx, &v, "../d", "a/b/c");

	static const struct {
		const char *path;
		tawcroot_path_mode mode;
		int probes;
	} T[] = {
		{ "/etc/probe",            N, 1 },
		{ "/usr/lib/probe.so",     F, 3 },
		{ "/usr/lib/probe.so",     F, 3 },
		{ "/usr/lib/probe.so",     N, 2 },
		{ "/lib/probe.so",         F, 4 },   /* reads "lib" ... */
		{ "/lib/probe.so",         F, 3 },   /* ... only once */
		/* A leaf chain re-probes only the new leaf. */
		{ "/usr/lib/libfoo.so",    F, 5 },
		/* "../d" keeps "a/" walked; a parent that is a link costs
		 * one more: what is it, and where does it lead. */
		{ "/a/b/c/leaf",           F, 6 },
		{ "/a/d/e/f/g/leaf",       F, 6 },
		{ "/a/d/e/f/g/leaf",       F, 2 },   /* remembers a/.../g */
		{ "/a/d/e/f/g/leaf",       N, 1 },
		{ "/a/d/e/f/g/nope",       F, 2 },
		{ "/a/d/e/f/g/",           N, 5 },   /* its parent is new */
		{ "/a/d/e/f/g/",           N, 2 },
		/* One directory check per run of `..`, plus the names. */
		{ "/a/b/../../etc/probe",  F, 5 },
		{ "/lib/../lib/probe.so",  F, 5 },
	};
	tawcroot_test_raw_hook = count_probe_hook;
	for (size_t i = 0; i < sizeof T / sizeof T[0]; i++) {
		char out[4096];
		g_probes = 0;
		tawcroot_path_result r = tawcroot_path_translate(
			T[i].path, out, sizeof out, T[i].mode, R);
		test_int_eq(r.err, 0);
		if (g_probes != T[i].probes)
			printf("    row %zu: \"%s\"\n", i, T[i].path);
		test_int_eq(g_probes, T[i].probes);
	}
	tawcroot_test_raw_hook = NULL;
	th_teardown(&v);
}

/* A relative path costs its own components, not those of the cwd. */
test(translate_relative_probe_counts)
{
	th_view v;
	th_setup(&v, "xlate-rel");
	mkdirs(test_ctx, &v, "a/b/c/d/e");
	char p[4300], out[4096];
	snprintf(p, sizeof p, "%s/a/b/c/d", v.root);
	test_int_eq(chdir(p), 0);
	static const struct {
		const char *path;
		tawcroot_path_mode mode;
		int probes;
	} T[] = {
		{ "e", N, 0 }, { "e", F, 1 }, { "e/x", N, 1 },
		{ "../d/e", F, 2 }, { "nope", F, 1 },
	};
	tawcroot_test_raw_hook = count_probe_hook;
	for (size_t i = 0; i < sizeof T / sizeof T[0]; i++) {
		g_probes = 0;
		tawcroot_path_result r = tawcroot_path_translate(
			T[i].path, out, sizeof out, T[i].mode, R);
		test_int_eq(r.err, 0);
		test_int_eq(r.missing, (i == 4));
		test_int_eq(g_probes, T[i].probes);
	}
	tawcroot_test_raw_hook = NULL;
	th_teardown(&v);
}

/* Memoized links that loop still ELOOP instead of spinning. */
test(translate_memoized_link_loop_is_eloop)
{
	th_view v;
	th_setup(&v, "xlate-memoloop");
	char p[4300];
	snprintf(p, sizeof p, "%s/lib", v.root);
	test_int_eq(unlink(p), 0);
	mklink(test_ctx, &v, "lib64", "lib");
	mklink(test_ctx, &v, "lib", "lib64");
	tawcroot_path_memo_init();
	static const struct row T[] = {
		{ "/lib/x", F, R, TAWC_ELOOP, 0, 0, 0 },
	};
	CHECK(T);
	th_teardown(&v);
}

/* What a caller's stat, lent to the walk, comes back with. */
test(translate_leaf_answer)
{
	th_view v;
	th_setup(&v, "xlate-leaf");
	th_add_bind(&v, "/mnt");
	mkdirs(test_ctx, &v, "a/b/c");
	mklink(test_ctx, &v, "/etc/probe", "a/b/abs");
	mklink(test_ctx, &v, "../../etc/probe", "a/b/up");
	mklink(test_ctx, &v, "nowhere", "a/b/dangling");
	mklink(test_ctx, &v, "c/", "a/b/slash");
	mklink(test_ctx, &v, "/mnt/probe.txt", "a/b/bound");

	static const struct {
		const char *path;
		tawcroot_path_mode mode;
		long rv;           /* 1: left to the caller */
		int found, missing;
		const char *is;    /* the answer's file, in the rootfs */
	} T[] = {
		{ "/etc/probe",      F, 0, 1, 0, "etc/probe" },
		{ "/etc/probe",      N, 1, 0, 0, 0 },
		{ "/a/b/c",          F, 0, 1, 0, "a/b/c" },
		{ "/a/b/c/",         F, 1, 0, 0, 0 },
		{ "/a/b/c/",         N, 1, 0, 0, 0 },
		{ "/a/b/abs",        F, 0, 1, 0, "etc/probe" },
		{ "/a/b/up",         F, 0, 1, 0, "etc/probe" },
		{ "/a/b/slash",      F, 1, 0, 0, 0 },
		{ "/a/b/none",       F, TAWC_ENOENT, 0, 1, 0 },
		{ "/a/b/none/",      F, 1, 0, 1, 0 },
		{ "/a/b/dangling",   F, TAWC_ENOENT, 0, 1, 0 },
		{ "/a/none/x/y",     F, 1, 0, 0, 0 },
		{ "/a/b/bound",      F, 1, 0, 0, 0 },
		{ "/mnt/probe.txt",  F, 1, 0, 0, 0 },
		{ "/lib",            F, 0, 1, 0, "usr/lib" },
		{ "/lib",            F, 0, 1, 0, "usr/lib" },
		{ "/",               F, 1, 0, 0, 0 },
		{ "/a/b/../..",      F, 1, 0, 0, 0 },
	};
	for (int x = 0; x < 2; x++)
	for (size_t i = 0; i < sizeof T / sizeof T[0]; i++) {
		char out[4096], p[4300];
		struct statx sx;
		struct tawcroot_leaf leaf = {
			.sx = &sx, .mask = 0x7ff, .use_statx = x, .rv = 0,
		};
		tawcroot_path_result r = tawcroot_path_translate_under(
			T[i].path, 0, 0, out, sizeof out, T[i].mode, R, &leaf);
		test_int_eq(r.err, 0);
		if (leaf.rv != T[i].rv || r.found != T[i].found ||
		    r.missing != T[i].missing)
			printf("    row %zu: \"%s\"\n", i, T[i].path);
		test_int_eq(leaf.rv, T[i].rv);
		test_int_eq(r.found, T[i].found);
		test_int_eq(r.missing, T[i].missing);
		if (!T[i].is) continue;
		struct stat st;
		snprintf(p, sizeof p, "%s/%s", v.root, T[i].is);
		test_int_eq(lstat(p, &st), 0);
		test_int_eq(sx.stx_ino, st.st_ino);
		test_int_eq(sx.stx_mode, st.st_mode);
	}
	/* Flags the kernel refuses are refused by the caller's own call. */
	char out[4096];
	struct statx sx;
	struct tawcroot_leaf leaf = { .sx = &sx, .flags = 0x40000000 };
	tawcroot_path_result r = tawcroot_path_translate_under(
		"/etc/probe", 0, 0, out, sizeof out, F, R, &leaf);
	test_int_eq(r.err, 0);
	test_int_eq(leaf.rv, 1);
	test_int_eq(tawcroot_leaf_stat(&leaf, r.base_fd, out), TAWC_EINVAL);
	th_teardown(&v);
}

/* A directory the walk remembers is what the kernel finds there now, or
 * the path is walked again. */
test(translate_remembered_dir_replaced)
{
	th_view v;
	th_setup(&v, "xlate-recall");
	mkdirs(test_ctx, &v, "a/b/c");
	mkdirs(test_ctx, &v, "a/keep");
	mkdirs(test_ctx, &v, "o/p");
	char b[4300], moved[4300], out[4096];
	snprintf(b, sizeof b, "%s/a/b", v.root);
	snprintf(moved, sizeof moved, "%s/o/p/b", v.root);

	static const struct {
		const char *link;    /* what a/b becomes; NULL: nothing */
		const char *path;
		long err;
		const char *suffix;
	} T[] = {
		/* The same directory: this name still leads to it. */
		{ "../o/p/b", "/a/b/c/x",       0, "a/b/c/x" },
		{ "../o/p/b", "/a/b/c/../x",    0, "o/p/b/x" },
		{ "/o/p/b",   "/a/b/c/x",       0, "o/p/b/c/x" },
		{ "/o/p/b",   "/a/b/c/../../x", 0, "o/p/x" },
		/* To a host path the guest doesn't have. */
		{ "/proc/self/cwd", "/a/b/c/x", 0, "proc/self/cwd/c/x" },
		{ "b",        "/a/b/c/x",       TAWC_ELOOP, 0 },
		{ 0,          "/a/b/c/x",       0, "a/b/c/x" },
	};
	for (size_t i = 0; i < sizeof T / sizeof T[0]; i++) {
		for (int k = 0; k < 2; k++) {
			tawcroot_path_result r = tawcroot_path_translate(
				"/a/b/c/x", out, sizeof out, N, R);
			test_int_eq(r.err, 0);
			test_str_eq(out, "a/b/c/x");
		}
		test_int_eq(rename(b, moved), 0);
		if (T[i].link) test_int_eq(symlink(T[i].link, b), 0);
		tawcroot_path_result r = tawcroot_path_translate(
			T[i].path, out, sizeof out, N, R);
		test_int_eq(r.err, T[i].err);
		if (!r.err) test_str_eq(out, T[i].suffix);
		if (T[i].link) test_int_eq(unlink(b), 0);
		test_int_eq(rename(moved, b), 0);
	}

	/* A link to a host directory of the same shape: the kernel would go
	 * there, out of the rootfs, by the remembered name. */
	char outside[4300];
	snprintf(outside, sizeof outside, "%s-outside", v.root);
	snprintf(moved, sizeof moved, "%s-outside/c", v.root);
	test_true(rh_mkdir_p(moved, 0755));
	snprintf(moved, sizeof moved, "%s/o/p/b", v.root);
	test_int_eq(tawcroot_path_translate("/a/b/c/x", out, sizeof out, N, R)
			    .err, 0);
	test_int_eq(rename(b, moved), 0);
	test_int_eq(symlink(outside, b), 0);
	for (int k = 0; k < 2; k++) {
		char want[4400];
		snprintf(want, sizeof want, "%s/c/x", outside + 1);
		test_int_eq(tawcroot_path_translate("/a/b/c/x", out, sizeof out,
						    N, R).err, 0);
		test_str_eq(out, want);
	}
	test_int_eq(unlink(b), 0);
	test_int_eq(rename(moved, b), 0);
	rh_rmrf(outside);

	/* A link that leads to the very same directory: the names in it
	 * are right, its parent is the one the link leads to. */
	mklink(test_ctx, &v, "../up", "a/b/c/climb");
	mklink(test_ctx, &v, "../../up", "a/b/c/climb2");
	test_int_eq(tawcroot_path_translate("/a/b/c/x", out, sizeof out, N, R)
			    .err, 0);
	test_int_eq(rename(b, moved), 0);
	test_int_eq(symlink("../o/p/b", b), 0);
	test_int_eq(tawcroot_path_translate("/a/b/c/climb", out, sizeof out, F,
					    R).err, 0);
	test_str_eq(out, "o/p/b/up");
	test_int_eq(tawcroot_path_translate("/a/b/c/climb2", out, sizeof out, F,
					    R).err, 0);
	test_str_eq(out, "o/p/up");
	test_int_eq(unlink(b), 0);
	test_int_eq(rename(moved, b), 0);

	/* A bind added on the way wins over the memory. */
	test_int_eq(tawcroot_path_translate("/a/b/c/x", out, sizeof out, N, R)
			    .err, 0);
	th_add_bind(&v, "/a/b");
	tawcroot_path_result r = tawcroot_path_translate(
		"/a/b/c/x", out, sizeof out, N, R);
	test_int_eq(r.err, 0);
	test_int_eq(r.base_fd, tawcroot_binds[0].src_fd);
	test_str_eq(out, "c/x");
	th_teardown(&v);
}

/* More directories than the memory holds, names too long for it, and
 * none of it once it is off (chroot). */
test(translate_remembered_dir_limits)
{
	th_view v;
	th_setup(&v, "xlate-dirs");
	char p[4300], out[4096], want[4096];
	for (int i = 0; i < 40; i++) {
		snprintf(p, sizeof p, "d/n%d/s", i);
		mkdirs(test_ctx, &v, p);
	}
	for (int round = 0; round < 3; round++)
		for (int i = 0; i < 40; i++) {
			snprintf(want, sizeof want, "/d/n%d/s/x", i);
			test_int_eq(tawcroot_path_translate(
					    want, out, sizeof out, N, R).err, 0);
			test_str_eq(out, want + 1);
		}
	char longp[400] = "/";
	for (int i = 0; i < 3; i++) {
		size_t n = strlen(longp);
		memset(longp + n, 'l', 60);
		strcpy(longp + n + 60, "/");
	}
	mkdirs(test_ctx, &v, longp + 1);
	strcat(longp, "x");
	tawcroot_test_raw_hook = count_probe_hook;
	for (int i = 0; i < 2; i++) {
		g_probes = 0;
		test_int_eq(tawcroot_path_translate(longp, out, sizeof out, N, R)
				    .err, 0);
		test_int_eq(g_probes, 3);
	}
	test_int_eq(tawcroot_path_translate("/d/n1/s/x", out, sizeof out, N, R)
			    .err, 0);
	g_probes = 0;
	tawcroot_path_translate("/d/n1/s/x", out, sizeof out, N, R);
	test_int_eq(g_probes, 1);
	tawcroot_path_memo_set(0);
	g_probes = 0;
	tawcroot_path_translate("/d/n1/s/x", out, sizeof out, N, R);
	test_int_eq(g_probes, 3);
	tawcroot_test_raw_hook = NULL;
	th_teardown(&v);
}

static _Atomic int g_torn;

static void *dir_worker(void *arg)
{
	unsigned seed = (unsigned)(uintptr_t)arg;
	char path[64], out[4096];
	for (int i = 0; i < 20000; i++) {
		seed = seed * 1103515245u + 12345u;
		snprintf(path, sizeof path, "/d/n%u/s/x", (seed >> 16) % 24);
		tawcroot_path_result r = tawcroot_path_translate(
			path, out, sizeof out, N, R);
		if (r.err || strcmp(out, path + 1) != 0) g_torn++;
	}
	return NULL;
}

/* Threads replacing each other's entries all the time. */
test(translate_remembered_dir_threads)
{
	th_view v;
	th_setup(&v, "xlate-thr");
	char p[4300];
	for (int i = 0; i < 24; i++) {
		snprintf(p, sizeof p, "d/n%d/s", i);
		mkdirs(test_ctx, &v, p);
	}
	pthread_t t[4];
	for (long i = 0; i < 4; i++)
		test_int_eq(pthread_create(&t[i], NULL, dir_worker,
					   (void *)(i + 1)), 0);
	for (int i = 0; i < 4; i++) test_int_eq(pthread_join(t[i], NULL), 0);
	test_int_eq(g_torn, 0);
	th_teardown(&v);
}
