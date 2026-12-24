/* Virtual V4L2 capture devices.
 *
 * Android gives apps no /dev/video* and no way to create one (no
 * v4l2loopback without root), so tawcroot answers the V4L2 API itself
 * for /dev/video0 .. /dev/video<TAWCROOT_V4L2_MAX_DEVICES - 1>, and the
 * TAWC app supplies the pictures (notes/camera.md). Linux apps that
 * capture through V4L2 (Firefox's default backend, Chromium, ffmpeg,
 * GStreamer, OBS) then see an ordinary webcam.
 *
 * The device fd is an AF_UNIX stream socket connected to the app's
 * camera server (tawcroot_v4l2_socket, a guest path). open() sends
 * HELLO and reads the camera's INFO (name, sizes); a server that isn't
 * running, or has no camera with that index, makes it -ENOENT.
 * Streaming sends START with the format; the server then sends one
 * frame per credit, a credit being a queued buffer (one for each at
 * STREAMON, every later QBUF one more), so at most the queued
 * buffers' worth of frames is ever in flight. The server gets the
 * buffers' memfd at STREAMON and writes a frame straight into the
 * oldest queued buffer; DQBUF then only reads its header. A server that
 * is older or couldn't map them sends the frame over the socket, and
 * DQBUF reads it into the same buffer. poll() on the socket
 * is therefore native and right: readable exactly when a frame is
 * waiting. STREAMOFF sends STOP and drains to the server's STOPPED.
 *
 * Buffers live in one memfd per device (a reserved fd), mapped here
 * for the reads and mapped by the guest through the mmap trap. The
 * device fd sits at or above TAWCROOT_RESERVED_FD_BASE, where close
 * and mmap trap (fdtab.h), so neither costs anything elsewhere; ioctl
 * traps for the 'V' type only.
 *
 * Format: planar YUV 4:2:0 (YU12) only, the format libwebrtc prefers
 * up to VGA and what the server produces from Android's YUV_420_888.
 * TRY_FMT/S_FMT snap to the nearest size the server offered.
 *
 * State is per process: a fork child or a new image that inherits the
 * fd gets ENOTTY from every ioctl (the socket's own answer). Slots are
 * owned by the opening tgid, so a vfork child closing the fd never
 * touches the parent's state. */

#include <stddef.h>
#include <stdint.h>

#include <linux/mman.h>
#include <linux/videodev2.h>
#include <sys/stat.h>

#include "dispatch.h"
#include "errno_neg.h"
#include "fdtab.h"
#include "loader_exec.h"
#include "raw_sys.h"
#include "syscalls_socket.h"
#include "sysnr.h"
#include "tawc_string.h"
#include "tawc_uapi.h"
#include "usercopy.h"
#include "v4l2_emu.h"

#define AF_UNIX_FAM     1
#define SOCK_STREAM_T   1
#define SOL_SOCKET_L    1
#define SCM_RIGHTS_T    1
#define MSG_DONTWAIT_F  0x40
#define MSG_NOSIGNAL_F  0x4000
#define POLLIN_F        0x1
#define POLLOUT_F       0x4
#define CLOCK_MONO      1
#define SIGSYS_NR       31

const char *tawcroot_v4l2_socket = "/usr/share/tawc/camera.sock";

/* ---- wire protocol (notes/camera.md) -------------------------------- */

#define CAM_MAGIC   0x4d435754u  /* "TWCM" */
#define CAM_VERSION 2u

enum {
	CAM_HELLO = 0, CAM_START = 1, CAM_CREDIT = 2, CAM_STOP = 3,
	CAM_BUFFERS = 4,
};
enum { CAM_FRAME = 1, CAM_STOPPED = 2, CAM_PLACED = 3 };

#define CAM_MAX_SIZES 16

/* Client to server: op and five arguments. */
struct cam_req {
	uint32_t op, a, b, c, d, e;
};

/* Server's answer to HELLO. */
struct cam_info {
	uint32_t magic;
	uint32_t status;              /* 0: the camera exists */
	char     card[32];
	uint32_t n_sizes;
	uint32_t sizes[CAM_MAX_SIZES][3];   /* width, height, max fps */
	uint32_t version;             /* 0 = 1; from 2 on it takes BUFFERS */
	uint32_t reserved[4];
};
_Static_assert(sizeof(struct cam_info) == 256, "cam_info wire size");

/* Server to client while streaming; `length` payload bytes follow a
 * FRAME. A PLACED one is in buffer `index` already. */
struct cam_frame {
	uint32_t kind;
	uint32_t length;
	uint32_t index;
	uint32_t reserved;
	uint64_t timestamp_ns;        /* CLOCK_MONOTONIC, 0 = unknown */
};
_Static_assert(sizeof(struct cam_frame) == 24, "cam_frame wire size");

/* A whole message (INFO, a frame header) or payload stalls at most
 * this long before the device counts as broken. */
#define STALL_MS        2000
#define MAX_DEVS        16
#define MAX_BUFS        8
#define MIN_BUFS        2
#define MAX_DIM         4096

/* ---- device table ---------------------------------------------------- */

enum { SLOT_FREE = 0, SLOT_SETUP, SLOT_OPEN };

struct vdev {
	int      state;               /* SLOT_*, atomic */
	int      lock;
	uint32_t gen;                 /* bumped on free */
	int      fd;
	int      pid;
	uint64_t ino;
	int      index;
	struct cam_info info;         /* sanitized: n_sizes >= 1 */
	uint32_t width, height, fps;
	uint32_t n_bufs;
	uint32_t stride;              /* buffer span in the memfd */
	int      memfd;               /* reserved; live iff map */
	uint8_t *map;
	uint8_t  queued[MAX_BUFS];
	uint8_t  mapped[MAX_BUFS];
	uint8_t  fifo[MAX_BUFS];      /* queued indexes, QBUF order */
	uint32_t fifo_head, fifo_len;
	uint32_t sequence;
	int      streaming;
	int      broken;
};

static struct vdev g_devs[MAX_DEVS];

static void spin_lock(int *l)
{
	while (__atomic_exchange_n(l, 1, __ATOMIC_ACQUIRE))
		(void)TAWC_RAW(TAWC_SYS_sched_yield, 0, 0, 0, 0, 0, 0);
}

static void spin_unlock(int *l)
{
	__atomic_store_n(l, 0, __ATOMIC_RELEASE);
}

static uint32_t sizeimage(uint32_t w, uint32_t h)
{
	return w * h + 2 * ((w + 1) / 2) * ((h + 1) / 2);
}

static uint64_t fd_ino(int fd)
{
	struct stat st;
	if (TAWC_RAW(TAWC_SYS_fstat, fd, (long)&st, 0, 0, 0, 0) != 0) return 0;
	return (uint64_t)st.st_ino;
}

/* The memfd is live iff map is set (a zeroed slot has neither). */
static void free_bufs(struct vdev *d)
{
	if (d->map) {
		(void)tawc_munmap(d->map, (size_t)d->stride * d->n_bufs);
		tawcroot_fd_forget_reserved(d->memfd);
		tawc_close(d->memfd);
	}
	d->map = 0;
	d->memfd = -1;
	d->n_bufs = 0;
	d->fifo_head = d->fifo_len = 0;
	memset(d->queued, 0, sizeof d->queued);
	memset(d->mapped, 0, sizeof d->mapped);
}

/* Release a locked slot. The socket is the guest's to close. */
static void slot_free_locked(struct vdev *d)
{
	free_bufs(d);
	d->streaming = 0;
	d->fd = -1;
	d->pid = 0;
	__atomic_add_fetch(&d->gen, 1, __ATOMIC_RELAXED);
	__atomic_store_n(&d->state, SLOT_FREE, __ATOMIC_RELEASE);
}

/* This process's device on `fd`, locked, or NULL. A slot whose socket
 * is gone (the number now names something else) is freed on the way. */
static struct vdev *dev_get(int fd)
{
	if (fd < TAWCROOT_RESERVED_FD_BASE) return 0;
	int pid = (int)tawc_getpid();
	for (int i = 0; i < MAX_DEVS; i++) {
		struct vdev *d = &g_devs[i];
		if (__atomic_load_n(&d->state, __ATOMIC_ACQUIRE) != SLOT_OPEN ||
		    __atomic_load_n(&d->fd, __ATOMIC_RELAXED) != fd ||
		    __atomic_load_n(&d->pid, __ATOMIC_RELAXED) != pid)
			continue;
		spin_lock(&d->lock);
		if (d->state == SLOT_OPEN && d->fd == fd && d->pid == pid) {
			if (fd_ino(fd) == d->ino) return d;
			slot_free_locked(d);
		}
		spin_unlock(&d->lock);
	}
	return 0;
}

void tawcroot_v4l2_closing(int fd)
{
	struct vdev *d = dev_get(fd);
	if (!d) return;
	slot_free_locked(d);
	spin_unlock(&d->lock);
}

void tawcroot_v4l2_reset(void)
{
	for (int i = 0; i < MAX_DEVS; i++) {
		struct vdev *d = &g_devs[i];
		spin_lock(&d->lock);
		if (d->state != SLOT_FREE) slot_free_locked(d);
		spin_unlock(&d->lock);
	}
}

int tawcroot_v4l2_match(const char *path)
{
	static const char pre[] = "/dev/video";
	for (size_t i = 0; i < sizeof pre - 1; i++)
		if (path[i] != pre[i]) return -1;
	const char *n = path + sizeof pre - 1;
	if (n[0] < '0' || n[0] > '9' || n[1] != '\0') return -1;
	int idx = n[0] - '0';
	return idx < TAWCROOT_V4L2_MAX_DEVICES ? idx : -1;
}

/* ---- socket I/O ------------------------------------------------------ */

struct tawc_pollfd {
	int   fd;
	short events, revents;
};

/* 1 when `fd` has `ev`, 0 after `ms`, -EIO on hangup/error. */
static long wait_fd(int fd, short ev, int ms)
{
	struct tawc_pollfd p = { fd, ev, 0 };
	struct { long s, ns; } ts = { ms / 1000, (long)(ms % 1000) * 1000000L };
	long r = TAWC_RAW(TAWC_SYS_ppoll, (long)&p, 1, (long)&ts, 0, 8, 0);
	if (r < 0) return r;
	if (r == 0) return 0;
	return (p.revents & ev) ? 1 : TAWC_EIO;
}

static long send_all(int fd, const void *buf, size_t n)
{
	size_t done = 0;
	while (done < n) {
		long r = TAWC_RAW(TAWC_SYS_sendto, fd, (long)buf + (long)done,
				  (long)(n - done),
				  MSG_DONTWAIT_F | MSG_NOSIGNAL_F, 0, 0);
		if (r > 0) {
			done += (size_t)r;
			continue;
		}
		if (r != TAWC_EAGAIN && r != TAWC_EINTR) return r ? r : TAWC_EIO;
		long w = wait_fd(fd, POLLOUT_F, STALL_MS);
		if (w <= 0) return w ? w : TAWC_EIO;
	}
	return 0;
}

/* Exactly `n` bytes; a stall longer than STALL_MS or EOF is -EIO. */
static long recv_all(int fd, void *buf, size_t n)
{
	size_t got = 0;
	while (got < n) {
		long r = TAWC_RAW(TAWC_SYS_recvfrom, fd, (long)buf + (long)got,
				  (long)(n - got), MSG_DONTWAIT_F, 0, 0);
		if (r > 0) {
			got += (size_t)r;
			continue;
		}
		if (r == 0) return TAWC_EIO;
		if (r != TAWC_EAGAIN && r != TAWC_EINTR) return r;
		long w = wait_fd(fd, POLLIN_F, STALL_MS);
		if (w <= 0) return w ? w : TAWC_EIO;
	}
	return 0;
}

/* Read and drop `n` payload bytes. */
static long recv_discard(int fd, size_t n)
{
	const size_t cap = 64 * 1024;
	long m = tawc_mmap(0, cap, PROT_READ | PROT_WRITE,
			   MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	if (m < 0) return m;
	long e = 0;
	while (n && !e) {
		size_t k = n < cap ? n : cap;
		e = recv_all(fd, (void *)m, k);
		n -= k;
	}
	(void)tawc_munmap((void *)m, cap);
	return e;
}

static long send_req(struct vdev *d, uint32_t op, uint32_t a, uint32_t b,
		     uint32_t c, uint32_t dd, uint32_t e)
{
	struct cam_req q = { op, a, b, c, dd, e };
	long r = send_all(d->fd, &q, sizeof q);
	if (r < 0) d->broken = 1;
	return r;
}

/* Hand the server the buffers' memfd. Never waits, and nothing depends
 * on it getting there: a send that would block or fails leaves the
 * server without buffers, and frames come over the socket. */
static void send_buffers(struct vdev *d)
{
	struct cam_req q = { CAM_BUFFERS, d->n_bufs, d->stride, 0, 0, 0 };
	struct { uint64_t base, len; } iov = { (uint64_t)(uintptr_t)&q,
					       sizeof q };
	struct {
		uint64_t len;
		int32_t  level, type, fd, pad;
	} ctl = { 20, SOL_SOCKET_L, SCM_RIGHTS_T, d->memfd, 0 };
	struct {
		uint64_t name;
		uint32_t namelen, pad;
		uint64_t iov, iovlen, control, controllen;
		uint32_t flags, pad2;
	} mh;
	memset(&mh, 0, sizeof mh);
	mh.iov = (uint64_t)(uintptr_t)&iov;
	mh.iovlen = 1;
	mh.control = (uint64_t)(uintptr_t)&ctl;
	mh.controllen = sizeof ctl;
	long r = TAWC_RAW(TAWC_SYS_sendmsg, d->fd, (long)&mh,
			  MSG_DONTWAIT_F | MSG_NOSIGNAL_F, 0, 0, 0);
	/* Part of a request would garble all that follow. */
	if (r > 0 && r < (long)sizeof q &&
	    send_all(d->fd, (char *)&q + r, sizeof q - (size_t)r) < 0)
		d->broken = 1;
}

/* A signal the guest doesn't block is pending: a blocking DQBUF gives
 * up with EINTR so it can be delivered (the handler runs masked). */
static int guest_signal_pending(ucontext_t *uc)
{
	uint64_t pend = 0, blocked = 0;
	if (TAWC_RAW(TAWC_SYS_rt_sigpending, (long)&pend, 8, 0, 0, 0, 0) < 0)
		return 0;
	if (uc) memcpy(&blocked, &uc->uc_sigmask, sizeof blocked);
	pend &= ~blocked & ~(1ULL << (SIGSYS_NR - 1));
	return pend != 0;
}

/* ---- open ------------------------------------------------------------ */

static void sanitize_info(struct cam_info *in)
{
	in->card[sizeof in->card - 1] = '\0';
	uint32_t n = in->n_sizes < CAM_MAX_SIZES ? in->n_sizes : CAM_MAX_SIZES;
	uint32_t k = 0;
	for (uint32_t i = 0; i < n; i++) {
		uint32_t w = in->sizes[i][0], h = in->sizes[i][1];
		uint32_t f = in->sizes[i][2];
		if (!w || !h || w > MAX_DIM || h > MAX_DIM || (w | h) & 1 ||
		    !f || f > 240)
			continue;
		in->sizes[k][0] = w;
		in->sizes[k][1] = h;
		in->sizes[k][2] = f;
		k++;
	}
	in->n_sizes = k;
}

static struct vdev *slot_claim(void)
{
	for (int i = 0; i < MAX_DEVS; i++) {
		int want = SLOT_FREE;
		if (__atomic_compare_exchange_n(&g_devs[i].state, &want,
						SLOT_SETUP, 0, __ATOMIC_ACQUIRE,
						__ATOMIC_RELAXED))
			return &g_devs[i];
	}
	return 0;
}

static long open_fail(struct vdev *d, long s, long err)
{
	if (s >= 0) tawc_close((int)s);
	__atomic_store_n(&d->state, SLOT_FREE, __ATOMIC_RELEASE);
	return err;
}

long tawcroot_v4l2_open(int index, int flags)
{
	struct vdev *d = slot_claim();
	if (!d) return TAWC_EBUSY;
	long s = TAWC_RAW(TAWC_SYS_socket, AF_UNIX_FAM,
			  SOCK_STREAM_T | O_CLOEXEC, 0, 0, 0, 0);
	if (s < 0) return open_fail(d, -1, s);
	if (tawcroot_unix_connect_guest((int)s, tawcroot_v4l2_socket) < 0)
		return open_fail(d, s, TAWC_ENOENT);
	struct cam_req hello = { CAM_HELLO, CAM_MAGIC, CAM_VERSION,
				 (uint32_t)index, 0, 0 };
	if (send_all((int)s, &hello, sizeof hello) < 0 ||
	    recv_all((int)s, &d->info, sizeof d->info) < 0 ||
	    d->info.magic != CAM_MAGIC || d->info.status != 0)
		return open_fail(d, s, TAWC_ENOENT);
	sanitize_info(&d->info);
	if (d->info.n_sizes == 0) return open_fail(d, s, TAWC_ENOENT);

	long fd = tawc_fcntl((int)s, (flags & O_CLOEXEC) ? F_DUPFD_CLOEXEC
							  : F_DUPFD,
			     TAWCROOT_RESERVED_FD_BASE);
	if (fd < 0) return open_fail(d, s, fd);
	tawc_close((int)s);
	if (flags & O_NONBLOCK) (void)tawc_fcntl((int)fd, F_SETFL, O_NONBLOCK);

	d->fd = (int)fd;
	d->pid = (int)tawc_getpid();
	d->ino = fd_ino((int)fd);
	d->index = index;
	d->width = d->info.sizes[0][0];
	d->height = d->info.sizes[0][1];
	d->fps = d->info.sizes[0][2];
	d->n_bufs = 0;
	d->stride = 0;
	d->memfd = -1;
	d->map = 0;
	d->fifo_head = d->fifo_len = 0;
	memset(d->queued, 0, sizeof d->queued);
	memset(d->mapped, 0, sizeof d->mapped);
	d->sequence = 0;
	d->streaming = 0;
	d->broken = 0;
	__atomic_store_n(&d->state, SLOT_OPEN, __ATOMIC_RELEASE);
	return fd;
}

/* ---- format ---------------------------------------------------------- */

/* The offered size nearest to w x h. */
static const uint32_t *nearest_size(const struct vdev *d, uint32_t w,
				    uint32_t h)
{
	const uint32_t *best = d->info.sizes[0];
	uint64_t best_d = ~0ULL;
	for (uint32_t i = 0; i < d->info.n_sizes; i++) {
		const uint32_t *s = d->info.sizes[i];
		int64_t dw = (int64_t)s[0] - w, dh = (int64_t)s[1] - h;
		uint64_t dist = (uint64_t)(dw < 0 ? -dw : dw) +
				(uint64_t)(dh < 0 ? -dh : dh);
		if (dist < best_d) {
			best_d = dist;
			best = s;
		}
	}
	return best;
}

static uint32_t max_fps(const struct vdev *d, uint32_t w, uint32_t h)
{
	for (uint32_t i = 0; i < d->info.n_sizes; i++)
		if (d->info.sizes[i][0] == w && d->info.sizes[i][1] == h)
			return d->info.sizes[i][2];
	return 0;
}

static void fill_pix(struct v4l2_pix_format *p, uint32_t w, uint32_t h)
{
	memset(p, 0, sizeof *p);
	p->width = w;
	p->height = h;
	p->pixelformat = V4L2_PIX_FMT_YUV420;
	p->field = V4L2_FIELD_NONE;
	p->bytesperline = w;
	p->sizeimage = sizeimage(w, h);
	/* Android's YUV_420_888 is full-range BT.601. */
	p->colorspace = V4L2_COLORSPACE_JPEG;
}

static long do_querycap(struct vdev *d, long arg)
{
	struct v4l2_capability c;
	memset(&c, 0, sizeof c);
	memcpy(c.driver, "tawc", 5);
	memcpy(c.card, d->info.card, sizeof c.card);
	static const char bus[] = "platform:tawc-camera-";
	memcpy(c.bus_info, bus, sizeof bus - 1);
	c.bus_info[sizeof bus - 1] = (uint8_t)('0' + d->index);
	c.version = 0x060100;   /* KERNEL_VERSION(6, 1, 0) */
	c.device_caps = V4L2_CAP_VIDEO_CAPTURE | V4L2_CAP_STREAMING;
	c.capabilities = c.device_caps | V4L2_CAP_DEVICE_CAPS;
	return tawc_copy_to_guest((void *)arg, &c, sizeof c) ? TAWC_EFAULT : 0;
}

static long do_enum_fmt(long arg)
{
	struct v4l2_fmtdesc f;
	if (tawc_copy_from_guest(&f, sizeof f, (const void *)arg))
		return TAWC_EFAULT;
	if (f.type != V4L2_BUF_TYPE_VIDEO_CAPTURE || f.index != 0)
		return TAWC_EINVAL;
	uint32_t idx = f.index, type = f.type;
	memset(&f, 0, sizeof f);
	f.index = idx;
	f.type = type;
	memcpy(f.description, "Planar YUV 4:2:0", 17);
	f.pixelformat = V4L2_PIX_FMT_YUV420;
	return tawc_copy_to_guest((void *)arg, &f, sizeof f) ? TAWC_EFAULT : 0;
}

/* G_FMT, TRY_FMT, S_FMT. */
static long do_fmt(struct vdev *d, unsigned int cmd, long arg)
{
	struct v4l2_format f;
	if (tawc_copy_from_guest(&f, sizeof f, (const void *)arg))
		return TAWC_EFAULT;
	if (f.type != V4L2_BUF_TYPE_VIDEO_CAPTURE) return TAWC_EINVAL;
	uint32_t w = d->width, h = d->height;
	if (cmd != VIDIOC_G_FMT) {
		const uint32_t *s = nearest_size(d, f.fmt.pix.width,
						 f.fmt.pix.height);
		w = s[0];
		h = s[1];
	}
	if (cmd == VIDIOC_S_FMT) {
		if (d->n_bufs) return TAWC_EBUSY;
		/* A new size starts at its own rate, like uvcvideo. */
		d->width = w;
		d->height = h;
		d->fps = max_fps(d, w, h);
	}
	fill_pix(&f.fmt.pix, w, h);
	return tawc_copy_to_guest((void *)arg, &f, sizeof f) ? TAWC_EFAULT : 0;
}

/* G_PARM, S_PARM: frame interval. */
static long do_parm(struct vdev *d, unsigned int cmd, long arg)
{
	struct v4l2_streamparm p;
	if (tawc_copy_from_guest(&p, sizeof p, (const void *)arg))
		return TAWC_EFAULT;
	if (p.type != V4L2_BUF_TYPE_VIDEO_CAPTURE) return TAWC_EINVAL;
	if (cmd == VIDIOC_S_PARM) {
		struct v4l2_fract t = p.parm.capture.timeperframe;
		uint32_t m = max_fps(d, d->width, d->height);
		if (t.numerator && t.denominator) {
			uint32_t f = (t.denominator + t.numerator / 2) /
				     t.numerator;
			d->fps = f < 1 ? 1 : f > m ? m : f;
		}
	}
	memset(&p.parm, 0, sizeof p.parm);
	p.parm.capture.capability = V4L2_CAP_TIMEPERFRAME;
	p.parm.capture.timeperframe.numerator = 1;
	p.parm.capture.timeperframe.denominator = d->fps;
	return tawc_copy_to_guest((void *)arg, &p, sizeof p) ? TAWC_EFAULT : 0;
}

static long do_enum_framesizes(struct vdev *d, long arg)
{
	struct v4l2_frmsizeenum e;
	if (tawc_copy_from_guest(&e, sizeof e, (const void *)arg))
		return TAWC_EFAULT;
	if (e.pixel_format != V4L2_PIX_FMT_YUV420 ||
	    e.index >= d->info.n_sizes)
		return TAWC_EINVAL;
	uint32_t idx = e.index;
	memset(&e, 0, sizeof e);
	e.index = idx;
	e.pixel_format = V4L2_PIX_FMT_YUV420;
	e.type = V4L2_FRMSIZE_TYPE_DISCRETE;
	e.discrete.width = d->info.sizes[idx][0];
	e.discrete.height = d->info.sizes[idx][1];
	return tawc_copy_to_guest((void *)arg, &e, sizeof e) ? TAWC_EFAULT : 0;
}

/* The size's max rate, then 15 fps below that. */
static long do_enum_frameintervals(struct vdev *d, long arg)
{
	struct v4l2_frmivalenum e;
	if (tawc_copy_from_guest(&e, sizeof e, (const void *)arg))
		return TAWC_EFAULT;
	uint32_t m = max_fps(d, e.width, e.height);
	if (e.pixel_format != V4L2_PIX_FMT_YUV420 || !m) return TAWC_EINVAL;
	uint32_t rate;
	if (e.index == 0) rate = m;
	else if (e.index == 1 && m > 15) rate = 15;
	else return TAWC_EINVAL;
	uint32_t idx = e.index, w = e.width, h = e.height;
	memset(&e, 0, sizeof e);
	e.index = idx;
	e.pixel_format = V4L2_PIX_FMT_YUV420;
	e.width = w;
	e.height = h;
	e.type = V4L2_FRMIVAL_TYPE_DISCRETE;
	e.discrete.numerator = 1;
	e.discrete.denominator = rate;
	return tawc_copy_to_guest((void *)arg, &e, sizeof e) ? TAWC_EFAULT : 0;
}

static long do_enuminput(long arg)
{
	struct v4l2_input in;
	if (tawc_copy_from_guest(&in, sizeof in, (const void *)arg))
		return TAWC_EFAULT;
	if (in.index != 0) return TAWC_EINVAL;
	memset(&in, 0, sizeof in);
	memcpy(in.name, "Camera", 7);
	in.type = V4L2_INPUT_TYPE_CAMERA;
	return tawc_copy_to_guest((void *)arg, &in, sizeof in) ? TAWC_EFAULT
							       : 0;
}

static long do_input(unsigned int cmd, long arg)
{
	int32_t v = 0;
	if (cmd == VIDIOC_G_INPUT)
		return tawc_copy_to_guest((void *)arg, &v, sizeof v)
			       ? TAWC_EFAULT : 0;
	if (tawc_copy_from_guest(&v, sizeof v, (const void *)arg))
		return TAWC_EFAULT;
	return v == 0 ? 0 : TAWC_EINVAL;
}

/* ---- buffers --------------------------------------------------------- */

static long stream_stop(struct vdev *d);

static long do_reqbufs(struct vdev *d, long arg)
{
	struct v4l2_requestbuffers r;
	if (tawc_copy_from_guest(&r, sizeof r, (const void *)arg))
		return TAWC_EFAULT;
	if (r.type != V4L2_BUF_TYPE_VIDEO_CAPTURE ||
	    r.memory != V4L2_MEMORY_MMAP)
		return TAWC_EINVAL;
	if (d->streaming) return TAWC_EBUSY;
	free_bufs(d);
	uint32_t n = r.count;
	if (n) {
		if (n < MIN_BUFS) n = MIN_BUFS;
		if (n > MAX_BUFS) n = MAX_BUFS;
		size_t page = tawcroot_host_page_size();
		uint32_t size = sizeimage(d->width, d->height);
		uint32_t stride = (uint32_t)((size + page - 1) & ~(page - 1));
		size_t total = (size_t)stride * n;
		long mfd = tawc_memfd_create("tawc-v4l2",
					     MFD_CLOEXEC | MFD_ALLOW_SEALING);
		if (mfd < 0) return TAWC_ENOMEM;
		long e = tawc_ftruncate((int)mfd, (long)total);
		/* The server maps only what can't shrink under it. */
		(void)tawc_fcntl((int)mfd, F_ADD_SEALS,
				 F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_SEAL);
		long m = e < 0 ? e : tawc_mmap(0, total, PROT_READ | PROT_WRITE,
						MAP_SHARED, (int)mfd, 0);
		if (m < 0) {
			tawc_close((int)mfd);
			return TAWC_ENOMEM;
		}
		long rfd = tawcroot_fd_reserve((int)mfd);
		if (rfd < 0) {
			(void)tawc_munmap((void *)m, total);
			tawc_close((int)mfd);
			return TAWC_ENOMEM;
		}
		d->memfd = (int)rfd;
		d->map = (uint8_t *)m;
		d->stride = stride;
		d->n_bufs = n;
	}
	r.count = n;
	r.capabilities = V4L2_BUF_CAP_SUPPORTS_MMAP;
	return tawc_copy_to_guest((void *)arg, &r, sizeof r) ? TAWC_EFAULT : 0;
}

static void fill_buf(const struct vdev *d, uint32_t i, struct v4l2_buffer *b)
{
	memset(b, 0, sizeof *b);
	b->index = i;
	b->type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
	b->memory = V4L2_MEMORY_MMAP;
	b->field = V4L2_FIELD_NONE;
	b->m.offset = i * d->stride;
	b->length = sizeimage(d->width, d->height);
	b->flags = V4L2_BUF_FLAG_TIMESTAMP_MONOTONIC |
		   V4L2_BUF_FLAG_TSTAMP_SRC_SOE;
	if (d->mapped[i]) b->flags |= V4L2_BUF_FLAG_MAPPED;
	if (d->queued[i]) b->flags |= V4L2_BUF_FLAG_QUEUED;
}

/* QUERYBUF, QBUF: the guest's buffer, checked. */
static long get_buf(const struct vdev *d, long arg, struct v4l2_buffer *b)
{
	if (tawc_copy_from_guest(b, sizeof *b, (const void *)arg))
		return TAWC_EFAULT;
	if (b->type != V4L2_BUF_TYPE_VIDEO_CAPTURE || b->index >= d->n_bufs)
		return TAWC_EINVAL;
	return 0;
}

static long do_querybuf(struct vdev *d, long arg)
{
	struct v4l2_buffer b;
	long e = get_buf(d, arg, &b);
	if (e) return e;
	fill_buf(d, b.index, &b);
	return tawc_copy_to_guest((void *)arg, &b, sizeof b) ? TAWC_EFAULT : 0;
}

static long do_qbuf(struct vdev *d, long arg)
{
	struct v4l2_buffer b;
	long e = get_buf(d, arg, &b);
	if (e) return e;
	if (b.memory != V4L2_MEMORY_MMAP || d->queued[b.index])
		return TAWC_EINVAL;
	if (d->broken) return TAWC_EIO;
	d->queued[b.index] = 1;
	d->fifo[(d->fifo_head + d->fifo_len) % MAX_BUFS] = (uint8_t)b.index;
	d->fifo_len++;
	if (d->streaming) (void)send_req(d, CAM_CREDIT, 1, b.index, 0, 0, 0);
	fill_buf(d, b.index, &b);
	return tawc_copy_to_guest((void *)arg, &b, sizeof b) ? TAWC_EFAULT : 0;
}

/* The next frame into the oldest queued buffer. Called with the slot
 * locked; a blocking wait drops the lock and revalidates. Returns the
 * filled index, or -errno. */
static long dqbuf_locked(struct vdev **dp, ucontext_t *uc,
			 struct cam_frame *h)
{
	struct vdev *d = *dp;
	for (;;) {
		if (!d->streaming) return TAWC_EINVAL;
		if (d->broken) return TAWC_EIO;
		long w = wait_fd(d->fd, POLLIN_F, 0);
		if (w < 0) {
			d->broken = 1;
			return TAWC_EIO;
		}
		if (w == 0) {
			long fl = tawc_fcntl(d->fd, F_GETFL, 0);
			if (fl < 0 || (fl & O_NONBLOCK) || !d->fifo_len)
				return TAWC_EAGAIN;
			int fd = d->fd;
			uint32_t gen = d->gen;
			spin_unlock(&d->lock);
			while ((w = wait_fd(fd, POLLIN_F, 100)) == 0)
				if (guest_signal_pending(uc)) break;
			spin_lock(&d->lock);
			if (d->gen != gen || d->state != SLOT_OPEN) {
				spin_unlock(&d->lock);
				*dp = 0;
				return TAWC_EBADF;
			}
			if (w == 0) return TAWC_EINTR;
			continue;
		}
		if (!d->fifo_len) return TAWC_EAGAIN;
		if (recv_all(d->fd, h, sizeof *h) < 0) {
			d->broken = 1;
			return TAWC_EIO;
		}
		if (h->kind == CAM_STOPPED) continue;
		uint32_t idx = d->fifo[d->fifo_head];
		uint32_t cap = sizeimage(d->width, d->height);
		uint32_t take = h->length < cap ? h->length : cap;
		int good = 0;
		if (h->kind == CAM_PLACED)
			good = h->index == idx;
		else if (h->kind == CAM_FRAME)
			good = recv_all(d->fd, d->map + (size_t)idx * d->stride,
					take) == 0 &&
			       (h->length <= cap ||
				recv_discard(d->fd, h->length - cap) == 0);
		if (!good) {
			d->broken = 1;
			return TAWC_EIO;
		}
		d->fifo_head = (d->fifo_head + 1) % MAX_BUFS;
		d->fifo_len--;
		d->queued[idx] = 0;
		return (long)idx;
	}
}

static long do_dqbuf(struct vdev **dp, long arg, ucontext_t *uc)
{
	struct vdev *d = *dp;
	struct v4l2_buffer b;
	if (tawc_copy_from_guest(&b, sizeof b, (const void *)arg))
		return TAWC_EFAULT;
	if (b.type != V4L2_BUF_TYPE_VIDEO_CAPTURE ||
	    b.memory != V4L2_MEMORY_MMAP)
		return TAWC_EINVAL;
	struct cam_frame h;
	long idx = dqbuf_locked(dp, uc, &h);
	if (idx < 0) return idx;
	d = *dp;
	uint32_t cap = sizeimage(d->width, d->height);
	fill_buf(d, (uint32_t)idx, &b);
	b.bytesused = h.length < cap ? h.length : cap;
	if (h.length != cap) b.flags |= V4L2_BUF_FLAG_ERROR;
	b.sequence = d->sequence++;
	uint64_t ns = h.timestamp_ns;
	if (!ns) {
		struct { long s, ns; } ts = { 0, 0 };
		(void)TAWC_RAW(TAWC_SYS_clock_gettime, CLOCK_MONO, (long)&ts,
			       0, 0, 0, 0);
		ns = (uint64_t)ts.s * 1000000000ULL + (uint64_t)ts.ns;
	}
	b.timestamp.tv_sec = (long)(ns / 1000000000ULL);
	b.timestamp.tv_usec = (long)(ns % 1000000000ULL / 1000);
	return tawc_copy_to_guest((void *)arg, &b, sizeof b) ? TAWC_EFAULT : 0;
}

static long stream_type_ok(long arg)
{
	int32_t t = 0;
	if (tawc_copy_from_guest(&t, sizeof t, (const void *)arg))
		return TAWC_EFAULT;
	return t == V4L2_BUF_TYPE_VIDEO_CAPTURE ? 0 : TAWC_EINVAL;
}

static long do_streamon(struct vdev *d, long arg)
{
	long e = stream_type_ok(arg);
	if (e) return e;
	if (!d->n_bufs) return TAWC_EINVAL;
	if (d->streaming) return 0;
	if (d->broken) return TAWC_EIO;
	if (d->info.version >= 2) send_buffers(d);
	if (d->broken ||
	    send_req(d, CAM_START, d->width, d->height, V4L2_PIX_FMT_YUV420,
		     d->fps, 0) < 0)
		return TAWC_EIO;
	for (uint32_t i = 0; i < d->fifo_len; i++)
		if (send_req(d, CAM_CREDIT, 1,
			     d->fifo[(d->fifo_head + i) % MAX_BUFS], 0, 0,
			     0) < 0)
			return TAWC_EIO;
	d->streaming = 1;
	d->sequence = 0;
	return 0;
}

/* STOP, then drop frames in flight up to the server's STOPPED. */
static long stream_stop(struct vdev *d)
{
	if (d->streaming && !d->broken &&
	    send_req(d, CAM_STOP, 0, 0, 0, 0, 0) == 0) {
		for (;;) {
			struct cam_frame h;
			if (recv_all(d->fd, &h, sizeof h) < 0 ||
			    (h.kind != CAM_FRAME && h.kind != CAM_STOPPED &&
			     h.kind != CAM_PLACED) ||
			    (h.kind == CAM_FRAME &&
			     recv_discard(d->fd, h.length) < 0)) {
				d->broken = 1;
				break;
			}
			if (h.kind == CAM_STOPPED) break;
		}
	}
	d->streaming = 0;
	d->fifo_head = d->fifo_len = 0;
	memset(d->queued, 0, sizeof d->queued);
	return 0;
}

static long do_streamoff(struct vdev *d, long arg)
{
	long e = stream_type_ok(arg);
	if (e) return e;
	return stream_stop(d);
}

/* ---- entry points ---------------------------------------------------- */

static long dispatch_locked(struct vdev **dp, unsigned int cmd, long arg,
			    ucontext_t *uc)
{
	struct vdev *d = *dp;
	switch (cmd) {
	case VIDIOC_QUERYCAP:           return do_querycap(d, arg);
	case VIDIOC_ENUM_FMT:           return do_enum_fmt(arg);
	case VIDIOC_G_FMT:
	case VIDIOC_S_FMT:
	case VIDIOC_TRY_FMT:            return do_fmt(d, cmd, arg);
	case VIDIOC_G_PARM:
	case VIDIOC_S_PARM:             return do_parm(d, cmd, arg);
	case VIDIOC_ENUM_FRAMESIZES:    return do_enum_framesizes(d, arg);
	case VIDIOC_ENUM_FRAMEINTERVALS:
		return do_enum_frameintervals(d, arg);
	case VIDIOC_ENUMINPUT:          return do_enuminput(arg);
	case VIDIOC_G_INPUT:
	case VIDIOC_S_INPUT:            return do_input(cmd, arg);
	case VIDIOC_REQBUFS:            return do_reqbufs(d, arg);
	case VIDIOC_QUERYBUF:           return do_querybuf(d, arg);
	case VIDIOC_QBUF:               return do_qbuf(d, arg);
	case VIDIOC_DQBUF:              return do_dqbuf(dp, arg, uc);
	case VIDIOC_STREAMON:           return do_streamon(d, arg);
	case VIDIOC_STREAMOFF:          return do_streamoff(d, arg);
	/* No controls: EINVAL ends the apps' enumeration loops. */
	case VIDIOC_QUERYCTRL:
	case VIDIOC_QUERY_EXT_CTRL:
	case VIDIOC_QUERYMENU:
	case VIDIOC_G_CTRL:
	case VIDIOC_S_CTRL:
	case VIDIOC_G_EXT_CTRLS:
	case VIDIOC_S_EXT_CTRLS:
	case VIDIOC_TRY_EXT_CTRLS:      return TAWC_EINVAL;
	default:                        return TAWC_ENOTTY;
	}
}

int tawcroot_v4l2_ioctl(int fd, unsigned int cmd, long arg, ucontext_t *uc,
			long *ret)
{
	struct vdev *d = dev_get(fd);
	if (!d) return 0;
	*ret = dispatch_locked(&d, cmd, arg, uc);
	if (d) spin_unlock(&d->lock);
	return 1;
}

/* mmap of a buffer: the guest names it by QUERYBUF's m.offset. */
static long vdev_mmap(struct vdev *d, const tawcroot_syscall_args *args)
{
	unsigned long len = (unsigned long)args->b;
	unsigned long off = (unsigned long)args->f;
	int flags = (int)args->d;
	if ((flags & MAP_TYPE) != MAP_SHARED &&
	    (flags & MAP_TYPE) != MAP_SHARED_VALIDATE)
		return TAWC_EINVAL;
	if (!d->n_bufs || off % d->stride || off / d->stride >= d->n_bufs ||
	    !len || len > d->stride)
		return TAWC_EINVAL;
	long rv = TAWC_RAW(TAWC_SYS_mmap, args->a, args->b, args->c, args->d,
			   d->memfd, args->f);
	if (rv >= 0 || rv < -4095) d->mapped[off / d->stride] = 1;
	return rv;
}

static long handle_mmap(const tawcroot_syscall_args *args, ucontext_t *uc)
{
	(void)uc;
	struct vdev *d = dev_get((int)args->e);
	if (!d)
		return TAWC_RAW(TAWC_SYS_mmap, args->a, args->b, args->c,
				args->d, args->e, args->f);
	long rv = vdev_mmap(d, args);
	spin_unlock(&d->lock);
	return rv;
}

void tawcroot_v4l2_register(void)
{
	tawcroot_dispatch_install(TAWC_SYS_mmap, handle_mmap);
	/* Device fds sit at or above the reserved floor; -1 (anonymous
	 * maps) and every lower fd stay untrapped. */
	tawcroot_dispatch_trap_if2(TAWC_SYS_mmap, TAWC_TRAP_ARG_RANGE, 4,
				   TAWCROOT_RESERVED_FD_BASE, 0x7fffffffU);
	/* Every V4L2 ioctl ('V' type); handle_ioctl forwards those on
	 * other fds. */
	tawcroot_dispatch_trap_if2(TAWC_SYS_ioctl, TAWC_TRAP_ARG_MASK_EQ, 1,
				   'V' << 8, 0xff00U);
}
