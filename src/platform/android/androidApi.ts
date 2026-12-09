import { createAndroidAttachments } from './attachments';
/**
 * The Android half of the shared app's transport seam: one `PocketShellApi`
 * over the Capacitor native plugins, provided to the shared app tree
 * (`@ui/app`) through `provideApi()` — the same seam desktop fills with its
 * Electron preload bridge and web with its browser transport.
 *
 * Groups and what backs them:
 *
 *   ssh / shell / helper — {@link AndroidConnectionHub}: one core
 *              ConnectionController per logical connection over the native
 *              `SshCapability` plugin (sshj). The controller owns dial, trust,
 *              listing, attach, reconnect and grace (D28); `ssh.reconnect`
 *              advertises that, so the shared store never re-dials (#2954);
 *   hosts    — {@link AndroidHostStore}: hosts added on the phone plus the
 *              0.5.x import;
 *   sync     — the Android settings-sync adapter (src/sync/androidSync.ts,
 *              #3020) when supplied: native Google sign-in and transport,
 *              WebView encryption, core's sync round. The picker's account
 *              button (`win.openAccount`) opens the Android account route,
 *              and an account host this phone has no key for asks for one
 *              before it is dialled (#3063, `accountHosts`);
 *   app      — Android lifecycle drives the controllers' background grace
 *              directly (see `bindLifecycle`), so the shared store's resume
 *              probe is deliberately NOT fed;
 *   everything else — not wired yet. Reads that the workspace polls on every
 *              mount answer empty (the web client's pattern); anything that
 *              would claim to do work fails with its own name, so nothing can
 *              pretend to succeed. Each is a row of the #2936 staged plan.
 */
import type { PocketShellApi } from '@ui/app/api';
import {
  hasGatewayMarker,
  resolveSessionName, sessionTakenAnywhereCommand, FREE_SESSION_NAME_MAX_SUFFIX, reposListCommand,
  parseReposJson, classifyReposFailure, mergeRepos, pathAwareCommand,
  normaliseProjectFolderName, childPath, mkdirCommand, reposCloneCommand, firstNonEmptyLine,
  aplexerRenameCommand, aplexerAckCommand, isAplexerNotFound, isAplexerAckNotFound, sanitisePart,
  readHostUsage,
  runHostBootstrap,
  unsupportedTransport,
  type ConnectionController,
  type CloneProgress,
  type ConnectResult,
  type HomeResult,
  type HostEntry,
  type SessionSummary,
  type SshHostTarget,
} from '@pocketshell/core';
import { AndroidConnectionHub, type ConnectionJournalEntry, type TofuDecision } from './connectionHub';
import { MissingHostCredential, type AndroidHostStore } from './hostStore';
import { declinedAccountHostMessage, type AccountHostKeys } from './accountHosts';
import { insecureGatewayMessage, resolveGatewayTarget, type GatewayConnectRequest, type GatewayPairings } from './gatewayTarget';
import { AndroidForwards } from './forwards';
import { sshCapability, nativeRemoteDirectory, nativeSftpStat, nativeSftpWriteIfUnchanged } from '@/native/sshCapability';
import type { BackgroundHold } from '@/native/backgroundHold';
import { createAndroidFiles, type AndroidFileNative } from './files';
import type { AndroidVault, GatewayAuthPolicy } from '@/vault/androidVault';

/** The generation the hub's controller-backed exec answers for (the controller owns the real one). */
const CONTROLLER_GENERATION = 'controller';

export class UnsupportedCapability extends Error {
  constructor(method: string) {
    super(`Android does not implement ${method} yet`);
    this.name = 'UnsupportedCapability';
  }
}

const unsupported = (method: string) => (): Promise<never> =>
  Promise.reject(new UnsupportedCapability(method));

/**
 * What this phone's native transport reported it can dial beyond direct SSH
 * (#3086). `gateway` is true only when the native `SshCapability` plugin's
 * own `transportCapabilities` reply said so (src/native/sshCapability.ts);
 * Android has no link transport, so `link` is not a field at all.
 */
export interface AndroidTransports {
  gateway: boolean;
}

/**
 * Why this phone must not dial a host or connect request at all, or null.
 *
 * Core's gateway contract (#3059, core docs/SYNC.md): the shared
 * `unsupportedTransport` decision, made on PRESENCE of a `gateway` or `link`
 * marker. With `transports.gateway` false every gateway marker (valid, null,
 * malformed, or alongside `link`) refuses; with it true, a null, malformed or
 * future-shaped marker and a `gateway` + `link` pair still refuse, and only a
 * valid target is admitted. Android has no link transport, so a `link`
 * marker always refuses: dialling plain SSH would reach the host over a
 * transport it was not configured for. On top of core's decision Android
 * refuses an admitted `ws://` gateway origin: its native transport dials
 * `wss://` only. The check runs before any key prompt, save, credential or
 * socket.
 *
 * This is the ONE place Android decides transport support: `resolveTarget`
 * asks it about both the connect request and the account entry. An admitted
 * gateway marker is dialled through the native gateway transport, never by
 * falling back to plain SSH (D28).
 */
export function unsupportedTransportMessage(name: string, entry: object, transports: AndroidTransports): string | null {
  const decision = unsupportedTransport(entry, { gateway: transports.gateway, link: false }, name);
  if (decision.refused) return decision.message;
  return hasGatewayMarker(entry) ? insecureGatewayMessage(name, (entry as { gateway?: unknown }).gateway) : null;
}

/** Whether a connect request names this exact phone host (alias, or address and user). */
function isSameHost(host: { name: string; hostname: string; port: number; user: string }, request: { host: string; port?: number; user: string; hostAlias?: string }): boolean {
  if (request.hostAlias) return request.hostAlias === host.name;
  return host.hostname === request.host && host.port === (request.port ?? 22) && (!request.user || host.user === request.user);
}

/** The dial refusals of the account key vault (key-vault W4): never a key picker. */
export function vaultLockedMessage(name: string): string {
  return `Unlock your key vault to connect to “${name}”. Nothing was dialled.`;
}

export function vaultUnboundMessage(name: string): string {
  return `No key in your key vault is assigned to “${name}”. Assign one on the PocketShell web app (Keys), then connect again.`;
}

export function vaultGatewayPasswordMessage(name: string): string {
  return `“${name}” reaches its host through the PocketShell gateway, which needs an SSH key, but its vault entry is a password. Nothing was dialled.`;
}

/** The non-secret `gatewayAuth` mirror a host entry may carry (design section 7). */
function mirroredPolicy(entry: object): GatewayAuthPolicy | null {
  const value = (entry as { gatewayAuth?: unknown }).gatewayAuth;
  return value === 'host' || value === 'managed' || value === 'both' ? value : null;
}

export interface AndroidLifecycle {
  /** Register for foreground/background transitions; returns an unsubscribe. */
  onActiveChange(handler: (active: boolean) => void): () => void;
}

export interface AndroidApiDeps {
  createController: () => ConnectionController;
  hosts: AndroidHostStore;
  remoteDirectory?: typeof nativeRemoteDirectory;
  /** The native SFTP client behind the Files pane (a fake in unit tests). */
  fileNative?: AndroidFileNative;
  lifecycle?: AndroidLifecycle;
  /** The user's background grace, read at the moment the app backgrounds. */
  backgroundGraceMs: () => number;
  /**
   * The user's "Reconnect when I return": false leaves a grace-spent
   * connection waiting for an explicit Reconnect. Defaults to true.
   */
  reconnectOnReturn?: () => boolean;
  /**
   * The native grace hold and network-return signal (#3160). Receives the
   * grace window ahead of time and tells the hub when the network is usable
   * again, so a given-up reconnect recovers by itself.
   */
  backgroundHold?: BackgroundHold;
  /** Route the shared picker's empty state sends the user to. */
  addHostRoute: string;
  log?: (entry: { kind: string; message: string; detail?: Record<string, unknown> }) => void;
  /** Controller snapshots as the hub sees them (diagnostics only). */
  observeConnections?: (entry: ConnectionJournalEntry) => void;
  /** Google sign-in and settings sync (#3020); signed-out stub when absent. */
  sync?: PocketShellApi['sync'];
  /** Open the Account & sync screen: the picker's account button (#3063). */
  openAccount?: () => Promise<void>;
  /** Open the Add host screen: the picker's + button. */
  openAddHost?: () => Promise<void>;
  /** Account hosts this phone has no key for yet: find and adopt them (#3063). */
  accountHosts?: AccountHostKeys;
  /**
   * Whether the native SshCapability plugin reported the gateway transport
   * (#3086), awaited at dial time so a dial never races the probe. Absent or
   * false: every gateway host is refused before any effect.
   */
  gatewayTransport?: () => Promise<boolean>;
  /** The native gateway pairings (#3086); required for a gateway dial. */
  gatewayPairings?: GatewayPairings;
  gateway?: PocketShellApi['gateway'];
  /**
   * The account key vault (key-vault W4). An account host bound to a vault
   * key is dialled with it from memory; a locked vault asks to unlock, never
   * for a key. Absent, or an account without a vault: the phone's key flow.
   */
  vault?: Pick<AndroidVault, 'credentialFor'>;
  /**
   * The GitHub release check and APK download handoff (platform/androidUpdate).
   * Present, core's update banner and Settings → Updates group render; absent
   * (unit tests), every update surface stays hidden over the seam.
   */
  update?: PocketShellApi['update'];
}

export interface AndroidPlatform {
  api: PocketShellApi;
  hub: AndroidConnectionHub;
  dispose(): void;
}

export const FORWARD_RESUME_STORAGE_KEY = 'pocketshell.android.forward-resume.v1';
interface ForwardResumeIntent { name: string; hostname: string; port: number; user: string; hostId: string }

/**
 * Every name a `unique` create must not land on, read from the host listing.
 *
 * The listing is the one view that sees aplexer sessions. `sessions create` is
 * attach-or-create, so a tmux-only "is it free" check that said yes for a name
 * an aplexer session already used would attach to that session: the host
 * answered `created: false` with the open `workspace:tag` and the new-session
 * dialog refused it with "already open in this folder" (v0.6.0 phone report).
 * Both the full `workspace:tag` and the bare tag go in, so a candidate collides
 * however the CLI addresses it.
 */
export function listedSessionNames(rows: readonly SessionSummary[]): Set<string> {
  const taken = new Set<string>();
  for (const row of rows) {
    taken.add(row.name);
    const colon = row.name.lastIndexOf(':');
    if (colon >= 0) taken.add(row.name.slice(colon + 1));
    if (row.tag) taken.add(row.tag);
  }
  return taken;
}

export function createAndroidPlatform(deps: AndroidApiDeps): AndroidPlatform {
  let disposed = false;
  let forwards: AndroidForwards | undefined;
  const pendingDials = new Map<string, Promise<ConnectResult>>();
  const hostConnections = new Map<string, string>();
  const connectionHosts = new Map<string, ForwardResumeIntent>();
  // Public authority only: never retain a PEM/password/ephemeral key handle.
  const reconnectRequests = new Map<string, Parameters<PocketShellApi['ssh']['connect']>[0]>();
  function rememberedHosts(): ForwardResumeIntent[] {
    try {
      const rows: unknown = JSON.parse(localStorage.getItem(FORWARD_RESUME_STORAGE_KEY) ?? '[]');
      return Array.isArray(rows) ? rows.filter((row): row is ForwardResumeIntent => !!row && typeof row.name === 'string' && typeof row.hostname === 'string' && typeof row.hostId === 'string' && typeof row.user === 'string' && Number.isInteger(row.port) && row.port > 0 && row.port < 65536) : [];
    } catch { return []; }
  }
  function rememberForwardHost(id: string, enabled: boolean): void {
    const host = connectionHosts.get(id);
    if (!host) throw new Error('This host is no longer connected.');
    const rows = rememberedHosts().filter((row) => row.hostId !== host.hostId);
    if (enabled) rows.push(host);
    localStorage.setItem(FORWARD_RESUME_STORAGE_KEY, JSON.stringify(rows));
  }
  async function resumeEnabledHosts(): Promise<void> {
    const saved = await deps.hosts.list();
    for (const intent of rememberedHosts()) {
      if (disposed) return;
      if (!forwards!.isRememberedAutoEnabled(intent.hostId)) continue;
      // Never let a renamed/replaced saved host silently change the endpoint
      // a user enabled. Credential resolution and trust remain the normal API.
      const host = saved.find((host) => host.name === intent.name && host.hostname === intent.hostname && host.port === intent.port && host.user === intent.user);
      if (!host) continue;
      const outcome = await api.ssh.connect({ host: host.hostname, port: host.port, user: host.user, hostAlias: host.name, ...(host.gateway ? { gateway: host.gateway } : {}) });
      if (!outcome.ok) deps.log?.({ kind: 'forward-resume', message: outcome.error ?? 'Could not resume the enabled forwarding host.' });
    }
  }
  const hub = new AndroidConnectionHub({
    createController: deps.createController,
    observe: (entry) => {
      deps.observeConnections?.(entry);
      const snapshot = hub.controllerOf(entry.connectionId)?.getSnapshot();
      if (snapshot) forwards?.observe(entry.connectionId, snapshot);
    },
  });
  forwards = new AndroidForwards(hub, sshCapability);
  let appActive = true;
  const pushGrace = () => {
    void deps.backgroundHold?.setGrace(deps.backgroundGraceMs())
      .catch((error) => deps.log?.({ kind: 'background-hold', message: String(error) }));
  };
  // Transitions run one at a time, each reconciled to the LATEST state: a
  // return that arrives while enterBackground still awaits its native
  // scheduleClose must run after it, or the controller ends up in
  // `background` with the app on screen (input refused, grace close armed;
  // #3160, the fast app-switch race).
  let lifecycleChain: Promise<void> = Promise.resolve();
  const reconcileLifecycle = async (): Promise<void> => {
    if (!appActive) {
      await hub.enterBackground(deps.backgroundGraceMs(), (id) => forwards!.hasActive(id));
    }
    if (appActive) {
      pushGrace();
      await hub.returnToForeground({ reconnect: deps.reconnectOnReturn?.() ?? true });
      await forwards!.resume();
      await resumeEnabledHosts();
    }
  };
  const unbindLifecycle = deps.lifecycle
    ? deps.lifecycle.onActiveChange((active) => {
        appActive = active;
        lifecycleChain = lifecycleChain
          .then(reconcileLifecycle)
          .catch((error) => deps.log?.({ kind: 'forward-resume', message: String(error) }));
      })
    : () => undefined;
  // A reconnect ladder that gave up while the network was not usable yet
  // retries, with a fresh budget, once Android says it is (#3160). In the
  // background the grace policy owns the connections; the foreground return
  // retries them itself.
  const unbindNetwork = deps.backgroundHold?.onNetworkAvailable(() => {
    if (!appActive || disposed) return;
    void hub.recoverGivenUp().then((count) => {
      if (count > 0) deps.log?.({ kind: 'network-return', message: `Retrying ${count} connection(s) after the network returned.` });
    });
  }) ?? (() => undefined);
  pushGrace();

  const exec = (connectionId: string, command: string) => hub.exec(connectionId, command);
  /**
   * The smallest name in the `<base>`, `<base>-2`, … walk that no session uses.
   *
   * A listed name is skipped without a round trip; an unlisted one is still
   * asked of every tmux socket, because the listing has been seen to miss tmux
   * sessions that `has-session` finds (see core `sessionTakenAnywhereCommand`).
   * The common case — the folder's default session is open — costs the same
   * single exec the old tmux-only walk did.
   */
  const freeUniqueSessionName = async (connectionId: string, base: string, rows: readonly SessionSummary[]): Promise<string> => {
    const listed = listedSessionNames(rows);
    for (let suffix = 1; suffix <= FREE_SESSION_NAME_MAX_SUFFIX; suffix += 1) {
      const candidate = suffix === 1 ? base : `${base}-${suffix}`;
      if (listed.has(candidate)) continue;
      const probe = await exec(connectionId, sessionTakenAnywhereCommand(candidate));
      if (probe.exitCode !== 0) return candidate;
    }
    throw new Error('No session name is available.');
  };

  /**
   * A gateway dial: the pairing names the device, the pin and the host's own
   * key (`host` policy). With `managed` / `both` and an unlocked vault that
   * binds the host, the vault key is dialled instead, through the same
   * pairing and pin. `both` (or no mirrored policy) falls back to the
   * pairing key when the vault stays locked or names no key; only `managed`
   * refuses then. The pairing is checked first, so an unpaired device is
   * refused before anyone is asked to unlock.
   */
  async function gatewayTarget(request: GatewayConnectRequest & { gatewayAuth?: unknown; hostAlias?: string }, label: string) {
    const paired = await resolveGatewayTarget(request, label, deps.gatewayPairings!);
    const saved = deps.hosts.savedHostFor(request);
    if (!deps.vault && saved?.trustedVault) throw new Error(vaultLockedMessage(label));
    if (!deps.vault) return paired;
    // The host's policy is mirrored on its synced entry (design section 7):
    // core's store sends only the transport markers with a dial, so read it
    // from the account entry this dial names.
    const entry = deps.accountHosts ? await deps.accountHosts.find(request) : null;
    const policy = saved?.trustedVault ? 'managed' : mirroredPolicy(request) ?? (entry ? mirroredPolicy(entry) : null);
    const decision = await deps.vault.credentialFor(label, { gateway: true, mirroredPolicy: policy });
    switch (decision.kind) {
      case 'no-vault':
      case 'host-keys':
        if (saved?.trustedVault) throw new Error(vaultUnboundMessage(label));
        return paired;
      // Only a `managed` host (vault keys only) gets these: the pairing key
      // would be refused by the host, so say what to do instead.
      case 'unbound':
        throw new Error(vaultUnboundMessage(label));
      case 'locked':
        throw new Error(vaultLockedMessage(label));
      case 'credential':
        if (decision.credential.kind !== 'key-handle') throw new Error(vaultGatewayPasswordMessage(label));
        return { ...paired, credential: decision.credential };
    }
  }

  /**
   * A direct dial of an account host (or a phone host whose key is gone)
   * with its vault entry, or null when the account has no vault. The target
   * is built in memory only: nothing is saved on the phone.
   */
  async function vaultTarget(host: HostEntry, payload: Parameters<PocketShellApi['ssh']['connect']>[0]): Promise<SshHostTarget | null> {
    if (!deps.vault) return null;
    const decision = await deps.vault.credentialFor(host.name, { gateway: false });
    switch (decision.kind) {
      case 'no-vault':
      case 'host-keys':
        return null;
      case 'locked':
        throw new Error(vaultLockedMessage(host.name));
      case 'unbound':
        throw new Error(vaultUnboundMessage(host.name));
      case 'credential': {
        const username = payload.user || host.user;
        return {
          hostId: `${username}@${host.hostname}:${host.port}`,
          hostname: host.hostname,
          port: host.port,
          username,
          credential: decision.credential,
        };
      }
    }
  }

  /**
   * The dial target: a phone host; a phone host whose key is gone, once the
   * user attaches a key to it (updated in place); or an account host the
   * phone does not have, once the user gives it this phone's key (saved on
   * the phone). Either way it then resolves like any other phone host.
   */
  async function resolveTarget(payload: Parameters<PocketShellApi['ssh']['connect']>[0]) {
    if (payload.accountDirect) {
      const host = await deps.accountHosts?.find(payload);
      if (!host || host.name !== payload.hostAlias || host.hostname !== payload.host
        || host.port !== payload.port || host.user !== payload.user || host.local === true
        || payload.local === true || ['gateway', 'gatewayAuth', 'link', 'trustedVault'].some(
          marker => Object.hasOwn(host, marker) || Object.hasOwn(payload, marker))) {
        throw new Error('The synced SSH host changed. Reload your account and try again.');
      }
      const target = await vaultTarget(host, payload);
      if (!target) throw new Error(vaultUnboundMessage(host.name));
      return target;
    }
    // A saved gateway route remains authoritative even if an older caller
    // sends only the host alias. Losing its marker must never become direct SSH.
    if (!hasGatewayMarker(payload)) {
      const saved = deps.hosts.savedHostFor(payload);
      if (saved?.gateway) payload = { ...payload, user: payload.user || saved.user, gateway: saved.gateway };
    }
    // The native report, read at dial time; any failure reads as "no gateway".
    const transports: AndroidTransports = {
      gateway: deps.gatewayPairings !== undefined && (await deps.gatewayTransport?.().catch(() => false)) === true,
    };
    // A gateway or link marker the phone cannot dial is refused before
    // anything else (core #3059): no key prompt, save, credential or socket.
    if (unsupportedTransportMessage('', payload, transports) !== null) {
      const named = deps.accountHosts ? await deps.accountHosts.find(payload) : null;
      throw new Error(unsupportedTransportMessage(named?.name ?? deps.hosts.labelFor(payload), payload, transports)!);
    }
    // An admitted gateway marker is dialled through the gateway, with the key
    // of this phone's pairing for that device; never as an ordinary host.
    if (hasGatewayMarker(payload)) {
      return gatewayTarget(payload, deps.hosts.labelFor(payload));
    }
    try {
      return await deps.hosts.resolve(payload);
    } catch (error) {
      const keys = deps.accountHosts;
      if (!keys) throw error;
      // Attach a key in place only to the phone host this dial IS: named by
      // the request, or at the same address for the same user. A keyless
      // phone host that merely shares the address (another user, #3063 review
      // r2) is left alone, and the account host is saved as its own host.
      const missingKey = error instanceof MissingHostCredential && isSameHost(error.host, payload);
      const account = missingKey ? null : await keys.find(payload);
      // An account host marked for the gateway or a link is never adopted as
      // a plain SSH phone host (core #3059): it is refused, or, when this
      // phone can dial its gateway, dialled through the gateway.
      const refusal = account ? unsupportedTransportMessage(account.name, account, transports) : null;
      if (refusal) throw new Error(refusal);
      if (account && hasGatewayMarker(account)) {
        return gatewayTarget(
          {
            host: account.hostname,
            port: account.port,
            user: payload.user || account.user,
            gateway: account.gateway,
            hostAlias: account.name,
            gatewayAuth: account.gatewayAuth,
          },
          account.name,
        );
      }
      const host = missingKey ? (error as MissingHostCredential).host : account;
      if (!host) throw error;
      // The account's vault decides first (key-vault W4): its key, an unlock
      // request, or a "bind a key on the web" refusal. Only an account
      // without a vault keeps the phone's own key prompt.
      const fromVault = await vaultTarget(host, payload);
      if (fromVault) return fromVault;
      if (!(await keys.adopt(host, missingKey ? 'missing-key' : 'account'))) {
        throw new Error(declinedAccountHostMessage(host.name));
      }
      return deps.hosts.resolve({ ...payload, hostAlias: host.name });
    }
  }

  const cloneHandlers = new Set<(progress: CloneProgress) => void>();
  const nativeCurrent = (connectionId: string) => {
    const snapshot = hub.controllerOf(connectionId)?.getSnapshot();
    return snapshot?.connectionId && snapshot.generationId ? { connectionId: snapshot.connectionId, generationId: snapshot.generationId } : null;
  };
  const files = createAndroidFiles({
    native: deps.fileNative ?? {
      list: (options) => sshCapability.sftpList(options),
      stat: nativeSftpStat,
      read: (options) => sshCapability.sftpRead(options),
      write: (options) => sshCapability.sftpWrite(options),
      writeIfUnchanged: nativeSftpWriteIfUnchanged,
      mkdir: (options) => sshCapability.sftpMkdir(options),
      rename: (options) => sshCapability.sftpRename(options),
      remove: (options) => sshCapability.sftpDelete(options),
    },
    current: nativeCurrent,
    notice: (entry) => deps.log?.(entry),
    home: (ref) => (deps.remoteDirectory ?? nativeRemoteDirectory)(ref, '.'),
  });

  const api: PocketShellApi = {
    ...(deps.gateway ? { gateway: deps.gateway } : {}),
    ...(deps.update ? { update: deps.update } : {}),
    ssh: {
      async listConfigHosts() {
        return deps.hosts.list();
      },
      async connect(payload) {
        let target;
        try {
          target = await resolveTarget(payload);
        } catch (error) {
          return { ok: false, error: error instanceof Error ? error.message : String(error) };
        }
        // Android advertises `onTrustDecision`, so trusting a key is the
        // user's answer on the prompt, never a caller's standing decision: a
        // supplied accept-once/accept-always is ignored; only reject is kept.
        const standing: TofuDecision | undefined = payload.tofuDecision === 'reject' ? 'reject' : undefined;
        const hostLabel = deps.hosts.labelFor({
          ...payload,
          user: payload.user || target.username,
        });
        const existing = hostConnections.get(target.hostId);
        if (existing && hub.controllerOf(existing)) {
          const ok = await hub.reconnect(existing, target);
          return ok ? { ok: true, connectionId: existing } : { ok: false, error: 'Could not resume the host with its current credential.' };
        }
        const pending = pendingDials.get(target.hostId);
        if (pending) return pending;
        if (disposed) return { ok: false, error: 'The Android platform was closed.' };
        const dial = hub.connect(target, standing, hostLabel).then(async (result) => {
          if (result.ok && result.connectionId) {
            if (disposed) { await hub.close(result.connectionId); return { ok: false, error: 'The Android platform was closed.' }; }
            hostConnections.set(target.hostId, result.connectionId);
            reconnectRequests.set(result.connectionId, { host: target.hostname, port: target.port,
              user: target.username, hostAlias: hostLabel,
              ...(target.gateway ? { gateway: { ...target.gateway } } : {}),
            });
            connectionHosts.set(result.connectionId, { name: hostLabel, hostname: target.hostname, port: target.port, user: target.username, hostId: target.hostId });
          }
          return result;
        });
        pendingDials.set(target.hostId, dial);
        try { return await dial; } finally { pendingDials.delete(target.hostId); }
      },
      // Android asks before trusting a first-contact key: the shared store
      // registers its prompt here and stops dialling with a standing
      // accept-always (the #2953 regression against the legacy screen).
      onTrustDecision: (decider) => hub.setTrustDecider(decider),
      exec,
      close: async (connectionId) => {
        await forwards!.close(connectionId);
        for (const [host, id] of hostConnections) if (id === connectionId) hostConnections.delete(host);
        connectionHosts.delete(connectionId);
        reconnectRequests.delete(connectionId);
        return hub.close(connectionId);
      },
      onState: (listener) => hub.onState(listener),
      // Its presence tells the shared store the controller owns recovery
      // (#2954): no store ladder, and Retry recovers the same logical id.
      reconnect: async (connectionId) => {
        const request = reconnectRequests.get(connectionId);
        if (!request || disposed) return false;
        try { return await hub.reconnect(connectionId, await resolveTarget(request)); }
        catch { return false; }
      },
    },

    hosts: {
      provenance: 'local',
      accountDirect: true,
      groupLabel: 'On this phone',
      sourceName: 'saved hosts',
      emptyHint: 'No hosts saved on this phone yet.',
      emptyAction: { label: 'Add a host', route: deps.addHostRoute },
    },

    shell: {
      open: () => hub.open(),
      attachSession: (payload) => hub.attachSession(payload),
      input: (shellId, data, sessionName, workspace) => hub.input(shellId, data, sessionName, workspace),
      resize: (shellId, cols, rows) => hub.resize(shellId, cols, rows),
      redraw: (shellId) => hub.redraw(shellId),
      // One PTY per controller, sized by the pane; no tmux geometry to probe.
      windowSize: async () => ({ kind: 'bare' as const }),
      close: (shellId) => hub.closeShell(shellId),
      onData: (handler) => hub.onData(handler),
      onExited: (handler) => hub.onExited(handler),
    },

    helper: {
      bootstrap: (connectionId) => runHostBootstrap((command) => exec(connectionId, command)),
      sessionsList: (connectionId) => hub.sessionsList(connectionId),
      sessionsProbe: (connectionId) => hub.sessionsProbe(connectionId),
      async sessionsCreate(connectionId, name, cwd) {
        const controller = hub.controllerOf(connectionId);
        if (!controller) throw new Error('The connection is no longer available.');
        const created = await controller.createSession(name, { cwd });
        if (!created.ok) throw new Error(created.message);
        return true;
      },
      // Core's usage source (#2937). Its exec goes through the controller,
      // which owns the transport generation; the controller has already
      // checked the request/generation echo the source re-checks here.
      usage: (connectionId) =>
        readHostUsage(
          {
            exec: async (options) => {
              const outcome = await hub.hostCommand(connectionId, options.command, options.timeoutMs);
              return { ...options, exitCode: outcome.exitCode, stdout: outcome.stdout, stderr: outcome.stderr, timedOut: outcome.timedOut ?? false };
            },
          },
          { connectionId, generationId: CONTROLLER_GENERATION },
        ),
      // Crash/OOM warnings ride HostCliCore's warnings verbs (stage S3).
      warnings: async () => [],
      async ackWarnings(connectionId, target) {
        const result = await exec(connectionId, pathAwareCommand(aplexerAckCommand(target)));
        if (result.exitCode === 0) return { ok: true, notFound: false, error: null };
        if (isAplexerAckNotFound(result.exitCode, result.stderr)) return { ok: false, notFound: true, error: null };
        return { ok: false, notFound: false, error: result.stderr.trim() || result.stdout.trim() || `a ack exited ${result.exitCode}` };
      },
    },

    projects: {
      async home(connectionId): Promise<HomeResult> {
        try { return { ok: true, home: await api.sftp.realPath(connectionId, '.'), error: null }; }
        catch (error) { return { ok: false, home: null, error: error instanceof Error ? error.message : String(error) }; }
      },
      async deriveName(connectionId, folder, customName) {
        const canonical = await api.sftp.realPath(connectionId, folder);
        const home = await api.projects.home(connectionId);
        return resolveSessionName(customName, canonical, home.home);
      },
      async createFolder(connectionId, request) {
        const name = normaliseProjectFolderName(request.name);
        if (!name) return { ok: false, path: null, error: 'Enter a single folder name (no slashes).' };
        if (/[\u0000-\u001f]/.test(name)) return { ok: false, path: null, error: 'A folder name cannot contain control characters or line breaks.' };
        try {
          const parent = await api.sftp.realPath(connectionId, request.parent);
          const target = childPath(parent, name);
          const made = await exec(connectionId, mkdirCommand(target));
          if (made.exitCode !== 0) return { ok: false, path: null, error: made.stderr.trim() || made.stdout.trim() || `mkdir exited ${made.exitCode}` };
          return { ok: true, path: await api.sftp.realPath(connectionId, target), error: null };
        } catch (error) { return { ok: false, path: null, error: error instanceof Error ? error.message : String(error) }; }
      },
      async reposList(connectionId, request = {}) {
        const scope = async (kind: 'local' | 'remote') => {
          try {
            const result = await exec(connectionId, pathAwareCommand(reposListCommand({ ...request, scope: kind })));
            return result.exitCode === 0 ? { state: 'ok' as const, repos: parseReposJson(result.stdout), error: null }
              : { ...classifyReposFailure(result.exitCode, result.stdout, result.stderr), repos: [] };
          } catch (error) { return { state: 'failed' as const, repos: [], error: String(error) }; }
        };
        const wanted = request.scope ?? 'both';
        const [local, remote] = await Promise.all([wanted === 'remote' ? null : scope('local'), wanted === 'local' ? null : scope('remote')]);
        return { ok: (!local || local.state === 'ok') && (!remote || remote.state === 'ok'),
          repos: mergeRepos(local?.repos ?? [], remote?.repos ?? []), local, remote };
      },
      async reposClone(connectionId, request) {
        const requestId = request.requestId ?? '';
        const notify = (progress: Omit<CloneProgress, 'requestId'>) => { for (const handler of cloneHandlers) handler({ requestId, ...progress }); };
        notify({ phase: 'started', repository: request.repository });
        try {
          const result = await exec(connectionId, pathAwareCommand(reposCloneCommand(request)));
          const path = result.exitCode === 0 ? firstNonEmptyLine(result.stdout) : null;
          if (path) {
            notify({ phase: 'finished', repository: request.repository, path });
            return { ok: true, path, alreadyExists: /already exists/i.test(`${result.stdout}\n${result.stderr}`), error: null };
          }
          const failure = result.exitCode === 0
            ? { state: 'failed' as const, error: 'The host printed no clone path.' }
            : classifyReposFailure(result.exitCode, result.stdout, result.stderr);
          notify({ phase: 'finished', repository: request.repository, error: failure.error });
          return { ok: false, path: null, alreadyExists: false, error: failure.error, state: failure.state };
        } catch (error) {
          const message = error instanceof Error ? error.message : String(error);
          notify({ phase: 'finished', repository: request.repository, error: message });
          return { ok: false, path: null, alreadyExists: false, error: message, state: 'failed' as const };
        }
      },
      async startSession(connectionId, request) {
        try {
          const folder = await api.sftp.realPath(connectionId, request.folder);
          const rows = await hub.sessionsList(connectionId);
          const existing = rows.find((row) => row.path === folder && !row.agentKind);
          if (existing && request.namePolicy !== 'unique') return { ok: true, sessionName: existing.name, folder, reused: true, via: 'helper', aplexerId: existing.aplexerId ?? null, error: null, code: null };
          const home = await api.projects.home(connectionId);
          const base = resolveSessionName(request.customName, folder, home.home);
          let name = base;
          if (request.namePolicy === 'unique') {
            name = await freeUniqueSessionName(connectionId, base, rows);
            if (!/^[A-Za-z0-9_-]+$/.test(name)) throw new Error('No session name is available.');
          }
          const controller = hub.controllerOf(connectionId);
          if (!controller) throw new Error('The connection is no longer available.');
          const created = await controller.createSession(name, { cwd: folder });
          if (!created.ok) return { ok: false, sessionName: null, folder, reused: false, via: null, aplexerId: null, error: created.message, code: controller.getSnapshot().uncertainMutation ? 'create-uncertain' : 'create-failed' };
          // The CLI answers `workspace:tag`; every listing row (and so every tab)
          // is named by the bare tag, so the optimistic row must be too or it
          // shows as a second tab beside the real one.
          const tag = created.value.name.slice(created.value.name.lastIndexOf(':') + 1);
          return { ok: true, sessionName: tag, folder, reused: !created.value.created, via: created.value.id ? 'aplexer' : 'helper', aplexerId: created.value.id, error: null, code: null };
        } catch (error) { return { ok: false, sessionName: null, folder: null, reused: false, via: null, aplexerId: null, error: String(error), code: 'create-failed' }; }
      },
      async renameSession(connectionId, from, to, ref) {
        const fail = (code: 'illegal-name' | 'name-taken' | 'rename-failed', error: string) => ({ ok: false, sessionName: null, error, code });
        const tag = sanitisePart(to);
        if (!tag || tag !== to) return fail('illegal-name', 'Use letters, digits, “-” and “_” only.');
        try {
          const rows = await hub.sessionsList(connectionId);
          if (from !== to && rows.some((row) => row.name === to)) return fail('name-taken', `A session named “${to}” already exists.`);
          const id = ref?.aplexerId || rows.find((row) => row.name === from)?.aplexerId;
          if (!id) return fail('rename-failed', 'That session is not running any more.');
          const result = await exec(connectionId, pathAwareCommand(aplexerRenameCommand(id, to)));
          if (result.exitCode !== 0) {
            return fail('rename-failed', isAplexerNotFound(result.exitCode, result.stderr) ? 'That session is not running any more.'
              : result.stderr.trim() || result.stdout.trim() || `a rename exited ${result.exitCode}`);
          }
          await hub.controllerOf(connectionId)?.refreshSessions();
          return { ok: true, sessionName: to, error: null, code: null };
        } catch (error) { return fail('rename-failed', error instanceof Error ? error.message : String(error)); }
      },
      async killSession(connectionId, name, ref) {
        const controller = hub.controllerOf(connectionId);
        if (!controller) return { ok: false, code: 'kill-failed', error: 'The connection is no longer available.', survivors: [] };
        // The shared core owns the host CLI and mutation reconciliation. Its
        // immutable selector remains correct if another client renamed a tab.
        const result = await controller.killSession(ref?.aplexerId || name);
        return result.ok
          ? { ok: true, code: null, error: null, survivors: [] }
          : { ok: false, code: 'kill-failed', error: result.message, survivors: [] };
      },
      onCloneProgress: (handler) => { cloneHandlers.add(handler); return () => { cloneHandlers.delete(handler); }; },
    },

    sftp: {
      ...files,
      async realPath(connectionId, path) {
        if (!path || /[\u0000\r\n]/.test(path)) throw new Error('Choose a valid remote folder.');
        const controller = hub.controllerOf(connectionId);
        const before = controller?.getSnapshot();
        if (!before?.connectionId || !before.generationId) throw new Error('Connect before opening a remote folder.');
        const resolved = await (deps.remoteDirectory ?? nativeRemoteDirectory)({ connectionId: before.connectionId, generationId: before.generationId }, path);
        const after = controller?.getSnapshot();
        if (after?.connectionId !== before.connectionId || after.generationId !== before.generationId) throw new Error('The connection changed while resolving the folder.');
        return resolved;
      },
      upload: unsupported('sftp.upload'),
      download: unsupported('sftp.download'),
      saveAs: unsupported('sftp.saveAs'),
      onProgress: () => () => undefined,
    },

    preview: {
      openHtml: unsupported('preview.openHtml'),
      openMarkdown: unsupported('preview.openMarkdown'),
      openSvg: unsupported('preview.openSvg'),
      release: () => undefined,
      onStats: () => () => undefined,
    },

    forwards: {
      ...forwards.api,
      startAuto: async (id, config) => { const result = await forwards!.api.startAuto(id, config); rememberForwardHost(id, true); return result; },
      stopAuto: async (id) => { const result = await forwards!.api.stopAuto(id); rememberForwardHost(id, false); return result; },
    },

    attachments: createAndroidAttachments(hub),

    agent: {
      async kinds(connectionId) {
        try {
          const result = await exec(connectionId, 'a engines --json');
          if (result.exitCode !== 0) return null;
          const rows: unknown = JSON.parse(result.stdout);
          if (!Array.isArray(rows)) return null;
          const names = rows.map((row): string => {
            if (!row || typeof row !== 'object' || Array.isArray(row)) throw new Error('Malformed engine catalog row');
            const engine = row as { name?: unknown; available?: unknown };
            const name = typeof engine.name === 'string' ? engine.name.trim() : '';
            if (!name || typeof engine.available !== 'boolean') throw new Error('Malformed engine catalog row');
            return engine.available && name !== 'shell' ? name : '';
          });
          return [...new Set(names.filter(Boolean))];
        } catch {
          // The UI keeps its static offline picker when an older or
          // unreachable host cannot provide aplexer's engine catalog.
          return null;
        }
      },
      binaries: async () => null,
      profiles: async () => [],
      envList: async () => [],
      envGet: async () => ({}),
      envSet: unsupported('agent.envSet'),
    },

    diag: {
      log(entry) {
        deps.log?.(entry);
      },
    },

    sync: deps.sync ?? {
      status: async () => ({ loggedIn: false, email: null, keychainAvailable: false }),
      login: unsupported('sync.login'),
      logout: async () => undefined,
      pull: unsupported('sync.pull'),
      push: unsupported('sync.push'),
      accountHosts: async () => null,
      applyHosts: unsupported('sync.applyHosts'),
    },

    win: {
      setTitle(title) {
        document.title = title;
      },
      openAccount: deps.openAccount ?? unsupported('win.openAccount'),
      openNewWindow: deps.openAddHost,
      setZoom: () => undefined,
      onZoomCommand: () => () => undefined,
    },

    app: {
      // Android's lifecycle drives the controllers' own grace/resume path
      // (bindLifecycle above). Feeding the shared store's resume probe too
      // would start a second reconnect decision on the same event (D28).
      onResumed: () => () => undefined,
      // The phone suspends in the background and holds live connections for
      // the user's grace window: Settings shows the grace controls (#3160).
      backgroundGrace: true,
      // No window zoom chords, OS-theme follow, Electron menu or hardware
      // chord table on a phone: Settings hides them (#3139).
      desktopChrome: false,
    },
  };

  // A fresh WebView creates one fresh platform. Enabled forwarding hosts
  // mount through exactly the same shared connection owner as picker dials.
  void Promise.resolve().then(resumeEnabledHosts).catch((error) => deps.log?.({ kind: 'forward-resume', message: String(error) }));

  return {
    api,
    hub,
    dispose() {
      disposed = true;
      unbindLifecycle();
      unbindNetwork();
      forwards?.dispose();
      for (const id of hostConnections.values()) void hub.close(id);
      hostConnections.clear();
      reconnectRequests.clear();
    },
  };
}
