/*
 * tawc-audio: Android's speaker and microphone as PipeWire devices
 * (notes/audio.md). A PipeWire module, loaded into the distro's daemon by
 * pipewire.conf, so that a cycle needs no other process to wake up:
 *
 *     args = { socket = PATH, status = PATH }
 *
 * What programs play goes to the app over the socket, one packet per
 * cycle; while a program records, the app opens the microphone and sends
 * what it hears. PipeWire's own timer drives the graph, so a stalled app
 * never stops a Linux program; the difference to Android's clocks is
 * evened out here (control.h, stretch.h).
 *
 * When it can't go on it ends the daemon. The status file then has the
 * exit code for tawc-audio.sh: 5 the app is gone, 1 anything else, no
 * file if the devices were never there.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/uio.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <pipewire/extensions/metadata.h>
#include <pipewire/impl.h>
#include <pipewire/pipewire.h>
#include <spa/param/audio/format-utils.h>
#include <spa/param/latency-utils.h>
#include <spa/utils/result.h>

#include "control.h"
#include "protocol.h"
#include "stretch.h"

#define STATUS_READY "1"
#define STATUS_APP_GONE "5"

/* pw_buffer.requested */
#define MIN_VERSION_MICRO 50
/* Both nodes are there within this time, or never. */
#define READY_SECONDS 20
#define SILENCE_FRAMES (10 * AUDIO_RATE)
/* Shorter cycles while something records: less delay in a call. */
#define QUANTUM_PLAYING 1024
#define QUANTUM_RECORDING 512
/* Report a new delay only if it moved this much. */
#define DELAY_STEP_NS (5 * SPA_NSEC_PER_MSEC)
#define PLAY_DELAY_NS (70 * SPA_NSEC_PER_MSEC)
#define RECORD_DELAY_NS (45 * SPA_NSEC_PER_MSEC)

#define OUT_FRAME (AUDIO_OUT_CHANNELS * 2)
#define IN_FRAME (AUDIO_IN_CHANNELS * 2)
#define RING_FRAMES 65536u /* power of two */
#define BLOCK_FRAMES 4096u /* handled at once */
#define EXTRA (BLOCK_FRAMES / STRETCH_FRAMES + STRETCH_TAPS)
/* More than this too much after a stall: skip ahead instead of catching up. */
#define SKIP_FRAMES (AUDIO_RATE / 10)
#define WINDOW_FRAMES AUDIO_RATE

/* The daemon's own stdout may be buffered. */
#define say(...) dprintf(STDOUT_FILENO, "tawc-audio: " __VA_ARGS__)

struct node {
    struct bridge *bridge;
    struct pw_stream *stream;
    enum pw_direction direction;
    struct spa_hook listener;
    int sock;
    bool ready;
    int64_t delay_ns; /* reported */
    double owed; /* stretch_due */
};

struct bridge {
    struct pw_loop *loop;
    struct pw_core *core;
    struct spa_source *sources[3]; /* the sockets, the deadline */
    struct spa_hook module_listener, core_listener, core_proxy_listener, registry_listener;
    char status[256];
    struct pw_registry *registry;
    struct pw_metadata *settings;
    struct node play, record;
    bool ready, ending;

    /* Main thread writes, audio thread reads. */
    uint32_t recording; /* number of the recording, 0 none */
    uint32_t play_margin;
    double play_rate;

    /* Main thread. */
    struct control play_control;
    uint32_t recordings;
    uint32_t longest; /* cycle, 0 any */

    /* Audio thread. */
    uint32_t zeros;
    bool silent;
    int16_t recent[(STRETCH_TAPS + BLOCK_FRAMES) * AUDIO_OUT_CHANNELS]; /* the last frames, then a new block */
    struct control record_control;
    uint32_t record_session;
    bool primed;
    uint32_t head, tail; /* of the ring, free running */
    uint32_t newest_us;
    uint32_t window, lowest;
    int64_t delay_sum;
    uint32_t delay_count;
    int16_t ring[RING_FRAMES];
};

static void set_status(struct bridge *b, const char *status) {
    int fd = open(b->status, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (fd < 0) return;
    if (write(fd, status, strlen(status)) < 0) say("%s: %s\n", b->status, strerror(errno));
    close(fd);
}

/* PipeWire without its devices is no use: tawc-audio.sh starts over. */
static void quit(struct bridge *b) {
    if (b->ending) return;
    b->ending = true;
    kill(getpid(), SIGTERM);
}

static uint32_t now_us(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (uint32_t)((uint64_t)t.tv_sec * 1000000 + t.tv_nsec / 1000);
}

/* read and write, not recv and send: tawcroot traps those. A full socket
 * loses the packet; a closed one is noticed in on_hang_up. */
static void send_msg(int fd, struct audio_msg m, const void *pcm, size_t size) {
    struct iovec iov[2] = {{&m, sizeof m}, {(void *)pcm, size}};
    ssize_t n;
    do n = writev(fd, iov, size ? 2 : 1); while (n < 0 && errno == EINTR);
}

/* ---- Output ---- */

static bool all_zero(const int16_t *s, uint32_t n) {
    uint32_t i = 0;
    for (; i + 64 <= n; i += 64) {
        int any = 0;
        for (int k = 0; k < 64; k++) any |= s[i + k];
        if (any) return false;
    }
    for (; i < n; i++) if (s[i]) return false;
    return true;
}

static void on_play(void *data) {
    struct bridge *b = ((struct node *)data)->bridge;
    struct pw_buffer *pw = pw_stream_dequeue_buffer(b->play.stream);
    if (!pw) return;
    struct spa_data *d = &pw->buffer->datas[0];
    uint32_t offset = SPA_MIN(d->chunk->offset, d->maxsize);
    uint32_t frames = SPA_MIN(d->chunk->size, d->maxsize - offset) / OUT_FRAME;
    const int16_t *pcm = SPA_PTROFF(d->data, offset, const int16_t);
    double rate;
    __atomic_load(&b->play_rate, &rate, __ATOMIC_RELAXED);
    while (d->data && frames) {
        uint32_t taken = SPA_MIN(frames, BLOCK_FRAMES), made = taken - stretch_due(&b->play.owed, rate, taken);
        int16_t block[(BLOCK_FRAMES + EXTRA) * AUDIO_OUT_CHANNELS];
        memcpy(b->recent + STRETCH_TAPS * AUDIO_OUT_CHANNELS, pcm, taken * OUT_FRAME);
        stretch(b->recent + STRETCH_BEFORE * AUDIO_OUT_CHANNELS, taken, block, made, AUDIO_OUT_CHANNELS);
        memmove(b->recent, b->recent + taken * AUDIO_OUT_CHANNELS, STRETCH_TAPS * OUT_FRAME);
        pcm += taken * AUDIO_OUT_CHANNELS;
        frames -= taken;
        bool zero = all_zero(block, made * AUDIO_OUT_CHANNELS);
        if (!zero || __atomic_load_n(&b->recording, __ATOMIC_RELAXED)) b->zeros = 0;
        else if (b->zeros < SILENCE_FRAMES) b->zeros += made;
        bool silent = b->zeros >= SILENCE_FRAMES;
        if (silent && !b->silent) send_msg(b->play.sock, (struct audio_msg){.op = AUDIO_SILENT}, NULL, 0);
        b->silent = silent;
        uint32_t margin = __atomic_load_n(&b->play_margin, __ATOMIC_RELAXED);
        for (uint32_t done = 0; !silent && done < made;) {
            uint32_t n = SPA_MIN(made - done, (uint32_t)AUDIO_MAX_FRAMES);
            send_msg(b->play.sock, (struct audio_msg){AUDIO_PLAY, now_us(), margin, zero},
                block + done * AUDIO_OUT_CHANNELS, n * OUT_FRAME);
            done += n;
        }
    }
    pw_stream_queue_buffer(b->play.stream, pw);
}

/* ---- Microphone ---- */

static int do_record_delay(struct spa_loop *loop, bool async, uint32_t seq, const void *data, size_t size, void *user);

static void ring_put(struct bridge *b, const int16_t *s, uint32_t n) {
    uint32_t at = b->head % RING_FRAMES, first = SPA_MIN(n, RING_FRAMES - at);
    memcpy(b->ring + at, s, first * IN_FRAME);
    memcpy(b->ring, s + first, (n - first) * IN_FRAME);
    b->head += n;
    if (b->head - b->tail > RING_FRAMES) b->tail = b->head - RING_FRAMES;
}

static void ring_get(const struct bridge *b, uint32_t from, int16_t *out, uint32_t n) {
    uint32_t at = from % RING_FRAMES, first = SPA_MIN(n, RING_FRAMES - at);
    memcpy(out, b->ring + at, first * IN_FRAME);
    memcpy(out + first, b->ring, (n - first) * IN_FRAME);
}

static void receive(struct bridge *b, uint32_t session) {
    struct { struct audio_msg m; int16_t pcm[AUDIO_MAX_FRAMES * AUDIO_IN_CHANNELS]; } p;
    for (;;) {
        ssize_t n = read(b->record.sock, &p, sizeof p);
        if (n < 0 && errno == EINTR) continue;
        if (n < (ssize_t)sizeof p.m) return;
        if (p.m.op != AUDIO_CAPTURED || p.m.a != session) continue;
        ring_put(b, p.pcm, (n - sizeof p.m) / IN_FRAME);
        b->newest_us = p.m.b;
    }
}

static void end_window(struct bridge *b, bool gap) {
    control_update(&b->record_control, b->window ? b->lowest : 0, gap, (double)b->window / AUDIO_RATE);
    if (b->delay_count) {
        int64_t delay = b->delay_sum / b->delay_count, off = delay - b->record.delay_ns;
        if (off > DELAY_STEP_NS || off < -DELAY_STEP_NS)
            pw_loop_invoke(b->loop, do_record_delay, 0, &delay, sizeof delay, false, b);
    }
    b->window = 0;
    b->lowest = UINT32_MAX;
    b->delay_sum = 0;
    b->delay_count = 0;
}

static void on_record(void *data) {
    struct bridge *b = ((struct node *)data)->bridge;
    uint32_t session = __atomic_load_n(&b->recording, __ATOMIC_RELAXED);
    if (session != b->record_session) {
        b->record_session = session;
        b->tail = b->head;
        b->primed = false;
        b->window = 0;
        b->lowest = UINT32_MAX;
        b->delay_sum = 0;
        b->delay_count = 0;
    }
    receive(b, session);
    struct pw_buffer *pw = pw_stream_dequeue_buffer(b->record.stream);
    if (!pw) return;
    struct spa_data *d = &pw->buffer->datas[0];
    if (!d->data) {
        pw_stream_queue_buffer(b->record.stream, pw);
        return;
    }
    uint32_t want = pw->requested ? pw->requested : 1024;
    want = SPA_MIN(SPA_MIN(want, d->maxsize / IN_FRAME), BLOCK_FRAMES);
    int16_t *out = d->data;
    uint32_t level = b->head - b->tail, margin = b->record_control.margin;

    if (b->primed && level < want + EXTRA) {
        /* A gap: better one of a whole cycle than a chain of short ones. */
        b->primed = false;
        end_window(b, true);
    } else if (!b->primed && level >= want + margin) {
        b->primed = true;
        if (level > want + margin + AUDIO_RATE / 100) b->tail = b->head - want - margin;
    } else if (level > want + margin + SKIP_FRAMES) {
        b->tail = b->head - want - margin;
    }
    if (b->primed) {
        level = b->head - b->tail;
        /* When the first of these frames was recorded. */
        int32_t age_us = (int32_t)(now_us() - b->newest_us) + (int32_t)((uint64_t)level * 1000000 / AUDIO_RATE);
        b->delay_sum += (int64_t)SPA_CLAMP(age_us, 0, 1000000) * 1000;
        b->delay_count++;
        uint32_t taken = want + stretch_due(&b->record.owed, b->record_control.rate, want);
        if (taken == want) {
            ring_get(b, b->tail, out, want);
        } else {
            int16_t block[BLOCK_FRAMES + EXTRA];
            ring_get(b, b->tail - STRETCH_BEFORE, block, taken + STRETCH_TAPS);
            stretch(block + STRETCH_BEFORE, taken, out, want, AUDIO_IN_CHANNELS);
        }
        b->tail += taken;
        b->lowest = SPA_MIN(b->lowest, level - want);
        b->window += want;
        if (b->window >= WINDOW_FRAMES) end_window(b, false);
    } else {
        memset(out, 0, want * IN_FRAME);
    }
    d->chunk->offset = 0;
    d->chunk->stride = IN_FRAME;
    d->chunk->size = want * IN_FRAME;
    pw_stream_queue_buffer(b->record.stream, pw);
}

/* ---- Main thread ---- */

static const struct spa_pod *latency_param(struct node *n, struct spa_pod_builder *pod) {
    struct spa_latency_info info = SPA_LATENCY_INFO(n->direction, .min_ns = n->delay_ns, .max_ns = n->delay_ns);
    return spa_latency_build(pod, SPA_PARAM_Latency, &info);
}

/* Tell PipeWire, and so the players and recorders, how late this end is. */
static void report_delay(struct node *n, int64_t delay_ns) {
    int64_t off = delay_ns - n->delay_ns;
    if (off <= DELAY_STEP_NS && off >= -DELAY_STEP_NS) return;
    n->delay_ns = delay_ns;
    uint8_t raw[512];
    struct spa_pod_builder pod = SPA_POD_BUILDER_INIT(raw, sizeof raw);
    const struct spa_pod *params[] = {latency_param(n, &pod)};
    pw_stream_update_params(n->stream, params, 1);
}

static int do_record_delay(struct spa_loop *loop, bool async, uint32_t seq, const void *data, size_t size, void *user) {
    report_delay(&((struct bridge *)user)->record, *(const int64_t *)data);
    return 0;
}

static void on_level(struct bridge *b, const struct audio_msg *m) {
    control_update(&b->play_control, m->a, m->b > 0, 1.0);
    uint32_t margin = b->play_control.margin;
    __atomic_store_n(&b->play_margin, margin, __ATOMIC_RELAXED);
    __atomic_store(&b->play_rate, &b->play_control.rate, __ATOMIC_RELAXED);
    if (m->c && m->c < 3000000) report_delay(&b->play, (int64_t)m->c * 1000);
}

static void set_quantum(struct bridge *b) {
    if (!b->settings) return;
    uint32_t least = b->recording ? QUANTUM_RECORDING : QUANTUM_PLAYING;
    char min[16], max[16];
    snprintf(min, sizeof min, "%u", b->longest ? SPA_MIN(least, b->longest) : least);
    snprintf(max, sizeof max, "%u", b->longest); /* 0: the default */
    pw_metadata_set_property(b->settings, PW_ID_CORE, "clock.min-quantum", "", min);
    pw_metadata_set_property(b->settings, PW_ID_CORE, "clock.max-quantum", "", max);
}

static void on_hang_up(void *data, int fd, uint32_t mask) {
    struct bridge *b = data;
    if (b->ending) return;
    say("the app closed the connection\n");
    set_status(b, STATUS_APP_GONE);
    quit(b);
}

static void on_socket(void *data, int fd, uint32_t mask) {
    struct bridge *b = data;
    if (mask & (SPA_IO_HUP | SPA_IO_ERR)) {
        on_hang_up(data, fd, mask);
        return;
    }
    struct audio_msg m;
    while (read(fd, &m, sizeof m) == (ssize_t)sizeof m)
        if (m.op == AUDIO_LEVEL) {
            on_level(b, &m);
        } else if (m.op == AUDIO_CYCLE) {
            b->longest = m.a;
            set_quantum(b);
        }
}


static void on_global(void *data, uint32_t id, uint32_t permissions, const char *type, uint32_t version, const struct spa_dict *props) {
    struct bridge *b = data;
    const char *name = props ? spa_dict_lookup(props, PW_KEY_METADATA_NAME) : NULL;
    if (b->settings || !name || strcmp(type, PW_TYPE_INTERFACE_Metadata) || strcmp(name, "settings")) return;
    b->settings = pw_registry_bind(b->registry, id, type, PW_VERSION_METADATA, 0);
    set_quantum(b);
}

static const struct pw_registry_events registry_events = {
    PW_VERSION_REGISTRY_EVENTS,
    .global = on_global,
};

static void on_core_error(void *data, uint32_t id, int seq, int res, const char *message) {
    struct bridge *b = data;
    if (id != PW_ID_CORE || res != -EPIPE) return;
    quit(b);
}

static const struct pw_core_events core_events = {
    PW_VERSION_CORE_EVENTS,
    .error = on_core_error,
};

static void on_state_changed(void *data, enum pw_stream_state old, enum pw_stream_state state, const char *error) {
    struct node *n = data;
    struct bridge *b = n->bridge;
    if (state == PW_STREAM_STATE_ERROR || (state == PW_STREAM_STATE_UNCONNECTED && old != state)) {
        if (b->ending) return;
        /* No error: the daemon is ending. */
        if (error) say("%s ended: %s\n", n == &b->play ? "output" : "microphone", error);
        quit(b);
        return;
    }
    if (state >= PW_STREAM_STATE_PAUSED) n->ready = true;
    if (!b->ready && b->play.ready && b->record.ready) {
        b->ready = true;
        set_status(b, STATUS_READY);
        pw_loop_destroy_source(b->loop, b->sources[2]);
        b->sources[2] = NULL;
        say("ready\n");
    }
    bool streaming = state == PW_STREAM_STATE_STREAMING;
    if (n == &b->record && streaming != (b->recording != 0)) {
        if (streaming && ++b->recordings == 0) b->recordings = 1;
        __atomic_store_n(&b->recording, streaming ? b->recordings : 0, __ATOMIC_RELAXED);
        send_msg(n->sock, (struct audio_msg){.op = streaming ? AUDIO_RECORD : AUDIO_END, .a = b->recordings}, NULL, 0);
        set_quantum(b);
    }
}

static const struct pw_stream_events play_events = {
    PW_VERSION_STREAM_EVENTS,
    .state_changed = on_state_changed,
    .process = on_play,
};
static const struct pw_stream_events record_events = {
    PW_VERSION_STREAM_EVENTS,
    .state_changed = on_state_changed,
    .process = on_record,
};

static void on_deadline(void *data, uint64_t expirations) {
    say("PipeWire didn't take the devices in time\n");
    quit(data);
}

/* By hand: sscanf and strtol would ask for a newer glibc. */
static bool version_ok(void) {
    int v[3] = {0}, i = 0;
    for (const char *c = pw_get_library_version(); *c && i < 3; c++) {
        if (*c == '.') i++;
        else if (*c < '0' || *c > '9') break;
        else v[i] = v[i] * 10 + (*c - '0');
    }
    return v[0] > 0 || v[1] > 3 || (v[1] == 3 && v[2] >= MIN_VERSION_MICRO);
}

static int connect_app(const char *path, uint32_t kind) {
    struct sockaddr_un a = {.sun_family = AF_UNIX};
    if (strlen(path) >= sizeof a.sun_path) return -1;
    strcpy(a.sun_path, path);
    int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    /* About a third of a second of sound, should the app stall. */
    int size = 96 * 1024;
    setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &size, sizeof size);
    if (connect(fd, (struct sockaddr *)&a, sizeof a) < 0 || fcntl(fd, F_SETFL, O_NONBLOCK) < 0) {
        close(fd);
        return -1;
    }
    send_msg(fd, (struct audio_msg){AUDIO_HELLO, AUDIO_MAGIC, AUDIO_VERSION, kind}, NULL, 0);
    return fd;
}

static bool add_node(struct node *n, struct pw_core *core, const struct pw_stream_events *events, uint32_t channels,
    struct pw_properties *props) {
    pw_properties_set(props, PW_KEY_MEDIA_TYPE, "Audio");
    pw_properties_set(props, PW_KEY_PRIORITY_SESSION, "2000");
    pw_properties_set(props, PW_KEY_NODE_VIRTUAL, "false");
    n->stream = pw_stream_new(core, "tawc-audio", props);
    if (!n->stream) return false;
    pw_stream_add_listener(n->stream, &n->listener, events, n);

    struct spa_audio_info_raw info = {
        .format = SPA_AUDIO_FORMAT_S16_LE, .rate = AUDIO_RATE, .channels = channels,
        .position = {channels == 1 ? SPA_AUDIO_CHANNEL_MONO : SPA_AUDIO_CHANNEL_FL, SPA_AUDIO_CHANNEL_FR},
    };
    uint8_t raw[1024];
    struct spa_pod_builder pod = SPA_POD_BUILDER_INIT(raw, sizeof raw);
    const struct spa_pod *params[2];
    params[0] = spa_format_audio_raw_build(&pod, SPA_PARAM_EnumFormat, &info);
    params[1] = latency_param(n, &pod);
    return pw_stream_connect(n->stream, n->direction, PW_ID_ANY,
        PW_STREAM_FLAG_MAP_BUFFERS | PW_STREAM_FLAG_RT_PROCESS, params, 2) >= 0;
}

/* The daemon ends its connections before its modules. The streams and the
 * rest went with it. */
static void on_core_destroy(void *data) {
    struct bridge *b = data;
    b->ending = true;
    spa_hook_remove(&b->core_listener);
    spa_hook_remove(&b->core_proxy_listener);
    b->core = NULL;
    b->registry = NULL;
    b->settings = NULL;
}

static const struct pw_proxy_events core_proxy_events = {
    PW_VERSION_PROXY_EVENTS,
    .destroy = on_core_destroy,
};

static void destroy(struct bridge *b) {
    b->ending = true;
    for (int i = 0; i < 3; i++) if (b->sources[i]) pw_loop_destroy_source(b->loop, b->sources[i]);
    if (b->settings) pw_proxy_destroy((struct pw_proxy *)b->settings);
    if (b->registry) pw_proxy_destroy((struct pw_proxy *)b->registry);
    if (b->core) pw_core_disconnect(b->core); /* and on_core_destroy */
    if (b->play.sock >= 0) close(b->play.sock);
    if (b->record.sock >= 0) close(b->record.sock);
    free(b);
}

static void on_module_destroy(void *data) {
    struct bridge *b = data;
    spa_hook_remove(&b->module_listener);
    destroy(b);
}

static const struct pw_impl_module_events module_events = {
    PW_VERSION_IMPL_MODULE_EVENTS,
    .destroy = on_module_destroy,
};

static int start(struct bridge *b, struct pw_context *context, const char *socket) {
    b->play.sock = connect_app(socket, 0);
    b->record.sock = connect_app(socket, 1);
    if (b->play.sock < 0 || b->record.sock < 0) {
        say("%s: %s\n", socket, strerror(errno));
        return -ECONNREFUSED;
    }
    b->core = pw_context_connect(context, NULL, 0);
    if (!b->core) {
        say("no PipeWire: %s\n", strerror(errno));
        return -EIO;
    }
    pw_core_add_listener(b->core, &b->core_listener, &core_events, b);
    pw_proxy_add_listener((struct pw_proxy *)b->core, &b->core_proxy_listener, &core_proxy_events, b);
    if (!add_node(&b->play, b->core, &play_events, AUDIO_OUT_CHANNELS, pw_properties_new(
            PW_KEY_MEDIA_CLASS, "Audio/Sink",
            PW_KEY_NODE_NAME, "tawc-output",
            PW_KEY_NODE_DESCRIPTION, "Android audio output",
            NULL)) ||
        !add_node(&b->record, b->core, &record_events, AUDIO_IN_CHANNELS, pw_properties_new(
            PW_KEY_MEDIA_CLASS, "Audio/Source",
            PW_KEY_NODE_NAME, "tawc-input",
            PW_KEY_NODE_DESCRIPTION, "Android microphone",
            PW_KEY_NODE_LATENCY, SPA_STRINGIFY(QUANTUM_RECORDING) "/48000",
            NULL))) {
        say("no devices: %s\n", strerror(errno));
        return -EIO;
    }
    b->registry = pw_core_get_registry(b->core, PW_VERSION_REGISTRY, 0);
    if (b->registry) pw_registry_add_listener(b->registry, &b->registry_listener, &registry_events, b);
    b->sources[0] = pw_loop_add_io(b->loop, b->play.sock, SPA_IO_IN | SPA_IO_HUP | SPA_IO_ERR, false, on_socket, b);
    /* What arrives here is read in on_record. */
    b->sources[1] = pw_loop_add_io(b->loop, b->record.sock, SPA_IO_HUP | SPA_IO_ERR, false, on_hang_up, b);
    struct timespec deadline = {.tv_sec = READY_SECONDS};
    b->sources[2] = pw_loop_add_timer(b->loop, on_deadline, b);
    pw_loop_update_timer(b->loop, b->sources[2], &deadline, NULL, false);
    return 0;
}

SPA_EXPORT int pipewire__module_init(struct pw_impl_module *module, const char *args) {
    if (!version_ok()) {
        say("PipeWire %s is too old\n", pw_get_library_version());
        return -ENOTSUP;
    }
    struct pw_properties *props = pw_properties_new_string(args ? args : "");
    const char *socket = props ? pw_properties_get(props, "socket") : NULL;
    const char *status = props ? pw_properties_get(props, "status") : NULL;
    struct bridge *b = socket && status ? calloc(1, sizeof *b) : NULL;
    int res = -EINVAL;
    if (b) {
        struct pw_context *context = pw_impl_module_get_context(module);
        b->loop = pw_context_get_main_loop(context);
        b->play_margin = CONTROL_MARGIN;
        b->play_rate = 1.0;
        b->lowest = UINT32_MAX;
        control_init(&b->play_control);
        control_init(&b->record_control);
        stretch_init();
        strncpy(b->status, status, sizeof b->status - 1);
        b->play = (struct node){.bridge = b, .direction = PW_DIRECTION_INPUT, .sock = -1, .delay_ns = PLAY_DELAY_NS};
        b->record = (struct node){.bridge = b, .direction = PW_DIRECTION_OUTPUT, .sock = -1, .delay_ns = RECORD_DELAY_NS};
        /* writev has no flag for it, and the app may go at any time. */
        signal(SIGPIPE, SIG_IGN);
        res = start(b, context, socket);
        if (res < 0) destroy(b);
        else pw_impl_module_add_listener(module, &b->module_listener, &module_events, b);
    }
    pw_properties_free(props);
    return res;
}
