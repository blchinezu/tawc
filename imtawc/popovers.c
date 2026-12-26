/*
 * GTK 3's popovers and tooltips on Wayland, loaded into every GTK 3
 * program (GTK3_MODULES, notes/text-input.md "Popovers"): they are
 * subsurfaces that start synchronized, so what they draw shows with
 * their window's next commit. GDK ends that at the window's "committed"
 * signal, which it only sends for a commit of its own. A window that
 * drew with GL in the same frame was committed by eglSwapBuffers(), the
 * signal never comes, and the popover stays one change behind (GTK
 * 3.24.52, gdk_window_impl_wayland_end_paint()). So after each frame of
 * a window the signal is sent if somebody still waits for it.
 *
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
#include <gmodule.h>
#include <gtk/gtk.h>

static GType impl_type;
static guint committed;

/* gdkinternals.h, the same since GTK 3.0: struct _GdkWindow is a GObject
 * and then the backend's object, the one that sends the signal. */
static GObject *
window_impl (GdkWindow *window)
{
  GObject *impl = *(GObject **) ((char *) window + sizeof (GObject));
  return impl && G_TYPE_CHECK_INSTANCE_TYPE (impl, impl_type) ? impl : NULL;
}

/* After GDK's own handler, which commits what GL didn't. */
static void
after_paint (GdkWindow *window)
{
  GObject *impl;

  if (gdk_window_is_destroyed (window) || !(impl = window_impl (window)))
    return;
  if (g_signal_has_handler_pending (impl, committed, 0, FALSE))
    g_signal_emit (impl, committed, 0);
}

static gboolean
widget_mapped (GSignalInvocationHint *hint, guint n, const GValue *values, gpointer data)
{
  static const char done[] = "tawc-popovers";
  GtkWidget *widget = g_value_get_object (&values[0]);
  GdkWindow *window;
  GdkFrameClock *clock;

  if (!GTK_IS_WINDOW (widget) || !(window = gtk_widget_get_window (widget)))
    return TRUE;
  if (!impl_type)
    {
      impl_type = g_type_from_name ("GdkWindowImplWayland");
      committed = impl_type ? g_signal_lookup ("committed", impl_type) : 0;
      /* Not on Wayland, or a GTK that no longer works like this. */
      if (!committed)
        return FALSE;
    }
  if (g_object_get_data (G_OBJECT (window), done) || !window_impl (window) ||
      !(clock = gdk_window_get_frame_clock (window)))
    return TRUE;
  g_object_set_data (G_OBJECT (window), done, (gpointer) done);
  g_signal_connect_object (clock, "after-paint", G_CALLBACK (after_paint), window,
                           G_CONNECT_AFTER | G_CONNECT_SWAPPED);
  return TRUE;
}

G_MODULE_EXPORT void
gtk_module_init (gint *argc, gchar ***argv)
{
  if (gtk_get_major_version () != 3 || gtk_get_minor_version () != 24)
    return;
  g_type_class_ref (GTK_TYPE_WIDGET);
  g_signal_add_emission_hook (g_signal_lookup ("map", GTK_TYPE_WIDGET), 0, widget_mapped, NULL, NULL);
}
