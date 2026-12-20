/* Virtual evdev game controllers.
 *
 * Android gives apps no /dev/input/event* access, so tawcroot answers
 * the evdev API itself for /dev/input/event0 .. event3 and the TAWC app
 * supplies the controllers (notes/gamepads.md). SDL2/SDL3 games, evtest
 * and libevdev then see Xbox 360 style pads, as Linux's xpad reports
 * them.
 *
 * The feature is on only while a bind is mounted at /dev/input: the
 * app's marker directory, read-only, holding one sparse file event<N>
 * per connected controller. readdir and inotify (SDL's hot plug) are
 * therefore native; a stat of a marker reads as a char device.
 *
 * A device fd is an AF_UNIX stream socket connected to the app's
 * broker for that slot, abstract name "<prefix><uid>-<slot>". The
 * broker answers HELLO with the slot's STATE and, for an open, then
 * streams struct input_event records, so read, poll and epoll are
 * native. ioctl traps for the 'E' and 'j' types only. Capability
 * queries are answered here; state queries (EVIOCGKEY, EVIOCGABS,
 * EVIOCGNAME, EVIOCGID) take one STATE round trip on a second
 * connection. A device fd is recognised by its peer's name, so there
 * is no per-process table: dup, fork, exec and SCM_RIGHTS all keep
 * working.
 *
 * Unplug: the broker shuts the slot's streams down, so reads see EOF
 * and ioctls ENODEV, and deletes the marker (IN_DELETE). */

#include <stddef.h>
#include <stdint.h>

#include <linux/input.h>
#include <sys/stat.h>

#include "dispatch.h"
#include "errno_neg.h"
#include "gamepad.h"
#include "io.h"
#include "path.h"
#include "path_scratch.h"
#include "raw_sys.h"
#include "syscalls_fs.h"
#include "sysnr.h"
#include "tawc_string.h"
#include "tawc_uapi.h"
#include "usercopy.h"

#define AF_UNIX_FAM     1
#define SOCK_STREAM_T   1
#define MSG_DONTWAIT_F  0x40
#define MSG_NOSIGNAL_F  0x4000
#define POLLIN_F        0x1
#define POLLOUT_F       0x4
#define POLLERR_F       0x8
#define POLLHUP_F       0x10
#define POLLRDHUP_F     0x2000
#define SHUT_RDWR_F     2

const char *tawcroot_gamepad_prefix = "tawc-gamepad-";
int tawcroot_gamepad_on;

/* ---- wire protocol (notes/gamepads.md) ------------------------------- */

#define GP_MAGIC   0x47435754u  /* "TWCG" */
#define GP_VERSION 1u

enum { GP_HELLO = 0, GP_CLOCK = 1 };
enum { GP_MODE_STATE = 0, GP_MODE_EVENTS = 1 };

/* Client to server. */
struct gp_req {
	uint32_t magic, op, a, b, reserved[2];
};
_Static_assert(sizeof(struct gp_req) == 24, "gp_req wire size");

/* Server's answer to HELLO. */
struct gp_state {
	uint32_t magic;
	uint32_t status;          /* 0: a controller is in the slot */
	uint32_t buttons;         /* bit i: g_keys[i] held */
	int32_t  axes[8];         /* g_axes order */
	uint16_t bustype, vendor, product, version;
	char     name[64];
	uint32_t reserved[3];
};
_Static_assert(sizeof(struct gp_state) == 128, "gp_state wire size");

/* A reply that stalls this long counts as no broker. */
#define STALL_MS 1000

/* Outside the legacy evdev minors (64..95), so nothing maps a node
 * onto Android's own input devices in sysfs. */
#define GP_MINOR_BASE 192
#define GP_INO_BASE   0x47504144ULL  /* "GPAD" */

/* The xpad button and axis set, in the wire order. */
static const uint16_t g_keys[] = {
	BTN_A, BTN_B, BTN_X, BTN_Y, BTN_TL, BTN_TR, BTN_SELECT, BTN_START,
	BTN_MODE, BTN_THUMBL, BTN_THUMBR,
};
#define N_KEYS (sizeof g_keys / sizeof g_keys[0])

static const struct {
	uint8_t code;
	int32_t min, max, fuzz, flat;
} g_axes[] = {
	{ ABS_X,     -32768, 32767, 16, 128 },
	{ ABS_Y,     -32768, 32767, 16, 128 },
	{ ABS_Z,          0,   255,  0,   0 },
	{ ABS_RX,    -32768, 32767, 16, 128 },
	{ ABS_RY,    -32768, 32767, 16, 128 },
	{ ABS_RZ,         0,   255,  0,   0 },
	{ ABS_HAT0X,     -1,     1,  0,   0 },
	{ ABS_HAT0Y,     -1,     1,  0,   0 },
};
#define N_AXES (sizeof g_axes / sizeof g_axes[0])

/* ---- names ------------------------------------------------------------ */

static int gamepad_dir_fd(void)
{
	return tawcroot_view_bind_src_fd(TAWCROOT_GAMEPAD_DIR);
}

/* The slot of a name starting "event<N>", else -1. */
static int leaf_prefix(const char *s)
{
	if (s[0] != 'e' || s[1] != 'v' || s[2] != 'e' || s[3] != 'n' ||
	    s[4] != 't' || s[5] < '0' || s[5] >= '0' + TAWCROOT_GAMEPAD_SLOTS)
		return -1;
	return s[5] - '0';
}

static int leaf_slot(const char *s)
{
	int slot = leaf_prefix(s);
	return slot >= 0 && !s[6] ? slot : -1;
}

int tawcroot_gamepad_candidate(const char *path)
{
	if (!tawcroot_gamepad_on) return 0;
	const char *leaf = path;
	for (const char *p = path; *p; p++)
		if (*p == '/') leaf = p + 1;
	return leaf_slot(leaf) >= 0 && gamepad_dir_fd() >= 0;
}

int tawcroot_gamepad_slot_at(int base_fd, const char *suffix)
{
	if (!tawcroot_gamepad_on) return -1;
	int slot = leaf_slot(suffix);
	if (slot < 0 || base_fd < 0) return -1;
	return base_fd == gamepad_dir_fd() ? slot : -1;
}

struct gp_sun {
	uint16_t family;
	char     path[108];
};

/* "\0<prefix><uid>-<slot>": the address length, or -errno. */
static long sock_name(int slot, struct gp_sun *sa)
{
	sa->family = AF_UNIX_FAM;
	sa->path[0] = 0;
	size_t pos = 1;
	long e = tawc_str_append(sa->path, sizeof sa->path, &pos,
				 tawcroot_gamepad_prefix);
	if (!e) e = tawc_str_append_dec(sa->path, sizeof sa->path, &pos,
					tawc_getuid());
	if (!e) e = tawc_str_append(sa->path, sizeof sa->path, &pos, "-");
	if (!e) e = tawc_str_append_dec(sa->path, sizeof sa->path, &pos, slot);
	if (e) return e;
	return (long)(sizeof sa->family + pos);
}

/* The slot of a device fd (a socket connected to a slot's broker),
 * else -1. */
static int fd_slot(int fd)
{
	if (!tawcroot_gamepad_on || fd < 0 || gamepad_dir_fd() < 0)
		return -1;
	struct gp_sun peer, want;
	uint32_t len = sizeof peer;
	if (TAWC_RAW(TAWC_SYS_getpeername, fd, (long)&peer, (long)&len, 0, 0,
		     0) != 0)
		return -1;
	long wl = sock_name(0, &want);
	if (wl < 0 || (long)len != wl || peer.family != AF_UNIX_FAM) return -1;
	/* Every slot's name differs from slot 0's in its last byte only. */
	size_t last = (size_t)wl - sizeof peer.family - 1;
	if (memcmp(peer.path, want.path, last)) return -1;
	int slot = peer.path[last] - '0';
	return slot >= 0 && slot < TAWCROOT_GAMEPAD_SLOTS ? slot : -1;
}

/* ---- socket I/O ------------------------------------------------------ */

struct gp_pollfd {
	int   fd;
	short events, revents;
};

/* 0 when `fd` has `ev` within STALL_MS, else -errno. */
static long wait_fd(int fd, short ev)
{
	struct gp_pollfd p = { fd, ev, 0 };
	struct { long s, ns; } ts = { STALL_MS / 1000,
				      (long)(STALL_MS % 1000) * 1000000L };
	long r = TAWC_RAW(TAWC_SYS_ppoll, (long)&p, 1, (long)&ts, 0, 8, 0);
	if (r < 0) return r;
	return r > 0 && (p.revents & ev) ? 0 : TAWC_EIO;
}

/* One request; `wait` lets a full socket drain for up to STALL_MS. */
static long send_req(int fd, uint32_t op, uint32_t a, uint32_t b, int wait)
{
	struct gp_req q = { GP_MAGIC, op, a, b, { 0, 0 } };
	for (;;) {
		long r = TAWC_RAW(TAWC_SYS_sendto, fd, (long)&q, sizeof q,
				  MSG_DONTWAIT_F | MSG_NOSIGNAL_F, 0, 0);
		if (r == (long)sizeof q) return 0;
		if (r >= 0) return TAWC_EIO;
		if (r != TAWC_EAGAIN || !wait) return r;
		long w = wait_fd(fd, POLLOUT_F);
		if (w) return w;
	}
}

/* Exactly `n` bytes; EOF or a stall is -EIO. */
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
		long w = wait_fd(fd, POLLIN_F);
		if (w) return w;
	}
	return 0;
}

/* A connection to `slot`'s broker that said HELLO, its STATE in *st.
 * -ENOSYS when nobody serves the slot. The socket is non-blocking. */
static long connect_slot(int slot, uint32_t mode, struct gp_state *st)
{
	struct gp_sun sa;
	long sl = sock_name(slot, &sa);
	if (sl < 0) return TAWC_ENOSYS;
	long fd = TAWC_RAW(TAWC_SYS_socket, AF_UNIX_FAM,
			   SOCK_STREAM_T | O_CLOEXEC | O_NONBLOCK, 0, 0, 0, 0);
	if (fd < 0) return fd;
	long r = TAWC_RAW(TAWC_SYS_connect, fd, (long)&sa, sl, 0, 0, 0);
	if (r == 0) {
		r = send_req((int)fd, GP_HELLO, GP_VERSION, mode, 1);
		if (!r) r = recv_all((int)fd, st, sizeof *st);
		if (!r && st->magic != GP_MAGIC) r = TAWC_EIO;
	} else {
		r = TAWC_ENOSYS;
	}
	if (r) {
		tawc_close((int)fd);
		return r;
	}
	st->name[sizeof st->name - 1] = 0;
	return fd;
}

/* The slot's current state: 0, or -ENODEV when it has no controller
 * or no broker. */
static long fetch_state(int slot, struct gp_state *st)
{
	long fd = connect_slot(slot, GP_MODE_STATE, st);
	if (fd < 0) return TAWC_ENODEV;
	tawc_close((int)fd);
	return st->status ? TAWC_ENODEV : 0;
}

/* The broker shut this stream down (unplug) or the guest revoked it. */
static int hung_up(int fd)
{
	struct gp_pollfd p = { fd, POLLRDHUP_F, 0 };
	struct { long s, ns; } ts = { 0, 0 };
	long r = TAWC_RAW(TAWC_SYS_ppoll, (long)&p, 1, (long)&ts, 0, 8, 0);
	return r > 0 && (p.revents & (POLLHUP_F | POLLRDHUP_F | POLLERR_F));
}

/* ---- open, stat -------------------------------------------------------- */

long tawcroot_gamepad_open(int slot, int flags)
{
	if (flags & (O_PATH | O_DIRECTORY)) return TAWC_ENOSYS;
	struct gp_state st;
	long fd = connect_slot(slot, GP_MODE_EVENTS, &st);
	if (fd == TAWC_EMFILE || fd == TAWC_ENFILE) return fd;
	if (fd < 0) return TAWC_ENOSYS;
	if (st.status) {
		tawc_close((int)fd);
		return TAWC_ENOSYS;
	}
	if ((flags & (O_CREAT | O_EXCL)) == (O_CREAT | O_EXCL)) {
		tawc_close((int)fd);
		return TAWC_EEXIST;
	}
	if (!(flags & O_NONBLOCK)) (void)tawc_fcntl((int)fd, F_SETFL, 0);
	if (!(flags & O_CLOEXEC)) (void)tawc_fcntl((int)fd, F_SETFD, 0);
	return fd;
}

static void fake_node(struct statx *sx, int slot)
{
	sx->stx_mode = (uint16_t)(S_IFCHR | 0660);
	sx->stx_rdev_major = 13;
	sx->stx_rdev_minor = GP_MINOR_BASE + (uint32_t)slot;
	sx->stx_ino = GP_INO_BASE + (uint64_t)slot;
	sx->stx_size = 0;
	sx->stx_blocks = 0;
	sx->stx_nlink = 1;
	sx->stx_mask |= STATX_TYPE | STATX_MODE | STATX_INO | STATX_SIZE |
			STATX_BLOCKS | STATX_NLINK;
}

int tawcroot_gamepad_statx_at(int base_fd, const char *suffix,
			      struct statx *sx)
{
	int slot = tawcroot_gamepad_slot_at(base_fd, suffix);
	if (slot < 0 || !S_ISREG(sx->stx_mode)) return 0;
	fake_node(sx, slot);
	return 1;
}

/* An fd on a marker itself (O_PATH, or opened while no broker
 * answered): its /proc link names the marker dir and event<N>, with
 * " (deleted)" once unplugged. */
static int marker_fd_slot(int fd)
{
	int dir = gamepad_dir_fd();
	if (dir < 0) return -1;
	TAWCROOT_PATH_SCRATCH_AUTO(scratch);
	char *host = scratch->buf[0], *base = scratch->buf[1];
	long n = tawcroot_proc_fd_to_host_path(fd, host,
					       TAWCROOT_PATH_SCRATCH_SIZE);
	long bn = tawcroot_view_fd_host_path(dir, base,
					     TAWCROOT_PATH_SCRATCH_SIZE);
	if (n <= 0 || bn <= 0 || n <= bn + 1 ||
	    memcmp(host, base, (size_t)bn) || host[bn] != '/')
		return -1;
	const char *leaf = host + bn + 1;
	int slot = leaf_prefix(leaf);
	if (slot < 0) return -1;
	static const char del[] = " (deleted)";
	if (!leaf[6] || !memcmp(leaf + 6, del, sizeof del)) return slot;
	return -1;
}

int tawcroot_gamepad_statx_fd(int fd, struct statx *sx)
{
	if (!tawcroot_gamepad_on || !(sx->stx_mask & STATX_TYPE)) return 0;
	int slot = -1;
	if (S_ISSOCK(sx->stx_mode)) {
		slot = fd_slot(fd);
		/* The device lives in the marker dir: match a path stat. */
		struct statx d;
		if (slot >= 0 &&
		    tawc_statx(gamepad_dir_fd(), "", AT_EMPTY_PATH,
			       STATX_BASIC_STATS, &d) == 0) {
			sx->stx_dev_major = d.stx_dev_major;
			sx->stx_dev_minor = d.stx_dev_minor;
		}
	} else if (S_ISREG(sx->stx_mode) &&
		   sx->stx_size == TAWCROOT_GAMEPAD_MARKER_SIZE) {
		slot = marker_fd_slot(fd);
	}
	if (slot < 0) return 0;
	fake_node(sx, slot);
	return 1;
}

/* ---- ioctl ------------------------------------------------------------- */

#define SIZELESS(cmd) ((cmd) & ~((unsigned int)_IOC_SIZEMASK << _IOC_SIZESHIFT))
#define GP_CLOCK_REALTIME  0
#define GP_CLOCK_MONOTONIC 1
#define GP_CLOCK_BOOTTIME  7

static void set_bit(uint8_t *bits, unsigned int bit)
{
	bits[bit / 8] |= (uint8_t)(1u << (bit % 8));
}

/* The kernel's bits_to_user: a bitmap of `max` bits in whole longs,
 * cut to the caller's size; returns the bytes copied. */
static long put_bits(long arg, const uint8_t *bits, unsigned int max,
		     unsigned int size)
{
	unsigned int len = (max + 63) / 64 * 8;
	if (len > size) len = size;
	return tawc_copy_to_guest((void *)(uintptr_t)arg, bits, len) < 0
		       ? TAWC_EFAULT : (long)len;
}

/* The kernel's str_to_user. */
static long put_str(long arg, const char *s, unsigned int size)
{
	size_t len = strlen(s) + 1;
	if (len > size) len = size;
	return tawc_copy_to_guest((void *)(uintptr_t)arg, s, len) < 0
		       ? TAWC_EFAULT : (long)len;
}

static long put_int(long arg, int v)
{
	return tawc_copy_to_guest((void *)(uintptr_t)arg, &v, sizeof v) < 0
		       ? TAWC_EFAULT : 0;
}

static long get_bit_map(unsigned int type, long arg, unsigned int size)
{
	uint8_t bits[96];
	memset(bits, 0, sizeof bits);
	unsigned int max;
	switch (type) {
	case 0:
		max = EV_MAX;
		set_bit(bits, EV_SYN);
		set_bit(bits, EV_KEY);
		set_bit(bits, EV_ABS);
		break;
	case EV_KEY:
		max = KEY_MAX;
		for (size_t i = 0; i < N_KEYS; i++) set_bit(bits, g_keys[i]);
		break;
	case EV_ABS:
		max = ABS_MAX;
		for (size_t i = 0; i < N_AXES; i++) set_bit(bits, g_axes[i].code);
		break;
	case EV_REL: max = REL_MAX; break;
	case EV_MSC: max = MSC_MAX; break;
	case EV_LED: max = LED_MAX; break;
	case EV_SND: max = SND_MAX; break;
	case EV_FF:  max = FF_MAX;  break;
	case EV_SW:  max = SW_MAX;  break;
	default:     return TAWC_EINVAL;
	}
	return put_bits(arg, bits, max, size);
}

/* Mirrors evdev_do_ioctl for a pad with keys and absolute axes only:
 * no repeat, force feedback, LEDs, multitouch or keymap. */
static long dev_ioctl(int fd, int slot, unsigned int cmd, long arg)
{
	unsigned int dir = _IOC_DIR(cmd), nr = _IOC_NR(cmd);
	unsigned int size = _IOC_SIZE(cmd), sized = SIZELESS(cmd);
	int is_gabs = dir == _IOC_READ &&
		      (nr & ~ABS_MAX) == _IOC_NR(EVIOCGABS(0));
	struct gp_state st;
	memset(&st, 0, sizeof st);
	/* State first, then the hangup check, so a reader of an unplugged
	 * controller never sees its successor in the slot. */
	if (cmd == EVIOCGID || sized == SIZELESS(EVIOCGKEY(0)) ||
	    sized == SIZELESS(EVIOCGNAME(0)) || is_gabs) {
		long e = fetch_state(slot, &st);
		if (e) return e;
	}
	if (hung_up(fd)) return TAWC_ENODEV;
	/* evdev answers every other type (SDL's JSIOCGNAME probe) so. */
	if (_IOC_TYPE(cmd) != 'E') return TAWC_EINVAL;

	switch (cmd) {
	case EVIOCGVERSION: return put_int(arg, EV_VERSION);
	case EVIOCGID: {
		struct input_id id = { st.bustype, st.vendor, st.product,
				       st.version };
		return tawc_copy_to_guest((void *)(uintptr_t)arg, &id,
					  sizeof id) < 0 ? TAWC_EFAULT : 0;
	}
	case EVIOCGREP:
	case EVIOCSREP:
	case EVIOCRMFF:      return TAWC_ENOSYS;
	case EVIOCGEFFECTS:  return put_int(arg, 0);
	case EVIOCGRAB:      return 0;
	case EVIOCREVOKE:
		if (arg) return TAWC_EINVAL;
		(void)TAWC_RAW(TAWC_SYS_shutdown, fd, SHUT_RDWR_F, 0, 0, 0, 0);
		return 0;
	case EVIOCSCLOCKID: {
		int id;
		if (tawc_copy_from_guest(&id, sizeof id,
					 (const void *)(uintptr_t)arg) < 0)
			return TAWC_EFAULT;
		if (id != GP_CLOCK_REALTIME && id != GP_CLOCK_MONOTONIC &&
		    id != GP_CLOCK_BOOTTIME)
			return TAWC_EINVAL;
		/* Event times follow from the broker's next event on. */
		(void)send_req(fd, GP_CLOCK, (uint32_t)id, 0, 0);
		return 0;
	}
	case EVIOCGKEYCODE:
	case EVIOCGKEYCODE_V2:
	case EVIOCSKEYCODE:
	case EVIOCSKEYCODE_V2:
	case EVIOCGMASK:
	case EVIOCSMASK:     return TAWC_EINVAL;
	}

	uint8_t bits[96];
	memset(bits, 0, sizeof bits);
	switch (sized) {
	case SIZELESS(EVIOCGPROP(0)):
		return put_bits(arg, bits, INPUT_PROP_MAX, size);
	case SIZELESS(EVIOCGMTSLOTS(0)):
		return TAWC_EINVAL;
	case SIZELESS(EVIOCGKEY(0)):
		for (size_t i = 0; i < N_KEYS; i++)
			if (st.buttons & (1u << i)) set_bit(bits, g_keys[i]);
		return put_bits(arg, bits, KEY_MAX, size);
	case SIZELESS(EVIOCGLED(0)):
		return put_bits(arg, bits, LED_MAX, size);
	case SIZELESS(EVIOCGSND(0)):
		return put_bits(arg, bits, SND_MAX, size);
	case SIZELESS(EVIOCGSW(0)):
		return put_bits(arg, bits, SW_MAX, size);
	case SIZELESS(EVIOCGNAME(0)):
		return put_str(arg, st.name[0] ? st.name : "TAWC Gamepad",
			       size);
	case SIZELESS(EVIOCGPHYS(0)): {
		char phys[24];
		size_t pos = 0;
		(void)tawc_str_append(phys, sizeof phys, &pos, "tawc-gamepad-");
		(void)tawc_str_append_dec(phys, sizeof phys, &pos, slot);
		return put_str(arg, phys, size);
	}
	case SIZELESS(EVIOCGUNIQ(0)):
		return TAWC_ENOENT;
	case SIZELESS(EVIOCSFF):
		return TAWC_ENOSYS;
	}

	if (dir == _IOC_READ && (nr & ~EV_MAX) == _IOC_NR(EVIOCGBIT(0, 0)))
		return get_bit_map(nr & EV_MAX, arg, size);
	if (is_gabs) {
		/* An axis the pad lacks reads as zeros, like the kernel. */
		struct input_absinfo ai;
		memset(&ai, 0, sizeof ai);
		for (size_t i = 0; i < N_AXES; i++) {
			if (g_axes[i].code != (nr & ABS_MAX)) continue;
			ai.value = st.axes[i];
			ai.minimum = g_axes[i].min;
			ai.maximum = g_axes[i].max;
			ai.fuzz = g_axes[i].fuzz;
			ai.flat = g_axes[i].flat;
		}
		size_t n = size < sizeof ai ? size : sizeof ai;
		return tawc_copy_to_guest((void *)(uintptr_t)arg, &ai, n) < 0
			       ? TAWC_EFAULT : 0;
	}
	/* EVIOCSABS: accepted, ranges stay fixed. */
	if (dir == _IOC_WRITE && (nr & ~ABS_MAX) == _IOC_NR(EVIOCSABS(0)))
		return 0;
	return TAWC_EINVAL;
}

int tawcroot_gamepad_ioctl(int fd, unsigned int cmd, long arg, long *ret)
{
	int slot = fd_slot(fd);
	if (slot < 0) return 0;
	*ret = dev_ioctl(fd, slot, cmd, arg);
	return 1;
}

void tawcroot_gamepad_register(void)
{
	/* Binds are added before dispatch init, in an exec'd image too
	 * (they are ferried), so a rootfs without the bind traps nothing
	 * extra. A later chroot only deactivates it: the hooks check. */
	tawcroot_gamepad_on = gamepad_dir_fd() >= 0;
	if (!tawcroot_gamepad_on) return;
	/* Every evdev ioctl ('E' type), and joydev's ('j'), which SDL
	 * tries first on every node: a bare socket answers that with
	 * ENOTTY (or an SELinux denial), not evdev's EINVAL. handle_ioctl
	 * forwards both on other fds. */
	tawcroot_dispatch_trap_if2(TAWC_SYS_ioctl, TAWC_TRAP_ARG_MASK_EQ, 1,
				   'E' << 8, 0xff00U);
	tawcroot_dispatch_trap_if2(TAWC_SYS_ioctl, TAWC_TRAP_ARG_MASK_EQ, 1,
				   'j' << 8, 0xff00U);
}
