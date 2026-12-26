/*
 * EGL_EXT_buffer_age the way GTK 3 uses it: every picture redraws only the
 * cells that changed since the picture the back buffer holds, and nothing
 * else. Reads the picture back before some swaps and compares it with what
 * it must show. Resizes the window in between, by wl_egl_window_resize():
 * the picture drawn after that must have the new size.
 *
 * Usage: egl-buffer-age [PICTURES] [SEED] [--region | --region-late] [--subsurface]
 *   --region       as Firefox does it, with eglSetDamageRegionKHR()
 *   --region-late  the same, but only for pictures that aren't drawn whole
 *   --subsurface   in a synchronized subsurface whose parent never commits:
 *                  the compositor has to return the buffers it replaces
 *
 * Exit codes:
 *   0 all pictures right (the last line says how many were partial)
 *   1 wayland setup failed
 *   2 EGL setup failed
 *   3 wrong picture
 *   4 the picture after a resize had the old size
 *   5 EGL_EXT_buffer_age is not there
 *   6 stuck (no end within 60 s)
 */

#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include <wayland-client.h>
#include <wayland-egl.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>

#include "xdg-shell-client-protocol.h"

#define COLS 16
#define ROWS 9
#define OLD 4 /* GTK 3 knows the changes of three pictures */

static struct wl_compositor *compositor;
static struct wl_subcompositor *subcompositor;
static struct xdg_wm_base *wm_base;
static int configured;
static int old_width, old_height; /* before the last resize */

static void wm_base_ping(void *d, struct xdg_wm_base *b, uint32_t s)
{ (void)d; xdg_wm_base_pong(b, s); }
static const struct xdg_wm_base_listener wm_base_listener = { .ping = wm_base_ping };

static void registry_global(void *d, struct wl_registry *r, uint32_t id, const char *iface, uint32_t v)
{
    (void)d;
    if (strcmp(iface, "wl_compositor") == 0)
        compositor = wl_registry_bind(r, id, &wl_compositor_interface, v >= 4 ? 4 : v);
    else if (strcmp(iface, "wl_subcompositor") == 0)
        subcompositor = wl_registry_bind(r, id, &wl_subcompositor_interface, 1);
    else if (strcmp(iface, "xdg_wm_base") == 0) {
        wm_base = wl_registry_bind(r, id, &xdg_wm_base_interface, 1);
        xdg_wm_base_add_listener(wm_base, &wm_base_listener, NULL);
    }
}
static void registry_global_remove(void *d, struct wl_registry *r, uint32_t id)
{ (void)d; (void)r; (void)id; }
static const struct wl_registry_listener registry_listener = {
    .global = registry_global, .global_remove = registry_global_remove,
};

static void xsurf_configure(void *d, struct xdg_surface *s, uint32_t serial)
{ (void)d; xdg_surface_ack_configure(s, serial); configured = 1; }
static const struct xdg_surface_listener xsurf_listener = { .configure = xsurf_configure };

static void tl_configure(void *d, struct xdg_toplevel *t, int32_t w, int32_t h, struct wl_array *s)
{ (void)d; (void)t; (void)w; (void)h; (void)s; }
static void tl_close(void *d, struct xdg_toplevel *t) { (void)d; (void)t; }
static const struct xdg_toplevel_listener tl_listener = { .configure = tl_configure, .close = tl_close };

static uint8_t cell[ROWS][COLS];                /* what the window must show */
static uint8_t changed[OLD][ROWS][COLS];        /* [0]: since the last picture, [1]: the one before, ... */
static int width = 640, height = 360;

static void cell_rect(int x, int y, EGLint r[4])
{
    r[0] = x * width / COLS;
    r[1] = height - (y + 1) * height / ROWS;    /* GL counts from below */
    r[2] = (x + 1) * width / COLS - r[0];
    r[3] = height - y * height / ROWS - r[1];
}

static void cell_color(int x, int y, uint8_t c[3])
{ c[0] = cell[y][x]; c[1] = cell[y][x] * 37; c[2] = cell[y][x] * 91; }

static void draw_cell(int x, int y)
{
    EGLint r[4];
    uint8_t c[3];
    cell_rect(x, y, r);
    cell_color(x, y, c);
    glScissor(r[0], r[1], r[2], r[3]);
    glClearColor(c[0] / 255.f, c[1] / 255.f, c[2] / 255.f, 1);
    glClear(GL_COLOR_BUFFER_BIT);
}

/* resized: Adreno reads the first picture of a new size only within the old
 * one, though all of it is drawn. */
static int wrong_cells(int picture, int age, int resized)
{
    int wrong = 0, box[4] = { 1 << 30, 1 << 30, 0, 0 };
    for (int y = 0; y < ROWS; y++)
        for (int x = 0; x < COLS; x++) {
            EGLint r[4];
            uint8_t c[3], p[4];
            cell_rect(x, y, r);
            cell_color(x, y, c);
            if (resized && (r[0] + r[2] > old_width || r[1] + r[3] > old_height)) continue;
            glReadPixels(r[0] + r[2] / 2, r[1] + r[3] / 2, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, p);
            if (abs(p[0] - c[0]) > 1 || abs(p[1] - c[1]) > 1 || abs(p[2] - c[2]) > 1) {
                if (!wrong++)
                    fprintf(stderr, "egl-buffer-age: picture %d (age %d), cell %d,%d: %d,%d,%d instead of %d,%d,%d\n",
                            picture, age, x, y, p[0], p[1], p[2], c[0], c[1], c[2]);
                if (r[0] < box[0]) box[0] = r[0];
                if (r[1] < box[1]) box[1] = r[1];
                if (r[0] + r[2] > box[2]) box[2] = r[0] + r[2];
                if (r[1] + r[3] > box[3]) box[3] = r[1] + r[3];
            }
        }
    if (wrong)
        fprintf(stderr, "egl-buffer-age: picture %d: %d of %d cells wrong, all within x %d-%d, y %d-%d of %dx%d, before the last resize %dx%d\n",
                picture, wrong, ROWS * COLS, box[0], box[2], box[1], box[3], width, height, old_width, old_height);
    return wrong;
}

static void stuck(int sig)
{
    static const char text[] = "egl-buffer-age: STUCK\n";
    (void)sig;
    if (write(2, text, sizeof text - 1)) {}
    _exit(6);
}

static double ms(void)
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1e3 + t.tv_nsec / 1e6;
}

int main(int argc, char **argv)
{
    int pictures = 300, seed = 1, region = 0, late = 0, sub = 0, n = 0;
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--region") == 0) region = 1;
        else if (strcmp(argv[i], "--region-late") == 0) region = late = 1;
        else if (strcmp(argv[i], "--subsurface") == 0) sub = 1;
        else if (n++ == 0) pictures = atoi(argv[i]);
        else seed = atoi(argv[i]);
    }
    srand(seed);
    signal(SIGALRM, stuck);
    alarm(60);

    struct wl_display *wl = wl_display_connect(NULL);
    if (!wl) { fprintf(stderr, "wl_display_connect failed\n"); return 1; }
    struct wl_registry *reg = wl_display_get_registry(wl);
    wl_registry_add_listener(reg, &registry_listener, NULL);
    wl_display_roundtrip(wl);
    if (!compositor || !subcompositor || !wm_base) { fprintf(stderr, "missing globals\n"); return 1; }
    struct wl_surface *surface = wl_compositor_create_surface(compositor);
    struct xdg_surface *xsurf = xdg_wm_base_get_xdg_surface(wm_base, surface);
    xdg_surface_add_listener(xsurf, &xsurf_listener, NULL);
    struct xdg_toplevel *top = xdg_surface_get_toplevel(xsurf);
    xdg_toplevel_add_listener(top, &tl_listener, NULL);
    xdg_toplevel_set_title(top, "egl-buffer-age");
    wl_surface_commit(surface);
    while (!configured)
        if (wl_display_dispatch(wl) < 0) return 1;

    if (sub) {
        struct wl_surface *child = wl_compositor_create_surface(compositor);
        wl_subcompositor_get_subsurface(subcompositor, child, surface);
        surface = child;
    }

    EGLDisplay dpy = eglGetDisplay((EGLNativeDisplayType) wl);
    EGLint major, minor, nconf = 0;
    EGLConfig conf;
    const EGLint attrs[] = { EGL_SURFACE_TYPE, EGL_WINDOW_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE };
    const EGLint ctx_attrs[] = { EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE };
    if (dpy == EGL_NO_DISPLAY || !eglInitialize(dpy, &major, &minor) || !eglBindAPI(EGL_OPENGL_ES_API) ||
        !eglChooseConfig(dpy, attrs, &conf, 1, &nconf) || nconf < 1) { fprintf(stderr, "EGL setup failed 0x%x\n", eglGetError()); return 2; }
    EGLContext ctx = eglCreateContext(dpy, conf, EGL_NO_CONTEXT, ctx_attrs);
    struct wl_egl_window *win = wl_egl_window_create(surface, width, height);
    EGLSurface esurf = eglCreateWindowSurface(dpy, conf, (EGLNativeWindowType) win, NULL);
    if (ctx == EGL_NO_CONTEXT || esurf == EGL_NO_SURFACE || !eglMakeCurrent(dpy, esurf, esurf, ctx)) { fprintf(stderr, "EGL surface failed 0x%x\n", eglGetError()); return 2; }
    if (sub) eglSwapInterval(dpy, 0); /* no frame callbacks without the parent's commit; as GTK 3 */
    const char *ext = eglQueryString(dpy, EGL_EXTENSIONS);
    if (!region && (!ext || !strstr(ext, "EGL_EXT_buffer_age"))) { fprintf(stderr, "egl-buffer-age: no EGL_EXT_buffer_age\n"); return 5; }
    PFNEGLSETDAMAGEREGIONKHRPROC set_region = region ? (PFNEGLSETDAMAGEREGIONKHRPROC) eglGetProcAddress("eglSetDamageRegionKHR") : NULL;
    PFNEGLSWAPBUFFERSWITHDAMAGEEXTPROC swap_damage = (PFNEGLSWAPBUFFERSWITHDAMAGEEXTPROC) eglGetProcAddress("eglSwapBuffersWithDamageEXT");

    glEnable(GL_SCISSOR_TEST);
    memset(changed, 1, sizeof changed);
    for (int y = 0; y < ROWS; y++) for (int x = 0; x < COLS; x++) cell[y][x] = rand();

    int ages[OLD + 1] = { 0 }, resizes = 0, wrong = 0, since_resize = OLD;
    double start = ms();
    for (int p = 0; p < pictures; p++) {
        memmove(changed[1], changed[0], sizeof changed - sizeof changed[0]);
        memset(changed[0], 0, sizeof changed[0]);
        for (int i = rand() % 3; i >= 0; i--) {
            int x = rand() % COLS, y = rand() % ROWS;
            cell[y][x] = rand();
            changed[0][y][x] = 1;
        }
        int resized = p && rand() % 20 == 0;
        if (resized) {
            old_width = width;
            old_height = height;
            width = 320 + rand() % 960;
            height = 180 + rand() % 540;
            wl_egl_window_resize(win, width, height, 0, 0);
            resizes++;
        }

        EGLint age = 0;
        eglQuerySurface(dpy, esurf, EGL_BUFFER_AGE_EXT, &age);
        int whole = age < 1 || age > OLD - 1;
        ages[whole ? 0 : age]++;
        /* A toolkit redraws a resized window as a whole anyway, but the age
         * must say so too. */
        if (resized && !whole) {
            fprintf(stderr, "egl-buffer-age: picture %d: age %d right after a resize\n", p, age);
            wrong++;
        }

        uint8_t todo[ROWS][COLS] = { 0 };
        EGLint rects[ROWS * COLS * 4];
        int nrects = 0;
        for (int y = 0; y < ROWS; y++) for (int x = 0; x < COLS; x++) {
            todo[y][x] = whole;
            for (int a = 0; a < age && !whole; a++) todo[y][x] |= changed[a][y][x];
            if (todo[y][x]) cell_rect(x, y, &rects[4 * nrects++]);
        }
        if (set_region && !(late && whole) && !set_region(dpy, esurf, rects, nrects)) {
            fprintf(stderr, "egl-buffer-age: picture %d: eglSetDamageRegionKHR 0x%x\n", p, eglGetError());
            wrong++;
        }
        for (int y = 0; y < ROWS; y++) for (int x = 0; x < COLS; x++) if (todo[y][x]) draw_cell(x, y);

        /* Not every time: the driver may do more for a picture that is read.
         * The ones after a resize show what the resized one left. */
        since_resize = resized ? 0 : since_resize + 1;
        if ((p % 7 == 0 || since_resize <= OLD) && wrong_cells(p, age, resized)) wrong++;
        if (whole || !swap_damage) eglSwapBuffers(dpy, esurf);
        else swap_damage(dpy, esurf, rects, nrects);

        int w = 0, h = 0;
        wl_egl_window_get_attached_size(win, &w, &h);
        if (w != width || h != height) {
            fprintf(stderr, "egl-buffer-age: picture %d%s is %dx%d in a %dx%d window\n", p, resized ? " (resized)" : "", w, h, width, height);
            if (!wrong) wrong = -1;
        }
        wl_display_dispatch_pending(wl);
        if (rand() % 10 == 0) usleep(rand() % 40000);
    }
    double took = ms() - start;
    fprintf(stderr, "egl-buffer-age: %s, %d pictures in %.0f ms, %d resizes, ages 0: %d, 1: %d, 2: %d, 3: %d\n",
            wrong ? "WRONG" : "OK", pictures, took, resizes, ages[0], ages[1], ages[2], ages[3]);

    eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroySurface(dpy, esurf);
    wl_egl_window_destroy(win);
    eglDestroyContext(dpy, ctx);
    eglTerminate(dpy);
    wl_display_disconnect(wl);
    return wrong < 0 ? 4 : wrong ? 3 : 0;
}
