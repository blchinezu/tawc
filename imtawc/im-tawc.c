/*
 * im-tawc: TAWC's GTK 3 input-method module for X11 programs
 * (notes/text-input.md "X11 programs").
 *
 * GTK picks it through GTK_IM_MODULE=tawc, which TAWC sets for every
 * program (RootfsEnv). On an X11
 * display it connects to TAWC as a Wayland client of its own and takes
 * zwp_text_input_v3 for the program: TAWC gives that text input focus on
 * a stand-in surface (tawc_x11_text_input_v1) while one of the program's
 * X11 windows has keyboard focus, and GTK's focus-in and focus-out say
 * whether a text field is focused. The rest follows GTK 3.24's own
 * Wayland module (modules/input/imwayland.c), which this is based on.
 *
 * On a Wayland display (every GTK 3 program that isn't on X11) it hands
 * out GTK's own "wayland" module.
 *
 * Chromium (and Electron), found as the launcher finds them, by
 * chrome_100_percent.pak next to the executable:
 * - It sends text typed into password fields to a GtkIMContextSimple of
 *   its own, never to this module. At focus-in a probe finds such fields
 *   (Chromium ignores a preedit there); text then goes to that context,
 *   and TAWC asks Android for a password keyboard.
 * - It reports no surrounding text, so TAWC treats it like a terminal.
 *
 * Copyright (C) 2017 Red Hat, Inc.; 2018 Purism SPC; TAWC authors.
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <string.h>
#include <unistd.h>

#include <gmodule.h>
#include <gtk/gtk.h>
#include <gtk/gtkimmodule.h>
#include <wayland-client.h>

#include "text-input-unstable-v3-client-protocol.h"
#include "tawc_x11_text_input_v1-client-protocol.h"

typedef struct {
  char *text;
  int cursor_begin;
  int cursor_end;
} Preedit;

typedef struct {
  GtkIMContextSimple parent;
  /* From set_surrounding; NULL while the program never said. */
  char *surrounding;
  int surrounding_cursor;
  enum zwp_text_input_v3_change_cause surrounding_change;
  Preedit preedit;
  /* The last probe found that the program ignores this context's preedit. */
  gboolean password;
  gboolean probing;
  gboolean probe_seen;
} ImTawc;

typedef struct {
  GtkIMContextSimpleClass parent_class;
} ImTawcClass;

static GType im_tawc_type;
static GtkIMContextClass *parent_class;
#define IM_TAWC(o) (G_TYPE_CHECK_INSTANCE_CAST ((o), im_tawc_type, ImTawc))

typedef struct {
  GSource base;
  GPollFD pfd;
  gboolean reading;
  gboolean failed;
} WaylandSource;

typedef struct {
  struct wl_display *display;
  struct wl_registry *registry;
  struct wl_compositor *compositor;
  struct wl_seat *seat;
  struct zwp_text_input_manager_v3 *manager;
  struct tawc_x11_text_input_v1 *x11;
  struct zwp_text_input_v3 *text_input;
  struct wl_surface *stand_in;
  WaylandSource *source;
  /* GTK focus, and the context enabled on the wire. */
  ImTawc *current;
  ImTawc *active;
  /* TAWC gave the text input focus (enter). */
  gboolean entered;
  /* The active context lost and regained focus since the last sync:
   * Chromium resets a field that way. */
  gboolean reenable;
  guint sync_id;
  guint32 serial;
  /* Events since the last done. */
  Preedit pending_preedit;
  char *pending_commit;
  guint32 pending_before;
  guint32 pending_after;
} Global;

static Global *global;
static gboolean gtk2;
static gboolean tried_connect;
/* A Chromium-family process: the password probe below is for it only. */
static gboolean chromium;

/* Plain GtkIMContextSimple instances with focus, most recent first. */
static GList *focused_simples;
static void (*simple_focus_in_orig) (GtkIMContext *);
static void (*simple_focus_out_orig) (GtkIMContext *);

static void schedule_sync (void);

/* --- Requests ----------------------------------------------------------- */

static void
commit_state (ImTawc *ctx)
{
  if (!global || global->active != ctx)
    return;
  global->serial++;
  zwp_text_input_v3_commit (global->text_input);
  ctx->surrounding_change = ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_INPUT_METHOD;
  wl_display_flush (global->display);
}

static void
send_surrounding (ImTawc *ctx)
{
#define MAX_LEN 4000
  const char *text = ctx->surrounding, *start, *end;
  int len, cursor;
  char *str = NULL;

  if (!text)
    return;
  len = strlen (text);
  cursor = CLAMP (ctx->surrounding_cursor, 0, len);
  /* The protocol carries at most 4 KiB: send a window around the cursor. */
  if (len > MAX_LEN)
    {
      int a = CLAMP (cursor - MAX_LEN / 2, 0, len - MAX_LEN);
      start = text + a;
      end = start + MAX_LEN;
      if (start != text)
        start = g_utf8_next_char (start);
      if (end != text + len)
        end = g_utf8_find_prev_char (text, end);
      cursor -= start - text;
      str = g_strndup (start, end - start);
    }
  zwp_text_input_v3_set_surrounding_text (global->text_input, str ? str : text, cursor, cursor);
  zwp_text_input_v3_set_text_change_cause (global->text_input, ctx->surrounding_change);
  g_free (str);
#undef MAX_LEN
}

static uint32_t
translate_hints (GtkInputHints hints, GtkInputPurpose purpose)
{
  uint32_t out = 0;

  if (hints & GTK_INPUT_HINT_SPELLCHECK)
    out |= ZWP_TEXT_INPUT_V3_CONTENT_HINT_SPELLCHECK;
  if (hints & GTK_INPUT_HINT_WORD_COMPLETION)
    out |= ZWP_TEXT_INPUT_V3_CONTENT_HINT_COMPLETION;
  if (hints & GTK_INPUT_HINT_LOWERCASE)
    out |= ZWP_TEXT_INPUT_V3_CONTENT_HINT_LOWERCASE;
  if (hints & GTK_INPUT_HINT_UPPERCASE_CHARS)
    out |= ZWP_TEXT_INPUT_V3_CONTENT_HINT_UPPERCASE;
  if (hints & GTK_INPUT_HINT_UPPERCASE_WORDS)
    out |= ZWP_TEXT_INPUT_V3_CONTENT_HINT_TITLECASE;
  if (hints & GTK_INPUT_HINT_UPPERCASE_SENTENCES)
    out |= ZWP_TEXT_INPUT_V3_CONTENT_HINT_AUTO_CAPITALIZATION;
  if (purpose == GTK_INPUT_PURPOSE_PIN || purpose == GTK_INPUT_PURPOSE_PASSWORD)
    out |= ZWP_TEXT_INPUT_V3_CONTENT_HINT_HIDDEN_TEXT | ZWP_TEXT_INPUT_V3_CONTENT_HINT_SENSITIVE_DATA;
  return out;
}

static uint32_t
translate_purpose (GtkInputPurpose purpose)
{
  switch (purpose)
    {
    case GTK_INPUT_PURPOSE_ALPHA: return ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_ALPHA;
    case GTK_INPUT_PURPOSE_DIGITS: return ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_DIGITS;
    case GTK_INPUT_PURPOSE_NUMBER: return ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_NUMBER;
    case GTK_INPUT_PURPOSE_PHONE: return ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_PHONE;
    case GTK_INPUT_PURPOSE_URL: return ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_URL;
    case GTK_INPUT_PURPOSE_EMAIL: return ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_EMAIL;
    case GTK_INPUT_PURPOSE_NAME: return ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_NAME;
    case GTK_INPUT_PURPOSE_PASSWORD: return ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_PASSWORD;
    case GTK_INPUT_PURPOSE_PIN: return ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_PIN;
    case GTK_INPUT_PURPOSE_TERMINAL: return ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_TERMINAL;
    default: return ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_NORMAL;
    }
}

static void
send_content_type (ImTawc *ctx)
{
  GtkInputHints hints;
  GtkInputPurpose purpose;

  g_object_get (ctx, "input-hints", &hints, "input-purpose", &purpose, NULL);
  if (ctx->password)
    purpose = GTK_INPUT_PURPOSE_PASSWORD;
  zwp_text_input_v3_set_content_type (global->text_input,
                                      translate_hints (hints, purpose),
                                      translate_purpose (purpose));
}

/* Tell TAWC the program's state after a change (GTK's notify_im_change). */
static void
notify_im_change (ImTawc *ctx, enum zwp_text_input_v3_change_cause cause)
{
  gboolean result;

  if (!global || global->active != ctx)
    return;
  ctx->surrounding_change = cause;
  g_signal_emit_by_name (ctx, "retrieve-surrounding", &result);
  if (!global || global->active != ctx)
    return;
  send_surrounding (ctx);
  send_content_type (ctx);
  commit_state (ctx);
}

/* --- Preedit and commit ------------------------------------------------ */

/* Make `next` (taken over) the shown preedit, as GTK's preedit_apply. */
static void
apply_preedit (ImTawc *ctx, Preedit *next)
{
  gboolean change;

  if (!next->text && !ctx->preedit.text)
    return;
  change = (next->text == NULL) != (ctx->preedit.text == NULL);
  if (change && !ctx->preedit.text)
    g_signal_emit_by_name (ctx, "preedit-start");
  g_free (ctx->preedit.text);
  ctx->preedit = *next;
  next->text = NULL;
  g_signal_emit_by_name (ctx, "preedit-changed");
  if (change && !ctx->preedit.text)
    g_signal_emit_by_name (ctx, "preedit-end");
}

static void
clear_preedit (ImTawc *ctx)
{
  Preedit none = { 0 };
  apply_preedit (ctx, &none);
}

static void
emit_commit (ImTawc *ctx, const char *text)
{
  /* Chromium takes text for a password field from its own simple
   * context, which got focus with this one. */
  if (ctx->password && focused_simples)
    g_signal_emit_by_name (focused_simples->data, "commit", text);
  else
    g_signal_emit_by_name (ctx, "commit", text);
}

static void
apply_delete (ImTawc *ctx, guint32 before, guint32 after)
{
  const char *text = ctx->surrounding, *cursor;
  int len, chars_before, chars_after;
  gboolean result;

  /* Without surrounding text (Chromium) there is nothing to count in;
   * TAWC doesn't ask such programs to delete. */
  if ((!before && !after) || !text)
    return;
  len = strlen (text);
  if (ctx->surrounding_cursor < (int) before || ctx->surrounding_cursor + (int) after > len)
    return;
  cursor = text + ctx->surrounding_cursor;
  chars_before = g_utf8_pointer_to_offset (cursor - before, cursor);
  chars_after = g_utf8_pointer_to_offset (cursor, cursor + after);
  g_signal_emit_by_name (ctx, "delete-surrounding", -chars_before, chars_before + chars_after, &result);
  notify_im_change (ctx, ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_INPUT_METHOD);
}

/* --- Enable and disable ------------------------------------------------ */

/* Whether the program shows this context's preedit. Chromium doesn't for
 * a password field, where it takes text from its simple context only.
 * Other programs need not read the preedit back at all (Sublime Text
 * doesn't), so they aren't probed: their fields say so by their purpose. */
static void
probe (ImTawc *ctx)
{
  GtkInputPurpose purpose;

  ctx->password = FALSE;
  if (!chromium)
    return;
  g_object_get (ctx, "input-purpose", &purpose, NULL);
  if (purpose != GTK_INPUT_PURPOSE_FREE_FORM)
    return;
  ctx->probing = TRUE;
  ctx->probe_seen = FALSE;
  g_signal_emit_by_name (ctx, "preedit-changed");
  ctx->probing = FALSE;
  ctx->password = !ctx->probe_seen;
}

static void
enable (ImTawc *ctx)
{
  g_object_ref (ctx);
  /* A new enable starts over: drop what the program gave up. */
  clear_preedit (ctx);
  probe (ctx);
  if (global && global->current == ctx && global->entered)
    {
      global->active = ctx;
      zwp_text_input_v3_enable (global->text_input);
      notify_im_change (ctx, ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_OTHER);
    }
  g_object_unref (ctx);
}

static void
disable (ImTawc *ctx)
{
  zwp_text_input_v3_disable (global->text_input);
  commit_state (ctx);
  global->active = NULL;
  clear_preedit (ctx);
}

/* Bring the wire in line with GTK focus and TAWC's enter/leave. Runs from
 * an idle, so Chromium's focus-out plus focus-in of one field (its reset)
 * becomes a single re-enable rather than a keyboard down and up. */
static void
sync_now (void)
{
  ImTawc *want, *old;
  gboolean reenable;

  if (!global)
    return;
  want = global->entered ? global->current : NULL;
  reenable = global->reenable;
  global->reenable = FALSE;
  old = global->active;
  if (want == old && !(want && reenable))
    return;
  if (old && !want)
    {
      disable (old);
      return;
    }
  if (old && old != want)
    {
      global->active = NULL;
      clear_preedit (old);
    }
  enable (want);
}

static gboolean
sync_idle (gpointer data)
{
  if (global)
    global->sync_id = 0;
  sync_now ();
  return G_SOURCE_REMOVE;
}

static void
schedule_sync (void)
{
  if (global && !global->sync_id)
    global->sync_id = g_idle_add_full (G_PRIORITY_HIGH, sync_idle, NULL, NULL);
}

/* --- zwp_text_input_v3 events ------------------------------------------ */

static void
ti_enter (void *data, struct zwp_text_input_v3 *ti, struct wl_surface *surface)
{
  global->entered = TRUE;
  schedule_sync ();
}

static void
ti_leave (void *data, struct zwp_text_input_v3 *ti, struct wl_surface *surface)
{
  global->entered = FALSE;
  schedule_sync ();
}

static void
ti_preedit (void *data, struct zwp_text_input_v3 *ti, const char *text, int32_t begin, int32_t end)
{
  g_free (global->pending_preedit.text);
  global->pending_preedit.text = g_strdup (text);
  global->pending_preedit.cursor_begin = begin;
  global->pending_preedit.cursor_end = end;
}

static void
ti_commit (void *data, struct zwp_text_input_v3 *ti, const char *text)
{
  g_free (global->pending_commit);
  global->pending_commit = g_strdup (text);
}

static void
ti_delete (void *data, struct zwp_text_input_v3 *ti, uint32_t before, uint32_t after)
{
  global->pending_before = before;
  global->pending_after = after;
}

static void
ti_done (void *data, struct zwp_text_input_v3 *ti, uint32_t serial)
{
  ImTawc *ctx = global->active;
  Preedit preedit = global->pending_preedit;
  char *commit = global->pending_commit;
  guint32 before = global->pending_before, after = global->pending_after;
  gboolean update_im;

  memset (&global->pending_preedit, 0, sizeof global->pending_preedit);
  global->pending_commit = NULL;
  global->pending_before = global->pending_after = 0;
  if (!ctx)
    {
      g_free (preedit.text);
      g_free (commit);
      return;
    }
  g_object_ref (ctx);
  update_im = commit != NULL || g_strcmp0 (preedit.text, ctx->preedit.text) != 0;
  apply_delete (ctx, before, after);
  if (commit)
    emit_commit (ctx, commit);
  apply_preedit (ctx, &preedit);
  if (update_im && global && global->active == ctx && global->serial == serial)
    notify_im_change (ctx, ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_INPUT_METHOD);
  g_object_unref (ctx);
  g_free (preedit.text);
  g_free (commit);
}

static const struct zwp_text_input_v3_listener ti_listener = {
  .enter = ti_enter,
  .leave = ti_leave,
  .preedit_string = ti_preedit,
  .commit_string = ti_commit,
  .delete_surrounding_text = ti_delete,
  .done = ti_done,
};

/* --- Connection -------------------------------------------------------- */

static void
registry_global (void *data, struct wl_registry *registry, uint32_t name,
                 const char *interface, uint32_t version)
{
  if (strcmp (interface, wl_compositor_interface.name) == 0 && !global->compositor)
    global->compositor = wl_registry_bind (registry, name, &wl_compositor_interface, 1);
  else if (strcmp (interface, wl_seat_interface.name) == 0 && !global->seat)
    global->seat = wl_registry_bind (registry, name, &wl_seat_interface, 1);
  else if (strcmp (interface, zwp_text_input_manager_v3_interface.name) == 0 && !global->manager)
    global->manager = wl_registry_bind (registry, name, &zwp_text_input_manager_v3_interface, 1);
  else if (strcmp (interface, tawc_x11_text_input_v1_interface.name) == 0 && !global->x11)
    global->x11 = wl_registry_bind (registry, name, &tawc_x11_text_input_v1_interface, 1);
}

static void
registry_global_remove (void *data, struct wl_registry *registry, uint32_t name)
{
}

static const struct wl_registry_listener registry_listener = {
  .global = registry_global,
  .global_remove = registry_global_remove,
};

/* Drop the connection; contexts then act as GTK's simple one. */
static void
shut_down (void)
{
  Global *g = global;

  if (!g)
    return;
  if (g->active)
    clear_preedit (g->active);
  global = NULL;
  if (g->sync_id)
    g_source_remove (g->sync_id);
  if (g->source)
    {
      if (g->source->reading)
        wl_display_cancel_read (g->display);
      g_source_destroy (&g->source->base);
      g_source_unref (&g->source->base);
    }
  if (g->text_input)
    zwp_text_input_v3_destroy (g->text_input);
  if (g->stand_in)
    wl_surface_destroy (g->stand_in);
  if (g->x11)
    tawc_x11_text_input_v1_destroy (g->x11);
  if (g->manager)
    zwp_text_input_manager_v3_destroy (g->manager);
  if (g->seat)
    wl_seat_destroy (g->seat);
  if (g->compositor)
    wl_compositor_destroy (g->compositor);
  if (g->registry)
    wl_registry_destroy (g->registry);
  if (g->display)
    wl_display_disconnect (g->display);
  g_free (g->pending_preedit.text);
  g_free (g->pending_commit);
  g_free (g);
}

/* The same read/dispatch pattern as GDK's Wayland event source. */
static gboolean
source_prepare (GSource *base, gint *timeout)
{
  WaylandSource *s = (WaylandSource *) base;

  *timeout = -1;
  if (s->failed)
    return TRUE;
  if (s->reading)
    return FALSE;
  if (wl_display_prepare_read (global->display) != 0)
    return TRUE;
  s->reading = TRUE;
  if (wl_display_flush (global->display) < 0 && errno != EAGAIN)
    s->failed = TRUE;
  return s->failed;
}

static gboolean
source_check (GSource *base)
{
  WaylandSource *s = (WaylandSource *) base;

  if (s->reading)
    {
      if (s->pfd.revents & G_IO_IN)
        {
          if (wl_display_read_events (global->display) < 0)
            s->failed = TRUE;
        }
      else
        wl_display_cancel_read (global->display);
      s->reading = FALSE;
    }
  if (s->pfd.revents & (G_IO_ERR | G_IO_HUP))
    s->failed = TRUE;
  return s->failed || (s->pfd.revents & G_IO_IN);
}

static gboolean
source_dispatch (GSource *base, GSourceFunc callback, gpointer data)
{
  WaylandSource *s = (WaylandSource *) base;

  if (!s->failed && wl_display_dispatch_pending (global->display) < 0)
    s->failed = TRUE;
  if (s->failed)
    {
      g_debug ("im-tawc: lost TAWC (%s)", g_strerror (wl_display_get_error (global->display)));
      shut_down ();
      return G_SOURCE_REMOVE;
    }
  s->pfd.revents = 0;
  return G_SOURCE_CONTINUE;
}

static GSourceFuncs source_funcs = {
  .prepare = source_prepare,
  .check = source_check,
  .dispatch = source_dispatch,
};

static void
connect_tawc (void)
{
  global = g_new0 (Global, 1);
  global->display = wl_display_connect (NULL);
  if (!global->display)
    goto fail;
  global->registry = wl_display_get_registry (global->display);
  wl_registry_add_listener (global->registry, &registry_listener, NULL);
  if (wl_display_roundtrip (global->display) < 0)
    goto fail;
  if (!global->compositor || !global->seat || !global->manager || !global->x11)
    goto fail;
  global->text_input = zwp_text_input_manager_v3_get_text_input (global->manager, global->seat);
  zwp_text_input_v3_add_listener (global->text_input, &ti_listener, NULL);
  global->stand_in = wl_compositor_create_surface (global->compositor);
  tawc_x11_text_input_v1_set_surface (global->x11, global->stand_in);
  if (wl_display_flush (global->display) < 0)
    goto fail;

  global->source = (WaylandSource *) g_source_new (&source_funcs, sizeof (WaylandSource));
  global->source->pfd.fd = wl_display_get_fd (global->display);
  global->source->pfd.events = G_IO_IN | G_IO_ERR | G_IO_HUP;
  g_source_add_poll (&global->source->base, &global->source->pfd);
  /* Ahead of the program's X11 events: a commit sent before a key (Enter
   * after a word) must land first. */
  g_source_set_priority (&global->source->base, G_PRIORITY_HIGH);
  g_source_set_can_recurse (&global->source->base, FALSE);
  g_source_attach (&global->source->base, NULL);
  return;

fail:
  g_debug ("im-tawc: no TAWC text input, GTK's simple input method only");
  shut_down ();
}

/* --- GtkIMContextSimple focus tracking ---------------------------------- */

static void
simple_gone (gpointer data, GObject *where)
{
  focused_simples = g_list_remove (focused_simples, where);
}

static void
simple_focus_in (GtkIMContext *c)
{
  if (G_OBJECT_TYPE (c) == GTK_TYPE_IM_CONTEXT_SIMPLE)
    {
      GList *l = g_list_find (focused_simples, c);
      if (l)
        focused_simples = g_list_delete_link (focused_simples, l);
      else
        g_object_weak_ref (G_OBJECT (c), simple_gone, NULL);
      focused_simples = g_list_prepend (focused_simples, c);
    }
  if (simple_focus_in_orig)
    simple_focus_in_orig (c);
}

static void
simple_focus_out (GtkIMContext *c)
{
  GList *l = g_list_find (focused_simples, c);

  if (l)
    {
      focused_simples = g_list_delete_link (focused_simples, l);
      g_object_weak_unref (G_OBJECT (c), simple_gone, NULL);
    }
  if (simple_focus_out_orig)
    simple_focus_out_orig (c);
}

static void
hook_simple (void)
{
  static gboolean done;
  GtkIMContextClass *klass;

  if (done)
    return;
  done = TRUE;
  /* Kept for the life of the process, like this module (-z nodelete). */
  klass = g_type_class_ref (GTK_TYPE_IM_CONTEXT_SIMPLE);
  simple_focus_in_orig = klass->focus_in;
  simple_focus_out_orig = klass->focus_out;
  klass->focus_in = simple_focus_in;
  klass->focus_out = simple_focus_out;
}

/* --- ImTawc ------------------------------------------------------------ */

static void
im_tawc_get_preedit_string (GtkIMContext *context, gchar **str, PangoAttrList **attrs, gint *cursor_pos)
{
  ImTawc *ctx = IM_TAWC (context);
  const char *text;

  if (ctx->probing)
    ctx->probe_seen = TRUE;
  if (attrs)
    *attrs = NULL;
  parent_class->get_preedit_string (context, str, attrs, cursor_pos);
  /* A compose sequence of the simple context goes first. */
  if (str && *str)
    {
      if (**str)
        return;
      g_free (*str);
    }
  text = ctx->preedit.text ? ctx->preedit.text : "";
  if (cursor_pos)
    *cursor_pos = g_utf8_strlen (text, ctx->preedit.cursor_begin);
  if (str)
    *str = g_strdup (text);
  if (attrs)
    {
      if (!*attrs)
        *attrs = pango_attr_list_new ();
      pango_attr_list_insert (*attrs, pango_attr_underline_new (PANGO_UNDERLINE_SINGLE));
      if (ctx->preedit.cursor_begin != ctx->preedit.cursor_end)
        {
          PangoAttribute *cursor = pango_attr_weight_new (PANGO_WEIGHT_BOLD);
          cursor->start_index = ctx->preedit.cursor_begin;
          cursor->end_index = ctx->preedit.cursor_end;
          pango_attr_list_insert (*attrs, cursor);
        }
    }
}

static void
im_tawc_focus_in (GtkIMContext *context)
{
  ImTawc *ctx = IM_TAWC (context);

  if (!global || global->current == ctx)
    return;
  if (global->active == ctx)
    global->reenable = TRUE;
  global->current = ctx;
  schedule_sync ();
}

static void
im_tawc_focus_out (GtkIMContext *context)
{
  if (!global || global->current != IM_TAWC (context))
    return;
  global->current = NULL;
  schedule_sync ();
}

static void
im_tawc_reset (GtkIMContext *context)
{
  notify_im_change (IM_TAWC (context), ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_OTHER);
  parent_class->reset (context);
}

static void
im_tawc_set_surrounding (GtkIMContext *context, const gchar *text, gint len, gint cursor_index)
{
  ImTawc *ctx = IM_TAWC (context);
  char *next;

  if (!text)
    return;
  next = len < 0 ? g_strdup (text) : g_strndup (text, len);
  if (ctx->surrounding && strcmp (ctx->surrounding, next) == 0 && ctx->surrounding_cursor == cursor_index)
    {
      g_free (next);
      return;
    }
  g_free (ctx->surrounding);
  ctx->surrounding = next;
  ctx->surrounding_cursor = cursor_index;
  if (global && global->active == ctx)
    send_surrounding (ctx);
}

static gboolean
im_tawc_get_surrounding (GtkIMContext *context, gchar **text, gint *cursor_index)
{
  ImTawc *ctx = IM_TAWC (context);

  if (!ctx->surrounding)
    return FALSE;
  *text = g_strdup (ctx->surrounding);
  *cursor_index = ctx->surrounding_cursor;
  return TRUE;
}

static void
im_tawc_commit (GtkIMContext *context, const gchar *str)
{
  if (parent_class->commit)
    parent_class->commit (context, str);
  notify_im_change (IM_TAWC (context), ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_INPUT_METHOD);
}

static void
im_tawc_finalize (GObject *object)
{
  ImTawc *ctx = IM_TAWC (object);

  if (global)
    {
      if (global->active == ctx)
        {
          zwp_text_input_v3_disable (global->text_input);
          commit_state (ctx);
          global->active = NULL;
        }
      if (global->current == ctx)
        global->current = NULL;
      schedule_sync ();
    }
  g_free (ctx->surrounding);
  g_free (ctx->preedit.text);
  G_OBJECT_CLASS (parent_class)->finalize (object);
}

static void
on_content_type_changed (ImTawc *ctx)
{
  if (!global || global->active != ctx)
    return;
  send_content_type (ctx);
  commit_state (ctx);
}

static void
im_tawc_init (GTypeInstance *instance, gpointer klass)
{
  ImTawc *ctx = (ImTawc *) instance;

  g_signal_connect_swapped (ctx, "notify::input-purpose", G_CALLBACK (on_content_type_changed), ctx);
  g_signal_connect_swapped (ctx, "notify::input-hints", G_CALLBACK (on_content_type_changed), ctx);
}

static void
im_tawc_class_init (gpointer klass, gpointer data)
{
  GObjectClass *object_class = G_OBJECT_CLASS (klass);
  GtkIMContextClass *im_class = GTK_IM_CONTEXT_CLASS (klass);

  parent_class = g_type_class_peek_parent (klass);
  object_class->finalize = im_tawc_finalize;
  im_class->get_preedit_string = im_tawc_get_preedit_string;
  im_class->focus_in = im_tawc_focus_in;
  im_class->focus_out = im_tawc_focus_out;
  im_class->reset = im_tawc_reset;
  im_class->set_surrounding = im_tawc_set_surrounding;
  im_class->get_surrounding = im_tawc_get_surrounding;
  im_class->commit = im_tawc_commit;
}

/* --- Module entry points ----------------------------------------------- */

static const GtkIMContextInfo im_tawc_info = {
  "tawc",
  "TAWC",
  "gtk30",
  "",
  "",  /* the default for no language: only GTK_IM_MODULE picks it */
};

static const GtkIMContextInfo *info_list[] = { &im_tawc_info };

G_MODULE_EXPORT void
im_module_init (GTypeModule *module)
{
  const GTypeInfo info = {
    sizeof (ImTawcClass),
    NULL, NULL,
    im_tawc_class_init,
    NULL, NULL,
    sizeof (ImTawc),
    0,
    im_tawc_init,
    NULL,
  };

  /* GTK 2 has the variable, GTK 3 a function. This module is GTK 3 only. */
  if (dlsym (RTLD_DEFAULT, "gtk_major_version"))
    {
      gtk2 = TRUE;
      return;
    }
  im_tawc_type = g_type_module_register_type (module, GTK_TYPE_IM_CONTEXT_SIMPLE, "ImTawc", &info, 0);
}

G_MODULE_EXPORT void
im_module_exit (void)
{
}

G_MODULE_EXPORT void
im_module_list (const GtkIMContextInfo ***contexts, int *n_contexts)
{
  *contexts = info_list;
  *n_contexts = G_N_ELEMENTS (info_list);
}

static gboolean
display_is (GdkDisplay *display, const char *type_name)
{
  GType type = g_type_from_name (type_name);
  return display && type && G_TYPE_CHECK_INSTANCE_TYPE (display, type);
}

/* The launcher's rule (EntryLauncher.guiCommand): chrome_100_percent.pak
 * next to the executable, or in /usr/lib/<its name>/ for a wrapper. */
static gboolean
is_chromium (void)
{
  char exe[4096];
  ssize_t n = readlink ("/proc/self/exe", exe, sizeof exe - 1);
  const char *slash;
  gchar *pak;
  gboolean found;

  if (n <= 0)
    return FALSE;
  exe[n] = '\0';
  slash = strrchr (exe, '/');
  if (!slash)
    return FALSE;
  pak = g_strdup_printf ("%.*s/chrome_100_percent.pak", (int) (slash - exe), exe);
  found = g_file_test (pak, G_FILE_TEST_EXISTS);
  g_free (pak);
  if (!found)
    {
      pak = g_strdup_printf ("/usr/lib/%s/chrome_100_percent.pak", slash + 1);
      found = g_file_test (pak, G_FILE_TEST_EXISTS);
      g_free (pak);
    }
  return found;
}

G_MODULE_EXPORT GtkIMContext *
im_module_create (const gchar *context_id)
{
  GdkDisplay *display;

  if (gtk2 || !im_tawc_type || strcmp (context_id, "tawc") != 0)
    return NULL;
  display = gdk_display_get_default ();
  if (display_is (display, "GdkWaylandDisplay"))
    {
      static gboolean nested;
      GtkIMContext *wayland;

      /* set_context_id resets the new multicontext first, and that reset
       * creates a slave from the default module, which is this one again:
       * that inner call gets GTK's simple context (replaced right away),
       * or this recurses until the stack runs out (Firefox, 1.39.0). */
      if (nested)
        return gtk_im_context_simple_new ();
      nested = TRUE;
      wayland = gtk_im_multicontext_new ();
      gtk_im_multicontext_set_context_id (GTK_IM_MULTICONTEXT (wayland), "wayland");
      nested = FALSE;
      return wayland;
    }
  if (!display_is (display, "GdkX11Display"))
    return NULL;
  if (!tried_connect)
    {
      tried_connect = TRUE;
      chromium = is_chromium ();
      connect_tawc ();
      if (global && chromium)
        hook_simple ();
    }
  return g_object_new (im_tawc_type, NULL);
}
