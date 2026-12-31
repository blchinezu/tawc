# Text Input

## Overview

Text input bridges Android's `InputConnection` API and Wayland's `zwp_text_input_v3` protocol. Both are designed around the same concepts (composing text, committing text, deleting surrounding text, content type hints), but differ in details that the compositor must translate correctly.

## Protocol: zwp_text_input_v3

Text-input-v3 is a double-buffered, serial-synchronized protocol.

**Client → compositor (requests), applied atomically on `commit`:**
- `enable` / `disable`: Whether client wants IME input. Enable resets ALL associated state.
- `set_surrounding_text(text, cursor, anchor)`: UTF-8 text around cursor, byte offsets. A client may send an offset inside a character or past the end; `text_offset.rs` moves it back to where the text can be cut, and everything that slices a client's text goes through it.
- `set_text_change_cause(cause)`: Why text changed — `input_method` (IME did it) or `other` (user touch, arrow keys, etc.).
- `set_content_type(hint, purpose)`: What kind of text field.
- `set_cursor_rectangle(x, y, w, h)`: Cursor position in surface coords.
- `commit`: Atomically applies all pending requests. Compositor counts these.
- `show_input_panel` (version 2, not double-buffered): the user tapped a text field, so the client asks for the keyboard. See "Programs that ask for the keyboard".

The compositor offers version 2, generated from `compositor/protocols/text-input-unstable-v3.xml` (wayland-protocols main; the `wayland-protocols` crate 0.32.12 only has version 1). Of its additions we use `show_input_panel` and the `on_screen_input_provided` hint (the client has its own keypad, so no keyboard). `hide_input_panel` and `set_available_actions` are ignored, `language`, `action` and `preedit_hint` are never sent; GTK then underlines the preedit as before.

**Compositor → client (events), applied atomically on `done`:**
- `enter(surface)` / `leave(surface)`: Text input focus.
- `preedit_string(text, cursor_begin, cursor_end)`: Composing text preview. cursor_begin/cursor_end are byte offsets — when equal, shown as a caret; when different, shown as highlight.
- `commit_string(text)`: Final text to insert.
- `delete_surrounding_text(before_length, after_length)`: Bytes to delete. Relative to cursor position from client's last `set_surrounding_text`. Emitted ONLY in the same `done()` cycle as a `commit_string` / `preedit_string` (Gboard's `setComposingRegion` replace pattern) — see "Why standalone deletion is a key event" below.
- `done(serial)`: Apply all pending events. Serial = number of client commits seen.

**Done event application order (critical):**
1. Replace existing preedit string with the cursor.
2. Delete requested surrounding text.
3. Insert commit string with the cursor at its end.
4. Calculate surrounding text to send.
5. Insert new preedit text in cursor position.
6. Place cursor inside preedit text.

**Serial synchronization:**
- Compositor counts client `commit` requests per instance.
- `done(serial)` carries this count.
- Matching serial: client updates its state normally.
- Mismatched serial: client still applies text changes, but defers state updates until a matching serial arrives.

**State lifecycle:**
- `enable` resets all state from the previous cycle (surrounding text, change cause, content type, cursor rectangle, AND compositor-side preedit/commit/delete state).
- After `enter` event or committed `disable`: all state is invalidated.

### wl_keyboard requirement

Firefox won't send text-input-v3 `enable` unless the seat has keyboard capability and the surface has keyboard focus. The seat must advertise keyboard capability (`seat.add_keyboard()`) and send `wl_keyboard.enter` to the focused surface.

### Why standalone deletion is a key event

Wayland's `delete_surrounding_text` is defined relative to "the current cursor index from the client's last `set_surrounding_text`." Clients that enable text-input but don't push surrounding text — terminals are the canonical case (VTE under Wayland brings the soft keyboard up but holds no editable buffer behind the prompt) — close the connection if you send it to them, since the cursor index it references is undefined for them. The integration test `text_input::test_surroundingless_client_uses_keyboard_for_backspace` exercises this shape against `wayland-debug-app text-input-no-surrounding`.

The IC translates standalone `deleteSurroundingText(N, M)` into N×Backspace + M×Forward-Delete `wl_keyboard` events at the source, before the JNI call — `TawcInputConnection.deleteSurroundingText`. UTF-16-unit counts become user-perceived-character counts via `unitsToKeyPlan` (uses `Character.codePointCount` on the Editable mirror around `wireCursor`), so an emoji surrogate pair → one Backspace, not two. When the Editable is empty (terminal-like clients, no mirror to consult) the unit counts pass straight through — exact for ASCII, which is the only case where an empty mirror coexists with a non-zero unit count.

The combined commit-or-preedit-WITH-delete path (Gboard's `setComposingRegion` + `commitText`/`setComposingText` "tap to retype") still uses the protocol's `delete_surrounding_text` event in the SAME `done()` as the `commit_string` / `preedit_string`. Splitting that into BS keys + commit_string would let the client fire `set_surrounding_text(cause=other)` between the two — which the compositor's preedit-clearing logic interprets as "the user moved the cursor, drop the IME's preedit," undoing the commit. The protocol path keeps it atomic.

Open trade-off: the combined path still vulnerable to the same crash as standalone delete if a surrounding-less client (e.g. terminal) is the one receiving the `setComposingRegion` + replace flow. Gboard does that on tap-to-retype of typed words; in a terminal the user would have to tap-select a typed word to trigger it, which is rare. Tracked as a follow-up — proper fix needs the compositor to suppress the preedit-clear when the cause=other event is the echo of its own freshly-emitted Backspaces.

### Keys also sent as wl_keyboard events

- **Enter** (evdev KEY_ENTER=28): real key event required for single-line fields (URL bars) which ignore `commit_string("\n")`. Gboard sends this both via `sendKeyEvent(KEYCODE_ENTER)` and via `commitText("\n")` — the JNI layer reroutes the latter to the same key path.

### Not needed

- **zwp_input_method_v1/v2**: For when a separate Wayland client acts as the IME.
- **virtual-keyboard-unstable-v1**: For injecting keystrokes from a Wayland client.

## Android Side: InputConnection

### Android 36 InputConnection audit

Audited against `compileSdk = 36`. `scripts/check-inputconnection-audit.sh`
compares the SDK's `javap android.view.inputmethod.InputConnection`
surface against a pinned method list; update this table and the script
together when the SDK changes.

| InputConnection method | Class | TAWC decision |
|---|---|---|
| `beginBatchEdit()` | batch | Explicitly accepted. Keeps BaseInputConnection batch state; each TAWC edit still emits its own Wayland `done` today. |
| `endBatchEdit()` | batch | Explicitly accepted. See `beginBatchEdit()`. |
| `clearMetaKeyStates(states)` | non-text action | Rejected (`false`). No TAWC meta-key mirror exists behind the IC. |
| `closeConnection()` | lifecycle | Clears the active IC if this instance owns it, then delegates to base. |
| `commitCompletion(info)` | text mutation | If `info.text` exists, delegates to `commitText(text, 1)`. Null text returns `false`. |
| `commitContent(info, flags, opts)` | rich content | Rejected (`false`). No text-input-v3 equivalent. |
| `commitCorrection(info)` | text mutation | Requires valid offset, old text, and mirror old-text match; delegates to `replaceText`. |
| `commitText(text, pos)` | text mutation | Emits optional atomic delete for marked committed regions, then `commit_string(text)` + `done`. Null text, unsupported cursor positions, or unrepresentable composing-region replacements return `false` before base mutation. |
| `commitText(text, pos, attr)` | text mutation | Delegates to `commitText(text, pos)`; TAWC ignores styling attributes. |
| `deleteSurroundingText(before, after)` | text mutation | Negative counts return `false`; otherwise updates base Editable and emits Backspace/Delete `wl_keyboard` events. |
| `deleteSurroundingTextInCodePoints(before, after)` | text mutation | Negative counts or missing Editable return `false`; converts code point counts to UTF-16 counts around the wire cursor, then uses `deleteSurroundingText`. |
| `finishComposingText()` | text mutation | Delegates to base, emits `nativeFinishComposingText`; compositor commits tracked preedit or no-ops if none. |
| `setComposingRegion(start, end)` | local annotation | Delegates to base. Marks committed mirror text so the next commit/preedit can emit an atomic delete if representable. |
| `setComposingRegion(start, end, attr)` | local annotation | Delegates to `setComposingRegion(start, end)`; TAWC ignores styling attributes. |
| `setComposingText(text, pos)` | text mutation | Delegates to base, then emits optional atomic delete plus `preedit_string(text)` + `done`. Null text is treated as empty preedit. Unsupported cursor positions or unrepresentable composing-region replacements return `false` before base mutation. |
| `setComposingText(text, pos, attr)` | text mutation | Delegates to `setComposingText(text, pos)`; TAWC ignores styling attributes. |
| `replaceText(start, end, text, pos, attr)` | text mutation | Requires an in-bounds range containing the wire cursor; emits atomic delete plus `commit_string(text)`. Non-representable ranges return `false` before base mutation. |
| `setSelection(start, end)` | local cursor | Rejected (`false`) unless the requested selection already matches the Editable selection. text-input-v3 cannot move the client cursor, so TAWC must not accept mirror-only cursor movement. |
| `performEditorAction(action)` | non-text action | Emits Enter as a `wl_keyboard` key. |
| `sendKeyEvent(event)` | non-text action | Key-down events become `wl_keyboard` key events; key-up events return `true` and are ignored to avoid double processing. Modifiers are the exception: one goes out as a tap at its key-up, and only if no other key came in between (`LoneModifier`). Shortcuts of other programs are taken out first ([shortcuts.md](shortcuts.md)). |
| `performContextMenuAction(id)` | editor command | Rejected (`false`). Cut/copy/paste/select-all would otherwise be mirror-only or incomplete. |
| `performPrivateCommand(action, data)` | private command | Rejected (`false`). No TAWC command namespace. |
| `performSpellCheck()` | IME command | Rejected (`false`). Spellcheck is an IME/editor service, not representable in text-input-v3. |
| `reportFullscreenMode(enabled)` | status | Rejected (`false`). TAWC uses `IME_FLAG_NO_FULLSCREEN` and has no extracted fullscreen editor. |
| `requestCursorUpdates(mode)` | cursor monitoring | Rejected (`false`). Cursor geometry is not currently reported back through Android's cursor-update API. |
| `requestCursorUpdates(mode, filter)` | cursor monitoring | Rejected (`false`). See `requestCursorUpdates(mode)`. |
| `requestTextBoundsInfo(bounds, executor, consumer)` | query/cursor geometry | Default unsupported behavior; no TAWC text bounds provider. |
| `setImeConsumesInput(consumes)` | status | Rejected (`false`). TAWC does not track this Android-side hint. |
| `performHandwritingGesture(gesture, executor, consumer)` | handwriting | Default unsupported behavior. No text-input-v3 equivalent. |
| `previewHandwritingGesture(gesture, cancellation)` | handwriting | Default unsupported behavior. No text-input-v3 equivalent. |
| `getTextBeforeCursor(n, flags)` | query | Served by BaseInputConnection's Editable mirror. |
| `getTextAfterCursor(n, flags)` | query | Served by BaseInputConnection's Editable mirror. |
| `getSelectedText(flags)` | query | Served by BaseInputConnection's Editable mirror. |
| `getSurroundingText(before, after, flags)` | query | Served by BaseInputConnection's Editable mirror. |
| `getExtractedText(request, flags)` | query | Served by BaseInputConnection's Editable mirror. |
| `getCursorCapsMode(reqModes)` | query | Served by BaseInputConnection's Editable mirror. |
| `getHandler()` | threading | Inherited base behavior. |
| `takeSnapshot()` | query | Default snapshot behavior; TAWC has no custom snapshot provider. |

### sendKeyEvent mapping

Every Android `KeyEvent` we recognise becomes a real `wl_keyboard` event
(text-input-v3 has no key-event channel). Soft-IME `sendKeyEvent` uses
`TawcInputConnection` and usually emits a synthesized press+release pair.
Hardware keys use focused `SurfaceView.onKeyDown` / `onKeyUp` callbacks and preserve real
down/up state. Translation lives in
`compositor/src/keymap.rs::android_to_evdev` and covers:

- editing: Backspace, Delete, Enter, Tab, Escape, Space
- navigation: arrows, Home/End, PageUp/Down, Insert
- modifiers/locks: Shift/Ctrl/Alt/Meta (L+R), CapsLock, NumLock, ScrollLock, Pause, SysRq
- F1–F12, A–Z, 0–9, common punctuation, full numpad

`commitText("\n")` is intercepted in `nativeCommitText` and routed through
the same `KEY_ENTER` path — Gboard sends Enter that way. Anything outside the
table (media keys, gamepad buttons, Android-specific BACK/HOME/MENU) is left
to Android on the hardware path and logged/dropped on the IME path.

### BaseInputConnection and Editable

`TawcInputConnection` extends `BaseInputConnection(view, true)` (fullEditor=true), which maintains an internal `Editable` buffer. The IME (Gboard, OpenBoard, etc.) queries this buffer via `getTextBeforeCursor`, `getTextAfterCursor`, and `getExtractedText` to drive predictions, autocorrect, and word-boundary detection. **The Editable must mirror the Wayland client's actual text** for those features to work — otherwise the IME's internal model drifts from reality and autocorrect/composing/delete operate on the wrong positions.

We keep the Editable in sync via two channels:

1. **Outbound (Android → Wayland):** representable edit methods validate the request, update the Editable through `BaseInputConnection`, then forward the matching operation to the compositor. Unsupported or non-representable mutations return `false` before touching the Editable. This keeps the Editable's prediction tied to an operation the Wayland client should also see.

2. **Inbound (Wayland → Android):** when the focused client commits a `set_surrounding_text`, the compositor derives the focused surface's `activityId` and calls reverse-JNI `onUpdateEditableText(activityId, text, selStart, selEnd, authoritative)`. Kotlin looks up that Activity and replaces its active `TawcInputConnection` Editable only if the IC still targets the Activity's `SurfaceView`. This catches:
   - Cursor moves caused by user touch / arrow keys (`change_cause=other`)
   - Editor-side text changes (autocomplete in Firefox URL bar, paste, undo, mid-stream insertions)
   - Drift between what we sent and what the client actually applied

Without (2), the IME's text model silently desyncs after the first non-IME cursor move and every later operation lands at the wrong position. The activity id on the reverse-JNI call prevents a stale surrounding-text update from an old/background client from mutating the current foreground IC.

**Mid-composition echoes are ignored.** While the IC's own outbound preedit is active (`activePreeditUtf16Length > 0`), `updateFromCompositor` drops non-authoritative reports entirely. They are the client echoing the edit we just sent, and Qt/KTextEditor (Kate) even include the preedit in the reported text — KTextEditor renders preedit by inserting it into the document buffer, so Qt's surrounding-text query sees it (violating the protocol's "excluding preedit" rule). Mirroring such an echo removed the Editable's composing span and pushed `IMM.updateSelection(…, -1, -1)` ("composition ended") at the IME; Gboard reacts to that with a defensive `finishComposingText`, force-committing every keystroke's preedit — typing "hello" in Kate yielded `he hel hell hello hello`. During composition the IME owns the editor model; genuine drift is reconciled by the report that follows composition end (commit/finish reset `activePreeditUtf16Length`). Coverage: `text_input::test_preedit_echo_client_*` against `wayland-debug-app text-input-echo-preedit`.

The compositor marks a report `authoritative` (must apply even mid-composition) when either:
- `cause=other` — the protocol's explicit out-of-band-change signal (user click, arrow keys); dropping the composition is then correct; or
- it belongs to an **enable cycle** (`just_enabled`, including the synthesized empty sync when the client enables without reporting). Enable resets all instance state, so an echo is structurally impossible — and the IC's preedit-active flag can be stale from a previous field, because text-input `leave`/`enable` reset only compositor-side state. Without this bit, a focus change to a new window mid-composition would suppress the fresh field's initial resync and a live IME could commit its in-flight word into the wrong window.

Known residual race (accepted): if the IME ends the composition while the echo of its last preedit update is still in flight, the flag is already 0 when the stale echo lands, so it is mirrored for one beat (including a spurious `-1,-1`); the client's post-commit report follows on the same ordered path and corrects it, and delta-bearing edits are cursor-gated in the window, so no corruption is constructible. Also note text-input-v3 offers no serial on client reports, so serial-based staleness detection is not an option; a content-compare against the expected echo is the upgrade path if this race ever bites.

Related invariant caveat: for Qt-style clients, the compositor's stored `state.surrounding` contains preedit-polluted text while a preedit is outstanding — see the `SurroundingText` doc comment in `compositor/src/text_input.rs` before adding consumers.

With `fullEditor=true`, `mFallbackMode=false`, so `sendCurrentText()` is a no-op — calling `super` does NOT cause duplicate input via key events.

### Showing/hiding the keyboard

- When the focused text input instance is enabled and has a host Activity: `onShowKeyboard(activityId)` → the matching Activity's `showKeyboardFromCompositor()`. That is a request, not a show: see "The keyboard waits for a tap".
- When that target disappears or disables text input:
  `onHideKeyboard(activityId)` → matching Activity's
  `InputMethodManager.hideSoftInputFromWindow()`.
- Keyboard visibility is tracked as `keyboard_target`, the `ActivityId` and
  which taps may raise it, not as a process-global boolean. Retargeting from one Android task to
  another emits `hide(old)` + `show(new)` even if text input remains
  logically enabled.
- `CompositorActivity` opts into edge-to-edge drawing, so it must apply
  `WindowInsetsCompat.Type.ime()` itself. The IME inset is folded into the
  `SurfaceView` padding even in compositor fullscreen mode; that shrinks the
  Android surface and sends a Wayland configure instead of letting clients draw
  under the soft keyboard. The Activity also sets `stateHidden|adjustResize`:
  the compositor asks for the keyboard explicitly when a Wayland text-input
  instance enables, so Android should not auto-show it merely because the
  focused `SurfaceView` is an IME-capable editor.
- `NativeBridge.pendingKeyboardShownByActivity` is sticky by Activity:
  it records show/hide requests that arrive before that exact
  `CompositorActivity` registers with `CompositorService`, then replays
  only that Activity's pending show on registration and again when the
  Activity gains window focus. Required because clients that map + enable
  text-input faster than Android brings the Activity up (lxterminal/VTE
  was the canonical case) would otherwise see the show request no-op and
  the IMM would never call `onCreateInputConnection`.

### The keyboard waits for a tap

Programs enable text input by themselves: Firefox focuses its address bar at start, a page focuses its search box, a terminal enables it as soon as it has focus. Raising the keyboard for each of those took half the screen unasked and resized the window in the middle of a launch. So the compositor's show request only raises the keyboard when the user is behind it (`KeyboardGate`, one per `CompositorActivity`, pure and covered by `KeyboardGateTest`):

- the request comes within 600 ms of a touch or click on the window (the tap focused the field);
- or within 500 ms of the keyboard going down on this Activity (the program moved between fields while the user types);
- or the user taps while the request stands, and it still stands 250 ms after the finger lifts. The wait is there because a tap elsewhere moves focus away only after the lift (Firefox synthesizes the click then), and the hide must win. This path also brings back a keyboard the user closed by hand, which Android does not report.

A program with "Show the keyboard at start" on its "Keyboard and touch" page ([levels.md](levels.md)) skips the wait at launch: `KeyboardGate.showAtStart`, set from the launch, raises the keyboard for any request before the first touch on the window, unless no text field is in sight (`NEVER`). The first touch ends it.

A tap is one finger (or the primary mouse button) down and up within the touch slop; a drag or a pinch never raises the keyboard. `keyboard_target` follows the focused enabled instance, and the hide path is not gated. Known cost: with a field focused, a tap on a toolbar button that leaves focus in the field raises the keyboard too (before this, it was simply always up).

### Programs that ask for the keyboard

"Any tap while a text field is enabled" is wrong for GTK 4 (seen with 4.24): an app with type-to-search gives its window an input interceptor (`gtk_editable_set_input_interceptor`), which focuses the hidden search field's IM context for the whole window. So System Monitor, and the preferences window of Files, enable text input with no text field in sight, and every tap raised the keyboard (reported on the S23, 2026-12-16).

The caret rectangle alone can't tell: it is 0 by 0 until the search field was used, and keeps its last place afterwards. But GTK binds text-input version 2 and sends `show_input_panel` when a finger or pen taps one of its text widgets and when a search bar opens. So `onShowKeyboard` carries when the keyboard may come up (`KeyboardRaise` in text_input.rs, the constants in `KeyboardGate`):

- `TAP`, any tap or click: version 1 clients (Firefox, GTK 3, Qt 6) with a field, as described above.
  A version 1 client that enabled without describing a field (no text, content type or caret since) counts as not enabled, so the keyboard goes down and stays down. Qt 6 enables on every `enter`, whatever has focus, and sends the rest only for a real text field; before 1.47.5 every tap in Easy Effects raised the keyboard. Leaving a field, Qt stays enabled too and reports a caret of 0 by 0 and empty text: that counts as no field again, only after a caret with a size in the same enable cycle, so a client that starts with an empty rectangle is not affected.
  SDL enables text input by itself for every program, games included, and never describes a field: it always sends a content type of normal text, on sdl2-compat with the hint "multiline", so those two count as describing nothing (a program on SDL 3 that asks for text adds spell checking and capitals). Up to 1.51 every tap in a game raised the keyboard. Its own enable is part of how it handles keyboard focus (all of SDL 2, classic and sdl2-compat; classic SDL 2 also enables once at its start), so when focus moves the compositor sends an `xdg_wm_base.ping` right behind the focus events. Programs handle events in order: an enable before the pong is SDL's own, one after it is the program's (`SDL_StartTextInput`), however slowly it loads (`FocusReply` and `TextWish`, text_wish.rs). SDL enables again by itself when focus comes back, so what the program asked for holds until it disables with focus. A text rectangle (`SDL_SetTextInputRect`) counts as a field too. Left over: a program on sdl2-compat that wants text from the start, or starts it without having stopped it before, sends nothing that could be told apart; "Keyboard button: Always" in Edit program is the way there (Automatic shows no button over a Wayland window).
- `CLICK`, only a mouse click: a version 2 client with a caret. GTK doesn't ask for mouse clicks.
- `NEVER`: a version 2 client without a caret.
- `ASKED`, one moment: the client sent `show_input_panel`. Raises it now.
- `CARET`, one moment: the caret showed up or moved, in a version 2 client that never asked so far. Raises it within 600 ms of a touch. The preferences window of Files needs this: its search opens without asking (libadwaita opens the bar itself). An unchanged place is GTK repeating a field that is gone. Once a client asks, caret moves stop counting: GTK also reports them while a search bar slides shut.

When a touch moves focus while the keyboard is up, it stays up for the 250 ms of the tap wait and then goes down unless the program asked: up for a tap into another field, down for a tap that closed the search. Known costs: in a window whose search opens without asking, opening it again with the caret at the same place takes a tap into the field; with a mouse, after the search was used once, a click anywhere in such a window still raises the keyboard.

Tests are not gated: `ImeOutput.waitsForTap` is true only for `RealImeOutput`, so `RecordingImeOutput` still sees every request at once.

### Cursor change notification

`updateFromCompositor` (the inbound channel above) **always** calls `InputMethodManager.updateSelection(view, sel, sel, -1, -1)` immediately after replacing the Editable. The IMM call carries `composingStart=composingEnd=-1`, which tells the bound IME there's no preedit annotation on the editor side — exactly what's true post-replace. This single call covers both jobs:
- For `change_cause=input_method` it just keeps Gboard's IMM-cached selection in step with our predictions (rare desync, but cheap to keep clean).
- For `change_cause=other` it makes Gboard drop its in-flight composing region and re-query the editor — without this, autocorrect, predictions, and word boundaries silently land at the wrong position after a tap.

There is no separate compositor → Android `onUpdateSelection` reverse-JNI call: `updateFromCompositor` is the only path, and it's always the right one because the IMM update only makes sense when the Editable was just replaced anyway.

## Architecture

### State Model

Per text-input instance, the compositor tracks:

1. **Serial counter** (`commit_count`): Number of client commits processed.
2. **Pending state** (applied on next commit): enable/disable, surrounding text, change cause.
3. **Current (committed) state**: enabled flag, surrounding text.
4. **Compositor-side tracking**: current preedit text sent to client (needed for `finishComposingText`).

State is properly double-buffered: pending fields are stored when requests arrive and applied atomically on `commit`, per the protocol spec. The `enabled` flag is per-instance, not global.

### Data Flow

```
Android Gboard (IME)
     ↓
InputConnection callbacks (TawcInputConnection.kt)
  - Validates each mutation, then calls super when the operation is representable
  - deleteSurroundingText: unitsToKeyPlan → emitKeys → nativeSendKeyEvent
    (and STOP — no nativeDeleteSurroundingText, see "Why standalone deletion is a key event")
  - commitText/setComposingText with computeReplaceDeltas() != 0:
    nativeCommitText(text, before, after) / nativeSetComposingText(text, before, after)
    — the deletes ride atomically with the commit/preedit on the wire
  - Plain commitText/setComposingText/finishComposingText: corresponding native call
     ↓
TextInputEvent enum + calloop channel (KeyPress / CommitString / SetPreeditString / FinishComposingText)
     ↓
Event loop source (event_loop.rs)
     ↓
If KeyPress: send wl_keyboard key event (press + release)
Else: text_input_state.handle_android_event()
     ↓
Protocol events to client:
  - preedit_string(text, cursor_begin=len, cursor_end=len)
  - commit_string(text)
  - delete_surrounding_text(byte_before, byte_after) — only with a same-cycle commit/preedit
  - done(serial)
     ↓
Wayland client (Firefox) applies per done ordering
     ↓
Client sends back: set_surrounding_text + set_text_change_cause + commit
     ↓
Compositor processes commit:
  - Stores surrounding text (double-buffered)
  - Pushes activity-scoped Editable + IMM update via updateFromCompositor (single round-trip)
  - If change_cause=other AND we had a tracked preedit: emit preedit_string(None) + done
  - Updates keyboard visibility
```

### Reverse Channel: Compositor → Android

| Trigger | Android action |
|---|---|
| Focused enabled instance has activity target (via `sync_keyboard_target`) | `onShowKeyboard(activityId)` → matching Activity's `InputMethodManager.showSoftInput()` |
| Focused target disables/disappears | `onHideKeyboard(activityId)` → matching Activity's `InputMethodManager.hideSoftInputFromWindow()` |
| Focused client commits a `set_surrounding_text` (any cause) | `onUpdateEditableText(activityId, text, selStart, selEnd, authoritative)` → matching Activity's `TawcInputConnection.updateFromCompositor(...)` — replaces Editable contents and selection AND pokes `IMM.updateSelection` so the IME drops any composing region. Ignored while the IC's own preedit is active unless `authoritative` (cause=other or enable-cycle report — see "Mid-composition echoes are ignored") |
| Resolved EditorInfo for the focused instance changes | `onContentTypeChanged(activityId, inputType, imeFlags)` → matching Activity `restartInput`, so the next `onCreateInputConnection` carries the new fields |

### Input Focus

Keyboard focus and text-input-v3 focus are conceptually one thing — "the surface receiving input from the user". Both move together through the single `TawcState::set_input_focus(target)` helper. Every place that previously updated only one of them was a latent drift bug; the helper is now the only entry point.

Call sites: `FocusChanged` (Android Activity gains/loses focus), the frame-timer cleanup (focused toplevel died), `new_toplevel` (a fresh toplevel landed on the foreground host), and `TouchEvent::Down` (user tapped — moves focus to the target surface before delivering the touch).

## Implementation Notes

### Cursor movement during preedit

Touch events choose a Wayland input target and are delivered as touch events. They do not commit or finish text input preedit. A touch can scroll, hit a button, start a gesture, or be ignored; committing preedit before the client reports an editor-state change guesses at user intent and can desync the Android IME from the Wayland client.

When a client actually moves the cursor or changes text outside IME control, it reports the new state with `set_surrounding_text` plus `set_text_change_cause(cause=other)`. At that point the compositor clears its tracked `current_preedit` and, if needed, sends `preedit_string(None) + done` so the client stops rendering stale preedit at the new cursor. The pending preedit is not committed: by the time `cause=other` reaches us, text-input-v3 has no way to insert text at the old cursor.

### finishComposingText

Android's `finishComposingText()` means "commit the current composing text as-is." We track the last preedit text sent to each instance (`current_preedit`). On finishComposingText with a tracked preedit, we send `commit_string(tracked_preedit)` + `preedit_string(None)` + `done`. Without this, the composing text would just vanish. If no preedit is tracked, the event is stale and no-ops.

**`current_preedit` must be cleared when the Wayland client commits a `set_surrounding_text` with `cause=other`.** A non-IME cursor move (user touch, arrow keys) means the client's view has changed independently. If we keep our `current_preedit` tracking, a subsequent `finishComposingText` from the IME (which it issues defensively after cursor moves) re-commits the preedit at the new cursor — and "words randomly reappear" in the editor. Cause=other is the explicit signal from the protocol that stale preedit must be abandoned.

### setComposingRegion + setComposingText (Gboard's "tap to retype")

Android's IME can mark already-committed text as a composing region via `setComposingRegion(start, end)`. The bytes stay in the editor's buffer; only the IME's annotation changes. The next `setComposingText("...", 1)` *replaces* that region with the new preedit.

Wayland's text-input-v3 has no equivalent — preedit is overlay, not a span over committed text. To bridge, `TawcInputConnection` tracks a `composingRegionIsPreedit` flag:

- `setComposingText(text)` → flag = `true` (the new region IS the new Wayland preedit).
- `setComposingRegion(start, end)` → flag = `false` (the marked region is committed text on Wayland).
- `commitText` / `finishComposingText` / `updateFromCompositor` → flag = `false` (no region after).

When the next `setComposingText` or `commitText` runs and the flag is `false`, the IC computes (before, after) UTF-16 unit deltas around the cursor that span the existing composing region. These deltas travel as extra parameters on `nativeSetComposingText` / `nativeCommitText`. The compositor emits `delete_surrounding_text(before_bytes, after_bytes)` first, then the new preedit/commit string, all in one `done()` cycle. Without this delete the original word stays in committed text and the replacement becomes a duplicate.

This only works when the cursor is *inside* the composing region — Wayland's `delete_surrounding_text` deletes around the cursor. IMEs typically pick a region that contains the cursor (the word at the click location), so the constraint is rarely violated. When the cursor sits outside the region, the IC rejects the edit before mutating the Editable; there is no mirror-only fallback.

Standalone `deleteSurroundingText` (Gboard's plain Backspace) does NOT come through this path — see "Why standalone deletion is a key event" above.

### Cursor synchronisation gate on delta propagation

The wire-side `delete_surrounding_text` is relative to the *Wayland client's cursor*, not the Editable's. Our IC computes deltas against the Editable cursor; the two have to agree for the deltas to land on the right bytes.

They desync in two ways:

**1. The IME tries to move the Editable cursor via `setSelection`.** Wayland text-input-v3 has no "move the cursor" request, so TAWC rejects `setSelection` unless it is already a no-op. Accepting it would make the Editable say cursor=N while the client still has cursor=M. If a committed composing region later cannot be represented around the current wire cursor, `commitText` / `setComposingText` return `false` before mutating the Editable. There is no fallback insertion path.

**2. The Wayland buffer's cursor moves past the client's reported context.** GTK's `set_surrounding_text` is allowed to be a "context window" — it can report the full text with a cursor before trailing newlines when the real cursor is on a fresh empty line. After we send `commit_string("\n")`, the wire cursor advances by one but GTK's next `set_surrounding_text` may report the old line cursor. The IC tracks `wireCursor` separately from `lastSyncedCursor`: it is reset from client reports, except for the immediate echo of a trailing-newline commit where the reported cursor is behind only by newline characters, then advanced by outbound commits, committed preedits, and standalone deletes. `deleteSurroundingText` translates key counts around `wireCursor`, so broad deletes after stale newline context land at the client's actual cursor while still counting surrogate pairs as one key.

OpenBoard's per-Enter handler trips this shape: after the user types `<word><space><backspace><enter>`, on each subsequent Enter it fires `setComposingRegion(0, len(word))` + `commitText(word, 1)` + `commitText("\n", 1)`. The first `commitText` would normally translate to `delete_surrounding_text(len(word))` + `commit_string(word)` — a "replace the marked region with itself" no-op. `commitText` short-circuits that no-op. The following newline advances `wireCursor` even if the next surrounding-text report hides the trailing newline, so a later standalone `deleteSurroundingText` does not compute Backspaces from the stale Editable selection.

`commitText` short-circuits when the new text equals the marked composing region's content: remove the local composing span and skip the wire `delete_surrounding_text` + `commit_string` entirely. The bytes are already on the buffer; nothing needs to travel. Real tap-to-retype with different text falls through to the normal delta-propagating path, gated by the current wire cursor and rejected if it cannot be represented exactly.

### UTF-8 bytes vs UTF-16 code units vs Unicode chars

Three units are in play and they don't all agree:

- **Wayland protocol:** UTF-8 byte offsets (`set_surrounding_text` cursor/anchor, `delete_surrounding_text` before/after).
- **Android `InputConnection`:** UTF-16 code units (Java `char`). `deleteSurroundingText(2, 0)` for an emoji means 2 UTF-16 units, which is one non-BMP scalar = 4 UTF-8 bytes.
- **Rust `char`:** Unicode scalar values. One emoji = 1 Rust char = 2 UTF-16 units = 4 UTF-8 bytes.

For surrounding-text round-trips, `byte_offset_to_utf16_count` converts the client's UTF-8 byte cursor/anchor into the UTF-16 code-unit counts Android wants. For the combined commit-with-delete path, `utf16_units_to_bytes` walks the stored surrounding text counting UTF-16 units (`char::len_utf16`) and accumulates UTF-8 bytes (`char::len_utf8`), falling back to 1:1 mapping when no surrounding text is available. For standalone deletion, `unitsToKeyPlan` (Kotlin) walks the Editable mirror at `wireCursor` to convert UTF-16 unit counts into Backspace key counts — one keypress per codepoint, so a surrogate-pair emoji becomes one Backspace, not two.

### Keyboard target deferred

`sync_keyboard_target()` derives the final target from the focused enabled
text-input instance and its `activityId`, then only calls Android when the
target changes. This prevents rapid disable+enable cycles (common during
cursor movement within a text field) from causing keyboard flicker or
failed re-show, while still retargeting correctly when focus moves between
Android tasks.

### Content type → EditorInfo

`set_content_type(hint, purpose)` is double-buffered like the rest of the per-cycle state: pending values are stored in `InstanceState` and applied on `commit`. After commit, if the committing instance is on the focused client and the resolved Android EditorInfo differs from what we last pushed for that Activity, the compositor calls reverse-JNI `onContentTypeChanged(activityId, inputType, imeFlags)`. `NativeBridge` caches the values by Activity and triggers `InputMethodManager.restartInput` on the matching Activity, which makes `TawcSurfaceView.onCreateInputConnection` rebuild its `EditorInfo` with the new fields.

Translation lives in `compositor/src/text_input.rs::wayland_content_to_android_input_type`. Highlights:

| `content_purpose` | `EditorInfo.inputType` |
|---|---|
| normal/alpha | `TYPE_CLASS_TEXT` |
| digits | `TYPE_CLASS_NUMBER` |
| number | `TYPE_CLASS_NUMBER \| FLAG_SIGNED \| FLAG_DECIMAL` |
| pin | `TYPE_CLASS_NUMBER \| NUMBER_VARIATION_PASSWORD` |
| phone | `TYPE_CLASS_PHONE` |
| url | `TYPE_CLASS_TEXT \| TEXT_VARIATION_URI` |
| email | `TYPE_CLASS_TEXT \| TEXT_VARIATION_EMAIL_ADDRESS` |
| name | `TYPE_CLASS_TEXT \| TEXT_VARIATION_PERSON_NAME` |
| password | `TYPE_CLASS_TEXT \| TEXT_VARIATION_(VISIBLE_)PASSWORD` (chosen by `hidden_text`) |
| date / time / datetime | `TYPE_CLASS_DATETIME` (+ DATE / TIME variation) |
| terminal | `TYPE_CLASS_TEXT \| FLAG_NO_SUGGESTIONS` |

Hints add flags on TEXT-class fields: `auto_capitalization` → `FLAG_CAP_SENTENCES`, `uppercase` → `FLAG_CAP_CHARACTERS`, `titlecase` → `FLAG_CAP_WORDS`, `spellcheck` → `FLAG_AUTO_CORRECT`, `completion` → `FLAG_AUTO_COMPLETE`, `multiline` → `FLAG_MULTI_LINE`, `hidden_text` (without password purpose) → `FLAG_NO_SUGGESTIONS`. `sensitive_data` adds `IME_FLAG_NO_PERSONALIZED_LEARNING` so the IME doesn't store typed text in its dictionary.

### IME channel fd dups

Every bind (`restartInput`, or a compositor window gaining focus) returns an `InputBindResult` carrying a fresh dup of the process's IME session channel. `InputMethodManager.updateInputChannelLocked` (Android 14 and 15) sees the same token as `mCurChannel` and returns without disposing the dup, so it lives until GC runs `InputChannel`'s cleaner. The app's Java heap is quiet, so a dozen or so can pile up on one `SOCK_SEQPACKET` inode. They are not leaked: forcing a GC (`kill -10 <pid>` as root) drops them back to 1 (checked on OnePlus 9, 2026-10-08). The app can't dispose them without hidden APIs, so they're left alone. Leak checks count each socket once for this reason (`helpers::app_fd_targets`).

## X11 programs

An X11 window's wl_surface belongs to Xwayland, which binds no text input, so X11 programs never raised the on-screen keyboard (keys reached them, from a hardware keyboard or the soft keyboard's own key events). Three ways in now, picked per window by `x11_text_input::target_for`: TAWC's GTK 3 module (below), TAWC's IBus ("IBus"), and for what neither reaches the keyboard button ("Keyboard button").

TAWC's GTK 3 input-method module gives GTK programs on X11 the keyboard. Chromium and Electron use GTK's IM context on X11, and call `focus_in` / `focus_out` on it exactly when a text field gains or loses focus; plain GTK 3 programs (Sublime Text) do the same for their widgets.

- **Module:** `imtawc/im-tawc.c`, built by `imtawc/build.sh` (Gradle `buildImTawc`, asset `imtawc/<abi>/im-tawc.so`). It is a port of GTK 3.24's own Wayland module (`modules/input/imwayland.c`), on a Wayland connection of its own.
- **Install:** `X11InputMethod` copies it to `/usr/share/tawc/gtk-3.0/im-tawc.so` and adds an entry for it to the distro's GTK 3 module cache. It stays out of `GTK_IM_MODULE_FILE`: Debian and Arch ship `im-wayland.so` as a loadable module, which a replacement cache would hide from Wayland programs, and GTK 2 also reads that variable. The distro rewrites its cache when GTK changes, so every program start (`SessionBus.start`, which `SessionBus.ensure` runs before each launch and terminal tab) adds the entry again.
- **Launch:** `GTK_IM_MODULE=tawc` for every program (`RootfsEnv`). In a process whose GDK display is Wayland (most GTK 3 programs, Firefox), the module hands out GTK's own `wayland` context through a `GtkIMMulticontext`, so they keep their path. `gtk_im_multicontext_set_context_id` resets the new multicontext first, which creates a slave from the default module, this one again: that inner call gets GTK's simple context, or it recursed until the stack ran out (Firefox crashed at start in 1.39.0). GTK 2 and GTK 4 don't list it and keep their usual pick; the module also refuses to start when it finds GTK 2's `gtk_major_version` symbol.
- **Protocol:** the module names a stand-in surface (no role, never committed) through the private `tawc_x11_text_input_v1` global (`compositor/protocols/tawc_x11_text_input_v1.xml`, `compositor/src/x11_text_input.rs`). The compositor tracks keyboard focus (`focused_surface`, whose host the keyboard shows on) and the text-input target separately. While an X11 window whose `_NET_WM_PID` is the module's process (Wayland client credentials) has keyboard focus, the target is the stand-in. The module's `zwp_text_input_v3` then gets enter and leave there, and the rest of this file applies unchanged. `after_dispatch` re-checks the target each loop iteration, because the module connects after its window got focus (GTK loads it lazily) and can go away.
- **Keys:** keys still go to the X11 window through Xwayland, so Backspace and Enter from the IME take that path while text takes the module's. The module's GSource runs at `G_PRIORITY_HIGH`, so a commit sent before a key (a word, then Enter) reaches the program first.
- **Version 1:** the module binds text-input version 1, so any tap raises the keyboard ("The keyboard waits for a tap"). Chromium tells GTK nothing about taps or (before a key press) the caret, nor what kind of field it is, so its enable looks like SDL's ("Programs that ask for the keyboard"). An X11 window has no `xdg_wm_base` to ping, so there the enable counts by itself (`Ping::Nobody`, since 1.66.3): the module only sends it for a focused field. From 1.52.0 to 1.66.2 TAWC waited for that pong, and only Chromium's password fields got the keyboard.
- **No surrounding text:** Chromium reports none and ignores `delete-surrounding`, so it works like a terminal here. Standalone deletes are Backspace keys anyway, and the IC rejects replacements it can't place.
- **Reset:** Chromium resets a field (a cancelled composition, a changed field value) by `focus_out` plus `focus_in`. The module syncs the wire from a high-priority idle, so this becomes one re-enable, which clears the IME's state, rather than a keyboard down and up.
- **Password fields (Chromium only):** Chromium sends their text to a `GtkIMContextSimple` of its own (`InputMethodContextImplGtk::GetIMContext`), which ignores the module's commits and preedit, and it sets no input purpose. In a Chromium-family process (found like the launcher does, `chrome_100_percent.pak` next to `/proc/self/exe` or in `/usr/lib/<name>/`), the module emits an empty `preedit-changed` before each enable. When Chromium doesn't ask for the preedit string back, the field is a password field: the module asks for a password keyboard (hidden text, sensitive data, so no learning). It also emits commits on the most recently focused plain `GtkIMContextSimple`, which it tracks by hooking that class's `focus_in` / `focus_out` (hence `-z nodelete`). Other programs aren't probed: Sublime Text never reads the preedit back, so every field would look like a password field; their password fields say so by their input purpose.

### Popovers

`im-tawc.so` is also a plain GTK 3 module (`imtawc/popovers.c`), loaded into every GTK 3 program by `GTK3_MODULES` (`RootfsEnv`). It fixes popovers and tooltips that stayed one change behind on Wayland.

A popover is a subsurface that starts synchronized: what it draws shows with its window's next commit. GDK ends that at the window's `committed` signal, which only its own commit sends. When the window draws with GL in the same frame, `gdk_window_impl_wayland_end_paint` takes the swap for that commit and the signal never comes (GTK 3.24.52). TAWC sets `GDK_GL=gles:always`, so this happened all the time; elsewhere GTK 3 rarely draws with GL. The module sends the signal after a window's frame if somebody still waits for it. The compositor can't fix it: applying a synchronized subsurface early would break programs that rely on it.

Tablet, test program with 40 changes in popover and window: without the module the popover ended on the 39th every time, with it on the 40th.

### Programs without the keyboard

Checked from source on 2026-12-19; the IBus part was then tried on the tablet. A commit with no enabled instance is dropped (`handle_android_event` returns without a target): a window that enables no text input gets typed text only through the keyboard button's key mode.

- **Qt 5 and Qt programs on X11** (VLC 3, which forces `-platform xcb`; Audacity 4, which forces `QT_QPA_PLATFORM=xcb` unless `AU_QT_QPA_PLATFORM` is set; Qt 5, which on Wayland speaks only `zwp_text_input_v2`): through TAWC's IBus. Qt keeps IBus out of password fields.
- **GTK 3 programs on X11** (Sublime Text build 4215, which loads GTK 3 at run time and uses `gtk_im_multicontext_new`, `focus_in` / `focus_out`, `set_surrounding` and `set_cursor_location`): through the GTK module.
- **Electron before 38:** starts on X11 by default, so through the GTK module. Chromium enabled text-input v3 by default in M136 (`kWaylandTextInputV3`); before that, Wayland IME needed `--enable-wayland-ime`.
- **Remmina:** GTK 3 on Wayland, so its own windows have the keyboard, but the RDP and VNC views use no IM context: the keyboard button (on by default for it).
- **Java (AWT/Swing), Wine, GTK 2 without `ibus-gtk`, xterm, Tk:** X11 with XIM or their own modules: the keyboard button.

On Wayland: GTK 3 and 4, Qt 6 (KeePassXC 2.8), Firefox and Zen, Chromium off its GPU route, LibreOffice (its GTK 3 frame focuses its IM context when the document gets focus), SDL 2.0.22 and later.

## IBus

TAWC serves IBus's own portal, `org.freedesktop.portal.IBus`, on each distro's session bus (`notify/IbusPortal.kt`, registered with the other names in `SessionBus.connect`). IBus clients use it instead of ibus-daemon's private bus when `IBUS_USE_PORTAL` is set (`RootfsEnv`): Qt's IBus plugin (`shouldConnectIbusPortal`, in every Qt install: `libqt6gui6`, `libqt5gui5t64`, Arch's `qt6-base`) and libibus (`ibus_bus_should_connect_portal`). There is no ibus-daemon and no engine.

- **Selection:** `QT_IM_MODULES=wayland;ibus` makes Qt 6.8 and later try Wayland's text input first (Wayland programs such as KeePassXC keep text-input v3) and IBus otherwise (X11). `QT_IM_MODULE=ibus` is for Qt 5 and Qt before 6.8, which read only it; they use IBus on Wayland too. Nothing for GTK: GTK 3 checks a `GTK_IM_MODULE` list only for "is installed" (`lookup_immodule`), not per display, so it gets TAWC's module instead.
- **Startup:** Qt looks for the service once, when it starts (`createBusProxy` returns before it watches the name), so `SessionBus.ensure` has it registered before a program starts. `assets/dbus/services/org.freedesktop.portal.IBus.service` runs `/bin/false`, so the distro's `ibus-portal` never starts.
- **Contexts:** `CreateInputContext` returns `/org/freedesktop/IBus/InputContext_<n>` and records the caller and its pid (`GetConnectionUnixProcessID`). Only the creator may call a context (as `ibus_portal_context_g_authorize_method`); a context goes on `Destroy`, when its owner leaves the bus, and with the bus. Calls go to the compositor through `NativeBridge.nativeIbusEvent`, on the same channel as the IME's own calls (`TextInputEvent::Ibus`).
- **Compositor:** an IBus context is a text input of its own kind in `TextInputState` (`Instance::Ibus`, `InstanceId::Ibus`), with the same state, keyboard rules and Android side as a `zwp_text_input_v3`. `FocusIn` / `FocusOut` enable / disable (one context of a process has focus at a time); `Reset` counts as the user moving the caret; `SetCapabilities` says whether the client draws the preedit; the `ContentType` property is GTK's purpose and hint numbers (`ibus_content_to_wayland`), kept and applied on every commit. IBus has no commit request: each call takes effect at once. Raising works like a version 1 client (any tap), since IBus says nothing about taps; caret positions are ignored.
- **Target:** while a window of process P has keyboard focus, P's contexts are the target (`Target::Ibus { pid, window }`), for an X11 window without the GTK module's stand-in, and for a Wayland client with no Wayland text input (Qt 5). The target names the window: moving to another window of the process drops IBus focus until the client sends `FocusIn` there, since Qt sends no `FocusOut` when focus moves to a widget without text input.
- **Back:** commit, preedit and delete become `CommitText`, `UpdatePreeditText` (only for clients that draw the preedit; others get the word when it is committed) and `DeleteSurroundingText`, sent to the owner only (`NativeBridge.onIbusSignal`). An IBusText is `(sa{sv}sv)` with an empty IBusAttrList, so the client draws the preedit in its own style.
- **Keys:** `ProcessKeyEvent` always answers false, so keys keep going through Xwayland. Replies and signals leave through one ordered queue that the compositor thread only adds to: a word committed before Enter is on the client's connection before the reply about Enter, and Qt handles the two in that order.
- **No surrounding text:** the service never sends `RequireSurroundingText`. Qt would also report the text of password fields (`QIBusPlatformInputContext::update` doesn't check `inputMethodAccepted`, and `QLineEdit` reports its real text), so the contexts work like a terminal here.
- **Password fields:** Qt's IBus plugin turns IBus off in them on purpose (`hasCapability(HiddenTextCapability)` is false, QTBUG-40691), and sends nothing about them. Coming from a normal field, the keyboard stays up and Qt passes the text on; tapped first, there is no keyboard until the keyboard button raises one.
- **Not covered:** a real ibus-daemon in the distro is bypassed. Compose and dead keys on a hardware keyboard would stop composing in Qt programs (IBus replaces Qt's compose module); TAWC's layout is plain US, so there are none.

## Keyboard button

A round floating button with a keyboard icon over a Linux window (`compositor/KeyboardButton.kt`, a view in `CompositorActivity`'s `rootView`, under the launch splash), for windows where TAWC can't see the text fields, or not all of them.

- **When:** "Keyboard button" at every level ([levels.md](levels.md)): Automatic, Always or Never (`keyboardButton` in the launcher store, `KeyboardButtonMode`; hidden for terminal entries). Automatic follows the compositor (`x11_text_input::keyboard_button_wanted`, `NativeBridge.onKeyboardButton`): yes for a process that talks IBus (Qt password fields), yes for an X11 window whose process has neither IBus nor the GTK module's stand-in once it has had focus for 2 s (the module connects only when GTK first needs it), no otherwise. Remmina's remote screen is a plain Wayland window, so Automatic means Always for `org.remmina.Remmina` (`KeyboardButtonMode.defaultFor`). For a program the launcher took for Chromium-family (`Launch.chromium`) Automatic means Never: Chromium and Electron create their GTK IM context only when a text field first takes focus, so until then the compositor sees an X11 window with no input method (seen with Electron on the tablet, 1.39.1). A Chromium window not started from TAWC shows the button until its process first focuses a field.
- **Hidden:** while the on-screen keyboard is up (the IME inset's visibility), and while a physical keyboard is connected, which types everywhere anyway: Android's own test (`Configuration.keyboard` not `KEYBOARD_NOKEYS`, `hardKeyboardHidden` not `HARDKEYBOARDHIDDEN_YES`) unless `show_ime_with_hard_keyboard` is on. Plugging a keyboard in recreates the Activity; folding a keyboard cover away is a `keyboardHidden` change (`onConfigurationChanged`).
- **Look:** 48 dp; opacity from Settings ("Keyboard button", 20 to 100%, default 75%), fully opaque while held. A touch that moves past the touch slop drags it, inside the window; the place is kept per program (`keyboard_button_places` preferences, fractions of the free room, so it survives rotation and resizing). First place: bottom right, 16 dp in.
- **Tap:** raises the keyboard at once (`showSoftInput`, past `KeyboardGate`). With no text field active (`NativeBridge.textFieldActive`, a pending keyboard request for the Activity), the window enters key mode (`NativeBridge.setKeyMode`): the EditorInfo becomes a visible password with no suggestions and `IME_FLAG_NO_PERSONALIZED_LEARNING`, and `TawcInputConnection` turns committed text into key presses (`KeyPresses`: Android's `VIRTUAL_KEYBOARD` map, then the key path, which maps Android keys to Linux ones by position on TAWC's US layout). Every printable ASCII character works; others are dropped. A composing word goes out once it is final. Key mode ends when the keyboard goes down or a text field takes over (`onShowKeyboard`). Only the keyboard's hide key and Back put that keyboard down.

### Checks (tablet, 1.39.1 and 1.39.2, 2026-12-20)

By hand in the Test distro with Unexpected Keyboard (kit in `tmp/chromium-checks/`); unit tests cover the IBus service against a fake bus (`NotificationServerTest`, including the order of a commit and a later key's reply).

- **IBus:** PyQt test programs on Qt 6 / X11, Qt 5 / X11 and Qt 5 / Wayland: the keyboard on a tap, typing, Enter after text (Qt's `returnPressed` saw the whole word), a multi-line field. A password field after a normal field takes text with the keyboard up; tapped first, no keyboard, and the button's key mode types into it. VLC: its Open Network Stream URL field.
- **GTK module:** Sublime Text's editor; Firefox (Wayland passthrough, after the 1.39.0 crash fix); Electron's password field still gets a password keyboard.
- **Keyboard button:** shown for the Qt programs and XTerm, not for Firefox, Sublime Text, Chromium or Electron; hidden while the keyboard is up; drag, place kept after a restart and through rotation; opacity setting; key mode typed a shell command into XTerm.
- **Split screen (1.40.0):** VLC next to Android's Calculator: IBus typing into its URL field, the button inside VLC's half and following the divider, hidden while the keyboard was up, its tap opening key mode (notes/multi-activity.md).
- **More programs (tablet, 1.54.4, 2026-12-25), text always exact:** Remmina 1.4 over VNC (letters, symbols, Ctrl+C), Java Swing (OpenJDK 25), Audacity 4.0.2 (Debian, search field by itself through IBus), and on Arch xterm, GTK 3 on X11 and Qt 6 on xcb. Split screen: the button stays in its program's half and follows the divider. A physical keyboard (Android's `hid` tool) hides button and on-screen keyboard while it is connected.
- **Needs the button, not TAWC's fault:** Remmina's quick connect field (its handler for `focus-in-event` stops GTK's own) and Audacity 4's track name (it reports no focus). Qt's IBus plugin sends no `FocusOut` when focus leaves for something that isn't a text field, so in Audacity a tap next to a field just used can raise the keyboard.
- **Known gap:** TAWC lists its GTK 3 module when a program or terminal tab starts. An X11 GTK 3 program installed and started within one tab has no keyboard until its next start from the app list or a new tab.
- **Not tried:** Remmina with RDP, a real USB or Bluetooth keyboard, Java on Arch and Ubuntu, the S23.

## Open Questions

1. **Batch editing**: Android groups IME operations between `beginBatchEdit()` / `endBatchEdit()`. Currently each operation gets its own `done` event. Batching into a single `done` would be more correct but functionally the current approach works for simple cases.

2. **Composing region replacement when cursor outside region**: `pendingComposingRegionReplacement` only emits a delete when the cursor sits inside the composing region. Outside that case the new preedit lands at the cursor without removing the old region; the next `set_surrounding_text` from the client reconciles the Editable but Wayland transiently shows the original word AND the new preedit. Real IMEs almost always pick regions containing the cursor, so this is acceptable in practice.

## Test infrastructure note

**The rule: tests interact with the system through Android input entry points or as an app, never inside the compositor.**

- **As a soft keyboard**: test driver calls go through the focused activity's active `TawcInputConnection` via broker `ic-*` actions (`ic-commit-text`, `ic-replace-text`, `ic-set-composing-text`, `ic-set-composing-region`, `ic-finish-composing`, `ic-set-selection`, `ic-delete-surrounding-text`, `ic-delete-surrounding-text-codepoints`, `ic-send-key-event`) — the same Kotlin entry points the system IMM dispatches Gboard / OpenBoard / AOSP-latin events through. Broker actions fail loudly if there is no matching active IC or if the IC method returns `false`, except for tests that intentionally assert a public Android-contract rejection.
- **As a hardware keyboard**: `hardware-key` dispatches `KeyEvent`s through the focused Activity's pre-IME then normal dispatch, like Android's USB/Bluetooth keyboard path minus the IME stage.
- **As an app**: assertions go through `wayland-debug-app`'s observed `TAWC_DEBUG:…` events — `TEXT_CHANGED`, `PREEDIT`, `CURSOR_POS`, `KEY`, `COMMIT`, `DELETE_SURROUNDING`, `DONE`. That's what a real wayland client running under our compositor sees. The `text-input-echo-preedit` mode models Qt/KTextEditor clients that include the active preedit in surrounding-text reports.
- **As the IME's eyes**: the broker `ime-selection-updates` action dumps the `updateSelection` calls recorded by `RecordingImeOutput` — the editor→IME boundary the system IME watches. Tests use it to assert no spurious "composition ended" (`composing = -1,-1`) signal fires mid-composition, and to model the defensive `finishComposingText` a real IME issues when it does.
- Tests must not assert private Rust or Kotlin state such as the Editable contents, composing spans, `wireCursor`, `lastSyncedCursor`, or text-input structs. Mirror drift should be exposed by follow-up IC actions whose client-visible result would land wrong if Android's editor model had diverged.

There is intentionally **no test infra that pokes `NativeBridge.native*` directly**. Earlier versions had a "bypass" channel that did — broadcasts, then later broker actions like `inject-text` — but it was pulled. The reason: JNI primitives are called only after Android-side state machines run (`TawcInputConnection` for IME input, focused-view dispatch for hardware input). Calling them directly skips the Android entrypoint entirely. Wayland-side text-input-v3 done-ordering can produce the right *observable* regardless of what the IC computed, so a buggy IC can produce correct-looking GTK output and a bypass test smiles. Driving every scenario through the matching Android entrypoint closes that hole — wayland-side assertions become a real integration check rather than a redundant proof of text-input-v3.

The sanctioned middle-of-the-stack test toggle is `test-init`, which every integration test calls before doing work. It swaps `NativeBridge.imeOutput` to a fresh `RecordingImeOutput`, resets `Settings` to an in-memory factory-default store, clears the active IC, and asks attached Wayland/XWayland client windows to close. If it had to close anything, the Rust harness waits for the compositor to report zero clients/toplevels before the test continues. That's not bypassing anything in our state machine — it removes the *third-party* system IME (Gboard / OpenBoard / AOSP-latin) at the boundary so it doesn't react to our `updateSelection` calls and amplify them back into the IC. The recorder still creates and owns a test `TawcInputConnection` when the compositor requests keyboard show/restart, and tests wait for `input-ready` before driving `ic-*` actions. The special `ic-finish-hidden-composing` action exists only to model stale IME callbacks after keyboard hide/focus leave; normal input actions never target hidden ICs. Process death reverts the swap and discards in-memory settings, so test crashes can't persist test state across app launches.

See `notes/exec-broker.md` "Registered actions" for the full action surface and `app/src/debug/java/me/phie/tawc/dev/InputActions.kt` for handler implementations.
