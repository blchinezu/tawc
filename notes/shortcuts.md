# Shortcuts and typing in other windows

Linux programs can have key combinations that work while the user is in another window, and can type into that window. Since 1.77.0, made for KeePassXC's global Auto-Type ([keepassxc.md](keepassxc.md)), but any program that asks through the desktop portal gets it. Code: `me.phie.tawc.shortcuts`, the portals in `me.phie.tawc.notify`.

## Rules

- **Only within one distro.** A shortcut counts in the windows of the distro its program is installed in, including TAWC's terminals there, and the program types only into those. The same program in two distros has its own keys and permission in each.
- **The user chooses the keys**, once per program, in TAWC's dialog (`ProgramKeysActivity`). A program may propose some; they are only filled in. They need Ctrl, Alt or Super, or are F1 to F12. Cancel is remembered as "none", so the dialog doesn't come at each start of the program.
- **One combination, one program.** Giving it to another takes it from the first; the dialog says so.
- **Typing needs a permission**, once per program. A refusal isn't kept: the next try asks again.
- **To change either**: the program's page, "Shortcut in other windows". It is there once the program has asked for something.
- Physical and on-screen keyboards only, no button. The keys are Android key codes, places on the keyboard, so the layout doesn't matter.

Kept in `<distros>/<id>/shortcuts.json` (`KeysStore`) by the program's name: not synced, not in exports, deleted with the distro. The answer about the location ([location.md](location.md)) is there too.

## The portals

On each distro's session bus, on the object of `SettingsPortal`. Both take calls only for the caller's own sessions and end them when it leaves the bus.

- `org.freedesktop.portal.GlobalShortcuts` version 2 (`GlobalShortcutsPortal`). `BindShortcuts` answers without a dialog when the user has decided about all of them before. A program without stored keys gets no `Activated`.
- `org.freedesktop.portal.RemoteDesktop` version 1 (`RemoteDesktopPortal`), keyboard only: `NotifyKeyboardKeysym` and `NotifyKeyboardKeycode`. No pointer, touch or `ConnectToEIS`.

**Which program calls** (`PortalCalls.programOf`): its name in `/proc/<pid>/comm`. KeePassXC's can't be read ([issue](../issues/keepassxc-hidden-from-proc.md)), so it is known by its name on the session bus. It takes that only after creating its session, so the name is looked up again at later calls. Another program that hides itself like this gets no shortcuts, and the log says so.

The dialog has to show within 5 s, or the request fails (Android shows no window of an app in the background). Programs may give up earlier than the user: KeePassXC after 30 s. What is chosen then still counts, and it hears of it by `ShortcutsChanged`.

## A key press

`ShortcutKeys` looks at each key before the window does: `CompositorActivity` for physical keys, `TawcInputConnection` for the on-screen keyboard, `TerminalPane` for terminals, there also with Ctrl and Alt of the extra keys. If no program with that shortcut runs, the window gets the key as usual. KeePassXC is the exception, it is started.

- **Alt on its own opens a menu** in Firefox and Qt programs. After a taken combination with Alt or Super the window would see just that, so it gets a tap of Ctrl in between.
- **On-screen keyboards** such as Unexpected Keyboard send Alt before and after the key too. A modifier is sent on only if it was tapped by itself (`LoneModifier`).
- **The popup that answers** opens with the on-screen keyboard if the shortcut came from it (`raisesKeyboard`).

## Typing

`Typing` sends one key after the other and answers each when it is done. The target (`TypeTarget`) is the distro's window used last that isn't the typing program's own. `TypingRun` picks it at the first key, brings it to the front and stays with it.

- **If that window loses the keyboard, the rest is refused**, so that half a password never goes on somewhere else, nor in the same window later. The program shows the reason. A new target is chosen after 10 s without keys, or 1 s after the last refused one.
- **A key goes down and up at once** (`typed_key.rs`). Windows repeat a held key after 200 ms, and the release is a call of its own that may come late. Modifiers stay held until released, and are released at an error or the end of the session.
- **Characters** on a US keyboard go as keys, with Shift where needed. Others (`é`, `€`) go as text to the text field that has the focus; without one the key is refused. Terminals take any character.
- The typing program is kept from being paused meanwhile.

**Minimize:** a program's own minimize button sends its window to the back. For a program with a shortcut the window used before comes to the front instead: KeePassXC minimizes itself to type from its main window.

## Tests

`KeyComboTest`, `TypingRunTest`, `KeyPortalsTest` (over the fake bus), `LoneModifierTest`, and `typed_key.rs`. The portals were also tried with KeePassXC 2.8.0 from Debian sid in a container (sway, TAWC's compiled portal classes, a stand-in for windows and dialogs): shortcut, popup, search, and a user name and password with every ASCII symbol, `é` and `€` came out the same; a refused key and a refused permission stopped it with its error window. Repeated with `/proc` mounted with `hidepid=2` as on Android and an ordinary user, there also with KeePassXC's own "Configure" button, never used before and used before. Without that option the container hides the difference: 1.77.0 passed there and showed no dialog on a device. With 1.77.1 the user confirmed Auto-Type on a phone (Android 17) and a tablet (Android 14).
