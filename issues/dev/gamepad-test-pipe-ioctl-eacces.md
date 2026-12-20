# hosted_gamepad_other_fds_untouched fails on Android

`tawcroot/test.sh --device` (and the same steps by hand) fails `hosted_gamepad_other_fds_untouched` on the Lenovo tablet (Android 14), before and after the 2026-12-20 upstream merge alike:

- `tawcroot/tests/hosted/test_gamepad.c:239` and `:242`: `ioctl(pipe, EVIOCGVERSION)` and `ioctl(pipe, JSIOCGNAME)` expect `-ENOTTY` and get `-EACCES`.

The shell domain's SELinux policy denies ioctls on the pipe before the kernel answers, so the test's expectation is host-only. Production behavior is untouched (the test checks that tawcroot leaves fds that aren't game controllers alone, and it does: the errno is the kernel's or SELinux's, not tawcroot's).

Fix: accept `-EACCES` as well as `-ENOTTY` there, or use an fd type the shell domain may ioctl (a socket or a file in the scratch dir).
