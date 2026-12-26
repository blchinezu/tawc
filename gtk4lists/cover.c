/*
 * cover: checks that GTK 4 lists stay filled with TAWC's module (test.sh,
 * notes/gtk4-lists.md). Scrolls, jumps, resizes and changes a list at random
 * and looks after every frame whether its rows cover the view.
 *
 *     cover KIND [FRAMES] [SEED]
 *     KIND: list, grid, sections, across (a horizontal list)
 *
 * Prints rows filled per frame, rows alive, and frames with a gap. Exits 1
 * when a gap lasted longer than one frame. Without the module (no GTK_PATH)
 * it shows what GTK does by itself.
 */
#include <gtk/gtk.h>
#include <math.h>
#include <stdlib.h>

#define SMALLEST 12 /* row; less is a margin (10 pixels in GTK 4.14) */

static GtkWidget *view, *window, *scroller;
static GListStore *store;
static GtkAdjustment *adj;
static gboolean across, grid;
static int frames, want = 1500, gaps, run, longest, big_step;
static long binds, alive;
static GRand *rnd;
static double worst;

/* Rows are 12 to 200 pixels high, in stretches of similar ones, like photos between text. */
static int
row_size (guint n)
{
  guint block = n / 97;
  int base = block % 5 == 0 ? SMALLEST : block % 5 == 1 ? 200 : block % 5 == 2 ? 30 : block % 5 == 3 ? 44 : 90;
  return base + (n * 7) % 9;
}

static void
setup (GtkListItemFactory *f, GtkListItem *item, gpointer d)
{
  GtkWidget *l = gtk_label_new (NULL);
  gtk_label_set_ellipsize (GTK_LABEL (l), PANGO_ELLIPSIZE_END);
  gtk_list_item_set_child (item, l);
}

static void
bind (GtkListItemFactory *f, GtkListItem *item, gpointer d)
{
  GtkWidget *l = gtk_list_item_get_child (item);
  guint n = atoi (gtk_string_object_get_string (gtk_list_item_get_item (item)));
  char s[32];

  binds++;
  g_snprintf (s, sizeof s, "Row %u", n);
  gtk_label_set_label (GTK_LABEL (l), s);
  if (across)
    gtk_widget_set_size_request (l, row_size (n), -1);
  else
    gtk_widget_set_size_request (l, grid ? 70 : -1, row_size (n));
}

static void
header_bind (GtkListItemFactory *f, GtkListHeader *h, gpointer d)
{
  gtk_list_header_set_child (h, gtk_label_new ("Section"));
}

static int
in_section (gconstpointer a, gconstpointer b, gpointer d)
{
  int x = atoi (gtk_string_object_get_string ((gpointer) a)) / 23, y = atoi (gtk_string_object_get_string ((gpointer) b)) / 23;
  return x - y;
}

static void
add_items (guint at, guint n)
{
  static guint next;
  gpointer *p = g_new (gpointer, n);

  for (guint i = 0; i < n; i++)
    {
      char s[16];
      g_snprintf (s, sizeof s, "%u", next++);
      p[i] = gtk_string_object_new (s);
    }
  g_list_store_splice (store, at, 0, p, n);
  for (guint i = 0; i < n; i++)
    g_object_unref (p[i]);
  g_free (p);
}

static int
by_start (gconstpointer a, gconstpointer b)
{
  double x = ((double *) a)[0] - ((double *) b)[0];
  return x < 0 ? -1 : x > 0;
}

static void
checked (GdkFrameClock *clock, gpointer d)
{
  double page = gtk_adjustment_get_page_size (adj), value = gtk_adjustment_get_value (adj), upper = gtk_adjustment_get_upper (adj);
  static double r[4096][2];
  double at, gap = 0;
  int n = 0, all = 0;

  for (GtkWidget *w = gtk_widget_get_first_child (view); w; w = gtk_widget_get_next_sibling (w))
    {
      graphene_rect_t b;
      all++;
      if (!gtk_widget_get_mapped (w) || n == 4096 || !gtk_widget_compute_bounds (w, view, &b))
        continue;
      r[n][0] = across ? b.origin.x : b.origin.y;
      r[n][1] = r[n][0] + (across ? b.size.width : b.size.height);
      n++;
    }
  qsort (r, n, sizeof *r, by_start);
  at = 0;
  for (int i = 0; i < n; i++)
    {
      gap = MAX (gap, r[i][0] - at);
      at = MAX (at, r[i][1]);
    }
  gap = MAX (gap, MIN (page, upper - value) - at);
  if (frames++ < 3 || page < 1)
    return;
  alive += all;
  if (gap >= SMALLEST)
    {
      gaps++;
      longest = MAX (longest, ++run);
      worst = MAX (worst, gap);
      if (g_getenv ("VERBOSE"))
        g_print ("frame %d: gap %.0f of %.0f at %.0f/%.0f, %d rows, %d seen\n", frames, gap, page, value, upper, all, n);
    }
  else
    run = 0;
}

static gboolean
step (GtkWidget *w, GdkFrameClock *clock, gpointer d)
{
  static double speed = 40;
  static int mode, left, w0 = 700, h0 = 900;
  double v = gtk_adjustment_get_value (adj), top = gtk_adjustment_get_upper (adj) - gtk_adjustment_get_page_size (adj);

  if (frames >= want)
    {
      g_print ("%s: %d frames, %.1f rows filled per frame, %ld rows alive, %d frames with a gap (longest %d in a row, largest %.0f px)\n",
               (char *) d, frames, (double) binds / frames, alive / MAX (1, frames - 3), gaps, longest, worst);
      exit (longest > 1);
    }
  if (left-- <= 0)
    {
      mode = big_step ? g_rand_int_range (rnd, 0, 8) : 0;
      left = g_rand_int_range (rnd, 20, 90);
      speed = pow (10, g_rand_double_range (rnd, 0.5, 2.9)) * (g_rand_boolean (rnd) ? 1 : -1);
      if (mode == 5)
        {
          w0 = g_rand_int_range (rnd, 250, 1200);
          h0 = g_rand_int_range (rnd, 200, 740);
          gtk_window_set_default_size (GTK_WINDOW (window), w0, h0);
        }
      else if (mode == 6)
        {
          guint n = g_list_model_get_n_items (G_LIST_MODEL (store)), at = g_rand_int_range (rnd, 0, n);
          if (g_rand_boolean (rnd))
            g_list_store_splice (store, at, MIN (n - at, 300), NULL, 0);
          add_items (g_rand_int_range (rnd, 0, g_list_model_get_n_items (G_LIST_MODEL (store))), 250);
        }
      else if (mode == 7)
        {
          guint n = g_rand_int_range (rnd, 0, g_list_model_get_n_items (G_LIST_MODEL (store)));
          if (GTK_IS_GRID_VIEW (view))
            gtk_grid_view_scroll_to (GTK_GRID_VIEW (view), n, GTK_LIST_SCROLL_FOCUS | GTK_LIST_SCROLL_SELECT, NULL);
          else if (GTK_IS_LIST_VIEW (view))
            gtk_list_view_scroll_to (GTK_LIST_VIEW (view), n, GTK_LIST_SCROLL_FOCUS | GTK_LIST_SCROLL_SELECT, NULL);
        }
    }
  if (mode == 4 && left % 8 == 0)
    v = g_rand_double_range (rnd, 0, MAX (1, top)); /* the scrollbar dragged */
  else if (mode < 7)
    v += speed;
  if (v < 0 || v > top)
    speed = -speed;
  gtk_adjustment_set_value (adj, CLAMP (v, 0, MAX (0, top)));
  gtk_widget_queue_draw (view);
  return G_SOURCE_CONTINUE;
}

static void
started (GtkWidget *w, gpointer kind)
{
  g_signal_connect_after (gtk_widget_get_frame_clock (w), "after-paint", G_CALLBACK (checked), NULL);
  gtk_widget_add_tick_callback (w, step, kind, NULL);
}

int
main (int argc, char **argv)
{
  char *kind = argc > 1 ? argv[1] : "list";
  GtkListItemFactory *f;
  GtkSelectionModel *model;

  if (argc > 2)
    want = atoi (argv[2]);
  rnd = g_rand_new_with_seed (argc > 3 ? atoi (argv[3]) : 1);
  big_step = !g_getenv ("PLAIN");
  gtk_init ();
  store = g_list_store_new (GTK_TYPE_STRING_OBJECT);
  add_items (0, 5000);
  f = gtk_signal_list_item_factory_new ();
  g_signal_connect (f, "setup", G_CALLBACK (setup), NULL);
  g_signal_connect (f, "bind", G_CALLBACK (bind), NULL);
  if (g_str_equal (kind, "sections"))
    {
      GtkSortListModel *s = gtk_sort_list_model_new (g_object_ref (G_LIST_MODEL (store)), NULL);
      gtk_sort_list_model_set_section_sorter (s, GTK_SORTER (gtk_custom_sorter_new (in_section, NULL, NULL)));
      model = GTK_SELECTION_MODEL (gtk_single_selection_new (G_LIST_MODEL (s)));
    }
  else
    model = GTK_SELECTION_MODEL (gtk_single_selection_new (g_object_ref (G_LIST_MODEL (store))));

  if (g_str_equal (kind, "grid"))
    {
      grid = TRUE;
      view = gtk_grid_view_new (model, f);
      gtk_grid_view_set_max_columns (GTK_GRID_VIEW (view), 20);
    }
  else
    {
      view = gtk_list_view_new (model, f);
      if (g_str_equal (kind, "sections"))
        {
          GtkListItemFactory *h = gtk_signal_list_item_factory_new ();
          g_signal_connect (h, "bind", G_CALLBACK (header_bind), NULL);
          gtk_list_view_set_header_factory (GTK_LIST_VIEW (view), h);
        }
      if (g_str_equal (kind, "across"))
        {
          across = TRUE;
          gtk_orientable_set_orientation (GTK_ORIENTABLE (view), GTK_ORIENTATION_HORIZONTAL);
        }
    }
  scroller = gtk_scrolled_window_new ();
  gtk_scrolled_window_set_child (GTK_SCROLLED_WINDOW (scroller), view);
  adj = across ? gtk_scrolled_window_get_hadjustment (GTK_SCROLLED_WINDOW (scroller))
               : gtk_scrolled_window_get_vadjustment (GTK_SCROLLED_WINDOW (scroller));
  window = gtk_window_new ();
  gtk_window_set_default_size (GTK_WINDOW (window), 700, 740);
  gtk_window_set_child (GTK_WINDOW (window), scroller);
  g_signal_connect (view, "map", G_CALLBACK (started), kind);
  gtk_window_present (GTK_WINDOW (window));
  for (;;)
    g_main_context_iteration (NULL, TRUE);
}
