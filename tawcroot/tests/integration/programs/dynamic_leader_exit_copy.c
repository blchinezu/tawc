/* The thread-group leader exits alone (pthread_exit) while another
 * thread keeps making trapped path syscalls. The handler's guest copies
 * address the tgid (usercopy.c), which fails ESRCH once the zombie
 * leader has dropped its mm; they must retry by tid. argv[1] is an
 * existing file. Exits 42 on success, 1 + step on failure. */

#define _GNU_SOURCE
#include <fcntl.h>
#include <pthread.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

static const char *g_path;
static pthread_t g_main;

static void *worker(void *arg)
{
	(void)arg;
	if (pthread_join(g_main, NULL) != 0) _exit(2);
	/* The join wakes on the leader's tid clear, just before its mm
	 * goes; give the exit a moment to finish. */
	struct timespec ts = { 0, 20 * 1000 * 1000 };
	nanosleep(&ts, NULL);
	for (int i = 0; i < 8; i++) {
		struct stat st;
		if (stat(g_path, &st) != 0) _exit(3);   /* copy in and out */
		int fd = open(g_path, O_RDONLY | O_CLOEXEC);
		if (fd < 0) _exit(4);
		close(fd);
	}
	_exit(42);
}

int main(int argc, char **argv)
{
	if (argc < 2) return 1;
	g_path = argv[1];
	g_main = pthread_self();
	pthread_t t;
	if (pthread_create(&t, NULL, worker, NULL) != 0) return 5;
	pthread_exit(NULL);
}
