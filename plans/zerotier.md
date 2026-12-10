# ZeroTier networks in TAWC

Status: behaviour agreed with the user on 2026-12-10. All three releases are built (see [notes/zerotier.md](../notes/zerotier.md)); delete this plan once they're checked on the phone. Changes from this plan found while building: Android can't add addresses to a running VPN, so connecting another network while a route-all distro runs drops its open connections once; tawcroot ties sockets at connect/send time rather than at socket(), so loopback keeps working. Android and kernel facts below were checked against AOSP `main` and Linux v5.15 on 2026-12-10; re-check the ones marked "verify on the phone" before relying on them.

## Goal

TAWC runs its own ZeroTier node. ZeroTier networks are defined in TAWC and linked to distros. A network with "Route all traffic" sends all of its linked distros' traffic through its exit node, so the phone's real IP never reaches anything those distros talk to. Other apps on the phone are untouched unless a network is explicitly shared with them.

Terms used here:

- **Network**: a ZeroTier network configured in TAWC's ZeroTier screen.
- **Linked distro**: a distro linked to one or more networks. **Unlinked distro**: no networks.
- **Route-all network**: a network with "Route all traffic" on. **Route-all distro**: a distro linked to a route-all network.
- **Shared network**: a network with "Share with all apps" on.
- **Tunnel**: TAWC's Android VPN interface, which carries every connected network.

## Behaviour

### ZeroTier screen

- An entry in Settings. It shows TAWC's node ID (with a copy button), whether the node is online, the networks, and the history.
- Adding a network: type its 16-digit network ID. TAWC contacts the network right away without taking the VPN, so the node appears in ZeroTier Central for authorization and the regular ZeroTier app is not disturbed. Until authorized, the network shows "Waiting for authorization in ZeroTier Central" with the node ID.
- Per network:
  - name (taken from Central), network ID, assigned addresses, status;
  - "Route all traffic", off by default;
  - "Share with all apps", off by default;
  - linked distros (multi-select);
  - "Disconnect when the last distro stops", on by default;
  - "Block ando in linked distros", on by default, shown only with "Route all traffic" on;
  - Connect / Disconnect, Remove.
- History: connects, disconnects (manual or automatic), drops, VPN takeovers by other apps, exit node unreachable and back, shutdowns, refused starts. Kept on the phone for 30 days, 24-hour times.
- A distro's card in Settings lists its networks read-only and links to the ZeroTier screen.
- ZeroTier Central with its default roots is the only supported setup. No custom planet or moons.

### Linking

- A network has zero or more linked distros. A distro has zero or more networks, at most one of them route-all (a distro can't leave through two exit nodes).
- Link and setting changes apply the next time the distro starts.
- Links are not part of a distro export. Removing a network or uninstalling a distro removes its links.

### Start gate

- Applies to every way a linked distro or one of its programs starts: launcher, home screen shortcut, terminal tab, Run command, Update packages, Remote access Start, the audio stack, TAWC's own maintenance commands, the dev broker.
- Steps, all before any distro process starts:
  1. Android's VPN permission dialog, if another app was the VPN since TAWC last was. Cancelling means nothing starts.
  2. Connect the tunnel and join every network the distro is linked to.
  3. Wait until each network is authorized and has an address.
  4. For a route-all network: Central must provide a default route (0.0.0.0/0 via the exit node member), and the self-test must pass (see Architecture).
  5. For a route-all network: the exit node must answer. If it doesn't, the start is refused with a "Start anyway" button.
- Timeout 30 s, then the start is refused with the reason. A network that isn't authorized fails at once, naming the node ID.
- While waiting, a launched app's splash window shows "Connecting to ZeroTier: <networks>". Starts from TAWC's own UI show a progress dialog.

### Connecting and disconnecting

- **Manual**: Connect in the ZeroTier screen joins the network without starting anything. It stays connected until Disconnect.
- **Automatic**: a network connected by a distro start disconnects when the last process of its linked distros ends, background processes included. Only while that network's "Disconnect when the last distro stops" is on (the default); when it's off, the network stays connected until Disconnect.
- Disconnecting a network with running linked distros asks first. Route-all distros of that network are shut down; the others keep running without the network.
- The tunnel exists while any network is connected.
- The notification's Exit disconnects everything.
- Never connects at boot. Android's Always-on VPN is not supported for TAWC, and "Block connections without VPN" must never be set for TAWC (while the tunnel covers only TAWC it would block every other app).

### Route all traffic

- Per network, off by default. Without a default route in Central the network can't serve a route-all start.
- A route-all distro sends everything, IPv4 and IPv6, through the network's exit node. If the network has no IPv6 address and route, IPv6 is blocked for that distro and programs fall back to IPv4.
- Its connections are bound to the tunnel interface; the kernel refuses to send them anywhere else, including after the tunnel disappears.
- Servers in a route-all distro are reachable only through its own networks.
- Its programs see only loopback and the tunnel's addresses (interface lists and netlink are filtered), which also stops WebRTC from exposing the phone's real addresses. No Firefox settings needed.
- It reaches its own networks and the internet through its exit node. It can't reach the local Wi-Fi, other TAWC networks, or shared networks it isn't linked to.
- ando is blocked while the route-all network's "Block ando in linked distros" is on (the default): commands run through ando are plain Android processes outside tawcroot, so their connections can't be bound to the tunnel. While blocked, the distro's ando switch is greyed with the reason. With the block off, the distro's own ando switch decides, and ando commands go out directly with the phone's real IP.
- **Tunnel gone** (another app took the VPN, the VPN was switched off in Android settings, the tunnel crashed, the network was disconnected by hand): the distro is shut down at once. Programs get SIGTERM, then SIGKILL after 5 s. Bound connections can't leak in the meantime.
- **Exit node unreachable** with the tunnel still there: nothing leaks, traffic just stops. The distro keeps running; an alert appears after about 30 s and clears itself when the node is back.
- Nothing restarts on its own after a shutdown.

### Without route all

- A linked distro reaches its networks' addresses, and the extra routes Central pushes for them (for example a home LAN behind a member), through the tunnel. Everything else goes out the phone's normal connection.
- When the tunnel drops, the distro keeps running and only loses the networks. The notification offers Reconnect.

### Sharing with all apps

- Per network, off by default. While at least one shared network is connected, the tunnel covers all apps; otherwise it covers only TAWC.
- A shared network is reachable by every app, by TAWC itself and by every distro, except route-all distros not linked to it.
- A shared network with route all sends the whole phone through its exit node, like the regular ZeroTier app.
- Networks that aren't shared stay invisible to other apps even while the tunnel covers all apps.
- DNS: a shared network's DNS servers from Central are used if set; otherwise the phone's DNS is left alone.
- **Combinations that can't be connected together:**
  - a shared network and a route-all network that isn't shared (its "everything" route would then cover the whole phone);
  - two shared route-all networks (the phone can exit through only one).

  TAWC asks before resolving a conflict and never switches on its own. Starting a distro: "Debian needs Privacy, which can't run while Home is shared with all apps. Disconnect Home and start Debian?" Connecting: "Sharing Home shuts down Debian. Continue?"
- Ways around the first conflict, not planned: TAWC in a work profile (its own VPN), or TAWC forwarding every app's internet traffic itself.

### Everything else

- **Unlinked distros** behave like any other app on the phone: they reach shared networks and nothing else of TAWC's.
- **TAWC's own traffic** (downloads, installs) behaves like any other app's: shared networks yes, other networks never.
- **Remote access:**
  - Listens on Wi-Fi and on the distro's own networks only.
  - For a route-all distro, the relay connection, `ssh -L`/`-W` forwards and the GitHub key fetch go through that distro's route-all network.
- **The regular ZeroTier app** can't be connected while TAWC's tunnel runs (one VPN per profile). Starting TAWC's tunnel disconnects it, and connecting it later takes the VPN from TAWC (route-all distros shut down). It must not be set as Always-on VPN, or Android refuses TAWC's tunnel. The same applies to any other VPN, including Samsung's Secure Wi-Fi auto-protect.
- **Overlapping address ranges**: two connected networks whose ranges overlap are refused; the message names the distro holding the other network. A network overlapping the current Wi-Fi's range takes precedence for the apps it covers, with a warning.
- **TAWC's node identity** lives in its app data. Reinstalling TAWC means a new node ID to authorize.
- **Battery**: ZeroTier keepalives and the exit node check cost a little while a network is connected.
- **Threat model**: protects against programs leaking by accident (browsers, WebRTC, apps ignoring proxy settings). It doesn't stop malicious code inside the distro that deliberately works around TAWC.

### Notifications

- The persistent "TAWC running" notification exists whenever a network is connected, and has one line per network, for example:
  - "Privacy: all traffic (Debian)"
  - "Home: shared with all apps"
  - "Lab: connected"
  - "Privacy: exit node unreachable since 14:32"
  - "Privacy: connecting"
- A separate "ZeroTier alerts" channel (sound and vibration set in Android settings) for:
  - exit node unreachable;
  - distro shut down, with the reason and time;
  - VPN taken by another app, with Reconnect when distros without route all are still running.

  Alerts clear themselves when the problem is gone.
- No public IP is queried or shown anywhere.

## Architecture

### Pieces

1. **ZeroTier core.** ZeroTierOne 1.16.2, only `node/` (the core with the C API in `include/ZeroTierOne.h`), MPL-2.0. Vendored as `deps/ZeroTierOne`, pinned in `deps/deps.list`, built with the NDK in the Docker toolchain. Not `service/` (desktop daemon) and not `nonfree/` (controller). TAWC writes its own driver:
   - UDP I/O on sockets protected from the tunnel;
   - timers through `ZT_Node_processBackgroundTasks`;
   - state (`identity.secret` 0600, network configs) under `<filesDir>/zerotier/`;
   - `pathCheck` refusing physical paths inside ZeroTier ranges, so the node never tunnels through itself.

   Rust, in its own crate linked into the app's `.so` like `remote/`, binding the C API.
2. **Bridge.** The tunnel carries IP packets; ZeroTier networks are virtual Ethernet. The bridge keeps ARP/NDP tables per network and derives ZeroTier MACs from network ID and node address. Reference: the ZeroTier Android client's `TunTapAdapter` (kaaass/ZerotierFix fork). Per packet:
   - pick the network by the source address (each network gives TAWC its own address);
   - destination in that network's ranges or managed routes: deliver inside the network;
   - otherwise, if the network is route-all: send to its exit node (the `via` of the default route);
   - otherwise drop.

   In the all-apps shape, the first packet of each flow to a network that isn't shared is checked with `ConnectivityManager.getConnectionOwnerUid` (API 29+, active VPN app only). The result is cached per flow, and other apps' flows are dropped.
3. **VPN service** (Kotlin):
   - addresses of the connected networks;
   - routes: their ranges and managed routes, plus `0.0.0.0/0` and `::/0` while any route-all network is connected;
   - `addAllowedApplication(own package)` in the TAWC-only shape, no app list in the all-apps shape;
   - `allowBypass` never set (it must stay constant for in-place updates);
   - MTU matching ZeroTier's;
   - DNS from shared networks;
   - `setUnderlyingNetworks` following the default network;
   - `onRevoke` raises the "tunnel gone" event.
4. **tawcroot network policy** (new `net_policy.c`). Hooks `socket`, `connect`, `sendto`, `sendmsg` for AF_INET/AF_INET6 only. `sendto`/`sendmsg` are already trapped; `socket`/`connect` handlers exist. It keeps a per-fd "decided" state in the fd table. Inputs:
   - the distro id from the launch;
   - live state from `<filesDir>/zerotier/state`: tunnel ifindex and netId, per-network addresses, ranges and flags, shape, generation counter. The app rewrites it atomically; tawcroot re-reads it when the generation changes.

   Actions:
   - **Route-all distro**:
     - at `socket()`: `SO_BINDTODEVICE` to the tunnel, and select the tunnel's network through netd;
     - no tunnel: refuse with `ENETUNREACH`;
     - at `connect`/first send: bind the source to the right network's address; refuse unlinked TAWC ranges.
   - **Linked distro without route all**, at `connect`/first send:
     - destination in a linked range: select the tunnel's network and bind the source;
     - destination in an unlinked TAWC-only range: refuse;
     - otherwise, if the tunnel carries a default route: protect from the VPN.

     A UDP socket keeps the decision of its first destination.
   - **Unlinked distro**: in the TAWC-only shape with a default route, protect from the VPN at `socket()`. In every shape, refuse TAWC-only ranges.
   - **Interface hiding for route-all distros**: filter `RTM_GETADDR`/`RTM_GETLINK` replies in `rtnl_emu.c` and the `SIOCGIFCONF` result down to loopback and the tunnel.
   - **Talking to netd**: `FwmarkCommand` (`SELECT_NETWORK` with netId, `PROTECT_FROM_VPN`) plus the fd via SCM_RIGHTS over `/dev/socket/fwmarkd`, int reply (`system/netd/include/FwmarkCommand.h`). It's a private but long-stable ABI. Fallback: pass the fd to the app, which calls `VpnService.protect` / `Network.bindSocket`.
5. **Start gate** (Kotlin, one suspend function) called from `UserRootfsSession.startInside`, `TerminalPane.spawn`, `RemoteSession` start, `AudioStack` start and the `LaunchRegistry` splash path. tawcroot's policy is the backstop: a route-all distro started through a missed path still can't open a connection without the tunnel.
6. **Shutdown**: per distro, SIGTERM then SIGKILL after 5 s (the `ProcessScanner.killAllInRootfs` machinery); terminal tabs end, windows close, that distro's Remote access stops.
7. **Exit node monitor**: the bridge sends an ICMP echo to the exit node's ZeroTier address every 10 s (no kernel socket, nothing outside ZeroTier). It reports unreachable after 3 misses and reachable on the first answer. Peer info from `ZT_Node_peers` shows the path in the screen.
8. **Self-test**: `tawcroot --net-selftest <distro>` creates a socket exactly as a route-all program would and sends one UDP packet to 192.0.2.1 (TEST-NET-1). The bridge must see it arrive from the distro's route-all address; it drops it. Nothing leaves the phone.
9. **Session service**: new hold reason `ZeroTier(networks)` keeps the foreground service and notification up while a network is connected; a new alerts channel.
10. **Storage**: `<filesDir>/zerotier/networks.json` (networks, flags, links), `identity.secret`, `history.jsonl` (trimmed to 30 days), `state` (for tawcroot).

### Tunnel shapes and rebuilds

- Android has no call to add a route to a running VPN; routes change only through a new `establish()`. Android hands over in place (same network, same netId, new tun interface) as long as `allowBypass` and the app lists don't change. Changing the app list (TAWC-only to all-apps or back) creates a new network: TAWC's open connections in its networks break once. No shutdowns result, because TAWC caused it.
- Route-all sockets are bound to the tun interface, so any rebuild would break them. TAWC therefore never rebuilds while a route-all distro runs:
  - with a default route present, adding or removing a network needs no new route, only `VpnService.addAddress`/`removeAddress`;
  - shape switches can't happen while a route-all distro runs (the conflicts above prevent it, or the switch shuts that distro down anyway);
  - DNS and MTU stay fixed while a route-all distro runs.
- When a route-all network first comes up, unlinked distros' already-open connections get pulled into the tunnel and stall once (their new sockets are protected). Programs reconnect; a call in such a distro drops.

### Why bind to the interface

Selecting the tunnel's netId alone is not fail-closed:
- netd's split-tunnel rule (`RouteController::modifyVpnFallthroughRule`, priority 28000) sends packets marked with the VPN's netId out the default network when the VPN's table has no route for them.
- On a takeover, `Vpn.prepareInternal` calls `agentDisconnect()` and then `jniReset(interface)` right away. ConnectivityService removes netd's rules for the network later, on its own thread.
- In that window the tun is down and its routes are gone, but the fallthrough rule still exists.

`SO_BINDTODEVICE` makes the kernel route the socket only through that interface; once it is down or gone, sends fail. Since Linux 5.7 an unprivileged process may bind an unbound socket to a device once and can't change it afterwards without CAP_NET_RAW (`net/core/sock.c`, `sock_bindtoindex_locked`).

## Checked facts

- One VPN per user profile; another app preparing a VPN revokes the current one (`VpnService` docs, `Vpn.prepareInternal`).
- An always-on VPN of another app blocks TAWC: `Vpn.prepare` refuses ("Stop an existing always-on VPN from being dethroned by other apps").
- In-place handover needs unchanged `allowBypass` and allowed/disallowed apps (`Vpn.updateLinkPropertiesInPlaceIfPossible`); it still swaps the tun interface.
- The VPN owner's UID may protect sockets (`networkSetProtectAllow(mOwnerUID)` on prepare; `NetworkController::canProtect`). Distro processes share TAWC's UID.
- Incoming packets get `explicitlySelected` and `protectedFromVpn` marks (`RouteController::modifyIncomingPacketMark`), so replies to inbound connections (Remote access over Wi-Fi) go back the way they came, around the VPN.
- `getConnectionOwnerUid` is available to the active VPN app from API 29.
- ZeroTierOne 1.16.2: `node/`, `osdep/`, `service/` are MPL-2.0 (GPL-compatible); `nonfree/` is separate and not used.
- **Verify on the phone:**
  - `SO_BINDTODEVICE` allowed for `untrusted_app` (no SELinux or BPF block expected);
  - fwmarkd `SELECT_NETWORK`/`PROTECT_FROM_VPN` from a tawcroot process;
  - `addAddress` without a rebuild;
  - Remote access over Wi-Fi with the tunnel up;
  - `getConnectionOwnerUid` for other apps' flows.

## Releases

Next minor versions, one feature each, built as usual (`scripts/docker/build-apk.sh --release --version X.Y.Z --name <feature>`). Each ships with a checklist for the user.

1. **zerotier-networks**: core, bridge, VPN service (TAWC-only shape, no default route), ZeroTier screen, links, start gate on every path, manual and automatic connect, notification lines, history, refusal of unlinked ranges, Remote access listener scope. Checklist:
   - authorize the node in Central;
   - a linked distro reaches a member (`ping`, `curl`), an unlinked one doesn't;
   - Remote access over Wi-Fi works with the tunnel up;
   - connecting the regular ZeroTier app leaves distros running, with the notification and Reconnect;
   - the Android VPN dialog appears when expected.
2. **zerotier-route-all**: default routes, interface binding plus network selection plus source binding, protection for other distros, interface hiding, ando block, shutdown, exit node monitor and alert, refusal with "Start anyway", self-test, Remote access through the tunnel. Checklist:
   - `curl https://ifconfig.me` in the route-all distro shows the exit IP, and in an unlinked distro the phone's IP;
   - `curl -6` fails or shows the exit;
   - a WebRTC test page shows only the tunnel's address;
   - with a `curl` loop logging its answers, connecting the regular ZeroTier app shuts the distro down, and the log never shows the phone's IP;
   - starting another distro with another network doesn't interrupt the route-all distro's connections.
3. **zerotier-share**: all-apps shape, owner checks, conflict dialogs, DNS from shared networks. Checklist:
   - an Android browser reaches a host in a shared network but not in a network that isn't shared;
   - both conflict dialogs work.

## Docs to update during implementation

- New `notes/zerotier.md` (from this plan; delete the plan when done) and an entry in `notes/README.md`.
- `notes/building.md` (ZeroTierOne dep and build), `notes/licensing.md` (MPL-2.0 component), `deps/deps.list`.
- `notes/tawcroot/` (network policy), `notes/session-service.md` (hold reason, alerts channel), `notes/remote-access.md` (listener scope, tunnel), `notes/ando.md` (blocked in route-all distros by default).

## Risks

- If the phone refuses `SO_BINDTODEVICE`, route all falls back to network selection plus source binding plus tawcroot checks, which leaves a short window during a takeover by another VPN app. Tell the user before shipping route all in that case.
- fwmarkd is a private protocol; the fallback through the app is slower per socket.
- If `addAddress` turns out to rebuild the tun, adding a network while a route-all distro runs resets its connections (no leak).
- Non-route-all distros: a UDP socket used for both a linked network and the internet keeps its first decision.
- The NDK build of the ZeroTier core and the bridge are the largest new pieces; this is the biggest feature since the webcam.
