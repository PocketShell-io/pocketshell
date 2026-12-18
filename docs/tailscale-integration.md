# Tailscale integration (proposal)

Status: proposal, rewritten 2026-12-18 after the maintainer set the goal:
retire the PocketShell gateway and reach hosts over a tailnet, with the
Tailscale node inside the app and no Tailscale app on the phone. Nothing here
is locked and no app code changed. Code references are to `origin/main` at
`f01b134ab` with `vendor/pocketshell-core` at `b4d9498f4`; Tailscale sources
are read at `v1.106.7`. Once the decision is made, record it in
[decisions.md](decisions.md) and cut this document down to the design that
ships.

## Summary

Yes, it is possible. One thing is still unproven: that the node starts inside
a real Android build.

- **The node can live inside PocketShell.** tsnet is a Go library that runs a
  whole Tailscale node on a userspace network stack. It needs no TUN device,
  no `VpnService`, no VPN slot and no Tailscale app. A `gomobile` build of a
  small wrapper around it compiles against `tailscale.com` v1.106.7, with one
  opt-in import.
- **What replaces the gateway.** The host runs `tailscale up` and keeps its
  sshd. The phone signs in to the user's tailnet once, inside PocketShell,
  and dials the host's tailnet address itself. The reverse-tunnel agent on
  the host, the gateway server, the routing token and its broker, Google
  sign-in as a way to reach a host, and the pairing step all leave the path.
- **What it does not replace.** The `pocketshell` host CLI, with the
  `aplexer` runtime it bundles, stays where sessions, usage or env are used,
  because that code must run where the agents run
  ([server-setup.md](server-setup.md)). The phone reaches `aplexer` by running
  `pocketshell sessions ...` inside the SSH session, so a change of network
  path does not touch it. A host used as a plain terminal needs nothing from
  PocketShell at all.
- **Costs.** About 22 MB added to the APK for each CPU architecture (24 MB
  for x86_64), a Go toolchain in the build, a Tailscale login every 180 days
  unless expiry is turned off, a second device identity per phone, and a
  dependency on Tailscale's coordination server.
- **Platforms.** Android: feasible. iOS: feasible in the library, but
  PocketShell has no iOS client. Web: not possible. Desktop: possible, in its
  own repository.

Recommendation: run a one-day spike on a phone. If it passes, ship the node
behind the existing plain dial, then follow the
[Migration path](#migration-path) to retire the gateway.

## Why it is worth considering

- A host behind NAT or on a home network needs no public address, and port 22
  can leave the public internet. A host reached on a public address is there
  for every scanner; over Tailscale only identified tailnet members can reach
  it.
- Nothing that PocketShell operates is left in the path. The gateway, its
  deployment and its token broker are the parts that need maintaining today.
- Peers usually connect directly with no relay, and SSH runs end to end over
  WireGuard.
- Every app on the phone reaches the host, not only PocketShell, when the user
  also runs the Tailscale app.

## How PocketShell reaches a host today

A host is a `SavedHost`: `name`, `hostname`, `port`, `username`, a key handle
and an optional `gateway` marker (core `src/savedHosts.ts`). The validator
takes DNS names, IPv4 and IPv6 literals up to 253 characters
(`savedHosts.ts:127`), so a Tailscale name or address is already a legal host.
The host-key pin is keyed by the host's stable `id`, not its address
(`savedHosts.ts:12-13`). Account sync carries only `name`, `hostname`, `port`
and `user` ([settings-sync.md](settings-sync.md)).

Three transports sit under core's `SshCapability` seam, and
`ConnectionController` owns dial, trust, reconnect and grace for all of them
(D28, D42):

1. Plain SSH. The Android `SshCapabilityPlugin` lets sshj resolve and dial
   `hostname:port` itself (`SshCapabilityPlugin.java:438`) through Android's
   resolver and routing. A system VPN is transparent to it.
2. Gateway (#3086). A `gateway` marker dials
   `wss://gateway.pocketshell.io/api/v1/hosts/<device>/ssh`. An agent on the
   host dials out to the gateway, and sshj is handed the tunnel's
   already-connected socket (`SshCapabilityPlugin.java:429`,
   `GatewaySocketFactory` at `:1832`). The gateway relays opaque bytes; SSH
   still runs end to end. It needs Google sign-in, device enrolment and a
   host-key pairing ([gateway-android-transport.md](gateway-android-transport.md)).
3. Link. Core's `createLinkCapability` speaks one WebSocket to a relay that
   `pocketshell link run` on the host dials out to. No sshd is involved, and
   SFTP and port forwarding are unsupported (core `src/linkCapability.ts`).
   Android does not have it yet.

Marker presence, strictly validated, selects a transport, and core's #3059
contract forbids falling back to plain SSH for a marked host
(`savedHosts.ts:136-140`). A new transport plugs in at three points: a
`javax.net.SocketFactory` that hands sshj a connected socket, the native
`transportCapabilities` reply (`src/native/sshCapability.ts:126-139`), and
core's `unsupportedTransport` decision (`src/platform/android/androidApi.ts:418`).

## What the gateway costs today

| Piece | Where it runs | What it does |
|---|---|---|
| Host agent | Every host reached through the gateway: `pocketshell gateway enroll`, then `pocketshell gateway service install`, a systemd user unit on Linux | Runs the Go helper `pocketshell-link`. It holds one outbound connection to the gateway and starts a private per-user sshd for each stream. |
| Gateway | Operated by PocketShell: `gateway.pocketshell.io` | Checks the phone's token, keeps the device registry, opens streams over the host's connection. |
| Token broker | PocketShell's sync backend, `POST /gateway/token` | Turns a Google ID token into a routing token that lives at most 300 seconds. |
| Phone code | `GatewayTunnel`, `GatewayTokenBroker`, `GatewayPairingStore`, the origin allowlist, the close-code map | Dials, mints, pairs and classifies. |
| Release and CI | The private gateway repository, `PocketShell-io/pocketshell-gateway` | A gateway change is a release there and a new vendored copy here. The `gateway-docker` lane builds the gateway and the agent from `tests/docker/gateway/gateway-source.tar.gz`, checked against a pinned commit by `.github/actions/prepare-gateway-lane/action.yml`. The lane needs no secret, so a pull request from a fork runs it. |

This is the component the maintainer wants to retire.

## What Tailscale offers

- Addresses. Every device gets a stable `100.x.y.z` address from
  `100.64.0.0/10` and an IPv6 address from `fd7a:115c:a1e0::/48`
  ([100.x addresses](https://tailscale.com/kb/1015/100.x-addresses)). Peers
  talk WireGuard directly when a path exists and through a DERP relay when
  one does not.
- MagicDNS. `<machine-name>.<tailnet-dns-name>` resolves to that address on
  every plan ([MagicDNS](https://tailscale.com/kb/1081/magicdns)).
- Android client. Open source
  ([tailscale-android](https://github.com/tailscale/tailscale-android),
  BSD-3-Clause), package `com.tailscale.ipn`. It is a `VpnService` app, so it
  owns Android's VPN slot.
- Tailscale SSH. An optional server on Linux and macOS that authenticates by
  node identity instead of SSH keys ([Tailscale SSH](https://tailscale.com/kb/1193/tailscale-ssh)).
- tsnet. A Go library that embeds a whole Tailscale node in a process on a
  userspace network stack. Its package doc reads: "No root privileges
  required. No system daemons to install or manage." Each `Server` is its own
  tailnet node. It takes an `AuthKey` or reports a login URL, `Dial` returns
  an ordinary `net.Conn`, and `Store`, `Ephemeral`, `ControlURL` and
  `AdvertiseTags` cover the rest
  ([pkg.go.dev/tailscale.com/tsnet](https://pkg.go.dev/tailscale.com/tsnet)).
  It is BSD-3-Clause. It ships no mobile SDK: asked for Swift and Java
  bindings, Tailscale answered "tsnet at present only exists for Go"
  ([#7240](https://github.com/tailscale/tailscale/issues/7240)). The official
  Android app builds its own engine with `gomobile bind` from a
  `libtailscale` package that lives only in that repo.

## Constraints

- One VPN at a time. Android's `VpnService` reference states: "There can be
  only one VPN connection running at the same time. The existing interface is
  deactivated when a new one is created." The Tailscale app, a corporate VPN
  and an ad-blocking VPN all compete for that slot. A node inside PocketShell
  takes no slot.
- Tailnet identity belongs to the user. Anything that joins a tailnet from
  inside PocketShell needs the user's login, shows up as a new device, waits
  for approval when the tailnet requires it
  ([device approval](https://tailscale.com/kb/1099/device-approval)), and
  stops working when its key expires after 180 days unless expiry is disabled
  for that device ([key expiry](https://tailscale.com/kb/1028/key-expiry)).
- A third party. The coordination server is tailscale.com by default;
  `ControlURL` can point at another one. The free Personal plan currently
  allows up to 6 users and unlimited user devices
  ([pricing](https://tailscale.com/pricing)). The tailnet's access policy
  decides who reaches the host.
- Store policy. Google Play's
  [VpnService policy](https://support.google.com/googleplay/android-developer/answer/12564964?hl=en)
  applies to apps that own a VPN. No option here declares `VpnService`.
  PocketShell ships its APKs from GitHub releases ([release.md](release.md)).
- Platform split. An in-process node is Android-only code in this repository.
  Core gets a capability flag and a routing rule; desktop and web keep the
  system client (D42).

## Primary scenario: the node inside the app

```text
today:   phone ──wss──► gateway.pocketshell.io ──► host agent ──► sshd
         (routing token from the broker, minted from Google sign-in)

primary: phone [ PocketShell ▸ tsnet node ] ══ WireGuard ══► host [ tailscaled ──► sshd ]
         (one Tailscale login, inside PocketShell; no PocketShell server in the path)
```

### What replaces what

| Today | With the tailnet |
|---|---|
| Host agent: `pocketshell gateway enroll`, `pocketshell gateway service install`, the `pocketshell-link` helper | `tailscale up` on the host. Nothing from PocketShell runs for the connection. |
| `aplexer` and the `pocketshell` CLI on the host | Unchanged. They stay on the host and are driven through the SSH session. |
| Gateway server and its deployment | Nothing. Peers connect directly; the fallback relay belongs to Tailscale. |
| Routing token, token broker, Google sign-in to reach a host | One Tailscale login in the app. Google sign-in remains for settings sync. |
| Pairing store and the pasted host-key line | The host-key step every plain host already uses. |
| `GatewayTunnel`, close codes 4400 to 4503, the origin allowlist | A `Socket` backed by the node. Node and peer states name the failures. |
| `host_offline` close code | `Online` and `LastSeen` of the peer, known before any dial. |
| `quota` close code | No quota. |

### Host side

In the order to try them:

1. **System Tailscale and the existing sshd** (the default). `sudo tailscale
   up`. sshd already listens on every address; the firewall then allows port
   22 from `100.64.0.0/10` only. In the admin console, disable key expiry for
   the node or the host leaves the tailnet after 180 days. If the phone uses
   sessions, usage or env on that host, the `pocketshell` CLI and the
   `aplexer` runtime it bundles stay exactly as
   [server-setup.md](server-setup.md) describes them. They are the host API,
   and a change of network path does not touch them.
2. **A tsnet listener inside the `pocketshell` CLI** (later, optional). For a
   machine where a system-wide install is unwanted, `pocketshell` could run
   its own userspace node, as the phone does, and bridge tailnet connections
   to local sshd: no root, no TUN, no service beyond the CLI. It reuses the
   phone's Go module, built for Linux and macOS. It is not in the first cut,
   because it keeps a PocketShell process on the host, which is the thing the
   maintainer wants to retire.
3. **Tailscale SSH instead of OpenSSH.** See
   [Side options](#side-options). Not a prerequisite.

On every enrolled host, `pocketshell gateway service uninstall` removes the
agent.

### Phone side

**Build and size.** A Go module of about a hundred lines wraps tsnet,
`gomobile bind` turns it into an AAR with one `libgojni.so` per architecture,
and a thin Capacitor plugin exposes it through `src/native/`. A one-off build
on 2026-12-18 with Go 1.27.4, the version `tailscale.com` v1.106.7 requires,
the opt-in import below, NDK r27b, `-trimpath` and `-ldflags "-s -w"` gave:

| | |
|---|---|
| `libgojni.so`, arm64-v8a | 22,143,536 bytes, 7,843,418 gzipped |
| `libgojni.so`, x86_64 | 23,803,888 bytes, 8,461,303 gzipped |
| `classes.jar` | 13,102 bytes, 5 KB of them the wrapper's four classes |
| Compile, one architecture | 66 s cold and 9 s warm for arm64-v8a, 61 s cold for x86_64, on the maintainer's build machine |

The module exports one `Node` with `start`, `status`, `login`, `dial` and
`close`, one `Conn` with `read`, `write` and `close`, and one `Status`. To
build it:

```sh
go get -tool golang.org/x/mobile/cmd/gobind
gomobile bind -target=android/arm64 -androidapi 26 -trimpath \
  -ldflags="-s -w -extldflags=-Wl,-z,max-page-size=16384" -o tsnode.aar .
```

`-androidapi 26` is the app's minimum (`android/app/build.gradle:126`). Two
things cost time here. `gomobile bind` refuses a module that lacks
`golang.org/x/mobile` in its graph, hence the first line. And it splits
`-ldflags` on spaces, so a second linker option joins the same `-Wl` group
instead of starting a new one.

A third party measured a tsnet bridge of this kind at v1.102.4 for a Flutter
app: 21.7 MB for arm64-v8a and 23.3 MB for x86_64, with the APK growing by the
full library size because `.so` files are stored uncompressed
([quark #1881](https://github.com/autobutler-org/quark/issues/1881)). Ship
arm64-v8a for phones and x86_64 for the emulator lanes. The app builds one APK
per variant with no ABI split, so the library is carried once per
architecture.

**16 KiB pages.** Google Play requires 16 KB page support from apps that
target Android 15 and later, and stops accepting updates without it on 1
February 2027 ([page sizes](https://developer.android.com/guide/practices/page-sizes)).
Linked with NDK r27b, `gomobile` produces 4 KiB-aligned segments by default.
Passing `-extldflags=-Wl,-z,max-page-size=16384` gives `0x4000` alignment
with RELRO alone in its segment, which that guide counts as compliant, at no
change in file size: the segments move in memory, not in the file. The app
builds with AGP 8.13.0 (`android/build.gradle:10`), which already aligns
uncompressed libraries inside the APK, so this library needs only the flag.

**Bytes.** `gomobile` cannot hand Java a Go connection. It leaves out a
method that returns `io.ReadWriter` or `io.ReadWriteCloser` and the build
passes; the only trace is a `skipped method` comment in the generated Java,
which the AAR does not contain. Two shapes do bind:

- Explicit byte calls. A `Conn` type with `read(byte[])`, `write(byte[])` and
  `close()`. Java wraps it in a `Socket` subclass with its own streams, the
  pattern `GatewayTunnelSocket` already uses (`GatewayTunnel.java:550`), and
  `SshCapabilityPlugin.connectNow` hands sshj that socket through a
  `SocketFactory`, as the gateway branch does. No listening port, no
  credential.
- A loopback relay. Go listens on `127.0.0.1`, bridges each connection to one
  `tsnet.Dial`, and requires a token that exists only in native memory,
  because every other app on the device can connect to a loopback port.

Use the first: it opens no port to protect. Keep the second as the fallback
if per-read JNI shows up in SFTP or port-forward throughput.

**State.** `Dir` points inside app-private storage, excluded from backup and
device transfer like the key vault. It holds `tailscaled.state`, which
contains the node's private key. `Store` takes any implementation of one
interface, so the values can pass through an Android Keystore-backed store,
as `CredentialHandleVault` does for key bytes.

**Lifecycle.** Core's `ConnectionController` stays the only owner of dial,
trust, reconnect and grace (D28, D42). The node is a transport under the
`SshCapability` seam, reported in `transportCapabilities`
(`SshCapabilityPlugin.java:350`) beside `gatewayTransport`. The node starts
when PocketShell opens with a signed-in user and stops on sign-out. While SSH
connections are live, `ForwardService` already holds the process with a wake
lock for the grace window
(`android/app/src/main/AndroidManifest.xml:61`), so the tunnel lives exactly
as long as that policy says. That is one owner for the connection (D21), where
the documented setup depends on a second app.

**Route.** No new marker. A tailnet host is an ordinary `SavedHost` with a
`100.x.y.z` address or a `<machine>.<tailnet>.ts.net` name, so the sync
schema does not change and desktop and web see the same host. Core routes
through the node exactly when the node is running and the target is one of its
peers. Every other dial is today's plain dial. Matching against the node's own
peer list avoids guessing from `100.64.0.0/10`, a range carriers share.

### Sign-in and device enrolment

1. The user adds a host by tailnet address or name, opens Tailscale in the
   settings, or picks a device from the list.
2. PocketShell starts its node. The node reports `NeedsLogin` and a login URL.
3. The app opens the URL in a browser tab. The user signs in to their own
   tailnet with the identity that tailnet already uses, Google included, and
   approves the new device.
4. The tailnet lists a new device, `pocketshell-<phone>`. If the tailnet
   requires device approval, an admin approves it, and until then the node
   reports `NeedsMachineAuth`.
5. The node is `Running`, has its own `100.x.y.z` and sees its peers.

The phone holds one node key, the class of secret the key vault already
keeps. No auth key is stored and no tailnet-wide credential exists on the
phone, so D19 and D23 hold. An auth key, pasted or scanned once, is the
alternative for an unattended setup and the usual way to get a tagged node:
`AdvertiseTags` is a request, and the coordination server decides.

A node key expires after 180 days by default. The node then returns to
`NeedsLogin` and PocketShell asks again. The admin console can turn expiry off
for that device, and a tagged device has it off by default. Plan for the
prompt and mention the switch.

If the Tailscale app is installed and signed in too, the tailnet lists the
phone twice, and an access policy that names devices must include
PocketShell's. Sign-out calls the node's logout and deletes its state.

### Finding hosts and naming failures

The node's own peer list is a host picker that needs no API credential. For
each peer it carries `HostName`, `DNSName`, `TailscaleIPs`, `OS`, `Tags`,
`Online`, `LastSeen` and, when the host runs Tailscale SSH, `SSH_HostKeys`
(Tailscale source `ipn/ipnstate/ipnstate.go`). So:

- Add host lists the tailnet's devices, and one tap adds one by address.
- The host list can show a tailnet host as online or offline.
- A dial that fails names its cause. "Sign in to Tailscale" when the node is
  not running. "Host offline, last seen …" when the peer is offline, which is
  known before any dial. "This device is not visible to PocketShell's device,
  check the tailnet access policy" when it is not a peer.

MagicDNS names resolve inside the node's own network stack, so nothing depends
on Tailscale DNS on the phone.

### What gets simpler, what breaks

Simpler than the gateway:

- No PocketShell-operated relay, broker or device registry in the path, so
  nothing to deploy, watch or pay for on that path.
- No sign-in to reach a host. The identity that matters is the tailnet's.
- No enrolment token, no helper from a private-beta wheel, no pairing line to
  paste.
- No relay quota or availability to account for.
- SFTP and port forwarding work as on any SSH host. The link transport has
  neither.
- Presence and a device list come from the node.
- One owner for the background connection: PocketShell's own foreground
  service.

Costs and breakage:

- Retiring the gateway is a decision about every client, not only the phone.
  Today it is the route to a host behind NAT for the Android app, the desktop
  and web clients (core's `src/gatewayTransport.ts` names both) and the CLI's
  `pocketshell gateway ssh` and `gateway proxy`; the terminal client
  (`pocketshell-tui-client`) has a `gateway` host kind as well. Desktop and
  the CLI can use the Tailscale installed on that machine. The web client
  cannot embed a node: a browser opens no raw sockets and runs no Go, so it
  needs Tailscale on the computer or it keeps the gateway.
- Every user needs a tailnet. The gateway served users with no network of
  their own.
- A second device identity, device approval, and a login every 180 days.
- The build cost above, plus a licence notice for BSD-3 code.
- No supported mobile SDK: PocketShell owns the glue.
- Network switches on Android, from Wi-Fi to mobile data, are unproven.
- The coordination server is a dependency for new connections.
- Retiring the gateway breaks `gateway`-marked hosts on every client unless
  they are migrated first.
- Security moves to the tailnet. Whoever signs in as the user on a new device
  reaches the hosts, and the node key on the phone is as sensitive as the SSH
  key.

### Feasibility by platform

**Android: feasible, with one thing left to prove.**

- No VPN slot and no `VpnService`. The node runs on a userspace stack and
  opens only its own sockets.
- The blocker. Android denies app UIDs the netlink interface, so Go's
  `net.Interfaces()` fails there, and until recently tsnet refused to start
  ([#17311](https://github.com/tailscale/tailscale/issues/17311), open since
  2025-09-27). Workarounds exist, such as a `getifaddrs` interface getter
  ([#19455](https://github.com/tailscale/tailscale/pull/19455), not merged).
- The fix. [PR #21152](https://github.com/tailscale/tailscale/pull/21152),
  merged 2026-09-08, adds a last-resort interface list for Android. Its first
  version left out cgo builds, which is what `gomobile` produces. A report
  from 2026-10-11 hit exactly that; with a local build tag that switched the
  fallback on, the reporter's node started and carried SSH on a physical
  Android phone.
- The opt-in. Since v1.106 a cgo build gets that fallback with one blank
  import, `_ "tailscale.com/feature/androidbin"`
  ([678b3be66](https://github.com/tailscale/tailscale/commit/678b3be66bd73d405db24e706bcba44b705b901c)),
  so no fork and no patch.
- Checked here: that exact wrapper builds for arm64-v8a and x86_64 through
  `gomobile bind`, and the fallback is in the linked library:
  `strings libgojni.so` names `feature/androidbin.fallbackInterfaces` and its
  `init`. Not checked: a node starting on a device. #17311 is
  still open, and upstream fixed its own `GOOS=android` test builds only on
  2026-12-17. The author of Haven, an Android SSH client, reported embedding
  tsnet in the same thread.
- If a network switch proves slow to notice, the module can register an
  interface getter fed by Android's `ConnectivityManager`, which is what the
  official app does from Java.

**iOS: feasible in the library, nothing to do yet.** PocketShell has no iOS
client, and [roadmap.md](roadmap.md) lists none. The same Go library
builds into an XCFramework, and userspace means no Network Extension
entitlement. An independent Swift wrapper does exactly this
([TailnetKit](https://github.com/willmortimer/TailnetKit), not an official
SDK), and a third-party spike reached the same conclusion about entitlements
([quark #1881](https://github.com/autobutler-org/quark/issues/1881)). iOS
suspends a backgrounded app, so the node would run in the foreground only. No
such PocketShell build has gone through App Review, and Apple has not been
asked.

**Web: not possible**, because a browser opens no raw sockets. **Desktop:
possible**, in its own repository (D42).

**Battery and background.** Nothing is measured. The node runs only while
PocketShell or its foreground service runs. Tailscale's battery tracker for
its mobile apps ([#3363](https://github.com/tailscale/tailscale/issues/3363))
is about the VPN app, not this.

## Fallbacks

### A. Documented setup (no code)

Works today, with Tailscale on the host and on the phone:

1. On the host, `sudo tailscale up`. Leave OpenSSH serving it. Disable key
   expiry for the node in the admin console. `tailscale ip -4` prints the
   address and `tailscale status --json` the DNS name.
2. On the phone, install the Tailscale app and sign in to the same tailnet.
3. In PocketShell, add the host, or re-address the existing one, with the
   `100.x.y.z` address and port 22. Trust the host key as for any host.
4. After relying on it for a while, take SSH off the public internet: allow
   port 22 from `100.64.0.0/10`, then delete the public rule. Keep the
   hosting provider's console as the way back in.

Re-addressing an existing host keeps its trust record. Prefer the address over
the DNS name, because MagicDNS on Android has open reports
([#14109](https://github.com/tailscale/tailscale/issues/14109),
[#22273](https://github.com/tailscale/tailscale/issues/22273)).

Limits: the VPN slot is taken, the grace window rides on the Tailscale app,
and nothing tells a user with Tailscale off why the host does not answer. On
the dev box this setup was checked on 2026-12-18: the host is enrolled and
sshd answers on its tailnet address.

### B. Tailnet-aware failure hint (small)

When a plain dial fails and the target looks like a Tailscale name or address,
say: "This looks like a Tailscale address. Sign in to Tailscale in
PocketShell, connect the Tailscale app, or check that the host is online." On
Android, offer to open the Tailscale app when it is installed.

A `*.ts.net` name and an address in `fd7a:115c:a1e0::/48` are Tailscale's
own. An address in `100.64.0.0/10` only looks like Tailscale, because
carriers and other overlays use that shared range too. The decision is pure
logic and belongs in core. Opening another app is platform code and comes in
through an extension point, as D42 requires.

### C. Host discovery through the Tailscale API (dropped)

The node's peer list gives the same picker with no credential. The API route
needs a tailnet-owned credential on the phone, which conflicts with D19 and
D23.

### D. PocketShell as its own VPN app (rejected)

A `VpnService` in PocketShell that routes traffic into a tailnet would take
the VPN slot away from the real Tailscale app and from every other VPN, bring
Play's VPN policy into scope, and put battery use and a Tailscale fork in
PocketShell's lap. The in-app node gives the same reach without any of it.

### Side options

- Tailscale SSH instead of OpenSSH keys on the host. It removes keys from the
  phone, and the server supports what PocketShell needs. It is port 22 only,
  restarting `tailscaled` ends sessions, and check mode asks for a browser
  login on a 12-hour cycle by default, which does not fit PocketShell's
  unattended `pocketshell` calls; lengthening that cycle needs the Premium
  plan ([pricing](https://tailscale.com/pricing)). PocketShell would also
  need a credential kind for keyless authentication. Worth its own proposal
  later.
- The link transport over a tailnet. It works in principle and gains nothing
  over SSH on the same network.

### Comparison

| | User needs | PocketShell builds | Retires the gateway | Main cost |
|---|---|---|---|---|
| Primary: node in the app | A Tailscale account | Go module, plugin, sign-in, device list; no server | Yes, for Android | Start on a device unproven; 22 MB per architecture; 180-day login |
| A. Documented setup | Tailscale app and account | A doc section | For that user only | VPN slot; Tailscale off is a silent failure |
| B. Failure hint | Same as A | Core predicate, one Android action | No | Small |
| D. Own VPN app | Nothing extra | A Tailscale client | No | The VPN slot and store policy; rejected |

## Migration path

0. **Today, no code.** The maintainer moves their own hosts to tailnet
   addresses and uses them through the Tailscale app (fallback A).
1. **Spike.** One day, time-boxed, under
   [First implementable step](#first-implementable-step). A fail leaves
   everything as it is.
2. **Ship behind the plain dial.** The node, the sign-in and the device list
   arrive. Nothing existing changes, and a user who never signs in to
   Tailscale in PocketShell sees only the hint from B.
3. **Make the tailnet the documented route for hosts behind NAT.** Change the
   gateway docs to address existing installs only, make
   `pocketshell gateway enroll` print where to go instead, and stop
   recommending the host agent to new users.
4. **Retire.** On each host, `pocketshell gateway service uninstall`. Stop
   the gateway and the broker. Remove the Android gateway code, the
   `gateway-docker` lane with its vendored gateway source, the CLI's
   `gateway ssh` and `gateway proxy`, and the gateway transport of the
   desktop and web clients. Core keeps the marker validator until saved hosts
   are migrated, because a `gateway`-marked host must not fall back to plain
   SSH (#3059). Then cut this document and the gateway docs down.

Three things must be true before step 4:

- Every client has an answer. Web, desktop and the CLI either require
  Tailscale on that computer, or the gateway stays for them.
- The gateway's logs show no dials for an agreed period.
- Every enrolled host has moved.

Until step 4 nothing is deleted, so every earlier step rolls back by
reverting one change. The gateway remains the right answer for a user with no
network of their own until the day it is switched off.

## Recommendation

1. Use fallback A today on the maintainer's own hosts. It needs no code and it
   already works.
2. Run the spike. It is the only way to prove the start path for this build
   shape, and everything else waits on its numbers.
3. If it passes, build the primary scenario behind the plain dial, in the
   slices under the next heading.
4. Ship the failure hint either way: it is the instruction for every user who
   stays on fallback A.
5. Retire the gateway in order, once the three conditions above hold.
6. Keep D rejected and C dropped.

## First implementable step

Step 1, no code, maintainer: point the PocketShell host entry for the dev box
at its tailnet address and use it for a few days. Leave the public `22/tcp`
rule in place until these are confirmed:

- connect and reconnect on Wi-Fi and on mobile data;
- return from background inside the grace window, and after it;
- the address and the DNS name both work, or only the address;
- a phone wake from Doze reconnects without a manual retry.

Step 2, first issue in this repository, "Spike: tsnet node on Android":

- Build the module and the AAR with the opt-in import and the 16 KiB flag, for
  arm64-v8a and x86_64. Add a debug build with one screen that shows the
  node's state, its login URL, the peer count and the app's memory use.
- Pass, all on a physical phone, on the maintainer's tailnet or a throwaway
  one:
  1. The node starts and reaches `NeedsLogin` with a URL. This is the check
     for #17311.
  2. Sign-in completes, the device appears in the admin console, and the node
     is `Running`.
  3. A dial to a host's `100.x` address carries an SSH session with a PTY,
     SFTP and one port forward.
  4. Wi-Fi to mobile data and back: the session survives, or reconnects inside
     the existing ladder.
  5. Return from background inside the grace window reconnects without a
     manual retry.
  6. Numbers: connect latency beside a plain dial on the same network, memory
     with the node off and on, battery over an hour.
- Fail: any of 1 to 5 fails stops the work. Fall back to A and B, and revisit
  when #17311 closes.
- Evidence for the reviewer: the state log from the debug screen, logcat, and
  the `readelf` output for the AAR. The spike branch is not merged.

Step 3, product issues, only after a pass:

- Core: the capability flag, the routing rule by peer list, the failure
  wording, and the shape of the device list.
- Android: the plugin, node lifecycle, the Keystore-backed store, and sign-in
  through a browser tab.
- Shared UI: the device picker.
- Documents: a decision in [decisions.md](decisions.md), and a setup section
  in [server-setup.md](server-setup.md).
- The CLI, in its own repository (D39): the retirement pointer that step 3 of
  the migration needs.

## Open questions for the maintainer

- Web, desktop and the CLI: does Tailscale on that computer become a
  prerequisite for them, or does the gateway stay for them?
- Is a Tailscale login every 180 days acceptable, or should setup walk the
  user through turning key expiry off?
- Should PocketShell's node take tailnet dials when the Tailscale app is
  connected too? Recommended: yes, so that one app owns the connection.
- Is the tsnet listener inside the CLI worth building later, for machines
  where a system-wide Tailscale install is unwanted?
