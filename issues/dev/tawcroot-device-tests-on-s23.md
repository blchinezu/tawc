# tawcroot device tests: 19 failures on the Galaxy S23

`tawcroot/test.sh --device` on an SM-S918B (Android 16, kernel 5.15), 2026-12-23: 1111 passed, 19 failed. The build of 2026-12-20 fails the same 19, so they are no regression. On the Lenovo tablet only `hosted_gamepad_other_fds_untouched` fails.

- `testhost_exit_status`, `exec_child_runs_system_bin_true` and eight `exec_via_handler_*`: they start Android's own programs (`/bin/true`, `/bin/sh`), and the shell user gets `EPERM` for that under tawcroot: `tawcroot -r / -- /bin/true` says "cannot exec /bin/true: errno 1". The static and dynamic test programs start fine. Not looked into further.
- `shm: write to O_RDONLY reopen` and `shm: reopens have independent offsets` (three times each): opening an emulated `/dev/shm` file again gives the same open file instead of a new one.
- `hosted_gamepad_other_fds_untouched`: `EACCES` instead of `ENOTTY`, as on the tablet.

The tests run as the shell user. In the app, programs start normally.
