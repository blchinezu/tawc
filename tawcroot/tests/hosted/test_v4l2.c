/* Virtual V4L2 devices (v4l2_emu.c) against a fake camera server: the
 * open handshake, format negotiation, buffers through the mmap trap,
 * frames through DQBUF, and STREAMOFF's drain. The server speaks the
 * wire protocol in notes/camera.md and fills frame N with byte N: over
 * the socket like an older app, or into the buffers it is handed. */

#include <cleat/test.h>

#include <errno.h>
#include <fcntl.h>
#include <linux/videodev2.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include "hosted.h"

#include "fdtab.h"
#include "sysnr.h"
#include "v4l2_emu.h"

/* ---- fake server ---------------------------------------------------- */

struct req { uint32_t op, a, b, c, d, e; };
struct info {
	uint32_t magic, status;
	char     card[32];
	uint32_t n_sizes;
	uint32_t sizes[16][3];
	uint32_t version, reserved[4];
};
struct frame { uint32_t kind, length, index, reserved; uint64_t ts; };

#define MAGIC 0x4d435754u

struct server {
	int       lfd;
	pthread_t accept_thread;
	pthread_t conn[8];
	int       n_conn;
	int       starts, stops;  /* seen, for the tests */
	uint32_t  last_fps;
	int       version;        /* told to clients; 0: an old app */
	int       no_map;         /* gets the buffers, can't map them */
	int       handed, placed; /* BUFFERS seen, frames written into them */
	int       seals;
};

static int read_full(int fd, void *buf, size_t n)
{
	size_t got = 0;
	while (got < n) {
		ssize_t r = read(fd, (char *)buf + got, n - got);
		if (r <= 0) return -1;
		got += (size_t)r;
	}
	return 0;
}

static int write_full(int fd, const void *buf, size_t n)
{
	size_t done = 0;
	while (done < n) {
		ssize_t r = send(fd, (const char *)buf + done, n - done,
				 MSG_NOSIGNAL);
		if (r <= 0) return -1;
		done += (size_t)r;
	}
	return 0;
}

/* One request; *mfd is the fd that came with it, or -1. */
static int read_req(int fd, struct req *q, int *mfd)
{
	union { struct cmsghdr h; char b[CMSG_SPACE(sizeof(int))]; } c;
	struct iovec iov = { q, sizeof *q };
	struct msghdr m = { .msg_iov = &iov, .msg_iovlen = 1,
			    .msg_control = &c, .msg_controllen = sizeof c };
	*mfd = -1;
	ssize_t r = recvmsg(fd, &m, MSG_CMSG_CLOEXEC);
	if (r <= 0) return -1;
	struct cmsghdr *h = CMSG_FIRSTHDR(&m);
	if (h && h->cmsg_type == SCM_RIGHTS)
		memcpy(mfd, CMSG_DATA(h), sizeof *mfd);
	return read_full(fd, (char *)q + r, sizeof *q - (size_t)r);
}

struct conn_arg { struct server *s; int fd; };

static void *conn_main(void *p)
{
	struct conn_arg *ca = p;
	struct server *s = ca->s;
	int fd = ca->fd;
	free(ca);
	struct req q;
	if (read_full(fd, &q, sizeof q) || q.op != 0 || q.a != MAGIC) {
		close(fd);
		return NULL;
	}
	struct info in = { .magic = MAGIC, .status = q.c == 0 ? 0 : 1 };
	snprintf(in.card, sizeof in.card, "Fake camera");
	in.n_sizes = 3;
	in.sizes[0][0] = 640; in.sizes[0][1] = 480; in.sizes[0][2] = 30;
	in.sizes[1][0] = 320; in.sizes[1][1] = 240; in.sizes[1][2] = 30;
	in.sizes[2][0] = 7;   in.sizes[2][1] = 5;   in.sizes[2][2] = 30;
	in.version = (uint32_t)s->version;
	if (write_full(fd, &in, sizeof in) || in.status) {
		close(fd);
		return NULL;
	}
	static uint8_t img[640 * 480 * 3 / 2];
	uint32_t size = 0, seq = 0;
	int streaming = 0, mfd;
	uint8_t *bufs = NULL;
	size_t span = 0, stride = 0;
	while (read_req(fd, &q, &mfd) == 0) {
		uint32_t credits = 0;
		if (q.op == 4) {
			__atomic_add_fetch(&s->handed, 1, __ATOMIC_RELAXED);
			__atomic_store_n(&s->seals, fcntl(mfd, F_GET_SEALS),
					 __ATOMIC_RELAXED);
			stride = q.b;
			span = (size_t)q.a * q.b;
			if (!s->no_map)
				bufs = mmap(NULL, span, PROT_READ | PROT_WRITE,
					    MAP_SHARED, mfd, 0);
			close(mfd);
		} else if (q.op == 1) {
			size = q.a * q.b * 3 / 2;
			streaming = 1;
			credits = q.e;
			__atomic_add_fetch(&s->starts, 1, __ATOMIC_RELAXED);
			__atomic_store_n(&s->last_fps, q.d, __ATOMIC_RELAXED);
		} else if (q.op == 2 && streaming) {
			credits = q.a;
		} else if (q.op == 3) {
			streaming = 0;
			if (bufs) munmap(bufs, span);
			bufs = NULL;
			__atomic_add_fetch(&s->stops, 1, __ATOMIC_RELAXED);
			struct frame f = { .kind = 2 };
			if (write_full(fd, &f, sizeof f)) break;
		}
		for (; credits; credits--) {
			struct frame f = { .kind = 1, .length = size,
					   .ts = 1000000000ULL * 7 + seq };
			if (bufs && q.op == 2) {
				f.kind = 3;
				f.index = q.b;
				memset(bufs + q.b * stride, (int)(seq++ & 0xff),
				       size);
				__atomic_add_fetch(&s->placed, 1,
						   __ATOMIC_RELAXED);
				if (write_full(fd, &f, sizeof f)) break;
				continue;
			}
			memset(img, (int)(seq & 0xff), size);
			seq++;
			if (write_full(fd, &f, sizeof f) ||
			    write_full(fd, img, size))
				break;
		}
	}
	if (bufs) munmap(bufs, span);
	close(fd);
	return NULL;
}

static void *accept_main(void *p)
{
	struct server *s = p;
	for (;;) {
		int c = accept4(s->lfd, NULL, NULL, SOCK_CLOEXEC);
		if (c < 0) break;
		if (s->n_conn == 8) {
			close(c);
			continue;
		}
		struct conn_arg *ca = malloc(sizeof *ca);
		ca->s = s;
		ca->fd = c;
		pthread_create(&s->conn[s->n_conn++], NULL, conn_main, ca);
	}
	return NULL;
}

/* Listen on <host_dir>/camera.sock. 0 when bind is denied (the shell
 * domain on a device may not bind in its scratch dir): the caller
 * skips. */
static int server_start(TestCtx *test_ctx, struct server *s,
			const char *host_dir)
{
	memset(s, 0, sizeof *s);
	s->lfd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
	test_true(s->lfd >= 0);
	struct sockaddr_un un = { .sun_family = AF_UNIX };
	snprintf(un.sun_path, sizeof un.sun_path, "%s/camera.sock", host_dir);
	if (bind(s->lfd, (struct sockaddr *)&un, sizeof un) != 0 &&
	    (errno == EACCES || errno == EPERM)) {
		printf("    skipping (AF_UNIX bind denied)\n");
		close(s->lfd);
		return 0;
	}
	test_int_eq(listen(s->lfd, 16), 0);
	test_int_eq(pthread_create(&s->accept_thread, NULL, accept_main, s),
		    0);
	return 1;
}

/* Every client fd must be closed first: connection threads end on EOF. */
static void server_stop(struct server *s)
{
	shutdown(s->lfd, SHUT_RDWR);
	pthread_join(s->accept_thread, NULL);
	for (int i = 0; i < s->n_conn; i++) pthread_join(s->conn[i], NULL);
	close(s->lfd);
}

/* ---- helpers ---------------------------------------------------------- */

#define vopen(path, flags) \
	th_sys(TAWC_SYS_openat, AT_FDCWD, (path), (flags), 0, 0, 0)
#define vioctl(fd, cmd, arg) th_sys(TAWC_SYS_ioctl, (fd), (cmd), (arg), 0, 0, 0)

static int wait_readable(int fd, int ms)
{
	struct pollfd p = { .fd = fd, .events = POLLIN };
	return poll(&p, 1, ms) == 1 && (p.revents & POLLIN);
}

/* ---- tests ------------------------------------------------------------ */

test(hosted_v4l2_match)
{
	test_int_eq(tawcroot_v4l2_match("/dev/video0"), 0);
	test_int_eq(tawcroot_v4l2_match("/dev/video7"), 7);
	test_int_eq(tawcroot_v4l2_match("/dev/video8"), -1);
	test_int_eq(tawcroot_v4l2_match("/dev/video10"), -1);
	test_int_eq(tawcroot_v4l2_match("/dev/video"), -1);
	test_int_eq(tawcroot_v4l2_match("/dev/video0/"), -1);
	test_int_eq(tawcroot_v4l2_match("dev/video0"), -1);
	test_int_eq(tawcroot_v4l2_match("/dev/vid"), -1);
}

/* No server: the path resolves as before (no /dev in the test tree). */
test(hosted_v4l2_no_server_is_enoent)
{
	th_view v;
	th_setup(&v, "v4l2-none");
	th_add_bind(&v, "/usr/share/tawc");
	test_int_eq(vopen("/dev/video0", O_RDWR), -ENOENT);
	th_teardown(&v);
}

test(hosted_v4l2_query_and_formats)
{
	th_view v;
	th_setup(&v, "v4l2-fmt");
	struct server s;
	if (!server_start(test_ctx, &s, th_add_bind(&v, "/usr/share/tawc"))) {
		th_teardown(&v);
		return;
	}

	/* The server has no camera 1. */
	test_int_eq(vopen("/dev/video1", O_RDONLY), -ENOENT);

	long fd = vopen("/dev/video0", O_RDONLY);
	test_true(fd >= TAWCROOT_RESERVED_FD_BASE);
	test_int_eq(fcntl((int)fd, F_GETFD), 0);

	struct v4l2_capability cap;
	test_int_eq(vioctl(fd, VIDIOC_QUERYCAP, &cap), 0);
	test_str_eq((char *)cap.driver, "tawc");
	test_str_eq((char *)cap.card, "Fake camera");
	test_str_eq((char *)cap.bus_info, "platform:tawc-camera-0");
	test_int_eq(cap.device_caps,
		    (V4L2_CAP_VIDEO_CAPTURE | V4L2_CAP_STREAMING));
	test_true(cap.capabilities & V4L2_CAP_DEVICE_CAPS);

	struct v4l2_fmtdesc fd0 = { .index = 0,
				    .type = V4L2_BUF_TYPE_VIDEO_CAPTURE };
	test_int_eq(vioctl(fd, VIDIOC_ENUM_FMT, &fd0), 0);
	test_int_eq(fd0.pixelformat, V4L2_PIX_FMT_YUV420);
	fd0.index = 1;
	test_int_eq(vioctl(fd, VIDIOC_ENUM_FMT, &fd0), -EINVAL);

	/* The odd 7x5 size was dropped: two sizes remain. */
	struct v4l2_frmsizeenum fs = { .pixel_format = V4L2_PIX_FMT_YUV420 };
	test_int_eq(vioctl(fd, VIDIOC_ENUM_FRAMESIZES, &fs), 0);
	test_int_eq(fs.discrete.width, 640);
	fs.index = 1;
	test_int_eq(vioctl(fd, VIDIOC_ENUM_FRAMESIZES, &fs), 0);
	test_int_eq(fs.discrete.height, 240);
	fs.index = 2;
	test_int_eq(vioctl(fd, VIDIOC_ENUM_FRAMESIZES, &fs), -EINVAL);
	fs.index = 0;
	fs.pixel_format = V4L2_PIX_FMT_MJPEG;
	test_int_eq(vioctl(fd, VIDIOC_ENUM_FRAMESIZES, &fs), -EINVAL);

	struct v4l2_frmivalenum fi = { .pixel_format = V4L2_PIX_FMT_YUV420,
				       .width = 320, .height = 240 };
	test_int_eq(vioctl(fd, VIDIOC_ENUM_FRAMEINTERVALS, &fi), 0);
	test_int_eq(fi.discrete.denominator, 30);
	fi.index = 1;
	test_int_eq(vioctl(fd, VIDIOC_ENUM_FRAMEINTERVALS, &fi), 0);
	test_int_eq(fi.discrete.denominator, 15);
	fi.index = 2;
	test_int_eq(vioctl(fd, VIDIOC_ENUM_FRAMEINTERVALS, &fi), -EINVAL);

	/* TRY_FMT snaps the size and the format, and changes nothing. */
	struct v4l2_format f = { .type = V4L2_BUF_TYPE_VIDEO_CAPTURE };
	f.fmt.pix.width = 1280;
	f.fmt.pix.height = 720;
	f.fmt.pix.pixelformat = V4L2_PIX_FMT_MJPEG;
	test_int_eq(vioctl(fd, VIDIOC_TRY_FMT, &f), 0);
	test_int_eq(f.fmt.pix.width, 640);
	test_int_eq(f.fmt.pix.height, 480);
	test_int_eq(f.fmt.pix.pixelformat, V4L2_PIX_FMT_YUV420);
	test_int_eq(f.fmt.pix.bytesperline, 640);
	test_int_eq(f.fmt.pix.sizeimage, 640 * 480 * 3 / 2);
	f.fmt.pix.width = 300;
	f.fmt.pix.height = 200;
	test_int_eq(vioctl(fd, VIDIOC_S_FMT, &f), 0);
	test_int_eq(f.fmt.pix.width, 320);
	memset(&f.fmt, 0, sizeof f.fmt);
	test_int_eq(vioctl(fd, VIDIOC_G_FMT, &f), 0);
	test_int_eq(f.fmt.pix.height, 240);
	f.type = V4L2_BUF_TYPE_VIDEO_OUTPUT;
	test_int_eq(vioctl(fd, VIDIOC_G_FMT, &f), -EINVAL);

	struct v4l2_streamparm sp = { .type = V4L2_BUF_TYPE_VIDEO_CAPTURE };
	test_int_eq(vioctl(fd, VIDIOC_G_PARM, &sp), 0);
	test_true(sp.parm.capture.capability & V4L2_CAP_TIMEPERFRAME);
	test_int_eq(sp.parm.capture.timeperframe.denominator, 30);
	sp.parm.capture.timeperframe.numerator = 1;
	sp.parm.capture.timeperframe.denominator = 15;
	test_int_eq(vioctl(fd, VIDIOC_S_PARM, &sp), 0);
	test_int_eq(sp.parm.capture.timeperframe.denominator, 15);
	sp.parm.capture.timeperframe.denominator = 120;
	test_int_eq(vioctl(fd, VIDIOC_S_PARM, &sp), 0);
	test_int_eq(sp.parm.capture.timeperframe.denominator, 30);

	struct v4l2_input in = { .index = 0 };
	test_int_eq(vioctl(fd, VIDIOC_ENUMINPUT, &in), 0);
	test_int_eq(in.type, V4L2_INPUT_TYPE_CAMERA);
	in.index = 1;
	test_int_eq(vioctl(fd, VIDIOC_ENUMINPUT, &in), -EINVAL);
	int input = 5;
	test_int_eq(vioctl(fd, VIDIOC_G_INPUT, &input), 0);
	test_int_eq(input, 0);

	struct v4l2_queryctrl qc = { .id = V4L2_CTRL_FLAG_NEXT_CTRL };
	test_int_eq(vioctl(fd, VIDIOC_QUERYCTRL, &qc), -EINVAL);
	test_int_eq(vioctl(fd, VIDIOC_G_STD, &qc), -ENOTTY);

	/* 'V' ioctls on other fds are the kernel's. */
	int p[2];
	test_int_eq(pipe(p), 0);
	test_int_eq(vioctl(p[0], VIDIOC_QUERYCAP, &cap), -ENOTTY);
	close(p[0]);
	close(p[1]);

	test_int_eq(th_sys(TAWC_SYS_close, fd, 0, 0, 0, 0, 0), 0);
	/* Its state went with it. */
	test_int_eq(vioctl(fd, VIDIOC_QUERYCAP, &cap), -EBADF);
	server_stop(&s);
	th_teardown(&v);
}

static void *vmap(TestCtx *test_ctx, long fd, const struct v4l2_buffer *b)
{
	long m = th_sys(TAWC_SYS_mmap, 0, b->length, PROT_READ | PROT_WRITE,
			MAP_SHARED, fd, b->m.offset);
	test_true(m > 0);
	return (void *)m;
}

static void capture(TestCtx *test_ctx, int version, int no_map)
{
	th_view v;
	th_setup(&v, "v4l2-cap");
	struct server s;
	if (!server_start(test_ctx, &s, th_add_bind(&v, "/usr/share/tawc"))) {
		th_teardown(&v);
		return;
	}
	/* Before the first client connects. */
	s.version = version;
	s.no_map = no_map;

	long fd = vopen("/dev/video0", O_RDWR | O_NONBLOCK | O_CLOEXEC);
	test_true(fd >= TAWCROOT_RESERVED_FD_BASE);
	test_int_eq(fcntl((int)fd, F_GETFD), FD_CLOEXEC);
	test_true(fcntl((int)fd, F_GETFL) & O_NONBLOCK);

	struct v4l2_format f = { .type = V4L2_BUF_TYPE_VIDEO_CAPTURE };
	f.fmt.pix.width = 320;
	f.fmt.pix.height = 240;
	f.fmt.pix.pixelformat = V4L2_PIX_FMT_YUV420;
	test_int_eq(vioctl(fd, VIDIOC_S_FMT, &f), 0);
	const uint32_t size = 320 * 240 * 3 / 2;

	int type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
	struct v4l2_buffer b = { .type = V4L2_BUF_TYPE_VIDEO_CAPTURE,
				 .memory = V4L2_MEMORY_MMAP };
	test_int_eq(vioctl(fd, VIDIOC_STREAMON, &type), -EINVAL);
	test_int_eq(vioctl(fd, VIDIOC_DQBUF, &b), -EINVAL);

	struct v4l2_requestbuffers rb = {
		.count = 20, .type = V4L2_BUF_TYPE_VIDEO_CAPTURE,
		.memory = V4L2_MEMORY_USERPTR,
	};
	test_int_eq(vioctl(fd, VIDIOC_REQBUFS, &rb), -EINVAL);
	rb.memory = V4L2_MEMORY_MMAP;
	test_int_eq(vioctl(fd, VIDIOC_REQBUFS, &rb), 0);
	test_int_eq(rb.count, 8);
	rb.count = 4;
	test_int_eq(vioctl(fd, VIDIOC_REQBUFS, &rb), 0);
	test_int_eq(rb.count, 4);
	test_true(rb.capabilities & V4L2_BUF_CAP_SUPPORTS_MMAP);
	/* No format change with buffers allocated. */
	test_int_eq(vioctl(fd, VIDIOC_S_FMT, &f), -EBUSY);

	uint8_t *map[4];
	for (uint32_t i = 0; i < 4; i++) {
		b.index = i;
		test_int_eq(vioctl(fd, VIDIOC_QUERYBUF, &b), 0);
		test_int_eq(b.length, size);
		test_false(b.flags & V4L2_BUF_FLAG_MAPPED);
		/* Only an exact buffer offset maps. */
		test_int_eq(th_sys(TAWC_SYS_mmap, 0, b.length, PROT_READ,
				   MAP_SHARED, fd, b.m.offset + 4096), -EINVAL);
		test_int_eq(th_sys(TAWC_SYS_mmap, 0, b.length, PROT_READ,
				   MAP_PRIVATE, fd, b.m.offset), -EINVAL);
		map[i] = vmap(test_ctx, fd, &b);
		test_int_eq(vioctl(fd, VIDIOC_QUERYBUF, &b), 0);
		test_true(b.flags & V4L2_BUF_FLAG_MAPPED);
		test_int_eq(vioctl(fd, VIDIOC_QBUF, &b), 0);
		test_true(b.flags & V4L2_BUF_FLAG_QUEUED);
	}
	test_int_eq(vioctl(fd, VIDIOC_QBUF, &b), -EINVAL);  /* twice */
	b.index = 4;
	test_int_eq(vioctl(fd, VIDIOC_QUERYBUF, &b), -EINVAL);

	test_int_eq(vioctl(fd, VIDIOC_STREAMON, &type), 0);
	/* libwebrtc's loop: poll, DQBUF, use, QBUF. */
	for (uint32_t n = 0; n < 12; n++) {
		test_true(wait_readable((int)fd, 2000));
		memset(&b, 0, sizeof b);
		b.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
		b.memory = V4L2_MEMORY_MMAP;
		test_int_eq(vioctl(fd, VIDIOC_DQBUF, &b), 0);
		test_int_eq(b.index, n % 4);
		test_int_eq(b.sequence, n);
		test_int_eq(b.bytesused, size);
		test_false(b.flags & (V4L2_BUF_FLAG_QUEUED |
				      V4L2_BUF_FLAG_ERROR));
		test_int_eq(b.timestamp.tv_sec, 7);
		test_int_eq(b.timestamp.tv_usec, n / 1000);
		const uint8_t *img = map[b.index];
		test_int_eq(img[0], n);
		test_int_eq(img[size - 1], n);
		test_int_eq(vioctl(fd, VIDIOC_QBUF, &b), 0);
	}
	test_int_eq(__atomic_load_n(&s.starts, __ATOMIC_RELAXED), 1);
	test_int_eq(__atomic_load_n(&s.last_fps, __ATOMIC_RELAXED), 30);

	/* STREAMOFF drains the frames in flight; the queue is empty. */
	test_int_eq(vioctl(fd, VIDIOC_STREAMOFF, &type), 0);
	test_int_eq(__atomic_load_n(&s.stops, __ATOMIC_RELAXED), 1);
	test_int_eq(__atomic_load_n(&s.handed, __ATOMIC_RELAXED),
		    (version >= 2));
	if (version >= 2)
		test_true(__atomic_load_n(&s.seals, __ATOMIC_RELAXED) &
			  F_SEAL_SHRINK);
	/* Four queued, twelve queued again. */
	test_int_eq(__atomic_load_n(&s.placed, __ATOMIC_RELAXED),
		    (version >= 2 && !no_map ? 16 : 0));
	test_false(wait_readable((int)fd, 50));
	test_int_eq(vioctl(fd, VIDIOC_DQBUF, &b), -EINVAL);
	b.index = 0;
	test_int_eq(vioctl(fd, VIDIOC_QUERYBUF, &b), 0);
	test_false(b.flags & V4L2_BUF_FLAG_QUEUED);

	/* Streaming again: nothing queued, so nothing arrives. */
	test_int_eq(vioctl(fd, VIDIOC_STREAMON, &type), 0);
	test_false(wait_readable((int)fd, 50));
	test_int_eq(vioctl(fd, VIDIOC_DQBUF, &b), -EAGAIN);
	b.index = 2;
	test_int_eq(vioctl(fd, VIDIOC_QBUF, &b), 0);
	test_true(wait_readable((int)fd, 2000));
	test_int_eq(vioctl(fd, VIDIOC_DQBUF, &b), 0);
	test_int_eq(b.index, 2);
	test_int_eq(b.sequence, 0);
	/* Blocking mode waits for the frame instead of EAGAIN. */
	test_int_eq(fcntl((int)fd, F_SETFL, 0), 0);
	test_int_eq(vioctl(fd, VIDIOC_QBUF, &b), 0);
	test_int_eq(vioctl(fd, VIDIOC_DQBUF, &b), 0);
	test_int_eq(b.sequence, 1);

	for (int i = 0; i < 4; i++) munmap(map[i], size);
	/* Closing while streaming: the server sees EOF. */
	test_int_eq(th_sys(TAWC_SYS_close, fd, 0, 0, 0, 0, 0), 0);
	server_stop(&s);
	th_teardown(&v);
}

/* An older app, without BUFFERS: every frame over the socket. */
test(hosted_v4l2_capture)
{
	capture(test_ctx, 0, 0);
}

test(hosted_v4l2_capture_in_place)
{
	capture(test_ctx, 2, 0);
}

/* The server takes the buffers but can't map them. */
test(hosted_v4l2_capture_unmapped)
{
	capture(test_ctx, 2, 1);
}

/* mmap of anything but a device goes straight to the kernel. */
test(hosted_v4l2_mmap_passthrough)
{
	th_view v;
	th_setup(&v, "v4l2-mmap");
	long m = th_sys(TAWC_SYS_mmap, 0, 4096, PROT_READ | PROT_WRITE,
			MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	test_true(m > 0);
	((char *)m)[0] = 1;
	munmap((void *)m, 4096);
	int lo = open("/dev/zero", O_RDONLY | O_CLOEXEC);
	int hi = fcntl(lo, F_DUPFD_CLOEXEC, TAWCROOT_RESERVED_FD_BASE);
	close(lo);
	test_true(hi >= TAWCROOT_RESERVED_FD_BASE);
	m = th_sys(TAWC_SYS_mmap, 0, 4096, PROT_READ, MAP_PRIVATE, hi, 0);
	test_true(m > 0);
	test_int_eq(((char *)m)[0], 0);
	munmap((void *)m, 4096);
	close(hi);
	th_teardown(&v);
}
