# Firefox sometimes stalls at the launch splash when ZeroTier has to connect first

Seen by the user around 2026-12-10 (builds 1.4.x, ZeroTier built in): when a distro with ZeroTier networks is started by tapping Firefox and the start gate has to bring ZeroTier up first, the launch sometimes stays on the splash. A second start works. Intermittent.

Not known: what the splash log shows after 20 s, whether the Linux session is up during the stall (Remote access reachable or not), whether "Start fullscreen" plays a part, and whether it is the gate never releasing or the app's window never being matched to the reserved host. Those three facts were asked of the user and not collected yet. Not re-checked on the 1.19.x builds; the cold-start race fixed in 1.19.8 (surface registered before the compositor thread existed, notes/multi-activity.md) gives the same picture of a launch that never shows a window and may be the same bug or part of it.

Context: plans/zerotier.md ("Start gate", the `LaunchRegistry` splash path), notes/launcher.md ("Launch splash").

Queued for a fix attempt (first in the queue, user decision 2026-12-15).
