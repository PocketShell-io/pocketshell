/**
 * Foreground re-check for app updates, the 0.5.x `UpdateCheckScheduler`
 * cadence (#2538): core's AppRoot checks once per launch, but the phone app
 * lives for days in the background, so returning to it re-checks once the
 * last check is at least six hours old.
 */
export const UPDATE_RECHECK_INTERVAL_MS = 6 * 60 * 60 * 1000;

export interface UpdateRecheckDeps {
  /** Subscribe to foreground/background changes; returns the unsubscribe. */
  onActiveChange: (handler: (isActive: boolean) => void) => () => void;
  /** Run the shared update store's check. */
  check: () => Promise<void>;
  /** Skip while a check is already running. */
  isChecking?: () => boolean;
  now?: () => number;
  intervalMs?: number;
}

export function bindUpdateRecheck(deps: UpdateRecheckDeps): () => void {
  const now = deps.now ?? Date.now;
  const interval = deps.intervalMs ?? UPDATE_RECHECK_INTERVAL_MS;
  // The launch check (AppRoot's mount) counts as the first one.
  let lastCheckAt = now();
  return deps.onActiveChange((isActive) => {
    if (!isActive || deps.isChecking?.()) return;
    const at = now();
    if (at - lastCheckAt < interval) return;
    lastCheckAt = at;
    void deps.check().catch(() => undefined);
  });
}
