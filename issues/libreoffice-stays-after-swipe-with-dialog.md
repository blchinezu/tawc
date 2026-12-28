# LibreOffice stays after it was swiped away with a dialog open

Swiped away in recents while Impress shows its "Select a Template" dialog: TAWC asks both windows to close, both go, but `soffice.bin` doesn't end. Without a window it is paused after 10 s and stays until it is opened again (then it is reused and works), Task manager's Stop or Exit. Once it is in that state, later swipes don't end it either. With the dialog closed first it ends within 2 s. Tablet, `Test`, 1.71.16, 2026-12-28.

`SwipedWindows` only ends a program whose window stays (notes/multi-activity.md "Lifecycle"). Ending every program that is left without a window would hit those that go on on purpose (Easy Effects, media players, servers).

Idea: close dialogs first and their parent after they are gone, or end a program by SIGTERM when its last window was swiped away while it had a dialog open.
