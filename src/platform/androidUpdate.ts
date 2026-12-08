import {
  checkLatestRelease,
  isTrustedReleaseUrl,
  parseLatestRelease,
  pickAndroidApkAsset,
  RELEASE_CHECK_TIMEOUT_MS,
  releaseHttpFailureReason,
  type ReleaseFetch,
  type UpdateCheckResult,
} from '@pocketshell/core';
import {
  openExternalUrl,
  readInstalledAppInfo,
  updateChannelFor,
  type InstalledAppInfo,
  type UpdateChannel,
} from './androidAppInfo';

/** The shared app's `api.update` seam (pocketshell-core packages/ui `app/api.ts`). */
export interface UpdateCapability {
  check(): Promise<UpdateCheckResult>;
  open(url: string): Promise<void>;
}

export interface AndroidUpdateDependencies {
  readAppInfo?: () => Promise<InstalledAppInfo>;
  fetcher?: ReleaseFetch;
  openUrl?: (url: string) => void;
  /** Stable channel: the `releases/latest` URL. */
  endpoint?: string;
  /** Preview channel: the release list URL (pre-releases included). */
  previewEndpoint?: string;
  timeoutMs?: number;
}

/**
 * The preview channel's feed. `releases/latest` never returns a pre-release,
 * so a `0.6.0-rcN` preview install reading it would always be told it is
 * "up to date" against the older stable release. The list includes them.
 */
export const ANDROID_PREVIEW_RELEASES_API = 'https://api.github.com/repos/PocketShell-io/pocketshell/releases?per_page=30';

/** Reason shown for a per-worktree test install, which follows no release channel. */
export const NO_CHANNEL_REASON = 'this test build does not follow a release channel';

type PreviewRank = readonly [number, number, number, number];

const PREVIEW_VERSION = /^[vV]?(\d+)\.(\d+)\.(\d+)(?:-rc\.?(\d+))?(?:-\d+-g[0-9a-f]+)?$/;

/**
 * Order preview versions: `0.6.0-rc1` < `0.6.0-rc2` < `0.6.0`. A dev build's
 * `git describe` tail (`0.6.0-rc2-146-gabc1234`) ranks as the rc it was built
 * on, so it is offered the next rc, never the one it already contains.
 */
export function previewVersionRank(raw: string): PreviewRank | null {
  const match = PREVIEW_VERSION.exec(raw.trim());
  if (!match) return null;
  const rc = match[4] === undefined ? Number.MAX_SAFE_INTEGER : Number(match[4]);
  const rank = [Number(match[1]), Number(match[2]), Number(match[3]), rc] as const;
  return rank.every(Number.isSafeInteger) ? rank : null;
}

function compareRank(a: PreviewRank, b: PreviewRank): number {
  for (let i = 0; i < a.length; i += 1) {
    if (a[i] !== b[i]) return a[i]! - b[i]!;
  }
  return 0;
}

/** The preview package's APK: `pocketshell-<version>-preview.apk`. */
export function pickPreviewApkAsset(assets: readonly { name: string; downloadUrl: string }[]): string | null {
  for (const asset of assets) {
    const name = asset.name.toLowerCase();
    if (name.startsWith('pocketshell') && name.endsWith('-preview.apk') && asset.downloadUrl) return asset.downloadUrl;
  }
  return null;
}

function previewAssets(release: Record<string, unknown>): { name: string; downloadUrl: string }[] {
  return (Array.isArray(release.assets) ? release.assets : []).flatMap((asset: unknown) => {
    if (typeof asset !== 'object' || asset === null) return [];
    const record = asset as Record<string, unknown>;
    return typeof record.name === 'string' && typeof record.browser_download_url === 'string'
      ? [{ name: record.name, downloadUrl: record.browser_download_url }]
      : [];
  });
}

/**
 * Pick the newest preview release from a GitHub release list: not a draft,
 * a readable version tag, and carrying a preview APK. Never throws.
 */
export function newestPreviewRelease(body: unknown): { release: Record<string, unknown>; rank: PreviewRank } | null {
  if (!Array.isArray(body)) return null;
  let best: { release: Record<string, unknown>; rank: PreviewRank } | null = null;
  for (const entry of body) {
    if (typeof entry !== 'object' || entry === null) continue;
    const release = entry as Record<string, unknown>;
    if (release.draft === true || typeof release.tag_name !== 'string') continue;
    const rank = previewVersionRank(release.tag_name);
    if (!rank || !pickPreviewApkAsset(previewAssets(release))) continue;
    if (!best || compareRank(rank, best.rank) > 0) best = { release, rank };
  }
  return best;
}

/** One preview-channel poll. Every failure mode is a `failed` answer with a reason, like core's stable check. */
export async function checkPreviewRelease(input: {
  currentVersion: string;
  fetcher: ReleaseFetch;
  endpoint?: string;
  timeoutMs?: number;
}): Promise<UpdateCheckResult> {
  const { currentVersion, fetcher } = input;
  const installed = previewVersionRank(currentVersion);
  if (!installed) return { status: 'failed', reason: 'installed version is unknown', currentVersion };
  const controller = typeof AbortController === 'undefined' ? null : new AbortController();
  const timer = controller ? setTimeout(() => controller.abort(), input.timeoutMs ?? RELEASE_CHECK_TIMEOUT_MS) : null;
  try {
    const response = await fetcher(input.endpoint ?? ANDROID_PREVIEW_RELEASES_API, {
      headers: { Accept: 'application/vnd.github+json' },
      ...(controller ? { signal: controller.signal } : {}),
    });
    if (!response.ok) return { status: 'failed', reason: releaseHttpFailureReason(response.status), currentVersion };
    let body: unknown;
    try {
      body = await response.json();
    } catch {
      return { status: 'failed', reason: 'unreadable release response', currentVersion };
    }
    if (!Array.isArray(body)) return { status: 'failed', reason: 'unreadable release response', currentVersion };
    const newest = newestPreviewRelease(body);
    if (!newest) return { status: 'failed', reason: 'no preview release has an APK', currentVersion };
    if (compareRank(newest.rank, installed) <= 0) return { status: 'up-to-date', currentVersion };
    // Newness is decided above (rc-aware); core still vets the release page
    // and download URL exactly as it does for the stable channel.
    const vetted = parseLatestRelease(newest.release, '0.0.0', pickPreviewApkAsset);
    return { ...vetted, currentVersion };
  } catch (error) {
    const aborted = error instanceof Error && error.name === 'AbortError';
    return { status: 'failed', reason: aborted ? 'timed out' : 'no network connection', currentVersion };
  } finally {
    if (timer) clearTimeout(timer);
  }
}

function checkChannel(channel: UpdateChannel, info: InstalledAppInfo, deps: AndroidUpdateDependencies, fetcher: ReleaseFetch) {
  if (channel === 'preview') {
    return checkPreviewRelease({
      currentVersion: info.versionName,
      fetcher,
      ...(deps.previewEndpoint ? { endpoint: deps.previewEndpoint } : {}),
      ...(deps.timeoutMs ? { timeoutMs: deps.timeoutMs } : {}),
    });
  }
  return checkLatestRelease({
    currentVersion: info.versionName,
    pickAsset: (assets) => pickAndroidApkAsset(assets, channel === 'release'),
    fetcher,
    ...(deps.endpoint ? { endpoint: deps.endpoint } : {}),
    ...(deps.timeoutMs ? { timeoutMs: deps.timeoutMs } : {}),
  });
}

/**
 * Android's update capability: a GitHub release check against the installed
 * versionName on this install's channel (stable debug, stable release, or the
 * side-by-side `.preview` package), and the install handoff: the vetted APK or
 * release-notes URL goes to the system browser/download manager through
 * `ACTION_VIEW`, where tapping the finished download installs it. PocketShell
 * never installs an APK itself.
 *
 * App info is read lazily so the capability can be handed to `provideApi`
 * synchronously at mount. A per-worktree test install (suffixed debug
 * package) gets a `failed` answer with no network call, so packaged journeys
 * never depend on GitHub's release feed.
 */
export function createAndroidUpdateCapability(deps: AndroidUpdateDependencies = {}): UpdateCapability {
  const readAppInfo = deps.readAppInfo ?? readInstalledAppInfo;
  const fetcher = deps.fetcher ?? ((url, init) => globalThis.fetch(url, init));
  const openUrl = deps.openUrl ?? openExternalUrl;
  return {
    async check() {
      const info = await readAppInfo();
      const channel = updateChannelFor(info.applicationId);
      if (!channel) return { status: 'failed', reason: NO_CHANNEL_REASON, currentVersion: info.versionName };
      return checkChannel(channel, info, deps, fetcher);
    },
    async open(url: string) {
      if (!isTrustedReleaseUrl(url)) throw new Error('Only GitHub release links can be opened.');
      openUrl(url);
    },
  };
}

/**
 * The capability for this install, or undefined for a per-worktree test
 * install (a suffixed debug package).
 */
export function androidUpdateCapabilityFor(info: InstalledAppInfo, deps: AndroidUpdateDependencies = {}): UpdateCapability | undefined {
  return updateChannelFor(info.applicationId) ? createAndroidUpdateCapability({ ...deps, readAppInfo: async () => info }) : undefined;
}
