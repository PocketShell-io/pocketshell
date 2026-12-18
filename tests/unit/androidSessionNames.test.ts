import { describe, it, expect } from 'vitest';
import { ConnectionController, type SshCapability, type SshExecOptions, type SshExecResult } from '@pocketshell/core';
import { createAndroidPlatform } from '@/platform/android/androidApi';
import { AndroidHostStore } from '@/platform/android/hostStore';
import { createLocalTrustStore } from '@/platform/android/trustStore';
import { FakeNative, MemoryStorage, HOST_KEY } from './support/androidFakeNative';

const HOME = '/home/u';
const FOLDER = `${HOME}/git/bots-management`;
const OTHER = `${HOME}/git/other`;
const BASE = 'git-bots-management';

/** One aplexer listing row the way the CLI prints it: `<workspace-basename>:<tag>`. */
function aplexerRow(tag: string, workspace: string = FOLDER) {
  const base = workspace.slice(workspace.lastIndexOf('/') + 1);
  return { name: `${base}:${tag}`, id: `${base}-${tag}-id`, workspace, tag, attached: false, created_epoch: 100 };
}

/** The aplexer address of the folder's `git-bots-management` row, as the tab bar passes it. */
const openRow = () => ({ backend: 'aplexer' as const, workspace: FOLDER, aplexerId: `bots-management-${BASE}-id` });

/**
 * A quoted session name inside a command, whether it reaches the host bare
 * (`'name'`) or inside `pathAwareCommand`'s outer quotes (`'\''name'\''`).
 */
const QUOTED = String.raw`(?:'\\''|')([A-Za-z0-9_-]+)(?:'\\''|')`;

interface Host {
  native: FakeNative;
  platform: ReturnType<typeof createAndroidPlatform>;
  id: string;
  /** Every name handed to `sessions create`, in order. */
  created: string[];
  /** Every name the free-name walk asked tmux about, in order. */
  probed: string[];
}

/**
 * A host that behaves like the real one on the commands a create runs:
 * `pocketshell sessions create` is attach-or-create (a live record with that
 * tag in that workspace comes back with `created: false`), tmux on every
 * socket knows only `tmuxHolds`, and `a rename` retags the record.
 */
async function setup(
  rows: ReturnType<typeof aplexerRow>[] = [],
  tmuxHolds: string[] = [],
  options: { probeExit?: number } = {},
): Promise<Host> {
  const native = new FakeNative();
  native.sessions = [...rows];
  const capability = native.capability(); const baseExec = capability.exec;
  const created: string[] = [];
  const probed: string[] = [];
  capability.exec = async (request: SshExecOptions): Promise<SshExecResult> => {
    const command = request.command;
    const answer = (exitCode: number, stdout: string, stderr = ''): SshExecResult =>
      ({ ...request, exitCode, stdout, stderr, timedOut: false });
    const create = command.match(new RegExp(`sessions create --json --cwd .*? -- ${QUOTED}`));
    if (create) {
      native.execs.push(command);
      const name = create[1]!;
      created.push(name);
      const open = native.sessions.find((row) => row.workspace === FOLDER && row.tag === name);
      if (open) return answer(0, JSON.stringify({ schema: 3, name: open.name, id: open.id, created: false }));
      const row = aplexerRow(name);
      native.sessions = [...native.sessions, row];
      return answer(0, JSON.stringify({ schema: 3, name: row.name, id: row.id, created: true }));
    }
    // The per-candidate probe: exit 0 says tmux holds the name, 1 says it is free.
    const probe = command.match(new RegExp(`__ps_taken ${QUOTED}`));
    if (probe) {
      native.execs.push(command);
      probed.push(probe[1]!);
      if (options.probeExit !== undefined) return answer(options.probeExit, '', 'sh: tmux: command not found');
      return answer(tmuxHolds.includes(probe[1]!) ? 0 : 1, '');
    }
    // The old one-exec walk (`freeSessionNameCommand`), modelled so a run on
    // the base code asks only tmux, the way the phone did.
    const walk = command.match(new RegExp(`__ps_n=${QUOTED}`));
    if (walk) {
      native.execs.push(command);
      let name = walk[1]!;
      for (let suffix = 2; suffix <= 201 && tmuxHolds.includes(name); suffix += 1) name = `${walk[1]}-${suffix}`;
      return answer(0, `${name}\n`);
    }
    const rename = command.match(new RegExp(`a rename ${QUOTED} --tag ${QUOTED}`));
    if (rename) {
      native.execs.push(command);
      const id = rename[1]!;
      const tag = rename[2]!;
      const target = native.sessions.find((row) => row.id === id);
      const renamed = target ? { ...target, tag, name: `${target.name.slice(0, target.name.lastIndexOf(':') + 1)}${tag}` } : null;
      if (renamed) native.sessions = native.sessions.map((row) => (row.id === id ? renamed : row));
      return answer(renamed ? 0 : 1, renamed ? `${renamed.name}\n` : '');
    }
    return baseExec(request);
  };
  const storage = new MemoryStorage(); const hosts = new AndroidHostStore({ storage, readLegacyHosts: async () => [] });
  hosts.save({ name: 'fixture', hostname: 'host', port: 22, user: 'orin', keyHandleId: '00000000-0000-4000-8000-000000000001' });
  const trust = createLocalTrustStore(storage); await trust.record('orin@host:22', { kind: 'wire-key', ...HOST_KEY });
  const platform = createAndroidPlatform({ createController: () => new ConnectionController({ capability: capability as SshCapability, trustStore: trust }), hosts,
    remoteDirectory: async (_ref, path: string) => (path === '.' ? HOME : path), backgroundGraceMs: () => 60_000, addHostRoute: '/add' });
  const connected = await platform.api.ssh.connect({ host: 'host', user: 'orin', hostAlias: 'fixture', port: 22 });
  if (!connected.ok || !connected.connectionId) throw new Error('fixture failed to connect');
  return { native, platform, id: connected.connectionId, created, probed };
}

describe('Android session names', () => {
  it('moves a unique create past the name the folder’s open aplexer session holds', async () => {
    // The phone report: the folder's default session is aplexer-backed, so tmux
    // called `git-bots-management` free and the attach-or-create CLI handed
    // back that open session (`created: false`) instead of a new one.
    const f = await setup([aplexerRow(BASE)]);
    const result = await f.platform.api.projects.startSession(f.id, { folder: FOLDER, namePolicy: 'unique' });
    // Named by its tag, the way every listing row is, so the optimistic row is
    // the row the next listing confirms.
    expect(result).toMatchObject({ ok: true, sessionName: `${BASE}-2`, folder: FOLDER, reused: false, via: 'aplexer', aplexerId: `bots-management-${BASE}-2-id` });
    expect(f.created).toEqual([`${BASE}-2`]);
    // The listed base is skipped without a round trip; only the candidate is asked of tmux.
    expect(f.probed).toEqual([`${BASE}-2`]);
    f.platform.dispose();
  });

  it('walks on through every listed suffix to the first free one', async () => {
    const f = await setup([aplexerRow(BASE), aplexerRow(`${BASE}-2`), aplexerRow(`${BASE}-3`)]);
    const result = await f.platform.api.projects.startSession(f.id, { folder: FOLDER, namePolicy: 'unique' });
    expect(result).toMatchObject({ ok: true, sessionName: `${BASE}-4`, reused: false });
    expect(f.probed).toEqual([`${BASE}-4`]);
    f.platform.dispose();
  });

  it('frees a renamed name at once: rename git-bots-management, then create in the same folder', async () => {
    const f = await setup([aplexerRow(BASE)]);
    const renamed = await f.platform.api.projects.renameSession(f.id, BASE, `${BASE}-old`, openRow());
    expect(renamed).toMatchObject({ ok: true, sessionName: `${BASE}-old`, error: null, code: null });
    const result = await f.platform.api.projects.startSession(f.id, { folder: FOLDER, namePolicy: 'unique' });
    expect(result).toMatchObject({ ok: true, sessionName: BASE, folder: FOLDER, reused: false, aplexerId: `bots-management-${BASE}-id` });
    expect(f.created).toEqual([BASE]);
    expect(f.native.sessions.map((row) => row.tag).sort()).toEqual([BASE, `${BASE}-old`]);
    f.platform.dispose();
  });

  it('walks a custom name that is already taken in the folder to -2', async () => {
    const f = await setup([aplexerRow('faq')]);
    const result = await f.platform.api.projects.startSession(f.id, { folder: FOLDER, customName: 'faq', namePolicy: 'unique' });
    expect(result).toMatchObject({ ok: true, sessionName: 'faq-2', reused: false });
    expect(f.created).toEqual(['faq-2']);
    f.platform.dispose();
  });

  it('still skips a name only tmux holds, on any socket', async () => {
    const f = await setup([], [BASE]);
    const result = await f.platform.api.projects.startSession(f.id, { folder: FOLDER, namePolicy: 'unique' });
    expect(result).toMatchObject({ ok: true, sessionName: `${BASE}-2`, reused: false });
    expect(f.probed).toEqual([BASE, `${BASE}-2`]);
    f.platform.dispose();
  });

  it('leaves the folder-derived name alone when only another folder holds that tag', async () => {
    // An aplexer tag is namespaced per workspace: `git-bots-management` under
    // `other/` is not the pair this create would land on.
    const f = await setup([aplexerRow(BASE, OTHER)]);
    const result = await f.platform.api.projects.startSession(f.id, { folder: FOLDER, namePolicy: 'unique' });
    expect(result).toMatchObject({ ok: true, sessionName: BASE, reused: false });
    expect(f.created).toEqual([BASE]);
    f.platform.dispose();
  });

  it('refuses with a sentence when every candidate is taken, and creates nothing', async () => {
    const f = await setup([aplexerRow(BASE), ...Array.from({ length: 199 }, (_, index) => aplexerRow(`${BASE}-${index + 2}`))]);
    const result = await f.platform.api.projects.startSession(f.id, { folder: FOLDER, namePolicy: 'unique' });
    expect(result).toMatchObject({ ok: false, sessionName: null, reused: false });
    expect(result.ok ? '' : result.error).toContain('No session name is available');
    expect(f.created).toEqual([]);
    f.platform.dispose();
  });

  it('refuses rather than guesses when the host cannot answer the free-name probe', async () => {
    const f = await setup([], [], { probeExit: 127 });
    const result = await f.platform.api.projects.startSession(f.id, { folder: FOLDER, namePolicy: 'unique' });
    expect(result).toMatchObject({ ok: false, sessionName: null });
    expect(result.ok ? '' : result.error).not.toBe('');
    expect(f.created).toEqual([]);
    f.platform.dispose();
  });

  it('still hands back the folder’s open session for a non-unique create', async () => {
    const f = await setup([aplexerRow(BASE)]);
    const result = await f.platform.api.projects.startSession(f.id, { folder: FOLDER });
    expect(result).toMatchObject({ ok: true, sessionName: BASE, folder: FOLDER, reused: true, aplexerId: `bots-management-${BASE}-id` });
    expect(f.created).toEqual([]);
    f.platform.dispose();
  });
});
