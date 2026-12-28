/* connect(2) of a UDP socket to 192.0.2.7:9; nothing is sent.
 * 0 connected, 100 socket failed, 101 + min(errno, 60) connect failed. */
#include "fixture.h"

int fixture(int argc, char **argv, char **envp)
{
	(void)argc, (void)argv, (void)envp;
	static const unsigned char to[16] = { 2, 0, 0, 9, 192, 0, 2, 7 };
	long fd = sys(__NR_socket, 2 /* AF_INET */, 2 /* SOCK_DGRAM */);
	if (fd < 0) return 100;
	long rv = sys(__NR_connect, fd, to, sizeof to);
	if (rv < 0) fx_exit_errno(101, rv);
	return 0;
}
