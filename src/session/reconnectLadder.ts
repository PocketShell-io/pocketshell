import type { ConnectionControllerOptions, HostKeyTrustStore, SshCapability } from '@pocketshell/core';

/**
 * The reconnect ladder of the 0.4.x Android client
 * (`DEFAULT_RECONNECT_LADDER_MS`, pocketshell #1654), restored for the JS-first
 * app.
 *
 * Core's own default gives up after five dials in 3.75 s. That is right for a
 * desktop on a wire and wrong for a phone: when the app loses the connection,
 * 0.4.x kept the session and walked eight rungs calibrated on the maintainer's
 * real mobile link — an instant heal for the common blip, 1–5 s for a radio
 * handover or a coverage hole, 10–30 s for a lift, a platform or a tunnel.
 * That is 98 s of patience before a banner asks for a hand, and the user
 * coming back from another app finds the terminal live again instead of
 * frozen behind a Reconnect button.
 *
 * The ladder is also the dial budget (eight). A refusal that cannot heal by
 * redialling — a refused login, a sign-in the gateway will not take, a
 * host-key decision — still ends it after one dial: core breaks the ladder on
 * a non-retryable dial, and the banner then says why.
 *
 * A ladder that gives up is not the end: the Android platform gives such a
 * connection a fresh one when the network becomes usable again and when the
 * app returns to the foreground (#3160).
 */
export const ANDROID_RECONNECT_LADDER_MS: readonly number[] = Object.freeze([
  0, 1_000, 2_000, 5_000, 10_000, 20_000, 30_000, 30_000,
]);

/** How long the ladder waits between its first dial and its last. */
export const ANDROID_RECONNECT_PATIENCE_MS: number = ANDROID_RECONNECT_LADDER_MS.reduce((sum, ms) => sum + ms, 0);

/** What every controller the Android platform creates is created with. */
export function androidControllerOptions(
  options: { capability: SshCapability; trustStore: HostKeyTrustStore },
): Pick<ConnectionControllerOptions, 'capability' | 'trustStore' | 'retryDelaysMs'> {
  return { ...options, retryDelaysMs: ANDROID_RECONNECT_LADDER_MS };
}
