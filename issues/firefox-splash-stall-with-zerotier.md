# A start through ZeroTier sometimes hangs the first time

Seen by the user since about 2026-12-10 (then described as staying on the splash), again on 2026-12-23: a browser of a route-all distro, started from its home screen shortcut, hangs at "Waiting for the exit node"; closed and started again, it opens at once.

Cause found and fixed after 1.49.16: the exit node refuses the certificate saved from a session more than 30 minutes ago, see [../notes/zerotier.md](../notes/zerotier.md) ("Certificates at the start"). Reproduced on the S23 with the old code. Delete this once the user hasn't seen it for a while with the fixed version.
