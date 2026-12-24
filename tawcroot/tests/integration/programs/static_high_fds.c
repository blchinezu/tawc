/* The /proc/self/fd target of every open fd from 1000 to 1199, one per
 * line. For a guest without tawcroot's filter: it sees tawcroot's own
 * fds natively. 0, or 73 when a write failed. */
#include "fixture.h"

int fixture(int argc, char **argv, char **envp)
{
	(void)argc, (void)argv, (void)envp;
	static char t[4097];
	char p[] = "/proc/self/fd/1000";
	for (int fd = 1000; fd < 1200; fd++) {
		p[15] = (char)('0' + fd / 100 % 10);
		p[16] = (char)('0' + fd / 10 % 10);
		p[17] = (char)('0' + fd % 10);
		long n = sys(__NR_readlinkat, AT_FDCWD, p, t, sizeof t - 1);
		if (n < 0) continue;
		t[n++] = '\n';
		if (sys(__NR_write, 1, t, n) != n) return 73;
	}
	return 0;
}
