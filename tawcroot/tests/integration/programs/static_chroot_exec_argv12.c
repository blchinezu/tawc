/* chroot(argv[1]), then execve(argv[2], argv + 2). 70 = chroot failed,
 * 90 + errno = the exec did. */
#include "fixture.h"

int fixture(int argc, char **argv, char **envp)
{
	if (argc < 3) return 73;
	if (sys(__NR_chroot, argv[1]) < 0) return 70;
	fx_exit_errno(90, sys(__NR_execve, argv[2], argv + 2, envp));
}
