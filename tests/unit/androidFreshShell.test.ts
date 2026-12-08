import { describe, it, expect, vi } from 'vitest';
import { ConnectionController, type SshCapability } from '@pocketshell/core';
import { createAndroidPlatform } from '@/platform/android/androidApi';
import { AndroidHostStore } from '@/platform/android/hostStore';
import { createLocalTrustStore } from '@/platform/android/trustStore';
import { FakeNative, MemoryStorage, HOST_KEY, sessionJson } from './support/androidFakeNative';
async function setup(home: string) {
  const native = new FakeNative(); native.sessions = [];
  const capability = native.capability(); const baseExec = capability.exec;
  capability.exec = async (options) => {
    if (options.command.includes('sessions create')) {
      native.execs.push(options.command);
      native.sessions = [sessionJson('home-orin', home)];
      return { ...options, exitCode: 0, stdout: JSON.stringify({ schema: 3, name: 'home-orin', id: 'home-orin-id', created: true }), stderr: '', timedOut: false };
    }
    return baseExec(options);
  };
  const storage = new MemoryStorage(); const hosts = new AndroidHostStore({ storage, readLegacyHosts: async () => [] });
  hosts.save({ name: 'fixture', hostname: 'host', port: 22, user: 'orin', keyHandleId: '00000000-0000-4000-8000-000000000001' });
  const trust = createLocalTrustStore(storage); await trust.record('orin@host:22', { kind: 'wire-key', ...HOST_KEY });
  const remoteDirectory = vi.fn(async () => home);
  const platform = createAndroidPlatform({ createController: () => new ConnectionController({ capability: capability as SshCapability, trustStore: trust }), hosts,
    remoteDirectory, backgroundGraceMs: () => 60_000, addHostRoute: '/add' });
  const connected = await platform.api.ssh.connect({ host: 'host', user: 'orin', hostAlias: 'fixture', port: 22 });
  if (!connected.ok || !connected.connectionId) throw new Error('fixture failed to connect');
  return { native, platform, remoteDirectory, id: connected.connectionId };
}
describe('Android fresh server terminal adapters', () => {
  it('creates an ordinary home shell from a canonical POSIX or Windows SFTP directory through the controller', async () => {
    for (const home of ['/home/orin', 'C:/Users/Orin']) {
      const f = await setup(home);
      expect(await f.platform.api.projects.home(f.id)).toEqual({ ok: true, home, error: null });
      const created = await f.platform.api.projects.startSession(f.id, { folder: home });
      expect(created).toMatchObject({ ok: true, sessionName: 'home-orin', folder: home, reused: false, aplexerId: 'home-orin-id' });
      expect(f.native.execs.some((command) => command.includes('sessions create --json') && command.includes(`--cwd '${home}'`))).toBe(true);
      expect(f.remoteDirectory).toHaveBeenCalledWith({ connectionId: expect.any(String), generationId: expect.any(String) }, home);
      f.platform.dispose();
    }
  });
  it('reuses an existing ordinary shell and never creates one after canonicalization fails', async () => {
    const f = await setup('/home/orin');
    f.native.sessions = [sessionJson('existing', '/home/orin')];
    expect(await f.platform.api.projects.startSession(f.id, { folder: '~' })).toMatchObject({ ok: true, sessionName: 'existing', reused: true });
    expect(f.native.execs.some((command) => command.includes('sessions create'))).toBe(false);
    f.remoteDirectory.mockRejectedValue(new Error('SFTP refused'));
    expect(await f.platform.api.projects.startSession(f.id, { folder: '/missing' })).toMatchObject({ ok: false, error: expect.stringContaining('SFTP refused') });
    expect(f.native.execs.some((command) => command.includes('sessions create'))).toBe(false);
    f.platform.dispose();
  });
  it('a unique create skips a name an aplexer session in the folder already uses (v0.6.0 "cannot create a new session")', async () => {
    const folder = '/home/u/git/bots-management';
    const native = new FakeNative();
    // The folder's default session is aplexer-backed: no tmux socket knows the
    // name, so the old tmux-only walk handed back the base and the
    // attach-or-create CLI returned that open session (`created: false`).
    native.sessions = [sessionJson('git-bots-management', folder)];
    const capability = native.capability(); const baseExec = capability.exec;
    const created: string[] = [];
    capability.exec = async (options) => {
      if (options.command.includes('sessions create')) {
        native.execs.push(options.command);
        const name = options.command.match(/ -- '([^']+)'$/)?.[1] ?? '';
        created.push(name);
        const taken = native.sessions.some((row) => row.tag === name);
        if (!taken) native.sessions = [...native.sessions, sessionJson(name, folder)];
        return { ...options, exitCode: 0, stdout: JSON.stringify({ schema: 3, name: `bots-management:${name}`, id: `${name}-id`, created: !taken }), stderr: '', timedOut: false };
      }
      return baseExec(options);
    };
    const storage = new MemoryStorage(); const hosts = new AndroidHostStore({ storage, readLegacyHosts: async () => [] });
    hosts.save({ name: 'fixture', hostname: 'host', port: 22, user: 'orin', keyHandleId: '00000000-0000-4000-8000-000000000001' });
    const trust = createLocalTrustStore(storage); await trust.record('orin@host:22', { kind: 'wire-key', ...HOST_KEY });
    const platform = createAndroidPlatform({ createController: () => new ConnectionController({ capability: capability as SshCapability, trustStore: trust }), hosts,
      remoteDirectory: vi.fn(async (_ref, path: string) => (path === '.' ? '/home/u' : path)), backgroundGraceMs: () => 60_000, addHostRoute: '/add' });
    const connected = await platform.api.ssh.connect({ host: 'host', user: 'orin', hostAlias: 'fixture', port: 22 });
    if (!connected.ok || !connected.connectionId) throw new Error('fixture failed to connect');

    const result = await platform.api.projects.startSession(connected.connectionId, { folder, namePolicy: 'unique' });
    expect(result).toMatchObject({ ok: true, sessionName: 'git-bots-management-2', reused: false, aplexerId: 'git-bots-management-2-id' });
    expect(created).toEqual(['git-bots-management-2']);
    // The listed base is skipped without a probe; only the candidate is asked of tmux.
    expect(native.execs.filter((command) => command.includes('__ps_taken')).length).toBe(1);
    platform.dispose();
  });
});
