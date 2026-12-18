import { afterEach, describe, expect, it } from 'vitest';
import {
  ConnectionController,
  type ConnectionSnapshot,
  type SshCapability,
  type SshHostTarget,
} from '@pocketshell/core';
import { AndroidConnectionHub, waitingForSignIn } from '@/platform/android/connectionHub';
import { createLocalTrustStore } from '@/platform/android/trustStore';
import { ANDROID_RECONNECT_LADDER_MS, ANDROID_RECONNECT_PATIENCE_MS, androidControllerOptions } from '@/session/reconnectLadder';
import { withSignInRecovery } from '@/session/signInRecovery';
import { FakeNative, HOST_KEY, MemoryStorage, settle, target } from './support/androidFakeNative';

const REFUSED = { code: 'SSH_IO', message: 'Connection refused' };

/**
 * A native whose dials fail on the test's terms. `fail` sees the dial's
 * number (the first is the user's own connect) and answers the error to
 * throw, or null to let the dial through.
 */
function nativeWithDials(
  fail: (dial: number) => { code: string; message: string } | null,
  { gateway = false }: { gateway?: boolean } = {},
) {
  const native = new FakeNative();
  const base = native.capability();
  let dials = 0;
  const capability: SshCapability = Object.create(base);
  if (gateway) {
    // What the platform boundary reads (#3086), and the receipt a gateway dial must return.
    (capability as unknown as { gatewayTransport?: boolean }).gatewayTransport = true;
  }
  capability.connect = async (options) => {
    dials += 1;
    const failure = fail(dials);
    if (failure) throw Object.assign(new Error(failure.message), { code: failure.code });
    const connected = await base.connect(options);
    return gateway ? { ...connected, gatewayHostKeyVerified: true } : connected;
  };
  return { native, capability, dials: () => dials };
}

/** One controller over `capability`: the Android platform's, or core's own default ladder. */
function controller(capability: SshCapability, androidLadder: boolean) {
  const trustStore = createLocalTrustStore(new MemoryStorage());
  void trustStore.record(target.hostId, { kind: 'wire-key', ...HOST_KEY });
  let ids = 0;
  const shared = { capability, trustStore, createId: () => `l-${++ids}`, delay: async () => undefined };
  return androidLadder
    ? new ConnectionController({ ...androidControllerOptions({ capability, trustStore }), ...shared })
    : new ConnectionController(shared);
}

const open: Array<{ hub: AndroidConnectionHub; id: string }> = [];
afterEach(async () => {
  await Promise.all(open.splice(0).map(({ hub, id }) => hub.close(id)));
});

describe('Android reconnect ladder and sign-in revival (#3160, #3199)', () => {
  it('is the 0.4.x ladder: eight rungs and 98 s of patience', () => {
    expect(ANDROID_RECONNECT_LADDER_MS).toEqual([0, 1_000, 2_000, 5_000, 10_000, 20_000, 30_000, 30_000]);
    expect(ANDROID_RECONNECT_PATIENCE_MS).toBe(98_000);
    expect(ANDROID_RECONNECT_LADDER_MS).toHaveLength(8);
    expect(ANDROID_RECONNECT_LADDER_MS[0]).toBe(0);
  });

  it('hands every Android controller the rungs and nothing else', () => {
    const capability = {} as SshCapability;
    const trustStore = createLocalTrustStore(new MemoryStorage());
    expect(androidControllerOptions({ capability, trustStore })).toEqual({
      capability,
      trustStore,
      retryDelaysMs: ANDROID_RECONNECT_LADDER_MS,
    });
  });

  it('keeps redialling through a six-dial outage where the default ladder gave up', async () => {
    // Dials 2–7 fail the way an unreachable host does; the eighth lands.
    const android = nativeWithDials((dial) => (dial > 1 && dial <= 7 ? REFUSED : null));
    const androidId = await connectedId(android.capability, true);
    const androidHub = open.at(-1)!.hub;
    android.native.dropTransport();
    // No terminal is attached here, so the recovered transport rests on `connected`.
    await settle(() => ['connected', 'live'].includes(androidHub.controllerOf(androidId)!.getSnapshot().phase));
    const snapshot = androidHub.controllerOf(androidId)!.getSnapshot();
    expect(snapshot.phase).toBe('connected');
    expect(snapshot.error).toBeNull();
    expect(android.dials()).toBe(8);

    // The same outage under core's default: five attempts, then the banner.
    const plain = nativeWithDials((dial) => (dial > 1 && dial <= 7 ? REFUSED : null));
    const plainId = await connectedId(plain.capability, false);
    const plainHub = open.at(-1)!.hub;
    plain.native.dropTransport();
    await settle(() => plainHub.controllerOf(plainId)!.getSnapshot().phase === 'lost');
    expect(plainHub.controllerOf(plainId)!.getSnapshot().error).toMatch(/^Could not reconnect to fixture after 5 attempts\.$/);
    expect(plain.dials()).toBe(6);
  });

  it('still stops after one dial when redialling cannot help', async () => {
    // A refused login: core breaks the ladder, and the banner says why.
    let refused = false;
    const auth = nativeWithDials(() => (refused ? { code: 'AUTH_FAILED', message: 'Authentication failed' } : null));
    const id = await connectedId(auth.capability, true);
    const hub = open.at(-1)!.hub;
    refused = true;
    auth.native.dropTransport();
    await settle(() => hub.controllerOf(id)!.getSnapshot().phase === 'lost');
    expect(hub.controllerOf(id)!.getSnapshot().error).toMatch(/^Could not reconnect to fixture after 1 attempt\. Authentication failed\.$/);
    expect(auth.dials()).toBe(2);
  });

  it('gives up honestly after the eighth dial, not forever', async () => {
    const always = nativeWithDials((dial) => (dial > 1 ? REFUSED : null));
    const id = await connectedId(always.capability, true);
    const hub = open.at(-1)!.hub;
    always.native.dropTransport();
    await settle(() => hub.controllerOf(id)!.getSnapshot().phase === 'lost');
    expect(hub.controllerOf(id)!.getSnapshot().error).toMatch(/^Could not reconnect to fixture after 8 attempts\.$/);
    expect(always.dials()).toBe(9);
  });

  const GATEWAY = { serverUrl: 'wss://gateway.example', deviceId: 'dev-1' };
  const gatewayTarget = {
    ...target,
    hostId: 'gateway:wss://gateway.example/dev-1/u',
    hostname: 'gw-host',
    gateway: GATEWAY,
  } as unknown as SshHostTarget;

  function lostWith(kind: 'sign_in_required' | 'account_changed' | undefined, terminals: number): ConnectionSnapshot {
    return {
      phase: 'lost',
      trustDecision: null,
      error: 'Could not reconnect to gw-host after 1 attempt.',
      gatewayFailure: kind ? { code: 'NOT_SIGNED_IN', closeCode: null, kind, retryable: false, userMessage: 'Sign in' } : null,
      terminals: Array.from({ length: terminals }, () => ({})),
    } as unknown as ConnectionSnapshot;
  }

  it('names exactly the connections that stopped for want of a sign-in, terminals or not', () => {
    expect(waitingForSignIn(lostWith('sign_in_required', 1))).toBe(true);
    expect(waitingForSignIn(lostWith('sign_in_required', 2))).toBe(true);
    // The user leaves the workspace to sign in, which detaches its terminal.
    expect(waitingForSignIn(lostWith('sign_in_required', 0))).toBe(true);
    expect(waitingForSignIn(lostWith('account_changed', 1))).toBe(false);
    expect(waitingForSignIn(lostWith(undefined, 1))).toBe(false);
    const connected = { ...lostWith('sign_in_required', 1), phase: 'connected' } as ConnectionSnapshot;
    expect(waitingForSignIn(connected)).toBe(false);
  });

  it('a gateway reconnect the sign-in refused is stranded, and reconnects once the sign-in is back', async () => {
    let signedOut = false;
    const native = nativeWithDials(() => (signedOut
      ? { code: 'NOT_SIGNED_IN', message: "You're signed out. Sign in to sync your servers." }
      : null), { gateway: true });
    const connectionId = await connectedId(native.capability, true, gatewayTarget);
    const hub = open.at(-1)!.hub;
    await hub.attachSession({ connectionId: connectionId!, sessionName: 'main', aplexerId: 'main-id' });
    expect(hub.waitingForSignIn()).toEqual([]);

    signedOut = true;
    native.native.dropTransport();
    await settle(() => hub.controllerOf(connectionId!)!.getSnapshot().phase === 'lost');
    const snapshot = hub.controllerOf(connectionId!)!.getSnapshot();
    expect(snapshot.gatewayFailure?.kind).toBe('sign_in_required');
    expect(snapshot.error).toMatch(/^Could not reconnect to gw-host after 1 attempt\. Sign in to your PocketShell account/);
    expect(hub.waitingForSignIn()).toEqual([connectionId]);

    signedOut = false;
    expect(await hub.controllerOf(connectionId!)!.reconnect()).toMatchObject({ ok: true });
    await settle(() => hub.controllerOf(connectionId!)!.getSnapshot().phase === 'live');
    expect(hub.waitingForSignIn()).toEqual([]);
  });

  it('a stranded connection the user left behind, its terminal detached, still waits for the sign-in', async () => {
    let signedOut = false;
    const native = nativeWithDials(() => (signedOut
      ? { code: 'NOT_SIGNED_IN', message: "You're signed out. Sign in to sync your servers." }
      : null), { gateway: true });
    const connectionId = await connectedId(native.capability, true, gatewayTarget);
    const hub = open.at(-1)!.hub;
    const { shellId } = await hub.attachSession({ connectionId: connectionId!, sessionName: 'main', aplexerId: 'main-id' });

    signedOut = true;
    native.native.dropTransport();
    await settle(() => hub.controllerOf(connectionId!)!.getSnapshot().phase === 'lost');
    // On a phone the only way to sign in leaves the workspace: the pane lets go of its shell.
    expect(await hub.closeShell(shellId)).toBe(true);
    expect(hub.controllerOf(connectionId!)!.getSnapshot().terminals).toHaveLength(0);
    expect(hub.waitingForSignIn(), 'still the connection a sign-in must bring back').toEqual([connectionId]);
  });

  it('a sign-in hands every stranded connection to the platform, once the sign-in succeeded', async () => {
    const calls: string[] = [];
    const handed: string[][] = [];
    const login = withSignInRecovery({
      login: async () => {
        calls.push('login');
        return 'me@example.com';
      },
      stranded: () => {
        calls.push('stranded');
        return ['a', 'b'];
      },
      reviveWhenReady: (connectionIds) => {
        calls.push('revive when the account is ready');
        handed.push(connectionIds);
      },
    });
    expect(await login()).toBe('me@example.com');
    expect(calls, 'nothing is dialled by the sign-in itself: the account entry prepares the vault first')
      .toEqual(['login', 'stranded', 'revive when the account is ready']);
    expect(handed).toEqual([['a', 'b']]);
    expect(await withSignInRecovery({ login: async () => 'me@example.com', stranded: () => [], reviveWhenReady: (ids) => { handed.push(ids); } })())
      .toBe('me@example.com');
    expect(handed, 'nothing stranded, nothing to hand over').toEqual([['a', 'b']]);
  });

  it('a cancelled or failed sign-in revives nothing', async () => {
    const calls: string[] = [];
    const cancelled = withSignInRecovery({
      login: async () => null,
      stranded: () => {
        calls.push('stranded');
        return ['a'];
      },
      reviveWhenReady: (ids) => {
        calls.push(`revive when the account is ready ${ids}`);
      },
    });
    expect(await cancelled()).toBeNull();
    const failed = withSignInRecovery({
      login: async () => {
        throw new Error('Google sign-in is not available');
      },
      stranded: () => {
        calls.push('stranded');
        return ['a'];
      },
      reviveWhenReady: (ids) => {
        calls.push(`revive when the account is ready ${ids}`);
      },
    });
    await expect(failed()).rejects.toThrow('Google sign-in is not available');
    expect(calls).toEqual([]);
  });
});

/** A hub over `capability` that connects to the fixture host once; closed after the test. */
async function connectedId(capability: SshCapability, androidLadder: boolean, host: SshHostTarget = target): Promise<string> {
  const hub = new AndroidConnectionHub({ createController: () => controller(capability, androidLadder) });
  const result = await hub.connect(host);
  expect(result, 'the fixture host connects').toMatchObject({ ok: true });
  open.push({ hub, id: result.connectionId! });
  return result.connectionId!;
}
