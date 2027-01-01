#include "remote_app.h"

#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/vfs.h>
#include <unistd.h>

struct one { struct remote_app *a; int fd; };

static long neg(long rv) { return rv < 0 ? -errno : rv; }

static void *answer(void *arg)
{
	struct one o = *(struct one *)arg;
	struct remote_app *a = o.a;
	free(arg);
	char m[16384];
	ssize_t n = recv(o.fd, m, sizeof m - 1, 0);
	if (n < (ssize_t)sizeof(struct tawc_remote_req)) goto out;
	m[n] = 0;
	struct tawc_remote_req q;
	memcpy(&q, m, sizeof q);
	const char *src = m + sizeof q;
	const char *p1 = src + strlen(src) + 1, *p2 = p1 + strlen(p1) + 1;
	__atomic_add_fetch(&a->asked[q.op & 31], 1, __ATOMIC_SEQ_CST);
	if (q.op != TAWC_ROP_PREPARE) {
		a->last = q;
		snprintf(a->p1, sizeof a->p1, "%s", p1);
		snprintf(a->p2, sizeof a->p2, "%s", p2);
	}
	if (a->never) {
		/* Until the program goes. */
		(void)recv(o.fd, m, 1, 0);
		goto out;
	}
	if (a->delay_ms) usleep((useconds_t)a->delay_ms * 1000);
	struct tawc_remote_rep r = { 0 };
	int pass = -1;
	char at[1024], to[1024];
	snprintf(at, sizeof at, "%s/%s", a->src, p1);
	snprintf(to, sizeof to, "%s/%s", a->src, p2);
	if (strcmp(src, a->src) && q.op != TAWC_ROP_FDPATH) {
		r.rv = -ENOTCONN;
	} else switch (q.op) {
	case TAWC_ROP_PREPARE:
		if (a->lease_ms) {
			int64_t l[2] = { a->lease_ms, 1 };
			memcpy(r.data, l, r.len = sizeof l);
		}
		break;
	case TAWC_ROP_OPEN:
		if (!strcmp(p1, "stream")) {
			pass = open(at, O_RDONLY | O_CLOEXEC);
			r.has_fd = 1;
		} else if (!strcmp(p1, "hollow") && q.c >= a->fills) {
			struct timespec ts[2] = { { 1, 0 }, { 0, UTIME_OMIT } };
			int fd = open(at, O_WRONLY | O_CLOEXEC);
			if (pwrite(fd, "contents", 8, 0) != 8) r.rv = -EIO;
			futimens(fd, ts);
			close(fd);
		}
		break;
	case TAWC_ROP_UNLINK:
		r.rv = neg(q.flags & AT_REMOVEDIR ? rmdir(at) : unlink(at));
		break;
	case TAWC_ROP_MKDIR: r.rv = neg(mkdir(at, (mode_t)q.a)); break;
	case TAWC_ROP_RENAME: r.rv = neg(rename(at, to)); break;
	case TAWC_ROP_SYMLINK: r.rv = neg(symlink("munged", at)); break;
	case TAWC_ROP_CHMOD: r.rv = neg(chmod(at, (mode_t)q.a)); break;
	case TAWC_ROP_CREATE: r.rv = neg(mknod(at, S_IFREG | 0644, 0)); break;
	case TAWC_ROP_TRUNCATE: r.rv = neg(truncate(at, q.a)); break;
	case TAWC_ROP_STATFS: {
		struct statfs f = { .f_type = 0x65735546, .f_bsize = 4096, .f_blocks = 1000 };
		memcpy(r.data, &f, r.len = sizeof f);
		break;
	}
	case TAWC_ROP_READLINK:
		r.len = (uint32_t)snprintf(r.data, sizeof r.data, "/as/over/there");
		break;
	default: break;
	}
	struct iovec v = { &r, offsetof(struct tawc_remote_rep, data) + r.len };
	union { char b[CMSG_SPACE(sizeof(int))]; size_t align; } cb = { 0 };
	struct msghdr h = { .msg_iov = &v, .msg_iovlen = 1 };
	if (pass >= 0) {
		h.msg_control = cb.b;
		h.msg_controllen = sizeof cb.b;
		struct cmsghdr *c = CMSG_FIRSTHDR(&h);
		c->cmsg_level = SOL_SOCKET;
		c->cmsg_type = SCM_RIGHTS;
		c->cmsg_len = CMSG_LEN(sizeof(int));
		memcpy(CMSG_DATA(c), &pass, sizeof(int));
	}
	(void)sendmsg(o.fd, &h, MSG_NOSIGNAL);
	if (pass >= 0) close(pass);
out:
	close(o.fd);
	return 0;
}

static void *serve(void *arg)
{
	struct remote_app *a = arg;
	int sock = a->sock;
	for (;;) {
		int fd = accept4(sock, 0, 0, SOCK_CLOEXEC);
		if (fd < 0) break;
		struct one *o = malloc(sizeof *o);
		*o = (struct one){ a, fd };
		pthread_t t;
		if (pthread_create(&t, 0, answer, o)) { close(fd); free(o); continue; }
		pthread_detach(t);
	}
	close(sock);
	return 0;
}

bool remote_app_start(struct remote_app *a, const char *src)
{
	snprintf(a->src, sizeof a->src, "%s", src);
	struct sockaddr_un sa = { .sun_family = AF_UNIX };
	int n = snprintf(sa.sun_path + 1, sizeof sa.sun_path - 1, TAWC_REMOTE_SOCK "%d", (int)getuid());
	a->sock = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
	/* The last test's may still be closing. */
	for (int i = 0; bind(a->sock, (struct sockaddr *)&sa, (socklen_t)(3 + n)); i++) {
		if (i == 100) return false;
		usleep(10000);
	}
	pthread_t t;
	if (listen(a->sock, 128) || pthread_create(&t, 0, serve, a)) return false;
	pthread_detach(t);
	return true;
}

void remote_app_stop(struct remote_app *a)
{
	shutdown(a->sock, SHUT_RDWR);
	usleep(30000);
}
