/* Waiting for the app in a remote folder, under production tawcroot
 * (programs/static_remote.c): signals, many threads, a kill. */

#include <cleat/test.h>

#include <signal.h>
#include <stdio.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include "remote_app.h"
#include "rootfs_helpers.h"

#ifndef TAWCROOT_TEST_TMPDIR
# define TAWCROOT_TEST_TMPDIR "/tmp"
#endif
#define ROOT TAWCROOT_TEST_TMPDIR "/tawcroot-test-rootfs-remote"
#define TREE TAWCROOT_TEST_TMPDIR TAWC_REMOTE_MARK "f/tree"

static void build(TestCtx *test_ctx)
{
	static const char *const bins[] = { TAWCROOT_STATIC_REMOTE_BIN, NULL };
	rh_rmrf(ROOT);
	rh_rmrf(TREE);
	test_true(rh_build_rootfs(ROOT, bins));
	test_true(rh_mkdir_p(TREE, 0755));
	test_true(rh_write_text(TREE "/there", "x"));
	test_true(rh_write_text(TREE "/victim", "x"));
}

static const char *const *args(const char *c)
{
	static const char *a[] = { "-r", ROOT, "-b", TREE ":/mnt/r", "--", "/bin/static_remote", 0, "/mnt/r", 0 };
	a[6] = c;
	return a;
}

test(remote_signal_during_wait)
{
	build(test_ctx);
	struct remote_app a = { .delay_ms = 200 };
	test_true(remote_app_start(&a, TREE));
	test_int_eq(rh_run(TAWCROOT_PROD_BIN, args("i")), 42);
	test_int_eq(a.asked[TAWC_ROP_UNLINK], 1);
	test_int_eq(a.asked[TAWC_ROP_MKDIR], 1);
	remote_app_stop(&a);
}

test(remote_many_threads)
{
	build(test_ctx);
	struct remote_app a = { .delay_ms = 50 };
	test_true(remote_app_start(&a, TREE));
	test_int_eq(rh_run(TAWCROOT_PROD_BIN, args("m")), 42);
	remote_app_stop(&a);
}

test(remote_wait_can_be_ended)
{
	build(test_ctx);
	struct remote_app a = { .never = true };
	test_true(remote_app_start(&a, TREE));
	pid_t pid = fork();
	if (pid == 0) {
		const char *const *x = args("s");
		const char *av[16] = { TAWCROOT_PROD_BIN };
		for (int i = 0; x[i]; i++) av[i + 1] = x[i];
		execv(TAWCROOT_PROD_BIN, (char *const *)av);
		_exit(127);
	}
	for (int i = 0; i < 200 && !a.asked[TAWC_ROP_PREPARE]; i++) usleep(10000);
	test_int_eq(a.asked[TAWC_ROP_PREPARE], 1);
	usleep(50000);
	kill(pid, SIGINT);
	int st = 0;
	pid_t got = 0;
	for (int i = 0; i < 200 && !(got = waitpid(pid, &st, WNOHANG)); i++) usleep(10000);
	test_int_eq(got, pid);
	test_true(WIFSIGNALED(st) && WTERMSIG(st) == SIGINT);
	remote_app_stop(&a);
}
