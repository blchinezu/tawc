# Zen and Firefox: scrolling feels less snappy than Android's apps

The user on the S23, 2026-12-27: scrolling in Zen isn't as snappy as in Android's own apps, and the page starts late on the first flick from rest, also while the display already runs at 120 Hz. Never measured on the S23 yet: that comes first, before any change.

## Measured on the tablet (Mali-G77, 120 Hz, a virtual touchscreen)

- **Start from rest:** the first moved picture of a flick comes about 70 ms after touchdown, 60 in Android's Settings list: one frame. A slow drag (600 px/s) takes 110 ms against 74, because desktop Gecko waits for twice the way: `apz.touch_start_tolerance` is 0.1 inch, Android's touch slop 8 dp is 0.05. The late start the user feels doesn't show there, not even after 10 s without any activity.
- **After lifting:** Gecko's desktop fling lets a gentle flick slide for 1.8 s, Android's list for 0.3 s; a hard one goes about half as far as in Android.
- **Catching a moving page:** it stands still for 56 to 78 ms and then stays 14 px behind the finger, since `TouchSlop` and Gecko ask for the 8 dp again. Android's lists don't (AOSP source).
- **No difference:** pages with their own touch listeners, busy pages, `touch-action`, `general.smoothScroll` (wheel and keyboard only).

## Tried and taken out again

1.66.0 and 1.66.1 (never published) set `apz.*` prefs fitted to Android's `OverScroller` and gave `wl_output` its real millimeters. That fixed the slide and the slow drag on the tablet, but on the S23 it still felt off, so the user wanted the old scrolling back (1.66.2).
