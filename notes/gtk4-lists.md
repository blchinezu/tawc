# GTK 4 lists

TAWC loads a small module, `libtawc-lists.so`, into every GTK 4 program. With it, long lists and grids scroll without filling rows again that they already have. Found with Files (2026-12-25), but it is GTK's own fault and concerns every program with a `GtkListView`, `GtkGridView` or `GtkColumnView`. GTK 4.14 (Ubuntu 24.04), 4.24.1 and GTK's development branch of that day all have it.

## The fault

GTK keeps a range of rows alive around an anchor row, one that is on screen (`gtk_list_base_set_anchor`):

- before the anchor: `round (center * align) + extra`
- after it: `center - round (center * align) + extra`

`center` is 200 for lists and 30 times the largest number of columns for grids (Files allows 20: 600). `align` is where the anchor sits in the viewport, from 0 to 1. So scrolling by a single pixel already moves the range, and when the next row becomes the anchor, `align` jumps and the range swings back. In Files' icon view, scrolled by 40 pixels per frame, 38 cells were filled in every frame and 104 when the anchor changed, where 2 on average were new; 30 were on screen, 642 alive. Each filled cell means bindings, icons, text shaping and CSS.

## The module

`gtk4lists/lists.c`. It sets `center` to 0, so the range is `extra` rows on both sides of the anchor and moves only with it, and chooses `extra` itself: after each layout it looks at the rows on screen and keeps one and a half viewports on each side, at least 8 rows and at most what GTK guarantees (200 rows, 30 grid rows).

- **No gaps.** How high rows are is known only once they are laid out. When a jump lands on much smaller rows and the viewport isn't covered, the module makes more rows and asks for another layout in the same frame, before anything is drawn (GDK repeats the layout phase while somebody asks for it).
- **Finding the two numbers.** They are in `GtkListBase`'s private data, which has no public access. The module looks for the pair by value (200 and 2; 30 * columns and columns) within the bounds of exactly that struct. Without exactly one match, or with another parent class, it leaves the list alone, so a changed GTK gets its own behaviour back and not a crash.
- **Loading.** GTK 4 has no general module variable. It loads every `lib*.so` in `<GTK_PATH>/4.0.0/immodules` when it starts, before the program makes a widget; `RootfsEnv` sets `GTK_PATH=/usr/share/tawc/gtk-4.0`, and `Gtk4Lists` puts the file there before each start (`SessionBus.start`). GTK 3 reads the variable too, but finds nothing of its version in there. The module registers no input method.
- **Build.** `gtk4lists/build.sh`, Gradle task `buildGtk4Lists`, like `imtawc/`: GLib's headers from the host, stubs to link with, no GTK 4 headers.

To compare with GTK alone, start the program with an empty `GTK_PATH`.

## Tests

`gtk4lists/test.sh [FRAMES] [SEED...]` runs `cover.c` on the PC, in a Debian sid container with a headless Weston: lists, grids, lists with sections and horizontal lists with rows of 12 to 200 pixels, scrolled, jumped, resized and changed at random, with a check after every frame that rows cover the whole view. Run it after changes to the module and when the distros get a new GTK. 2026-12-25, 54,000 frames with GTK 4.24.1: 2 frames with a gap with the module (at most 16 pixels, in the list with sections), 3 with GTK alone (a whole viewport). GTK 4.14: none with either.
