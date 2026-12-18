package com.pocketshell.app;

import static org.junit.Assert.*;
import androidx.credentials.exceptions.GetCredentialCancellationException;
import androidx.credentials.exceptions.NoCredentialException;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** The production auth boundary must use registered native Google sign-in only. */
public final class GoogleSyncEnvironmentTest {
    @Before public void resetBefore() { GoogleSyncEnvironment.resetForTesting(); }
    @After public void resetAfter() { GoogleSyncEnvironment.resetForTesting(); }

    @Test public void productionSignInUsesCredentialManagerDirectly() {
        assertEquals(CredentialManagerSignIn.class, GoogleSyncEnvironment.signIn(() -> null).getClass());
    }

    @Test public void packagedFakeEdgesRemainExplicitAndPaired() {
        GoogleSyncSession.SignInProvider fake = new GoogleSyncSession.SignInProvider() {
            @Override public String obtainIdToken() { return "fixture"; }
            @Override public void clearCredentialState() { }
        };
        GoogleSyncEnvironment.installForTesting(activity -> fake,
                (method, url, headers, body) -> new GoogleSyncSession.Response(404, "{}"));
        assertSame(fake, GoogleSyncEnvironment.signIn(() -> null));
    }

    @Test public void nativeCancellationRemainsCancellationWithoutOpeningAnotherProvider() {
        SyncAuthException described = CredentialManagerSignIn.describe(
                new GetCredentialCancellationException("cancelled"), "com.pocketshell.app");
        assertEquals(SyncAuthException.CANCELLED, described.code);
    }

    @Test public void missingRegistrationNamesTheInstalledPackage() {
        SyncAuthException described = CredentialManagerSignIn.describe(
                new NoCredentialException("not set up"), "com.pocketshell.app");
        assertEquals(SyncAuthException.UNAVAILABLE, described.code);
        assertTrue(described.getMessage().contains("com.pocketshell.app"));
    }

    @Test public void backendAudienceStaysTheApprovedWebClient() {
        assertEquals("1035162854462-kkqius5o2ni136ed6l58iig5pdpeh4u6.apps.googleusercontent.com",
                GoogleSyncConfig.SERVER_CLIENT_ID);
    }

    /** pocketshell#3199: a fixture from before app sessions never sees the session negotiation. */
    @Test public void aFixtureWithoutAppSessionsIsNeverAskedForOne() throws Exception {
        java.util.List<String> seen = new java.util.ArrayList<>();
        GoogleSyncSession.Transport legacy = (method, url, headers, body) -> {
            seen.add(method + " " + url);
            return new GoogleSyncSession.Response(200, "{}");
        };
        GoogleSyncEnvironment.installForTesting(activity -> null, legacy);
        GoogleSyncSession.Transport transport = GoogleSyncEnvironment.transport(null);

        assertEquals(404, transport.send("POST", "https://sync.example.test" + GoogleSyncSession.SESSION_CREATE_PATH,
                java.util.Collections.emptyMap(), "{\"label\":\"x\"}").status);
        assertEquals("no such route, and the fixture was not asked", java.util.Collections.emptyList(), seen);
        assertEquals(200, transport.send("GET", "https://sync.example.test/me", java.util.Collections.emptyMap(), null).status);
        assertEquals(java.util.Collections.singletonList("GET https://sync.example.test/me"), seen);
    }

    @Test public void aFixtureAboutAppSessionsAnswersTheNegotiationItself() throws Exception {
        java.util.List<String> seen = new java.util.ArrayList<>();
        GoogleSyncSession.Transport sessions = new SessionFixture(seen);
        GoogleSyncEnvironment.installForTesting(activity -> null, sessions);
        assertSame(sessions, GoogleSyncEnvironment.transport(null));
        assertEquals(201, GoogleSyncEnvironment.transport(null).send("POST",
                "https://sync.example.test" + GoogleSyncSession.SESSION_CREATE_PATH, java.util.Collections.emptyMap(), null).status);
        assertEquals(java.util.Collections.singletonList("POST https://sync.example.test" + GoogleSyncSession.SESSION_CREATE_PATH), seen);
    }

    /** A journey fixture that opted into app sessions. */
    private static final class SessionFixture implements GoogleSyncSession.Transport, GoogleSyncEnvironment.AppSessionFixture {
        private final java.util.List<String> seen;

        SessionFixture(java.util.List<String> seen) {
            this.seen = seen;
        }

        @Override public GoogleSyncSession.Response send(String method, String url, java.util.Map<String, String> headers, String body) {
            seen.add(method + " " + url);
            return new GoogleSyncSession.Response(201, "{}");
        }
    }
}
