package com.pocketshell.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Test;

/**
 * pocketshell#3199: the app session that keeps the phone signed in. The ID
 * token expires after an hour and is never renewed silently (#3189); the
 * session's access token is refreshed over HTTP instead, with no Google UI,
 * and a refresh the backend refuses is the only thing that signs out.
 *
 * <p>The fake backend below models the real contract (pocketshell-sync
 * docs/APP-SESSIONS.md): the pair it last issued is the one it accepts, every
 * refresh rotates both tokens, and an unknown refresh token is a 401.
 */
public final class AppSessionTest {
    private static final String API = "https://sync.example.test";
    private static final long NOW = 1_800_000_000L;
    private static final String SUB = "113958430858354529072";
    private static final String EMAIL = "me@example.com";
    /** 24 base64url chars: the session family every token of one session repeats. */
    private static final String FAMILY = "A1b2C3d4E5f6G7h8I9j0Klmn";

    private SessionStore store;
    private ScriptedSignIn signIn;
    private Backend backend;
    private long now;
    private GoogleSyncSession session;

    @Before
    public void setUp() {
        store = new SessionStore();
        signIn = new ScriptedSignIn();
        backend = new Backend();
        now = NOW;
        session = newSession();
    }

    private GoogleSyncSession newSession() {
        return new GoogleSyncSession(store, signIn, backend, API + "/", () -> now);
    }

    private static String idToken(String subject, long expiresAt) {
        return b64("{\"alg\":\"RS256\"}") + "." + b64("{\"sub\":\"" + subject + "\",\"email\":\"" + EMAIL
                + "\",\"exp\":" + expiresAt + ",\"aud\":\"" + GoogleSyncConfig.SERVER_CLIENT_ID + "\"}") + ".sig";
    }

    private static String idToken(long expiresAt) {
        return idToken(SUB, expiresAt);
    }

    private static List<String> list(String... items) {
        return new ArrayList<>(java.util.Arrays.asList(items));
    }

    /** The interactive sign-in, against an ID token that lives {@code seconds}. */
    private void signInAs(String subject, long seconds) throws Exception {
        String token = idToken(subject, now + seconds);
        backend.idToken = token;
        backend.sub = subject;
        signIn.tokens.add(token);
        GoogleSyncSession.Status status = session.signIn();
        assertTrue(status.signedIn);
        assertEquals(EMAIL, status.email);
    }

    private void signIn(long seconds) throws Exception {
        signInAs(SUB, seconds);
    }

    private static String secret(long n) {
        return String.format("%043d", n);
    }

    private static String refresh(long n) {
        return "psr_" + FAMILY + "_" + secret(n);
    }

    private static String access(long n) {
        return "psa_" + FAMILY + "_" + secret(n);
    }

    private static String b64(String json) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    private AppSession stored() {
        AppSession stored = AppSession.parse(store.session);
        assertTrue("a session is stored: " + store.session, stored != null);
        return stored;
    }

    private List<String> paths() {
        List<String> paths = new ArrayList<>();
        for (Sent sent : backend.requests) paths.add(sent.method + " " + sent.path);
        return paths;
    }

    private long count(String path) {
        return backend.requests.stream().filter((sent) -> sent.path.equals(path)).count();
    }

    // --- the record -------------------------------------------------------------

    @Test
    public void theRecordRoundTripsAndRefusesWhatIsNotASession() {
        AppSession issued = AppSession.issue(refresh(7), access(7), 900, NOW, SUB, EMAIL);
        assertEquals(SUB, issued.subject);
        assertTrue(issued.accessUsable(NOW + 839));
        assertFalse("refreshed a minute before it expires", issued.accessUsable(NOW + 840));
        AppSession parsed = AppSession.parse(issued.toJson());
        assertEquals(issued.refreshToken, parsed.refreshToken);
        assertEquals(issued.accessToken, parsed.accessToken);
        assertEquals(issued.subject, parsed.subject);
        assertEquals(EMAIL, parsed.email);
        assertEquals(issued.refreshBeforeEpochSeconds, parsed.refreshBeforeEpochSeconds);
        assertEquals(issued.toJson(), parsed.toJson());

        assertNull(AppSession.parse(null));
        assertNull(AppSession.parse(""));
        assertNull(AppSession.parse("not json"));
        assertNull(AppSession.parse("{\"refresh\":\"psa_" + FAMILY + "_" + secret(1) + "\",\"access\":\"psa_" + FAMILY + "_" + secret(2) + "\",\"sub\":\"s\"}"));
        // Two sessions' tokens are not one session.
        String otherFamily = "Z9y8X7w6V5u4T3s2R1q0Pono";
        assertNull(AppSession.parse("{\"refresh\":\"" + refresh(1) + "\",\"access\":\"psa_" + otherFamily + "_" + secret(2)
                + "\",\"refreshBefore\":1,\"sub\":\"" + SUB + "\"}"));
        try {
            AppSession.issue(refresh(1), access(2).replace("psa_", "psr_"), 900, NOW, SUB, EMAIL);
            fail("an access token must be an access token");
        } catch (IllegalArgumentException expected) { }
        try {
            AppSession.issue(refresh(1), access(2), 0, NOW, SUB, EMAIL);
            fail("a zero lifetime is not the backend's answer");
        } catch (IllegalArgumentException expected) { }
        try {
            AppSession.issue(refresh(1), access(2), AppSession.MAX_ACCESS_LIFETIME_SECONDS + 1, NOW, SUB, EMAIL);
            fail("not a sane lifetime");
        } catch (IllegalArgumentException expected) { }
        // Longer than today's fifteen minutes is the backend's decision, not a malformed answer.
        AppSession longer = AppSession.issue(refresh(1), access(2), 3600, NOW, SUB, EMAIL);
        assertEquals("spent until a minute before it expires, whenever that is",
                NOW + 3600 - AppSession.ACCESS_REFRESH_MARGIN_SECONDS, longer.refreshBeforeEpochSeconds);
        try {
            AppSession.issue(refresh(1), access(2), 900, NOW, "sub with spaces", EMAIL);
            fail("a subject is an identifier");
        } catch (IllegalArgumentException expected) { }
        assertFalse(issued.toString().contains(secret(7)));
        assertFalse(issued.toString().contains(FAMILY));
    }

    @Test
    public void aRotationKeepsWhoTheSessionIsForAndStaysInsideItsFamily() {
        AppSession issued = AppSession.issue(refresh(7), access(7), 900, NOW, SUB, EMAIL);
        AppSession rotated = issued.rotated(refresh(8), access(8), 900, NOW + 60);
        assertEquals(refresh(8), rotated.refreshToken);
        assertEquals(SUB, rotated.subject);
        assertEquals(EMAIL, rotated.email);
        assertEquals(NOW + 60 + 840, rotated.refreshBeforeEpochSeconds);
        try {
            issued.rotated("psr_Z9y8X7w6V5u4T3s2R1q0Pon_" + secret(8), access(8), 900, NOW);
            fail("a refresh may not move the session into another family");
        } catch (IllegalArgumentException expected) { }
    }

    // --- sign-in ----------------------------------------------------------------

    @Test
    public void signInOpensTheSessionAndEveryRequestAfterItCarriesOnlyTheAccessToken() throws Exception {
        signIn(3600);
        assertEquals(Collections.singletonList("POST /auth/app/session"), paths());
        Sent create = backend.requests.get(0);
        assertEquals("Bearer " + backend.idToken, create.authorization);
        assertTrue(create.body, create.body.startsWith("{\"label\":"));

        assertEquals(access(101), stored().accessToken);
        assertEquals(refresh(101), stored().refreshToken);
        assertEquals(SUB, stored().subject);
        assertEquals(EMAIL, stored().email);
        assertEquals("the ID token stays as the record the session was made from", backend.idToken, store.idToken);

        assertEquals(200, session.request("GET", "main", null).status);
        assertEquals("GET /app/settings/main", paths().get(1));
        assertEquals("Bearer " + access(101), backend.requests.get(1).authorization);
        assertEquals(200, session.request("PUT", "main", "{\"data\":\"x\",\"version\":0}").status);
        assertEquals("PUT /app/settings/main", paths().get(2));
        assertEquals(200, session.listSettings().status);
        assertEquals("GET /app/settings", paths().get(3));

        assertTrue(session.status().signedIn);
        assertEquals(EMAIL, session.status().email);
        assertEquals("google:" + SUB, session.currentAccountId());
        assertEquals(SUB, session.currentAccountSubject());
        assertEquals(1, signIn.interactive);
        for (Sent sent : backend.requests.subList(1, backend.requests.size())) {
            assertFalse("the ID token is spent once: " + sent.path, ("Bearer " + backend.idToken).equals(sent.authorization));
        }
    }

    @Test
    public void anInstalledSignInGetsItsSessionOnTheNextAuthenticatedCall() throws Exception {
        // A phone signed in before sessions existed: an ID token, no session.
        store.idToken = idToken(now + 3600);
        backend.idToken = store.idToken;

        assertEquals(200, session.request("GET", "main", null).status);

        assertEquals(list("POST /auth/app/session", "GET /app/settings/main"), paths());
        assertEquals("Bearer " + access(101), backend.requests.get(1).authorization);
        assertEquals(access(101), stored().accessToken);
    }

    @Test
    public void aBackendWithoutSessionsKeepsTheIdTokenBehaviourAndIsAskedOnceInAWhile() throws Exception {
        backend.sessions = false;
        signIn(3600);
        assertEquals(200, session.request("GET", "main", null).status);
        assertEquals(200, session.request("GET", "other", null).status);
        assertEquals(list("POST /auth/app/session", "GET /settings/main", "GET /settings/other"), paths());
        assertEquals("Bearer " + backend.idToken, backend.requests.get(1).authorization);
        assertNull("no session was issued, none is stored", store.session);
        assertTrue(session.status().signedIn);

        now += GoogleSyncSession.SESSION_UPGRADE_BACKOFF_SECONDS + 1;
        assertEquals(200, session.request("GET", "main", null).status);
        assertEquals("asked again after the pause", 2L, count("/auth/app/session"));

        // With too little of the ID token left to pay for a session, it is not spent on one.
        now = NOW + 3600 - 100;
        assertEquals(200, session.request("GET", "main", null).status);
        assertEquals(2, count("/auth/app/session"));

        // And once it is gone, with no session behind it, the phone is signed out (#3189).
        now = NOW + 3600 + 61;
        try {
            session.request("GET", "main", null);
            fail("an expired ID token with no session cannot be spent");
        } catch (SyncAuthException expected) {
            assertEquals(SyncAuthException.NOT_SIGNED_IN, expected.code);
            assertEquals(GoogleSyncSession.SIGNED_OUT_MESSAGE, expected.getMessage());
        }
        assertFalse(session.status().signedIn);
    }

    // --- the defect: an hour past the ID token ----------------------------------

    @Test
    public void anHourPastTheIdTokenTheSessionStillSignsEveryRequestIn() throws Exception {
        signIn(3600);
        now += 3 * 3600;
        backend.requests.clear();

        assertEquals("google:" + SUB, session.currentAccountId());
        assertEquals(SUB, session.currentAccountSubject());
        assertTrue(session.status().signedIn);
        assertEquals("google:" + SUB, session.verifiedAccountId());
        assertEquals(200, session.request("GET", "main", null).status);
        assertEquals(200, session.requestVault("GET", "vault/status", null).status);
        GoogleSyncSession.GatewayBrokerExchange exchange = session.gatewayTokenExchange();
        assertEquals(200, exchange.response.status);
        assertTrue(exchange.bearerEchoedBy(access(102)));

        assertEquals(list("POST /auth/app/refresh", "GET /app/me", "GET /app/settings/main", "GET /app/vault/status", "POST /app/gateway/token"),
                paths());
        assertEquals("Bearer " + access(102), backend.requests.get(4).authorization);
        assertEquals(1, signIn.interactive);
        assertEquals(1, backend.refreshes);
    }

    @Test
    public void anExpiredAccessTokenIsRefreshedSilentlyAndTheNewPairIsStoredBeforeItIsSpent() throws Exception {
        signIn(3600);
        backend.requests.clear();
        now += 840; // the margin: from here the access token is refreshed first
        store.log.clear();

        assertEquals(200, session.request("GET", "main", null).status);

        assertEquals(list("POST /auth/app/refresh", "GET /app/settings/main"), paths());
        Sent refreshRequest = backend.requests.get(0);
        assertNull("the refresh exchange carries no bearer: the token is the credential", refreshRequest.authorization);
        assertEquals("{\"refresh_token\":\"" + refresh(101) + "\"}", refreshRequest.body);
        assertEquals("application/json", refreshRequest.header("Content-Type"));
        assertEquals(access(102), stored().accessToken);
        assertEquals(refresh(102), stored().refreshToken);
        assertEquals("Bearer " + access(102), backend.requests.get(1).authorization);
        assertEquals(Collections.singletonList("GET /app/settings/main Bearer " + access(102)), backend.seen);
        // The refresh answered, and only then was the new pair written: nothing can spend a pair that is not stored.
        assertEquals(list("refresh", "session-written"), store.log);
        assertEquals(1, signIn.interactive);
        assertTrue(session.status().signedIn);

        // A second request inside the new lifetime spends it without refreshing again.
        assertEquals(200, session.request("GET", "main", null).status);
        assertEquals(1, backend.refreshes);
    }

    @Test
    public void aRefreshedIdentityCacheIsNotBoundedByTheDeadIdToken() throws Exception {
        signIn(3600);
        now += 7200;
        assertEquals("google:" + SUB, session.verifiedAccountId());
        assertEquals("google:" + SUB, session.verifiedAccountId());
        assertEquals(1, count("/app/me"));
        now += GoogleSyncSession.VERIFIED_IDENTITY_TTL_SECONDS + 1;
        assertEquals("google:" + SUB, session.verifiedAccountId());
        assertEquals(2, count("/app/me"));
    }

    // --- refresh failures -------------------------------------------------------

    @Test
    public void aRefusedRefreshSignsOutAndTheIdTokenDoesNotResurrectIt() throws Exception {
        signIn(3600);
        now += 900;
        backend.refresh = 999; // revoked, or replayed: the backend knows another token

        try {
            session.request("GET", "main", null);
            fail("a refused refresh is a lost session");
        } catch (SyncAuthException expected) {
            assertEquals(SyncAuthException.NOT_SIGNED_IN, expected.code);
            assertEquals(GoogleSyncSession.SIGNED_OUT_MESSAGE, expected.getMessage());
        }
        assertEquals(list("POST /auth/app/session", "POST /auth/app/refresh"), paths());
        assertNull(store.idToken);
        assertNull(store.session);
        assertFalse(session.status().signedIn);
        assertEquals(0, backend.requests.stream().filter((sent) -> sent.path.startsWith("/app/")).count());
        try {
            session.currentAccountId();
            fail("nothing is left to open a server with");
        } catch (SyncAuthException expected) {
            assertEquals(SyncAuthException.NOT_SIGNED_IN, expected.code);
        }
        assertEquals(1, signIn.interactive);
    }

    @Test
    public void aRefreshThatCannotReachTheBackendIsNotASignOut() throws Exception {
        signIn(3600);
        now += 3600 + 900;
        backend.offline = true;
        try {
            session.request("GET", "main", null);
            fail("offline is offline");
        } catch (SyncAuthException expected) {
            assertEquals(SyncAuthException.NETWORK, expected.code);
            assertEquals(GoogleSyncSession.NETWORK_MESSAGE, expected.getMessage());
        }
        assertEquals("the session is kept for the retry", access(101), stored().accessToken);
        assertEquals(backend.idToken, store.idToken);
        assertTrue(session.status().signedIn);

        // An attempt that ended without a verdict is sent again at once, for the
        // backend's leeway; then the refresh is left alone until the pause is over.
        long attempts = count("/auth/app/refresh");
        assertEquals("asked again at once, as a lost answer would need", GoogleSyncSession.REFRESH_ATTEMPTS, attempts);
        backend.offline = false;
        now += 10;
        try {
            session.request("GET", "main", null);
            fail("still inside the retry pause");
        } catch (SyncAuthException expected) {
            assertEquals(SyncAuthException.NETWORK, expected.code);
        }
        assertEquals("inside the pause the backend is not asked again", attempts, count("/auth/app/refresh"));
        now += GoogleSyncSession.REFRESH_RETRY_BACKOFF_SECONDS;
        assertEquals(200, session.request("GET", "main", null).status);
        assertEquals(attempts + 1, count("/auth/app/refresh"));
        assertEquals(access(102), stored().accessToken);
    }

    @Test
    public void aSignOutWhileARefreshAnswerIsInFlightEndsTheSessionTheBackendJustRotated() throws Exception {
        signIn(3600);
        now += 900;
        backend.rotated = new CountDownLatch(1);
        backend.answerReleased = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> syncing = pool.submit(() -> session.request("GET", "main", null).status);
            assertTrue("the backend rotated, and its answer is still on the way", backend.rotated.await(10, TimeUnit.SECONDS));
            Future<?> signingOut = pool.submit(() -> {
                try {
                    session.signOut();
                } catch (SyncAuthException error) {
                    throw new IllegalStateException(error);
                }
                return null;
            });
            // The sign-out must wait for that answer rather than end a pair the
            // rotation has already retired.
            backend.answerReleased.countDown();
            signingOut.get(10, TimeUnit.SECONDS);
            assertEquals(Integer.valueOf(200), syncing.get(10, TimeUnit.SECONDS));
        } finally {
            backend.answerReleased.countDown();
            pool.shutdownNow();
        }
        assertEquals("the logout carried the pair the rotation had just issued, not the retired one",
                "Bearer " + access(102), backend.requests.stream().filter((sent) -> sent.path.equals("/app/logout"))
                        .findFirst().orElseThrow().authorization);
        assertEquals(1, backend.logouts);
        assertFalse(session.status().signedIn);
    }

    @Test
    public void aSignInThatLandsWhileTheSignOutIsStillRevokingIsTheNewerIntentAndStays() throws Exception {
        signIn(3600);
        String signedOutToken = store.idToken;
        backend.logoutHeld = new CountDownLatch(1);
        backend.logoutReleased = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> signingOut = pool.submit(() -> {
                try {
                    session.signOut();
                } catch (SyncAuthException error) {
                    throw new IllegalStateException(error);
                }
                return null;
            });
            assertTrue("the old session's revoke is on its way", backend.logoutHeld.await(10, TimeUnit.SECONDS));
            now += 10;
            signIn(3600); // a newer intent, while the sign-out still waits for the backend
            backend.logoutReleased.countDown();
            signingOut.get(10, TimeUnit.SECONDS);
        } finally {
            backend.logoutReleased.countDown();
            pool.shutdownNow();
        }
        assertEquals("the old session was still ended on the backend", 1, backend.logouts);
        assertTrue("the sign-in that came last is the one that stands", session.status().signedIn);
        assertNotEquals(signedOutToken, store.idToken);
        assertEquals(access(102), stored().accessToken);
    }

    @Test
    public void aRefreshWhoseAnswerWasLostIsAskedForAgainAtOnceInsideTheLeeway() throws Exception {
        signIn(3600);
        now += 900;
        backend.loseNextAnswer = true;

        assertEquals(200, session.request("GET", "main", null).status);
        assertEquals("the lost answer was asked for again at once", 2L, count("/auth/app/refresh"));
        assertEquals("both attempts carried the same token: the first retired it, the second is the retry",
                backend.refreshTokens.get(0), backend.refreshTokens.get(1));
        assertTrue(backend.refreshTokens.get(1).contains(secret(101)));
        assertEquals("the retry's pair is the one stored", access(103), stored().accessToken);
        assertEquals("Bearer " + access(103), backend.requests.get(backend.requests.size() - 1).authorization);
    }

    @Test
    public void aRefusedConnectionIsAskedAgainWithTheNextRequestNotAfterAPause() throws Exception {
        signIn(3600);
        now += 3600 + 900; // past the ID token too: there is no fallback bearer here
        backend.connectRefused = true;
        try {
            session.request("GET", "main", null);
            fail("offline is offline");
        } catch (SyncAuthException expected) {
            assertEquals(SyncAuthException.NETWORK, expected.code);
        }
        assertEquals("nothing reached the backend, so nothing was retired: one attempt", 1, backend.refreshes);
        assertEquals("the session is kept", access(101), stored().accessToken);

        backend.connectRefused = false;
        assertEquals("the network is back: the next request asks at once, no pause to wait out",
                200, session.request("GET", "main", null).status);
        assertEquals(2, backend.refreshes);
        assertEquals(access(102), stored().accessToken);
    }

    @Test
    public void aRefusedConnectionAfterAnAttemptThatMayHaveRetiredTheTokenIsStillAskedAgain() throws Exception {
        signIn(3600);
        now += 900;
        backend.loseNextAnswer = true; // attempt 1: the backend rotated, and its answer was lost
        backend.refreshFault = (attempt) -> attempt == 2 ? new java.net.ConnectException("Connection refused") : null;

        assertEquals(200, session.request("GET", "main", null).status);
        assertEquals("the first attempt retired the token and lost its answer: a refused socket after it ends nothing",
                GoogleSyncSession.REFRESH_ATTEMPTS, backend.refreshes);
        assertTrue("every attempt carried the token the first one retired, inside the backend's leeway",
                backend.refreshTokens.stream().allMatch((body) -> body.equals(backend.refreshTokens.get(0))));
        assertEquals(access(103), stored().accessToken);
    }

    @Test
    public void whileTheIdTokenIsStillValidAnUnreachableRefreshFallsBackToIt() throws Exception {
        signIn(3600);
        now += 900;
        backend.offlineRefreshOnly = true;

        assertEquals(200, session.request("GET", "main", null).status);

        // Asked again at once first (a lost answer would need it), then the ID token carries the request.
        List<String> expected = new ArrayList<>(List.of("POST /auth/app/session"));
        for (int attempt = 0; attempt < GoogleSyncSession.REFRESH_ATTEMPTS; attempt++) expected.add("POST /auth/app/refresh");
        expected.add("GET /settings/main");
        assertEquals(expected, paths());
        assertEquals("Bearer " + backend.idToken, backend.requests.get(expected.size() - 1).authorization);
        assertEquals(access(101), stored().accessToken);
        assertTrue(session.status().signedIn);
    }

    @Test
    public void aRateLimitedOrMalformedRefreshAnswerKeepsTheSession() throws Exception {
        signIn(3600);
        now += 3600 + 900; // past the ID token too: there is no fallback bearer here
        // 403 is in the list on purpose: only a 401 is the backend's verdict on
        // a session, so a proxy or a WAF that refuses must not sign out.
        String[] answers = {
                "{\"error\":\"rate_limited\"}",
                "{\"message\":\"Forbidden\"}",
                "{\"message\":\"Internal Server Error\"}",
                "{\"refresh_token\":\"garbage\",\"access_token\":\"nope\",\"expires_in\":900}",
                "{\"refresh_token\":\"psr_Z9y8X7w6V5u4T3s2R1q0Pon_" + secret(2) + "\",\"access_token\":\"psa_Z9y8X7w6V5u4T3s2R1q0Pon_" + secret(2) + "\",\"expires_in\":900}",
                "{\"refresh_token\":\"" + refresh(102) + "\",\"access_token\":\"" + access(102) + "\",\"expires_in\":"
                        + (AppSession.MAX_ACCESS_LIFETIME_SECONDS + 1) + "}",
                "not json",
        };
        int[] statuses = {429, 403, 502, 200, 200, 200, 200};
        for (int i = 0; i < answers.length; i++) {
            backend.refreshStatus = statuses[i];
            backend.refreshBody = answers[i];
            try {
                session.request("GET", "main", null);
                fail("a bad answer is not a session: " + answers[i]);
            } catch (SyncAuthException expected) {
                assertEquals(SyncAuthException.NETWORK, expected.code);
            }
            assertEquals(access(101), stored().accessToken);
            assertEquals(backend.idToken, store.idToken);
            assertTrue(session.status().signedIn);
            now += GoogleSyncSession.REFRESH_RETRY_BACKOFF_SECONDS;
        }
        assertEquals("the backend's answer is never trusted to be a pair", answers.length, backend.refreshes);
    }

    // --- a backend without session routes ----------------------------------------

    @Test
    public void aBackendWithoutSessionRoutesIsBackWhereTheIdTokenCarriesTheSignIn() throws Exception {
        signIn(3600);
        now += 900; // the access token needs a refresh; the ID token is still good
        backend.refreshMissing = true;
        backend.sessions = false;

        assertEquals(200, session.request("GET", "main", null).status);
        assertEquals(list("POST /auth/app/session", "POST /auth/app/refresh", "POST /auth/app/session", "GET /settings/main"), paths());
        assertEquals("the ID token carried it on the Google route", "Bearer " + backend.idToken,
                backend.requests.get(backend.requests.size() - 1).authorization);
        assertNull("the session is forgotten, not kept for a backend that has no routes for it", store.session);
        assertEquals("and the sign-in itself stays", backend.idToken, store.idToken);
        assertTrue(session.status().signedIn);
    }

    @Test
    public void withoutSessionRoutesAnExpiredIdTokenEndsTheSignInAsBefore() throws Exception {
        signIn(3600);
        now += 3600 + 900;
        backend.refreshMissing = true;
        backend.sessions = false;

        try {
            session.request("GET", "main", null);
            fail("a backend without sessions has no durable sign-in");
        } catch (SyncAuthException expected) {
            assertEquals(SyncAuthException.NOT_SIGNED_IN, expected.code);
        }
        assertEquals(list("POST /auth/app/session", "POST /auth/app/refresh"), paths());
        assertNull(store.session);
        assertNull(store.idToken);
        assertFalse(session.status().signedIn);
    }

    @Test
    public void a404OnTheSessionMeRouteForgetsTheSessionAndAsksWithTheIdToken() throws Exception {
        signIn(3600);
        now += 10; // the access token is still current: no refresh would tell
        backend.sessions = false;
        backend.appMeMissing = true;

        assertEquals(200, session.request("GET", null, null).status);
        assertEquals(list("POST /auth/app/session", "GET /app/me", "POST /auth/app/session", "GET /me"), paths());
        assertEquals("Bearer " + backend.idToken, backend.requests.get(3).authorization);
        assertNull(store.session);
        assertTrue(session.status().signedIn);
    }

    // --- a refused access token ---------------------------------------------------

    @Test
    public void aRefusedAccessTokenIsRenewedOnceAndTheRequestRetried() throws Exception {
        signIn(3600);
        backend.access = 500; // it died server-side: revoked or rotated by another holder

        assertEquals(200, session.request("GET", "main", null).status);

        assertEquals(list("POST /auth/app/session", "GET /app/settings/main", "POST /auth/app/refresh", "GET /app/settings/main"), paths());
        assertEquals("Bearer " + access(101), backend.requests.get(1).authorization);
        assertEquals("Bearer " + access(501), backend.requests.get(3).authorization);
        assertEquals(access(501), stored().accessToken);
        assertEquals(1, backend.refreshes);
    }

    @Test
    public void aRequestRefusedAgainAfterItsOneRenewalAnswersTheRefusalWithoutALoop() throws Exception {
        signIn(3600);
        backend.access = 500;
        backend.stealAfterRefresh = 777; // another holder rotates again right after this phone

        GoogleSyncSession.Response response = session.request("GET", "main", null);

        assertEquals(401, response.status);
        assertEquals(1, backend.refreshes);
        assertEquals(2, count("/app/settings/main"));
        assertEquals("the pair this phone did receive is what it keeps", access(501), stored().accessToken);
    }

    @Test
    public void aRefusedVaultProofIsNotRetried() throws Exception {
        signIn(3600);
        backend.access = 500;
        GoogleSyncSession.Response response = session.requestVault("POST", "vault/verify", "{\"auth\":\"AAAA\"}");
        assertEquals(401, response.status);
        assertEquals(0, backend.refreshes);
    }

    // --- sign-out ----------------------------------------------------------------

    @Test
    public void signOutEndsTheSessionOnTheBackendAndForgetsBothRecords() throws Exception {
        signIn(3600);
        now += 3600; // the access token is long expired; signing out still revokes
        backend.requests.clear();

        session.signOut();

        assertEquals(Collections.singletonList("POST /app/logout"), paths());
        assertEquals("Bearer " + access(101), backend.requests.get(0).authorization);
        assertNull(store.idToken);
        assertNull(store.session);
        assertFalse(session.status().signedIn);
        assertEquals(1, signIn.cleared);
        assertEquals(1, backend.logouts);
    }

    @Test
    public void signingOutOfflineStillSignsOut() throws Exception {
        signIn(3600);
        backend.offline = true;

        session.signOut();

        assertNull(store.idToken);
        assertNull(store.session);
        assertFalse(session.status().signedIn);
        assertEquals(1, signIn.cleared);
    }

    @Test
    public void signingInAsSomeoneElseReplacesTheSession() throws Exception {
        signIn(3600);
        String first = store.session;
        now += 100;
        signInAs("223958430858354529073", 3600);

        assertNotEquals(first, store.session);
        assertEquals("223958430858354529073", stored().subject);
        assertEquals(2L, count("/auth/app/session"));
        // The account that was signed in before has no session left on the backend.
        assertEquals("the previous account's session is ended", 1L, count("/app/logout"));
        assertEquals("Bearer " + access(101), backend.requests.get(1).authorization);
        assertEquals("the new account's session is a separate one", access(102), stored().accessToken);
        assertEquals(list("POST /auth/app/session", "POST /app/logout", "POST /auth/app/session"), paths());
    }

    // --- concurrency and hygiene ---------------------------------------------------

    @Test
    public void twoWorkersThatNeedARefreshAtOnceMakeOne() throws Exception {
        signIn(3600);
        now += 900;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        try {
            Future<Integer> a = pool.submit(() -> {
                go.await();
                return session.request("GET", "main", null).status;
            });
            Future<Integer> b = pool.submit(() -> {
                go.await();
                return session.request("GET", "main", null).status;
            });
            go.countDown();
            assertEquals(Integer.valueOf(200), a.get(10, TimeUnit.SECONDS));
            assertEquals(Integer.valueOf(200), b.get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals("one refresh rotates both tokens; a second would retire the first answer", 1, backend.refreshes);
        assertEquals(2, count("/app/settings/main"));
        assertEquals(access(102), stored().accessToken);
    }

    @Test
    public void noMessageStatusOrDescriptionEverCarriesAToken() throws Exception {
        List<Throwable> failures = new ArrayList<>();
        signIn(3600);
        now += 900;
        backend.offline = true;
        try { session.request("GET", "main", null); } catch (SyncAuthException failure) { failures.add(failure); }
        backend.offline = false;
        now += GoogleSyncSession.REFRESH_RETRY_BACKOFF_SECONDS;
        backend.refresh = 999;
        try { session.request("GET", "main", null); } catch (SyncAuthException failure) { failures.add(failure); }
        assertEquals(2, failures.size());
        assertEquals(SyncAuthException.NOT_SIGNED_IN, ((SyncAuthException) failures.get(1)).code);

        String everything = session.status().email + session.status().signedIn;
        for (Throwable failure : failures) everything += failure.getMessage() + " " + ((SyncAuthException) failure).detail + " " + failure;
        for (String secret : new String[] { refresh(101), access(101), secret(101), FAMILY, backend.idToken }) {
            assertFalse(everything.contains(secret));
        }
    }

    @Test
    public void anUnreadableSessionRecordIsIgnoredAndTheIdTokenCarriesOn() throws Exception {
        store.idToken = idToken(now + 3600);
        backend.idToken = store.idToken;
        store.session = "{\"refresh\":\"oops\"";
        backend.sessions = false;

        assertEquals(200, session.request("GET", "main", null).status);

        assertEquals("GET /settings/main", paths().get(1));
        assertEquals("Bearer " + backend.idToken, backend.requests.get(1).authorization);
    }

    // --- fakes ------------------------------------------------------------------

    private static final class Sent {
        final String method;
        final String path;
        final String authorization;
        final String body;
        private final Map<String, String> headers;

        Sent(String method, String path, Map<String, String> headers, String body) {
            this.method = method;
            this.path = path;
            this.authorization = headers.get("Authorization");
            this.headers = headers;
            this.body = body;
        }

        String header(String name) {
            return headers.get(name);
        }
    }

    /** The token store with the session record; {@code log} orders writes against requests. */
    private static final class SessionStore implements GoogleSyncSession.TokenStore {
        String idToken;
        String session;
        final List<String> log = new ArrayList<>();

        @Override public String read() { return idToken; }
        @Override public void write(String token) { idToken = token; log.add("write-id-token"); }
        @Override public void clear() { idToken = null; }
        @Override public String readSession() { return session; }
        @Override public void writeSession(String value) { session = value; log.add("session-written"); }
        @Override public void clearSession() { session = null; }
    }

    private static final class ScriptedSignIn implements GoogleSyncSession.SignInProvider {
        final Deque<String> tokens = new ArrayDeque<>();
        int interactive;
        int cleared;

        @Override public String obtainIdToken() throws SyncAuthException {
            interactive += 1;
            if (tokens.isEmpty()) throw new SyncAuthException(SyncAuthException.FAILED, "no scripted token");
            return tokens.removeFirst();
        }

        @Override public void clearCredentialState() { cleared += 1; }
    }

    /**
     * The sync backend with app sessions. {@code refresh} and {@code access}
     * are the numbers of the pair it last issued: that pair, and only it, is
     * accepted; every refresh issues the next one.
     */
    private final class Backend implements GoogleSyncSession.Transport {
        final List<Sent> requests = new ArrayList<>();
        /** "METHOD path bearer" for every /app route asked, as the store held it at that moment. */
        final List<String> seen = new ArrayList<>();
        String idToken;
        String sub = SUB;
        long refresh = 100;
        long access = 100;
        /** Another holder rotates again right after this phone's next refresh. */
        long stealAfterRefresh = -1;
        /** The rotation goes through, but its answer never reaches the phone. */
        boolean loseNextAnswer;
        /** The phone cannot even connect for a refresh. */
        boolean connectRefused;
        /** A fault to throw at a refresh attempt, by its number (the first is 1); null for none. */
        java.util.function.IntFunction<IOException> refreshFault;
        /** A logout answer held back: counted down once the request arrived, then awaited. */
        volatile CountDownLatch logoutHeld;
        volatile CountDownLatch logoutReleased;
        /** A deployment without app sessions: the routes do not exist. */
        boolean refreshMissing;
        boolean appMeMissing;
        /** A refresh answer held back after the backend rotated: counted down, then awaited. */
        volatile CountDownLatch rotated;
        volatile CountDownLatch answerReleased;
        /** The backend's leeway: how long a retired refresh token is still taken as a lost answer's retry. */
        static final long LEEWAY_SECONDS = 30L;
        String retiredToken;
        long retiredAt;
        /** The body of every refresh attempt, in order. */
        final List<String> refreshTokens = new ArrayList<>();
        boolean sessions = true;
        boolean offline;
        boolean offlineRefreshOnly;
        int refreshStatus = 200;
        String refreshBody;
        int refreshes;
        int logouts;
        private final Map<String, String> slots = new HashMap<>();

        @Override
        public GoogleSyncSession.Response send(String method, String url, Map<String, String> headers, String body)
                throws IOException {
            String path = url.substring(API.length());
            String authorization = headers.get("Authorization");
            requests.add(new Sent(method, path, headers, body));
            if (offline) throw new IOException("offline");
            if (offlineRefreshOnly && path.equals("/auth/app/refresh")) throw new IOException("offline");
            if (appMeMissing && path.equals("/app/me")) return new GoogleSyncSession.Response(404, "{\"message\":\"Not Found\"}");
            if (path.equals("/auth/app/session")) {
                if (!sessions) return new GoogleSyncSession.Response(404, "{\"message\":\"Not Found\"}");
                if (!("Bearer " + idToken).equals(authorization)) return new GoogleSyncSession.Response(401, "{\"message\":\"Unauthorized\"}");
                return new GoogleSyncSession.Response(201, "{\"token_id\":\"0123456789ab\",\"account_id\":\"google:" + sub + "\","
                        + pair().substring(1));
            }
            if (path.equals("/auth/app/refresh")) {
                refreshes += 1;
                refreshTokens.add(body);
                store.log.add("refresh");
                if (refreshMissing) return new GoogleSyncSession.Response(404, "{\"message\":\"Not Found\"}");
                if (connectRefused) throw new java.net.ConnectException("Connection refused");
                IOException fault = refreshFault == null ? null : refreshFault.apply(refreshes);
                if (fault != null) throw fault;
                if (refreshStatus != 200) return new GoogleSyncSession.Response(refreshStatus, "{\"error\":\"rate_limited\"}");
                if (refreshBody != null) return new GoogleSyncSession.Response(200, refreshBody);
                boolean current = presented(refresh(refresh)).equals(body);
                // The backend's leeway: the token the last rotation retired, just now.
                boolean retry = !current && presented(retiredToken).equals(body) && now - retiredAt <= LEEWAY_SECONDS;
                if (!current && !retry) {
                    return new GoogleSyncSession.Response(401, "{\"error\":\"invalid_token\"}");
                }
                // This call retires the presented token, or on a retry the one the lost answer carried.
                retiredToken = refresh(refresh);
                if (current) retiredAt = now; // a retry leaves the window where it started
                String answer = pair();
                if (rotated != null) {
                    rotated.countDown();
                    try {
                        answerReleased.await();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                if (loseNextAnswer) {
                    loseNextAnswer = false;
                    throw new IOException("Connection reset");
                }
                return new GoogleSyncSession.Response(200, answer);
            }
            if (path.equals("/app/logout")) {
                // As the backend does: only the session's current access token ends it.
                if (!("Bearer " + access(access)).equals(authorization)) {
                    return new GoogleSyncSession.Response(401, "{\"error\":\"invalid_token\"}");
                }
                if (logoutHeld != null) {
                    logoutHeld.countDown();
                    try {
                        logoutReleased.await();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                logouts += 1;
                return new GoogleSyncSession.Response(204, "");
            }
            boolean app = path.startsWith("/app/");
            if (app) {
                seen.add(method + " " + path + " " + authorization);
                if (!("Bearer " + access(access)).equals(authorization)) return new GoogleSyncSession.Response(401, "{\"error\":\"invalid_token\"}");
                path = path.substring("/app".length());
            } else if (!("Bearer " + idToken).equals(authorization)) {
                return new GoogleSyncSession.Response(401, "{\"message\":\"Unauthorized\"}");
            }
            if (method.equals("GET") && path.equals("/me")) {
                return new GoogleSyncSession.Response(200, "{\"sub\":\"" + sub + "\",\"email\":\"" + EMAIL + "\"}");
            }
            if (method.equals("POST") && path.equals("/gateway/token")) {
                String jwt = b64("{\"alg\":\"RS256\"}") + "." + b64("{\"aud\":\"pocketshell-gateway\"}") + ".c2ln";
                return new GoogleSyncSession.Response(200, "{\"token\":\"" + jwt + "\",\"token_type\":\"Bearer\",\"expires_in\":300,\"expires_at\":" + (now + 300) + "}");
            }
            if (path.startsWith("/settings/")) {
                String slot = path.substring("/settings/".length());
                if (method.equals("PUT")) {
                    slots.put(slot, body);
                    return new GoogleSyncSession.Response(200, "{\"slot\":\"" + slot + "\",\"version\":1}");
                }
                return new GoogleSyncSession.Response(200, "{\"slot\":\"" + slot + "\",\"version\":1,\"data\":\"e\"}");
            }
            if (method.equals("GET") && path.equals("/settings")) return new GoogleSyncSession.Response(200, "{\"slots\":[]}");
            if (method.equals("GET") && path.equals("/vault/status")) return new GoogleSyncSession.Response(200, "{\"status\":\"absent\"}");
            if (method.equals("POST") && path.equals("/vault/verify")) return new GoogleSyncSession.Response(200, "{\"ok\":true}");
            return new GoogleSyncSession.Response(404, "{\"message\":\"Not Found\"}");
        }

        private static String presented(String refreshToken) {
            return "{\"refresh_token\":\"" + refreshToken + "\"}";
        }

        /** Issue the next pair; from now on only it is accepted. */
        private String pair() {
            String pair = "{\"refresh_token\":\"" + refresh(refresh + 1) + "\",\"access_token\":\"" + access(access + 1)
                    + "\",\"token_type\":\"Bearer\",\"expires_in\":900,\"expires_at\":" + (now + 900) + "}";
            refresh += 1;
            access = stealAfterRefresh > 0 ? stealAfterRefresh : access + 1;
            return pair;
        }
    }
}
