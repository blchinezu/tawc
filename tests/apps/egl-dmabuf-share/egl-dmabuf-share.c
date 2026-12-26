/*
 * Pictures from one GL context to another by file descriptor, with the calls
 * Firefox makes for WebGL (DMABufSurface.cpp, SharedSurfaceDMABUF.cpp): one
 * thread draws into textures it exported, another one imports each picture,
 * draws it and gives the buffer back a frame later. Every picture has its own
 * colour, and the reader keeps 8 by 8 samples of each to compare: a picture
 * read too early, or drawn over while it is read, shows up as a wrong one.
 *
 * libhybris offers this only to a program with MOZ_DRM_DEVICE set and a
 * library named libxul.so loaded. This program is linked under that name.
 *
 * Usage: egl-dmabuf-share [--size WxH] [--frames N] [--load N] [--copy | --no-fences]
 *   --load       work for the GPU in each pixel (default 40)
 *   --copy       through memory instead, as without DMABUFs, for comparison
 *   --no-fences  without telling when a picture is drawn: wrong ones are
 *                expected if the load is high enough
 *
 * Exit codes:
 *   0 all pictures right
 *   1 EGL or GL setup failed
 *   2 the extensions are there without being asked for, or not when they are
 *   3 export or import failed
 *   4 wrong picture
 *   5 something was left behind
 *   6 stuck (no end within 60 s)
 */

#define _GNU_SOURCE
#include <dirent.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <time.h>
#include <unistd.h>

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>

#define BUFFERS 4
#define CELL 8   /* samples of a picture, per side */
#define CELLS 16 /* pictures in the atlas, per side */

static int width = 2560, height = 1322, frames = 600, load = 40, copy, fences = 1;

static EGLDisplay dpy;
static EGLConfig config;

static PFNEGLCREATEIMAGEKHRPROC create_image;
static PFNEGLDESTROYIMAGEKHRPROC destroy_image;
static PFNGLEGLIMAGETARGETTEXTURE2DOESPROC image_target;
static PFNEGLEXPORTDMABUFIMAGEQUERYMESAPROC export_query;
static PFNEGLEXPORTDMABUFIMAGEMESAPROC export_image;
static PFNEGLCREATESYNCKHRPROC create_sync;
static PFNEGLDESTROYSYNCKHRPROC destroy_sync;
static PFNEGLCLIENTWAITSYNCKHRPROC client_wait_sync;
static PFNEGLDUPNATIVEFENCEFDANDROIDPROC dup_fence;

static void fail(int code, const char *what)
{
    fprintf(stderr, "egl-dmabuf-share: FAILED: %s (EGL 0x%x, GL 0x%x)\n", what, eglGetError(), glGetError());
    _exit(code);
}

static void on_alarm(int sig)
{
    (void)sig;
    static const char msg[] = "egl-dmabuf-share: FAILED: stuck\n";
    ssize_t n = write(2, msg, sizeof(msg) - 1);
    (void)n;
    _exit(6);
}

static double now(void)
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec + t.tv_nsec / 1e9;
}

static double cpu(void)
{
    struct rusage u;
    getrusage(RUSAGE_SELF, &u);
    return u.ru_utime.tv_sec + u.ru_stime.tv_sec + (u.ru_utime.tv_usec + u.ru_stime.tv_usec) / 1e6;
}

static int count_pipes(void)
{
    char path[300], to[64];
    int n = 0;
    DIR *d = opendir("/proc/self/fd");
    struct dirent *e;
    while (d && (e = readdir(d))) {
        snprintf(path, sizeof(path), "/proc/self/fd/%s", e->d_name);
        ssize_t len = readlink(path, to, sizeof(to) - 1);
        n += len > 5 && strncmp(to, "pipe:", 5) == 0;
    }
    if (d) closedir(d);
    return n;
}

/* ---- GL ---- */

struct side {
    EGLContext ctx;
    EGLSurface surface;
    GLuint program;
    GLint colour, work, offset;
};

static const char *VERTEX =
    "#version 300 es\n"
    "out vec2 at;\n"
    "void main() { vec2 p = vec2(gl_VertexID & 1, gl_VertexID >> 1) * 2.0; at = p; gl_Position = vec4(p * 2.0 - 1.0, 0, 1); }\n";
static const char *FILL =
    "#version 300 es\n"
    "precision highp float;\n"
    "in vec2 at; out vec4 o; uniform vec4 colour; uniform int work;\n"
    "void main() { float x = at.x; for (int i = 0; i < work; i++) x = sin(x + float(i));\n"
    "  o = colour + vec4(x > 2.0 ? 1.0 : 0.0); }\n";
static const char *SHOW =
    "#version 300 es\n"
    "precision highp float;\n"
    "in vec2 at; out vec4 o; uniform sampler2D colour; uniform int work;\n"
    "void main() { float x = at.x; for (int i = 0; i < work; i++) x = sin(x + float(i));\n"
    "  o = texture(colour, at) + vec4(x > 2.0 ? 1.0 : 0.0); }\n";

static GLuint shader(GLenum type, const char *source)
{
    GLint ok = 0;
    GLuint s = glCreateShader(type);
    glShaderSource(s, 1, &source, NULL);
    glCompileShader(s);
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) fail(1, "shader");
    return s;
}

static void side_init(struct side *s, const char *fragment)
{
    static const EGLint version[] = { EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE };
    static const EGLint tiny[] = { EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE };
    s->ctx = eglCreateContext(dpy, config, EGL_NO_CONTEXT, version);
    s->surface = eglCreatePbufferSurface(dpy, config, tiny);
    if (!s->ctx || !s->surface || !eglMakeCurrent(dpy, s->surface, s->surface, s->ctx)) fail(1, "context");
    s->program = glCreateProgram();
    glAttachShader(s->program, shader(GL_VERTEX_SHADER, VERTEX));
    glAttachShader(s->program, shader(GL_FRAGMENT_SHADER, fragment));
    glLinkProgram(s->program);
    glUseProgram(s->program);
    s->colour = glGetUniformLocation(s->program, "colour");
    s->work = glGetUniformLocation(s->program, "work");
    glUniform1i(s->work, load);
    if (glGetError()) fail(1, "program");
}

static void side_end(struct side *s)
{
    eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroySurface(dpy, s->surface);
    eglDestroyContext(dpy, s->ctx);
    eglReleaseThread();
}

static GLuint texture_new(void)
{
    GLuint t;
    glGenTextures(1, &t);
    glBindTexture(GL_TEXTURE_2D, t);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    return t;
}

static GLuint target_new(GLuint t)
{
    GLuint f;
    glGenFramebuffers(1, &f);
    glBindFramebuffer(GL_FRAMEBUFFER, f);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t, 0);
    if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) fail(1, "framebuffer");
    return f;
}

static void picture_colour(int frame, uint8_t c[4])
{
    c[0] = 20 + frame * 37 % 200; c[1] = 20 + frame * 59 % 200; c[2] = 20 + frame * 83 % 200; c[3] = 255;
}

/* ---- the picture's way ---- */

struct buffer {
    GLuint texture, target;
    EGLImageKHR image;
    int fd;    /* the exported descriptor */
    int drawn, fence; /* the last picture's; the descriptor can be -1 */
    void *memory;
    int fourcc, stride, offset;
    EGLuint64KHR modifier;
};

/* DMABufSurfaceRGBA::CreateExport() */
static void buffer_new(struct buffer *b)
{
    memset(b, 0, sizeof(*b));
    b->texture = texture_new();
    b->fence = -1;
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);
    if (copy) {
        b->memory = malloc((size_t)width * height * 4);
    } else {
        int planes = 0, fds[4] = { -1, -1, -1, -1 };
        EGLint strides[4], offsets[4];
        b->image = create_image(dpy, eglGetCurrentContext(), EGL_GL_TEXTURE_2D_KHR, (EGLClientBuffer)(uintptr_t)b->texture, NULL);
        if (!b->image) fail(3, "image of the texture");
        if (!export_query(dpy, b->image, &b->fourcc, &planes, &b->modifier) || planes != 1) fail(3, "export query");
        if (!export_image(dpy, b->image, fds, strides, offsets) || fds[0] <= 0) fail(3, "export");
        b->fd = fds[0]; b->stride = strides[0]; b->offset = offsets[0];
        if (b->stride != width * 4) fail(3, "stride");
    }
    b->target = target_new(b->texture);
}

static void buffer_end(struct buffer *b)
{
    glDeleteFramebuffers(1, &b->target);
    glDeleteTextures(1, &b->texture);
    if (b->fence >= 0) close(b->fence);
    if (copy) return; /* the reader may still upload from it */
    destroy_image(dpy, b->image);
    close(b->fd);
}

/* DMABufSurface::FenceWait(), when the buffer comes back */
static void buffer_wait(struct buffer *b)
{
    if (!b->drawn) return;
    const EGLint attribs[] = { EGL_SYNC_NATIVE_FENCE_FD_ANDROID, b->fence, EGL_NONE };
    EGLSyncKHR sync = create_sync(dpy, EGL_SYNC_NATIVE_FENCE_ANDROID, attribs);
    if (!sync) fail(3, "fence from a descriptor");
    client_wait_sync(dpy, sync, 0, EGL_FOREVER_KHR);
    destroy_sync(dpy, sync);
    b->fence = -1;
    b->drawn = 0;
}

/* DMABufSurface::FenceSet(), when the picture is drawn */
static void buffer_set(struct buffer *b)
{
    if (fences) {
        EGLSyncKHR sync = create_sync(dpy, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL);
        if (!sync) fail(3, "fence");
        b->fence = dup_fence(dpy, sync);
        b->drawn = 1;
        destroy_sync(dpy, sync);
        static int said;
        if (b->fence < 0 && !said++) fprintf(stderr, "the driver has no descriptor for the fence\n");
    }
    glFlush();
}

static void picture_draw(struct side *s, struct buffer *b, int frame)
{
    uint8_t c[4];
    picture_colour(frame, c);
    glBindFramebuffer(GL_FRAMEBUFFER, b->target);
    glViewport(0, 0, width, height);
    glUniform4f(s->colour, c[0] / 255.f, c[1] / 255.f, c[2] / 255.f, 1);
    glDrawArrays(GL_TRIANGLES, 0, 3);
    if (copy) glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, b->memory);
    else buffer_set(b);
}

/* DMABufSurfaceRGBA::CreateTexture() */
static GLuint picture_import(int fd, const struct buffer *b, EGLImageKHR *image)
{
    EGLint attribs[20], n = 0;
    attribs[n++] = EGL_WIDTH; attribs[n++] = width;
    attribs[n++] = EGL_HEIGHT; attribs[n++] = height;
    attribs[n++] = EGL_LINUX_DRM_FOURCC_EXT; attribs[n++] = b->fourcc;
    attribs[n++] = EGL_DMA_BUF_PLANE0_FD_EXT; attribs[n++] = fd;
    attribs[n++] = EGL_DMA_BUF_PLANE0_OFFSET_EXT; attribs[n++] = b->offset;
    attribs[n++] = EGL_DMA_BUF_PLANE0_PITCH_EXT; attribs[n++] = b->stride;
    if (b->modifier != 0x00ffffffffffffffULL) {
        attribs[n++] = EGL_DMA_BUF_PLANE0_MODIFIER_LO_EXT; attribs[n++] = (EGLint)(b->modifier & 0xffffffff);
        attribs[n++] = EGL_DMA_BUF_PLANE0_MODIFIER_HI_EXT; attribs[n++] = (EGLint)(b->modifier >> 32);
    }
    attribs[n] = EGL_NONE;
    *image = create_image(dpy, EGL_NO_CONTEXT, EGL_LINUX_DMA_BUF_EXT, NULL, attribs);
    if (!*image) return 0;
    GLuint t = texture_new();
    image_target(GL_TEXTURE_2D, *image);
    return t;
}

/* ---- the two threads ---- */

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t changed = PTHREAD_COND_INITIALIZER;
static struct buffer buffers[BUFFERS];
/* Of each buffer: free, or the number of the picture in it. */
static int holds[BUFFERS], copies[BUFFERS];

static void *writer(void *unused)
{
    struct side s;
    (void)unused;
    side_init(&s, FILL);
    for (int i = 0; i < BUFFERS; i++) buffer_new(&buffers[i]);
    for (int f = 0; f < frames; f++) {
        int i;
        pthread_mutex_lock(&lock);
        for (;;) {
            for (i = 0; i < BUFFERS && holds[i] >= 0; i++) {}
            if (i < BUFFERS) break;
            pthread_cond_wait(&changed, &lock);
        }
        pthread_mutex_unlock(&lock);
        if (!copy) buffer_wait(&buffers[i]);
        picture_draw(&s, &buffers[i], f);
        pthread_mutex_lock(&lock);
        copies[i] = copy ? -1 : dup(buffers[i].fd);
        holds[i] = f;
        pthread_cond_broadcast(&changed);
        pthread_mutex_unlock(&lock);
    }
    /* The reader has all it needs before its last pictures are gone here. */
    for (int i = 0; i < BUFFERS; i++) buffer_end(&buffers[i]);
    if (glGetError()) fail(3, "GL error of the writer");
    side_end(&s);
    return NULL;
}

struct shown { int buffer; GLuint texture; EGLImageKHR image; };

static int wrong, checked;

static void atlas_check(int first, int count)
{
    static uint8_t got[CELL * CELLS * CELL * CELLS * 4];
    glReadPixels(0, 0, CELL * CELLS, CELL * CELLS, GL_RGBA, GL_UNSIGNED_BYTE, got);
    for (int k = 0; k < count; k++) {
        uint8_t want[4];
        int x0 = k % CELLS * CELL, y0 = k / CELLS * CELL, bad = 0;
        picture_colour(first + k, want);
        for (int p = 0; p < CELL * CELL; p++) {
            const uint8_t *g = got + ((y0 + p / CELL) * CELL * CELLS + x0 + p % CELL) * 4;
            int off = 0;
            for (int c = 0; c < 4; c++) off |= abs(g[c] - want[c]) > 1;
            if (off && !bad++ && wrong < 5)
                fprintf(stderr, "picture %d: %d %d %d %d instead of %d %d %d %d at sample %d\n", first + k,
                        g[0], g[1], g[2], g[3], want[0], want[1], want[2], want[3], p);
        }
        wrong += bad > 0;
        checked++;
    }
}

static void *reader(void *unused)
{
    struct side s;
    struct shown on_screen = { -1, 0, NULL }, before = { -1, 0, NULL };
    (void)unused;
    side_init(&s, SHOW);
    GLuint t = texture_new();
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);
    GLuint screen = target_new(t);
    t = texture_new();
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, CELL * CELLS, CELL * CELLS, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);
    GLuint atlas = target_new(t);
    glUniform1i(s.colour, 0);

    for (int f = 0; f < frames; f++) {
        struct shown next = { -1, 0, NULL };
        int fd;
        pthread_mutex_lock(&lock);
        for (;;) {
            for (int i = 0; i < BUFFERS; i++) if (holds[i] == f) next.buffer = i;
            if (next.buffer >= 0) break;
            pthread_cond_wait(&changed, &lock);
        }
        fd = copies[next.buffer];
        pthread_mutex_unlock(&lock);

        if (copy) {
            next.texture = texture_new();
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE, buffers[next.buffer].memory);
        } else {
            next.texture = picture_import(fd, &buffers[next.buffer], &next.image);
            if (!next.texture) fail(3, "import");
            close(fd);
        }
        glBindFramebuffer(GL_FRAMEBUFFER, screen);
        glViewport(0, 0, width, height);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        int k = f % (CELLS * CELLS);
        glBindFramebuffer(GL_FRAMEBUFFER, atlas);
        glViewport(k % CELLS * CELL, k / CELLS * CELL, CELL, CELL);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        eglSwapBuffers(dpy, s.surface);
        glFlush(); /* a window's swap does that, a pbuffer's may not */

        if (before.buffer >= 0) {
            glDeleteTextures(1, &before.texture);
            if (before.image) destroy_image(dpy, before.image);
            pthread_mutex_lock(&lock);
            holds[before.buffer] = -1;
            pthread_cond_broadcast(&changed);
            pthread_mutex_unlock(&lock);
        }
        before = on_screen;
        on_screen = next;
        if (k == CELLS * CELLS - 1 || f == frames - 1) atlas_check(f - k, k + 1);
    }
    struct shown rest[] = { before, on_screen };
    for (int i = 0; i < 2; i++) {
        if (rest[i].buffer < 0) continue;
        glDeleteTextures(1, &rest[i].texture);
        if (rest[i].image) destroy_image(dpy, rest[i].image);
    }
    if (glGetError()) fail(3, "GL error of the reader");
    side_end(&s);
    return NULL;
}

/* ---- */

static int has_extensions(void)
{
    const char *e = eglQueryString(dpy, EGL_EXTENSIONS);
    int n = !!strstr(e, "EGL_EXT_image_dma_buf_import ") + !!strstr(e, "EGL_EXT_image_dma_buf_import_modifiers")
        + !!strstr(e, "EGL_MESA_image_dma_buf_export") + !!eglGetProcAddress("eglExportDMABUFImageMESA");
    return n == 4 ? 1 : n ? -1 : 0;
}

/* A last picture of a canvas that is gone, and a descriptor that isn't one of
 * ours. Then nothing may be left. */
static void loose_ends(void)
{
    struct side w, r;
    struct buffer b;
    EGLImageKHR image;
    uint8_t got[4], want[4];
    int fd, ends[2], pipes = count_pipes();

    side_init(&w, FILL);
    buffer_new(&b);
    picture_draw(&w, &b, 5);
    fd = dup(b.fd);
    buffer_end(&b);
    side_end(&w);

    side_init(&r, SHOW);
    if (pipe(ends) != 0) fail(1, "pipe");
    if (picture_import(ends[1], &b, &image)) fail(3, "imported a stranger");
    eglGetError();
    close(ends[0]); close(ends[1]);
    GLuint t = picture_import(fd, &b, &image);
    if (!t) fail(3, "import after the exporter is gone");
    target_new(t);
    glReadPixels(width / 2, height / 2, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, got);
    picture_colour(5, want);
    for (int c = 0; c < 4; c++) if (abs(got[c] - want[c]) > 1) fail(4, "last picture");
    glDeleteTextures(1, &t);
    destroy_image(dpy, image);
    close(fd);
    eglSwapBuffers(dpy, r.surface);
    side_end(&r);
    if (count_pipes() > pipes) fail(5, "pipes left");
}

int main(int argc, char **argv)
{
    static const EGLint attribs[] = {
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE,
    };
    EGLint n = 0;

    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "--size") && i + 1 < argc) sscanf(argv[++i], "%dx%d", &width, &height);
        else if (!strcmp(argv[i], "--frames") && i + 1 < argc) frames = atoi(argv[++i]);
        else if (!strcmp(argv[i], "--load") && i + 1 < argc) load = atoi(argv[++i]);
        else if (!strcmp(argv[i], "--copy")) copy = 1;
        else if (!strcmp(argv[i], "--no-fences")) fences = 0;
        else { fprintf(stderr, "unknown argument %s\n", argv[i]); return 1; }
    }
    signal(SIGALRM, on_alarm);
    alarm(60);

    unsetenv("MOZ_DRM_DEVICE");
    dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (!eglInitialize(dpy, NULL, NULL) || !eglBindAPI(EGL_OPENGL_ES_API)) fail(1, "display");
    if (!eglChooseConfig(dpy, attribs, &config, 1, &n) || n < 1) fail(1, "config");
    if (has_extensions() != 0) fail(2, "extensions without MOZ_DRM_DEVICE");
    setenv("MOZ_DRM_DEVICE", "/proc/self/comm", 1);
    if (has_extensions() != 1) fail(2, "no extensions with MOZ_DRM_DEVICE");

    create_image = (PFNEGLCREATEIMAGEKHRPROC)eglGetProcAddress("eglCreateImageKHR");
    destroy_image = (PFNEGLDESTROYIMAGEKHRPROC)eglGetProcAddress("eglDestroyImageKHR");
    image_target = (PFNGLEGLIMAGETARGETTEXTURE2DOESPROC)eglGetProcAddress("glEGLImageTargetTexture2DOES");
    export_query = (PFNEGLEXPORTDMABUFIMAGEQUERYMESAPROC)eglGetProcAddress("eglExportDMABUFImageQueryMESA");
    export_image = (PFNEGLEXPORTDMABUFIMAGEMESAPROC)eglGetProcAddress("eglExportDMABUFImageMESA");
    create_sync = (PFNEGLCREATESYNCKHRPROC)eglGetProcAddress("eglCreateSyncKHR");
    destroy_sync = (PFNEGLDESTROYSYNCKHRPROC)eglGetProcAddress("eglDestroySyncKHR");
    client_wait_sync = (PFNEGLCLIENTWAITSYNCKHRPROC)eglGetProcAddress("eglClientWaitSyncKHR");
    dup_fence = (PFNEGLDUPNATIVEFENCEFDANDROIDPROC)eglGetProcAddress("eglDupNativeFenceFDANDROID");
    if (!create_image || !destroy_image || !image_target || !create_sync || !destroy_sync || !client_wait_sync || !dup_fence)
        fail(1, "functions");

    if (!copy) loose_ends();

    int pipes = count_pipes();
    double t = now(), c = cpu();
    pthread_t w, r;
    for (int i = 0; i < BUFFERS; i++) holds[i] = -1;
    pthread_create(&w, NULL, writer, NULL);
    pthread_create(&r, NULL, reader, NULL);
    pthread_join(w, NULL);
    pthread_join(r, NULL);
    t = now() - t; c = cpu() - c;
    for (int i = 0; i < BUFFERS; i++) free(buffers[i].memory);
    fprintf(stderr, "%s, %dx%d, load %d: %d pictures, %d wrong, %.1f per second, %.2f ms of CPU each\n",
            copy ? "through memory" : fences ? "shared" : "shared without fences",
            width, height, load, checked, wrong, checked / t, c * 1000 / checked);
    if (wrong) fail(4, "wrong pictures");
    if (!copy) loose_ends();
    if (count_pipes() > pipes) fail(5, "pipes left");
    eglTerminate(dpy);
    fprintf(stderr, "egl-dmabuf-share: OK\n");
    return 0;
}
