/* Virtual evdev game controllers (gamepad.c) against a fake broker:
 * the marker bind, stat and open of /dev/input/event<N>, the evdev
 * ioctls, events read natively from the stream, unplug, revoke, and
 * 'E' ioctls on other fds. The broker speaks the wire protocol in
 * notes/gamepads.md: slot 0 has a controller, the others don't. */

#include <cleat/test.h>

#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <sys/un.h>
#include <unistd.h>

#include "hosted.h"

#include "gamepad.h"
#include "path.h"
#include "sysnr.h"

/* ---- fake broker ------------------------------------------------------ */

struct req { uint32_t magic, op, a, b, reserved[2]; };
struct state {
	uint32_t magic, status, buttons;
	int32_t  axes[8];
	uint16_t bustype, vendor, product, version;
	char     name[64];
	uint32_t reserved[3];
};
_Static_assert(sizeof(struct state) == 128, "state size");

#define MAGIC 0x47435754u

struct broker {
	int             lfd[TAWCROOT_GAMEPAD_SLOTS];
	int             stop[2];
	pthread_t       thread;
	pthread_mutex_t lock;
	int             present[TAWCROOT_GAMEPAD_SLOTS];
	int             stream[8];   /* server ends of slot 0's opens */
	int             n_stream;
	int             states;      /* STATE-only hellos answered */
};

static char g_prefix[64];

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

static void serve(struct broker *b, int slot, int c)
{
	struct req q;
	if (read_full(c, &q, sizeof q) || q.magic != MAGIC || q.op != 0) {
		close(c);
		return;
	}
	struct state st;
	memset(&st, 0, sizeof st);
	st.magic = MAGIC;
	pthread_mutex_lock(&b->lock);
	st.status = b->present[slot] ? 0 : 1;
	if (!st.status) {
		st.buttons = 1u << 1;            /* BTN_B */
		st.axes[0] = 1234;               /* ABS_X */
		st.axes[5] = 200;                /* ABS_RZ */
		st.axes[6] = -1;                 /* ABS_HAT0X */
		st.bustype = BUS_USB;
		st.vendor = 0x045e;
		st.product = 0x028e;
		st.version = 0x0114;
		snprintf(st.name, sizeof st.name, "Fake Pad");
	}
	int keep = q.b == 1 && !st.status && b->n_stream < 8;
	/* Registered before the answer: open() returning means it's here. */
	if (keep) b->stream[b->n_stream++] = c;
	if (q.b == 0) b->states++;
	pthread_mutex_unlock(&b->lock);
	if (send(c, &st, sizeof st, MSG_NOSIGNAL) != (ssize_t)sizeof st ||
	    !keep)
		close(c);
}

static void *broker_main(void *p)
{
	struct broker *b = p;
	for (;;) {
		struct pollfd pf[TAWCROOT_GAMEPAD_SLOTS + 1];
		for (int i = 0; i < TAWCROOT_GAMEPAD_SLOTS; i++)
			pf[i] = (struct pollfd){ .fd = b->lfd[i], .events = POLLIN };
		pf[TAWCROOT_GAMEPAD_SLOTS] =
			(struct pollfd){ .fd = b->stop[0], .events = POLLIN };
		if (poll(pf, TAWCROOT_GAMEPAD_SLOTS + 1, -1) < 0) continue;
		if (pf[TAWCROOT_GAMEPAD_SLOTS].revents) break;
		for (int i = 0; i < TAWCROOT_GAMEPAD_SLOTS; i++) {
			if (!(pf[i].revents & POLLIN)) continue;
			int c = accept4(b->lfd[i], NULL, NULL, SOCK_CLOEXEC);
			if (c >= 0) serve(b, i, c);
		}
	}
	return NULL;
}

static socklen_t abstract_name(struct sockaddr_un *un, int slot)
{
	memset(un, 0, sizeof *un);
	un->sun_family = AF_UNIX;
	int n = snprintf(un->sun_path + 1, sizeof un->sun_path - 1, "%s%u-%d",
			 g_prefix, (unsigned)getuid(), slot);
	return (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n);
}

static void broker_start(TestCtx *test_ctx, struct broker *b)
{
	memset(b, 0, sizeof *b);
	snprintf(g_prefix, sizeof g_prefix, "tawc-gp-test-%d-", (int)getpid());
	tawcroot_gamepad_prefix = g_prefix;
	pthread_mutex_init(&b->lock, NULL);
	b->present[0] = 1;
	for (int i = 0; i < TAWCROOT_GAMEPAD_SLOTS; i++) {
		b->lfd[i] = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
		test_true(b->lfd[i] >= 0);
		struct sockaddr_un un;
		socklen_t len = abstract_name(&un, i);
		test_int_eq(bind(b->lfd[i], (struct sockaddr *)&un, len), 0);
		test_int_eq(listen(b->lfd[i], 8), 0);
	}
	test_int_eq(pipe2(b->stop, O_CLOEXEC), 0);
	test_int_eq(pthread_create(&b->thread, NULL, broker_main, b), 0);
}

static void broker_stop(struct broker *b)
{
	(void)!write(b->stop[1], "x", 1);
	pthread_join(b->thread, NULL);
	for (int i = 0; i < TAWCROOT_GAMEPAD_SLOTS; i++) close(b->lfd[i]);
	for (int i = 0; i < b->n_stream; i++)
		if (b->stream[i] >= 0) close(b->stream[i]);
	close(b->stop[0]);
	close(b->stop[1]);
	pthread_mutex_destroy(&b->lock);
	tawcroot_gamepad_prefix = "tawc-gamepad-";
}

/* Unplug slot 0: its streams are shut down, like the app does. */
static void broker_unplug(struct broker *b)
{
	pthread_mutex_lock(&b->lock);
	b->present[0] = 0;
	for (int i = 0; i < b->n_stream; i++) {
		if (b->stream[i] < 0) continue;
		shutdown(b->stream[i], SHUT_RDWR);
		close(b->stream[i]);
		b->stream[i] = -1;
	}
	pthread_mutex_unlock(&b->lock);
}

/* ---- helpers ---------------------------------------------------------- */

#define gopen(path, flags) \
	th_sys(TAWC_SYS_openat, AT_FDCWD, (path), (flags), 0, 0, 0)
#define gioctl(fd, cmd, arg) \
	th_sys(TAWC_SYS_ioctl, (fd), (cmd), (arg), 0, 0, 0)

/* <src>/event<slot>, sparse at the marker size, as the app makes it. */
static void make_marker(TestCtx *test_ctx, const char *src, int slot)
{
	char p[4300];
	snprintf(p, sizeof p, "%s/event%d", src, slot);
	int fd = open(p, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
	test_true(fd >= 0);
	test_int_eq(ftruncate(fd, (off_t)TAWCROOT_GAMEPAD_MARKER_SIZE), 0);
	close(fd);
}

static int test_bit_set(const uint8_t *bits, unsigned int bit)
{
	return (bits[bit / 8] >> (bit % 8)) & 1;
}

/* ---- tests ------------------------------------------------------------ */

test(hosted_gamepad_candidates)
{
	th_view v;
	th_setup(&v, "gp-names");
	/* No bind: the feature is off. */
	test_false(tawcroot_gamepad_candidate("/dev/input/event0"));
	th_add_bind_ro(&v, "/dev/input");
	tawcroot_gamepad_on = 1;
	test_true(tawcroot_gamepad_candidate("/dev/input/event0"));
	test_true(tawcroot_gamepad_candidate("/dev/input/event3"));
	test_true(tawcroot_gamepad_candidate("event1"));
	test_false(tawcroot_gamepad_candidate("/dev/input/event4"));
	test_false(tawcroot_gamepad_candidate("/dev/input/event10"));
	test_false(tawcroot_gamepad_candidate("/dev/input/event0/"));
	test_false(tawcroot_gamepad_candidate("/dev/input/js0"));
	/* Only the bind's own fd names its nodes. */
	test_int_eq(tawcroot_gamepad_slot_at(tawcroot_rootfs_fd, "event0"), -1);
	th_teardown(&v);
}

/* A socket elsewhere and 'E' ioctls on other fds stay the kernel's. */
test(hosted_gamepad_other_fds_untouched)
{
	th_view v;
	th_setup(&v, "gp-other");
	th_add_bind_ro(&v, "/dev/input");
	tawcroot_gamepad_on = 1;
	int sp[2];
	test_int_eq(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sp), 0);
	struct stat st;
	test_int_eq(th_sys(TAWC_SYS_fstat, sp[0], &st, 0, 0, 0, 0), 0);
	test_true(S_ISSOCK(st.st_mode));
	int ver = 0;
	long want = ioctl(sp[0], EVIOCGVERSION, &ver) < 0 ? -errno : 0;
	test_int_eq(gioctl(sp[0], EVIOCGVERSION, &ver), want);
	int p[2];
	test_int_eq(pipe2(p, O_CLOEXEC), 0);
	test_int_eq(gioctl(p[0], EVIOCGVERSION, &ver), -ENOTTY);
	char name[32];
	test_int_eq(gioctl(p[0], _IOC(_IOC_READ, 'j', 0x13, sizeof name), name),
		    -ENOTTY);
	close(p[0]);
	close(p[1]);
	close(sp[0]);
	close(sp[1]);
	/* No marker, no broker: the path resolves as before. */
	test_int_eq(gopen("/dev/input/event0", O_RDONLY), -ENOENT);
	th_teardown(&v);
}

test(hosted_gamepad_device)
{
	th_view v;
	th_setup(&v, "gp-dev");
	const char *src = th_add_bind_ro(&v, "/dev/input");
	tawcroot_gamepad_on = 1;
	char dir[4200];
	snprintf(dir, sizeof dir, "%s", src);
	make_marker(test_ctx, dir, 0);
	struct broker b;
	broker_start(test_ctx, &b);

	/* The marker stats as a char device; no marker, no node. */
	struct stat ps;
	test_int_eq(th_sys(TAWC_SYS_fstatat, AT_FDCWD, "/dev/input/event0",
			   &ps, 0, 0, 0), 0);
	test_true(S_ISCHR(ps.st_mode));
	test_int_eq(major(ps.st_rdev), 13);
	test_int_eq(minor(ps.st_rdev), 192);
	test_int_eq(ps.st_size, 0);
	struct stat ns;
	test_int_eq(th_sys(TAWC_SYS_fstatat, AT_FDCWD, "/dev/input/event1",
			   &ns, 0, 0, 0), -ENOENT);
	test_int_eq(gopen("/dev/input/event1", O_RDONLY), -ENOENT);

	/* O_RDWR on the RO bind: a device opens for writing. */
	long fd = gopen("/dev/input/event0", O_RDWR);
	test_true(fd >= 0);
	test_int_eq(fcntl((int)fd, F_GETFD), 0);
	test_int_eq(fcntl((int)fd, F_GETFL) & O_NONBLOCK, 0);
	struct stat fs;
	test_int_eq(th_sys(TAWC_SYS_fstat, fd, &fs, 0, 0, 0, 0), 0);
	test_true(S_ISCHR(fs.st_mode));
	test_int_eq(fs.st_rdev, ps.st_rdev);
	test_int_eq(fs.st_ino, ps.st_ino);
	test_int_eq(fs.st_dev, ps.st_dev);
	struct statx sx;
	test_int_eq(th_sys(TAWC_SYS_statx, fd, "", AT_EMPTY_PATH,
			   STATX_BASIC_STATS, &sx, 0), 0);
	test_true(S_ISCHR(sx.stx_mode));
	test_int_eq(sx.stx_rdev_minor, 192);

	int ver = 0;
	test_int_eq(gioctl(fd, EVIOCGVERSION, &ver), 0);
	test_int_eq(ver, EV_VERSION);
	struct input_id id;
	test_int_eq(gioctl(fd, EVIOCGID, &id), 0);
	test_int_eq(id.bustype, BUS_USB);
	test_int_eq(id.vendor, 0x045e);
	test_int_eq(id.product, 0x028e);
	test_int_eq(id.version, 0x0114);
	char name[64];
	test_int_eq(gioctl(fd, EVIOCGNAME(sizeof name), name), 9);
	test_str_eq(name, "Fake Pad");
	memset(name, 'x', sizeof name);
	test_int_eq(gioctl(fd, EVIOCGNAME(4), name), 4);
	test_int_eq(name[4], 'x');
	test_int_eq(gioctl(fd, EVIOCGPHYS(sizeof name), name), 15);
	test_str_eq(name, "tawc-gamepad-0");
	test_int_eq(gioctl(fd, EVIOCGUNIQ(sizeof name), name), -ENOENT);

	uint8_t bits[256];
	memset(bits, 0xff, sizeof bits);
	test_int_eq(gioctl(fd, EVIOCGBIT(0, sizeof bits), bits), 8);
	test_int_eq(bits[0], ((1 << EV_SYN) | (1 << EV_KEY) | (1 << EV_ABS)));
	test_int_eq(gioctl(fd, EVIOCGBIT(EV_KEY, sizeof bits), bits), 96);
	test_true(test_bit_set(bits, BTN_A));
	test_true(test_bit_set(bits, BTN_THUMBR));
	test_false(test_bit_set(bits, BTN_C));
	test_false(test_bit_set(bits, KEY_A));
	test_int_eq(gioctl(fd, EVIOCGBIT(EV_KEY, 4), bits), 4);
	test_int_eq(gioctl(fd, EVIOCGBIT(EV_ABS, sizeof bits), bits), 8);
	test_true(test_bit_set(bits, ABS_RZ));
	test_true(test_bit_set(bits, ABS_HAT0Y));
	test_false(test_bit_set(bits, ABS_HAT1X));
	test_int_eq(gioctl(fd, EVIOCGBIT(EV_FF, sizeof bits), bits), 16);
	test_int_eq(bits[0] | bits[15], 0);
	test_int_eq(gioctl(fd, EVIOCGBIT(EV_REP, sizeof bits), bits), -EINVAL);
	test_int_eq(gioctl(fd, EVIOCGPROP(sizeof bits), bits), 8);

	test_int_eq(gioctl(fd, EVIOCGKEY(sizeof bits), bits), 96);
	test_true(test_bit_set(bits, BTN_B));
	test_false(test_bit_set(bits, BTN_A));

	struct input_absinfo ai;
	test_int_eq(gioctl(fd, EVIOCGABS(ABS_X), &ai), 0);
	test_int_eq(ai.value, 1234);
	test_int_eq(ai.minimum, -32768);
	test_int_eq(ai.maximum, 32767);
	test_int_eq(gioctl(fd, EVIOCGABS(ABS_RZ), &ai), 0);
	test_int_eq(ai.value, 200);
	test_int_eq(ai.maximum, 255);
	test_int_eq(gioctl(fd, EVIOCGABS(ABS_HAT0X), &ai), 0);
	test_int_eq(ai.value, -1);
	test_int_eq(ai.minimum, -1);
	memset(&ai, 0xff, sizeof ai);
	test_int_eq(gioctl(fd, EVIOCGABS(ABS_MISC), &ai), 0);
	test_int_eq(ai.maximum, 0);

	test_int_eq(gioctl(fd, EVIOCGRAB, 1), 0);
	test_int_eq(gioctl(fd, EVIOCGRAB, 0), 0);
	unsigned int rep[2];
	test_int_eq(gioctl(fd, EVIOCGREP, rep), -ENOSYS);
	test_int_eq(gioctl(fd, _IOR('E', 0x10, int), &ver), -EINVAL);
	/* SDL's joydev probe (JSIOCGNAME), and JSIOCGCORR, whose number
	 * would read as EVIOCGBIT: evdev's EINVAL. */
	test_int_eq(gioctl(fd, _IOC(_IOC_READ, 'j', 0x13, sizeof name), name),
		    -EINVAL);
	test_int_eq(gioctl(fd, _IOR('j', 0x22, int), &ver), -EINVAL);
	int clk = 5;
	test_int_eq(gioctl(fd, EVIOCSCLOCKID, &clk), -EINVAL);
	clk = 1;
	test_int_eq(gioctl(fd, EVIOCSCLOCKID, &clk), 0);

	/* The clock request reached the broker on the device's stream. */
	pthread_mutex_lock(&b.lock);
	int srv = b.stream[0];
	pthread_mutex_unlock(&b.lock);
	struct req q;
	test_int_eq(read_full(srv, &q, sizeof q), 0);
	test_int_eq(q.magic, MAGIC);
	test_int_eq(q.op, 1);
	test_int_eq(q.a, 1);

	/* Events are plain reads of the stream. */
	struct input_event ev[2] = {
		{ .type = EV_KEY, .code = BTN_Y, .value = 1 },
		{ .type = EV_SYN, .code = SYN_REPORT },
	};
	test_int_eq(write(srv, ev, sizeof ev), (long)sizeof ev);
	struct input_event got[8];
	test_int_eq(read((int)fd, got, sizeof got), (long)sizeof ev);
	test_int_eq(got[0].code, BTN_Y);
	test_int_eq(got[0].value, 1);
	test_int_eq(got[1].type, EV_SYN);

	/* Open flags carry over; O_EXCL on an existing node. */
	long fd2 = gopen("/dev/input/event0", O_RDONLY | O_NONBLOCK | O_CLOEXEC);
	test_true(fd2 >= 0);
	test_true(fcntl((int)fd2, F_GETFL) & O_NONBLOCK);
	test_int_eq(fcntl((int)fd2, F_GETFD), FD_CLOEXEC);
	test_int_eq(gopen("/dev/input/event0", O_RDWR | O_CREAT | O_EXCL),
		    -EEXIST);

	/* access(W_OK): the node yes, the RO bind's files no. */
	test_int_eq(th_sys(TAWC_SYS_faccessat, AT_FDCWD, "/dev/input/event0",
			   R_OK | W_OK, 0, 0, 0), 0);
	test_int_eq(th_sys(TAWC_SYS_faccessat, AT_FDCWD, "/dev/input/probe.txt",
			   W_OK, 0, 0, 0), -EROFS);

	/* Unplug: ioctls ENODEV, reads EOF. */
	broker_unplug(&b);
	test_int_eq(gioctl(fd, EVIOCGVERSION, &ver), -ENODEV);
	test_int_eq(gioctl(fd, EVIOCGABS(ABS_X), &ai), -ENODEV);
	test_int_eq(read((int)fd, got, sizeof got), 0);
	test_int_eq(gioctl(fd2, EVIOCGNAME(sizeof name), name), -ENODEV);

	close((int)fd);
	close((int)fd2);
	broker_stop(&b);
	th_teardown(&v);
}

/* A device fd survives dup; EVIOCREVOKE kills it. */
test(hosted_gamepad_dup_and_revoke)
{
	th_view v;
	th_setup(&v, "gp-revoke");
	const char *src = th_add_bind_ro(&v, "/dev/input");
	tawcroot_gamepad_on = 1;
	make_marker(test_ctx, src, 0);
	struct broker b;
	broker_start(test_ctx, &b);
	long fd = gopen("/dev/input/event0", O_RDONLY | O_CLOEXEC);
	test_true(fd >= 0);
	int d = fcntl((int)fd, F_DUPFD_CLOEXEC, 0);
	int ver = 0;
	test_int_eq(gioctl(d, EVIOCGVERSION, &ver), 0);
	test_int_eq(gioctl(fd, EVIOCREVOKE, 1), -EINVAL);
	test_int_eq(gioctl(fd, EVIOCREVOKE, 0), 0);
	test_int_eq(gioctl(fd, EVIOCGVERSION, &ver), -ENODEV);
	test_int_eq(gioctl(d, EVIOCGVERSION, &ver), -ENODEV);
	close(d);
	close((int)fd);
	broker_stop(&b);
	th_teardown(&v);
}

/* O_PATH reaches the marker itself, which still stats as the device,
 * also once unplugged (deleted). Other marker-sized files don't. */
test(hosted_gamepad_opath_marker)
{
	th_view v;
	th_setup(&v, "gp-opath");
	const char *src = th_add_bind_ro(&v, "/dev/input");
	tawcroot_gamepad_on = 1;
	char dir[4200];
	snprintf(dir, sizeof dir, "%s", src);
	make_marker(test_ctx, dir, 2);
	long fd = gopen("/dev/input/event2", O_PATH | O_CLOEXEC);
	test_true(fd >= 0);
	test_true(fcntl((int)fd, F_GETFL) & O_PATH);
	struct stat st;
	test_int_eq(th_sys(TAWC_SYS_fstat, fd, &st, 0, 0, 0, 0), 0);
	test_true(S_ISCHR(st.st_mode));
	test_int_eq(minor(st.st_rdev), 194);
	char p[4300];
	snprintf(p, sizeof p, "%s/event2", dir);
	test_int_eq(unlink(p), 0);
	test_int_eq(th_sys(TAWC_SYS_fstat, fd, &st, 0, 0, 0, 0), 0);
	test_true(S_ISCHR(st.st_mode));
	close((int)fd);

	make_marker(test_ctx, v.root, 1);   /* <root>/event1: not the dir */
	fd = gopen("/event1", O_PATH | O_CLOEXEC);
	test_true(fd >= 0);
	test_int_eq(th_sys(TAWC_SYS_fstat, fd, &st, 0, 0, 0, 0), 0);
	test_true(S_ISREG(st.st_mode));
	close((int)fd);
	th_teardown(&v);
}
