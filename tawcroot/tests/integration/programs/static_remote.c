/* A remote folder (include/remote.h) through real traps, with a slow app.
 * argv[1]: the case, argv[2]: the folder. 42 ok, 9x which step failed. */
#include "fixture.h"
#include <linux/signal.h>
#include <linux/stat.h>
#include <linux/time.h>

#define STACK 65536   /* the first trap of a thread is handled on it */
static int g_handled, g_bad, g_done;
static const char *g_dir;
static char g_stacks[100][STACK] __attribute__((aligned(16)));

static long at(const char *name, char *out)
{
	long n = 0;
	for (const char *p = g_dir; *p; p++) out[n++] = *p;
	out[n++] = '/';
	for (; *name; name++) out[n++] = *name;
	out[n] = 0;
	return (long)out;
}

static long look(const char *name)
{
	char p[256];
	struct statx sx;
	return sys(__NR_statx, AT_FDCWD, at(name, p), 0, STATX_BASIC_STATS, &sx);
}

/* Asks the app itself while the call it interrupted waits for it. */
static void on_alarm(int sig)
{
	(void)sig;
	char p[256];
	if (look("there") != 0) g_bad = 1;
	if (sys(__NR_mkdirat, AT_FDCWD, at("by-handler", p), 0755) != 0) g_bad = 2;
	g_handled++;
}

#if defined(__x86_64__)
__asm__(".globl restorer\nrestorer: mov $15, %eax\n syscall\n");
#else
__asm__(".globl restorer\nrestorer: mov x8, #139\n svc #0\n");
#endif
void restorer(void);

struct ksa { void (*h)(int); unsigned long fl; void (*r)(void); unsigned long m; };

static int interrupted(void)
{
	struct ksa sa = { on_alarm, 0x04000000UL | 0x10000000UL, restorer, 0 };
	if (sys(__NR_rt_sigaction, 14, &sa, 0, 8) != 0) return 90;
	struct { long a, b, c, d; } it = { 0, 0, 0, 60000 };
	if (sys(__NR_setitimer, 0, &it, 0) != 0) return 91;
	char p[256];
	/* Asked twice it would be gone the second time. */
	if (sys(__NR_unlinkat, AT_FDCWD, at("victim", p), 0) != 0) return 92;
	if (!g_handled) return 93;
	if (g_bad) return 94;
	if (look("victim") != -2) return 95;
	return look("by-handler") == 0 ? 42 : 96;
}

static void child(void)
{
	if (look("there") != 0) __atomic_store_n(&g_bad, 1, __ATOMIC_SEQ_CST);
	__atomic_add_fetch(&g_done, 1, __ATOMIC_SEQ_CST);
	sys(__NR_exit, 0);
	for (;;) ;
}

/* More threads at once than there is room to ask for. */
static int many(void)
{
	/* VM FS FILES SIGHAND THREAD SYSVSEM */
	long fl = 0x100 | 0x200 | 0x400 | 0x800 | 0x10000 | 0x40000;
	for (int i = 0; i < 100; i++) {
		unsigned long *sp = (unsigned long *)(g_stacks[i] + sizeof g_stacks[i]) - 2;
#if defined(__x86_64__)
		register long r10 __asm__("r10") = 0;
		register long r8 __asm__("r8") = 0;
		long rv;
		__asm__ __volatile__("syscall\n test %%rax, %%rax\n jnz 1f\n call *%5\n 1:"
				     : "=a"(rv) : "0"((long)__NR_clone), "D"(fl), "S"(sp), "d"(0), "r"(child), "r"(r10), "r"(r8)
				     : "rcx", "r11", "memory");
#else
		register long x8 __asm__("x8") = __NR_clone;
		register long x0 __asm__("x0") = fl;
		register long x1 __asm__("x1") = (long)sp;
		register long x2 __asm__("x2") = 0;
		register long x3 __asm__("x3") = 0;
		register long x4 __asm__("x4") = 0;
		__asm__ __volatile__("svc #0\n cbnz x0, 1f\n blr %6\n 1:"
				     : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(child)
				     : "memory", "x30");
		long rv = x0;
#endif
		if (rv < 0) return 97;
	}
	struct __kernel_timespec ts = { 0, 10000000 };
	for (int i = 0; i < 1000 && __atomic_load_n(&g_done, __ATOMIC_SEQ_CST) < 100; i++)
		sys(__NR_nanosleep, &ts, 0);
	if (g_done < 100) return 98;
	return g_bad ? 99 : 42;
}

int fixture(int argc, char **argv, char **envp)
{
	(void)envp;
	if (argc < 3) return 43;
	g_dir = argv[2];
	switch (argv[1][0]) {
	case 'i': return interrupted();
	case 'm': return many();
	case 's': look("there"); return 44;   /* never answered */
	}
	return 45;
}
