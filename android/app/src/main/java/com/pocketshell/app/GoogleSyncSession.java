package com.pocketshell.app;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * The phone's Google sign-in and the only code that ever holds its ID token
 * or its app session (issue #3020, #3199).
 *
 * <p>The ID token goes from the {@link SignInProvider} into the encrypted
 * {@link TokenStore} and from there into one HTTP header. The WebView sees
 * {@link Status} (signed in? which email?) and the sync API's HTTP status and
 * body — never a token. Encryption of the settings payload happens in the
 * WebView with the user's sync passphrase; this class only moves the already
 * encrypted envelope.
 *
 * <p>The ID token expires after an hour and Credential Manager has no silent
 * renewal (#3189), so it cannot be what keeps the phone signed in. Right
 * after the interactive sign-in the backend therefore issues an <b>app
 * session</b> ({@link AppSession}): a refresh token that lives until the user
 * signs out or the session is revoked, and a 15-minute access token renewed
 * over HTTP with no Google UI. While a session exists every request goes to
 * the backend's {@code /app/*} routes with the access token; the ID token is
 * only the fallback for a backend without those routes, and the credential
 * the session is created from.
 *
 * <p>Everything Android-specific (Credential Manager, encrypted preferences,
 * HttpURLConnection) sits behind the three interfaces below, so this class runs
 * on the JVM in {@code GoogleSyncSessionTest}.
 */
public final class GoogleSyncSession {
    /** Where the raw ID token is kept. Production: EncryptedSharedPreferences. */
    public interface TokenStore {
        String read() throws IOException;

        void write(String token) throws IOException;

        void clear() throws IOException;

        /** All sessions using one credential record must share its lifecycle lock and invalidation. */
        default AuthenticationState authenticationState() { return AuthenticationState.forScope(this); }

        // --- the app session (#3199): one JSON record beside the ID token -------------
        /** The stored {@link AppSession} record, or null when there is none. */
        default String readSession() throws IOException { return null; }

        /** Store or replace the app session of this sign-in record. */
        default void writeSession(String session) throws IOException {}

        /** Forget the app session; the ID token record itself is not touched. */
        default void clearSession() throws IOException {}
    }

    /** No bearer or Activity is retained here. The monitor orders credential changes across plugin workers. */
    static final class AuthenticationState {
        private static final java.util.Map<Object, AuthenticationState> SCOPES = new java.util.WeakHashMap<>();
        boolean invalidated;
        /** Backend-verified subject (issue #3137); bounded by {@link #verifiedUntil} and every credential change. */
        String verifiedSubject;
        long verifiedUntil;
        /** Bumped on every identity invalidation so an in-flight verification cannot cache a stale answer. */
        long identityGeneration;
        /**
         * Bumped on every credential replacement or removal (sign-in, sign-out, dropped record). A request
         * started under an older epoch may not renew, cache an identity, or drop the newer credentials.
         */
        long credentialEpoch;
        /**
         * One app-session refresh at a time across every plugin sharing this record: a refresh
         * rotates both tokens, and two in flight would retire each other's answer.
         */
        final Object refreshLock = new Object();
        /** Epoch seconds before which asking the backend for a session again is pointless (#3199). */
        long sessionUpgradeNotBefore;
        /** Epoch seconds before which a refresh the backend did not answer is not tried again. */
        long refreshRetryAt;
        void forgetIdentity() {
            verifiedSubject = null;
            verifiedUntil = 0L;
            identityGeneration++;
        }
        static synchronized AuthenticationState forScope(Object scope) {
            return SCOPES.computeIfAbsent(scope, ignored -> new AuthenticationState());
        }
    }

    /** Mints a Google ID token. Production: Credential Manager. */
    public interface SignInProvider {
        /**
         * Google's account chooser, on the user's own "Sign in" tap only. There is
         * no silent variant (#3189): every Credential Manager call can show UI.
         */
        String obtainIdToken() throws SyncAuthException;

        /** Forget the authorized account in Credential Manager; best effort. */
        void clearCredentialState();
    }

    /** One HTTP exchange. Throws only for transport failures, never for a status code. */
    public interface Transport {
        Response send(String method, String url, Map<String, String> headers, String body) throws IOException;
    }

    public static final class Response {
        public final int status;
        public final String body;

        public Response(int status, String body) {
            this.status = status;
            this.body = body == null ? "" : body;
        }
    }

    static final class Status {
        final boolean signedIn;
        final String email;

        Status(boolean signedIn, String email) {
            this.signedIn = signedIn;
            this.email = email;
        }
    }

    private final AuthenticationState authentication;
    private final TokenStore store;
    private final SignInProvider provider;
    private final Transport transport;
    private final String apiBaseUrl;
    private final LongSupplier nowEpochSeconds;

    /** The plain-words transport failure; the exception class rides in {@link SyncAuthException#detail}. */
    static final String NETWORK_MESSAGE = "PocketShell sync can't be reached right now.";

    /** An expired, refused or revoked sign-in (#3189): shown as signed out, never renewed silently. */
    static final String SIGNED_OUT_MESSAGE = "You're signed out. Sign in to sync your servers.";

    /** A verified identity is reused for at most this long, and never past the ID token's own expiry. */
    static final long VERIFIED_IDENTITY_TTL_SECONDS = 60L;

    /**
     * #3199: a session is created from an ID token only while it has this long left, so
     * the request cannot carry a token that dies on the way and leave no fallback.
     */
    static final long SESSION_UPGRADE_MIN_REMAINING_SECONDS = 120L;
    /** After the backend would not take a session creation, wait this long before asking again. */
    static final long SESSION_UPGRADE_BACKOFF_SECONDS = 300L;
    /** After a refresh failed on the network, wait this long before trying again. */
    static final long REFRESH_RETRY_BACKOFF_SECONDS = 60L;
    /**
     * The backend honours the refresh token a rotation retired for 30 s (a
     * lost answer retried). So an attempt that ended without a verdict is
     * sent again at once, this many times in all: the transport's read
     * timeout is 15 s, and a retry outside the window reads as a replay and
     * ends the sign-in.
     */
    static final int REFRESH_ATTEMPTS = 3;
    /** The app session's routes: {@code /me} is spent as {@code /app/me} with the access token. */
    static final String APP_ROUTE_PREFIX = "/app";
    static final String SESSION_CREATE_PATH = "/auth/app/session";
    static final String SESSION_REFRESH_PATH = "/auth/app/refresh";
    static final String SESSION_LOGOUT_PATH = "/app/logout";

    /** What one authenticated request carries, and on which routes it is spent. */
    private static final class Bearer {
        /** The Authorization value; never logged, never in a message. */
        final String token;
        /** Empty for the Google-authorized routes, {@link #APP_ROUTE_PREFIX} for the session's. */
        final String routePrefix;
        /** The ID token behind a Google bearer, for its #3189 refusal path; null for a session. */
        final GoogleIdToken idToken;
        final long epoch;

        private Bearer(String token, String routePrefix, GoogleIdToken idToken, long epoch) {
            this.token = token;
            this.routePrefix = routePrefix;
            this.idToken = idToken;
            this.epoch = epoch;
        }

        boolean isAppSession() {
            return idToken == null;
        }
    }

    /** One authenticated exchange: the answer, and the bearer it was answered for. */
    private static final class Exchange {
        final Response response;
        final Bearer bearer;

        Exchange(Response response, Bearer bearer) {
            this.response = response;
            this.bearer = bearer;
        }
    }

    /** Debug timing sink ("backend GET /me 120ms"); the plugin routes it to logcat. Never carries a token. */
    static volatile java.util.function.Consumer<String> timingLog;

    private static void timing(String line) {
        java.util.function.Consumer<String> sink = timingLog;
        if (sink != null) sink.accept(line);
    }

    GoogleSyncSession(TokenStore store, SignInProvider provider, Transport transport, String apiBaseUrl,
            LongSupplier nowEpochSeconds) {
        this.store = store;
        this.authentication = store.authenticationState();
        this.provider = provider;
        this.transport = transport;
        this.apiBaseUrl = apiBaseUrl.endsWith("/") ? apiBaseUrl.substring(0, apiBaseUrl.length() - 1) : apiBaseUrl;
        this.nowEpochSeconds = nowEpochSeconds;
    }

    /**
     * The signed-in account's stable subject (the Google {@code sub}), the
     * first half of the gateway pairing namespace. Reads the stored record
     * only — no renewal, no network; renewal happens where a token is spent.
     * The subject is an account identifier, not a secret.
     */
    String currentAccountSubject() throws SyncAuthException {
        synchronized (authentication) {
            AppSession session = readSessionLocked();
            if (session != null) return session.subject;
            GoogleIdToken token = storedToken();
            if (token == null) {
                throw new SyncAuthException(SyncAuthException.NOT_SIGNED_IN, "Sign in with Google first.");
            }
            return token.subject;
        }
    }

    /**
     * The account opening a saved server uses (issue #3189): the subject of the stored
     * credential, which every gateway and sync request carries. No network: the open never
     * waits on {@code /me}. An app session (#3199) is the credential while it exists and has
     * no expiry of its own; without one the ID token is, and an expired one ends the session
     * here exactly as at a request ({@link #signedOut()}); a revoked one is refused by the
     * first authenticated request (401), which ends it too.
     * {@link #verifiedAccountId()} still checks the subject with the backend, in the background.
     */
    String currentAccountId() throws SyncAuthException {
        synchronized (authentication) {
            AppSession session = readSessionLocked();
            String subject = session != null ? session.subject : usableToken().subject;
            if (!subject.matches("[0-9A-Za-z_-]{1,128}")) throw invalid();
            return "google:" + subject;
        }
    }

    /**
     * Verify this native Google subject with the fixed backend authorizer before exposing public identity.
     * A successful verification is reused for up to {@link #VERIFIED_IDENTITY_TTL_SECONDS} while
     * the stored subject is unchanged (never past the ID token's expiry unless an app session
     * #3199 holds the sign-in); sign-in, sign-out, any 401 and any dropped credential forget
     * it. The network call runs outside the authentication lock.
     */
    String verifiedAccountId() throws SyncAuthException {
        String before;
        long generation;
        long epoch;
        synchronized (authentication) {
            GoogleIdToken token = storedToken();
            AppSession session = readSessionLocked();
            if (token == null && session == null) throw new SyncAuthException(SyncAuthException.NOT_SIGNED_IN, "Sign in with Google first.");
            before = session != null ? session.subject : token.subject;
            long now = nowEpochSeconds.getAsLong();
            if (before.equals(authentication.verifiedSubject) && now < authentication.verifiedUntil) {
                return "google:" + before;
            }
            generation = authentication.identityGeneration;
            epoch = authentication.credentialEpoch;
        }
        // One request. A refused bearer is renewed once inside: a session refresh, or —
        // with the ID token alone — the #3189 sign-out, which throws.
        Exchange exchange = exchange("GET", "/me", null, true);
        Response response = exchange.response;
        if (response.status == 401) {
            synchronized (authentication) {
                // Only the credentials this verification started with may be dropped.
                if (epoch == authentication.credentialEpoch) dropExpired();
            }
            throw new SyncAuthException(SyncAuthException.NOT_SIGNED_IN, "Sign in to verify your account.");
        }
        if (response.status != 200) throw new SyncAuthException(SyncAuthException.NETWORK, "Account verification is temporarily unavailable.");
        String verifiedSubject;
        try { verifiedSubject = new org.json.JSONObject(response.body).getString("sub"); }
        catch (Exception invalid) { throw new SyncAuthException(SyncAuthException.INVALID_REQUEST, "Account verification returned an invalid response."); }
        synchronized (authentication) {
            if (epoch != authentication.credentialEpoch) {
                // The account changed while this verification was in flight: say nothing about the new one.
                throw new SyncAuthException(SyncAuthException.NOT_SIGNED_IN, "The signed-in account changed. Try again.");
            }
            AppSession session = readSessionLocked();
            GoogleIdToken after = session == null ? storedToken() : null;
            String storedSubject = session != null ? session.subject : after == null ? null : after.subject;
            if (!before.equals(verifiedSubject) || storedSubject == null || !before.equals(storedSubject)) {
                dropExpired();
                throw new SyncAuthException(SyncAuthException.NOT_SIGNED_IN, "Sign in to verify your account.");
            }
            if (!before.matches("[0-9A-Za-z_-]{1,128}")) throw invalid();
            if (generation == authentication.identityGeneration) {
                long now = nowEpochSeconds.getAsLong();
                authentication.verifiedSubject = before;
                // An app session outlives the ID token; the ID token alone bounds the cache by its own expiry.
                authentication.verifiedUntil = session != null
                        ? now + VERIFIED_IDENTITY_TTL_SECONDS
                        : Math.min(now + VERIFIED_IDENTITY_TTL_SECONDS, after.expiresAtEpochSeconds - GoogleSyncConfig.EXPIRY_SKEW_SECONDS);
            }
            return "google:" + before;
        }
    }

    Response listSettings() throws SyncAuthException {
        return sendAuthenticated("GET", "/settings", null, true);
    }

    /**
     * The dedicated gateway broker exchange: one empty-body POST
     * {@code /gateway/token} at the configured sync API base, carrying the
     * current account's credential in the Authorization header only. The route
     * is fixed here — the gateway target, the display hostname, or any
     * response content can never choose the URL (issue #3060). The exchange
     * rides the same no-redirect, deadline- and size-bounded transport as
     * settings sync, and the credential is renewed silently first, exactly
     * like a sync request — including the one retry after a silent renewal
     * when the broker answers 401 (it can age out between the check and the
     * broker's authorizer). With an app session (#3199) the credential is its
     * access token on {@code /app/gateway/token}; that is what keeps a
     * reconnect after an hour away from dialling: the session renews itself.
     *
     * <p>The bearer never leaves this class except through
     * {@link GatewayBrokerExchange#bearerEchoedBy(String)} — an equality
     * answer, so the strict response parser can refuse an endpoint that
     * echoes the credential back instead of minting a scoped one.
     */
    GatewayBrokerExchange gatewayTokenExchange() throws SyncAuthException {
        // Empty body by contract: an explicit zero-length body, so the
        // exchange is a POST with Content-Length: 0 on every HTTP stack.
        Exchange exchange = exchange("POST", "/gateway/token", "", true);
        return new GatewayBrokerExchange(exchange.response, exchange.bearer.token);
    }

    /** One broker exchange answer plus the bearer-echo check for its parse. */
    static final class GatewayBrokerExchange {
        final Response response;
        private final String bearer;

        GatewayBrokerExchange(Response response, String bearer) {
            this.response = response;
            this.bearer = bearer;
        }

        /** Whether a token parsed from the body is this exchange's Google bearer. */
        boolean bearerEchoedBy(String candidate) {
            return bearer != null && bearer.equals(candidate);
        }
    }

    /**
     * Signed in means a credential is stored: an app session (#3199) or an ID
     * token. A session has no expiry of its own; an expired ID token alone is
     * renewed on the next request, or ends the session there (#3189).
     */
    Status status() throws SyncAuthException {
        synchronized (authentication) {
            AppSession session = readSessionLocked();
            if (session != null && session.email != null) return new Status(true, session.email);
            GoogleIdToken token = storedToken();
            if (session != null) return new Status(true, token == null ? null : token.email);
            return token == null ? new Status(false, null) : new Status(true, token.email);
        }
    }

    /**
     * The interactive sign-in: choose an account, store its ID token, and open
     * the app session that outlives it (#3199). The session is the point of
     * the sign-in now, but it is best effort: offline at this moment keeps the
     * ID-token behaviour until the next authenticated call creates it.
     */
    Status signIn() throws SyncAuthException {
        synchronized (authentication) {
            AppSession previous = authentication.invalidated ? null : readSessionLocked();
            GoogleIdToken token = GoogleIdToken.parse(provider.obtainIdToken());
            if (previous != null && !previous.subject.equals(token.subject)) {
                // Another account: the old one's session must not outlive this sign-in on the backend.
                revokeAppSession(previous, authentication.credentialEpoch);
            }
            authentication.forgetIdentity();
            authentication.credentialEpoch++;
            authentication.sessionUpgradeNotBefore = 0L;
            authentication.refreshRetryAt = 0L;
            write(token.token);
            createAppSession(token, authentication.credentialEpoch);
            return new Status(true, token.email);
        }
    }

    /**
     * Delete the stored credentials, end the app session on the backend, and
     * forget the authorized account. The remote revoke runs first and is best
     * effort: a phone that is offline still signs out locally, and the
     * backend reaps its session after 90 idle days or when the owner revokes it.
     */
    void signOut() throws SyncAuthException {
        AppSession session;
        long epoch;
        // Under the refresh lock: a rotation in flight would otherwise replace
        // the pair between this read and the revoke, and the backend refuses a
        // logout from the token that rotation retired — an orphan session.
        synchronized (authentication.refreshLock) {
            synchronized (authentication) {
                epoch = authentication.credentialEpoch;
                session = authentication.invalidated ? null : readSessionLocked();
            }
            if (session != null) revokeAppSession(session, epoch);
        }
        synchronized (authentication) {
            // A sign-in that landed while the revoke was in flight is the
            // newer intent: its record is not this sign-out's to wipe.
            if (epoch != authentication.credentialEpoch) return;
            authentication.invalidated = true;
            authentication.forgetIdentity();
            authentication.credentialEpoch++;
            authentication.sessionUpgradeNotBefore = 0L;
            authentication.refreshRetryAt = 0L;
            try {
                store.clear();
                store.clearSession();
            } catch (IOException error) {
                throw new SyncAuthException(SyncAuthException.STORAGE, "The Google sign-in could not be removed from secure storage.");
            } finally {
                provider.clearCredentialState();
            }
        }
    }

    /**
     * One authenticated sync API call. The credential is chosen and renewed silently
     * first (a session refresh, #3199); a 401 is retried once after a renewal, because
     * a credential can age out between the check and the server.
     */
    Response sendAuthenticated(String method, String path, String body, boolean retryAfterRenewal)
            throws SyncAuthException {
        return exchange(method, path, body, retryAfterRenewal).response;
    }

    /** The one place a request gets its credential and route, and its one renewal. */
    private Exchange exchange(String method, String path, String body, boolean retryAfterRenewal)
            throws SyncAuthException {
        Bearer bearer = bearer();
        Response response = send(method, path, body, bearer);
        if (response.status == 404 && bearer.isAppSession() && "/me".equals(path) && forgetSession(bearer.epoch)) {
            // /me is never "not found" for a live session: this backend does not
            // know app sessions (a deployment without them). Unusable here, not
            // refused — ask again with what remains, as before #3199.
            bearer = bearer();
            response = send(method, path, body, bearer);
        }
        if (response.status == 401 && retryAfterRenewal) {
            bearer = renewRefused(bearer);
            response = send(method, path, body, bearer);
        }
        return new Exchange(response, bearer);
    }

    /** Another caller may already have renewed the token this one just had refused. */
    private GoogleIdToken renewAfter401(GoogleIdToken used, long epoch) throws SyncAuthException {
        if (epoch != authentication.credentialEpoch) {
            // Signed out, signed in elsewhere or dropped since this request started: never resurrect it.
            throw new SyncAuthException(SyncAuthException.NOT_SIGNED_IN, "The Google sign-in changed during the request.");
        }
        GoogleIdToken stored = storedToken();
        if (stored != null && !stored.token.equals(used.token) && stored.subject.equals(used.subject)
                && !stored.isExpired(nowEpochSeconds.getAsLong())) return stored;
        return signedOut();
    }

    Response request(String method, String slot, String body) throws SyncAuthException {
        return sendAuthenticated(method, pathFor(method, slot, body), body, true);
    }

    /**
     * Fixed vault routes: status, verify, and account-bound atomic first
     * initialization. Reset and verifier replacement are not exposed.
     */
    Response requestVault(String method, String endpoint, String body) throws SyncAuthException {
        {
            String path;
            if ("GET".equals(method) && "vault/status".equals(endpoint) && body == null) {
                path = "/vault/status";
            } else if ("POST".equals(method) && "vault/verify".equals(endpoint) && body != null
                    && body.getBytes(StandardCharsets.UTF_8).length <= 1024) {
                path = "/vault/verify";
            } else if ("POST".equals(method) && "vault/initialize".equals(endpoint) && validVaultInitialization(body)) {
                path = "/vault/initialize";
            } else {
                throw invalid();
            }
            return sendAuthenticated(method, path, body, !"/vault/verify".equals(path));
        }
    }

    /** Account-bound vault IO remains on the original subject across asynchronous KDF work. */
    Response requestBound(String method, String slot, String endpoint, String body, String accountId) throws SyncAuthException {
        {
            if (accountId != null && (!accountId.matches("google:[0-9A-Za-z_-]{1,128}")
                    || !accountId.equals("google:" + currentAccountSubject()))) throw invalid();
            // First setup must always name the verified account; it cannot be an unscoped write.
            if ("vault/initialize".equals(endpoint) && accountId == null) throw invalid();
            if ("settings".equals(endpoint) && "GET".equals(method) && slot == null && body == null) return listSettings();
            if (endpoint != null) {
                if (slot != null) throw invalid();
                return requestVault(method, endpoint, body);
            }
            return request(method, slot, body);
        }
    }

    // --- credential selection (#3199) --------------------------------------------

    /**
     * The credential for the next authenticated request, and the routes it is
     * spent on.
     *
     * <p>An app session is the credential while one is stored: its access
     * token on the {@code /app/*} routes, refreshed first when it is about to
     * expire. A refresh that fails on the network is NOT a sign-out: while the
     * ID token is still valid the request goes out with it on the Google
     * routes instead, and otherwise the caller gets the network failure and
     * the session stays. A refresh the backend refuses (revoked, replayed) IS
     * a sign-out: the session and the ID token both go.
     *
     * <p>Without a session the ID token is the credential (#3189), and the
     * backend is asked for a session while that token still has time left:
     * one interactive sign-in, then no Google UI again.
     */
    private Bearer bearer() throws SyncAuthException {
        AppSession session = readSession();
        long now = nowEpochSeconds.getAsLong();
        if (session != null) {
            if (session.accessUsable(now)) return appBearer(session);
            try {
                return appBearer(refreshAppSession(false));
            } catch (SyncAuthException failure) {
                if (!SyncAuthException.NETWORK.equals(failure.code)) throw failure;
                if (readSession() != null) {
                    synchronized (authentication) {
                        GoogleIdToken idToken = storedToken();
                        long epoch = authentication.credentialEpoch;
                        if (idToken != null && !idToken.isExpired(nowEpochSeconds.getAsLong())) {
                            return new Bearer(idToken.token, "", idToken, epoch);
                        }
                    }
                    throw failure; // offline, and nothing else to send: the session is kept for the retry
                }
                // Else the backend has no session routes and the session was
                // forgotten: the ID token's own path decides, below.
            }
        }
        ensureAppSession();
        session = readSession();
        if (session != null && session.accessUsable(nowEpochSeconds.getAsLong())) {
            return appBearer(session);
        }
        synchronized (authentication) {
            GoogleIdToken token = usableToken();
            return new Bearer(token.token, "", token, authentication.credentialEpoch);
        }
    }

    /**
     * A bearer the backend just refused. An app session's access token was
     * current by this phone's clock, so it died server-side (revoked, or
     * rotated by another holder of the session): one refresh decides. An ID
     * token is never renewed silently (#3189): that refusal ends the session.
     */
    private Bearer renewRefused(Bearer refused) throws SyncAuthException {
        if (refused.isAppSession()) {
            return appBearer(refreshAppSession(true));
        }
        synchronized (authentication) {
            GoogleIdToken token = renewAfter401(refused.idToken, refused.epoch);
            return new Bearer(token.token, "", token, refused.epoch);
        }
    }

    /** A session's access token on the session's routes, for the sign-in record it was read from. */
    private Bearer appBearer(AppSession session) {
        synchronized (authentication) {
            return new Bearer(session.accessToken, APP_ROUTE_PREFIX, null, authentication.credentialEpoch);
        }
    }

    /** The stored app session; null when there is none, or the sign-in is invalidated. */
    private AppSession readSession() throws SyncAuthException {
        synchronized (authentication) { return readSessionLocked(); }
    }

    private AppSession readSessionLocked() throws SyncAuthException {
        if (authentication.invalidated) return null;
        String raw;
        try {
            raw = store.readSession();
        } catch (IOException error) {
            throw new SyncAuthException(SyncAuthException.STORAGE, "The sign-in could not be read from secure storage.");
        }
        return AppSession.parse(raw);
    }

    /**
     * A session whose access token may be spent now, refreshing first when it
     * may not. One refresh at a time for the whole record: every refresh
     * rotates both tokens, and two in flight would retire each other's answer.
     * {@code force} refreshes a token that only looks current.
     */
    private AppSession refreshAppSession(boolean force) throws SyncAuthException {
        synchronized (authentication.refreshLock) {
            AppSession session = readSession();
            if (session == null) throw signedOutNow();
            long now = nowEpochSeconds.getAsLong();
            if (!force && session.accessUsable(now)) return session; // another worker refreshed it meanwhile
            if (now < authentication.refreshRetryAt) throw refreshUnreachable();
            return rotate(session);
        }
    }

    /** POST /auth/app/refresh with the current refresh token; persists the new pair before anyone spends it. */
    private AppSession rotate(AppSession session) throws SyncAuthException {
        long epoch;
        synchronized (authentication) { epoch = authentication.credentialEpoch; }
        Response response;
        try {
            response = sendRefresh(session);
        } catch (IOException error) {
            throw refreshFailed(epoch, error.getClass().getSimpleName(), !neverReachedTheBackend(error));
        }
        if (response.status == 401) {
            // Revoked, replayed, expired or signed out elsewhere — the backend's
            // one verdict on a session. The session is gone, and the ID token
            // behind it must not resurrect it: sign out. (No other status is
            // that verdict: a 403 or a 5xx is a proxy, a WAF or an outage.)
            synchronized (authentication) {
                if (epoch == authentication.credentialEpoch) dropExpired();
            }
            throw new SyncAuthException(SyncAuthException.NOT_SIGNED_IN, SIGNED_OUT_MESSAGE);
        }
        if (response.status == 404) {
            // No such route: a backend without app sessions. Not a verdict on
            // this one, only unusable here. It is forgotten (not revoked: this
            // backend holds none) and the ID token carries on as before #3199.
            forgetSession(epoch);
            throw new SyncAuthException(SyncAuthException.NETWORK, NETWORK_MESSAGE,
                    "404 on POST " + SESSION_REFRESH_PATH);
        }
        AppSession rotated = parsePair(response, session);
        if (rotated == null) throw refreshFailed(epoch, "malformed answer " + response.status, true);
        synchronized (authentication) {
            if (epoch != authentication.credentialEpoch) {
                // Signed out or in as someone else while this ran: never resurrect the old session.
                throw new SyncAuthException(SyncAuthException.NOT_SIGNED_IN, "The Google sign-in changed during the request.");
            }
            writeSessionLocked(rotated);
            authentication.refreshRetryAt = 0L;
        }
        timing("backend app session refreshed");
        return rotated;
    }

    /**
     * The refresh POST, sent again at once when an attempt ended without a
     * verdict. The backend honours the token an attempt retires for thirty
     * seconds: when its answer was lost, the same token must reach it again
     * inside that window, or the next attempt reads as a replay and ends the
     * sign-in. A refusal to connect retires nothing and is not sent again —
     * unless an earlier attempt of this series may have reached the backend:
     * then the window matters more than the saved attempt.
     */
    private Response sendRefresh(AppSession session) throws IOException, SyncAuthException {
        boolean mayHaveRetired = false;
        for (int attempt = 1; ; attempt++) {
            try {
                return transport.send("POST", apiBaseUrl + SESSION_REFRESH_PATH,
                        Collections.unmodifiableMap(jsonHeaders(null)), refreshBody(session.refreshToken));
            } catch (IOException error) {
                boolean neverReached = neverReachedTheBackend(error);
                if (attempt >= REFRESH_ATTEMPTS || (neverReached && !mayHaveRetired)) throw error;
                mayHaveRetired |= !neverReached;
            }
        }
    }

    /** The request never left the phone: no route, no name to resolve, no connection. */
    static boolean neverReachedTheBackend(IOException error) {
        return error instanceof java.net.ConnectException
                || error instanceof java.net.UnknownHostException
                || error instanceof java.net.NoRouteToHostException;
    }

    /** The backend's answer to a creation or refresh: the next pair, or null when it is not one. */
    private AppSession parsePair(Response response, AppSession current) {
        if (response.status < 200 || response.status >= 300) return null;
        try {
            org.json.JSONObject body = new org.json.JSONObject(response.body);
            return current.rotated(body.getString("refresh_token"), body.getString("access_token"),
                    body.getLong("expires_in"), nowEpochSeconds.getAsLong());
        } catch (Exception malformed) {
            return null;
        }
    }

    /**
     * A refresh that reached no verdict; the session is kept. A backend that
     * was asked and did not answer is left alone for a minute (every try costs
     * its full deadlines); a phone that could not connect at all is asked again
     * with the next request: the network coming back is the common case, and it
     * must not wait out a pause.
     */
    private SyncAuthException refreshFailed(long epoch, String detail, boolean pause) {
        synchronized (authentication) {
            if (epoch == authentication.credentialEpoch) {
                authentication.refreshRetryAt = pause ? nowEpochSeconds.getAsLong() + REFRESH_RETRY_BACKOFF_SECONDS : 0L;
            }
        }
        return new SyncAuthException(SyncAuthException.NETWORK, NETWORK_MESSAGE, detail + " on POST " + SESSION_REFRESH_PATH);
    }

    private SyncAuthException refreshUnreachable() {
        return new SyncAuthException(SyncAuthException.NETWORK, NETWORK_MESSAGE, "refresh retried too soon");
    }

    /**
     * Ask the backend for the session a still-valid ID token pays for. Runs
     * at most once per {@link #SESSION_UPGRADE_BACKOFF_SECONDS} while the
     * backend does not issue one (a deployment without the routes answers 404):
     * the ID token alone then keeps working exactly as before.
     */
    private void ensureAppSession() throws SyncAuthException {
        GoogleIdToken idToken;
        long epoch;
        synchronized (authentication) {
            if (readSessionLocked() != null) return;
            long now = nowEpochSeconds.getAsLong();
            if (now < authentication.sessionUpgradeNotBefore) return;
            idToken = storedToken();
            if (idToken == null) return;
            if (idToken.expiresAtEpochSeconds - GoogleSyncConfig.EXPIRY_SKEW_SECONDS - now < SESSION_UPGRADE_MIN_REMAINING_SECONDS) return;
            epoch = authentication.credentialEpoch;
        }
        createAppSession(idToken, epoch);
    }

    /** POST /auth/app/session: the ID token is exchanged for the session that outlives it. */
    private AppSession createAppSession(GoogleIdToken idToken, long epoch) {
        Response response;
        try {
            response = transport.send("POST", apiBaseUrl + SESSION_CREATE_PATH,
                    Collections.unmodifiableMap(jsonHeaders("Bearer " + idToken.token)), sessionLabelBody());
        } catch (IOException | RuntimeException error) {
            // Offline, or a transport that cannot answer: best effort, the ID token carries on.
            postponeSessionUpgrade(epoch);
            return null;
        }
        AppSession created = null;
        if (response.status >= 200 && response.status < 300) {
            try {
                org.json.JSONObject body = new org.json.JSONObject(response.body);
                created = AppSession.issue(body.getString("refresh_token"), body.getString("access_token"),
                        body.getLong("expires_in"), nowEpochSeconds.getAsLong(), idToken.subject, idToken.email);
            } catch (Exception malformed) {
                created = null;
            }
        }
        if (created == null) {
            postponeSessionUpgrade(epoch);
            return null;
        }
        synchronized (authentication) {
            if (epoch != authentication.credentialEpoch) return null;
            try {
                writeSessionLocked(created);
            } catch (SyncAuthException unwritable) {
                return null;
            }
        }
        timing("backend app session opened");
        return created;
    }

    private void postponeSessionUpgrade(long epoch) {
        synchronized (authentication) {
            if (epoch == authentication.credentialEpoch) {
                authentication.sessionUpgradeNotBefore = nowEpochSeconds.getAsLong() + SESSION_UPGRADE_BACKOFF_SECONDS;
            }
        }
    }

    /**
     * POST /app/logout: end the session on the backend too. Best effort, never
     * blocks a sign-out, and only for the sign-in it was read from: a session
     * that was replaced meanwhile is left to the caller replacing it.
     */
    private void revokeAppSession(AppSession session, long epoch) {
        synchronized (authentication) {
            if (epoch != authentication.credentialEpoch || session.accessToken == null) return;
        }
        try {
            Response response = transport.send("POST", apiBaseUrl + SESSION_LOGOUT_PATH,
                    Collections.unmodifiableMap(jsonHeaders("Bearer " + session.accessToken)), null);
            timing("backend app session revoked " + response.status);
        } catch (IOException | RuntimeException error) {
            // Offline: the session dies locally now, and on the backend after 90 idle days or an owner revoke.
            timing("backend app session revoke failed");
        }
    }

    /**
     * Forget the app session of the sign-in record {@code epoch}, keeping the
     * sign-in itself: for a backend that has no session routes. False when the
     * record changed meanwhile — then it is someone else's to handle.
     */
    private boolean forgetSession(long epoch) throws SyncAuthException {
        synchronized (authentication) {
            if (epoch != authentication.credentialEpoch) return false;
            try {
                store.clearSession();
            } catch (IOException error) {
                throw new SyncAuthException(SyncAuthException.STORAGE, "The Google sign-in could not be removed from secure storage.");
            }
            return true;
        }
    }

    private void writeSessionLocked(AppSession session) throws SyncAuthException {
        try {
            store.writeSession(session.toJson());
        } catch (IOException error) {
            throw new SyncAuthException(SyncAuthException.STORAGE, "The sign-in could not be saved to secure storage.");
        }
    }

    private static Map<String, String> jsonHeaders(String authorization) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/json");
        headers.put("Content-Type", "application/json");
        if (authorization != null) headers.put("Authorization", authorization);
        return headers;
    }

    /** {@code {"refresh_token": …}}: the one request body that carries the long-lived secret. */
    private static String refreshBody(String refreshToken) throws SyncAuthException {
        try {
            return new org.json.JSONObject().put("refresh_token", refreshToken).toString();
        } catch (org.json.JSONException impossible) {
            throw invalid();
        }
    }

    /** What the owner sees on the sessions page: "Pixel 7a". */
    private static String sessionLabelBody() {
        String model = android.os.Build.MODEL;
        String label = model == null ? "" : model.replaceAll("[^\\x20-\\x7E]", " ").trim();
        if (label.isEmpty()) label = "Android";
        try {
            return new org.json.JSONObject().put("label", label).toString();
        } catch (org.json.JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static boolean validInitialVerifier(String body) {
        if (body == null || body.getBytes(StandardCharsets.UTF_8).length > 1024) return false;
        try {
            org.json.JSONObject value = new org.json.JSONObject(body);
            return value.length() == 2 && value.has("auth") && value.has("epoch")
                    && value.get("auth") instanceof String && value.getString("auth").matches("[A-Za-z0-9_-]{43}")
                    && value.get("epoch") instanceof Number && value.getDouble("epoch") == value.getLong("epoch")
                    && value.getLong("epoch") >= 1 && value.getLong("epoch") <= 9007199254740991L;
        } catch (Exception invalid) { return false; }
    }

    private static boolean validVaultInitialization(String body) {
        if (body == null || body.getBytes(StandardCharsets.UTF_8).length > 10000) return false;
        try {
            org.json.JSONObject value = new org.json.JSONObject(body);
            if (value.length() != 3 || !(value.get("data") instanceof String)
                    || value.getString("data").getBytes(StandardCharsets.UTF_8).length > 8192) return false;
            value.remove("data");
            return validInitialVerifier(value.toString());
        } catch (Exception invalid) { return false; }
    }

    private String pathFor(String method, String slot, String body) throws SyncAuthException {
        if ("GET".equals(method) && slot == null) {
            if (body != null) throw invalid();
            return "/me";
        }
        if (slot == null || !GoogleSyncConfig.SLOT.matcher(slot).matches()) throw invalid();
        if ("GET".equals(method)) {
            if (body != null) throw invalid();
        } else if ("PUT".equals(method)) {
            if (body == null || body.getBytes(StandardCharsets.UTF_8).length > GoogleSyncConfig.MAX_REQUEST_BODY_BYTES) {
                throw invalid();
            }
        } else {
            throw invalid();
        }
        return "/settings/" + slot;
    }

    private static SyncAuthException invalid() {
        return new SyncAuthException(SyncAuthException.INVALID_REQUEST, "The sync request is not one the sync service accepts.");
    }

    /**
     * One request with one credential. The session's routes sit under
     * {@link #APP_ROUTE_PREFIX}; nothing else about the exchange differs. The
     * timing log names the method, path, status and duration — never a token.
     */
    private Response send(String method, String path, String body, Bearer bearer) throws SyncAuthException {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/json");
        headers.put("Authorization", "Bearer " + bearer.token);
        if (body != null) headers.put("Content-Type", "application/json");
        String url = apiBaseUrl + bearer.routePrefix + path;
        long started = System.nanoTime();
        try {
            Response response = transport.send(method, url, Collections.unmodifiableMap(headers), body);
            if (response.status == 401) synchronized (authentication) { authentication.forgetIdentity(); }
            timing("backend " + method + " " + bearer.routePrefix + path + " " + response.status + " " + (System.nanoTime() - started) / 1_000_000L + "ms");
            return response;
        } catch (IOException error) {
            timing("backend " + method + " " + bearer.routePrefix + path + " failed " + (System.nanoTime() - started) / 1_000_000L + "ms");
            // The transport's message can name the host; it never carries the
            // header, but keep only the class so no future change can leak one.
            // The class is a detail behind "Copy details", never the message (#3189).
            throw new SyncAuthException(SyncAuthException.NETWORK, NETWORK_MESSAGE,
                    error.getClass().getSimpleName() + " on " + method + " " + path);
        }
    }

    private GoogleIdToken usableToken() throws SyncAuthException {
        GoogleIdToken token = storedToken();
        if (token == null) throw new SyncAuthException(SyncAuthException.NOT_SIGNED_IN, "Sign in with Google first.");
        return token.isExpired(nowEpochSeconds.getAsLong()) ? signedOut() : token;
    }

    private static SyncAuthException signedOutNow() {
        return new SyncAuthException(SyncAuthException.NOT_SIGNED_IN, SIGNED_OUT_MESSAGE);
    }

    /**
     * Issue #3189: an expired or refused ID token is never renewed behind the
     * user's back. Every Credential Manager call can show UI (even the
     * "silent" auto-select option shows a "Signing you in" sheet), and one
     * fired from resume pauses and resumes the activity, which used to fire
     * the next one: a sign-in sheet looping over the terminal. So a request
     * that finds the ID token unusable, with no app session behind it (#3199),
     * ends the session visibly instead: the records are dropped and the caller
     * gets NOT_SIGNED_IN, which the app shows as "Signed out" with a Sign in
     * banner. Sign-in UI only ever comes from {@link #signIn()}, on the user's
     * own tap.
     */
    private GoogleIdToken signedOut() throws SyncAuthException {
        dropExpired();
        throw signedOutNow();
    }

    private void dropExpired() {
        authentication.invalidated = true;
        authentication.forgetIdentity();
        authentication.credentialEpoch++;
        try {
            store.clear();
            store.clearSession();
        } catch (IOException ignored) {
            // Shared invalidation refuses the old record even when deletion fails.
        }
    }

    private GoogleIdToken storedToken() throws SyncAuthException {
        if (authentication.invalidated) return null;
        String raw;
        try {
            raw = store.read();
        } catch (IOException error) {
            throw new SyncAuthException(SyncAuthException.STORAGE, "The Google sign-in could not be read from secure storage.");
        }
        if (raw == null || raw.isEmpty()) return null;
        try {
            return GoogleIdToken.parse(raw);
        } catch (SyncAuthException unreadable) {
            // A record we cannot use is a signed-out state the user can act on.
            dropExpired();
            return null;
        }
    }

    private void write(String token) throws SyncAuthException {
        try {
            store.write(token);
            authentication.invalidated = false;
        } catch (IOException error) {
            throw new SyncAuthException(SyncAuthException.STORAGE, "The Google sign-in could not be saved to secure storage.");
        }
    }
}
