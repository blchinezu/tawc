/* See include/remote.h. */
#include <poll.h>
#include <stddef.h>
#include <stdint.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/uio.h>
#include <time.h>

#include "dispatch.h"
#include "errno_neg.h"
#include "fdtab.h"
#include "io.h"
#include "path.h"
#include "path_scratch.h"
#include "raw_sys.h"
#include "remote.h"
#include "rescue.h"
#include "resume.h"
#include "sysnr.h"
#include "tawc_string.h"
#include "tawc_uapi.h"

#ifndef LOCK_NB   /* <sys/file.h> clashes with the kernel's fcntl.h on glibc */
#define LOCK_NB 4
#endif

int tawcroot_remote_on;

/* What a thread asked during the call it is in. The call runs again from
 * its start after every wait and finds the answers it already has by what
 * it asks, so a change is never asked for twice. */
#define N_TICKETS 64
struct ticket {
	int      tid;      /* 0: free */
	int      tgid;
	uint32_t parked;   /* of a call that waits (its number): a signal
			    * handler's calls leave it alone */
	int      sock;     /* reserved fd while the answer is pending, or -1 */
	int      rfd;      /* an fd that came with the answer, or -1 */
	uint64_t key;
	struct tawc_remote_rep rep;
};
static struct ticket g_tickets[N_TICKETS];
static uint32_t g_parks;

static int my_tid(void) { return (int)TAWC_RAW(TAWC_SYS_gettid, 0, 0, 0, 0, 0, 0); }

static uint64_t fnv(uint64_t h, const void *p, size_t n)
{
	const unsigned char *b = p;
	for (size_t i = 0; i < n; i++) h = (h ^ b[i]) * 0x100000001b3ULL;
	return h;
}
#define FNV_START 0xcbf29ce484222325ULL

/* ---- which binds ---- */

static int has_mark(const char *s)
{
	size_t n = sizeof TAWC_REMOTE_MARK - 1;
	for (; *s; s++) {
		size_t i = 0;
		while (i < n && s[i] == TAWC_REMOTE_MARK[i]) i++;
		if (i == n) return 1;
	}
	return 0;
}

uint32_t tawcroot_remote_add(const char *src)
{
	if (!has_mark(src)) return 0;
	tawcroot_remote_on = 1;
	/* From the source, so that every process says the same; above what
	 * the kernel hands out. */
	return 0x80000u | (uint32_t)(fnv(FNV_START, src, tawc_strlen(src)) & 0x7ffff);
}

uint32_t tawcroot_remote_fd(int fd)
{
	if (!tawcroot_remote_on || fd < 0) return 0;
	for (size_t i = 0; i < tawcroot_n_binds; i++)
		if (tawcroot_binds[i].src_fd == fd && tawcroot_binds[i].active)
			return tawcroot_binds[i].remote;
	return 0;
}

int tawcroot_remote_below(int fd, char *suffix)
{
	if (!tawcroot_remote_on) return -1;
	long n = tawcroot_proc_fd_to_host_path(fd, suffix, TAWCROOT_PATH_SCRATCH_SIZE);
	if (n <= 0) return -1;
	for (size_t i = 0; i < tawcroot_n_binds; i++) {
		const struct tawcroot_bind *b = &tawcroot_binds[i];
		if (!b->remote || !b->active ||
		    !tawcroot_host_path_under(suffix, (size_t)n, b->src, b->src_len))
			continue;
		size_t at = b->src_len;
		while (suffix[at] == '/') at++;
		memmove(suffix, suffix + at, (size_t)n - at + 1);
		return b->src_fd;
	}
	return -1;
}

/* ---- tickets ---- */

static void drop_sock(struct ticket *t)
{
	if (t->sock < 0) return;
	tawcroot_fd_forget_reserved(t->sock);
	tawc_close(t->sock);
	t->sock = -1;
}

/* `mine`: its fds are this process's to close. */
static void ticket_free(struct ticket *t, int mine)
{
	if (mine) {
		drop_sock(t);
		if (t->rfd >= 0) tawc_close(t->rfd);
	}
	t->sock = t->rfd = -1;
	t->parked = 0;
	__atomic_store_n(&t->tid, 0, __ATOMIC_RELEASE);
}

/* This thread starts a call: what the last one asked is done with. */
static void begin(void)
{
	int tid = 0;
	for (int i = 0; i < N_TICKETS; i++) {
		struct ticket *t = &g_tickets[i];
		int o = __atomic_load_n(&t->tid, __ATOMIC_ACQUIRE);
		if (!o || t->parked) continue;
		if (!tid) tid = my_tid();
		if (o == tid) ticket_free(t, 1);
	}
}

static struct ticket *ticket_try(int tid)
{
	for (int i = 0; i < N_TICKETS; i++) {
		struct ticket *t = &g_tickets[i];
		int z = 0;
		if (!__atomic_compare_exchange_n(&t->tid, &z, tid, 0,
						 __ATOMIC_ACQ_REL,
						 __ATOMIC_RELAXED))
			continue;
		t->tgid = (int)tawc_getpid();
		t->sock = t->rfd = -1;
		t->parked = 0;
		return t;
	}
	return 0;
}

/* More threads at once than tickets: the next ones wait here for theirs,
 * as long as the app may take for an answer. */
static struct ticket *ticket_claim(int tid)
{
	struct ticket *t = ticket_try(tid);
	for (int round = 0; !t && round < 12000; round++) {
		int freed = 0;
		for (int i = 0; i < N_TICKETS; i++) {
			struct ticket *o = &g_tickets[i];
			int otid = __atomic_load_n(&o->tid, __ATOMIC_ACQUIRE);
			/* A handler that jumped out of a wait left its own. */
			int left = round > 200 && otid == tid && o->parked;
			if (left || (otid && TAWC_RAW(TAWC_SYS_tgkill, o->tgid,
						      otid, 0, 0, 0, 0) == TAWC_ESRCH)) {
				ticket_free(o, left);
				freed = 1;
			}
		}
		if (!freed) {
			struct timespec ts = { 0, 5000000 };
			(void)TAWC_RAW(TAWC_SYS_ppoll, 0, 0, (long)&ts, 0, 0, 0);
		}
		t = ticket_try(tid);
	}
	return t;
}

void tawcroot_remote_after_fork(int parent_tid)
{
	if (!tawcroot_remote_on) return;
	int tid = my_tid();
	for (int i = 0; i < N_TICKETS; i++) {
		struct ticket *t = &g_tickets[i];
		if (!t->tid) continue;
		if (t->tid == parent_tid) {
			t->tid = tid;
			t->tgid = (int)tawc_getpid();
		} else {
			ticket_free(t, 1);
		}
	}
}

/* ---- asking ---- */

static long connect_app(void)
{
	long fd = TAWC_RAW(TAWC_SYS_socket, AF_UNIX,
			   SOCK_SEQPACKET | SOCK_CLOEXEC, 0, 0, 0, 0);
	if (fd < 0) return fd;
	struct { unsigned short fam; char path[108]; } sa;
	memset(&sa, 0, sizeof sa);
	sa.fam = AF_UNIX;
	size_t pos = 0;
	(void)tawc_str_append(sa.path + 1, 100, &pos, TAWC_REMOTE_SOCK);
	(void)tawc_str_append_dec(sa.path + 1, 100, &pos, tawc_getuid());
	/* Nobody listens: nothing is mounted. */
	if (TAWC_RAW(TAWC_SYS_connect, fd, (long)&sa, (long)(3 + pos), 0, 0, 0) < 0) {
		tawc_close((int)fd);
		return TAWC_ENOTCONN;
	}
	long r = tawcroot_fd_reserve((int)fd);
	if (r < 0) tawc_close((int)fd);
	return r;
}

/* The answer, if it is there. 0: not yet. */
static int ticket_read(struct ticket *t)
{
	union { char b[CMSG_SPACE(sizeof(int))]; size_t align; } cb;
	struct iovec v = { &t->rep, sizeof t->rep };
	struct msghdr m;
	memset(&m, 0, sizeof m);
	m.msg_iov = &v;
	m.msg_iovlen = 1;
	m.msg_control = cb.b;
	m.msg_controllen = sizeof cb.b;
	long n = TAWC_RAW(TAWC_SYS_recvmsg, t->sock, (long)&m,
			  MSG_DONTWAIT | MSG_CMSG_CLOEXEC, 0, 0, 0);
	if (n == TAWC_EAGAIN || n == TAWC_EINTR) return 0;
	if (n < (long)offsetof(struct tawc_remote_rep, data)) {
		t->rep.rv = TAWC_EIO;
		t->rep.has_fd = t->rep.len = 0;
	}
	struct cmsghdr *c = (struct cmsghdr *)cb.b;
	if (n > 0 && m.msg_controllen >= CMSG_LEN(sizeof(int)) &&
	    c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS)
		memcpy(&t->rfd, CMSG_DATA(c), sizeof(int));
	if (t->rep.len >= sizeof t->rep.data) t->rep.len = sizeof t->rep.data - 1;
	t->rep.data[t->rep.len] = 0;
	drop_sock(t);
	return 1;
}

long tawcroot_remote_call(int op, int base_fd, const char *p1, const char *p2,
			  uint32_t flags, const int64_t arg[4],
			  const struct tawc_remote_rep **rep)
{
	TAWCROOT_PATH_SCRATCH_AUTO(s);
	char *msg = s->buf[0];   /* the buffers in a row */
	size_t cap = sizeof s->buf;
	struct tawc_remote_req q;
	memset(&q, 0, sizeof q);
	q.op = (uint32_t)op;
	q.flags = flags;
	if (arg) { q.a = arg[0]; q.b = arg[1]; q.c = arg[2]; q.d = arg[3]; }
	memcpy(msg, &q, sizeof q);
	size_t pos = sizeof q;
	const char *src = "";
	for (size_t i = 0; base_fd >= 0 && i < tawcroot_n_binds; i++)
		if (tawcroot_binds[i].src_fd == base_fd) src = tawcroot_binds[i].src;
	const char *strs[3] = { src, p1 ? p1 : "", p2 ? p2 : "" };
	for (int i = 0; i < 3; i++) {
		size_t n = tawc_strlen(strs[i]) + 1;
		if (pos + n > cap) return TAWC_ENAMETOOLONG;
		memcpy(msg + pos, strs[i], n);
		pos += n;
	}
	uint64_t key = fnv(FNV_START, msg, pos);
	int tid = my_tid();
	struct ticket *t = 0;
	for (int i = 0; i < N_TICKETS && !t; i++)
		if (g_tickets[i].tid == tid && !g_tickets[i].parked &&
		    g_tickets[i].key == key)
			t = &g_tickets[i];
	if (!t) {
		t = ticket_claim(tid);
		if (!t) return TAWC_EIO;
		t->key = key;
		long fd = connect_app();
		if (fd < 0) { ticket_free(t, 1); return fd; }
		t->sock = (int)fd;
		long n = TAWC_RAW(TAWC_SYS_sendto, fd, (long)msg, (long)pos,
				  MSG_NOSIGNAL | MSG_DONTWAIT, 0, 0);
		if (n < 0) { ticket_free(t, 1); return TAWC_EIO; }
	}
	if (t->sock >= 0 && !ticket_read(t)) return TAWC_REMOTE_WAIT;
	if (rep) *rep = &t->rep;
	if (t->rfd >= 0) {
		int fd = t->rfd;
		t->rfd = -1;
		return fd;
	}
	return t->rep.rv;
}

/* Folders the app just vouched for: until then nothing in them needs
 * asking. What is changed from here is in the cache at once anyway. */
#define N_LEASES 32
static struct { uint64_t key, until; } g_leases[N_LEASES];
struct lease_rep { int64_t ms; int64_t plain; };   /* plain: has no links */

static uint64_t now_ms(void)
{
	struct timespec ts = { 0, 0 };
	TAWC_RAW(TAWC_SYS_clock_gettime, CLOCK_MONOTONIC, (long)&ts, 0, 0, 0, 0);
	return (uint64_t)ts.tv_sec * 1000 + (uint64_t)ts.tv_nsec / 1000000;
}

long tawcroot_remote_prepare(int base_fd, const char *suffix, int mode)
{
	size_t n = tawc_strlen(suffix), dir = n;
	while (dir > 0 && suffix[dir - 1] != '/') dir--;
	/* A link at the end is followed in one mode only. */
	uint64_t key = fnv(FNV_START ^ (uint64_t)base_fd, suffix, dir);
	key = (key & ~1ULL) | (mode == TAWCROOT_PATH_FOLLOW);
	unsigned slot = (unsigned)(key >> 7) % N_LEASES;
	int usable = n > 0 && dir != n;
	if (usable && __atomic_load_n(&g_leases[slot].key, __ATOMIC_ACQUIRE) == key &&
	    now_ms() < __atomic_load_n(&g_leases[slot].until, __ATOMIC_RELAXED))
		return 0;
	const struct tawc_remote_rep *rep;
	long rv = tawcroot_remote_call(TAWC_ROP_PREPARE, base_fd, suffix, 0,
				       (uint32_t)mode, 0, &rep);
	/* The folder itself is there, mounted or not. */
	if (rv == TAWC_ENOTCONN && n == 0) return 0;
	if (rv == 0 && usable && rep->len >= sizeof(struct lease_rep)) {
		struct lease_rep l;
		memcpy(&l, rep->data, sizeof l);
		if (l.ms > 0 && (l.plain || mode != TAWCROOT_PATH_FOLLOW)) {
			__atomic_store_n(&g_leases[slot].key, 0, __ATOMIC_RELEASE);
			__atomic_store_n(&g_leases[slot].until, now_ms() + (uint64_t)l.ms, __ATOMIC_RELAXED);
			__atomic_store_n(&g_leases[slot].key, key, __ATOMIC_RELEASE);
		}
	}
	return rv;
}

/* Something else may have changed the file between the app's answer and
 * the open, and then its contents are zeros. */
static int is_hollow(int fd)
{
	struct stat st;
	return TAWC_RAW(TAWC_SYS_fstat, fd, (long)&st, 0, 0, 0, 0) == 0 &&
	       S_ISREG(st.st_mode) && st.st_size > 0 &&
	       st.st_atim.tv_nsec == TAWC_REMOTE_HOLLOW_NS;
}

long tawcroot_remote_open(int base_fd, const char *name, int dirfd,
			  const char *p, int flags, int mode, int whole)
{
	for (int i = 0; i < 3; i++) {
		/* Another question each time: a repeated one has its answer. */
		const int64_t a[4] = { flags, mode, i, 0 };
		long r = tawcroot_remote_call(TAWC_ROP_OPEN, base_fd, name, 0,
					      (uint32_t)whole, a, 0);
		if (r < 0) return r;
		if (r > 0) {
			if (!(flags & O_CLOEXEC)) (void)tawc_fcntl((int)r, F_SETFD, 0);
			return r;
		}
		long fd = tawc_openat(dirfd, p, flags, mode);
		if (fd < 0 || (flags & (O_PATH | O_TRUNC | O_DIRECTORY)) ||
		    !is_hollow((int)fd))
			return fd;
		tawc_close((int)fd);
	}
	return TAWC_EIO;
}

long tawcroot_remote_reopen(int n, int dirfd, const char *p, int flags,
			    int mode)
{
	TAWCROOT_PATH_SCRATCH_AUTO(s);
	int base = tawcroot_remote_below(n, s->buf[0]);
	if (base < 0) return TAWC_ENOSYS;
	long rv = tawcroot_remote_open(base, s->buf[0], dirfd, p,
				       flags & ~(O_CREAT | O_EXCL), mode, 0);
	/* Deleted meanwhile: nothing to keep in step any more. */
	return rv == TAWC_ENOENT ? TAWC_ENOSYS : rv;
}

long tawcroot_remote_by_fd(int op, int fd, const int64_t arg[4])
{
	TAWCROOT_PATH_SCRATCH_AUTO(s);
	int base = tawcroot_remote_below(fd, s->buf[0]);
	if (base < 0) return TAWC_ENOSYS;
	long rv = tawcroot_remote_call(op, base, s->buf[0], 0, 0, arg, 0);
	return rv == TAWC_ENOENT ? TAWC_ENOSYS : rv;
}

int tawcroot_remote_proxy_link(int fd, char *link, size_t cap)
{
	char p[40];
	if (tawc_proc_fd_path(p, sizeof p, fd, 0) < 0) return 0;
	long n = tawc_readlinkat(AT_FDCWD, p, link, cap - 1);
	if (n <= 0) return 0;
	link[n] = 0;
	return tawc_starts_with(link, "/mnt/appfuse/");
}

/* ---- waiting ---- */

struct wait {
	struct pollfd pf;
	uint32_t park;
};

/* Waits in guest context, where signals are handled as usual, and then
 * runs the call again (remote_post). TAWC_EAGAIN: it waited right here. */
static long wait_for_app(ucontext_t *uc)
{
	int tid = my_tid();
	struct ticket *t = 0;
	for (int i = 0; i < N_TICKETS && !t; i++)
		if (g_tickets[i].tid == tid && !g_tickets[i].parked &&
		    g_tickets[i].sock >= 0)
			t = &g_tickets[i];
	if (!t) return TAWC_EIO;
	struct tawc_handoff h;
	if (tawcroot_handoff_begin(&h) < 0) {
		struct pollfd pf = { t->sock, POLLIN, 0 };
		(void)TAWC_RAW(TAWC_SYS_ppoll, (long)&pf, 1, 0, 0, 0, 0);
		return TAWC_EAGAIN;
	}
	struct wait *w = h.scratch;
	w->pf.fd = t->sock;
	w->pf.events = POLLIN;
	w->pf.revents = 0;
	do w->park = __atomic_add_fetch(&g_parks, 1, __ATOMIC_RELAXED);
	while (!w->park);
	for (int i = 0; i < N_TICKETS; i++)
		if (g_tickets[i].tid == tid && !g_tickets[i].parked)
			g_tickets[i].parked = w->park;
	const long a[6] = { (long)&w->pf, 1, 0, 0, 0, 0 };
	return tawcroot_handoff_commit(uc, &h, TAWC_SYS_ppoll, a,
				       TAWC_HANDOFF_POST_REMOTE, sizeof *w);
}

static long finish(const tawcroot_syscall_args *args, ucontext_t *uc, long rv)
{
	while (rv == TAWC_REMOTE_WAIT) {
		rv = wait_for_app(uc);
		if (rv == TAWCROOT_RV_RESUMED) return rv;
		if (rv == TAWC_EAGAIN) rv = tawcroot_dispatch_call(args, uc);
	}
	begin();
	return rv;
}

/* The wait ended, with an answer or a signal that was handled. */
static long remote_post(ucontext_t *uc, long rv,
			const tawcroot_syscall_args *orig, void *scratch,
			size_t len)
{
	(void)rv; (void)len;
	uint32_t park = ((struct wait *)scratch)->park;
	int tid = my_tid();
	begin();
	for (int i = 0; i < N_TICKETS; i++)
		if (g_tickets[i].tid == tid && g_tickets[i].parked == park)
			g_tickets[i].parked = 0;
	return finish(orig, uc, tawcroot_dispatch_call(orig, uc));
}

long tawcroot_remote_dispatch(const tawcroot_syscall_args *args, ucontext_t *uc)
{
	if (!tawcroot_remote_on) return tawcroot_dispatch_call(args, uc);
	begin();
	return finish(args, uc, tawcroot_dispatch_call(args, uc));
}

/* ---- locks ---- */

/* SELinux allows no locks on the app's streams: nobody else can write the
 * file here, so a lock always succeeds. */
static long handle_flock(const tawcroot_syscall_args *args, ucontext_t *uc)
{
	int fd = (int)args->a, op = (int)args->b;
	if (tawcroot_fd_is_reserved(fd)) return TAWC_EBADF;
	long rv = TAWC_RAW(TAWC_SYS_flock, fd, op | LOCK_NB, 0, 0, 0, 0);
	if (rv == TAWC_EACCES) {
		char l[64];
		return tawcroot_remote_proxy_link(fd, l, sizeof l) ? 0 : rv;
	}
	if (rv != TAWC_EAGAIN || (op & LOCK_NB)) return rv;
	const long a[6] = { fd, op, 0, 0, 0, 0 };
	return tawcroot_handoff(uc, TAWC_SYS_flock, a, TAWC_HANDOFF_POST_NONE, 0, 0);
}

void tawcroot_remote_register(void)
{
	tawcroot_handoff_register_post(TAWC_HANDOFF_POST_REMOTE, remote_post);
	if (!tawcroot_remote_on) return;
	tawcroot_dispatch_install(TAWC_SYS_flock, handle_flock);
	static const int lk[] = { 5, 6, 7, 36, 37, 38 };   /* fcntl's locks */
	for (size_t i = 0; i < sizeof lk / sizeof *lk; i++)
		tawcroot_dispatch_trap_if(TAWC_SYS_fcntl, TAWC_TRAP_ARG_EQ, 1,
					  (uint32_t)lk[i]);
}
