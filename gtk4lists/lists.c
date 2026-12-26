/*
 * libtawc-lists.so: makes lists in GTK 4 programs scroll without redoing rows
 * they already have (notes/gtk4-lists.md).
 *
 * GtkListView and GtkGridView keep a range of rows alive around an anchor row:
 *
 *     before = round (center * align) + extra      center: 200, or 30 * max-columns
 *     after  = center - round (center * align) + extra
 *
 * `align` is where the anchor sits in the viewport, 0 to 1. Scrolling by one
 * pixel moves it by 1/height, so the whole range slides along the list, and it
 * swings back when the next row becomes the anchor: Files filled 38 cells per
 * frame where 2 were new. With center = 0 the range is `extra` rows on both
 * sides of the anchor and moves only with it. This module sets that, and picks
 * `extra` from what is on screen.
 *
 * GTK loads it like an input method (GTK_PATH, gtk_im_modules_init), before
 * the program makes its first widget. The two numbers are in GtkListBase's
 * private data; they are looked for by value inside that struct's bounds, and
 * without exactly one match everything stays as GTK has it.
 */
#include <gio/gio.h>
#include <math.h>

/* The little of GTK 4 used here; its headers aren't needed to build. */
typedef struct { float x, y, w, h; } Rect; /* graphene_rect_t */
GType gtk_grid_view_get_type (void);
GType gtk_list_view_get_type (void);
guint gtk_grid_view_get_max_columns (gpointer);
gpointer gtk_widget_get_first_child (gpointer);
gpointer gtk_widget_get_next_sibling (gpointer);
gboolean gtk_widget_get_mapped (gpointer);
gpointer gtk_widget_get_frame_clock (gpointer);
gboolean gtk_widget_compute_bounds (gpointer, gpointer target, Rect *);
gpointer gtk_scrollable_get_vadjustment (gpointer);
gpointer gtk_scrollable_get_hadjustment (gpointer);
int gtk_orientable_get_orientation (gpointer);
double gtk_adjustment_get_value (gpointer);
double gtk_adjustment_get_upper (gpointer);
double gtk_adjustment_get_page_size (gpointer);

/* What GTK starts with (gtklistview.c, gtkgridview.c). */
#define LIST_CENTER 200
#define LIST_EXTRA 2
#define GRID_ROWS 30

typedef struct {
  gpointer view;   /* the GtkListView or GtkGridView */
  gboolean grid;
  guint *range;    /* { center, extra } in GTK's private data */
  guint columns;   /* seen in the last layout; 0: none yet */
  guint spare;     /* layouts in a row that needed far fewer rows */
  double border;   /* open space that is normal: between rows, or GTK 4.14's edge */
  gpointer clock;  /* the window's frame clock while realized */
  gulong layout;
} List;

static GQuark list_quark;
static GType item_type, header_type;
static void (*grid_constructed) (GObject *);
static void (*list_constructed) (GObject *);

static void
set_rows (List *l, guint rows)
{
  guint columns = 1;

  if (l->grid)
    columns = l->columns ? l->columns : gtk_grid_view_get_max_columns (l->view);
  l->range[0] = 0;
  l->range[1] = rows * columns;
}

/*
 * After each layout, before drawing: keep one and a half viewports of rows on
 * each side. How high rows are is known only once they are laid out, so a jump
 * to much smaller ones can leave a gap; then more are made and laid out in the
 * same frame (GDK repeats the layout phase while somebody asks for it).
 */
static void
on_layout (gpointer clock, List *l)
{
  gboolean vertical = gtk_orientable_get_orientation (l->view) == 1;
  gpointer adjustment = vertical ? gtk_scrollable_get_vadjustment (l->view) : gtk_scrollable_get_hadjustment (l->view);
  double page, value, upper, end, first = G_MAXDOUBLE, last = -G_MAXDOUBLE, least = G_MAXDOUBLE;
  float row = 0;
  double open = G_MAXDOUBLE;
  gboolean any = FALSE;
  guint columns = 0, in_row = 0, rows, now, most = l->grid ? GRID_ROWS : LIST_CENTER;

  if (!adjustment || !gtk_widget_get_mapped (l->view))
    return;
  if (!item_type)
    item_type = g_type_from_name ("GtkListItemBase");
  if (!header_type)
    header_type = g_type_from_name ("GtkListHeaderBase");

  for (gpointer w = gtk_widget_get_first_child (l->view); w; w = gtk_widget_get_next_sibling (w))
    {
      gboolean item = g_type_is_a (G_OBJECT_TYPE (w), item_type);
      Rect r;
      float at, size;

      any |= item;
      if (!gtk_widget_get_mapped (w) || (!item && !g_type_is_a (G_OBJECT_TYPE (w), header_type)))
        continue;
      if (!gtk_widget_compute_bounds (w, l->view, &r))
        continue;
      at = vertical ? r.y : r.x;
      size = vertical ? r.h : r.w;
      if (size < 1)
        continue;
      if (last > -G_MAXDOUBLE && at > last)
        l->border = MAX (l->border, at - last);
      in_row = in_row && fabsf (at - row) < 1 ? in_row + 1 : 1;
      row = at;
      columns = MAX (columns, in_row);
      first = MIN (first, at);
      last = MAX (last, at + size);
      if (item)
        least = MIN (least, size);
    }
  if (!any)
    return;

  page = gtk_adjustment_get_page_size (adjustment);
  value = gtk_adjustment_get_value (adjustment);
  upper = gtk_adjustment_get_upper (adjustment);
  end = MIN (page, upper - value);
  if (page < 1)
    return;
  if (least < G_MAXDOUBLE)
    {
      l->columns = l->grid ? columns : 1;
      rows = CLAMP ((guint) ceil (page / least * 1.5) + 2, 8, most);
      /* At the list's own ends less than a row is a margin. */
      open = first > (value < least ? least : 0) ? first : 0;
      if (end - last > (value + page > upper - least ? least : 0))
        open = MAX (open, end - last);
    }
  else
    rows = most;
  now = l->range[0] ? 0 : l->range[1] / MAX (1, l->columns);

  if (open > l->border + 1)
    {
      if (now >= most)
        {
          /* As many rows as GTK itself has at least: it is no missing row. */
          if (open < least)
            l->border = open;
          return;
        }
      set_rows (l, MIN (MAX (rows, 2 * now), most));
      g_signal_emit_by_name (adjustment, "value-changed");
    }
  else if (now < rows)
    set_rows (l, rows);
  else if (now <= 2 * rows)
    l->spare = 0;
  else if (++l->spare > 30)
    {
      l->spare = 0;
      set_rows (l, rows);
    }
}

static void
on_unrealize (gpointer view, List *l)
{
  if (l->clock)
    g_signal_handler_disconnect (l->clock, l->layout);
  g_clear_object (&l->clock);
}

static void
on_realize (gpointer view, List *l)
{
  gpointer clock = gtk_widget_get_frame_clock (view);

  on_unrealize (view, l);
  if (!clock)
    return;
  l->clock = g_object_ref (clock);
  l->layout = g_signal_connect_after (clock, "layout", G_CALLBACK (on_layout), l);
}

static void
on_max_columns (gpointer view, GParamSpec *pspec, List *l)
{
  /* GTK has just set its own numbers again. */
  set_rows (l, 8);
}

static void
list_free (gpointer data)
{
  List *l = data;

  on_unrealize (NULL, l);
  g_free (l);
}

/* { center, extra } in the part of @view's private data that is GtkListBase's. */
static guint *
find_range (gpointer view, GType base, guint center, guint extra)
{
  G_GNUC_BEGIN_IGNORE_DEPRECATIONS
  guint *from = g_type_instance_get_private (view, base);
  guint *to = g_type_instance_get_private (view, g_type_parent (base));
  G_GNUC_END_IGNORE_DEPRECATIONS
  guint *found = NULL;

  if (!from || !to || to <= from || to - from > 256)
    return NULL;
  for (guint *p = from; p + 1 < to; p++)
    if (p[0] == center && p[1] == extra)
      {
        if (found)
          return NULL;
        found = p;
      }
  return found;
}

static void
constructed (GObject *view, gboolean grid)
{
  GType base = g_type_parent (grid ? gtk_grid_view_get_type () : gtk_list_view_get_type ());
  guint columns = grid ? gtk_grid_view_get_max_columns (view) : 0;
  guint *range = find_range (view, base, grid ? columns * GRID_ROWS : LIST_CENTER, grid ? columns : LIST_EXTRA);
  List *l;

  if (!range)
    return;
  l = g_new0 (List, 1);
  l->view = view;
  l->grid = grid;
  l->range = range;
  g_object_set_qdata_full (view, list_quark, l, list_free);
  /* Until the first layout; on_layout() makes up for more or smaller rows. */
  set_rows (l, grid ? 6 : 60);
  if (grid)
    g_signal_connect (view, "notify::max-columns", G_CALLBACK (on_max_columns), l);
  g_signal_connect_after (view, "realize", G_CALLBACK (on_realize), l);
  g_signal_connect (view, "unrealize", G_CALLBACK (on_unrealize), l);
}

static void
on_grid_constructed (GObject *view)
{
  grid_constructed (view);
  constructed (view, TRUE);
}

static void
on_list_constructed (GObject *view)
{
  list_constructed (view);
  constructed (view, FALSE);
}

G_MODULE_EXPORT void
g_io_module_load (GIOModule *module)
{
  GType grid = gtk_grid_view_get_type (), list = gtk_list_view_get_type ();
  GObjectClass *k;

  if (list_quark || !g_str_equal (g_type_name (g_type_parent (grid)), "GtkListBase") || g_type_parent (grid) != g_type_parent (list))
    return;
  list_quark = g_quark_from_static_string ("tawc-list");
  k = g_type_class_ref (grid);
  grid_constructed = k->constructed;
  k->constructed = on_grid_constructed;
  k = g_type_class_ref (list);
  list_constructed = k->constructed;
  k->constructed = on_list_constructed;
}

G_MODULE_EXPORT void
g_io_module_unload (GIOModule *module)
{
}

G_MODULE_EXPORT char **
g_io_module_query (void)
{
  return g_new0 (char *, 1);
}
