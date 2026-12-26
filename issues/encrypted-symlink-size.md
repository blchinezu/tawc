# lstat reports a wrong size for symlinks on old kernels

On the tablet (kernel 4.19) `lstat` gives an encrypted symlink the size of its encrypted name: `/bin` -> `usr/bin` stats as 18 bytes, not 7. It is Android's file encryption, the same outside TAWC (`/data/local/tmp`). Newer kernels should be right; the S23 isn't checked.

Programs that compare the size with what `readlink` returns fail. Seen 2026-12-26 in a Debian sid install: `dpkg-realpath: error: symbolic link '/bin' size has changed from 18 to 7`, exit 2, a few times during upgrades. The install went through and `dpkg --audit` was clean.

A fix would be for `tawcroot/src/syscalls_stat.c` to report the length `readlink` returns, which costs a syscall for each symlink stat; only where the kernel needs it.
