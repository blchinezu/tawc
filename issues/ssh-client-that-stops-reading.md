# An ssh client that stops reading for long can hang its connection

Found 2026-12-25 with the end-to-end tests on the PC, in TAWC's SSH server (`remote/src/sshd/`). A client that sends data to a program and reads none of its output for 40 seconds, with 100 MB on the way (`ssh ... cat` behind a paused pipe), never continues after that; with a pause of 10 seconds it does. Up to 1.52.x the same transfer often hung without any pause (9 of 12 runs with AES-GCM), which `sshd/flow.rs` fixed.

What is known: russh handles input and output of a connection in one task and stops reading while a channel's queue is full. `flow.rs` keeps the queue from filling by giving the client little room, then slows it down, and stops it only at `FULL` (16 MB). In a long pause that point is reached, and the client's word that it takes output again waits behind the data the server no longer reads.

Normal use isn't affected: SFTP answers small requests, and terminals read all the time. A fix has to handle window messages while data waits, which is russh's code.
