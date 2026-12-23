# Audio

Linux apps get sound output and microphone input through a PipeWire stack inside the rootfs, bridged to Android through two FIFOs in the shared `/usr/share/tawc/`. Status: implemented 2026-12-09, compiled but not yet verified on a device.

## Shape

```text
Linux app (Pulse, PipeWire or ALSA client)
  -> pipewire-pulse / pipewire-alsa -> pipewire (rootfs)
  -> libpipewire-module-pipe-tunnel sink -> /usr/share/tawc/audio/out.fifo
  -> AudioBridge output thread -> AudioTrack (USAGE_MEDIA)

AudioRecord (MediaRecorder.AudioSource.MIC)
  -> AudioBridge input thread -> /usr/share/tawc/audio/in.fifo
  -> libpipewire-module-pipe-tunnel source -> pipewire -> recording app
```

Formats are fixed: s16 stereo 48 kHz out, s16 mono 48 kHz in. PipeWire resamples and remixes for clients.

Code: `app/src/main/java/me/phie/tawc/audio/` (`AudioStack` runs the guest side, `AudioBridge` moves PCM, `AudioDevices` lists and matches devices). Guest files ride in `app/src/main/assets/audio/` and are copied on every start to the app's `share/audio/` (guest `/usr/share/tawc/audio/`): `tawc-audio.sh`, and the drop-ins `config/pipewire/pipewire.conf.d/50-tawc.conf` and `config/wireplumber/wireplumber.conf.d/50-tawc.conf`. The script exports `XDG_CONFIG_HOME` to that `config/` dir for the three daemons only, so the distro's own `/etc` stays untouched and the drop-ins apply on top of the distro defaults.

## Guest side

`tawc-audio.sh` exits 3 if `pipewire`, `wireplumber` or `pipewire-pulse` is missing; otherwise it starts all three, and stops all of them on SIGTERM or as soon as one exits. New Debian installs get `pipewire pipewire-alsa pipewire-pulse wireplumber libpulse0` (`AptCommon.DEFAULT_BASE_PACKAGES`), Arch-family installs `pipewire pipewire-alsa pipewire-pulse wireplumber`. Older installs need them installed by hand; until then the app logs `audio: no sound for this distro ...` and retries at most every 30 s.

The WirePlumber drop-in disables the hardware monitors (ALSA, BlueZ, V4L2, libcamera) and the logind/portal/reserve-device features: Android owns the hardware, and the session bus TAWC runs for notifications (notes/notifications.md) has none of those services. The bridge nodes (`tawc-output`, `tawc-input`) have `priority.session = 2000` and `node.virtual = false`, so they are the defaults. Graph timing comes from PipeWire's default `Dummy-Driver` (system clock).

`RootfsEnv` sets `PULSE_SERVER=unix:/tmp/pulse/native` (what libpulse would derive from `XDG_RUNTIME_DIR=/tmp` anyway). PipeWire's socket is `/tmp/pipewire-0`.

Two tawcroot behaviours the stack depends on (notes/tawcroot/path-translation.md):

- PipeWire's access module opens each client's `/proc/<pid>/root` to probe for flatpak. When that failed (it was `-ENOENT` for any pid but the caller's), every client counted as a flatpak app waiting for a portal: `wpctl`, pipewire-pulse's connections and ALSA clients hung after connecting, and WirePlumber spun at full CPU in its startup check. A peer's root now opens as the guest root.
- libpulse sends `SCM_CREDENTIALS` with `getuid()`, the virtual 0, in its first packet; the kernel refused it with `EPERM`, so no PulseAudio client (Firefox) could connect and Firefox saw no devices at all (no mic prompt). tawcroot's `sendmsg` now retries such sends with the real ids.

Debugging from a shell in the distro (Remote access works): `wpctl status` should list both bridge nodes with `*` defaults within a second; if it hangs, check `pw-dump Client` for `pipewire.sec.flatpak` and WirePlumber's CPU use.

## Lifetime

`AudioStack.ensure` runs from `UserRootfsSession.startInside` (launcher, Run command, broker) after its hold is taken, and from `TerminalSessions.add`. It starts the stack with `method.startInside(rootfs, "exec /bin/sh /usr/share/tawc/audio/tawc-audio.sh")`, which makes the script a session leader, so its pid is the process group of all three daemons. The stack takes no hold: when the last hold goes, `SessionService`'s stray watch calls `AudioStack.stopIfIdle()` before counting guests (SIGTERM to the group, SIGKILL after 2 s), so it never shows up as background processes or keeps the notification alive. Notification Exit and turning audio off in Settings stop it too. All start/stop work runs on one executor thread, so a stop always completes before the next start.

One stack at a time: the FIFOs are shared by every install, so while one distro's stack runs, another distro started alongside gets no audio. Before a start, leftover `pipewire`/`wireplumber`/`pipewire-pulse` processes in that rootfs (from an earlier app process that died with guests alive) are stopped through `ProcessScanner`, so a user-run PipeWire in the same distro is also replaced while TAWC audio is on.

Integration tests run with audio off (`Settings` test store), so the stack never adds guest processes to them.

## Bridge details

Both sides open both FIFOs `O_RDWR|O_NONBLOCK`: opens never block and nobody sees EOF/HUP when the other side restarts.

Output: the thread drains the FIFO into a 1 s ring and writes 10 ms chunks to the `AudioTrack` (60 ms buffer) with blocking writes. Nothing adjusts for drift between PipeWire's timer and the DAC clock; instead, queued data beyond 120 ms is dropped down to 20 ms, so latency stays bounded at the cost of a rare tiny skip. The track is paused after 3 s without data, and stale FIFO contents are discarded when the bridge starts.

Idle costs nothing: with no sound to play (track paused) and nothing recording, both threads sleep in an untimed `poll` on their FIFO plus a wake pipe that `AudioBridge.stop` writes to. (They used to wake every 200 ms to look at the stop flag.)

Input: nothing tells Android when a Linux app starts recording, but the pipe-tunnel source only reads its FIFO while its node runs, i.e. while something records. So the idle input thread keeps the FIFO full of silence; when PipeWire drains it, a recording started, and the thread opens an `AudioRecord` and streams 10 ms chunks. When the FIFO then stays full for 1 s (the node stopped), recording ended and the microphone closes, about 1.7 s after the app stops. Android's privacy indicator therefore shows exactly while Linux records (checked 2026-12-23: none with Zen open or playing sound). Permission and recording in the background: notes/session-service.md "Microphone and camera". With the microphone off in Settings, or `RECORD_AUDIO` not granted, the thread feeds real-time-paced silence instead. The pipe-tunnel source holds a fixed 8192-frame (170 ms) buffer (`target_buffer` in `module-pipe-tunnel.c`, not configurable), which is most of the input latency.

## Settings and routing

Settings, Audio card: "Sound for Linux apps" (default on), "Output", "Microphone for Linux apps" (default on since 1.48.0; `RECORD_AUDIO` is requested when an app first records, or by ticking it), "Microphone". A device pick is stored as `type|productName|address` (`AudioDevices.keyOf`), because `AudioDeviceInfo.getId()` changes on every reconnect; matching falls back to type + product name, since USB addresses (`card=N;device=M`) change between plug-ins. An empty key means Android's default route. Picks are applied with `setPreferredDevice` on the live streams immediately, and again on every `AudioDeviceCallback` add/remove, so a device that connects later is picked up and a disconnected one falls back to Android's default.

Offered outputs are media-capable ones (speaker, wired, USB, A2DP and LE audio, HDMI, hearing aid, dock, line). Bluetooth SCO headset microphones are not offered as inputs: they only work in call mode, which would also drop Bluetooth headphones from A2DP to call-quality audio. A USB microphone with A2DP headphones therefore works as a pair; a Bluetooth headset's own microphone does not.

## Easy Effects

Checked 2026-12-22 on x86_64 copies of TAWC's Debian and Arch installs and, with Debian, on the Lenovo tablet (Zen calls of 150 s each: no lost sound, no buffer errors). Easy Effects adds `easyeffects_source` and `easyeffects_sink` and moves every recording and playback stream to them through `target.object` metadata, so a browser keeps showing "Android microphone" and still gets the processed sound. They have session priority 0 and never become the default device.

- Microphone (RNNoise + compressor): speech level unchanged, noise in pauses from -39 dB to silence, 29 ms later than without. It opens the Android microphone for about 12 s when it starts, then only while something records (closes about 10 s after).
- Closing its window keeps it running and processing (service mode); the tile shows the window again; Quit in its menu ends it, and streams go back to the Android devices, also after a hard kill or a crash (a running recording has no gap; rare crashes: [../issues/easyeffects-crash-first-page-open.md](../issues/easyeffects-crash-first-page-open.md)). While it runs, so does the distro's session; the battery settings end it 60 s after the last other app ([battery.md](battery.md)).
- On the tablet it takes 20 to 25% of a (slow) core with RNNoise and compressor on, also in a call.
- Program sound passes through it too (its default, off per program under "Excluded apps"), at about 2 to 3% of a core.

## Known limits

- No audio focus: Linux sound mixes with other Android apps instead of pausing them, and Android media keys don't reach Linux players.
- No echo cancellation on the Android side: `MIC` is unprocessed apart from the device's defaults; WebRTC apps run their own. Use headphones for calls.
- Latency is roughly 60-80 ms out (plus Bluetooth's own) and about 200 ms in.

## Why this design

PipeWire is what Linux desktops run, and `pipewire-pulse` covers PulseAudio clients (Firefox) with PipeWire's own Pulse server implementation, so TAWC doesn't implement any client protocol. The pipe-tunnel module gives a fixed-format PCM edge that maps directly onto `AudioTrack`/`AudioRecord`. Rejected: a fake ALSA device (Android apps can't reach `/dev/snd`, and desktop audio isn't just one PCM), a PulseAudio protocol server inside TAWC (stream control, timing, volume, subscriptions and client quirks are far more than PCM over a socket), embedding a PipeWire server in the app (Bionic builds of PipeWire and its plugins, and audio server crashes inside the compositor process), and network Pulse (Unix endpoints under app-private storage are easier to permission and clean up). Plain PulseAudio with its pipe sink/source would also work and has fewer processes; it stays the fallback if PipeWire's process count or pipe behavior becomes a problem.
