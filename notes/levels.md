# How apps run: one setting, several levels

App size, touch, battery and the like can be set for all of TAWC, a distro or a single tile. Since 2.0.0 every such setting exists at every level, looks the same there, and says whose value it uses. Code: `levels/` (what there is, reading, writing), `pages/RunPageView.kt` and `pages/RunSheet.kt` (what the user sees).

## The chain

From the weakest to the strongest (`Chain`, pure, `LevelsTest`); the last one that says something counts:

| Layer | Set by |
|---|---|
| Everywhere | Settings |
| Distro | the distro's page |
| Chromium and its relatives: Vulkan | TAWC, where the device can do it |
| Terminals: slowed down in the background | TAWC |
| The website's browser, or the Terminal tile for what runs in a terminal | that tile's page |
| Websites: fingers aren't turned into a mouse | TAWC |
| The tile | its own page |

If no layer says anything, the setting's own default counts (`RunSetting.default`).

TAWC's own layers stand above the distro on purpose: a distro's "Pause" for its programs must not cut terminals' connections ([battery.md](battery.md)), and a distro's driver must not take Vulkan from Chromium ([gpu-programs.md](gpu-programs.md)). A tile can always overrule them.

`WebApps.followed` says which tile a tile follows. Websites have no graphics driver of their own: their browser may already be drawing. Terminals have only text size, bars, screen, refresh rate, blur and battery; `RunSetting.kinds` says which kind of tile has what.

## What the user sees

Three pages (`RunPage`): Display, Keyboard and touch, Background and battery. Each row (`RunLine`) shows the value in effect and below it "Same as Everywhere", "Same as Zen" and so on, or an orange dot and "Set here". At Everywhere it says instead which distros and apps differ. A tap opens a sheet with the choices and the whole chain; another level in it can be tapped to change it there. A distro that is locked doesn't tell what is set in it.

**A new setting** is one `RunSetting` with its place in `RunLine.all`, its choices in `RunSheet`, its words in `RunTexts`, and old or other names in `SearchWords`. All levels, the search and "differs in" follow by themselves.

## Where it is stored

Nothing moved, so updates and synced devices keep every value. `Choices` is what one level says: `BatterySettings`, `DisplaySettings` and `RunChoices`, null for what isn't set.

- **Everywhere:** what TAWC always had app-wide stays in its old preference (`Settings`: scales, terminal text, driver, touch, pen, fullscreen with keyboard and mouse); the rest is the JSON preference `everywhere`. It has a value for everything.
- **Distro:** `battery`, `display` and `run` in its `metadata.json`.
- **Tile:** single fields in the launcher store ([launcher.md](launcher.md) "Entry store").
- Off, automatic and false are stored as values of their own, so an app can differ from its distro in that direction too.

Synced ([sync.md](sync.md)), for distros and tiles: battery, and of the display settings blur and fullscreen with keyboard and mouse; `run` as well, but a distro's without the graphics driver, which fits one device's GPU. Sizes, resolution and refresh rate stay per device, and so does Everywhere.

`Levels.change` reads what is stored, changes one thing and writes it back, all on one thread, so quick taps keep their order. Afterwards open windows follow (`applied`).

`Levels.runOf` is for windows that are open, `Levels.forLaunch` for a start; `Levels.driverOf` for programs without a tile.
