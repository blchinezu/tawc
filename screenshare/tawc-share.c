/*
 * tawc-share: publishes one shared TAWC window as a PipeWire video
 * source, for the ScreenCast portal (notes/screen-sharing.md). Runs
 * inside the distro, started by the app once the user picked a window:
 *
 *     tawc-share SOCKET TOKEN
 *
 * The compositor draws; this process only owns the PipeWire stream and
 * its buffers (memfds, handed to the compositor over SOCKET). Prints
 * "node N" when the stream has its PipeWire id. Ends when the compositor
 * closes the socket, PipeWire goes away, or it gets a signal.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <pipewire/pipewire.h>
#include <spa/param/buffers.h>
#include <spa/param/video/format-utils.h>
#include <spa/utils/result.h>

#include "protocol.h"

#define MAX_BUFFERS 16

struct buffer {
    uint32_t id; /* 0: slot unused */
    struct pw_buffer *pw;
    bool dequeued;
};

struct share {
    struct pw_main_loop *loop;
    struct pw_stream *stream;
    int sock;
    uint32_t width, height, fps; /* asked for by the compositor */
    uint32_t cur_width, cur_height; /* negotiated */
    uint32_t next_id;
    bool announced;
    bool streaming;
    uint64_t seq;
    struct buffer buffers[MAX_BUFFERS];
};

static void quit(struct share *s) { pw_main_loop_quit(s->loop); }

static void send_msg(struct share *s, struct share_msg m, int fd) {
    struct iovec iov = {&m, sizeof m};
    union {
        char buf[CMSG_SPACE(sizeof(int))];
        struct cmsghdr align;
    } control;
    struct msghdr h = {.msg_iov = &iov, .msg_iovlen = 1};
    if (fd >= 0) {
        memset(&control, 0, sizeof control);
        h.msg_control = control.buf;
        h.msg_controllen = sizeof control.buf;
        struct cmsghdr *c = CMSG_FIRSTHDR(&h);
        c->cmsg_level = SOL_SOCKET;
        c->cmsg_type = SCM_RIGHTS;
        c->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(c), &fd, sizeof(int));
    }
    ssize_t n;
    do n = sendmsg(s->sock, &h, MSG_NOSIGNAL); while (n < 0 && errno == EINTR);
    if (n != (ssize_t)sizeof m) quit(s);
}

/* Give the compositor every buffer PipeWire has no use for right now. */
static void hand_out(struct share *s) {
    struct pw_buffer *b;
    while ((b = pw_stream_dequeue_buffer(s->stream)) != NULL) {
        struct buffer *slot = b->user_data;
        if (!slot) continue;
        slot->dequeued = true;
        send_msg(s, (struct share_msg){.op = SHARE_FREE, .a = slot->id}, -1);
    }
}

static void on_frame(struct share *s, uint32_t id) {
    for (int i = 0; i < MAX_BUFFERS; i++) {
        struct buffer *slot = &s->buffers[i];
        if (slot->id != id || !slot->pw || !slot->dequeued) continue;
        struct spa_buffer *b = slot->pw->buffer;
        struct spa_data *d = &b->datas[0];
        d->chunk->offset = 0;
        d->chunk->stride = s->cur_width * 4;
        d->chunk->size = d->chunk->stride * s->cur_height;
        d->chunk->flags = SPA_CHUNK_FLAG_NONE;
        struct spa_meta_header *h = spa_buffer_find_meta_data(b, SPA_META_Header, sizeof *h);
        if (h) {
            struct timespec now;
            clock_gettime(CLOCK_MONOTONIC, &now);
            h->pts = SPA_TIMESPEC_TO_NSEC(&now);
            h->dts_offset = 0;
            h->flags = 0;
            h->seq = s->seq++;
        }
        slot->dequeued = false;
        pw_stream_queue_buffer(s->stream, slot->pw);
        pw_stream_trigger_process(s->stream);
        return;
    }
    /* Drawn into a buffer PipeWire took back meanwhile: the next one counts. */
}

static const struct spa_pod *format_param(struct share *s, struct spa_pod_builder *b) {
    struct spa_fraction any = SPA_FRACTION(0, 1), low = SPA_FRACTION(1, 1), high = SPA_FRACTION(s->fps, 1);
    return spa_pod_builder_add_object(b, SPA_TYPE_OBJECT_Format, SPA_PARAM_EnumFormat,
        SPA_FORMAT_mediaType, SPA_POD_Id(SPA_MEDIA_TYPE_video),
        SPA_FORMAT_mediaSubtype, SPA_POD_Id(SPA_MEDIA_SUBTYPE_raw),
        SPA_FORMAT_VIDEO_format, SPA_POD_Id(SPA_VIDEO_FORMAT_BGRx),
        SPA_FORMAT_VIDEO_size, SPA_POD_Rectangle(&SPA_RECTANGLE(s->width, s->height)),
        /* 0/1: frames come when the window changes. */
        SPA_FORMAT_VIDEO_framerate, SPA_POD_Fraction(&any),
        SPA_FORMAT_VIDEO_maxFramerate, SPA_POD_CHOICE_RANGE_Fraction(&high, &low, &high));
}

static void on_format(struct share *s, uint32_t width, uint32_t height, uint32_t fps) {
    if (width == 0 || height == 0 || width > 16384 || height > 16384) {
        quit(s);
        return;
    }
    s->width = width;
    s->height = height;
    s->fps = fps ? fps : 30;
    uint8_t raw[1024];
    struct spa_pod_builder b = SPA_POD_BUILDER_INIT(raw, sizeof raw);
    const struct spa_pod *params[] = {format_param(s, &b)};
    int r;
    if (pw_stream_get_state(s->stream, NULL) == PW_STREAM_STATE_UNCONNECTED)
        r = pw_stream_connect(s->stream, PW_DIRECTION_OUTPUT, PW_ID_ANY,
            PW_STREAM_FLAG_DRIVER | PW_STREAM_FLAG_ALLOC_BUFFERS, params, 1);
    else
        r = pw_stream_update_params(s->stream, params, 1);
    if (r < 0) {
        printf("stream: %s\n", spa_strerror(r));
        quit(s);
    }
}

static int connect_to(const char *path, int type) {
    struct sockaddr_un a = {.sun_family = AF_UNIX};
    if (strlen(path) >= sizeof a.sun_path) return -1;
    strcpy(a.sun_path, path);
    int fd = socket(AF_UNIX, type | SOCK_CLOEXEC, 0);
    if (fd >= 0 && connect(fd, (struct sockaddr *)&a, sizeof a) < 0) {
        close(fd);
        return -1;
    }
    return fd;
}

/*
 * The watching app gets its PipeWire connection from here, not from
 * TAWC's app process: PipeWire looks at the root directory of whoever
 * connects, and takes a process outside the distro for a sandboxed one.
 */
static void on_open(struct share *s) {
    const char *dir = getenv("PIPEWIRE_RUNTIME_DIR");
    if (!dir) dir = getenv("XDG_RUNTIME_DIR");
    char path[108];
    snprintf(path, sizeof path, "%s/pipewire-0", dir ? dir : "/tmp");
    int fd = connect_to(path, SOCK_STREAM);
    if (fd < 0) printf("%s: %s\n", path, strerror(errno));
    send_msg(s, (struct share_msg){.op = SHARE_REMOTE}, fd);
    if (fd >= 0) close(fd);
}

static void on_socket(void *data, int fd, uint32_t mask) {
    struct share *s = data;
    for (;;) {
        struct share_msg m;
        ssize_t n = recv(fd, &m, sizeof m, MSG_DONTWAIT);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 && errno == EAGAIN) return;
        if (n != (ssize_t)sizeof m) {
            quit(s);
            return;
        }
        if (m.op == SHARE_FORMAT) on_format(s, m.a, m.b, m.c);
        else if (m.op == SHARE_FRAME) on_frame(s, m.a);
        else if (m.op == SHARE_OPEN) on_open(s);
    }
}

static void on_state_changed(void *data, enum pw_stream_state old, enum pw_stream_state state, const char *error) {
    struct share *s = data;
    if (state == PW_STREAM_STATE_ERROR || (state == PW_STREAM_STATE_UNCONNECTED && old != state)) {
        printf("stream ended: %s\n", error ? error : "PipeWire is gone");
        quit(s);
        return;
    }
    if (state >= PW_STREAM_STATE_PAUSED && !s->announced) {
        s->announced = true;
        printf("node %u\n", pw_stream_get_node_id(s->stream));
    }
    bool streaming = state == PW_STREAM_STATE_STREAMING;
    if (streaming != s->streaming) {
        s->streaming = streaming;
        send_msg(s, (struct share_msg){.op = SHARE_STATE, .a = streaming}, -1);
        if (streaming) {
            /* PipeWire takes a stream that never triggered for an old-style
             * one and loses its first frame; a still window has no second. */
            pw_stream_trigger_process(s->stream);
            hand_out(s);
        }
    }
}

static void on_param_changed(void *data, uint32_t id, const struct spa_pod *param) {
    struct share *s = data;
    if (!param || id != SPA_PARAM_Format) return;
    struct spa_video_info_raw info = {0};
    if (spa_format_video_raw_parse(param, &info) < 0) return;
    s->cur_width = info.size.width;
    s->cur_height = info.size.height;
    int stride = info.size.width * 4, size = stride * info.size.height;
    uint8_t raw[1024];
    struct spa_pod_builder b = SPA_POD_BUILDER_INIT(raw, sizeof raw);
    const struct spa_pod *params[2];
    params[0] = spa_pod_builder_add_object(&b, SPA_TYPE_OBJECT_ParamBuffers, SPA_PARAM_Buffers,
        SPA_PARAM_BUFFERS_buffers, SPA_POD_CHOICE_RANGE_Int(4, 2, 8),
        SPA_PARAM_BUFFERS_blocks, SPA_POD_Int(1),
        SPA_PARAM_BUFFERS_size, SPA_POD_Int(size),
        SPA_PARAM_BUFFERS_stride, SPA_POD_Int(stride),
        SPA_PARAM_BUFFERS_dataType, SPA_POD_CHOICE_FLAGS_Int(1 << SPA_DATA_MemFd));
    params[1] = spa_pod_builder_add_object(&b, SPA_TYPE_OBJECT_ParamMeta, SPA_PARAM_Meta,
        SPA_PARAM_META_type, SPA_POD_Id(SPA_META_Header),
        SPA_PARAM_META_size, SPA_POD_Int(sizeof(struct spa_meta_header)));
    pw_stream_update_params(s->stream, params, 2);
}

static void on_add_buffer(void *data, struct pw_buffer *pw) {
    struct share *s = data;
    struct buffer *slot = NULL;
    for (int i = 0; i < MAX_BUFFERS && !slot; i++)
        if (s->buffers[i].id == 0) slot = &s->buffers[i];
    struct spa_data *d = &pw->buffer->datas[0];
    size_t stride = s->cur_width * 4, size = stride * s->cur_height;
    int fd = slot ? memfd_create("tawc-share", MFD_CLOEXEC | MFD_ALLOW_SEALING) : -1;
    if (fd < 0 || !(d->type & (1 << SPA_DATA_MemFd)) || ftruncate(fd, size) < 0) {
        if (fd >= 0) close(fd);
        pw->user_data = NULL;
        pw_stream_set_error(s->stream, -ENOMEM, "no memory for a frame");
        return;
    }
    /* The compositor and the watching app map it: it must never shrink. */
    fcntl(fd, F_ADD_SEALS, F_SEAL_GROW | F_SEAL_SHRINK | F_SEAL_SEAL);
    d->type = SPA_DATA_MemFd;
    d->flags = SPA_DATA_FLAG_READWRITE;
#ifdef SPA_DATA_FLAG_MAPPABLE
    d->flags |= SPA_DATA_FLAG_MAPPABLE;
#endif
    d->fd = fd;
    d->mapoffset = 0;
    d->maxsize = size;
    d->data = NULL;
    *slot = (struct buffer){.id = ++s->next_id, .pw = pw};
    pw->user_data = slot;
    send_msg(s, (struct share_msg){.op = SHARE_BUFFER, .a = slot->id, .b = stride, .c = size,
        .d = s->cur_width, .e = s->cur_height}, fd);
}

static void on_remove_buffer(void *data, struct pw_buffer *pw) {
    struct share *s = data;
    struct buffer *slot = pw->user_data;
    if (!slot) return;
    send_msg(s, (struct share_msg){.op = SHARE_GONE, .a = slot->id}, -1);
    close(pw->buffer->datas[0].fd);
    pw->buffer->datas[0].fd = -1;
    *slot = (struct buffer){0};
    pw->user_data = NULL;
}

static void on_process(void *data) { hand_out(data); }

static const struct pw_stream_events stream_events = {
    PW_VERSION_STREAM_EVENTS,
    .state_changed = on_state_changed,
    .param_changed = on_param_changed,
    .add_buffer = on_add_buffer,
    .remove_buffer = on_remove_buffer,
    .process = on_process,
};

static void on_signal(void *data, int number) { quit(data); }

int main(int argc, char **argv) {
    if (argc != 3) {
        fprintf(stderr, "usage: tawc-share SOCKET TOKEN (started by TAWC)\n");
        return 2;
    }
    setvbuf(stdout, NULL, _IOLBF, 0);
    static struct share s;
    s.sock = connect_to(argv[1], SOCK_SEQPACKET);
    if (s.sock < 0) {
        printf("%s: %s\n", argv[1], strerror(errno));
        return 1;
    }
    pw_init(NULL, NULL);
    s.loop = pw_main_loop_new(NULL);
    if (!s.loop) return 1;
    struct pw_loop *loop = pw_main_loop_get_loop(s.loop);
    pw_loop_add_signal(loop, SIGTERM, on_signal, &s);
    pw_loop_add_signal(loop, SIGINT, on_signal, &s);
    s.stream = pw_stream_new_simple(loop, "tawc-share",
        pw_properties_new(
            PW_KEY_MEDIA_CLASS, "Video/Source",
            PW_KEY_NODE_NAME, "tawc-share",
            PW_KEY_NODE_DESCRIPTION, "Shared window",
            NULL),
        &stream_events, &s);
    if (!s.stream) {
        printf("no PipeWire: %s\n", strerror(errno));
        return 1;
    }
    send_msg(&s, (struct share_msg){.op = SHARE_HELLO, .a = SHARE_MAGIC, .b = SHARE_VERSION,
        .c = (uint32_t)strtoul(argv[2], NULL, 10)}, -1);
    pw_loop_add_io(loop, s.sock, SPA_IO_IN | SPA_IO_HUP | SPA_IO_ERR, false, on_socket, &s);
    pw_main_loop_run(s.loop);
    pw_stream_destroy(s.stream);
    pw_main_loop_destroy(s.loop);
    pw_deinit();
    close(s.sock);
    return 0;
}
