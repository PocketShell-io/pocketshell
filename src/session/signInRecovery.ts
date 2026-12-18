/**
 * The Android platform's `sync.login`: a sign-in also revives what a lost
 * sign-in stranded (pocketshell #3199).
 *
 * A gateway reconnect that stopped because the gateway would not take the
 * sign-in leaves the terminal frozen behind a Reconnect button. Signing in
 * again used to leave it exactly there: the user signed in, came back, and
 * still had to tap. Every such connection now gets the dial the button makes,
 * through the platform's own reconnect (the target resolved again, the vault
 * asked if it is locked).
 *
 * A cancelled or failed sign-in revives nothing: `login` rejects, or answers
 * null. A revival that fails changes nothing either: the connection stays on
 * its banner with its Reconnect button, as before.
 */
export function withSignInRecovery(deps: {
  login: () => Promise<string | null>;
  /** The connections a sign-in revives, as the platform sees them now. */
  stranded: () => string[];
  reconnect: (connectionId: string) => Promise<boolean>;
}): () => Promise<string | null> {
  return async () => {
    const email = await deps.login();
    if (email !== null) {
      for (const connectionId of deps.stranded()) void deps.reconnect(connectionId).catch(() => undefined);
    }
    return email;
  };
}
