# Firefox hung after a share request made off screen

Seen once on the S23 (1.27.5, 2026-12-18) with a test Firefox (fresh profile, Marionette): the page called `getDisplayMedia` while the Firefox window was not on screen (TAWC's terminal was in front). Firefox's prompt never showed and no picker appeared. After the window was brought back, the page still waited; navigating away hung for 2 minutes, and then Firefox stopped answering altogether (Marionette not even greeting). Ctrl+C in its terminal ended it. TAWC logged nothing unusual; the compositor and the other shares that day were fine.

Not reproduced, and the trigger was a test step a person rarely does (asking while the window is hidden). Unknown whether Firefox's prompt popup on a hidden host, the portal, or Firefox itself is at fault. Next time: reproduce with `MOZ_LOG=xdgportal:5,WebRTC:5` and check whether TAWC's portal got a `CreateSession` at all.

Tried again on the S23 on 2026-12-26 (1.58.1, Firefox with a fresh profile, Marionette): four requests with the window hidden, one of them with Firefox paused for 25 s. The page keeps waiting, but Firefox answers within 0.2 s once it is back, leaves the page and takes a new request. No hang.
