# TAWC's home

The screens of TAWC itself, rebuilt in 2.0.0. Until then the home was a tab bar over an app grid and terminals, with a drawer for the distros and one settings page that mixed those of the open distro with TAWC's.

## Four places

`MainActivity` (the only one in `category.LAUNCHER`, `singleTask`) shows one of four places (`Place`), switched by a bar below or, from 760 dp of width on, a rail at the left edge (`HomeBar`):

- **Apps:** the tiles of one distro, picked on top (`Settings.openDistroId`, always read through `OpenDistro.resolve`). They are in [groups](#groups); a dot marks what is open. "+" adds a program from the catalog, a website, an SSH connection, a command of one's own or a group.
- **Running:** by distro: windows, installs and updates with their progress, Syncthing and whatever else runs without a window, memory, Exit. From here to all processes.
- **Distros:** one card each. Its page has everything that belongs only to that distro.
- **Settings:** only what counts for all of TAWC or for the device.

**Where a setting belongs:** a distro's on its page, an app's on the app's page, the rest in Settings. How apps run (size, touch, battery) exists at all of these levels and has the same three pages everywhere: [levels.md](levels.md).

Other rules, decided by the user on 2026-12-31:

- The word "distro" stays. Otherwise plain words: "App size" for GUI scale, "Slow down" for throttle, "Fingers act as" for pointer emulation, "Android folders" for storage binds. The search still finds the old ones (`SearchWords`): a renamed setting gets its old name there.
- Tiles keep the programs' own icons. Flat symbols are only for TAWC's controls.
- Orange is only for what can be tapped, and the dot that marks a setting made right here. A distro has a color of its own and a badge with its letter ([Distro colors](#distro-colors)).
- Changes count at once. Only text (a command, an address, a password) has a Save button.

## Pages

Everything opened from a place is a `Page`: a plain view controller made from a `Route` (a kind and up to three texts, so it can be saved and put in an intent). No Fragments, no XML layouts.

- `Ways` is the way back: one stack of routes per place, pure (`WaysTest`). Back leaves the page, then the place for the one it was reached from, then TAWC (`moveTaskToBack`).
- `Nav` puts it on the screen. Narrow: one page at a time. Wide: a place's list with its details beside it, and an app's or group's page as a panel beside the apps (`Route.besideApps`). A page is made anew from its route when the window turns wide or narrow, which half of a split screen does too.
- `Pages.make` maps routes to classes. A page belongs to the place its route names (`Route.place`), also when it was opened from the search or a notification.
- `PageActivity` is one page as a screen of its own, for what comes from outside the home: a notification, a home screen icon, a window. `AnyPageActivity` takes any route.
- What a page shows comes from flows that outlive it: `Distros.all`, `AppLists.of(id)`, `OpenApps.all`, `Runs.all`, `Levels.changed`. A change may be stored after its page closed, so writes never run in the page's scope.

What is still an activity of its own: the folder picker, Android folders, the icon picker, import and export, the Debloater, licenses, the log of an install (`LogScreenActivity`), and the transparent hosts of dialogs (`DialogHostActivity`). They share the look through `TawcActivity`.

Shared pieces are in `ui/`: `Look` (colors, [appearance.md](appearance.md)), `Rows` (group, row, switch, choice), `Pieces` (top bar, search field, page column), `Sheet`, `Ask` (questions and text fields), `Door` (a distro's badge), `Flow`. Build new screens from these. Every password field is a `PasswordEdit`.

## Apps

- **On top** is one line (since 2.4.0): the distro, the search, "+". Where there is room for all of it (860 dp, a tablet on its side) the distros stand side by side, else only the open one, which unfolds the others with their dot or lock (`AppsPage.showHead`, `Context.dropDown`). The search keeps the room its word needs; a longer distro name is cut off. With one distro nothing unfolds.
- **Order:** by [group](#groups) and name. What is open has only a dot on its tile and its distro: a row of open windows and a line with the distro's state were dropped on 2026-12-31, as Running and Distros show both. Hidden tiles are behind the last line, "Show hidden", and a search finds them anyway, after all others.
- **A tap** opens the app or brings its window forward. **A long press or right click** opens its menu (`TileActions`): new window, split screen, browser tab, home screen, Move to group, hide, uninstall, and App settings, which is the app's page.
- **Typing** with nothing focused searches. The search also finds settings and pages, for the distro whose apps are shown. Enter opens the first result.
- `AppLists` keeps each distro's tiles as last read and follows the folders with `.desktop` files, so an app installed in a terminal appears by itself.
- **A newer TAWC** is offered in a card at the top, until it is installed or put away ([apk-install.md](apk-install.md)).
- **A locked distro** shows only its lock ([distro-lock.md](distro-lock.md)).

## Groups

Since 2.3.0, per distro (`TileGroup`, pure, `TileGroupTest`; pages in `GroupPages`). Three are automatic: websites, programs, terminals and SSH connections. They hold every tile that isn't in a group of the user's own, so a new app always has a place. Decided by the user on 2027-01-01:

- **A tile is in one group only.** Putting it into another one takes it out of where it was.
- **The automatic ones** can be renamed and moved, not deleted, and have no list of tiles. Without tiles they don't show.
- **The user's own** stay without tiles too, with a line that leads to their page: nothing else would show that they are there. A new one comes first. Deleting one puts its tiles back with their kind.
- **Where:** a long press or right click on a group's title (edit or rename, arrange, delete), "+" for a new one, "Move to group" in a tile's menu, the Group line in an app's settings and in the form for a new tile (there only once there is a group of the user's own), "groups" in the search.
- **Its page** has a name, a search and every tile with a box, hidden ones too; those that were in it come first and stay there until it is left. Saved together with the name. Two groups can't have one name.
- **Arranging** is a list with handles (`ItemTouchHelper`); a drop is stored at once. TalkBack has Move up and Move down.

A tile knows its group, a group doesn't list its tiles (`EntryFields.group`, [launcher.md](launcher.md) "Entry store"). An unknown id counts as none: a group deleted on another device leaves no tile without a place. Synced: [sync.md](sync.md) "Groups". Search, Running and icons on the home screen know nothing of groups.

## An app's page

`AppPage` replaced the editor. It works on the store's fields through pure rules (`TileEdit`, `TileEditTest`): a value equal to the packaged one is dropped, a blank name or command means the packaged one. For a new website, connection or command nothing is stored until it is complete. "As it came" drops every change but Hide and the group. What a kind of tile has: [launcher.md](launcher.md) "An app's settings".

## Installs and updates

They are terminals without a window, listed in Running; a tap opens what they print, with a keyboard for questions: [terminal.md](terminal.md) "Runs". They go on when TAWC's home is swiped away.

A new distro asks once which apps to install (`Settings.appPickerPending`, set by `Installer`, not after an import).

## Distro colors

`DistroColor`: eight colors, each with a shade for light and one for dark surfaces that is readable as text; no orange (actions) and no red (deleting). `DistroColors.assign` gives every distro without one a color the others don't have, at the first start after the update too. Stored in the distro's `metadata.json` as `color`, per device like its name, not synced. It shows on the badge (shaped like the arch of TAWC's icon), the distro's page, its notification, its lock, and beside its windows where several distros are listed.

## Testing

- Unit tests: `WaysTest`, `TileGroupTest`, `TileEditTest`, `RunProgressTest`, `LookTest`, `LevelsTest`.
- On a device: `home_pages::` through the debug actions `home-page` and `home-state` ([exec-broker.md](exec-broker.md)).
