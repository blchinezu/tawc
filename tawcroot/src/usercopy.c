/* See include/usercopy.h. */

#include <stddef.h>
#include <stdint.h>
#include <sys/uio.h>

#include "errno_neg.h"
#include "loader_map.h"
#include "tawc_string.h"
#include "usercopy.h"
#include "raw_sys.h"
#include "sysnr.h"

int tawc_usercopy_works = 0;

#define TAWC_MADV_WIPEONFORK 18

/* process_vm_* reach our VM through any task of our thread group, so
 * the tgid serves every thread and saves a gettid per copy. It lives on
 * a MADV_WIPEONFORK page: a fork child (new VM) reads 0 and falls back
 * to gettid until child_reset refills it. A CLONE_VM child shares the
 * page and the VM, so its parent's tgid addresses the right memory
 * (the kernel skips the ptrace check for the caller's own mm). Never
 * refill lazily on a 0 read: a vfork child would leave its own pid
 * behind for the parent. */
static volatile long *g_self_pid;

static long current_task_id(void)
{
	long t = TAWC_RAW(TAWC_SYS_gettid, 0, 0, 0, 0, 0, 0);
	return t > 0 ? t : 0;
}

void tawc_usercopy_refresh_pid(void)
{
	if (g_self_pid)
		*g_self_pid = TAWC_RAW(TAWC_SYS_getpid, 0, 0, 0, 0, 0, 0);
}

static void pid_cache_init(void)
{
	if (g_self_pid) {
		tawc_usercopy_refresh_pid();
		return;
	}
	long m = tawc_mmap(0, 4096, TAWC_MM_PROT_READ | TAWC_MM_PROT_WRITE,
			   TAWC_MM_MAP_PRIVATE | TAWC_MM_MAP_ANON, -1, 0);
	if (m < 0 && m > -4096) return;
	if (TAWC_RAW(TAWC_SYS_madvise, m, 4096, TAWC_MADV_WIPEONFORK,
		     0, 0, 0) < 0) {
		(void)tawc_munmap((void *)m, 4096);
		return;
	}
	g_self_pid = (volatile long *)m;
	tawc_usercopy_refresh_pid();
}

/* One process_vm_{read,write}v on our own VM. A tgid whose leader has
 * exited (live siblings) has no mm: ESRCH, retried by tid. */
static long vm_rw(long nr, const struct iovec *liov, const struct iovec *riov)
{
	long p = g_self_pid ? *g_self_pid : 0;
	long rv = TAWC_ESRCH;
	if (p > 0)
		rv = TAWC_RAW(nr, p, (long)liov, 1, (long)riov, 1, 0);
	if (rv == TAWC_ESRCH)
		rv = TAWC_RAW(nr, current_task_id(), (long)liov, 1,
			      (long)riov, 1, 0);
	return rv;
}

long tawc_usercopy_init(void)
{
	char src = 'x';
	char dst = 0;
	struct iovec liov = { .iov_base = &dst, .iov_len = 1 };
	struct iovec riov = { .iov_base = &src, .iov_len = 1 };
	pid_cache_init();
	long rv = vm_rw(TAWC_SYS_process_vm_readv, &liov, &riov);
	if (rv == 1 && dst == 'x') {
		tawc_usercopy_works = 1;
		return 0;
	}
	return rv < 0 ? rv : TAWC_ENOSYS;
}

/* Bytes read or -errno; EFAULT, never a bare memcpy, when the init
 * probe failed. */
static long readv_guest(void *dst, size_t len, const void *src)
{
	if (!tawc_usercopy_works) return TAWC_EFAULT;
	struct iovec liov = { .iov_base = dst,        .iov_len = len };
	struct iovec riov = { .iov_base = (void *)src, .iov_len = len };
	return vm_rw(TAWC_SYS_process_vm_readv, &liov, &riov);
}

/* Bytes from `p` to the end of its 4 KiB page. A readable byte means a
 * readable page (also on 16 KiB-page kernels, whose pages are whole
 * multiples of this), so reads bounded this way never fail part-way. */
static size_t to_page_end(const void *p)
{
	return TAWC_GUEST_PAGE - ((uintptr_t)p & (TAWC_GUEST_PAGE - 1));
}

long tawc_copy_string_from_guest(char *dst, size_t cap,
				 const char *guest_src)
{
	if (!dst || cap == 0) return TAWC_EFAULT;
	if (!guest_src) return TAWC_EFAULT;

	/* One read per page: over-reading past the NUL within the same
	 * page is safe, crossing into the next page is not. */
	size_t off = 0;
	while (off < cap) {
		size_t want = cap - off;
		size_t page = to_page_end(guest_src + off);
		if (want > page) want = page;
		long got = readv_guest(dst + off, want, guest_src + off);
		if (got <= 0) return TAWC_EFAULT;
		for (long i = 0; i < got; i++) {
			if (dst[off + i] == 0) {
				return (long)(off + i);  /* len excl NUL */
			}
		}
		off += (size_t)got;
	}
	return TAWC_ENAMETOOLONG;
}

/* Point the cache at the page holding `p`. */
static long reader_fill(struct tawc_guest_reader *r, const void *p)
{
	uintptr_t base = (uintptr_t)p & ~(uintptr_t)(TAWC_GUEST_PAGE - 1);
	r->len = 0;
	long got = readv_guest(r->page, TAWC_GUEST_PAGE, (const void *)base);
	if (got <= 0) return TAWC_EFAULT;
	r->base = base;
	r->len  = (size_t)got;
	return 0;
}

/* Cached bytes available at `p` (0 = miss). */
static size_t reader_avail(const struct tawc_guest_reader *r, uintptr_t p)
{
	if (p < r->base || p - r->base >= r->len) return 0;
	return r->len - (p - r->base);
}

long tawc_guest_read(struct tawc_guest_reader *r, void *dst, size_t n,
		     const void *guest_src)
{
	if (!guest_src) return TAWC_EFAULT;
	unsigned char *d = (unsigned char *)dst;
	uintptr_t p = (uintptr_t)guest_src;
	while (n > 0) {
		size_t av = reader_avail(r, p);
		if (av == 0) {
			if (reader_fill(r, (const void *)p) < 0) return TAWC_EFAULT;
			av = reader_avail(r, p);
		}
		if (av > n) av = n;
		memcpy(d, r->page + (p - r->base), av);
		d += av; p += av; n -= av;
	}
	return 0;
}

long tawc_guest_read_string(struct tawc_guest_reader *r, char *dst,
			    size_t cap, const char *guest_src)
{
	if (!guest_src) return TAWC_EFAULT;
	uintptr_t p = (uintptr_t)guest_src;
	size_t off = 0;
	while (off < cap) {
		size_t av = reader_avail(r, p);
		if (av == 0) {
			if (reader_fill(r, (const void *)p) < 0) return TAWC_EFAULT;
			av = reader_avail(r, p);
		}
		if (av > cap - off) av = cap - off;
		const unsigned char *src = r->page + (p - r->base);
		for (size_t i = 0; i < av; i++) {
			dst[off + i] = (char)src[i];
			if (src[i] == 0) return (long)(off + i);
		}
		off += av; p += av;
	}
	return TAWC_ENAMETOOLONG;
}

const unsigned char *tawc_guest_peek(struct tawc_guest_reader *r,
				     const void *guest_src, size_t *avail)
{
	if (!guest_src) return (const unsigned char *)0;
	uintptr_t p = (uintptr_t)guest_src;
	size_t av = reader_avail(r, p);
	if (av == 0) {
		if (reader_fill(r, guest_src) < 0) return (const unsigned char *)0;
		av = reader_avail(r, p);
	}
	*avail = av;
	return r->page + (p - r->base);
}

long tawc_copy_from_guest(void *dst, size_t n, const void *guest_src)
{
	if (!dst || !guest_src) return TAWC_EFAULT;
	long got = readv_guest(dst, n, guest_src);
	if (got < 0) return TAWC_EFAULT;
	if ((size_t)got != n) return TAWC_EFAULT;
	return 0;
}

long tawc_copy_to_guest(void *guest_dst, const void *src, size_t n)
{
	if (!guest_dst || !src) return TAWC_EFAULT;
	if (n == 0) return 0;
	if (!tawc_usercopy_works) return TAWC_EFAULT;
	struct iovec liov = { .iov_base = (void *)src,    .iov_len = n };
	struct iovec riov = { .iov_base = guest_dst,      .iov_len = n };
	long rv = vm_rw(TAWC_SYS_process_vm_writev, &liov, &riov);
	if (rv < 0)        return TAWC_EFAULT;
	if ((size_t)rv != n) return TAWC_EFAULT;
	return 0;
}
