/*
 * x11-debug-app: small Xlib probe for TAWC's XWayland and IBus tests.
 *
 * Commands:
 *   paste-loop    Re-read CLIPBOARD every 250ms, reporting each attempt
 *   copy <text>   Own CLIPBOARD and serve text until killed
 *   window        Keep the window up until killed
 *   keys          Report the keys typed into the window
 *   ibus <kind>   A text field that talks IBus as Qt does: `field`, or
 *                 `password`, which Qt keeps from IBus
 */

#include <X11/Xatom.h>
#include <X11/Xlib.h>
#include <X11/Xutil.h>
#include <dbus/dbus.h>
#include <errno.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#define WIN_W 640
#define WIN_H 240

static int running = 1;

struct atoms {
    Atom clipboard;
    Atom targets;
    Atom utf8_string;
    Atom string;
    Atom text_plain;
    Atom text_plain_utf8;
    Atom tawc_clipboard;
};

struct x11_app {
    Display *dpy;
    Window win;
    struct atoms atoms;
    const char *command;
};

struct command {
    const char *name;
    const char *usage;
    int (*run)(struct x11_app *app, int argc, char **argv);
};

static char *join_args(int argc, char **argv);
static void draw_window(struct x11_app *app);

static void fatal(const char *fmt, ...)
{
    va_list ap;

    fputs("x11-debug-app: fatal: ", stderr);
    va_start(ap, fmt);
    vfprintf(stderr, fmt, ap);
    va_end(ap);
    fputc('\n', stderr);
    fflush(stderr);
    exit(1);
}

static void debug_emit(const char *tag, const char *value)
{
    if (!value || !value[0]) {
        printf("TAWC_DEBUG:%s\n", tag);
        fflush(stdout);
        return;
    }

    printf("TAWC_DEBUG:%s:", tag);
    for (const char *p = value; *p; p++) {
        switch (*p) {
        case '\n': fputs("\\n", stdout); break;
        case '\r': fputs("\\r", stdout); break;
        case '\\': fputs("\\\\", stdout); break;
        default: fputc(*p, stdout); break;
        }
    }
    fputc('\n', stdout);
    fflush(stdout);
}

static unsigned long named_pixel(Display *dpy, int screen, const char *name,
                                 unsigned long fallback)
{
    XColor color;
    XColor exact;
    if (XAllocNamedColor(dpy, DefaultColormap(dpy, screen), name, &color,
                         &exact)) {
        return color.pixel;
    }
    return fallback;
}

static void on_signal(int sig)
{
    (void)sig;
    running = 0;
}

static Atom atom(Display *dpy, const char *name)
{
    Atom value = XInternAtom(dpy, name, False);
    if (value == None)
        fatal("missing atom %s", name);
    return value;
}

static struct atoms intern_atoms(Display *dpy)
{
    return (struct atoms) {
        .clipboard = atom(dpy, "CLIPBOARD"),
        .targets = atom(dpy, "TARGETS"),
        .utf8_string = atom(dpy, "UTF8_STRING"),
        .string = XA_STRING,
        .text_plain = atom(dpy, "text/plain"),
        .text_plain_utf8 = atom(dpy, "text/plain;charset=utf-8"),
        .tawc_clipboard = atom(dpy, "_TAWC_CLIPBOARD_TEXT"),
    };
}

static int wait_x_event(Display *dpy, XEvent *ev, int timeout_ms)
{
    int fd = ConnectionNumber(dpy);
    struct timespec start;
    clock_gettime(CLOCK_MONOTONIC, &start);

    for (;;) {
        while (XPending(dpy) > 0) {
            XNextEvent(dpy, ev);
            return 1;
        }

        struct timespec now;
        clock_gettime(CLOCK_MONOTONIC, &now);
        int elapsed = (int)((now.tv_sec - start.tv_sec) * 1000 +
                            (now.tv_nsec - start.tv_nsec) / 1000000);
        int remaining = timeout_ms - elapsed;
        if (remaining <= 0)
            return 0;

        struct pollfd pfd = {
            .fd = fd,
            .events = POLLIN,
        };
        int pr = poll(&pfd, 1, remaining);
        if (pr < 0 && errno != EINTR)
            fatal("poll X connection failed: %s", strerror(errno));
    }
}

static void pump_x_events(struct x11_app *app, int duration_ms)
{
    struct timespec start;
    clock_gettime(CLOCK_MONOTONIC, &start);

    for (;;) {
        struct timespec now;
        clock_gettime(CLOCK_MONOTONIC, &now);
        int elapsed = (int)((now.tv_sec - start.tv_sec) * 1000 +
                            (now.tv_nsec - start.tv_nsec) / 1000000);
        int remaining = duration_ms - elapsed;
        if (remaining <= 0)
            return;

        XEvent ev;
        if (!wait_x_event(app->dpy, &ev, remaining))
            return;
        if (ev.type == Expose && ev.xexpose.window == app->win)
            draw_window(app);
    }
}

static void draw_window(struct x11_app *app)
{
    Display *dpy = app->dpy;
    Window win = app->win;
    int screen = DefaultScreen(dpy);
    XWindowAttributes attrs;
    int width = WIN_W;
    int height = WIN_H;
    unsigned long bg = named_pixel(dpy, screen, "#17352f",
                                   BlackPixel(dpy, screen));
    unsigned long accent = named_pixel(dpy, screen, "#f0b84d",
                                       WhitePixel(dpy, screen));
    unsigned long white = WhitePixel(dpy, screen);
    GC gc = XCreateGC(dpy, win, 0, NULL);
    if (!gc)
        fatal("XCreateGC failed");
    if (XGetWindowAttributes(dpy, win, &attrs)) {
        width = attrs.width > 0 ? attrs.width : width;
        height = attrs.height > 0 ? attrs.height : height;
    }

    XSetForeground(dpy, gc, bg);
    XFillRectangle(dpy, win, gc, 0, 0, width, height);
    XSetForeground(dpy, gc, accent);
    XFillRectangle(dpy, win, gc, 0, 0, 14, height);
    XDrawRectangle(dpy, win, gc, 8, 8, width - 17, height - 17);
    XSetForeground(dpy, gc, white);
    XDrawString(dpy, win, gc, 40, 58, "x11-debug-app",
                (int)strlen("x11-debug-app"));
    XDrawString(dpy, win, gc, 40, 92, app->command,
                (int)strlen(app->command));
    XFreeGC(dpy, gc);
    XFlush(dpy);
}

static void create_window(struct x11_app *app)
{
    Display *dpy = app->dpy;
    int screen = DefaultScreen(dpy);
    Window root = RootWindow(dpy, screen);
    Window win = XCreateSimpleWindow(dpy, root, 0, 0, WIN_W, WIN_H, 0,
                                     BlackPixel(dpy, screen),
                                     WhitePixel(dpy, screen));
    app->win = win;
    XStoreName(dpy, win, "x11-debug-app");
    XClassHint class_hint = {
        .res_name = "x11-debug-app",
        .res_class = "TawcX11Debug",
    };
    XSetClassHint(dpy, win, &class_hint);
    XSizeHints hints = {
        .flags = PSize,
        .width = WIN_W,
        .height = WIN_H,
    };
    XSetWMNormalHints(dpy, win, &hints);
    long pid = (long)getpid();
    XChangeProperty(dpy, win, atom(dpy, "_NET_WM_PID"), XA_CARDINAL, 32,
                    PropModeReplace, (unsigned char *)&pid, 1);
    XResizeWindow(dpy, win, WIN_W, WIN_H);
    XSelectInput(dpy, win, StructureNotifyMask | PropertyChangeMask |
                           ExposureMask);
    XMapWindow(dpy, win);
    XFlush(dpy);

    for (;;) {
        XEvent ev;
        if (!wait_x_event(dpy, &ev, 10000))
            fatal("timed out waiting for MapNotify");
        if (ev.type == Expose && ev.xexpose.window == win)
            draw_window(app);
        if (ev.type == MapNotify && ev.xmap.window == win)
            break;
    }

    draw_window(app);
    debug_emit("READY", NULL);
}

static int is_text_target(const struct atoms *atoms, Atom target)
{
    return target == atoms->utf8_string ||
           target == atoms->string ||
           target == atoms->text_plain ||
           target == atoms->text_plain_utf8;
}

/* One CLIPBOARD -> UTF8_STRING conversion. Returns the text (caller
 * frees) or NULL when the selection owner refused the request, which is
 * how the compositor answers a client that doesn't hold focus. */
static char *convert_clipboard(struct x11_app *app)
{
    Display *dpy = app->dpy;
    Window win = app->win;
    const struct atoms *atoms = &app->atoms;
    XEvent ev;
    Atom actual_type = None;
    int actual_format = 0;
    unsigned long nitems = 0;
    unsigned long bytes_after = 0;
    unsigned char *data = NULL;

    XConvertSelection(dpy, atoms->clipboard, atoms->utf8_string,
                      atoms->tawc_clipboard, win, CurrentTime);
    XFlush(dpy);

    for (;;) {
        if (!wait_x_event(dpy, &ev, 10000))
            fatal("timed out waiting for SelectionNotify");
        if (ev.type == Expose && ev.xexpose.window == win)
            draw_window(app);
        else if (ev.type == SelectionNotify)
            break;
    }

    if (ev.xselection.property == None)
        return NULL;

    if (XGetWindowProperty(dpy, win, atoms->tawc_clipboard, 0, 1024 * 1024,
                           True, AnyPropertyType, &actual_type,
                           &actual_format, &nitems, &bytes_after,
                           &data) != Success) {
        fatal("XGetWindowProperty failed");
    }
    if (actual_format != 8 || !data)
        fatal("clipboard property had unexpected format %d", actual_format);
    if (bytes_after != 0)
        fatal("clipboard property exceeded test buffer");

    char *text = calloc(nitems + 1, 1);
    if (!text)
        fatal("calloc failed");
    memcpy(text, data, nitems);
    XFree(data);
    return text;
}

/* Poll CLIPBOARD until killed, reporting every attempt as
 * `CLIPBOARD_TRY:ok=<text>` or `CLIPBOARD_TRY:denied`. Lets a test watch
 * one client's access change as focus moves to and from another. */
static int cmd_paste_loop(struct x11_app *app, int argc, char **argv)
{
    (void)argv;
    if (argc != 0)
        fatal("paste-loop takes no arguments");

    while (running) {
        char *text = convert_clipboard(app);
        if (text) {
            char *line = calloc(strlen(text) + sizeof("ok="), 1);
            if (!line)
                fatal("calloc failed");
            strcpy(line, "ok=");
            strcat(line, text);
            debug_emit("CLIPBOARD_TRY", line);
            free(line);
            free(text);
        } else {
            debug_emit("CLIPBOARD_TRY", "denied");
        }
        pump_x_events(app, 250);
    }
    return 0;
}

static void handle_selection_request(Display *dpy, const struct atoms *atoms,
                                     const XSelectionRequestEvent *req,
                                     const char *text)
{
    XSelectionEvent reply = {
        .type = SelectionNotify,
        .display = req->display,
        .requestor = req->requestor,
        .selection = req->selection,
        .target = req->target,
        .property = None,
        .time = req->time,
    };
    Atom property = req->property == None ? req->target : req->property;

    if (req->target == atoms->targets) {
        Atom supported[] = {
            atoms->targets,
            atoms->utf8_string,
            atoms->string,
            atoms->text_plain,
            atoms->text_plain_utf8,
        };
        XChangeProperty(dpy, req->requestor, property, XA_ATOM, 32,
                        PropModeReplace, (unsigned char *)supported,
                        (int)(sizeof(supported) / sizeof(supported[0])));
        reply.property = property;
    } else if (is_text_target(atoms, req->target)) {
        XChangeProperty(dpy, req->requestor, property, req->target, 8,
                        PropModeReplace, (const unsigned char *)text,
                        (int)strlen(text));
        reply.property = property;
        char *name = XGetAtomName(dpy, req->target);
        debug_emit("CLIPBOARD_SEND", name ? name : "");
        if (name)
            XFree(name);
    }

    XSendEvent(dpy, req->requestor, False, 0, (XEvent *)&reply);
    XFlush(dpy);
}

static int cmd_copy(struct x11_app *app, int argc, char **argv)
{
    if (argc < 1)
        fatal("copy requires text");
    Display *dpy = app->dpy;
    Window win = app->win;
    const struct atoms *atoms = &app->atoms;
    char *text = join_args(argc, argv);

    XSetSelectionOwner(dpy, atoms->clipboard, win, CurrentTime);
    XFlush(dpy);
    if (XGetSelectionOwner(dpy, atoms->clipboard) != win)
        fatal("failed to own CLIPBOARD");

    debug_emit("CLIPBOARD_SET", text);
    while (running) {
        XEvent ev;
        if (!wait_x_event(dpy, &ev, 250))
            continue;
        if (ev.type == Expose && ev.xexpose.window == win)
            draw_window(app);
        else if (ev.type == SelectionRequest)
            handle_selection_request(dpy, atoms, &ev.xselectionrequest, text);
        else if (ev.type == SelectionClear)
            running = 0;
    }
    free(text);
    return 0;
}

static int cmd_window(struct x11_app *app, int argc, char **argv)
{
    (void)argv;
    if (argc != 0)
        fatal("window takes no arguments");

    while (running)
        pump_x_events(app, 250);
    return 0;
}

static char *join_args(int argc, char **argv)
{
    size_t len = 0;
    for (int i = 0; i < argc; i++)
        len += strlen(argv[i]) + 1;

    char *text = calloc(len + 1, 1);
    if (!text)
        fatal("calloc failed");
    for (int i = 0; i < argc; i++) {
        if (i > 0)
            strcat(text, " ");
        strcat(text, argv[i]);
    }
    return text;
}

/* ---- Keys and IBus -------------------------------------------------- */

enum {
    IBUS_CAP_PREEDIT_TEXT = 1 << 0,
    IBUS_CAP_FOCUS = 1 << 3,
};

/* `keys` and `ibus` modes. An IBus client the way Qt's plugin is one:
 * one context, FocusIn / FocusOut with the text field, every key offered
 * to IBus first and handled when the answer comes. */
struct typing {
    struct x11_app *app;
    DBusConnection *bus; /* NULL: no IBus */
    char *context;
    int field;       /* the window is a text field (not a password one) */
    int in_field;    /* FocusIn was sent, FocusOut wasn't */
    Window second;   /* window without a text field, 0 until F2 */
};

struct offered_key {
    struct typing *typing;
    char *name;
};

static void focus_context(struct typing *t, int focused);

static Window open_second_window(struct x11_app *app)
{
    Display *dpy = app->dpy;
    int screen = DefaultScreen(dpy);
    Window win = XCreateSimpleWindow(dpy, RootWindow(dpy, screen), 0, 0, WIN_W,
                                     WIN_H, 0, BlackPixel(dpy, screen),
                                     WhitePixel(dpy, screen));
    XStoreName(dpy, win, "x11-debug-app second");
    long pid = (long)getpid();
    XChangeProperty(dpy, win, atom(dpy, "_NET_WM_PID"), XA_CARDINAL, 32,
                    PropModeReplace, (unsigned char *)&pid, 1);
    XSelectInput(dpy, win, ExposureMask | KeyPressMask | FocusChangeMask);
    XMapWindow(dpy, win);
    XFlush(dpy);
    return win;
}

/* The program gets a key: F2 opens a second window that has no text
 * field, F3 puts the focus in a text field again. */
static void key_arrived(struct typing *t, const char *name)
{
    debug_emit("KEY", name);
    if (strcmp(name, "F2") == 0 && !t->second)
        t->second = open_second_window(t->app);
    else if (strcmp(name, "F3") == 0 && t->bus)
        focus_context(t, 1);
}

static void check_reply(DBusMessage *reply, const char *what)
{
    if (dbus_message_get_type(reply) == DBUS_MESSAGE_TYPE_ERROR)
        fatal("%s: %s", what, dbus_message_get_error_name(reply));
}

static DBusMessage *context_call(struct typing *t, const char *method)
{
    DBusMessage *msg = dbus_message_new_method_call(
        "org.freedesktop.portal.IBus", t->context,
        "org.freedesktop.IBus.InputContext", method);
    if (!msg)
        fatal("out of memory");
    return msg;
}

static void focus_context(struct typing *t, int focused)
{
    DBusMessage *msg = context_call(t, focused ? "FocusIn" : "FocusOut");
    dbus_message_set_no_reply(msg, TRUE);
    dbus_connection_send(t->bus, msg, NULL);
    dbus_connection_flush(t->bus);
    dbus_message_unref(msg);
    t->in_field = focused;
    debug_emit(focused ? "FOCUS_IN" : "FOCUS_OUT", NULL);
}

static void on_key_answer(DBusPendingCall *call, void *data)
{
    struct offered_key *key = data;
    DBusMessage *reply = dbus_pending_call_steal_reply(call);
    dbus_bool_t handled = TRUE;

    check_reply(reply, "ProcessKeyEvent");
    if (!dbus_message_get_args(reply, NULL, DBUS_TYPE_BOOLEAN, &handled,
                               DBUS_TYPE_INVALID))
        fatal("ProcessKeyEvent answered something else");
    dbus_message_unref(reply);
    if (!handled)
        key_arrived(key->typing, key->name);
}

static void free_offered_key(void *data)
{
    struct offered_key *key = data;
    free(key->name);
    free(key);
}

static void on_key_press(struct typing *t, XKeyEvent *ev)
{
    char text[32];
    KeySym sym = NoSymbol;

    XLookupString(ev, text, sizeof(text), &sym, NULL);
    const char *name = XKeysymToString(sym);
    if (!name || IsModifierKey(sym))
        return;
    if (!t->in_field) {
        key_arrived(t, name);
        return;
    }

    dbus_uint32_t keyval = (dbus_uint32_t)sym;
    dbus_uint32_t code = ev->keycode - 8;
    dbus_uint32_t state = ev->state;
    DBusMessage *msg = context_call(t, "ProcessKeyEvent");
    DBusPendingCall *call = NULL;
    struct offered_key *key = calloc(1, sizeof(*key));
    if (!key || !(key->name = strdup(name)))
        fatal("out of memory");
    key->typing = t;
    if (!dbus_message_append_args(msg, DBUS_TYPE_UINT32, &keyval,
                                  DBUS_TYPE_UINT32, &code, DBUS_TYPE_UINT32,
                                  &state, DBUS_TYPE_INVALID) ||
        !dbus_connection_send_with_reply(t->bus, msg, &call, 10000) || !call ||
        !dbus_pending_call_set_notify(call, on_key_answer, key,
                                      free_offered_key))
        fatal("ProcessKeyEvent: not sent");
    dbus_connection_flush(t->bus);
    dbus_pending_call_unref(call);
    dbus_message_unref(msg);
}

/* The text of an IBusText: `(sa{sv}sv)` in a variant. */
static const char *ibus_text(DBusMessageIter *args)
{
    DBusMessageIter variant, fields;
    const char *text = NULL;

    if (dbus_message_iter_get_arg_type(args) != DBUS_TYPE_VARIANT)
        return NULL;
    dbus_message_iter_recurse(args, &variant);
    if (dbus_message_iter_get_arg_type(&variant) != DBUS_TYPE_STRUCT)
        return NULL;
    dbus_message_iter_recurse(&variant, &fields);
    if (!dbus_message_iter_next(&fields) || !dbus_message_iter_next(&fields) ||
        dbus_message_iter_get_arg_type(&fields) != DBUS_TYPE_STRING)
        return NULL;
    dbus_message_iter_get_basic(&fields, &text);
    return text;
}

static DBusHandlerResult on_bus_message(DBusConnection *bus, DBusMessage *msg,
                                        void *data)
{
    struct typing *t = data;
    const char *iface = "org.freedesktop.IBus.InputContext";
    DBusMessageIter args;

    (void)bus;
    if (dbus_message_is_signal(msg, DBUS_INTERFACE_LOCAL, "Disconnected"))
        fatal("the session bus is gone");
    if (!dbus_message_has_path(msg, t->context ? t->context : ""))
        return DBUS_HANDLER_RESULT_NOT_YET_HANDLED;

    if (dbus_message_is_signal(msg, iface, "CommitText")) {
        dbus_message_iter_init(msg, &args);
        const char *text = ibus_text(&args);
        if (!text)
            fatal("CommitText without a text");
        debug_emit("COMMIT", text);
    } else if (dbus_message_is_signal(msg, iface, "UpdatePreeditText")) {
        dbus_uint32_t cursor = 0;
        dbus_bool_t visible = FALSE;
        dbus_message_iter_init(msg, &args);
        const char *text = ibus_text(&args);
        if (!text || !dbus_message_iter_next(&args))
            fatal("UpdatePreeditText without a text");
        dbus_message_iter_get_basic(&args, &cursor);
        dbus_message_iter_next(&args);
        dbus_message_iter_get_basic(&args, &visible);
        debug_emit("PREEDIT", visible ? text : "");
        char buf[32];
        snprintf(buf, sizeof(buf), "%u", cursor);
        debug_emit("PREEDIT_CURSOR", buf);
    } else if (dbus_message_is_signal(msg, iface, "DeleteSurroundingText")) {
        dbus_int32_t offset = 0;
        dbus_uint32_t count = 0;
        char buf[64];
        dbus_message_get_args(msg, NULL, DBUS_TYPE_INT32, &offset,
                              DBUS_TYPE_UINT32, &count, DBUS_TYPE_INVALID);
        snprintf(buf, sizeof(buf), "%d,%u", offset, count);
        debug_emit("DELETE_SURROUNDING", buf);
    } else {
        return DBUS_HANDLER_RESULT_NOT_YET_HANDLED;
    }
    return DBUS_HANDLER_RESULT_HANDLED;
}

static void connect_ibus(struct typing *t)
{
    DBusError err;
    DBusMessage *msg, *reply;
    const char *name = "x11-debug-app";
    const char *path = NULL;
    dbus_uint32_t caps = IBUS_CAP_PREEDIT_TEXT | IBUS_CAP_FOCUS;

    dbus_error_init(&err);
    t->bus = dbus_bus_get(DBUS_BUS_SESSION, &err);
    if (!t->bus)
        fatal("no session bus: %s", err.message);
    dbus_connection_set_exit_on_disconnect(t->bus, FALSE);
    if (!dbus_connection_add_filter(t->bus, on_bus_message, t, NULL))
        fatal("out of memory");

    msg = dbus_message_new_method_call(
        "org.freedesktop.portal.IBus", "/org/freedesktop/IBus",
        "org.freedesktop.IBus.Portal", "CreateInputContext");
    dbus_message_append_args(msg, DBUS_TYPE_STRING, &name, DBUS_TYPE_INVALID);
    reply = dbus_connection_send_with_reply_and_block(t->bus, msg, 10000, &err);
    if (!reply)
        fatal("CreateInputContext: %s", err.message);
    if (!dbus_message_get_args(reply, &err, DBUS_TYPE_OBJECT_PATH, &path,
                               DBUS_TYPE_INVALID))
        fatal("CreateInputContext: %s", err.message);
    t->context = strdup(path);
    dbus_message_unref(reply);
    dbus_message_unref(msg);

    msg = context_call(t, "SetCapabilities");
    dbus_message_append_args(msg, DBUS_TYPE_UINT32, &caps, DBUS_TYPE_INVALID);
    reply = dbus_connection_send_with_reply_and_block(t->bus, msg, 10000, &err);
    if (!reply)
        fatal("SetCapabilities: %s", err.message);
    dbus_message_unref(reply);
    dbus_message_unref(msg);
}

static void on_window_focus(struct typing *t, Window win, int focused)
{
    if (win == t->second) {
        debug_emit(focused ? "SECOND_FOCUSED" : "SECOND_UNFOCUSED", NULL);
        return;
    }
    debug_emit(focused ? "FOCUSED" : "UNFOCUSED", NULL);
    /* Qt sends no FocusOut when the focus moves to something of its own
     * that isn't a text field. */
    if (t->field && !t->second && focused != t->in_field)
        focus_context(t, focused);
}

static int run_typing(struct typing *t)
{
    Display *dpy = t->app->dpy;
    Window focus = None;
    int revert = 0;
    XWMHints hints = { .flags = InputHint, .input = True };

    XSetWMHints(dpy, t->app->win, &hints);
    XSelectInput(dpy, t->app->win, StructureNotifyMask | ExposureMask |
                                   KeyPressMask | FocusChangeMask);
    XGetInputFocus(dpy, &focus, &revert);
    if (focus == t->app->win)
        on_window_focus(t, focus, 1);
    debug_emit("TYPING_READY", NULL);

    int focused = focus == t->app->win;
    while (running) {
        while (t->bus &&
               dbus_connection_dispatch(t->bus) == DBUS_DISPATCH_DATA_REMAINS)
            ;
        while (XPending(dpy) > 0) {
            XEvent ev;
            XNextEvent(dpy, &ev);
            if (ev.type == Expose && ev.xexpose.window == t->app->win) {
                draw_window(t->app);
            } else if (ev.type == KeyPress) {
                on_key_press(t, &ev.xkey);
            } else if ((ev.type == FocusIn || ev.type == FocusOut) &&
                       ev.xfocus.detail != NotifyPointer &&
                       ev.xfocus.detail != NotifyInferior) {
                int in = ev.type == FocusIn;
                if (ev.xfocus.window == t->app->win) {
                    if (in == focused)
                        continue;
                    focused = in;
                }
                on_window_focus(t, ev.xfocus.window, in);
            }
        }

        struct pollfd fds[2] = {
            { .fd = ConnectionNumber(dpy), .events = POLLIN },
            { .fd = -1, .events = POLLIN },
        };
        if (t->bus)
            dbus_connection_get_unix_fd(t->bus, &fds[1].fd);
        if (poll(fds, 2, 1000) < 0 && errno != EINTR)
            fatal("poll failed: %s", strerror(errno));
        if (t->bus && !dbus_connection_read_write(t->bus, 0))
            fatal("the session bus is gone");
    }
    return 0;
}

/* A window that takes keys and has no input method. */
static int cmd_keys(struct x11_app *app, int argc, char **argv)
{
    (void)argv;
    if (argc != 0)
        fatal("keys takes no arguments");
    struct typing t = { .app = app };
    return run_typing(&t);
}

/* `field`: the window is a text field. `password`: a password field,
 * which Qt keeps from IBus: a context that never gets the focus. */
static int cmd_ibus(struct x11_app *app, int argc, char **argv)
{
    if (argc != 1 || (strcmp(argv[0], "field") && strcmp(argv[0], "password")))
        fatal("usage: ibus field|password");
    struct typing t = { .app = app, .field = strcmp(argv[0], "field") == 0 };
    connect_ibus(&t);
    return run_typing(&t);
}

int main(int argc, char **argv)
{
    if (argc < 2)
        fatal("usage: %s paste-loop|copy <text>|window|keys|ibus field|password",
              argv[0]);

    signal(SIGINT, on_signal);
    signal(SIGTERM, on_signal);

    const struct command commands[] = {
        { "paste-loop", "paste-loop", cmd_paste_loop },
        { "copy", "copy <text>", cmd_copy },
        { "window", "window", cmd_window },
        { "keys", "keys", cmd_keys },
        { "ibus", "ibus field|password", cmd_ibus },
    };
    const struct command *cmd = NULL;
    for (size_t i = 0; i < sizeof(commands) / sizeof(commands[0]); i++) {
        if (strcmp(argv[1], commands[i].name) == 0) {
            cmd = &commands[i];
            break;
        }
    }
    if (!cmd)
        fatal("unknown command: %s", argv[1]);

    Display *dpy = XOpenDisplay(NULL);
    if (!dpy)
        fatal("XOpenDisplay failed; DISPLAY=%s", getenv("DISPLAY"));
    struct x11_app app = {
        .dpy = dpy,
        .win = 0,
        .atoms = intern_atoms(dpy),
        .command = cmd->usage,
    };
    create_window(&app);
    int rc = cmd->run(&app, argc - 2, argv + 2);
    XCloseDisplay(dpy);
    return rc;
}
