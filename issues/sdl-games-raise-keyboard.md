# SDL2 games raise the on-screen keyboard on a tap

Seen 2026-12-19 on the tablet (1.35.0) with a pygame (SDL 2.32) program on Wayland: a tap in its window brought up the on-screen keyboard over the game. SDL2 turns text input on by default (`SDL_StartTextInput` unless the app stops it), so the window enables text-input-v3 and TAWC shows the keyboard as for a text field. Games don't want it; a game that does want text calls `SDL_StartTextInput` itself.

Ideas: set `SDL_HINT_ENABLE_SCREEN_KEYBOARD=0` or `SDL_IME_SHOW_UI`-style hints in the launch env for SDL games, or have TAWC not raise the keyboard for a surface that enabled text input without ever setting a content type or cursor rectangle. Check SDL3 and X11 SDL games too.
