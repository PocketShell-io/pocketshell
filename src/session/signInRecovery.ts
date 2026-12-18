/**
 * The Android platform's `sync.login`: a sign-in also revives what a lost
 * sign-in stranded (pocketshell #3199).
 *
 * A gateway reconnect that stopped because the gateway would not take the
 * sign-in leaves the terminal frozen behind a Reconnect button. Signing in
 * again used to leave it exactly there: the user signed in, came back, and
 * still had to tap. Every such connection now gets the dial the button makes,
 * through the platform's own reconnect — with its terminals or without them:
 * on a phone the user leaves the workspace to sign in, and what they come
 * back to is a connection that is already up.
 *
 * The sign-in only registers them. Their dial waits for the account to be
 * ready for it, which the platform sees and the sign-in cannot: right after
 * `login` resolves, the sign-in's own account entry locks and re-prepares the
 * key vault (re-minting the handles a dial uses), then unlocks it — from a
 * remembered key, or after the user's passphrase. A dial in there would run
 * on a handle being wiped, or ask for the passphrase the entry is already
 * asking for. So the platform dials them when the vault is unlocked, or when
 * the entry finds the account has no vault.
 *
 * A cancelled or failed sign-in revives nothing: `login` rejects, or answers
 * null. A revival that fails changes nothing either: the connection stays on
 * its banner with its Reconnect button, as before.
 */
export function withSignInRecovery(deps: {
  login: () => Promise<string | null>;
  /** The connections a sign-in revives, as the platform sees them now. */
  stranded: () => string[];
  /** Hands them to the platform, which dials them once the account is ready for a dial. */
  reviveWhenReady: (connectionIds: string[]) => void;
}): () => Promise<string | null> {
  return async () => {
    const email = await deps.login();
    if (email !== null) {
      const stranded = deps.stranded();
      if (stranded.length > 0) deps.reviveWhenReady(stranded);
    }
    return email;
  };
}
