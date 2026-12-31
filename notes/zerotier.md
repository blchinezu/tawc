# ZeroTier networks

TAWC runs its own ZeroTier node, separate from the ZeroTier app, and gives distros ZeroTier networks of their own through an Android VPN that covers only TAWC.

Status: built in 1.2.0 to 1.4.1 (2026-12-10), the Wi-Fi lists in 1.46.0. Used on the S23: joining a network, the start gate, reaching a member, automatic disconnect, route all through an exit node with its self-test, sharing with all apps. Changing networks: tested in a lab only so far (see that section). Never checked: Remote access over Wi-Fi with the tunnel up, the shutdown when another VPN app takes over a route-all network, the exit node alert.

## Pieces

| Where | What |
|---|---|
| `deps/ZeroTierOne` | ZeroTierOne 1.16.2, pinned in `deps/deps.list`. Only the core (`node/`, `osdep/OSUtils`) is compiled. |
| `zerotier/src/stubs/prometheus/save_to_file.h` | Stand-in for the core's metrics-file writer, first on the include path. The original's global instance (`node/Metrics.cpp`) starts a thread when the library loads that wakes every 10 ms for the life of the app, ZeroTier in use or not. |
| `zerotier/src/shim.cpp` | Flat C API over the core: plain structs instead of `sockaddr_storage` and `ZT_VirtualNetworkConfig`, so Rust never depends on their layout (`shim_layout` test checks the one struct it mirrors). |
| `zerotier/src/node.rs` | The driver thread: the node, two UDP sockets (IPv4/IPv6 on a random saved port; the ZeroTier app owns 9993), the tunnel fd, state files, a JSON status snapshot, and the phone's own addresses told to the core every minute (`ZT_Node_addLocalInterfaceAddress`) so peers on the same Wi-Fi connect directly. Commands arrive over a channel woken by an eventfd; every core call and callback happens on this thread. |
| `zerotier/src/batch.rs` | Several UDP datagrams per system call (`recvmmsg`, `sendmmsg`) in buffers that are used again (below). Host-tested. |
| `zerotier/src/exits.rs` | When a route-all network's exit node is asked for a sign of life and when it counts as unreachable. Pure logic, host-tested. |
| `zerotier/src/uplink.rs` | Which address families the core may use on the phone's network, and when it starts over because no exit node answers. Pure logic, host-tested. |
| `zerotier/src/bridge.rs` | Tunnel IP packets to and from ZeroTier Ethernet frames: network picked by source address (else longest route), next hop by managed route, MACs learned with ARP (requests answered for TAWC's addresses, packets queued while asking). IPv4 only; IPv6 is dropped. Pure logic, host-tested. |
| `compositor/src/zerotier_jni.rs` | `NativeBridge.nativeZt*` and the `onZtChanged` callback. |
| `app/.../zerotier/ZeroTier.kt` | The manager: configured networks (`<filesDir>/zerotier/networks.json`), which are connected (by hand or by a distro start), which the tunnel carries, the session hold, automatic disconnect. |
| `ZtVpnService.kt` | The tunnel: `addAllowedApplication(own package)`, the networks' IPv4 addresses, subnets and managed routes (default routes left out for now), MTU from the networks (1280 to 2800). Protects the node's UDP sockets before establishing. |
| `ZtGate.kt`, `ZtConnectActivity.kt` | The start gate and its dialog. |
| `pages/NetworkPages.kt` | Settings, Networks: the networks, Wi-Fi exceptions, node ID, history. A distro's page, Networks: which of them it uses. |
| `../sync/ZtSync.kt` | A distro's networks kept the same on other devices ([sync.md](sync.md), "ZeroTier"). |
| `ZtUplink.kt` | The network the phone's own traffic takes, and when it changes. |
| `ZtWifi.kt` | The Wi-Fi the phone is on and its name, for the Wi-Fi lists. |
| `ZtLocationAsk.kt` | Gets what Wi-Fi names need: Android's location question, the app's page once Android no longer asks, or the Location switch. For the ZeroTier screen and the start gate. |

State lives under `<filesDir>/zerotier/`: `networks.json`, `history.jsonl` (30 days), and `node/` for the node (`identity.public`, `identity.secret` 0600, `port`, `networks.d/`, `peers.d/`, `planet` once the roots send one).

The core's AES-GMAC-SIV runs on the CPU's AES and PMULL instructions (`-march=armv8-a+crypto` in `zerotier/build.rs`); the core checks the CPU at start and has a software path for one without them.

## Behaviour

- The node runs while the ZeroTier screen is open or a network is connected, and stops 10 s after neither holds. While running it joins every configured network, so authorization state shows on the screen without taking the VPN.
- A network is "connected" when the tunnel should carry it. It enters the tunnel once its status is `OK` with an IPv4 address. Two connected networks with overlapping ranges: the later one is held back with a "its addresses overlap" problem.
- Every change re-establishes the tunnel with the new set (`ZtTunnelSpec`); with an unchanged app list Android swaps the interface in place. No network connected: the service stops.
- **Start gate**: `EntryLauncher.launch` (launcher, home screen shortcuts, relaunch), `Runs` (updates and installs), terminal windows and Remote access Start call `ZtGate.runWhenConnected`. If the distro's networks aren't all in the tunnel, `ZtConnectActivity` asks for Android's VPN permission if needed, connects them, waits up to 30 s and then runs the start, or explains why not (not authorized, with the node ID; not found; overlap; timeout). Backstops: `UserRootfsSession.startInside` and `TerminalPane.spawn` refuse with an IOException when the networks aren't connected.
- **Automatic disconnect**: networks connected by a distro start, with "Disconnect when the last distro stops" on, are checked every 15 s once up 30 s; after two checks in a row with no program in any linked distro (`ProcessScanner.busyInstalls`; a running Syncthing counts too), they disconnect. Networks connected by hand stay.
- **Another app takes the VPN** (`onRevoke`): every network is disconnected, distros keep running, and a "ZeroTier alerts" notification says so.
- **Notification**: while a network is connected, a `Reason.ZeroTier` hold keeps the session service up; each network gets a line in the expanded notification ("home: connected", "home: connecting", "home: waiting for authorization").
- **Exit** of a distro disconnects the networks no other running distro uses, the last distro's Exit all of them; uninstalling a distro drops its links.
- **Remote access** local mode leaves out TAWC's addresses in networks not linked to the distro.
- **History**: added, removed, connecting, connected, disconnected (with why), on the screen with 24-hour times.

## Route all traffic (release 2)

A network with "Route all traffic" sends everything of its linked distros through its exit node (the gateway of the 0.0.0.0/0 route Central pushes), or nowhere.

- **Taken at connect time**: `State.routeAll` holds the wanted networks connected with it on; the tunnel follows that until the next connect. The policy follows the stricter of that and the settings: switched on while connected, the linked distros lose all network until the network reconnects.
- **Tunnel**: with a route-all network carried, the VPN routes 0.0.0.0/0 (`ZtTunnelSpec.of`), MTU from the route-all networks. A network without a default route in Central is held back ("no default route"). Every change of what the tunnel carries establishes a new interface: Android has no public way to add addresses to a running VPN (`addAddress` is hidden), so a route-all distro's open connections drop once and reconnect; none leaks.
- **Bridge**: only route-all networks use their default route, and only for packets from one of TAWC's addresses in them. Exit nodes are asked by ARP when the tunnel comes up, then every second until they answer (30 times, then every 10 s), and every 10 s once they do; any frame from the exit's MAC is an answer. `exit_ok` in the snapshot goes false after three unanswered requests over 30 s awake: up to 1.49.16 it was 30 s by the clock, so a phone waking from sleep reported "unreachable" and "answers again" within a second.
- **tawcroot policy** (`tawcroot/src/net_policy.c`, format in `include/net_policy.h`): TAWC writes `<appData>/distros/<id>/netpolicy` for every distro while a tunnel exists, and always for distros linked to a route-all network, by its settings or by how it connected (`ZtPolicy`); tawcroot reads it fresh at each inet connect, addressed send (sendto, sendmsg, sendmmsg) and accept. A route-all distro's file refuses everything unless its network is in the tunnel, connected with route all: its processes may outlive the connection (the shutdown's grace, a program starting while the network idles out). Until 1.4.1 the file was deleted on disconnect, which let such leftovers out directly.
  - Route-all distro: connections are bound to the tunnel interface (`SO_BINDTOIFINDEX`, by name on pre-5.0 kernels; where the kernel refuses that, see "Kernels that refuse") and sourced from the right network's address; once the interface is down or gone the kernel refuses to send them anywhere else, whatever netd's rules do meanwhile (its split-tunnel fallthrough would otherwise let netId-pinned sockets out during a takeover). No tunnel, or its network not carried: every connection refused. Native IPv6 refused (the bridge is IPv4). Loopback untouched. Accepted TCP connections from outside loopback and its own networks are dropped (`ECONNABORTED`). Interface lists (rtnetlink relay: links, addresses, routes) show only loopback and the tunnel's addresses of its networks.
  - Other distros: addresses of TAWC networks they aren't linked to are refused; while the tunnel carries a default route their other connections are protected from the VPN through netd's `fwmarkd` (`PROTECT_FROM_VPN`, which the VPN owner's uid may use).
- **TAWC's own traffic** (downloads, Remote access, everything in the app process) is bound to the best non-VPN network (`ZtUplink`, `bindProcessToNetwork`) while the tunnel carries a default route.
- **Start gate**, after the networks connect: wait for the tunnel interface, write the policies, run the self-test (`ZtSelfTest`: a UDP packet and, since 1.67.0, a TCP connection to 192.0.2.1:9 from bash inside the distro; the bridge must see both from the distro's route-all address, and drops them; a failure names bash's error, or that nothing arrived), then wait up to 10 s for the exit node, else offer "Start anyway" (and start by itself if it answers after all). The self-test repeats for up to 8 s: Android reports a VPN as up some 40 ms before its routes exist (tablet, netd's log), and until then a socket that isn't bound to the interface is refused.
- **Shutdown**: when a route-all network leaves the tunnel for any reason but idleness or Exit (another VPN took over, disconnected by hand, removed, tunnel failure), its distros are closed: SIGTERM, then SIGKILL after 5 s (`DistroClose`), their Remote access stops, and an alert says why. The Disconnect and Remove dialogs name the distros this closes (`shutDownLabels`).
- **Exit node quiet**: nothing is shut down; after its 30 s window (or 30 s after connecting) an alert and the notification line say "exit node unreachable since HH:mm", cleared when it answers.
- **ando** is off for distros linked to a route-all network with "Block ando in linked distros" on (default): `AndoBrokers` skips them, the distro's switch is greyed.
- **Remote access** for a distro linked to a route-all network: relay mode refused, forwarding (`-L`/`-W`/`-R`) off (`forwarding` in the start request); forwards would dial from the app process, outside the tunnel.

### Packets and system calls

A full tunnel packet (MTU 2800) is two UDP datagrams, so one call for each would be three per packet. The driver reads up to 32 datagrams at once. When it sends, the first packet of a round leaves alone and at once, so a voice packet waits for nothing; while the tunnel has more waiting, the datagrams of the next ones are collected (at most 16) and leave together when the tunnel is empty, after 64 packets, or before anything the core sends with its own TTL. The core has to hear about a full socket: then nothing is collected until a datagram goes through again. Packets go from the tunnel to the core and back without a copy in the bridge. The tunnel itself takes one packet per call: Android's has no header for more. UDP segmentation offload isn't used: on kernel 4.19 it fails without checksum offload in the network driver.

Measured on the PC (2026-12-25, two nodes, 2760-byte packets): system calls 1430 to 607 per MB sent and 1455 to 585 per MB received, 5 to 10 % fewer instructions; the round trip of single packets is unchanged.

### Certificates at the start

Members of a private network accept each other only with membership certificates that are close in time (`credentialTimeMaxDelta`, 30 minutes from ZeroTier Central), and an exit node remembers the last one it got. The core starts with the configuration saved in the last session, reports the network as `OK` at once, and by itself asks the controller for a current one only 5 s later. So after a break of more than half an hour the exit node refused the first requests, and up to 1.49.16 the next one came 10 s after the first: the start gate's 10 s could run out before the answer ("Waiting for the exit node"), while a second start found the network connected and skipped the check. Now the node asks for the configuration as it joins (`tzt_request_config`), which takes about 0.2 s once a root answers, and the exit node is asked every second. Measured on the S23 (2026-12-23), from the tap to the start: 0.5 to 0.6 s with a recent certificate; after a break of 31 minutes 10.6 s with the old code, where the gate gave up at 10.7 s; with the refusal imitated, 10.6 s with the old code and 2.0 s with the new.

## Changing networks

A member that can't be reached directly is reached through ZeroTier's roots: it sends to the root it finds best, and that root passes the packets on to the address it last heard the phone from. All 1503 packets the S23 sent to the user's exit node in a test went that way. Two things then go wrong when the phone changes networks, and up to 1.49.22 both cut a route-all distro off:

- **Stale IPv6 address.** A root keeps one IPv4 and one IPv6 address per device, sends to the IPv6 one whenever it has it, and forgets it only 500 s after it last heard from it (`root/root.cpp` in the ZeroTierOne history, before b849e2353). Mobile data usually has IPv6 and a home Wi-Fi may not: back on that Wi-Fi, everything the exit node sent went to the old mobile address. Restarting the node or the app didn't help, since the roots know the phone by its ID, so the start gate offered "Start anyway" again and again for over 8 minutes.
- **Another root than the phone's.** The core contacts the roots it doesn't use itself only every 224 s (`_PingPeersThatNeedPing`), so a member using another root sent to the old address until then.

What the node does:

- **Starts over on another network**: `ZtUplink` follows Android's best network for ordinary traffic (`registerBestMatchingNetworkCallback`, before Android 12 its own ranking) while the node runs; when it's another one or its IPv4 addresses change, the driver replaces the core (`renew` in `node.rs`), which contacts every root at once and drops the old network's paths. The UDP sockets, joined networks, tunnel and learned MACs stay, so nothing is re-established.
- **IPv6 only where IPv4 doesn't work** (`Families`): the core's IPv6 packets are dropped unless the phone's network has no IPv4 route or nothing arrived over IPv4 in the first 10 s. The price is direct IPv6 connections to members on mobile data. An IPv6 path to a member has the same problem as the roots: the other side sends to it for up to 243 s after it's gone.
- **Starts over when no exit node answers** (`Rescue`): after 8 s of silence while awake, then at 30 s, 90 s and every 5 minutes, in case Android didn't report a change.

Measured in a lab with the public root server, a ZeroTier 1.14.2 exit node reachable only through two roots, and this node with a made-up tunnel (network namespaces in one container; a ping to the exit node every 0.2 s):

| | 1.49.22 | Now |
|---|---|---|
| Mobile with IPv6 (4 minutes) to Wi-Fi without | nothing arrives for 7 min 52 s, a node restart doesn't help | gap under 1.5 s |
| Phone and exit node on different roots | nothing for the 26 s watched | under 1.5 s; 13.6 s when Android says nothing |
| IPv6-only network to Wi-Fi without IPv6 | not measured | cut off (known gap) |

## Sharing with all apps (release 3)

A network with "Share with all apps" is reachable by every app on the phone, as with the ZeroTier app; with "Route all traffic" too, the whole phone goes through its exit node.

- **Taken at connect time**, like route all (`State.shared`).
- **Tunnel shape**: while a shared network is carried, the VPN covers every app (no `addAllowedApplication`). Its routes are only the shared networks' ranges (or a default route for a shared route-all network); TAWC-only networks get no route, so other apps can't reach them. TAWC's distros still do: tawcroot ties connections to their linked ranges to the tunnel interface, and Linux treats the destination of an interface-bound socket with no route as on-link. Shared networks' Central DNS servers and domain become the VPN's DNS; without them Android keeps resolving through the phone's network (as with the ZeroTier app). Addresses are listed route-all and shared networks first, so the kernel picks their address as source for what other apps send.
- **Changing shape** (first shared network in, last one out) gives the VPN a new network, not just a new interface: everything in the tunnel reconnects once.
- **Policies**: distros not linked to a shared network reach it like any app (no `deny`), except route-all distros. Others go around the tunnel only while its default route is TAWC's alone (`tun <i> 1`), so with a shared route-all network every distro goes out through it like the rest of the phone. TAWC's own process stays in the tunnel then (no `bindProcessToNetwork`).
- **Conflicts** (`ZtNetwork.incompatible`): a shared network with a route-all network that isn't shared, or two shared route-all networks. Connecting one (start gate or Connect) lists the connected networks in the way and the route-all distros that would shut down, and disconnects them only after the user agrees. A distro linked to two incompatible networks can't start.

## Wi-Fi lists

Each network has "Off on these Wi-Fi networks": Wi-Fi names, as typed, on which it stays off (`offOnWifi` in `networks.json`; the user's decisions of 2026-12-22).

- **Matching**: case and outer spaces ignored (`ZtNetwork.wifiKey`); names up to 32 bytes. "Add Wi-Fi network" opens a dialog with the current Wi-Fi's name filled in, if location is allowed (the Wi-Fi is watched while the screen is open, also before any list has a name).
- **Reading the name**: Android shows it only with precise location allowed (asked whenever a name is added without it), Location on, and TAWC on screen. No background location, by the user's choice. `ZtWifi` watches Wi-Fi connections with a plain `NetworkCallback` (no location needed); names come from `WifiManager.getConnectionInfo()` when a connection appears or a TAWC screen resumes (`TawcApplication` callbacks, again 1 s later), and on Android 12+ also from a short-lived `FLAG_INCLUDE_LOCATION_INFO` callback while on screen. A name seen once stays known for that connection (`Network`), so going to the background changes nothing.
- **Name unknown**: with no permission or Location off, a start that would connect a network with a list asks first (`ZtConnectActivity.askWifi`, since 1.67.2): allow location or turn it on, connect anyway, or cancel. The gate first waits up to 2.5 s for the name (`settleWifi`), which Android may give only a moment after a screen comes up; without it the network connected and went off a second later. A name that becomes known after "Connect anyway" still counts: a listed network then goes off. Tested on the Lenovo tablet (2026-12-27). A network that is already connected stays on when the name isn't known (a new Wi-Fi while TAWC was in the background), and its notification line says why ("Wi-Fi name unknown: open TAWC to check"). The screen shows a card to allow location or turn Location on, and so does adding a name.
- **Asking for location** goes by what is missing now. Until 1.67.1 TAWC kept an "already asked" flag and asked once: after a permission taken away again (a refusal, Android's cleanup of unused apps, `pm revoke` in a test) names were added without a word and the network connected everywhere.
- **Off** (`State.wifiOff`): a wanted network matching the Wi-Fi stays wanted but out of the tunnel; history and the notification say "off on Wi-Fi X". The node stops when no wanted network is left on. When the Wi-Fi changes it comes back by itself (exit grace and idle rounds start over). Automatic disconnect still applies.
- **Start gate**: a linked network that is wanted and off counts as ready, so programs start without it; the gate connects it first (VPN permission included), so it comes on when the phone leaves that Wi-Fi.
- **Route all traffic**: while off, the network is left out of the policies (`writePolicies`), so its distros go out directly as if unlinked; running distros aren't shut down, nor when it's disconnected while off. Once off that Wi-Fi the policy refuses everything again until the network is in the tunnel; direct connections die with the Wi-Fi's address. ando stays blocked and Remote access relay stays refused (both follow the settings).
- **Connect by hand** on a listed Wi-Fi ("Connect", or "Connect anyway" on an off network) overrides the list (`State.overrides`) until the set of Wi-Fi connections changes, the name is taken off the list or the network disconnects.

## Decisions and limits by design

- Nothing connects at boot, and nothing restarts by itself after a shutdown.
- Networks come from ZeroTier Central with the default roots; no moons or own controllers. TAWC never queries or shows a public IP.
- **Threat model**: route all protects against programs that leak by accident (browsers, WebRTC, apps that ignore proxy settings), not against code in the distro that works around TAWC on purpose.
- Two shared route-all networks, or a shared network beside a route-all one that isn't shared, stay a conflict: Android gives a profile one VPN with one default route. The ways around it (TAWC in a work profile, or TAWC forwarding every app's traffic itself) are not planned.
- Android's "Always-on VPN" and "Block connections without VPN" don't fit TAWC: with the tunnel covering only TAWC, the second would cut off every other app. The manifest says so (`SUPPORTS_ALWAYS_ON` false), which greys the switches out.

## Why route-all sockets are bound to the interface

Choosing the tunnel's netId alone fails open. netd's split-tunnel rule (`RouteController::modifyVpnFallthroughRule`, priority 28000) sends packets marked with a VPN's netId out of the default network when the VPN's table has no route for them. When another app takes the VPN, `Vpn.prepareInternal` takes the interface down at once, while ConnectivityService removes netd's rules later on its own thread; in between, the fallthrough rule lets those sockets out with the phone's address. A socket bound to the interface has nowhere else to go: once it is down or gone, sends fail. Since Linux 5.7 an unprivileged process may bind a socket that isn't bound yet, once, and can't undo it without `CAP_NET_RAW`. Older kernels need that backported (the public android-4.19-stable has it).

### Kernels that refuse (since 1.67.0)

Two devices answer `SO_BINDTOIFINDEX` / `SO_BINDTODEVICE` with EPERM: the Lenovo tablet (Android 14, 4.19.191), inside a distro and from `adb shell` alike, and the S23 since Android 17 / One UI 9 (5.15.197, for `lo`, `wlan0` and the tunnel; it allowed it on Android 16, and neither Android's public sources nor the public 5.15 kernels show the refusal). There tawcroot (`direct_only` in `net_policy.c`, on EPERM or EACCES) keeps a route-all distro's sockets in the tunnel by other means that any app may use:

- **`SO_DONTROUTE`**: the kernel only takes routes without a gateway, for each lookup, also those of open connections. The tunnel's default route has no gateway, Wi-Fi's has one. While the VPN is up its rule for TAWC's uid carries the socket; without it there's no route (ENETUNREACH), and not the phone's own network.
- **`IP_UNICAST_IF`**: ties everything but TCP to the interface, and can't be set once that is gone, so a stale policy refuses new connections.
- **The source address** (as with bound sockets): once TAWC has closed the tunnel, nothing can be sent from it.

Weaker than a bound socket in one case: from the moment another app takes the VPN until TAWC closes its tunnel, TCP to an address in the subnet of the phone's own network (or anywhere, on a mobile network whose default route has no gateway) can leave there, with the tunnel's address as source. Open TCP connections survive a tunnel that is established again with the same address; bound ones don't.

Checked on the PC with Android's routing rules rebuilt and the VPN taken away step by step under open and new TCP and UDP sockets, TAWC's policy left stale (`tmp/a17net/lab/take.py`): nothing to the internet left over Wi-Fi, as with bound sockets; without protection hundreds of packets did. On both devices (1.67.1, 2026-12-27) HTTPS, DNS, a 20 MB download and Zen went through the tunnel, and a program that ignored the shutdown after a disconnect had every old and new connection refused ("Network is unreachable").

## Android facts this rests on

- One VPN per user profile. Another app preparing one revokes ours (`onRevoke`), and ours disconnects the ZeroTier app. Another app's always-on VPN makes Android refuse ours.
- A new `establish()` with the same app lists swaps the tun interface in place (same network, same netId); other app lists make a new network, and open connections break once.
- The VPN owner's uid may protect sockets from the VPN through netd's `fwmarkd`; the distros' processes share TAWC's uid.
- Replies to incoming connections leave the way they came, around the VPN (`RouteController::modifyIncomingPacketMark`).

## Known gaps

- On kernels that don't let apps bind sockets to an interface, a TAWC-only network beside one shared with all apps isn't reachable (it has no route then), and route all is a little weaker ("Kernels that refuse").
- IPv6 inside networks isn't bridged; route-all distros have no IPv6.
- A route-all distro's socket the program bound itself (`bind(0.0.0.0:port)`) keeps a kernel-chosen source address; with several networks in the tunnel that can be another network's, and its packets are then dropped (never leaked).
- After a network without any IPv4 (not even Android's 464XLAT), members that need the roots to reach the phone can't for up to 500 s on a network without IPv6.
- A member that reached the phone directly (on the same Wi-Fi, say) keeps sending to that address for up to 243 s after the phone left, unless it learns a new direct one; that's the core on the other side.
- `SIOCGIFCONF` isn't filtered (only rtnetlink); `/proc/net` is closed to apps anyway.
- While the tunnel covers every app, TAWC's own process (Remote access) can't reach TAWC-only networks; nor can other apps, by design.
- Managed routes of a second shared network may get the wrong source address for other apps' traffic (Android VPNs have no per-route source).
- Commands of other distros started with ando (plain Android processes) aren't protected from the VPN: while a route-all network is connected their internet traffic is dropped.
- Wi-Fi lists: a Wi-Fi joined while TAWC is in the background isn't recognized until a TAWC screen opens; a route-all network connected by hand on a listed Wi-Fi leaves earlier direct connections open until they close. Checked on the Lenovo tablet with 1.46.0 (2026-12-22), a made-up route-all network and no real tunnel: name unknown (no permission, Location off), off and direct internet, start gate, Connect anyway, name removed and added, automatic disconnect, removal while off. Not checked: leaving and rejoining a listed Wi-Fi, and a real network coming back into the tunnel.
