# Audio

Linux apps get sound output and microphone input through a PipeWire stack inside the rootfs. Its two devices belong to `tawc-audio`, a small PipeWire module of ours that talks to the app over a socket in the shared `/usr/share/tawc/`. Status: tested on the Lenovo tablet and the S23 (2026-12-23).

## Shape

```text
Linux app (Pulse, PipeWire or ALSA client)
  -> pipewire-pulse / pipewire-alsa -> pipewire (rootfs)
  -> tawc-audio, node tawc-output -> /usr/share/tawc/audio/audio.sock
  -> AudioLink output thread -> Playback -> AudioTrack (USAGE_MEDIA)

AudioRecord (MediaRecorder.AudioSource.MIC)
  -> AudioLink input thread -> audio.sock
  -> tawc-audio, node tawc-input -> pipewire -> recording app
```

Formats are fixed: s16 stereo 48 kHz out, s16 mono 48 kHz in. PipeWire resamples and remixes for clients.

Code: `audiobridge/` is tawc-audio (`protocol.h` the messages, `control.h` and `stretch.h` the clock control). In `app/src/main/java/me/phie/tawc/audio/`, `AudioStack` runs the guest side, `AudioBridge` starts the app side, `AudioLink` serves the socket, `Playback` decides what is played when, `AudioPorts` opens Android's devices, `AudioDevices` lists and matches them, `FifoBridge` is the older route (below). Guest files ride in `app/src/main/assets/audio/` and are copied on every start to the app's `share/audio/` (guest `/usr/share/tawc/audio/`): `tawc-audio.sh`, `module/tawc-audio.so`, and the drop-ins `pipewire/pipewire.conf.d/50-tawc.conf` and `wireplumber/wireplumber.conf.d/50-tawc.conf` in `config/` and, for the older route, `config-fifo/`. So an app update is all an existing distro needs. The script exports `XDG_CONFIG_HOME` to one of the two dirs for the three daemons only, so the distro's own `/etc` stays untouched and the drop-ins apply on top of the distro defaults.

## Guest side

`tawc-audio.sh` exits 3 if `pipewire`, `wireplumber` or `pipewire-pulse` is missing; otherwise it starts all three, and stops all of them on SIGTERM or as soon as a daemon exits. It sleeps in `wait` meanwhile. PipeWire loads `tawc-audio` from its drop-in, found through `PIPEWIRE_MODULE_DIR`. Everything runs at nice -11, because PipeWire's own way to get priority needs realtime rights an app doesn't have. New Debian installs get `pipewire pipewire-alsa pipewire-pulse wireplumber libpulse0` (`AptCommon.DEFAULT_BASE_PACKAGES`), Arch-family installs `pipewire pipewire-alsa pipewire-pulse wireplumber`. Older installs need them installed by hand; until then the app logs `audio: no sound for this distro ...` and retries at most every 30 s.

The WirePlumber drop-in disables the hardware monitors (ALSA, BlueZ, V4L2, libcamera) and the logind/portal/reserve-device features: Android owns the hardware, and the session bus TAWC runs for notifications (notes/notifications.md) has none of those services. The bridge nodes (`tawc-output`, `tawc-input`) have `priority.session = 2000` and `node.virtual = false`, so they are the defaults. Graph timing comes from PipeWire's default `Dummy-Driver` (system clock), never from Android: if TAWC's process stalls, Linux programs go on and only aren't heard. The graph's cycle is at least 1024 frames while nobody records and 512 while somebody does (`tawc-audio` sets `clock.min-quantum` in PipeWire's `settings` metadata), so at most 94 wakeups per second in a call and 47 otherwise.

`RootfsEnv` sets `PULSE_SERVER=unix:/tmp/pulse/native` (what libpulse would derive from `XDG_RUNTIME_DIR=/tmp` anyway). PipeWire's socket is `/tmp/pipewire-0`.

Two tawcroot behaviours the stack depends on (notes/tawcroot/path-translation.md):

- PipeWire's access module opens each client's `/proc/<pid>/root` to probe for flatpak. When that failed (it was `-ENOENT` for any pid but the caller's), every client counted as a flatpak app waiting for a portal: `wpctl`, pipewire-pulse's connections and ALSA clients hung after connecting, and WirePlumber spun at full CPU in its startup check. A peer's root now opens as the guest root.
- libpulse sends `SCM_CREDENTIALS` with `getuid()`, the virtual 0, in its first packet; the kernel refused it with `EPERM`, so no PulseAudio client (Firefox) could connect and Firefox saw no devices at all (no mic prompt). tawcroot's `sendmsg` now retries such sends with the real ids.

Debugging from a shell in the distro (Remote access works): `wpctl status` should list both bridge nodes with `*` defaults within a second; if it hangs, check `pw-dump Client` for `pipewire.sec.flatpak` and WirePlumber's CPU use.

`tawc-audio.sh` also writes `/etc/pipewire/client.conf.d/50-tawc.conf` (and `client-rt.conf.d` where PipeWire still has a `client-rt.conf`, as 1.0 on Ubuntu 24.04) when it is missing or different: `alsa.buffer-bytes` at least 16384 for every program that talks ALSA through `pipewire-alsa`. An ALSA program picks its own buffer, and the graph's cycle is 512 frames while something records and 1024 otherwise. PortAudio's low latency, which Audacity asks for when input monitoring is on, picked 512 frames for playback and 1664 for recording at 44.1 kHz with periods of 128, so both ran empty or over in every cycle: 48.5 faults per second, silent 62% of the time (98% at 1024), and only part of the recording was kept. With 16 KiB (2048 frames of 32 bit stereo, two cycles of 1024) there are none, idle or on a busy tablet, the same as with a native client such as `pw-loopback` or Easy Effects. Pulse and PipeWire clients follow the cycle and never had this. The minimum is in bytes, the only unit the plugin offers, so a program that plays 8 kHz mono in 16 bit straight through ALSA gets a buffer of 1 s; a drop-in with a later name (`90-...conf`) sets another minimum. Measured microphone to speaker on the PC with simulated Android devices: about 210 ms with Audacity.

## Lifetime

`AudioStack.ensure` runs from `UserRootfsSession.startInside` (launcher, Run command, broker) after its hold is taken, and from `TerminalSessions.add`. It starts the stack with `method.startInside(rootfs, "exec /bin/sh /usr/share/tawc/audio/tawc-audio.sh")`, which makes the script a session leader, so its pid is the process group of everything it starts. The stack takes no hold: when the last hold goes, `SessionService`'s stray watch calls `AudioStack.stopIfIdle()` before counting guests (SIGTERM to the group, SIGKILL after 2 s), so it never shows up as background processes or keeps the notification alive. Notification Exit and turning audio off in Settings stop it too. All start/stop work runs on one executor thread, so a stop always completes before the next start.

One stack at a time: the socket is shared by every install, so while one distro's stack runs, another distro started alongside gets no audio. When nothing runs in the first one any more, the stack moves to the other (by its own Exit since 1.72.1, else since 1.72.9, `AudioStack.move`, about 4 s). What already plays there without sound has to be started again: Firefox doesn't look for a device in the middle of a film. Before the first start in a distro after an app start, leftover `pipewire`/`wireplumber`/`pipewire-pulse`/`tawc-audio` processes in that rootfs (from an earlier app process that died with guests alive) are stopped through `ProcessScanner`, a PipeWire the user runs there included. Only once, since the scan reads all of `/proc`.

What happens when a part dies:

- A daemon, or `tawc-audio` with it: the script ends (1) and `AudioStack` starts the whole stack again after 2 s, at most 5 times in 5 minutes, while something holds the session. After that the next program start tries again.
- The app: the socket closes, the module ends PipeWire and says why in `status`, everything ends (5).
- `tawc-audio` can't run here (PipeWire older than 0.3.50, missing library, no build for the CPU) or isn't ready within 20 s: exit code 4, and `AudioStack` starts the older route at once. The next normal start tries `tawc-audio` again.

Integration tests run with audio off (`Settings` test store), so the stack never adds guest processes to them.

## Bridge details

One `SOCK_SEQPACKET` connection per direction, each with its own thread in the app. A packet is a 16-byte header and PCM, one per PipeWire cycle out and about one per 10 ms in, sent from the audio callbacks. Both ends drop a packet rather than wait for a full socket.

**Clocks.** PipeWire's timer and Android's converter drift apart. Whoever receives keeps the lowest fill level, right before new frames come, at a margin: 10 ms, 10 ms more after every gap up to 40 ms, 1 ms less per calm minute. `tawc-audio` does that in both directions, by at most 0.4% (`control.h`); for the output the app reports its level about once per second. It takes whole frames more or less: most cycles are copied unchanged, and when a frame is due (about 5 per second at 100 ppm) 256 frames are stretched with a 16-tap filter (`stretch.h`; error about -50 dB at 15 kHz). Settled playback needs as many instructions as pipe-tunnel; only the first 15 s or so, and after a gap, every frame is stretched to work off the start's reserve. PipeWire's own rate correction filters every frame instead, which was 90% of `tawc-audio`'s work: 11% of a core in a call on the tablet. Sound is only left out when it is silent, or after a stall: what is older than 40 ms after a gap (250 ms otherwise) is dropped, so a stall doesn't leave a lasting delay.

**Delay.** The app measures the way to the speaker with `AudioTrack.getTimestamp`, and `tawc-audio` reports it to PipeWire as the node's latency, as it does the microphone's. Players use it to keep lips and sound together. Measured on the PC with a made-up Android side: about 74 ms out with 45 ms assumed for the normal mixer, 28 ms with 12 ms for the fast one; speaker plus microphone in a call 92 ms, falling from 117 ms within 15 s. The older route needs about 60 to 80 ms out and 200 ms in.

**The film's clock.** Players show a picture when its sound is heard, so they ask PipeWire how far that is. pipewire-pulse (seen in 1.0.5 to 1.6.12, `do_get_playback_latency`) answers with the values from the start of the graph's last cycle and the time of now, without the time in between: wrong by up to a cycle, and differently each time. Firefox asks every 1.5 s, and wants cycles of 2048 frames: its films ran 15 ms early, then 15 ms late (30 ms of spread; 12 with cycles of 1024, 7 with 512, 4 with 256). It can't be mended from outside. So while moving pictures are on the screen (`Speed::moving`, at least 20 large ones per second: videos, games) the app tells `tawc-audio` the longest cycle it wants (`AUDIO_CYCLE`, `AudioLink.MOVING_CYCLE`), which sets `clock.max-quantum`. It goes back after a minute of sound without them: each change makes the clock jump once more, so not at every pause. Cost on the tablet, everything that has to do with sound, ms of CPU per second: 276 with 2048, 298 with 1024, 377 with 512, 466 with 256.

**Output.** The `AudioTrack` has a 90 ms buffer (100 ms or more makes Android take its later deep buffer path) and starts with a little silence as a reserve. While something records, and 10 s after, a `PERFORMANCE_MODE_LOW_LATENCY` track replaces it; the way back waits for silence. That is for calls; plain playback stays on the normal mixer, which costs less.

**Silence.** Programs keep streams open without playing. After 10 s of pure zeros with nobody recording, `tawc-audio` stops sending and the app closes its track, so Android can sleep and `AudioBridge.playing` lets the battery settings pause apps ([battery.md](battery.md)). The first real sample is sent at once and opens a new track; nothing of it is lost. The same happens when nothing arrives for 3 s. With nothing to do, all threads on both sides sleep in a read.

**Microphone.** `tawc-input` knows from PipeWire when something records: only then the app opens an `AudioRecord`, and it closes it 0.3 s after the last recording (programs that start a call often reopen it right away). Android's privacy indicator therefore shows exactly while Linux records. Permission and recording in the background: [session-service.md](session-service.md) "Microphone and camera". With the microphone off in Settings, or `RECORD_AUDIO` not granted, `tawc-audio` gives silence; both are looked at twice a second, so an answer works at once.

## The older route

`FifoBridge` with PipeWire's `libpipewire-module-pipe-tunnel` (`tawc-audio.sh fifo`, `pipewire-fifo.conf`), used only when `tawc-audio` can't run. Two FIFOs, opened `O_RDWR|O_NONBLOCK` on both sides. Output goes through a 1 s ring; nothing adjusts for drift, more than 120 ms queued is cut to 20 ms. The idle input thread keeps the FIFO full of silence: when PipeWire drains it, a recording started, when it stays full for 1 s, it ended. The module's fixed 8192-frame buffer is most of the 200 ms microphone delay. A silent stream counts as sound here.

## Settings and routing

Settings, Sound and microphone: "Sound for Linux apps" (default on), "Output", "Microphone for Linux apps" (default on since 1.48.0; `RECORD_AUDIO` is requested when an app first records, or by ticking it), "Microphone". A device pick is stored as `type|productName|address` (`AudioDevices.keyOf`), because `AudioDeviceInfo.getId()` changes on every reconnect; matching falls back to type + product name, since USB addresses (`card=N;device=M`) change between plug-ins. An empty key means Android's default route. Picks are applied with `setPreferredDevice` on the live streams immediately, and again on every `AudioDeviceCallback` add/remove, so a device that connects later is picked up and a disconnected one falls back to Android's default.

Offered outputs are media-capable ones (speaker, wired, USB, A2DP and LE audio, HDMI, hearing aid, dock, line). Bluetooth SCO headset microphones are not offered as inputs: they only work in call mode, which would also drop Bluetooth headphones from A2DP to call-quality audio. A USB microphone with A2DP headphones therefore works as a pair; a Bluetooth headset's own microphone does not.

## Easy Effects

Checked 2026-12-22 on x86_64 copies of TAWC's Debian and Arch installs and, with Debian, on the Lenovo tablet (Zen calls of 150 s each: no lost sound, no buffer errors). Easy Effects adds `easyeffects_source` and `easyeffects_sink` and moves every recording and playback stream to them through `target.object` metadata, so a browser keeps showing "Android microphone" and still gets the processed sound. They have session priority 0 and never become the default device.

- Microphone (RNNoise + compressor): speech level unchanged, noise in pauses from -39 dB to silence, 29 ms later than without. It opens the Android microphone for about 10 s when it starts, then only while something records (closes about 10 s after).
- Closing its window keeps it running and processing (service mode); the tile shows the window again; Quit in its menu ends it, and streams go back to the Android devices, also after a hard kill or a crash (a running recording has no gap; rare crashes: [../issues/easyeffects-crash-first-page-open.md](../issues/easyeffects-crash-first-page-open.md)). While it runs, so does the distro's session; the battery settings end it 60 s after the last other app ([battery.md](battery.md)).
- On the tablet it takes 20 to 25% of a (slow) core with RNNoise and compressor on, also in a call.
- Program sound passes through it too (its default, off per program under "Excluded apps"), at about 2 to 3% of a core.

## Known limits

- No audio focus: Linux sound mixes with other Android apps instead of pausing them. Media keys reach players that offer MPRIS ([notifications.md](notifications.md) "Media controls").
- No echo cancellation on the Android side: `MIC` is unprocessed apart from the device's defaults; WebRTC apps run their own. Use headphones for calls.
- Android's speaker path isn't ours to shorten: Bluetooth adds its own delay, and the fast path needs a device that offers it.

## Why this design

PipeWire is what Linux desktops run, and `pipewire-pulse` covers PulseAudio clients (Firefox) with PipeWire's own Pulse server implementation, so TAWC doesn't implement any client protocol. An own module instead of PipeWire's pipe-tunnel, because that one has a fixed 170 ms microphone buffer, can't say when a recording starts, how late the sound is or that it is silent, and can't follow Android's clock. Rejected: `tawc-audio` as a process of its own (easy to restart, but every cycle wakes it for each device: 2.4 times the wakeups in a call on the PC), as the graph's driver on Android's clock (no correction needed, but a stalled app would freeze every Linux program with sound), shared memory instead of a socket (needs its own wakeups and cleanup), AAudio (`AudioTrack` offers the same fast path), a fake ALSA device (Android apps can't reach `/dev/snd`, and desktop audio isn't just one PCM), a PulseAudio protocol server inside TAWC (stream control, timing, volume, subscriptions and client quirks are far more than PCM over a socket), embedding a PipeWire server in the app (Bionic builds of PipeWire and its plugins, and audio server crashes inside the compositor process), and network Pulse (Unix endpoints under app-private storage are easier to permission and clean up). Plain PulseAudio with its pipe sink/source would also work and has fewer processes; it stays the fallback if PipeWire's process count or pipe behavior becomes a problem.
