/* Random paths over random symlink trees. The path walk must agree with
 * the kernel's own resolver (openat2 RESOLVE_IN_ROOT, which is a chroot
 * without the privileges), and with binds and /proc in the view, where
 * there is no such reference, no path may leave it. Seeds are fixed, so
 * a failure reproduces. */

#include <cleat/test.h>

#include <errno.h>
#include <fcntl.h>
#include <linux/openat2.h>
#include <linux/stat.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#include "hosted.h"
#include "../integration/rootfs_helpers.h"

#include "errno_neg.h"
#include "path.h"
#include "path_walk.h"

static uint64_t g_rng;

static unsigned rnd(unsigned n)
{
	g_rng ^= g_rng << 13;
	g_rng ^= g_rng >> 7;
	g_rng ^= g_rng << 17;
	return (unsigned)(g_rng >> 20) % n;
}

#define N_OF(a) (sizeof (a) / sizeof (a)[0])

static void random_path(char *out, size_t cap, const char *const *names,
			size_t n_names, int max, int absolute)
{
	size_t n = 0;
	if (absolute) out[n++] = '/';
	out[n] = 0;
	int k = 1 + (int)rnd((unsigned)max);
	for (int i = 0; i < k; i++) {
		const char *name = names[rnd((unsigned)n_names)];
		n += (size_t)snprintf(out + n, cap - n, "%s%s", name,
				      i < k - 1 || rnd(8) == 0 ? "/" : "");
	}
}

static const char *const g_dirs[] = {
	"a", "a/b", "a/b/c", "b", "b/a", "c", "c/a", "c/a/b",
};

/* Directories, a file in each and random links between them. */
static void random_tree(TestCtx *test_ctx, const char *root)
{
	static const char *const names[] = {
		"..", "..", "..", "a", "b", "c", "f", "l0", "l1", "l2", "l3",
		"lib", "usr", "mnt", ".", "", "missing",
	};
	char p[4400], target[256];
	for (size_t d = 0; d < N_OF(g_dirs); d++) {
		snprintf(p, sizeof p, "%s/%s", root, g_dirs[d]);
		test_true(rh_mkdir_p(p, 0755));
		snprintf(p, sizeof p, "%s/%s/f", root, g_dirs[d]);
		test_true(rh_write_text(p, "x"));
		for (int i = 0; i < 4; i++) {
			random_path(target, sizeof target, names, N_OF(names), 5,
				    rnd(3) == 0);
			if (!target[0]) strcpy(target, ".");
			snprintf(p, sizeof p, "%s/%s/l%d", root, g_dirs[d], i);
			test_int_eq(symlink(target, p), 0);
		}
	}
}

/* O_PATH open of a translated route, as the handlers issue it. */
static int open_route(const tawcroot_path_result *r, const char *suffix,
		      int flags)
{
	return openat(r->base_fd, suffix[0] ? suffix : ".",
		      O_PATH | O_CLOEXEC | flags);
}

/* An fd, or -errno. */
static int kernel_open(int root_fd, const char *path, int flags)
{
	struct open_how how = {
		.flags   = (unsigned)(O_PATH | O_CLOEXEC | flags),
		.resolve = RESOLVE_IN_ROOT | RESOLVE_NO_MAGICLINKS,
	};
	long fd;
	/* EAGAIN: a rename somewhere on the system raced a `..`. */
	do fd = syscall(SYS_openat2, root_fd, path, &how, sizeof how);
	while (fd < 0 && errno == EAGAIN);
	return fd < 0 ? -errno : (int)fd;
}

test(path_walk_matches_kernel_resolver)
{
#if defined(__ANDROID__)
	printf("    skipping (openat2: not on every Android kernel)\n");
	return;
#else
	static const char *const names[] = {
		"..", "..", "..", "..", "a", "b", "c", "a", "b", "f", "l0",
		"l1", "l2", "l3", "lib", "usr", "missing", ".", "",
	};
	enum { TREES = 12, PATHS = 3000 };
	int compared = 0, opened = 0;
	for (int t = 0; t < TREES; t++) {
		g_rng = 0x9e3779b97f4a7c15ull * (uint64_t)(t + 1);
		th_view v;
		th_setup(&v, "fuzz-kernel");
		random_tree(test_ctx, v.root);
		int root_fd = open(v.root, O_PATH | O_DIRECTORY | O_CLOEXEC);
		test_true(root_fd >= 0);
		int probe = kernel_open(root_fd, "/", 0);
		if (probe < 0) {
			printf("    skipping (no openat2: %d)\n", probe);
			test_int_eq(close(root_fd), 0);
			th_teardown(&v);
			return;
		}
		test_int_eq(close(probe), 0);

		int bad = 0;
		for (int i = 0; i < PATHS && bad < 5; i++) {
			char path[256], suffix[4096];
			random_path(path, sizeof path, names, N_OF(names), 9, 1);
			int nofollow = rnd(2) ? O_NOFOLLOW : 0;

			int want = kernel_open(root_fd, path, nofollow);
			tawcroot_path_result r = tawcroot_path_translate(
				path, suffix, sizeof suffix,
				nofollow ? TAWCROOT_PATH_NOFOLLOW
					 : TAWCROOT_PATH_FOLLOW,
				TAWCROOT_PATH_INTENT_READ);
			int got = (int)r.err;
			if (!r.err) {
				got = open_route(&r, suffix, O_NOFOLLOW);
				if (got < 0) got = -errno;
			}
			struct stat ws, gs;
			int same = want < 0 || got < 0
				? want == got
				: fstat(want, &ws) == 0 && fstat(got, &gs) == 0 &&
				  ws.st_dev == gs.st_dev && ws.st_ino == gs.st_ino;
			if (!same) {
				printf("    tree %d %s%s: kernel %d, got %d "
				       "via \"%s\"\n", t, path,
				       nofollow ? " (nofollow)" : "", want, got,
				       r.err ? "" : suffix);
				bad++;
			}
			opened += want >= 0;
			compared++;
			if (want >= 0) close(want);
			if (got >= 0) close(got);
		}
		test_int_eq(bad, 0);
		test_int_eq(close(root_fd), 0);
		th_teardown(&v);
	}
	/* The comparison is worth something only if both outcomes occur. */
	test_true(opened > compared / 10 && opened < compared * 9 / 10);
#endif
}

/* Relative paths, from the cwd and lifted off a dirfd, where the walk
 * trusts the directory's own path: the kernel's answer to the whole. */
test(path_walk_relative_matches_kernel_resolver)
{
#if defined(__ANDROID__)
	printf("    skipping (openat2: not on every Android kernel)\n");
	return;
#else
	static const char *const names[] = {
		"..", "..", "..", "a", "b", "c", "a", "b", "f", "l0", "l1",
		"l2", "l3", "missing", ".", "",
	};
	enum { TREES = 8, PATHS = 2000 };
	int compared = 0, opened = 0;
	for (int t = 0; t < TREES; t++) {
		g_rng = 0xa0761d6478bd642full * (uint64_t)(t + 1);
		th_view v;
		th_setup(&v, "fuzz-rel");
		random_tree(test_ctx, v.root);
		int root_fd = open(v.root, O_PATH | O_DIRECTORY | O_CLOEXEC);
		test_true(root_fd >= 0);
		int probe = kernel_open(root_fd, "/", 0);
		if (probe >= 0) close(probe);
		int bad = 0;
		for (int i = 0; probe >= 0 && i < PATHS && bad < 5; i++) {
			char rel[256], whole[4500], suffix[4096], dir[4400];
			random_path(rel, sizeof rel, names, N_OF(names), 6, 0);
			const char *p = rel + strspn(rel, "/");
			if (!*p) continue;
			const char *d = g_dirs[rnd(N_OF(g_dirs))];
			int nofollow = rnd(2) ? O_NOFOLLOW : 0;
			tawcroot_path_mode mode = nofollow
				? TAWCROOT_PATH_NOFOLLOW : TAWCROOT_PATH_FOLLOW;
			snprintf(whole, sizeof whole, "/%s/%s", d, p);
			int want = kernel_open(root_fd, whole, nofollow);
			struct stat ws, gs;
			if (want >= 0) fstat(want, &ws);
			for (int lifted = 0; lifted < 2; lifted++) {
				tawcroot_path_result r;
				if (lifted) {
					r = tawcroot_path_translate_under(
						whole, strlen(d) + 1,
						tawcroot_view_seq(), suffix,
						sizeof suffix, mode,
						TAWCROOT_PATH_INTENT_READ, NULL);
				} else {
					snprintf(dir, sizeof dir, "%s/%s",
						 v.root, d);
					test_int_eq(chdir(dir), 0);
					r = tawcroot_path_translate(
						p, suffix, sizeof suffix, mode,
						TAWCROOT_PATH_INTENT_READ);
				}
				int got = (int)r.err;
				if (!r.err) {
					got = open_route(&r, suffix, O_NOFOLLOW);
					if (got < 0) got = -errno;
				}
				int same = want < 0 || got < 0
					? want == got
					: fstat(got, &gs) == 0 &&
					  ws.st_dev == gs.st_dev &&
					  ws.st_ino == gs.st_ino;
				if (r.missing && got != TAWC_ENOENT) same = 0;
				if (!same) {
					printf("    tree %d %s + %s%s: kernel "
					       "%d, got %d\n", t, d, p,
					       nofollow ? " (nofollow)" : "",
					       want, got);
					bad++;
				}
				if (got >= 0) close(got);
				compared++;
				opened += want >= 0;
			}
			if (want >= 0) close(want);
		}
		test_int_eq(bad, 0);
		test_int_eq(close(root_fd), 0);
		th_teardown(&v);
		if (probe < 0) {
			printf("    skipping (no openat2: %d)\n", probe);
			return;
		}
	}
	test_true(opened > compared / 10 && opened < compared * 9 / 10);
#endif
}

static int under(const char *host, const char *prefix)
{
	return tawcroot_host_path_under(host, strlen(host), prefix,
					strlen(prefix));
}

test(path_walk_stays_in_view)
{
	enum { TREES = 8, PATHS = 3000 };
	int opened = 0;
	for (int t = 0; t < TREES; t++) {
		g_rng = 0xd1342543de82ef95ull * (uint64_t)(t + 1);
		th_view v;
		th_setup(&v, "fuzz-view");
		random_tree(test_ctx, v.root);
		th_add_bind(&v, "/mnt");            /* 0 */
		th_add_bind_ro(&v, "/mnt/a/ro");    /* 1 */
		test_int_eq(tawcroot_path_add_bind("/proc", "/proc", 0), 0);
		/* Links inside a bind name host paths by design, so this one
		 * holds none that lead out. */
		char p[4400];
		snprintf(p, sizeof p, "%s/a/b", tawcroot_binds[0].src);
		test_true(rh_mkdir_p(p, 0755));
		snprintf(p, sizeof p, "%s/l0", tawcroot_binds[0].src);
		test_int_eq(symlink("a/b", p), 0);
		snprintf(p, sizeof p, "%s/a/l1", tawcroot_binds[0].src);
		test_int_eq(symlink("../a/./b/..", p), 0);
		snprintf(p, sizeof p, "%s/a", v.root);
		test_int_eq(chdir(p), 0);

		/* Reserved fds must not exist by any name. */
		char resv[16];
		snprintf(resv, sizeof resv, "fd/%d", tawcroot_rootfs_fd);
		const char *const names[] = {
			"..", "..", "..", "..", "a", "b", "c", "f", "l0", "l1",
			"l2", "l3", "lib", "mnt", "mnt", "mnt/a/ro", "ro",
			"proc/self", "self", "root", "cwd", "fd", "task", resv,
			"proc/self/root", "proc/self/cwd", "missing", ".", "",
		};
		int bad = 0;
		for (int i = 0; i < PATHS && bad < 5; i++) {
			char path[256], suffix[4096], host[4096];
			random_path(path, sizeof path, names, N_OF(names), 6,
				    rnd(3) != 0);
			if (!path[0]) continue;
			tawcroot_path_mode mode = (tawcroot_path_mode)rnd(4);
			int write = mode == TAWCROOT_PATH_PARENT_CREATE ||
				    mode == TAWCROOT_PATH_PARENT_REMOVE;
			tawcroot_path_result r = tawcroot_path_translate(
				path, suffix, sizeof suffix, mode,
				TAWCROOT_PATH_INTENT_READ);
			if (r.err) continue;
			/* The PARENT modes' syscalls never follow a leaf, open
			 * does behind a trailing '/'. */
			size_t sl = strlen(suffix);
			if (write && sl && suffix[sl - 1] == '/')
				suffix[sl - 1] = 0;
			const char *why = 0;
			host[0] = 0;
			if (tawcroot_path_find_dotdot(suffix) >= 0)
				why = "`..` left in the suffix";
			int fd = open_route(&r, suffix,
					    mode == TAWCROOT_PATH_FOLLOW
						    ? 0 : O_NOFOLLOW);
			if (!why && fd >= 0) {
				opened++;
				if (tawcroot_proc_fd_to_host_path(
					    fd, host, sizeof host) < 0)
					why = "no host path";
				else if (!under(host, v.root) &&
					 !under(host, tawcroot_binds[0].src) &&
					 !under(host, tawcroot_binds[1].src) &&
					 !under(host, "/proc"))
					why = "left the view";
				else if (write && under(host, tawcroot_binds[1].src))
					why = "write into the RO bind";
			}
			if (why) {
				printf("    tree %d mode %d %s: %s (\"%s\", %s)\n",
				       t, mode, path, why, suffix, host);
				bad++;
			}
			if (fd >= 0) close(fd);
		}
		test_int_eq(bad, 0);
		test_int_eq(chdir("/"), 0);
		th_teardown(&v);
	}
	if (opened <= TREES * PATHS / 10) printf("    only %d opened\n", opened);
	test_true(opened > TREES * PATHS / 10);
}

/* The same comparison while directories are swapped for links, other
 * directories and nothing between the lookups: what the walk remembers
 * of an earlier path must never show. */
test(path_walk_follows_a_changing_tree)
{
#if defined(__ANDROID__)
	printf("    skipping (openat2: not on every Android kernel)\n");
	return;
#else
	static const char *const names[] = {
		"..", "..", "a", "b", "c", "a", "b", "a", "b", "f", "l0",
		"l1", "l2", "h", "x", "missing", ".",
	};
	enum { TREES = 12, PATHS = 4000 };
	int compared = 0, opened = 0, answered = 0;
	for (int t = 0; t < TREES; t++) {
		g_rng = 0x2545f4914f6cdd1dull * (uint64_t)(t + 1);
		th_view v;
		th_setup(&v, "fuzz-swap");
		random_tree(test_ctx, v.root);
		char p[4400], held[4400], here[4400], target[256];
		snprintf(p, sizeof p, "%s/h", v.root);
		test_true(rh_mkdir_p(p, 0755));
		snprintf(held, sizeof held, "%s/h/x", v.root);
		/* The same names outside the rootfs, for a link to them. */
		char outside[4300];
		snprintf(outside, sizeof outside, "%s-outside", v.root);
		for (size_t d = 0; d < N_OF(g_dirs); d++) {
			snprintf(p, sizeof p, "%s/%s", outside, g_dirs[d]);
			test_true(rh_mkdir_p(p, 0755));
			snprintf(p, sizeof p, "%s/%s/f", outside, g_dirs[d]);
			test_true(rh_write_text(p, "host"));
		}
		int root_fd = open(v.root, O_PATH | O_DIRECTORY | O_CLOEXEC);
		test_true(root_fd >= 0);
		int probe = kernel_open(root_fd, "/", 0);
		if (probe >= 0) close(probe);

		const char *out = NULL;    /* the directory now at h/x */
		int hostlink = 0;
		int bad = 0;
		for (int i = 0; probe >= 0 && i < PATHS && bad < 5; i++) {
			if (rnd(4) == 0 && out) {
				struct stat st;
				if (lstat(here, &st) == 0) {
					if (S_ISDIR(st.st_mode)) rh_rmrf(here);
					else unlink(here);
				}
				test_int_eq(rename(held, here), 0);
				out = NULL;
				hostlink = 0;
			} else if (rnd(4) == 0 && !out) {
				out = g_dirs[rnd(N_OF(g_dirs))];
				snprintf(here, sizeof here, "%s/%s", v.root, out);
				test_int_eq(rename(here, held), 0);
				int deep = 0;
				for (const char *s = out; *s; s++)
					deep += *s == '/';
				switch (rnd(7)) {
				case 0:    /* the same directory, by a link */
				case 1:
					target[0] = 0;
					while (deep--) strcat(target, "../");
					strcat(target, "h/x");
					test_int_eq(symlink(target, here), 0);
					break;
				case 2:    /* the same, but only for the guest */
					test_int_eq(symlink("/h/x", here), 0);
					break;
				case 3:    /* the same, but only for the host */
					test_int_eq(symlink(held, here), 0);
					hostlink = 1;
					break;
				case 4:
					test_int_eq(symlink(outside, here), 0);
					break;
				case 5:
					snprintf(p, sizeof p, "%s/b", here);
					test_true(rh_mkdir_p(p, 0755));
					break;
				}
			}
			/* Half of them deep enough to be remembered. */
			static const char *const deep_dirs[] = {
				"/a/b/c", "/c/a/b", "/a/b/c", "/h/x/b",
			};
			char path[320], suffix[4096];
			size_t n = 0;
			if (rnd(2))
				n = (size_t)snprintf(path, sizeof path, "%s",
						     deep_dirs[rnd(4)]);
			random_path(path + n, sizeof path - n, names,
				    N_OF(names), n ? 3 : 7, 1);
			int nofollow = rnd(2) ? O_NOFOLLOW : 0;
			int want = kernel_open(root_fd, path, nofollow);
			struct statx sx;
			struct tawcroot_leaf leaf = { .sx = &sx };
			tawcroot_path_result r = tawcroot_path_translate_under(
				path, 0, 0, suffix, sizeof suffix,
				nofollow ? TAWCROOT_PATH_NOFOLLOW
					 : TAWCROOT_PATH_FOLLOW,
				TAWCROOT_PATH_INTENT_READ, &leaf);
			int got = (int)r.err;
			if (!r.err) {
				got = open_route(&r, suffix, O_NOFOLLOW);
				if (got < 0) got = -errno;
			}
			struct stat ws, gs;
			int same = want < 0 || got < 0
				? want == got
				: fstat(want, &ws) == 0 && fstat(got, &gs) == 0 &&
				  ws.st_dev == gs.st_dev && ws.st_ino == gs.st_ino;
			if (!r.err && leaf.rv == 0)
				same = same && want >= 0 && r.found &&
				       sx.stx_ino == ws.st_ino;
			else if (!r.err && leaf.rv < 0)
				same = same && want == leaf.rv && r.missing;
			else if (!r.err)
				same = same && !r.found;
			answered += leaf.rv <= 0;
			/* The one known difference: a link that names the
			 * moved directory by its host path is no link to the
			 * guest, but the remembered directory is found behind
			 * it. That directory, and nothing else. */
			char host[4096];
			if (!same && hostlink && want == -ENOENT && got >= 0 &&
			    tawcroot_proc_fd_to_host_path(got, host,
							  sizeof host) >= 0 &&
			    under(host, held))
				same = 1;
			if (!same) {
				printf("    tree %d %s%s (%s moved): kernel %d, "
				       "got %d, leaf %ld via \"%s\"\n", t, path,
				       nofollow ? " (nofollow)" : "",
				       out ? out : "none", want, got, leaf.rv,
				       r.err ? "" : suffix);
				bad++;
			}
			opened += want >= 0;
			compared++;
			if (want >= 0) close(want);
			if (got >= 0) close(got);
		}
		test_int_eq(bad, 0);
		test_int_eq(close(root_fd), 0);
		rh_rmrf(outside);
		th_teardown(&v);
		if (probe < 0) {
			printf("    skipping (no openat2: %d)\n", probe);
			return;
		}
	}
	test_true(opened > compared / 10 && opened < compared * 9 / 10);
	test_true(answered > compared / 50);
#endif
}
