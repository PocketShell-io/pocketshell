import { readFileSync } from 'node:fs';
import path from 'node:path';
import { describe, expect, it, vi } from 'vitest';
import type { ReleaseFetch } from '@pocketshell/core';
import {
  ANDROID_PREVIEW_RELEASES_API,
  createAndroidUpdateCapability,
  newestPreviewRelease,
  NO_CHANNEL_REASON,
  previewVersionRank,
} from '../../src/platform/androidUpdate';
import { updateChannelFor } from '../../src/platform/androidAppInfo';
import { bindUpdateRecheck, UPDATE_RECHECK_INTERVAL_MS } from '../../src/sharedApp/updateRecheck';
import { ConnectionController, type SshCapability } from '@pocketshell/core';
import { createAndroidPlatform } from '@/platform/android/androidApi';
import { AndroidHostStore } from '@/platform/android/hostStore';
import { createLocalTrustStore } from '@/platform/android/trustStore';
import { FakeNative, MemoryStorage } from './support/androidFakeNative';

const BASE = 'https://github.com/PocketShell-io/pocketshell/releases';

function previewRelease(tag: string, extra: Record<string, unknown> = {}) {
  const version = tag.replace(/^v/, '');
  return {
    tag_name: tag,
    prerelease: true,
    draft: false,
    html_url: `${BASE}/tag/${tag}`,
    published_at: '2026-12-01T10:00:00Z',
    assets: [
      { name: `pocketshell-${version}-preview.apk`, browser_download_url: `${BASE}/download/${tag}/pocketshell-${version}-preview.apk` },
      { name: `pocketshell-${version}-preview.apk.sha256`, browser_download_url: `${BASE}/download/${tag}/pocketshell-${version}-preview.apk.sha256` },
    ],
    ...extra,
  };
}

const stable = (tag: string) => ({
  tag_name: tag,
  prerelease: false,
  html_url: `${BASE}/tag/${tag}`,
  assets: [{ name: `pocketshell-${tag}-release.apk`, browser_download_url: `${BASE}/download/${tag}/pocketshell-${tag}-release.apk` }],
});

const listFetcher = (body: unknown, status = 200) => vi.fn(async () => ({ ok: status < 400, status, json: async () => body })) as unknown as ReleaseFetch & ReturnType<typeof vi.fn>;

const previewInstall = (versionName: string) => async () => ({ versionName, versionCode: 104, applicationId: 'com.pocketshell.app.preview' });

describe('Android GitHub APK update check', () => {
  it('maps each install to its release channel and gives test installs none', () => {
    expect(updateChannelFor('com.pocketshell.app')).toBe('debug');
    expect(updateChannelFor('com.pocketshell.app.release')).toBe('release');
    expect(updateChannelFor('com.pocketshell.app.preview')).toBe('preview');
    expect(updateChannelFor('com.pocketshell.app.i2861')).toBeNull();
    expect(updateChannelFor('')).toBeNull();
  });

  it('orders preview versions rc-aware and ranks a dev build as the rc it was built on', () => {
    expect(previewVersionRank('v0.6.0-rc2')).toEqual([0, 6, 0, 2]);
    expect(previewVersionRank('0.6.0-rc2-146-ga689a9f1c')).toEqual([0, 6, 0, 2]);
    expect(previewVersionRank('v0.6.0')![3]).toBeGreaterThan(1000);
    expect(previewVersionRank('feedback-assets-2')).toBeNull();
    expect(previewVersionRank('unknown')).toBeNull();
  });

  it('picks the newest non-draft release that carries a preview APK', () => {
    const body = [
      previewRelease('v0.6.0-rc4', { draft: true }),
      { tag_name: 'feedback-assets-2', assets: [] },
      stable('v0.5.6'),
      previewRelease('v0.6.0-rc2'),
      previewRelease('v0.6.0-rc3'),
      previewRelease('v0.6.0-rc1'),
    ];
    expect(newestPreviewRelease(body)?.release.tag_name).toBe('v0.6.0-rc3');
    expect(newestPreviewRelease({ message: 'Not Found' })).toBeNull();
  });

  it('offers a newer preview APK to a preview install, reading the list that includes pre-releases', async () => {
    const fetcher = listFetcher([stable('v0.5.6'), previewRelease('v0.6.0-rc3'), previewRelease('v0.6.0-rc2')]);
    const update = createAndroidUpdateCapability({ readAppInfo: previewInstall('0.6.0-rc2'), fetcher, openUrl: () => undefined });
    const result = await update.check();
    expect(fetcher).toHaveBeenCalledWith(ANDROID_PREVIEW_RELEASES_API, expect.anything());
    expect(result).toMatchObject({
      status: 'available',
      tagName: 'v0.6.0-rc3',
      currentVersion: '0.6.0-rc2',
      downloadUrl: `${BASE}/download/v0.6.0-rc3/pocketshell-0.6.0-rc3-preview.apk`,
      notesUrl: `${BASE}/tag/v0.6.0-rc3`,
    });
  });

  it('reads up to date when the preview install already has the newest rc, even as a later dev build', async () => {
    const fetcher = listFetcher([previewRelease('v0.6.0-rc2'), previewRelease('v0.6.0-rc1'), stable('v0.5.6')]);
    for (const version of ['0.6.0-rc2', '0.6.0-rc2-146-ga689a9f1c']) {
      const update = createAndroidUpdateCapability({ readAppInfo: previewInstall(version), fetcher });
      await expect(update.check()).resolves.toEqual({ status: 'up-to-date', currentVersion: version });
    }
  });

  it('keeps every preview-channel failure a visible reason, never a silent up to date', async () => {
    const check = (fetcher: ReleaseFetch, version = '0.6.0-rc2') =>
      createAndroidUpdateCapability({ readAppInfo: previewInstall(version), fetcher, timeoutMs: 5 }).check();
    await expect(check(listFetcher([], 403))).resolves.toMatchObject({ status: 'failed', reason: 'rate-limited, try again later' });
    await expect(check(listFetcher({ message: 'x' }))).resolves.toMatchObject({ status: 'failed', reason: 'unreadable release response' });
    await expect(check(listFetcher([stable('v0.5.6')]))).resolves.toMatchObject({ status: 'failed', reason: 'no preview release has an APK' });
    await expect(check(listFetcher([previewRelease('v0.6.0-rc3')]), 'unknown')).resolves.toMatchObject({ status: 'failed', reason: 'installed version is unknown' });
    const offline = vi.fn(async () => { throw new TypeError('Failed to fetch'); }) as unknown as ReleaseFetch;
    await expect(check(offline)).resolves.toMatchObject({ status: 'failed', reason: 'no network connection' });
    const untrusted = listFetcher([previewRelease('v0.6.0-rc3', {
      assets: [{ name: 'pocketshell-0.6.0-rc3-preview.apk', browser_download_url: 'https://evil.example/p.apk' }],
    })]);
    await expect(check(untrusted)).resolves.toMatchObject({ status: 'failed', reason: 'release v0.6.0-rc3 has no download for this platform' });
  });

  it('answers a per-worktree test install without touching the network', async () => {
    const fetcher = listFetcher([previewRelease('v0.6.0-rc3')]);
    const update = createAndroidUpdateCapability({
      readAppInfo: async () => ({ versionName: '0.6.0-rc2', versionCode: 1, applicationId: 'com.pocketshell.app.i3300' }),
      fetcher,
    });
    await expect(update.check()).resolves.toEqual({ status: 'failed', reason: NO_CHANNEL_REASON, currentVersion: '0.6.0-rc2' });
    expect(fetcher).not.toHaveBeenCalled();
  });

  it('re-checks on return to the foreground only once the last check is six hours old', async () => {
    let clock = 1_000;
    let listener: ((active: boolean) => void) | null = null;
    let checking = false;
    const check = vi.fn(async () => undefined);
    const unbind = bindUpdateRecheck({
      onActiveChange: (handler) => { listener = handler; return () => { listener = null; }; },
      check,
      isChecking: () => checking,
      now: () => clock,
    });
    listener!(true);
    expect(check).not.toHaveBeenCalled();
    clock += UPDATE_RECHECK_INTERVAL_MS;
    listener!(false);
    expect(check).not.toHaveBeenCalled();
    checking = true;
    listener!(true);
    expect(check).not.toHaveBeenCalled();
    checking = false;
    listener!(true);
    expect(check).toHaveBeenCalledTimes(1);
    listener!(true);
    expect(check).toHaveBeenCalledTimes(1);
    unbind();
    expect(listener).toBeNull();
  });

  it('hands the update capability to the shared app so its banner and Settings → Updates render on Android', () => {
    const platform = (update?: ReturnType<typeof createAndroidUpdateCapability>) => {
      const native = new FakeNative();
      const storage = new MemoryStorage();
      return createAndroidPlatform({
        createController: () => new ConnectionController({ capability: native.capability() as SshCapability, trustStore: createLocalTrustStore(storage) }),
        hosts: new AndroidHostStore({ storage, readLegacyHosts: async () => [] }),
        remoteDirectory: async () => '/home/orin',
        backgroundGraceMs: () => 60_000,
        addHostRoute: '/add',
        ...(update ? { update } : {}),
      });
    };
    const update = createAndroidUpdateCapability({ readAppInfo: previewInstall('0.6.0-rc2'), fetcher: listFetcher([]) });
    expect(platform(update).api.update).toBe(update);
    expect(platform().api.update).toBeUndefined();
  });

  it('docks the update banner at the bottom edge at every width so it never covers the header', () => {
    // CSS ?raw imports are empty under vitest's CSS handling; read the file itself.
    const css = readFileSync(path.resolve(process.cwd(), 'src/sharedApp/phone.css'), 'utf8');
    const start = css.indexOf('#app .update-strip {');
    const phoneQuery = css.indexOf('@media (max-width: 599px)', start);
    expect(start).toBeGreaterThan(-1);
    expect(phoneQuery).toBeGreaterThan(start);
    // The unconditional rule (outside any media query) moves core's top-centre strip to the bottom.
    const base = css.slice(start, phoneQuery);
    expect(base).toMatch(/top:\s*auto/);
    expect(base).toMatch(/bottom:\s*calc\(var\(--sp-3\)/);
    expect(css.slice(0, start).lastIndexOf('@media')).toBeLessThan(css.slice(0, start).lastIndexOf('}'));
  });

  it('keeps Download the one primary action and sizes the banner text with dakit tokens', () => {
    const css = readFileSync(path.resolve(process.cwd(), 'src/sharedApp/phone.css'), 'utf8');
    const start = css.indexOf('#app .update-strip {');
    const end = css.indexOf('@media (pointer: coarse)', start);
    const coarseEnd = css.indexOf('\n}\n', end);
    const banner = css.slice(start, coarseEnd);
    // Notes drops its outline at every width, so only Download reads as a button.
    expect(css.slice(start, css.indexOf('@media (max-width: 599px)', start))).toMatch(
      /#app \.update-strip \.btn\.ghost \{\s*border-color:\s*transparent;/,
    );
    // Type sizes come from tokens, never raw pixel literals.
    expect(banner).not.toMatch(/font-size:\s*\d+px/);
    expect(banner).toMatch(/\.message \{[^}]*font-size:\s*var\(--fs-300\)/);
    expect(css.slice(end, coarseEnd)).toMatch(/\.btn \{\s*font-size:\s*var\(--fs-300\)/);
  });
});
