# Drag and drop

Added 2026-12-17 (1.25.0). Before that every drag was refused: smithay's default `dnd_requested` cancels the source.

## Drags

Smithay's `DnDGrab` does the protocol (`wl_data_device`, and XDND for X11 apps). TAWC's part is `compositor/src/dnd.rs`:

- `dnd_requested` installs the grab, for a drag that began with the pointer or with a touch. `TawcState::dnd` holds the host, the icon and where the pointer is.
- `render_frame` draws the icon surface on top of the host. It is not in a shared window's picture, like the mouse pointer.
- During a drag, motion goes to the window under the pointer (`pointer_motion_to`), not to the one the button went down in. Windows of one host only: each TAWC window is its own Android window, and dragging between those would need Android's own drag and drop.
- When Android takes the input away (`ACTION_CANCEL`), `dnd::cancel` ends the drag without a drop.
- A menu that asks for a popup grab during a drag doesn't get the pointer grab, which would end the drag.

`PointerFocus` (`pointer_focus.rs`) is a surface plus the X11 window behind it, because smithay's XDND code is on `X11Surface`. Smithay starts X11 drags itself when an X11 window takes the XDND selection; there is no `dnd_requested` for them and `TawcState::dnd` stays `None`. The X11 app draws the picture itself, in an override-redirect window that names no parent; `assign_host_for_x11` puts those on the X11 app in front (they used to get an Android window of their own, which took the drag away).

## Dragging with a finger

Pointer emulation "Hover" (the default, [input.md](input.md)): a finger that rests 500 ms and then moves 16 logical px becomes a mouse drag. Moving earlier is a swipe, as before. "None" has no such gesture (apps get pure touch), and "Full" drags with every swipe.

The gesture is TAWC's because apps often have none: Firefox starts drags from touch only on Windows and macOS (`eMouseTouchDrag`). Chromium does it itself on a long press, with the touch; `dnd_requested` takes that too, and the gesture then stays out of it. X11 windows are left out: an app without touch support gets a mouse from Xwayland for every touch already (a plain swipe drags), and ending its touch would click. X11 apps that do know touch can't drag with a finger.

What happens (`hold_drag.rs` decides, `event_loop.rs` acts):

1. The app's touch is cancelled (`wl_touch.cancel`).
2. The long press usually opened a menu, or is about to (Firefox on the tablet: 680 to 710 ms after the finger went down, so the press waits until 900 ms). Popups that weren't there when the finger went down are closed first, because with a menu open a press only closes the menu.
3. Once it is gone, the left button goes down where the finger first was, and the pointer follows the finger. Whether that drags an item, selects text or moves a slider is up to the app. On text in Firefox it drags the word the long press selected.

Known cost: a page that handles touch itself (a canvas) gets a mouse instead after the finger rested half a second.

## Traps

- **Closing the menu.** A popup with a grab is the compositor's to dismiss (GTK). Firefox opens its menus without one; after a bare `popup_done` it still counts the menu as open and swallows the next press. So TAWC sends Escape and waits until the popup is gone. For the same reason a press outside a menu ends only popup grabs (`end_popup_grab_if_outside`); other popups are the app's to close on that press, as on any desktop. This also fixed Firefox's menu button needing a second tap (until 1.25.3).
- **Where the menu is.** With Firefox's tab preview open, a tab's menu is a subsurface inside the preview's popup, and the preview itself takes no input. `takes_input` looks at the whole tree.
- **`wl_touch.cancel`.** Smithay's `TouchHandle::cancel` sends nothing when no event came since the last frame. TAWC ends every event with a frame, so `hold_became_drag` sends one more motion first.
- **The end of a touch drag.** Smithay's grab doesn't pass the finger's lift on. An X11 app then never drops, and Chromium ignores the next touch, so `touch_up` sends it once more.
- **A pointer at rest.** Nobody sends `enter` for a drag that starts under a resting pointer; `dnd_requested` sends a motion.

## Testing

`rustc --edition 2021 --test compositor/src/hold_drag.rs` for the gesture's decisions. By hand over adb: `input touchscreen motionevent DOWN/MOVE/UP` with a pause after DOWN. `input draganddrop` rests only 400 ms, too short. `input mouse motionevent` works too (it leaves the button mask empty, which `CompositorActivity` takes as held).

Checked on the Lenovo tablet 2026-12-17 (1.25.10): Firefox's bookmarks, folder and tabs, HTML drag and drop, text, slider and canvas, by finger and by mouse; Chromium (its own finger drags); Firefox as an X11 app, with and without touch support; Android cancelling each kind. Files: a file into a folder, with 1.26.0 (before, it refused every write, see [tawcroot/status.md](tawcroot/status.md) "More `/proc` shadows"). One tab drag out of about 16 did nothing, not reproduced.
