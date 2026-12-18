package com.pocketshell.app;

import android.app.Activity;
import java.util.function.Supplier;

/**
 * Which Google sign-in and which network the sync plugin uses.
 *
 * <p>Production uses Android Credential Manager against the real sync API.
 * The installed package and signing certificate must be registered with Google.
 * Packaged
 * journeys run without a Google account or network, so they install a fake
 * sign-in provider and an in-process fake sync backend before the activity
 * starts. Everything between those two edges — encrypted token storage, the
 * plugin bridge, the WebView's encryption and core's sync round — is the
 * production code.
 */
public final class GoogleSyncEnvironment {
    /** Builds the sign-in provider for the activity hosting the plugin. */
    public interface SignInFactory {
        GoogleSyncSession.SignInProvider create(Supplier<Activity> activity);
    }

    private static volatile SignInFactory testSignIn;
    private static volatile GoogleSyncSession.Transport testTransport;

    private GoogleSyncEnvironment() {
    }

    /**
     * Replace Google and the sync API for a packaged journey. Both must be
     * supplied together so a journey can never reach the real backend with a
     * fake token, or real Google with a fake backend.
     */
    public static void installForTesting(SignInFactory signIn, GoogleSyncSession.Transport transport) {
        if (signIn == null || transport == null) throw new IllegalArgumentException("both test edges are required");
        testSignIn = signIn;
        testTransport = transport;
    }

    public static void resetForTesting() {
        testSignIn = null;
        testTransport = null;
    }

    /**
     * A fixture sync backend that issues app sessions (pocketshell#3199).
     *
     * <p>A fixture without this marker stands for a backend from before app
     * sessions: the phone's one request to open a session is answered "no
     * such route" before it reaches the fixture, exactly as the deployed
     * backend answered before #3199. The sign-in then keeps its ID-token
     * behaviour and the journey's own request accounting never sees the
     * negotiation. A journey about sessions implements this marker and
     * answers {@code POST /auth/app/session} itself.
     */
    public interface AppSessionFixture {
    }

    static GoogleSyncSession.SignInProvider signIn(Supplier<Activity> activity) {
        SignInFactory factory = testSignIn;
        if (factory != null) return factory.create(activity);
        return new CredentialManagerSignIn(activity, GoogleSyncConfig.SERVER_CLIENT_ID);
    }

    static GoogleSyncSession.Transport transport(android.content.Context context) {
        GoogleSyncSession.Transport transport = testTransport;
        if (transport == null) return HttpSyncTransport.forSync(context);
        if (transport instanceof AppSessionFixture) return transport;
        return (method, url, headers, body) -> url.endsWith(GoogleSyncSession.SESSION_CREATE_PATH)
                ? new GoogleSyncSession.Response(404, "{\"message\":\"Not Found\"}")
                : transport.send(method, url, headers, body);
    }
}
