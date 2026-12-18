# Android architecture

## 0.6.0 on `main`

`main` is the JS-first 0.6.0 app. Per D42 there is one shared core across
platforms. Each client (Android, desktop, web) owns only its platform code.

```text
vendor/pocketshell-core/    pinned submodule: shared TypeScript contract layer
                            (HostCliCore, ConnectionController, SshCapability,
                            composer, sync, usage/ports policy) and packages/ui
                            (shared tokens, themes, AppIcon, ComposerControls)
src/                        Vue app: App.vue, screens in components/, session/,
                            policy/, stores/, sync/, migration/, and native/
                            (TypeScript wrappers for the Capacitor plugins)
android/                    Capacitor host: MainActivity and the native plugins
                            (SshCapabilityPlugin, KeyboardInsetsPlugin,
                            SpeechRecognitionPlugin, DocumentContentPlugin,
                            InstalledDataMigrationPlugin)
tests/unit/                 Vitest suite (scripts/run-js-unit-gate.sh)
tests/docker/               disposable SSH and aplexer fixtures
```

The native SSH plugin implements core's `SshCapability`. Core's
`ConnectionController` owns host-key verdicts, host CLI calls, session
switching, reconnect and grace. The plugin moves bytes and reports transport
state.

Background grace is split the same way (#3160). Core owns the policy: when the
app backgrounds it schedules one native close per live connection at the end of
the user's window, and on return it reuses the connection or re-attaches.
Android owns the hold. `SshCapabilityPlugin` starts the `ForwardService`
foreground service on activity stop while any SSH connection is live, and stops
it on return or when the scheduled closes have run. The service also keeps the
port forwards, so there is one notification. Without the hold, Android freezes
a backgrounded app and blocks its network (`FIREWALL_CHAIN_BACKGROUND`) within
seconds, and every return becomes a redial. The plugin also reports
`networkAvailable` when Android says the network is usable again. The hub then
gives a reconnect that already gave up a fresh ladder, and so does every
foreground return. Instrumented journeys cannot show any of this: ActivityManager
keeps an instrumented process at foreground-service priority. The
`background-hold` lane therefore launches the app without instrumentation and
drives it over CDP.

The reconnect ladder is Android's own choice, made where the platform creates
its controllers (`src/session/reconnectLadder.ts`): the 0.4.x rungs
`[0, 1, 2, 5, 10, 20, 30, 30]` s (pocketshell #1654), 98 s of patience over
eight dials. Core's default of five dials in 3.75 s gives up on a phone
faster than its network comes back. A refusal that redialling cannot heal (a
refused login, a sign-in the gateway will not take) still ends the ladder
after one dial.

The sign-in is durable (#3199). The 1-hour Google ID token has no silent
renewal on Android (#3189), so right after the interactive sign-in the sync
backend issues an app session: a refresh token in the Keystore-encrypted
sign-in record and a 15-minute access token renewed over HTTP. Every sync,
vault and gateway-broker request is then spent with the access token on the
backend's `/app/*` routes (`GoogleSyncSession`). Only a refresh the backend
refuses with a 401 signs out — a revoked or replayed session, an owner revoke,
or the user's own sign-out, which also ends the session on the backend. No
other answer is that verdict: a 403 or a 5xx is a proxy, a WAF or an outage,
and a 404 is a backend without the session routes (the session is forgotten
and the ID token carries on as before #3199). A refresh that fails on the
network keeps the session and falls back to the ID token while that is still
valid; one that ended without an answer is asked for again at once, inside
the backend's 30-second window for a lost answer (a later retry would read as
a replay). A backend that did not answer is then left alone for a minute; a
phone that could not connect at all is simply asked again with the next
request. The backend contract is pocketshell-sync `docs/APP-SESSIONS.md`.

A sign-in also revives what a lost one stranded.
`AndroidConnectionHub.waitingForSignIn()` lists the gateway connections whose
reconnect stopped for want of a sign-in, terminals or not (on a phone the user
leaves the workspace to sign in, which detaches them). The sign-in only
registers them (`src/session/signInRecovery.ts`): its own account entry locks
and re-prepares the key vault first, re-minting the handles a dial uses, so
the platform dials them — the dial the banner's Reconnect button makes — when
the vault is unlocked, or when the entry finds the account has no vault. The
connection is back up before the user returns to the host, and their tap
attaches a terminal to it.

See [js-first-rewrite-foundation.md](js-first-rewrite-foundation.md),
[js-first-rewrite-inventory.md](js-first-rewrite-inventory.md) and
[design-system.md](design-system.md).

## 0.5.x history (`release/0.5.x`)

**Everything below is 0.5.x history.** It describes the Kotlin `app2`
architecture, which now lives only on `release/0.5.x` and takes hotfixes only.
None of its modules exist on `main`.

On `release/0.5.x`, `app2` is the only Android application module, and the
host session runtime is aplexer. The product has one session contract; there
is no client-side session manager selection.

### Module layout

```text
app2/                      Compose application and composition root
shared/core-transport/     sshj connection, exec, PTY, SFTP, and forwarding channels
shared/core-hostapi/       JVM client for the host `pocketshell` JSON contract
shared/core-terminal/      vendored Termux terminal emulator and terminal view
shared/core-portfwd/       port discovery and tunnel supervision
shared/core-storage/       Room entities, DAOs, and migrations
shared/core-usage/         usage and quota models
shared/core-diagnostics/   diagnostic event bus, JSONL event store, recorder
shared/core-voice/         Whisper and Android speech input plumbing
shared/core-assistant/     assistant clients and encrypted configuration
shared/ui-kit/              shared visual primitives and theme
shared/test-support/        test-only coroutine and fixture helpers
pocketshell CLI             host-side Python CLI — its own repo:
                            PocketShell-io/pocketshell-cli (issue #2643)
tests/docker/               disposable SSH and aplexer fixtures
```

`core-transport` is the only production module that knows sshj. `core-hostapi`
is pure JVM code, so the host contract is tested against captured JSON without
an emulator. `core-terminal` contains the vendored emulator and the
PocketShell-specific PTY bridge helpers. The app owns screen state and connects
those modules through `ConnectionsRegistry`. `core-portfwd` auto-forwards
in-window ports once a supervisor is mounted; auto-forward resume is
`ProcessLifecycleOwner` `ON_START`, not a screen.

### Session contract

The app calls these host commands over SSH:

```text
pocketshell sessions list --json
pocketshell sessions create ...
pocketshell sessions attach <name-or-id>
pocketshell sessions kill <name-or-id>
```

The host CLI resolves every session through its bundled aplexer binary. Create
delegates to `a start`, attach replaces the PTY process with `a attach`, and kill
uses `a kill` followed by record cleanup. If aplexer is unavailable, the command
returns a named error; it does not search for another runtime.

The JSON document is schema 3. A row contains the aplexer identity, workspace,
tag, engine/profile metadata, agent state, attachment state, timestamps, and
the `phase`/`alive` liveness pair. The document may also contain `errors[]` for
an enumeration failure. Rows are emitted only while the aplexer workload is
live, so the Android tree never presents a stale attach target. There is no
`manager`, `backend`, or runtime discriminator in the row.

The PTY path is deliberately simple: `HostCliClient.attachCommand` builds one
quoted command, `TerminalPtyBridge` copies bytes between the SSH PTY and the
vendored terminal emulator, and `TerminalHostView` renders that emulator. The
client does not parse a multiplexer control protocol, enumerate sockets, or
maintain a second session state machine.

### Connection and reconnect

`RealHostConnectionFactory` is the single SSH dial site. A
`HostConnection` owns bounded exec, PTY, SFTP, and forwarding channels. A lost
or deliberately closed connection is spent; the caller creates a new one.
`ReconnectController` owns the finite retry ladder, while `GraceCoordinator`
and `GraceService` keep an active terminal connection alive for the bounded
background grace window. The remote aplexer workload survives that transport
close and is attached again when the app returns.

The terminal surface is not cleared during reconnect. The emulator keeps its
last rendered frame until the new PTY supplies bytes. No client-side pane
snapshot, socket sweep, or hidden legacy attach path exists.

### Agent state

The host derives an optional agent kind from the live aplexer workload's
descendant process tree and recent hook/log evidence. `core-hostapi` parses the
normalized fields; the Android session tree treats them as metadata and does
not invent a second source of session identity. Conversation history remains a
host-file concern and is not required to attach a terminal.

### Storage and the migration boundary

`core-storage` uses Room database schema 21. `HostEntity` stores SSH and
PocketShell capability state but no session-runtime installation flag.
`MIGRATION_20_21` rebuilds the `hosts` table from the current entity shape and
therefore drops the obsolete `tmuxInstalled` column.

The earlier migration SQL and exported schemas intentionally still contain the
literal `tmuxInstalled`. Those migrations describe databases that users may
already have on disk; Room must be able to open versions 1 through 20 before it
can run 20→21. The column is copied only as historical compatibility data and
is not represented in the current entity, DAO, app code, or schema 21 export.
The storage tests create old table shapes and verify that the 20→21 rebuild
removes it. Product grep checks therefore exclude only the historical migration
SQL and its exported schemas, with this section as the reason.

### Host helper packaging

The PyPI package pins aplexer and resolves the bundled `a` next to the Python
interpreter. A separately installed binary on `PATH` cannot become the product's
session runtime. The Docker `agents` image follows the same rule: it derives the
release from `tests/docker/fixture-pins.txt`, installs both `a` and its
`aplexer` worker, and runs a create → list → kill → gone self-check while the
image is built.

### Testing and operational boundary

J02, J03, J04, and J14 create or inspect real aplexer sessions in the Docker
fixture. The full Android journey lane runs against that image, while the JVM
and Python lanes test the same schema and command contract without a device.
See [testing.md](testing.md) for commands and evidence requirements.

The repository still uses tmux to isolate agent-runner and test processes. That
operational tooling is outside the product: its socket rules remain in
`AGENTS.md`, `process.md`, `scripts/`, and
[tmux-socket-recovery.md](tmux-socket-recovery.md). It must not be copied into
the host CLI, Android client, Docker product fixture, or user documentation.
