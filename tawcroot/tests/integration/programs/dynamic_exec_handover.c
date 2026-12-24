/* What an exec hands to the next image, seen by the guest: exec chains
 * and spawns under the conditions that could break it. Exits 42 when all
 * of a mode's programs ran.
 *
 *   nest N [pause]   exec itself N times; then exit, or print "ready"
 *                    and wait for stdin to close
 *   low              chains with only a few fds free, down to 3 (what an
 *                    exec needs at most)
 *   closefrom        a child that closes every fd it can, then a chain
 *   mixed            threads spawning with fork, vfork and posix_spawn at
 *                    once, next to execs that fail */

#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

extern char **environ;
static char *g_self;

static int exit_of(pid_t pid)
{
	int st;
	if (pid < 0 || waitpid(pid, &st, 0) != pid || !WIFEXITED(st)) return -1;
	return WEXITSTATUS(st);
}

static void exec_nest(const char *n)
{
	char *av[] = { g_self, "nest", (char *)n, NULL };
	execve(g_self, av, environ);
	_exit(100 + (errno > 99 ? 99 : errno));
}

static int nest(int n, char *pause)
{
	if (n > 0) {
		char num[12];
		snprintf(num, sizeof num, "%d", n - 1);
		char *av[] = { g_self, "nest", num, pause, NULL };
		execve(g_self, av, environ);
		return 100 + errno;
	}
	if (pause) {
		char c;
		if (write(1, "ready", 5) != 5) return 3;
		while (read(0, &c, 1) > 0) {}
	}
	return 42;
}

static int low(void)
{
	/* No free number below the highest open one (the reserved fds
	 * aside), so that the limit says how many are free. */
	int top = 0, free_fd;
	for (int fd = 0; fd < 1000; fd++)
		if (fcntl(fd, F_GETFD) >= 0) top = fd;
	while ((free_fd = dup(0)) >= 0 && free_fd <= top) {}
	if (free_fd < 0) return 3;
	close(free_fd);
	for (int spare = 8; spare >= 3; spare--) {
		pid_t pid = fork();
		if (pid == 0) {
			struct rlimit rl = { (rlim_t)(free_fd + spare),
					     (rlim_t)(free_fd + spare) };
			if (setrlimit(RLIMIT_NOFILE, &rl) != 0) _exit(4);
			exec_nest("2");
		}
		int e = exit_of(pid);
		if (e != 42) {
			printf("%d fds free: %d\n", spare, e);
			return 5;
		}
	}
	return 42;
}

static int close_all(void)
{
	for (int how = 0; how < 2; how++) {
		pid_t pid = fork();
		if (pid == 0) {
			if (how) syscall(SYS_close_range, 3, ~0U, 0);
			else for (int fd = 3; fd < 1200; fd++) close(fd);
			exec_nest("2");
		}
		if (exit_of(pid) != 42) return 6 + how;
	}
	return 42;
}

static void *spawner(void *arg)
{
	long id = (long)arg;
	char *av[] = { g_self, "nest", "1", NULL };
	for (int i = 0; i < 24; i++) {
		pid_t pid;
		switch ((i + id) % 4) {
		case 0:
			if (posix_spawn(&pid, g_self, NULL, NULL, av, environ))
				return (void *)1;
			break;
		case 1:
			pid = vfork();
			if (pid == 0) {
				execve(g_self, av, environ);
				_exit(99);
			}
			break;
		case 2:
			pid = fork();
			if (pid == 0) exec_nest("1");
			break;
		default:
			/* Not executable, or not there; then a good one from
			 * the same process. */
			pid = fork();
			if (pid == 0) {
				execve(i & 1 ? "/proc/self/maps" : "/nowhere",
				       av, environ);
				exec_nest("0");
			}
		}
		if (exit_of(pid) != 42) return (void *)(long)(10 + i);
	}
	return NULL;
}

static int mixed(void)
{
	pthread_t t[4];
	int bad = 0;
	for (long i = 0; i < 4; i++)
		if (pthread_create(&t[i], NULL, spawner, (void *)i)) return 8;
	for (int i = 0; i < 4; i++) {
		void *r;
		pthread_join(t[i], &r);
		if (r) {
			printf("thread %d: %ld\n", i, (long)r);
			bad = 1;
		}
	}
	return bad ? 9 : 42;
}

int main(int argc, char **argv)
{
	g_self = argv[0];
	if (argc < 2) return 2;
	if (!strcmp(argv[1], "nest"))
		return nest(argc > 2 ? atoi(argv[2]) : 0,
			    argc > 3 ? argv[3] : NULL);
	if (!strcmp(argv[1], "low")) return low();
	if (!strcmp(argv[1], "closefrom")) return close_all();
	if (!strcmp(argv[1], "mixed")) return mixed();
	return 2;
}
