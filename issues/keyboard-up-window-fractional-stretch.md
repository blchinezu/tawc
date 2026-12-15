# Window is stretched by a fraction of a pixel while the keyboard is up

Lenovo Tab P11 Pro Gen 2, trial build 1.19.9, Files (GTK 4), 2026-12-15. With the Android keyboard open the window's surface is 2560x761 and the client is configured to 1280x381 logical (762 px at scale 2). Screenshots show the content drawn about 0.12 px taller than 1:1 (a vertical stretch of about 1.00016, growing from the top), so it goes through a filtered scale instead of an exact copy. Not visible to the eye; text edges differ by at most about 15 of 255.

Probable cause (not checked in code): an odd surface height with scale 2 leaves a one pixel mismatch between the buffer (762) and the host surface (761), and the fit code scales instead of cropping.

Postponed by the user on 2026-12-15; kept for the record.
