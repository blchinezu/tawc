# tawcroot — known gaps, divergences, future work & maintenance

Live work lives in `issues/` and `plans/`; this note lists what a
maintainer needs to know is *not* kernel-exact, and why.

## Known gaps

Real gaps, not deliberate choices. The bigger ones have issue files:

- **`/dev/shm` fidelity gaps** (the directory can't be listed, `chmod`
  of a name, read-only opens of shared segments on Android) are listed
  in [bootstrap-and-modules.md](bootstrap-and-modules.md) §"`/dev/shm`
  emulation".
- **Game controller gaps** (no rumble, `DT_REG` in listings, EOF instead of `ENODEV` after unplug) are listed in [../gamepads.md](../gamepads.md) §"Gaps".
- **Reserved-fd table slots are finite.** The 96-entry table
  (`fdtab.h`) is shared by the rootfs, binds, link store, socket
  parents, the IPC broker connection and its wake fds. A `chroot(2)` gives its old root's
  slot back only when the process has one thread (another may be
  mid-translation on it), so a multithreaded process that chroots into
  many distinct dirs eventually gets `-ENOSPC`; `chroot("/")` costs
  nothing.
- **Guest-lowered rlimits vs. tawcroot's own needs** (none of
  `setrlimit`/`prlimit64` is trapped):
  - `RLIMIT_AS`: an exec needs no room before the re-exec, like native
    (the `glycin_as*` cases). The new incarnation carries ~6.7 MiB of
    tawcroot `.bss` (4 MiB sigalt slab, 2 MiB path scratch, exec slots,
    title buffer), so a static exec needs ~7 MiB where native needs
    ~0.15, a dynamic one ~12 vs ~3 (x86_64 host); short of that the
    loader exits (70: stack) instead of execve failing. Handler-side
    mappings degrade: rtnl scratch `-ENOBUFS`, `/proc` maps shadow
    `-ENOMEM`, seqlock wipe page falls back to the plain counter.
  - `RLIMIT_NOFILE`: a rootfs-mode re-exec takes its fds at ≥ 1000 over from the image before it (`fdtab.h`), so a low soft limit no longer kills it as long as three fds are free (native needs none). What has to be opened by path still can't be reserved below a limit of ~1001: exit 91 after a `chroot` or for a replaced bind source.
  - `RLIMIT_FSIZE`: the exec state memfd is a file, so a limit below its
    size (path + argv + envp + extras, usually a few KiB) kills the
    exec with `SIGXFSZ`.
- **Fork during a seqlock write can hang the child on pre-4.14
  kernels.** Identity, the guest SIGSYS action and the root view
  (path.c, written by `chroot`) are sequence locks; a fork while
  another thread is mid-write leaves the child's sequence odd. The child
  repairs it (`include/seqlock.h`; the view rolls back to the pre-chroot
  one), but only where `MADV_WIPEONFORK` (4.14) lets it tell an
  inherited write from a live one.
- **Pre-4.11 kernels (Android 11 on 4.9) are untested.** `statx` is
  emulated from `newfstatat` there (wmww/tawc#30, covered by the
  `androidfilter_nostatx` smoke and `test_prod_no_statx`); every other
  raw syscall tawcroot issues is ≤3.19 or has its own ENOSYS path, and
  `SECCOMP_RET_KILL_PROCESS` (4.14) degrades to kill-thread, only on the
  arch-mismatch path. No such device is available.

## ZeroTier network policy

`src/net_policy.c` enforces TAWC's per-distro ZeroTier policy (`<appData>/distros/<id>/netpolicy`, format in `include/net_policy.h`, design in [../zerotier.md](../zerotier.md)): at inet `connect`, addressed `sendto`/`sendmsg`/`sendmmsg` (`sendmmsg` is trapped only for this) and `accept`, it refuses, ties to the tunnel interface (`SO_BINDTOIFINDEX`) and binds the source, or protects from the VPN via netd's `fwmarkd`; rtnetlink replies are filtered for route-all distros. No file, no effect beyond one failed `openat` per such call. With `-d` a guest and everything it starts follows `netpolicy-direct` next to it instead ([../sync.md](../sync.md), "ZeroTier"); the flag travels in exec_state. Unit tests: `tests/unit/test_net_policy.c`; `-d` is covered by `prod_direct_policy`.

## Accepted syscall-fidelity divergences

Deliberate departures from kernel semantics, each judged not worth the
cost of faithful emulation. Re-litigate only if a real guest trips over
one.

- **A directory swapped for a link to its own host path** still answers in a process that used it before: `/a/b/c` in use, `/a/b` moved away and replaced by a link that names the new place by its *host* path. The guest has no such path (`-ENOENT`), but the walk finds the remembered directory there (path-translation.md "The last directories are remembered"). Only ever that directory.
- **A pure `sigaction` query** (NULL `act`) of any signal but SIGSYS isn't trapped, so its `sa_mask` lacks a SIGSYS bit the guest asked for; the `oldact` of a call that sets shows it (sigsys-handler.md).
- **Calls handed off to guest context run at a tawcroot PC**
  (sigsys-handler.md §"Blocking calls"): during the wait, async
  handlers see tawcroot registers, and `pthread_cancel` of a thread
  blocked there acts when the call returns. Affects the handoff users
  listed there (x86 legacy waits, blocking `connect`/`send*`,
  FIFO/tty opens, termios2 sets, SysV waits), not the rewound masked
  waits or untrapped calls. With no handoff slot left, pure waits
  return `-EINTR` early. A nested handoff deeper than 8 on one thread
  (handlers interrupting waits that make blocking calls themselves)
  loses its outermost slot.
- **`accept4`'s peer address is the kernel's** (it is a plain handoff, so it blocks in guest context; trapped at all only so the net policy can drop a connection that came in outside loopback and the distro's ZeroTier networks): a client that bound a pathname shows its host spelling, like `recvfrom`'s source; `getpeername` reverse-translates.
- **SysV IPC** comes from the per-rootfs broker (ipc-broker.md
  §"Divergences"): objects last the app session, a guest `munmap` of
  an attach isn't counted as a detach, `GETNCNT`/`GETZCNT` count all
  waiters of a set, no waiter fairness, `/proc/sysvipc` isn't listable.

- **`statx()` reports `STATX_MNT_ID` even on pre-5.8 kernels** (extra
  fidelity). When the guest asks for it and the kernel returns neither
  mount-id bit, `tawcroot_statx_fill_mnt_id` (syscalls_stat.c)
  O_PATH-opens the target and parses `mnt_id:` from
  `/proc/self/fdinfo/<fd>`. systemd ≥260 EUNATCHes without the bit,
  which bricked Debian sid on 5.4 devices (notes/installation.md
  "Debian sid: keep full systemd out"). The `/dev/shm` synthesizers fill
  it too. The leaf re-open is O_NOFOLLOW and guarded by a dev/ino match
  against the statx result, so a racing leaf swap skips the fill rather
  than mislabel it. Best-effort; zero cost on ≥5.8. `MNT_ID_UNIQUE` is
  not synthesized.
- **Pre-4.11 `statx` fallback** (`tawc_statx`): the first `ENOSYS`
  latches a per-image flag and later calls convert `newfstatat`, so
  guests see `STATX_BASIC_STATS` only (no btime or attributes) plus the
  fdinfo mount id.
- **Guest seccomp installs are fake-accepted, not applied.**
  `seccomp(SET_MODE_STRICT|FILTER)` / `prctl(PR_SET_SECCOMP)` validate
  arguments with the kernel's EFAULT/EINVAL shapes, install nothing and
  succeed (syscalls_control.c). Honest stacking can't work (a guest
  filter would kill or short-circuit the handler's own raw syscalls),
  and `-EPERM` broke openssh ≥ portable commit `7ab700f170`, which makes
  sandbox-install failure fatal preauth. So a guest asking for
  confinement gets none, sshd's privsep sandbox included; a rootfs is
  one security principal anyway (overview.md §"What it explicitly is
  not"). The insn array is checked for readability, not verified.
  `SECCOMP_FILTER_FLAG_NEW_LISTENER` stays an honest `-EPERM`;
  `PR_GET_SECCOMP` passes through.
- **The uevent netlink monitor is a silent AF_UNIX stub.**
  `NETLINK_KOBJECT_UEVENT` sockets are EACCES for `untrusted_app`, and
  libudev treats a NULL monitor as fatal (which took down SDL3's whole
  `SDL_Init`). Only after the kernel refuses, `handle_socket`
  substitutes an AF_UNIX datagram socket bound to an abstract
  `TAWC_STUB_UEVENT` name (rtnl_emu.h), fakes `bind()` of a
  `sockaddr_nl` and reports one from `getsockname()`. Consumers see zero
  devices and no hotplug events — truthful for an app uid. Covered by
  `test_prodenv_uevent_socket_stub` and a hosted test.
- **The hostname is `/etc/hostname`** (uts.c). Android's kernel name is
  always `localhost`, so `uname(2)` and `/proc/sys/kernel/hostname`
  substitute the file's, read on every call (edits apply at once; a
  guest chroot sees its own). Missing or invalid: the kernel's name.
  `sethostname` stays denied; edit the file.
- **NETLINK_ROUTE is emulated where Android denies it** (rtnl_emu.c).
  Apps get EACCES for rtnetlink `bind()` and `RTM_GETLINK`, which broke
  `getifaddrs()`/`if_nameindex()`, Go's `net.Interfaces`, Chromium and
  libtorrent. A once-per-process probe decides; if denied, the socket is
  a `TAWC_STUB_RTNL` AF_UNIX stub from birth. Sends are relayed through a
  private real netlink socket; only a refused `RTM_GETLINK` is
  synthesized (from SIOCGIFNAME/FLAGS/MTU; no MAC). Replies are queued
  before the send returns, repacked into page-sized datagrams, and come
  from a per-process writer whose name reads back as a kernel
  `sockaddr_nl`; only `nl_family` reads AF_UNIX. The stub is connected
  to that writer, which lifts the receiver's `max_dgram_qlen` limit (10
  on pre-6.5 kernels), so a reply is bounded by the writer's send
  buffer. The writer is an unreserved socket fd in the guest's table,
  one of only 255 writer names per network namespace; an exec (or the
  guest closing it) makes the stub reconnect, which drops unread
  replies. Gaps: no multicast (`ip monitor` fails), SOL_NETLINK
  setsockopts fail EOPNOTSUPP, write()/writev() on the stub are
  untrapped (EPIPE). Tests: hosted `test_rtnl_emu`,
  `test_prodenv_rtnl_interface_enumeration`.
- **Netdevice "get" ioctls retry on an inet socket.** Android allows
  SIOCGIF* only on inet sockets and glibc's `if_indextoname()` uses an
  AF_UNIX one; `handle_ioctl` (syscalls_ioctl.c) retries those commands
  once on a transient AF_INET socket after EACCES.
- **Read-only-bind errno shapes** (path-translation.md §"Read-only
  binds"): linkat with a *source* in an RO bind is `EXDEV` even
  same-fs (the host link would mint a writable rootfs-named hardlink to
  RO content); renameat into/out of an RO bind is `EROFS` where the
  kernel would say `EXDEV`; `open(missing, O_CREAT)` under an RO bind is
  `EROFS` even when the parent is missing.
- **Exec loader limits.** More than 16 PT_LOADs, a program-header table
  over 4 KiB, or an ET_EXEC `PT_INTERP` are `ENOEXEC` (the kernel runs
  them); the guest stack is mapped up front at `RLIMIT_STACK` (8 MiB by
  default; stack-clash-probed frames such as coreutils `wc`'s 256 KiB
  buffer need real room), capped at 1 GiB so "unlimited" is not, and at
  most half the room a finite `RLIMIT_AS` leaves (floor 128 KiB), as a
  native stack could grow only that far; raising the limit after exec
  does not grow it; scripts
  on a `noexec` mount still run (only what the loader maps is checked).
- **`execveat(AT_SYMLINK_NOFOLLOW)` → `-ENOSYS`** (exec_handler.c).
  Nothing we run uses it (`fexecve(3)` is AT_EMPTY_PATH), and ENOSYS is
  safer than silently following. If a caller appears: NOFOLLOW-translate,
  leaf `fstatat`, symlink → ELOOP.
- **SIGSYS-blocked shadow limits.** The per-thread "guest blocked
  SIGSYS" bit is a flat 256-entry tid table (signal_shadow.h): past 256
  concurrent threads with SIGSYS blocked, new entries are dropped and
  their readback omits SIGSYS. A fork child inherits the parent's table,
  so kernel tid reuse in the child can read one stale bit until that
  thread's first `rt_sigprocmask`.
- **Undersized `sigaltstack`s are substituted.** A guest altstack below
  `TAWC_SIGALT_MIN` is replaced by a 16 KiB slot from a 256-slot slab
  (sigsys-handler.md §"Handler stack budget"), so the guest's own
  handlers run there too; readback is faithful, but a handler checking
  its SP against its buffer would notice. Threads without an altstack
  get a fallback slot at their first trap. The known slot leaks and the
  two accepted vfork/SS_AUTODISARM corner cases are listed at the top of
  `sigalt.c`; all are bounded by the fallback (slab exhausted → guest
  stack as-is).
- **Freed-but-still-registered altstacks get written.** `SA_ONSTACK`
  means every trapped syscall writes the guest's altstack, so freeing
  the buffer without `SS_DISABLE` corrupts that memory. Guest bug; Go,
  Rust std and Python's faulthandler disable first.
- **Path-scratch pool can in principle livelock.** A handler chain holds
  3–5 of the 128 slots while acquiring more, and acquire spins on
  exhaustion. Theoretical at realistic thread counts; build with
  `-DTAWCROOT_SCRATCH_DEBUG_SPIN_TRAP=<n>` to trap the spin.
- **After a chroot that leaves the program outside the new root**,
  `/proc/self/exe` still reads as its old path (like the kernel's), but
  opening or exec'ing the link looks that path up in the new root, where
  the kernel would reach the old file.
- **`..` after a link that leaves the view is `-ENOENT`.** Links inside
  a bind name host paths; when one leads outside the view, its parent
  has no guest name (path-translation.md §"The walk").
- **`/proc` magic links are contained.** Resolving *through* `root`, `cwd`, or another process's `fd`/`map_files` to a target outside the view is `-ENOENT` where the kernel would hand over the host inode, and our own `root`, or another app process's whose kernel root is `/`, resolves to the guest root (what a real chroot answers). See path-translation.md §"`/proc` magic-link containment".
- **Cross-process `/proc/<pid>/*` is not reverse-translated.** Only the
  caller's own /proc views are shadowed or synthesized; another guest
  process's maps/cwd/exe/fd *read* as host paths (resolving through them
  is contained, above), including `/proc/<pid>/root` of an
  emulated-chroot'd guest. Same-uid processes can read each other's
  /proc anyway, so this leaks nothing. `comm`/`cmdline`/`environ` *are*
  kernel-truthful: the loader rewrites the pre-sized kernel arg region
  in place and sets `PR_SET_NAME` (proctitle.h), so `ps`/`pgrep`/`pkill`
  see guest names (an exec within a few bytes of the argv+envp limit
  keeps its cmdline short by those bytes, since tawcroot's re-exec
  costs slightly more than the guest's exec). Cross-process `/proc/<pid>/exe` stays
  libtawcroot.so: `PR_SET_MM_EXE_FILE` needs CAP_SYS_RESOURCE, and the
  exec handler re-execs through `/proc/self/exe`.
- **`security.capability` xattrs cannot be written.** SELinux denies
  `untrusted_app` CAP_SETFCAP, so the xattr returns EPERM; pacman's
  libarchive degrades it to a per-file warning (`newuidmap`,
  `gst-ptp-helper`) and `setcap` scriptlets fail. Do **not** make
  `setxattr` lie: the bit isn't on disk and no exec-time capability
  layer could back the lie. Workloads that need file caps use the
  debug-only `chroot` method.
- **x86_64 legacy syscalls without a handler are `-ENOSYS`.** Bionic
  never issues them, so Android's filter RET_TRAPs them, but x86_64
  glibc/musl do. The trap set was audited against the real emulator
  zygote filter (`test_prodenv_legacy_nr_trapset_audit`, fixture
  `dynamic_legacy_nr_probe`; the filter can't be dumped without
  `CONFIG_CHECKPOINT_RESTORE`). Each handled one forwards to its modern
  sibling (syscalls_legacy_x86.c, plus `getpgrp`/`time`/`alarm` in
  syscalls_control.c); the waiting ones (`poll`, `select`,
  `epoll_wait`, `pause`, `accept`) are handoffs. `fork` is a handoff too;
  `vfork` stays unhandled (a handoff can't share the parent's stack;
  libcs use `clone`). Extend the
  prodenv probe first if the emulator misbehaves; aarch64 never had
  these numbers.

## Future work

Deferred ideas, none scheduled. Policy: no alternative code paths keyed
on kernel version unless required for correctness or backed by a large
profiled win.

- **io_uring interception.** `io_uring_setup`/`enter`/`register` are
  `-ENOSYS` (syscalls_control.c) so guests fall back to plain syscalls;
  passing io_uring through would let path-bearing SQEs bypass
  translation. If a workload needs it: trap setup/register/enter plus
  ring mmap, reject `IORING_SETUP_SQPOLL`, rewrite path-bearing SQE
  operands to owned translated buffers freed on CQE, and treat unknown
  opcodes as explicit decisions. Roughly 500–1000 LOC in its own file.
- **More `/proc` shadows** (proc_shadow.c), only when a workload needs
  one. A classifier kind plus a content synthesizer covers open and the
  stat/statx/access surface (Android denies `getattr` as well as `read`;
  LibreOffice's `oosplash` only stats `/proc/version`). Shadowed today:
  `<pid>/maps`, `<pid>/mountinfo` and `mounts` (below), `sys/kernel/overflow{uid,gid}`, `bus/pci/devices`,
  `stat` (synthesized btime and idle-only cpu line; procps needs
  btime), `version`, `uptime`, `loadavg`, `sys/kernel/hostname`. Denied and unshadowed, no one
  has asked: `cmdline`, `filesystems`, `sys/kernel/osrelease`,
  `kallsyms`, `modules`, `vmstat`.
  The mount list (`tawcroot_proc_mounts_rewrite`, 2026-12-17): `/` is the mount the rootfs lies on, then the mounts in view at their guest paths; a bind that is no mount of its own isn't listed. Before, a guest saw Android's table, whose `/` is a read-only system partition. GIO looks up a file's mount where `st_dev` changes going up, so it called everything outside the external binds read-only: Files refused every copy, move and new file in `~/` ("The destination is read-only"), while `~/Downloads`, a bind with a device of its own and no entry, worked. The result is a memfd, so a program that polls the file for changes never sees one.
- **Path-component negative cache** (perf): the walk remembers its last 16 parent directories per process and confirms each use with one `fstatat` (path-translation.md); a cache without that call would save it too. The yoro1836 fork has one (a4a9abcc, f6d9e00d): a `MAP_SHARED` table beside the link store keyed by host-path hashes, every namespace mutation stamping the name, a flush at each top-level start; 17-40% on filesystem-heavy work on an S24. Not taken: changes the app's own code makes in a running distro (they would resolve a stale prefix on the host), every mutation path stamping, and a fixed list of "plain" directories per process has the same hole for as long as the process lives.
- **fd-provenance table** (perf): avoid the `/proc/self/fd/<n>` readlink of each dirfd lift (one per fd-relative call since the leaf shortcut). The fork's 3488d3d6 caches fd → guest path, revalidated by `fstat` dev/ino and the negative cache's stamps, so it comes after that.
- **Link-object inode set** (perf): fd stats of an nlink-1 regular file on the store's fs readlink `/proc/self/fd` to spot emulated-hardlink objects (`stat_fd`), so every `fstat` in `tar`/`grep -r` pays it once the store exists. The fork's c871b921 keeps a shared set of object inodes (filled before `link_new`'s rename, seeded by one scan of `link/`) and skips the readlink for inodes outside it.
- **aarch64 syscall-site rewriting** (perf, risky): the fork (fc102ca6, 2573c40b, 1e0aff46) patches hot `mov x8, #nr; svc #0` sites in file-backed text into branches to a stub that calls the dispatcher directly, skipping signal delivery (0.82-0.88x on find/ls/stat/tar). It rewrites guest code at run time: execmem/execmod and W^X, signal masking around the direct call, sites shared by JIT or self-modifying code, and debuggers or unwinders meeting a `b` where an `svc` was.

Considered and rejected — don't re-propose without new evidence:

- **`PR_SET_SYSCALL_USER_DISPATCH`** instead of seccomp-BPF: arm64 doesn't have it (checked in 5.15, 6.12 and 6.17: it needs `CONFIG_GENERIC_ENTRY`), and BPF evaluation is cheap next to SIGSYS delivery.
- **`openat2(RESOLVE_IN_ROOT)` (5.6+) as a resolver fast path**: tried
  and reverted — it re-roots cross-bind absolute symlink targets at the
  bind src dirfd (broke `/system/lib64` → `/apex` bionic). See
  `include/path_walk.h`.

## Confirmed environment

Verified on the primary test device (OnePlus 9, Android 14, API 34,
kernel 5.4.284):

- `Seccomp: 2` — the zygote filter is active in app processes.
- `execveat` and `MAP_FIXED_NOREPLACE` (4.17+) are present.
- No `openat2` (5.6): the manual symlink walk is the only path anyway.
- `PR_SET_NO_NEW_PRIVS` and `seccomp(SECCOMP_SET_MODE_FILTER)` work from
  the `untrusted_app` domain without `CAP_SYS_ADMIN`.
- Executing from `nativeLibraryDir` (`apk_data_file`) works.
- A path-resolving trapped `openat` uses ~6.2 KiB below SP (~4.5 KiB
  kernel frame, no SVE, plus the handler).

## Maintenance contract

- The C is ours; keep it small. **Production has no third-party deps**:
  no libc, cleat or STC. cleat (pinned in `deps/deps.list`) is linked
  only into the `tests` runner.
- Don't add a libc, runtime or container library to production. Build
  structures at init from flat C arrays, or extract a pure helper and
  unit-test it. The bind table is the example.
- A new trapped syscall needs its dispatch registration (the filter is
  generated from the dispatch table, plus any `tawcroot_dispatch_trap_if`
  argument predicate), hosted tests for its logic, and a testhost smoke
  row only if it needs the real trap path (testing.md, placement rule).
- No test argv branches in production `main.c`: test-only entry code
  lives under `tests/testhost/src/` behind `-DTAWCROOT_TESTHOST`.
- The SIGSYS handler stays freestanding, allocation-free and libc-free.
  If a feature needs a container in the handler, build it at init and
  have the handler read a flat view.
- Update these notes when the design shifts.
