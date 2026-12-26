/* Unit tests for the cBPF builder (filter_build.c): run the generated
 * program through a small interpreter and compare it with a direct
 * statement of the policy, over the real registration list. */

#include <cleat/test.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>

#include "dispatch.h"
#include "filter_build.h"
#include "ioctl_cmds.h"
#include "sysnr.h"

#define BPF_BAD 0xfffffffeu
#define ENOSYS_RET (SECCOMP_RET_ERRNO | 38)
#define TRAP       (SECCOMP_RET_TRAP | TAWCROOT_TRAP_DATA)
#define STUB  0x40006789abcdef00ULL
#define STUB2 0x40006789abcdf040ULL

/* Interpreter for the subset the builder emits. *steps counts executed
 * instructions; *loads_other is set when anything but nr/arch is
 * loaded on the path (the kernel's action cache then gives up). */
static uint32_t run(const struct sock_filter *prog, size_t len,
		    const struct seccomp_data *d, int *steps, int *loads_other)
{
	uint32_t A = 0;
	size_t pc = 0;
	int st = 0, other = 0;
	while (pc < len) {
		const struct sock_filter in = prog[pc++];
		st++;
		switch (in.code) {
		case BPF_LD | BPF_W | BPF_ABS:
			if (in.k + 4 > sizeof *d || in.k % 4) return BPF_BAD;
			memcpy(&A, (const char *)d + in.k, 4);
			if (in.k != offsetof(struct seccomp_data, nr) &&
			    in.k != offsetof(struct seccomp_data, arch))
				other = 1;
			break;
		case BPF_JMP | BPF_JA:
			pc += in.k;
			break;
		case BPF_JMP | BPF_JEQ | BPF_K:
			pc += A == in.k ? in.jt : in.jf;
			break;
		case BPF_JMP | BPF_JGE | BPF_K:
			pc += A >= in.k ? in.jt : in.jf;
			break;
		case BPF_JMP | BPF_JGT | BPF_K:
			pc += A > in.k ? in.jt : in.jf;
			break;
		case BPF_ALU | BPF_AND | BPF_K:
			A &= in.k;
			break;
		case BPF_JMP | BPF_JSET | BPF_K:
			pc += (A & in.k) ? in.jt : in.jf;
			break;
		case BPF_RET | BPF_K:
			if (steps) *steps = st;
			if (loads_other) *loads_other = other;
			return in.k;
		default:
			return BPF_BAD;
		}
	}
	return BPF_BAD;
}

static int pred_holds(const tawcroot_trap_pred *p, uint32_t v)
{
	switch (p->op) {
	case TAWC_TRAP_ARG_GE:      return v >= p->k;
	case TAWC_TRAP_ARG_EQ:      return v == p->k;
	case TAWC_TRAP_ARG_MASK_EQ: return (v & p->k2) == p->k;
	case TAWC_TRAP_ARG_RANGE:   return v >= p->k && v <= p->k2;
	}
	return 0;
}

/* The policy, stated directly. */
static uint32_t reference(const struct tawcroot_trap *t, size_t n,
			  uint64_t stub, uint32_t arch,
			  const struct seccomp_data *d)
{
	if (d->arch != arch) return SECCOMP_RET_KILL_PROCESS;
	if (arch == AUDIT_ARCH_X86_64 && (uint32_t)d->nr >= 0x40000000u)
		return ENOSYS_RET;
	for (size_t i = 0; i < n; i++) {
		if (t[i].nr != d->nr) continue;
		int hit = t[i].n_preds == 0;
		for (int j = 0; j < t[i].n_preds; j++) {
			const tawcroot_trap_pred *p = &t[i].preds[j];
			uint64_t w = d->args[p->arg];
			uint32_t v = (uint32_t)w;
			if (p->op == TAWC_TRAP_ARG_NONNULL_OUTSIDE)
				hit |= w != 0 && (w < p->lo || w >= p->hi);
			else if (p->op == TAWC_TRAP_ARG_NONNULL)
				hit |= w != 0;
			else if (p->op == TAWC_TRAP_ARG_BITS_CLEAR)
				hit |= (v & p->k) == 0;
			else if (pred_holds(p, v))
				hit = 1;
		}
		if (!hit) return SECCOMP_RET_ALLOW;
		return d->instruction_pointer == stub ||
		       d->instruction_pointer == STUB2 ? SECCOMP_RET_ALLOW
						       : TRAP;
	}
	return SECCOMP_RET_ALLOW;
}

static const uint64_t ALLOW_IPS[] = { STUB, STUB2 };

static struct sock_filter g_prog[BPF_MAXINSNS];

static long build_into(struct sock_filter *prog,
		       const struct tawcroot_trap *t, size_t n, uint32_t arch)
{
	return tawcroot_build_filter(prog, BPF_MAXINSNS, t, n, ALLOW_IPS, 2,
				     arch);
}

static long build(const struct tawcroot_trap *t, size_t n, uint32_t arch)
{
	return build_into(g_prog, t, n, arch);
}

/* The production trap set, as filter.c assembles it. */
static size_t real_traps(struct tawcroot_trap *out, size_t cap)
{
	tawcroot_dispatch_init();
	int nrs[TAWCROOT_DISPATCH_MAX];
	size_t n = tawcroot_dispatch_trap_list(nrs, TAWCROOT_DISPATCH_MAX);
	for (size_t i = 0; i < n && i < cap; i++)
		tawcroot_dispatch_trap(nrs[i], &out[i]);
	return n;
}

static const uint64_t IPS[] = {
	STUB, STUB + 2, STUB - 4, (STUB & 0xffffffffu) | (1ULL << 40),
	STUB & 0xffffffff00000000ULL, STUB2, STUB2 + 4,
	(STUB2 & 0xffffffffu) | (STUB & 0xffffffff00000000ULL),
};
static const uint64_t ARGS[] = { 0, 7, 17, 999, 1000, 1001, 0xffffffffu,
				 0x100000000ULL | 1000, 0x7f0000000000ULL, 31 };

/* Every registered nr and its neighbours, each IP, each argument shape,
 * both arches' prologues: program == reference. */
test(filter_matches_policy_for_registered_set)
{
	static struct tawcroot_trap t[TAWCROOT_DISPATCH_MAX];
	size_t n = real_traps(t, TAWCROOT_DISPATCH_MAX);
	test_true(n > 50);

	const uint32_t arches[] = { AUDIT_ARCH_X86_64, AUDIT_ARCH_AARCH64 };
	long mismatches = 0, checked = 0;
	for (size_t a = 0; a < 2; a++) {
		long len = build(t, n, arches[a]);
		test_true(len > 0);
		for (size_t i = 0; i < n; i++) {
			for (int dn = -1; dn <= 1; dn++) {
				struct seccomp_data d = {
					.nr = t[i].nr + dn, .arch = arches[a],
				};
				for (size_t ip = 0; ip < sizeof IPS / 8; ip++)
				for (size_t g = 0; g < sizeof ARGS / 8; g++)
				for (int k = 0; k < 6; k++) {
					d.instruction_pointer = IPS[ip];
					memset(d.args, 0, sizeof d.args);
					d.args[k] = ARGS[g];
					uint32_t want = reference(t, n, STUB,
								  arches[a], &d);
					uint32_t got = run(g_prog, (size_t)len,
							   &d, 0, 0);
					mismatches += want != got;
					checked++;
				}
			}
		}
	}
	test_int_eq(mismatches, 0);
	test_true(checked > 10000);
}

/* What the kernel's action cache needs: every untrapped nr reaches
 * ALLOW having loaded only arch and nr; a trapped one never does.
 * Also bounds the walk for kernels without the cache. */
test(filter_untrapped_numbers_are_constant_allow)
{
	static struct tawcroot_trap t[TAWCROOT_DISPATCH_MAX];
	size_t n = real_traps(t, TAWCROOT_DISPATCH_MAX);
	long len = build(t, n, AUDIT_ARCH_X86_64);
	test_true(len > 0);

	int max_untrapped = 0, max_trapped = 0;
	for (int nr = 0; nr < TAWCROOT_DISPATCH_MAX; nr++) {
		struct seccomp_data d = { .nr = nr, .arch = AUDIT_ARCH_X86_64,
					  .instruction_pointer = STUB + 2 };
		int steps = 0, other = 0;
		uint32_t r = run(g_prog, (size_t)len, &d, &steps, &other);
		int trapped = tawcroot_dispatch_get(nr) != NULL;
		if (!trapped) {
			test_int_eq(r, SECCOMP_RET_ALLOW);
			test_int_eq(other, 0);
			if (steps > max_untrapped) max_untrapped = steps;
		} else {
			test_int_eq(other, 1);
			if (steps > max_trapped) max_trapped = steps;
		}
	}
	printf("    %zu traps, %ld insns; worst path untrapped %d, trapped %d\n",
	       n, len, max_untrapped, max_trapped);
	test_true(max_untrapped <= 24);
	test_true(max_trapped <= 64);
}

/* Spot-check the registered predicates themselves. */
test(filter_registered_predicates)
{
	static struct tawcroot_trap t[TAWCROOT_DISPATCH_MAX];
	size_t n = real_traps(t, TAWCROOT_DISPATCH_MAX);
	long len = build(t, n, AUDIT_ARCH_X86_64);
	struct seccomp_data d = { .arch = AUDIT_ARCH_X86_64,
				  .instruction_pointer = STUB + 2 };
	d.nr = TAWC_SYS_close;
	d.args[0] = 999;
	test_int_eq(run(g_prog, (size_t)len, &d, 0, 0), SECCOMP_RET_ALLOW);
	d.args[0] = 1000;
	test_int_eq(run(g_prog, (size_t)len, &d, 0, 0), TRAP);
	d.nr = TAWC_SYS_getsockopt;
	d.args[1] = 1;   /* SOL_SOCKET */
	d.args[2] = 4;   /* SO_ERROR */
	test_int_eq(run(g_prog, (size_t)len, &d, 0, 0), SECCOMP_RET_ALLOW);
	d.args[2] = 17;  /* SO_PEERCRED */
	test_int_eq(run(g_prog, (size_t)len, &d, 0, 0), TRAP);
	/* mmap: only fds at or above the reserved floor (V4L2 buffers);
	 * anonymous maps pass fd -1. */
	memset(d.args, 0, sizeof d.args);
	d.nr = TAWC_SYS_mmap;
	const struct { uint64_t fd; uint32_t want; } M[] = {
		{ 3, SECCOMP_RET_ALLOW }, { 999, SECCOMP_RET_ALLOW },
		{ 1000, TRAP }, { 0x7fffffff, TRAP },
		{ 0xffffffffu, SECCOMP_RET_ALLOW },
		{ 0xffffffffffffffffULL, SECCOMP_RET_ALLOW },
		{ 0x100000000ULL | 1000, TRAP },
	};
	for (size_t i = 0; i < sizeof M / sizeof M[0]; i++) {
		d.args[4] = M[i].fd;
		test_int_eq(run(g_prog, (size_t)len, &d, 0, 0), M[i].want);
	}
	/* What their handlers only forward stays native. */
	static const struct { int nr, arg; uint64_t v; uint32_t want; } P[] = {
		{ TAWC_SYS_dup, 0, 999, SECCOMP_RET_ALLOW },
		{ TAWC_SYS_dup, 0, 1000, TRAP },
		{ TAWC_SYS_dup, 0, 0xffffffffffffffffULL, TRAP },
		{ TAWC_SYS_dup3, 0, 999, SECCOMP_RET_ALLOW },
		{ TAWC_SYS_dup3, 0, 1000, TRAP },
		{ TAWC_SYS_dup3, 1, 999, SECCOMP_RET_ALLOW },
		{ TAWC_SYS_dup3, 1, 1000, TRAP },
		{ TAWC_SYS_dup3, 2, 02000000, SECCOMP_RET_ALLOW },
		{ TAWC_SYS_prctl, 0, 15, SECCOMP_RET_ALLOW },  /* SET_NAME */
		{ TAWC_SYS_prctl, 0, 22, TRAP },  /* SET_SECCOMP */
		{ TAWC_SYS_prctl, 0, 0x100000000ULL | 22, TRAP },
		{ TAWC_SYS_socket, 0, 1, SECCOMP_RET_ALLOW },  /* UNIX */
		{ TAWC_SYS_socket, 0, 2, SECCOMP_RET_ALLOW },  /* INET */
		{ TAWC_SYS_socket, 0, 16, TRAP },  /* NETLINK */
		/* rt_sigaction: queries, but for SIGSYS. */
		{ TAWC_SYS_rt_sigaction, 0, 10, SECCOMP_RET_ALLOW },
		{ TAWC_SYS_rt_sigaction, 0, 31, TRAP },
		{ TAWC_SYS_rt_sigaction, 0, 0x100000000ULL | 31, TRAP },
		{ TAWC_SYS_rt_sigaction, 1, 0x7f0000001000ULL, TRAP },
		{ TAWC_SYS_rt_sigaction, 1, 0x7f0000000000ULL, TRAP },
		{ TAWC_SYS_rt_sigaction, 2, 0x7f0000001000ULL,
		  SECCOMP_RET_ALLOW },
	};
	for (size_t i = 0; i < sizeof P / sizeof P[0]; i++) {
		memset(d.args, 0, sizeof d.args);
		d.nr = P[i].nr;
		d.args[P[i].arg] = P[i].v;
		test_int_eq(run(g_prog, (size_t)len, &d, 0, 0), P[i].want);
	}
	/* ioctl: every V4L2 ('V') cmd. */
	memset(d.args, 0, sizeof d.args);
	d.nr = TAWC_SYS_ioctl;
	d.args[1] = 0x80685600;   /* VIDIOC_QUERYCAP */
	test_int_eq(run(g_prog, (size_t)len, &d, 0, 0), TRAP);
	d.args[1] = 0xc0585611;   /* VIDIOC_DQBUF */
	test_int_eq(run(g_prog, (size_t)len, &d, 0, 0), TRAP);
	d.args[1] = 0xc0585711;
	test_int_eq(run(g_prog, (size_t)len, &d, 0, 0), SECCOMP_RET_ALLOW);
}

test(filter_x32_numbers_are_enosys)
{
	struct tawcroot_trap t[] = { { .nr = TAWC_SYS_openat } };
	struct seccomp_data d = {
		.nr = 0x40000000 | TAWC_SYS_openat, .arch = AUDIT_ARCH_X86_64,
		.instruction_pointer = STUB + 2,
	};
	long len = build(t, 1, AUDIT_ARCH_X86_64);
	test_int_eq(run(g_prog, (size_t)len, &d, 0, 0), ENOSYS_RET);
	d.nr = -1;
	test_int_eq(run(g_prog, (size_t)len, &d, 0, 0), ENOSYS_RET);
	/* arm64 has no such ABI: nothing to catch. */
	len = build(t, 1, AUDIT_ARCH_AARCH64);
	d.arch = AUDIT_ARCH_AARCH64;
	d.nr = 0x40000000 | TAWC_SYS_openat;
	test_int_eq(run(g_prog, (size_t)len, &d, 0, 0), SECCOMP_RET_ALLOW);
}

test(filter_predicates)
{
	struct tawcroot_trap t[] = {
		{ .nr = 3, .n_preds = 1,
		  .preds = { { TAWC_TRAP_ARG_GE, 0, 1000 } } },
		{ .nr = 55, .n_preds = 2,
		  .preds = { { TAWC_TRAP_ARG_EQ, 2, 17 },
			     { TAWC_TRAP_ARG_EQ, 1, 4 } } },
		{ .nr = 56, .n_preds = 1,
		  .preds = { { TAWC_TRAP_ARG_BITS_CLEAR, 0, 0x100 } } },
		{ .nr = 60, .n_preds = 2,
		  .preds = { { TAWC_TRAP_ARG_MASK_EQ, 1, 0x5600, 0xff00 },
			     { TAWC_TRAP_ARG_RANGE, 4, 1000, 0x7fffffff } } },
		{ .nr = 61, .n_preds = 2,
		  .preds = { { TAWC_TRAP_ARG_NONNULL, 1 },
			     { TAWC_TRAP_ARG_EQ, 0, 7 } } },
	};
	long len = build(t, 5, AUDIT_ARCH_X86_64);
	struct seccomp_data d = { .nr = 3, .arch = AUDIT_ARCH_X86_64,
				  .instruction_pointer = STUB + 2 };
	const struct { int nr; int arg; uint64_t v; uint32_t want; } T[] = {
		{ 3, 0, 999, SECCOMP_RET_ALLOW },
		{ 3, 0, 1000, TRAP },
		{ 3, 0, 0xffffffffu, TRAP },
		/* Only the low word counts, as for the kernel's int fd. */
		{ 3, 0, 0x100000000ULL | 5, SECCOMP_RET_ALLOW },
		{ 55, 2, 17, TRAP },
		{ 55, 1, 4, TRAP },
		{ 55, 2, 4, SECCOMP_RET_ALLOW },
		{ 55, 0, 17, SECCOMP_RET_ALLOW },
		{ 56, 0, 0x11, TRAP },
		{ 56, 0, 0x111, SECCOMP_RET_ALLOW },
		{ 56, 0, 0x100000011ULL, TRAP },
		{ 56, 1, 0x100, TRAP },
		{ 60, 1, 0x5600, TRAP },
		{ 60, 1, 0xc0585611, TRAP },
		{ 60, 1, 0x100005601ULL, TRAP },
		{ 60, 1, 0x5500, SECCOMP_RET_ALLOW },
		{ 60, 1, 0x56, SECCOMP_RET_ALLOW },
		{ 60, 4, 999, SECCOMP_RET_ALLOW },
		{ 60, 4, 1000, TRAP },
		{ 60, 4, 0x7fffffff, TRAP },
		{ 60, 4, 0x80000000u, SECCOMP_RET_ALLOW },
		{ 60, 4, 0xffffffffu, SECCOMP_RET_ALLOW },
		{ 60, 0, 1000, SECCOMP_RET_ALLOW },
		{ 61, 1, 0, SECCOMP_RET_ALLOW },
		{ 61, 1, 1, TRAP },
		{ 61, 1, 0x100000000ULL, TRAP },
		{ 61, 1, 0xffffffffffffffffULL, TRAP },
		{ 61, 0, 7, TRAP },   /* the next predicate still runs */
		{ 61, 0, 8, SECCOMP_RET_ALLOW },
	};
	for (size_t i = 0; i < sizeof T / sizeof T[0]; i++) {
		d.nr = T[i].nr;
		memset(d.args, 0, sizeof d.args);
		d.args[T[i].arg] = T[i].v;
		test_int_eq(run(g_prog, (size_t)len, &d, 0, 0), T[i].want);
	}
	/* From the stub every trap is allowed. */
	d.instruction_pointer = STUB;
	test_int_eq(run(g_prog, (size_t)len, &d, 0, 0), SECCOMP_RET_ALLOW);
}

test(filter_wrong_arch_is_kill)
{
	struct tawcroot_trap t[] = { { .nr = 1 } };
	long len = build(t, 1, AUDIT_ARCH_X86_64);
	struct seccomp_data d = { .nr = 99, .arch = AUDIT_ARCH_I386 };
	test_int_eq(run(g_prog, (size_t)len, &d, 0, 0),
		    SECCOMP_RET_KILL_PROCESS);
}

/* Far more traps than any jt/jf could span: BPF_JA carries the long
 * jumps, and every listed nr still traps. */
test(filter_large_trap_set)
{
	static struct tawcroot_trap t[1000];
	for (int i = 0; i < 1000; i++)
		t[i] = (struct tawcroot_trap){ .nr = 3 * i };
	long len = build(t, 1000, AUDIT_ARCH_AARCH64);
	test_true(len > 0 && len < BPF_MAXINSNS);
	for (int nr = 0; nr < 3000; nr++) {
		struct seccomp_data d = { .nr = nr, .arch = AUDIT_ARCH_AARCH64,
					  .instruction_pointer = STUB + 4 };
		uint32_t want = nr % 3 ? SECCOMP_RET_ALLOW : TRAP;
		test_int_eq(run(g_prog, (size_t)len, &d, 0, 0), want);
	}
}

test(filter_builder_rejects_bad_input)
{
	struct tawcroot_trap unsorted[] = { { .nr = 5 }, { .nr = 5 } };
	test_int_eq(build(unsorted, 2, AUDIT_ARCH_X86_64), -22);
	struct tawcroot_trap bad_arg[] = {
		{ .nr = 1, .n_preds = 1, .preds = { { TAWC_TRAP_ARG_EQ, 6, 0 } } },
	};
	test_int_eq(build(bad_arg, 1, AUDIT_ARCH_X86_64), -22);
	struct tawcroot_trap one[] = { { .nr = 1 } };
	struct sock_filter tiny[4];
	test_int_eq(tawcroot_build_filter(tiny, 4, one, 1, ALLOW_IPS, 2,
					  AUDIT_ARCH_X86_64), -7);
	test_int_eq(tawcroot_build_filter(g_prog, BPF_MAXINSNS, one, 1,
					  ALLOW_IPS, 0, AUDIT_ARCH_X86_64),
		    -22);
	struct tawcroot_trap bad_range[] = {
		{ .nr = 1, .n_preds = 1, .preds = { { .op =
		  TAWC_TRAP_ARG_NONNULL_OUTSIDE, .arg = 0,
		  .lo = 0xfffff000ULL, .hi = 0x100001000ULL } } },
	};
	test_int_eq(build(bad_range, 1, AUDIT_ARCH_X86_64), -22);
	bad_range[0].preds[0].lo = 0;
	bad_range[0].preds[0].hi = 0x1000;
	test_int_eq(build(bad_range, 1, AUDIT_ARCH_X86_64), -22);
	static struct tawcroot_trap many[3000];
	for (int i = 0; i < 3000; i++) many[i] = (struct tawcroot_trap){ .nr = i };
	test_int_eq(build(many, 3000, AUDIT_ARCH_X86_64), -7);
}

/* ioctl traps exactly for the handler's commands and the V4L2 ('V')
 * type (low word only, like the kernel's unsigned int cmd), and
 * narrowing it changed nothing for any other syscall: same verdicts as
 * with ioctl unconditional. */
test(filter_ioctl_traps_only_handled_cmds)
{
	static struct tawcroot_trap t[TAWCROOT_DISPATCH_MAX];
	static struct tawcroot_trap old[TAWCROOT_DISPATCH_MAX];
	static struct sock_filter old_prog[BPF_MAXINSNS];
	size_t n = real_traps(t, TAWCROOT_DISPATCH_MAX);
	memcpy(old, t, sizeof t);
	for (size_t i = 0; i < n; i++)
		if (old[i].nr == TAWC_SYS_ioctl) old[i].n_preds = 0;
	static const uint32_t cmds[] = { TAWC_IOCTL_TRAPPED_CMDS };
	size_t nc = sizeof cmds / sizeof cmds[0];

	const uint32_t arches[] = { AUDIT_ARCH_X86_64, AUDIT_ARCH_AARCH64 };
	for (size_t a = 0; a < 2; a++) {
		long len = build(t, n, arches[a]);
		long olen = build_into(old_prog, old, n, arches[a]);
		test_true(len > 0 && olen > 0);
		struct seccomp_data d = { .arch = arches[a],
					  .instruction_pointer = STUB + 2 };

		/* The cmd table, with junk in the high word. */
		d.nr = TAWC_SYS_ioctl;
		long hits = 0;
		for (uint64_t hi = 0; hi < 2; hi++)
		for (uint32_t c = 0x5400; c < 0x8a00; c++) {
			d.args[1] = hi << 32 | c;
			int listed = 0;
			for (size_t k = 0; k < nc; k++) listed |= cmds[k] == c;
			uint32_t r = run(g_prog, (size_t)len, &d, 0, 0);
			int v4l2 = (c & 0xff00) == 0x5600;
			uint32_t want = listed || v4l2 ? TRAP
						       : SECCOMP_RET_ALLOW;
			test_int_eq(r, want);
			hits += listed;
		}
		for (size_t k = 0; k < nc; k++) {
			d.args[1] = cmds[k];
			test_int_eq(run(g_prog, (size_t)len, &d, 0, 0),
				    TRAP);
			int next_listed = 0;
			for (size_t j = 0; j < nc; j++)
				next_listed |= cmds[j] == cmds[k] + 1;
			if (next_listed) continue;
			d.args[1] = (uint64_t)cmds[k] + 1;
			test_int_eq(run(g_prog, (size_t)len, &d, 0, 0),
				    SECCOMP_RET_ALLOW);
		}
		/* Every listed cmd below 0x8a00 was seen, high word 0 and 1. */
		test_int_eq(hits, 2 * 7);
		/* Without a /dev/input bind (none here) the evdev and
		 * joydev types (gamepad.c) stay native. */
		for (uint32_t c = 0x4400; c < 0x4700; c++) {
			d.args[1] = (uint64_t)1 << 32 | 0x80000000U | c;
			test_int_eq(run(g_prog, (size_t)len, &d, 0, 0),
				    SECCOMP_RET_ALLOW);
		}
		d.instruction_pointer = STUB;
		d.args[1] = cmds[0];
		test_int_eq(run(g_prog, (size_t)len, &d, 0, 0),
			    SECCOMP_RET_ALLOW);

		long diff = 0;
		for (int nr = -2; nr < TAWCROOT_DISPATCH_MAX; nr++) {
			if (nr == TAWC_SYS_ioctl) continue;
			for (size_t ip = 0; ip < sizeof IPS / 8; ip++)
			for (size_t g = 0; g < sizeof ARGS / 8; g++)
			for (int k = 0; k < 6; k++) {
				struct seccomp_data e = {
					.nr = nr, .arch = arches[a],
					.instruction_pointer = IPS[ip],
				};
				e.args[k] = ARGS[g];
				diff += run(g_prog, (size_t)len, &e, 0, 0) !=
					run(old_prog, (size_t)olen, &e, 0, 0);
			}
		}
		test_int_eq(diff, 0);
	}
}

/* NONNULL_OUTSIDE against the full 64-bit value, for a table below
 * 4 GiB (x86_64's image) and one above (aarch64's), next to other
 * predicates on the same nr. */
test(filter_nonnull_outside_predicate)
{
	const uint64_t bases[] = { 0x40123400ULL, 0x2000123400ULL };
	for (size_t bi = 0; bi < 2; bi++) {
		uint64_t lo = bases[bi], hi = lo + 0x600;
		struct tawcroot_trap t[] = {
			{ .nr = 7, .n_preds = 2, .preds = {
				{ .op = TAWC_TRAP_ARG_EQ, .arg = 0, .k = 5 },
				{ .op = TAWC_TRAP_ARG_NONNULL_OUTSIDE,
				  .arg = 3, .lo = lo, .hi = hi } } },
			{ .nr = 9, .n_preds = 1, .preds = {
				{ .op = TAWC_TRAP_ARG_NONNULL_OUTSIDE,
				  .arg = 0, .lo = lo, .hi = hi } } },
		};
		const uint64_t vals[] = {
			0, 1, lo - 1, lo, lo + 8, hi - 1, hi, hi + 1,
			lo & 0xffffffffu, (lo & 0xffffffffu) | (5ULL << 32),
			lo + (1ULL << 32), 1ULL << 32, 0xffffffffULL,
			0xffffffffffffffffULL, 0x7ffc12345678ULL,
		};
		const uint32_t arches[] = { AUDIT_ARCH_X86_64,
					    AUDIT_ARCH_AARCH64 };
		for (size_t a = 0; a < 2; a++) {
			long len = build(t, 2, arches[a]);
			test_true(len > 0);
			for (int nr = 6; nr <= 10; nr++)
			for (size_t i = 0; i < sizeof vals / 8; i++)
			for (int k = 0; k < 6; k++)
			for (size_t ip = 0; ip < sizeof IPS / 8; ip++) {
				struct seccomp_data d = {
					.nr = nr, .arch = arches[a],
					.instruction_pointer = IPS[ip],
				};
				d.args[k] = vals[i];
				test_int_eq(run(g_prog, (size_t)len, &d, 0, 0),
					    reference(t, 2, STUB, arches[a],
						      &d));
			}
		}
	}
}
