# Tailscale integration (proposal)

Status: proposal, 2026-12-18. Nothing here is locked and no app code changed.
The maintainer picks an option; the pick becomes an issue from
[First implementable step](#first-implementable-step). Code references are to
`origin/main` at `cd8bfea49` with `vendor/pocketshell-core` at `91cfea208`.
Once the decision is made, record it in [decisions.md](decisions.md) and cut
this document down to the setup that still applies.

## Summary

It is possible today, with no code: Tailscale on the host and on the phone,
and the host added under its tailnet name or `100.x.y.z` address. PocketShell
dials `hostname:port` over whatever route Android has, and a connected
Tailscale app supplies that route. On the dev box this was checked on
2026-12-18: the host is an enrolled node and sshd answers on its tailnet
address.

Deeper integration is possible but not recommended now. An embedded Tailscale
node buys exactly one thing the documented setup cannot give: tailnet access
while another VPN holds Android's single VPN slot. It costs a Go toolchain in
the build, a larger APK, a recurring login, and an embedding path Tailscale
does not support on Android.

Recommendation: adopt the documented setup, ship one small in-app hint for its
common failure (a tailnet address that does not answer because Tailscale is
off), and defer the rest until a user actually hits the VPN-slot problem.

## Why it is worth considering

- A host behind NAT or on a carrier network needs no public address.
- Port 22 can leave the public internet. A host reached on a public address
  is there for every scanner; over Tailscale only identified tailnet members
  can reach it.
- The address is stable across networks, and peers usually connect directly
  with no relay in the path.
- Every app on the phone reaches the host, not only PocketShell: a dev server
  on the host is usable from the phone browser without an SSH port forward.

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
   Android does not have it yet (`link: false` in
   `src/platform/android/androidApi.ts:102`).

Marker presence, strictly validated, selects a transport, and core's #3059
contract forbids falling back to plain SSH for a marked host
(`savedHosts.ts:137-141`). A new transport would plug in at three points: a
`javax.net.SocketFactory` that hands sshj a connected socket, the native
`transportCapabilities` reply (`src/native/sshCapability.ts:125-127`), and
core's `unsupportedTransport` decision.

The dev box is reached on its public IPv4 address, port 22.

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
  BSD-3-Clause), package `com.tailscale.ipn`, distributed through Google Play,
  F-Droid and a direct APK. It is a `VpnService` app, so it owns Android's
  VPN slot. Its
  [manifest](https://github.com/tailscale/tailscale-android/blob/main/android/src/main/AndroidManifest.xml)
  also declares a `tailscale://navigate` deep link and exported entry points
  for the actions `com.tailscale.ipn.CONNECT_VPN` and
  `com.tailscale.ipn.DISCONNECT_VPN`, meant for launcher shortcuts and
  Tasker. They are not a documented API.
- Tailscale SSH. An optional server on Linux and macOS that takes over port
  22 on the tailnet address only and authenticates by node identity instead
  of SSH keys ([Tailscale SSH](https://tailscale.com/kb/1193/tailscale-ssh)).
  The server source handles sessions, SFTP, local and remote TCP forwarding
  and agent forwarding (`ssh/tailssh/tailssh.go:652-672` and `:1497` at
  `4c8d345da084` in the
  [Tailscale repo](https://github.com/tailscale/tailscale/blob/4c8d345da084/ssh/tailssh/tailssh.go)).
- Tailscale API and OAuth clients. Tailnet-owned machine credentials created
  by an admin ([OAuth clients](https://tailscale.com/kb/1215/oauth-clients)).
- tsnet. A Go library that embeds a whole Tailscale node in a process on a
  userspace network stack: no root, no TUN device, no VPN slot
  ([pkg.go.dev/tailscale.com/tsnet](https://pkg.go.dev/tailscale.com/tsnet)).
  Each `Server` is its own tailnet node. It authenticates with an auth key or
  with an interactive login URL delivered to a log callback, and `Loopback()`
  serves a credentialed SOCKS5 proxy on a loopback port. It is BSD-3-Clause.
  It is not published as a mobile SDK: the official Android app builds its
  own engine with `gomobile bind` from a `libtailscale` package that lives
  only in that repo.

## Constraints

- One VPN at a time. Android's `VpnService` reference states: "There can be
  only one VPN connection running at the same time. The existing interface is
  deactivated when a new one is created." PocketShell must therefore not ship
  a `VpnService` of its own. The Tailscale app, a corporate VPN and an
  ad-blocking VPN all compete for that one slot.
- Background survival belongs to another app. PocketShell's grace hold works
  because of its own foreground service and wake lock (D21,
  [architecture.md](architecture.md)). With Tailscale in the path the tunnel
  lives in the Tailscale process, so whether it stays up during the grace
  window and after Doze is a property of that app. This has not been
  measured. Tailscale's mobile battery tracking issue
  ([#3363](https://github.com/tailscale/tailscale/issues/3363)) is still open.
- DNS is the fragile part on Android. A MagicDNS name only resolves while the
  Tailscale app supplies DNS, and Android has open reports against it
  ([#14109](https://github.com/tailscale/tailscale/issues/14109),
  [#22273](https://github.com/tailscale/tailscale/issues/22273)). A `100.x.y.z`
  address skips DNS altogether.
- Tailnet identity belongs to the user. Anything that joins the tailnet from
  inside PocketShell needs the user's login, shows up as a new device, waits
  for approval when the tailnet requires it
  ([device approval](https://tailscale.com/kb/1099/device-approval)), and
  stops working when its key expires after 180 days unless expiry is disabled
  for that device ([key expiry](https://tailscale.com/kb/1028/key-expiry)).
  The same applies to the host's own node.
- Platform split. An in-process node is Android-only code in this repository.
  Core would get a capability flag and a marker; desktop and web keep the
  system client (D42).
- Build cost. An embedded node adds a Go toolchain and `gomobile` to
  `scripts/assemble-debug.sh` and CI, plus a native library per ABI. The APK
  size increase has not been measured.
- Store policy. Google Play's
  [VpnService policy](https://support.google.com/googleplay/android-developer/answer/12564964?hl=en)
  applies to apps that own a VPN. PocketShell ships its APKs from GitHub
  releases ([release.md](release.md)), and no option recommended here
  declares `VpnService`.
- A third party. The coordination server is tailscale.com by default. The
  free Personal plan currently allows up to 6 users and unlimited user
  devices ([pricing](https://tailscale.com/pricing)). The tailnet's access
  policy decides who reaches the host.
- iOS. PocketShell has no iOS client and none is planned in
  [roadmap.md](roadmap.md). The same options would apply there with a Network
  Extension in place of `VpnService`; iOS specifics were not checked for this
  proposal.

## Options

### 0. Documented setup (no code)

1. On the host, `sudo tailscale up`. Leave OpenSSH serving it. In the admin
   console disable key expiry for this node, or it leaves the tailnet after
   180 days. `tailscale ip -4` prints the address, and
   `tailscale status --json` the DNS name.
2. On the phone, install the Tailscale app and sign in to the same tailnet.
3. In PocketShell, add the host, or re-address the existing one, with the
   `100.x.y.z` address and port 22. Trust the host key as for any host.
4. After relying on it for a while, take SSH off the public internet:
   `ufw allow from 100.64.0.0/10 to any port 22 proto tcp`, then delete the
   public `22/tcp` rule. Keep the hosting provider's console as the way back
   in.

Re-addressing an existing host keeps its trust record. Prefer the address
over the DNS name on Android; the name depends on Tailscale DNS, which is the
part with open bugs.

Limits: the VPN slot is taken, the grace window rides on the Tailscale app,
and nothing tells a user with Tailscale off why the host does not answer.

### 1. Tailnet-aware failure hint (small)

When a plain dial fails and the target is a Tailscale address, say so:
"This is a Tailscale address. Check that Tailscale is connected on this
device and that the host is online." On Android, add an action that opens
the Tailscale app when it is installed. No new credential, no new network
call, no change for any other host.

A `*.ts.net` name and an address in `fd7a:115c:a1e0::/48` are Tailscale's
own. An address in `100.64.0.0/10` only looks like Tailscale, because
carriers and other overlays use that shared range too, so that wording stays
"looks like". The decision is pure logic and belongs in core, where every
client gets it. Opening another app is platform code and comes in through an
extension point, as D42 requires.

### 2. Host discovery through the Tailscale API (medium, deferred)

The app lists the user's tailnet devices and adds one on tap. It needs a
tailnet API credential on the phone: OAuth clients are tailnet-owned, an
admin must create them, and their device scope reaches every device in the
tailnet. That conflicts with the standing rule that the phone holds no
provider credentials (D19, D23), and a tailnet rarely has so many hosts that
typing one address is the bottleneck.

### 3. Embedded node through tsnet (deep, deferred)

A Go module wrapped around tsnet, bound with `gomobile` into an AAR, behind a
thin Capacitor plugin. `SshCapabilityPlugin.connectNow` gets a third branch:
sshj is handed a socket that is backed by a tsnet connection, the same trick
the gateway transport uses, so sshj resolves and dials nothing. Host-key
pinning is unchanged because it is still SSH.

What it gives: PocketShell reaches tailnet hosts while another VPN owns the
VPN slot, and the user does not need the Tailscale app.

What it costs:

- An embedding path without support. tsnet documents no Android target, and
  the official app carries its own glue. Tailscale's tracker has an open
  report of tsnet failing to start on Android under `gomobile`
  ([#17311](https://github.com/tailscale/tailscale/issues/17311)).
- A first-run login that opens a browser, a new device on the user's tailnet,
  device approval where it is enabled, and a repeat login every key-expiry
  period unless the user disables expiry for the phone.
- The build and size cost from the constraints above.
- Node key material in app-private storage, with the same backup exclusion as
  the key vault.

If it is ever built, a marker on the host entry should select the transport,
as `gateway` does, instead of guessing from the address. Routing the bytes
through the SOCKS5 proxy `Loopback()` already serves would need only a few
bridge calls, where piping every byte through JNI needs a streaming bridge.

### 4. PocketShell as its own VPN app (rejected)

A `VpnService` in PocketShell that routes traffic into a tailnet would take
the VPN slot away from the real Tailscale app and from every other VPN, bring
Play's VPN policy into scope, and put battery use and a Tailscale fork in
PocketShell's lap. It gives nothing that option 0 or option 3 gives better.

### Side options

- Tailscale SSH instead of OpenSSH keys on the host. It removes keys from the
  phone, and the server supports what PocketShell needs. It is port 22 only,
  restarting `tailscaled` ends sessions, and check mode asks for a browser
  login on a 12-hour cycle by default, which does not fit PocketShell's
  unattended `pocketshell` calls, and lengthening that cycle needs the
  Premium plan ([pricing](https://tailscale.com/pricing)). PocketShell would
  also need a credential kind for keyless authentication. Worth a separate
  proposal later; it is not a prerequisite for anything above.
- The link transport over a tailnet. It works in principle and gains nothing
  over SSH on the same network.

### Comparison

| | User needs | PocketShell builds | Main gain | Main cost |
|---|---|---|---|---|
| 0. Documented setup | Tailscale app and account | A doc section | Hosts without a public address; port 22 leaves the internet | VPN slot; Tailscale off is a silent failure |
| 1. Failure hint | Same as 0 | Core predicate and message, one Android action | The silent failure becomes a one-line instruction | Small; shared UI extension point |
| 2. API host discovery | Same as 0 plus a tailnet API credential | API client, token storage, picker | One-tap host add | Tailnet-wide credential on the phone (D19, D23) |
| 3. Embedded node | Only a Tailscale account | Go module, gomobile, plugin, marker, login flow | Works with another VPN in the slot | Unsupported embedding, recurring login, build and size cost |
| 4. Own VPN app | Nothing extra | A Tailscale client | None | Everything in 3, plus the VPN slot and store policy |

## Tailscale or the PocketShell gateway

Both reach a host that has no public SSH port, and they solve different
situations.

| | Gateway transport | Tailscale (option 0 or 1) |
|---|---|---|
| Host side | PocketShell agent dials out | Tailscale node |
| Phone side | Google sign-in, enrolment, pairing | Tailscale app and account |
| Path | Through `gateway.pocketshell.io` | Peer to peer, DERP as fallback |
| Who runs it | PocketShell | The user |
| Other apps on the phone | No | Yes, every app |
| Subject to quota and relay availability | Yes | No |

The gateway is the right default for a user with no network of their own.
Tailscale is the right path for a user who already runs one, and PocketShell
should neither rebuild it nor get in its way.

## Recommendation

1. Adopt option 0 and document it here.
2. Build option 1 as the first code change. It is small, shared, and turns
   the only confusing failure of option 0 into an instruction.
3. Defer options 2 and 3, and revisit when a user cannot free the VPN slot or
   wants tailnet hosts without the Tailscale app. Then start with a time-boxed
   spike that measures APK size, connect latency, and the login flow, and
   decides on those numbers.
4. Keep option 4 rejected.

## First implementable step

Step 1, no code, maintainer: point the PocketShell host entry for the dev box
at its tailnet address and use it for a few days. Leave the public `22/tcp`
rule in place until these are confirmed:

- connect and reconnect on Wi-Fi and on mobile data;
- return from background inside the grace window, and after it;
- the address and the DNS name both work, or only the address;
- a phone wake from Doze reconnects without a manual retry.

Step 2, first issue in this repository, "Tailnet-aware dial failure":

- Core: a pure predicate that recognizes `*.ts.net`, `100.64.0.0/10` and
  `fd7a:115c:a1e0::/48`. When a plain dial fails (`connectionController.ts:1124-1137`),
  the error text gains the sentence from option 1. Gateway and link hosts are
  excluded, because for them `hostname` is only a label. Unit tests cover the
  range boundaries, both address families, a look-alike such as
  `ts.net.example.com`, and an ordinary public address that must not change.
- Android: when the hint applies and `com.tailscale.ipn` is installed, the
  failed state offers an action that opens the Tailscale app. It needs a
  `<queries>` entry for that package. Sending `com.tailscale.ipn.CONNECT_VPN`
  may follow as a best-effort extra, since that action is not a documented
  API.
- Reviewer evidence: a packaged journey that dials a `100.x` address nothing
  answers, walks the retry ladder, and shows the hint and the action, plus a
  control run against an unreachable public address that shows the old text.

Step 3, separate repository: have the `pocketshell` CLI print the tailnet
address when `tailscale` is running on the host. That change belongs to
PocketShell-io/pocketshell-cli (D39) and follows that repository's flow.

## Open questions for the maintainer

- Is the VPN slot ever occupied on your phone by something other than
  Tailscale? If never, option 3 has no case.
- Should a tailnet host be marked in the host list, or stay an ordinary host
  with a `100.x` address? Marking it adds UI for little value today.
- Is Tailscale SSH worth its own proposal, given the browser login cycle?
