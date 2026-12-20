# Perf baselines

Recorded runs of `run-perf.sh` so future runs can be compared against
something. Rerun with the same config and append a new section; flag
anything that moves a lot (say >25% on a median) without a known cause.
Raw TSVs live in `build/tawcroot-perf/` (not committed).

Medians are the number to compare; see README.md "Reading results".

## 2026-06-10 host x86_64

- Host: AMD Ryzen AI 9 HX 370, dev laptop.
- Config: `--iterations 50000 --rounds 20 --interleave`, minimal
  rootfs (empty dir + `tmp/`), static musl bench binary.
- tawcroot: host build @ git 164f80b (+ working tree), UBSan-instrumented
  (the old default), so pessimistic for tawcroot.
- proot v5.3.1-99a84175 (seccomp accelerator on), runsc
  release-20260520.0 rootless, both from `build/tawcroot-perf/tools/`.
- chroot mode skipped (no root).

Median ns_per_op:

| benchmark           | native  | tawcroot | proot   | gvisor    |
|---------------------|--------:|---------:|--------:|----------:|
| getpid              |      73 |      126 |      80 |       958 |
| stat                |     352 |    2,285 |  17,109 |     5,268 |
| open_read_close     |     552 |    2,300 |   7,879 |    13,814 |
| readdir_entries     |      43 |       60 |      90 |       238 |
| create_write_unlink |   2,880 |    6,454 |  16,138 |    27,893 |
| fork_exec_wait      | 165,430 |  407,786 | 379,614 | 1,476,076 |

Expected shape, for spotting regressions:

- Path syscalls (`stat`, `open_read_close`, `create_write_unlink`):
  tawcroot ~2-7x native and 2.5-7x faster than proot. This is the
  core win of SIGSYS dispatch over ptrace; if tawcroot drifts toward
  proot here, something in the handler hot path regressed.
- `fork_exec_wait`: tawcroot ~2.5x native, slightly (~7%) behind
  proot. Known structural cost: each guest execve re-execs tawcroot
  itself and rebuilds runtime state in the child, vs proot's
  long-lived tracer + tiny loader stub. Was 476µs in a May 2026 run
  with the same config; improvements here are real, big increases
  are regressions in the exec/state-handoff path.
- `getpid`: untrapped; measures BPF filter evaluation only
  (~50ns over native from the IP-allowlist prelude + linear JEQ
  chain). Sanity check, not a comparison.
- `readdir_entries`: near-native for everyone; tawcroot pays a
  little for dirent filtering.

## 2026-12-07 — trapped fork (branch tawcroot-ipc-and-blocking)

Host x86_64, uninstrumented builds, static guest. Fork-like `clone` is
now trapped (the child drops its parent's IPC broker connection before
any guest code; notes/tawcroot/ipc-broker.md).

| workload | main | branch |
|---|---|---|
| fork + `_exit` + wait (3000×) | ~139 µs | ~150 µs (native 64) |
| run-perf `fork_exec_wait` | ~425 µs | ~465 µs |
| `open_read_close`, `stat`, `getpid` | — | unchanged (within noise) |

The extra ~8–10 µs per fork is the trap's signal round trip plus
copy-on-write faults on the handler stack in parent and child.

## 2026-12-19 host x86_64: ports from the yoro1836 fork

- Host: dev VM (KVM, 24 vCPUs, AMD Ryzen AI MAX+ 395), `tawc-build` image (gcc 14), static glibc bench, uninstrumented `make ABI=host UBSAN=` builds.
- Rootfs on a container tmpfs with a link store directory beside it (the repo's virtiofs costs ~140 us per native `open`, which hides everything). Both builds and the bench copied into the tmpfs, `taskset -c 23`.
- `--modes tawcroot,tawcroot-b --interleave`, 50,000 iterations; other jobs shared the machine.
- Noise from two A/A runs: B/A of 25th percentiles within +-3.6%, of medians within +-4.4%. Below ~5% read "no change".

Base (fe43ea71) and all ports against native, medians of 20 rounds, ns/op (two sessions; native medians moved up to 7% between them, so compare these columns loosely and use the A/B ratios below):

| workload | native | base | all ports |
|---|---:|---:|---:|
| getpid | 47 | 47 | 48 |
| getuid (trap floor) | 47 | 765 | 740 |
| stat | 899 | 3,948 | 3,505 |
| fstat | 445 | 2,891 | 2,400 |
| stat_deep | 978 | 5,761 | 5,430 |
| stat_relative | 700 | 4,192 | 3,717 |
| fstatat_dirfd | 711 | 4,612 | 3,130 |
| fstatat_dirfd_lib | 667 | 5,675 | 3,198 |
| openat_dirfd | 789 | 5,481 | 4,009 |
| llistxattr | 401 | 3,652 | 2,955 |
| open_read_close | 1,170 | 4,477 | 4,465 |
| create_write_unlink | 5,226 | 11,877 | 11,575 |
| readdir_links (per pass) | 5,185 | 11,492 | 10,888 |
| fork_exec_wait | 365,412 | 641,848 | 630,301 |

Each port against the build before it (B/A of 25th percentiles, 30 rounds), and syscalls per operation from `strace -f -c` (guest call + handler syscalls + `rt_sigreturn`):

| change | moved | B/A | syscalls/op |
|---|---|---:|---|
| usercopy addresses the cached tgid | every guest copy | in noise | stat 11 -> 9, fstat 6 -> 5 |
| `/proc` prefilter on the last component | fstatat_dirfd_lib | 0.85, 0.82 | 10 -> 9 |
| dirfd leaf shortcut | fstatat_dirfd, _lib, openat_dirfd | 0.78, 0.75, 0.74 | 9 -> 6, 9 -> 6, 11 -> 8 |
| xattr by host path | llistxattr | 0.85 | 8 (cheaper lookup) |
| getdents by `fstat` device | readdir_links | 0.90 | same (readlink -> fstat) |
| stat into the guest buffer (measured, not taken: a racing unmap would kill the process instead of giving EFAULT) | stat, fstat, stat_relative, fstatat_dirfd | 0.94, 0.90, 0.95, 0.93 | -1 each |

All of them (stat into the guest buffer included) against the base, 40 rounds (B/A of 25th percentiles; medians agree within 3%):

| workload | B/A | syscalls/op |
|---|---:|---|
| stat | 0.92 | 11 -> 8 |
| fstat | 0.88 | 6 -> 4 |
| stat_deep | 0.97 | 16 -> 13 |
| stat_relative | 0.89 | 12 -> 9 |
| fstatat_dirfd | 0.69 | 11 -> 5 |
| fstatat_dirfd_lib | 0.58 | 12 -> 5 |
| openat_dirfd | 0.78 | 12 -> 8 |
| llistxattr | 0.80 | 9 -> 8 |
| readdir_links | 0.93 | 21 -> 18 |
| getuid, open_read_close, create_write_unlink, fork_exec_wait | 1.00 +- noise | open_read_close 12 -> 11, create_write_unlink 21 -> 19 |

The per-prefix `readlinkat` of the walk (4 for `stat`, 9 for `stat_deep`) is now the largest handler cost on absolute paths; the fork's shared path cache removes it (notes/tawcroot/status.md, Future work).

## 2026-12-19 device, Lenovo Tab P11 Pro Gen 2 (MediaTek, Android 14), real workloads

Debian sid (release app, Test distro), yoro1836's `macro.sh` workloads run from a terminal tab (`pacman` ones replaced by `dpkg -L` of every package), pinned to core 5 (Cortex-A78) with `taskset`, 7 runs, median ms. Before: 1.31.1 (no speed-ups, controller bind off). After: 1.32.0 (the five ported speed-ups, controller bind on). Unpinned runs on this tablet swing between two speeds (grep_tree about 230 or 280 ms in one run), so only pinned numbers are compared.

| workload | before | after | after/before |
|---|---:|---:|---:|
| find_usr | 91 | 71 | 0.78 |
| ls_lR_usr_lib | 152 | 138 | 0.91 |
| stat_many | 66 | 58 | 0.88 |
| grep_tree | 244 | 203 | 0.83 |
| tar_usr_share | 341 | 281 | 0.82 |
| dpkg_L | 71 | 70 | 0.99 |
| bash_startup_x50 | 213 | 213 | 1.00 |
| sed_awk_pipe | 69 | 68 | 0.99 |
| spawn_true_x100 | 289 | 356 | noisy (two speeds within one run) |
