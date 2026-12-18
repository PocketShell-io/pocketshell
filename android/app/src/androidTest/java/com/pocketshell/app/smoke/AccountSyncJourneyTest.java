package com.pocketshell.app.smoke;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.webkit.WebView;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.pocketshell.app.GoogleSyncEnvironment;
import com.pocketshell.app.GoogleSyncSession;
import com.pocketshell.app.LegacyShellLaunch;
import com.pocketshell.app.MainActivity;
import com.pocketshell.app.SyncAuthException;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Issue #3020: Google sign-in and settings sync on the packaged APK.
 *
 * <p>Only the two edges a CI emulator cannot reach are faked, both installed
 * through {@link GoogleSyncEnvironment} before the activity starts: Google's
 * account chooser (a scripted ID token) and the sync API (an in-process
 * backend holding an encrypted slot). Everything between them is production:
 * the Capacitor plugin, the encrypted token store, the WebView's PBKDF2/AES-GCM
 * envelope, core's runSyncRound, the Account screen, and the home host picker.
 *
 * <p>The account starts with an envelope the DESKTOP client wrote; the phone
 * must read it, show its hosts, merge its own host in, survive another client
 * writing mid-sync, keep that client's desktop-only fields, and never expose
 * the ID token to the WebView, its storage, or logcat.
 *
 * <p>#3199 adds the sign-in's third edge: the backend's app session. Its
 * journey installs a fixture that issues sessions, an ID token whose hour is
 * ninety seconds, and asks the same question the phone did: is the user still
 * signed in once that hour has passed?
 */
@RunWith(AndroidJUnit4.class)
public final class AccountSyncJourneyTest {
    private static final String TAG = "PocketshellAccountSync";
    private static final long JS_TIMEOUT_SECONDS = 15;
    private static final long WAIT_TIMEOUT_MILLIS = 20_000;
    private static final long SYNC_TIMEOUT_MILLIS = 120_000;
    /** Unique marker in the fake ID token's signature; must never leave native code. */
    static final String TOKEN_SIGNATURE = "FAKEIDTOKEN3020SIGNATUREdoNotLeak";
    /** The app-session journey's own evidence line, apart from the sync journey's. */
    private static final String SESSION_TAG = "PocketshellAppSession";
    private static final String EMAIL = "phone-journey@example.com";
    private static final String PASSPHRASE = "correct horse battery staple";
    private static final String HOSTS_KEY = "pocketshell.android.hosts.v1";
    private static final String ACCOUNT_HOSTS_KEY = "pocketshell.sync.account-hosts.v1";
    private static final String SHARED_SETTINGS_KEY = "pocketshell.settings.v1";
    private static final String AUTH_PREFS = "pocketshell-sync-auth";

    /** Written by the desktop client's SyncCrypto.ts (see tests/unit/syncCrypto.test.ts). */
    private static final String DESKTOP_ENVELOPE = "{\"v\":1,\"kdf\":\"pbkdf2-sha256\",\"iter\":600000,"
            + "\"salt\":\"pqH7wTMSdf45pMlYo0Tfpw==\",\"iv\":\"/hOH2hHO8BXuAVIP\",\"ct\":\"o4m6kdyYvsiPjWDpp4ZihqDTmD9HAutBJLPbatZiS7rw4hGb8yQRd8Oygu"
            + "M5BTorSLja73RKmMbodf0qDOEVFFsdmGKMdqi4QKcQEr1l1ma2XwlQvCL9Bsko08gvH6FGFCdEW5id4dlT95pCu0AN"
            + "yLaR8zftF3v498aBuI/HvqAAAKVmwyQHrtF+GEDV/MwZnRn8KmHjxElOtsegXqZ5MA+48hIhZzMecMwBNLNVz/4=\"}";

    private ActivityScenario<MainActivity> scenario;
    private String runId;
    private ScreenshotGuard.Frame lastScreenshot;
    private FakeSyncBackend backend;
    private FakeGoogle google;

    @Before
    public void installFakeEdges() {
        runId = InstrumentationRegistry.getArguments().getString("screenshotRunId", "js3020-" + System.currentTimeMillis());
        assertTrue("screenshot run id must be path safe", runId.matches("[A-Za-z0-9][A-Za-z0-9_-]{2,48}"));
        backend = new FakeSyncBackend();
        google = new FakeGoogle();
        GoogleSyncEnvironment.installForTesting(activity -> google, backend);
        targetContext().deleteSharedPreferences(AUTH_PREFS);
    }

    @After
    public void restore() {
        if (scenario != null) {
            try {
                evalRaw("['" + HOSTS_KEY + "','" + ACCOUNT_HOSTS_KEY + "','" + SHARED_SETTINGS_KEY
                        + "'].forEach((key) => localStorage.removeItem(key)); 'reset'");
            } catch (Throwable ignored) {
                // The activity may already be gone after a failure.
            }
            scenario.close();
        }
        GoogleSyncEnvironment.resetForTesting();
        targetContext().deleteSharedPreferences(AUTH_PREFS);
    }

    @Test
    public void googleSignInSyncsDesktopHostsKeepsCrossClientFieldsAndSignOutClearsToken() throws Exception {
        assertTrue("packaged account journey runs on API 35+", Build.VERSION.SDK_INT >= 35);
        backend.seed(DESKTOP_ENVELOPE, 3);
        launchWithLocalHosts(new JSONArray()
                .put(savedHost("hetzner", "hetzner.phone.lan", 22, "alexey"))
                .put(savedHost("phone-box", "192.168.1.9", 2200, "me")));

        openAccountScreen();
        awaitJsTrue("document.querySelector('[data-testid=account-sync-status]')?.dataset.signedIn === 'false'"
                + " && !!document.querySelector('[data-testid=account-sign-in]:not([disabled])')");
        captureScreenshot("account-signed-out.png", "#account-settings-title");
        // #3047: startup and this screen both read the sign-in status. That read
        // must not create the encrypted record, or the installed-data migration
        // reports it as leftover 0.5.6 data on every signed-out phone.
        assertFalse("a signed-out status read must not create " + authPrefsFile(), authPrefsFile().exists());
        int baselineEntries = authPrefsEntryCount();
        assertEquals("signed out stores no token entry", 0, baselineEntries);

        tapDomCenter("[data-testid=account-sign-in]");
        awaitJsTrue("document.querySelector('[data-testid=account-sync-email]')?.textContent.includes("
                + JSONObject.quote(EMAIL) + ") === true");
        assertEquals("one interactive account chooser", 1, google.interactive.get());
        assertEquals("the token is stored as exactly one encrypted entry", baselineEntries + 1, authPrefsEntryCount());
        String prefsXml = authPrefsXml();
        assertFalse("the token is encrypted at rest", prefsXml.contains(TOKEN_SIGNATURE));
        assertFalse("the token payload is encrypted at rest", prefsXml.contains(EMAIL));
        assertNoTokenInWebView("after sign-in");
        awaitJsTrue("!!document.querySelector('[data-testid=account-sync-host-phone-box]')");
        captureScreenshot("account-signed-in.png", "[data-testid=account-sync-email]");

        // A wrong passphrase reads nothing and uploads nothing.
        setValue("[data-testid=account-sync-passphrase]", "not the passphrase");
        tapDomCenter("[data-testid=account-sync-now]");
        awaitSyncMessage("error");
        assertEquals("Wrong sync passphrase, or the account data is corrupted.", syncMessage());
        assertEquals("a wrong passphrase uploads nothing", 0, backend.puts.size());
        captureScreenshot("account-wrong-passphrase.png", "[data-testid=account-sync-message]");

        // Tick the phone's hosts (nothing has been read from the account yet,
        // so a phone-only host starts unticked), then sync for real.
        tapDomCenter("[data-testid=account-sync-select-phone-box]");
        awaitJsTrue("document.querySelector('[data-testid=account-sync-select-phone-box]')?.checked === true");
        tapDomCenter("[data-testid=account-sync-select-hetzner]");
        awaitJsTrue("document.querySelector('[data-testid=account-sync-select-hetzner]')?.checked === true");
        setValue("[data-testid=account-sync-passphrase]", PASSPHRASE);
        tapDomCenter("[data-testid=account-sync-now]");
        awaitSyncMessageText("ok", "Synced: 3 hosts in your account.");
        assertEquals(1, backend.puts.size());
        JSONArray firstUpload = decrypt(backend.puts.get(0).data).getJSONArray("hosts");
        assertEquals(List.of("phone-box", "hetzner", "bäckerei"), names(firstUpload));
        assertEquals("the phone's own address for a shared alias wins", "hetzner.phone.lan",
                firstUpload.getJSONObject(1).getString("hostname"));
        assertEquals("the desktop-only host is carried with its port", 2222, firstUpload.getJSONObject(2).getInt("port"));
        assertEquals("the upload is based on the pulled version", 3, backend.puts.get(0).baseVersion);
        awaitJsTrue("document.querySelector('[data-testid=account-sync-host-bäckerei]')?.dataset.where === 'account'");
        captureScreenshot("account-synced.png", "[data-testid=account-sync-message]");

        // Another client writes between the phone's pull and push: a desktop
        // directive on hetzner and a new host. The phone must re-pull, keep
        // both, and still win on its own field.
        backend.concurrentWrite = encrypt(new JSONObject().put("hosts", new JSONArray()
                .put(new JSONObject().put("name", "hetzner").put("hostname", "135.181.114.209").put("port", 22)
                        .put("user", "alexey").put("proxyJump", "bastion").put("identityFile", "~/.ssh/id_ed25519")
                        .put("futureDirective", new JSONObject().put("mode", "opaque")))
                .put(new JSONObject().put("name", "bäckerei").put("hostname", "höfn.internal").put("port", 2222).put("user", "root"))
                .put(new JSONObject().put("name", "web-box").put("hostname", "web.example.org").put("port", 22).put("user", "w"))
        ).toString());
        tapDomCenter("[data-testid=account-sync-now]");
        awaitSyncMessageText("ok", "Synced: 4 hosts in your account.");
        assertEquals("one conflict, one re-based upload", 1, backend.conflicts);
        JSONArray rebased = decrypt(backend.puts.get(backend.puts.size() - 1).data).getJSONArray("hosts");
        assertEquals(List.of("phone-box", "hetzner", "bäckerei", "web-box"), names(rebased));
        JSONObject hetzner = rebased.getJSONObject(1);
        assertEquals("hetzner.phone.lan", hetzner.getString("hostname"));
        assertEquals("the other client's jump host survives the phone's sync", "bastion", hetzner.getString("proxyJump"));
        assertEquals("~/.ssh/id_ed25519", hetzner.getString("identityFile"));
        assertEquals("unknown fields survive", "opaque", hetzner.getJSONObject("futureDirective").getString("mode"));
        for (FakeSyncBackend.Request request : backend.requests) {
            assertTrue("every sync request carried the native token: " + request.path, request.authorized);
        }
        assertNoTokenInWebView("after sync");

        // Hosts from the account are on the phone's home screen.
        pressBack();
        awaitRoute("settings");
        pressBack();
        awaitRoute("home");
        awaitJsTrue("[...document.querySelectorAll('[data-testid=synced-host-select] option')].map((o) => o.value).join(',')"
                + " === ',phone-box,hetzner,bäckerei,web-box'");
        setValue("[data-testid=synced-host-select]", "web-box");
        awaitJsTrue("document.querySelector('[data-testid=ssh-host]')?.value === 'web.example.org'"
                + " && document.querySelector('[data-testid=ssh-username]')?.value === 'w'"
                + " && document.querySelector('[data-testid=ssh-port]')?.value === '22'");
        captureScreenshot("home-synced-host.png", "[data-testid=synced-host-select]");

        // #3072: an untick is ONE-SHOT. Unticking web-box removes it from the
        // account once; when another device adds it back, the phone's next
        // untouched Sync now keeps it instead of deleting it again.
        openSettings();
        tapDomCenter("[data-testid=open-account-settings]");
        awaitRoute("settings-account");
        awaitJsTrue("document.querySelector('[data-testid=account-sync-select-web-box]')?.checked === true");
        setValue("[data-testid=account-sync-passphrase]", PASSPHRASE);
        tapDomCenter("[data-testid=account-sync-select-web-box]");
        awaitJsTrue("document.querySelector('[data-testid=account-sync-select-web-box]')?.checked === false");
        tapDomCenter("[data-testid=account-sync-now]");
        awaitSyncMessageText("ok", "Synced: 3 hosts in your account.");
        JSONArray afterUntick = decrypt(backend.puts.get(backend.puts.size() - 1).data).getJSONArray("hosts");
        assertEquals("the explicit untick removes web-box", List.of("phone-box", "hetzner", "bäckerei"), names(afterUntick));
        backend.writeElsewhere(encrypt(new JSONObject().put("hosts", new JSONArray(afterUntick.toString())
                .put(new JSONObject().put("name", "web-box").put("hostname", "web.example.org").put("port", 22).put("user", "w"))
        ).toString()));
        int uploadsBeforeReAdd = backend.puts.size();
        tapDomCenter("[data-testid=account-sync-now]");
        awaitSyncMessageText("ok", "Synced: 4 hosts in your account.");
        assertEquals(uploadsBeforeReAdd + 1, backend.puts.size());
        JSONArray afterReAdd = decrypt(backend.puts.get(backend.puts.size() - 1).data).getJSONArray("hosts");
        assertEquals("the spent untick does not delete the re-added host",
                List.of("phone-box", "hetzner", "bäckerei", "web-box"), names(afterReAdd));
        awaitJsTrue("document.querySelector('[data-testid=account-sync-select-web-box]')?.checked === true");
        captureScreenshot("account-untick-one-shot.png", "[data-testid=account-sync-message]");

        // Sign out removes the token and the cached account copy.
        awaitJsTrue("!!document.querySelector('[data-testid=account-sign-out]:not([disabled])')");
        tapDomCenter("[data-testid=account-sign-out]");
        awaitJsTrue("document.querySelector('[data-testid=account-sync-status]')?.dataset.signedIn === 'false'"
                + " && document.querySelector('[data-testid=account-sync-message]')?.dataset.kind === 'ok'");
        assertEquals("sign-out deletes the encrypted token entry", baselineEntries, authPrefsEntryCount());
        assertEquals("sign-out forgets the Credential Manager account", 1, google.cleared.get());
        assertEquals("the cached account copy is gone", "null", evalRaw("localStorage.getItem('" + ACCOUNT_HOSTS_KEY + "')"));
        captureScreenshot("account-after-sign-out.png", "[data-testid=account-sync-message]");
        int requestsBefore = backend.requests.size();
        pressBack();
        awaitRoute("settings");
        pressBack();
        awaitRoute("home");
        awaitJsTrue("document.querySelector('[data-testid=synced-host-select]') === null");
        assertEquals("signed out, nothing calls the sync service", requestsBefore, backend.requests.size());

        assertNoTokenInLogcat();
        Log.i(TAG, "EVIDENCE " + new JSONObject()
                .put("requests", backend.requests.size())
                .put("uploads", backend.puts.size())
                .put("conflicts", backend.conflicts)
                .put("finalHosts", new JSONArray(names(rebased))));
    }

    @Test
    public void unavailableGoogleSignInExplainsWhichPackageNeedsRegistering() throws Exception {
        assertTrue("packaged account journey runs on API 35+", Build.VERSION.SDK_INT >= 35);
        String packageName = targetContext().getPackageName();
        google.failure = new SyncAuthException(SyncAuthException.UNAVAILABLE,
                "Google sign-in is not available for " + packageName
                        + ". Add a Google account to this phone, or register this app's Android OAuth client"
                        + " (see docs/settings-sync.md).");
        launchWithLocalHosts(new JSONArray());
        // The pre-existing route: Settings → Advanced → Account & sync.
        openSettings();
        scrollIntoView("[data-testid=open-advanced-settings]");
        tapDomCenter("[data-testid=open-advanced-settings]");
        awaitRoute("settings-advanced");
        tapDomCenter("[data-testid=open-account-sync]");
        awaitRoute("settings-account");
        awaitJsTrue("!!document.querySelector('[data-testid=account-sign-in]:not([disabled])')");
        tapDomCenter("[data-testid=account-sign-in]");
        awaitSyncMessage("error");
        String message = syncMessage();
        assertTrue("the message names the package to register: " + message, message.contains(packageName));
        assertEquals("still signed out", "false",
                evalString("document.querySelector('[data-testid=account-sync-status]')?.dataset.signedIn"));
        assertEquals("nothing reached the sync service", 0, backend.requests.size());
        captureScreenshot("account-sign-in-unavailable.png", "[data-testid=account-sync-message]");
    }

    /**
     * #3199: the sign-in outlives the ID token's hour. Google's ID token has no
     * silent renewal on Android, so an hour after the interactive sign-in the
     * backend refused every sync and the phone signed the user out. The backend
     * now issues an app session right after that sign-in, and the phone pays
     * with it from then on, renewing its access token silently. Here the ID
     * token's hour is ninety seconds long, an access token may be spent for
     * fifteen, and the user opens the app again once the hour has passed. What
     * ends the sign-in is the user's own sign-out, or a session the owner
     * revoked on the server.
     *
     * <p>The hour is not shorter: the app spends an ID token only until a
     * minute before it expires, so a thirty-second one is refused from the
     * first sync. With ninety, a phone without a session still syncs inside
     * the hour and is signed out only after it — the reported defect, at the
     * reported moment, and where this journey goes red without the session.
     */
    @Test
    public void theSignInOutlivesTheIdTokenHourAndSignOutEndsTheSession() throws Exception {
        assertTrue("packaged account journey runs on API 35+", Build.VERSION.SDK_INT >= 35);
        FakeSessionBackend sessions = new FakeSessionBackend();
        sessions.seed(DESKTOP_ENVELOPE, 3);
        google = new FakeGoogle(90);
        GoogleSyncEnvironment.installForTesting(activity -> google, sessions);
        launchWithLocalHosts(new JSONArray().put(savedHost("phone-box", "192.168.1.9", 2200, "me")));

        openAccountScreen();
        awaitJsTrue("document.querySelector('[data-testid=account-sync-status]')?.dataset.signedIn === 'false'"
                + " && !!document.querySelector('[data-testid=account-sign-in]:not([disabled])')");
        int baselineEntries = authPrefsEntryCount();
        assertEquals("signed out stores no token entry", 0, baselineEntries);

        // The interactive sign-in opens the app session: the backend issues it
        // for the ID token, and the phone keeps it in the encrypted sign-in record.
        tapDomCenter("[data-testid=account-sign-in]");
        awaitJsTrue("document.querySelector('[data-testid=account-sync-email]')?.textContent.includes("
                + JSONObject.quote(EMAIL) + ") === true");
        assertEquals("one interactive account chooser", 1, google.interactive.get());
        awaitBackend(() -> sessions.count("POST", "/auth/app/session") == 1, "the session being opened");
        assertEquals("the session is stored next to the ID token, as one more encrypted entry",
                baselineEntries + 2, authPrefsEntryCount());
        assertFalse("the session is encrypted at rest", authPrefsXml().contains(FakeSessionBackend.FAMILY));
        assertNoSessionInWebView("after sign-in", sessions);

        // A sync inside the hour, paid with the session's access token.
        setValue("[data-testid=account-sync-passphrase]", PASSPHRASE);
        tapDomCenter("[data-testid=account-sync-now]");
        awaitSyncMessage("ok");
        assertEquals(1, sessions.puts.size());
        assertPaidWithTheAccessToken(sessions, 0, "after the sign-in");

        // Another device adds a host while the hour passes. From the ID token's
        // expiry on, the backend refuses it, as Google's authorizer would.
        int accountHosts = decrypt(sessions.account()).getJSONArray("hosts").length();
        sessions.writeElsewhere(encrypt(new JSONObject().put("hosts", new JSONArray(decrypt(sessions.account()).getJSONArray("hosts").toString())
                .put(new JSONObject().put("name", "web-box").put("hostname", "web.example.org").put("port", 22).put("user", "w"))).toString()));
        long expiryDeadline = SystemClock.uptimeMillis() + 180_000;
        while (!google.idTokenExpired()) {
            assertTrue("the ID token never expired", SystemClock.uptimeMillis() < expiryDeadline);
            Thread.sleep(250);
        }
        Thread.sleep(1_000);
        int afterTheHour = sessions.requests.size();

        // After the hour the user opens the app again: still signed in, no
        // account chooser, and the host the other device added arrives.
        scenario.close();
        launchWithLocalHosts(new JSONArray().put(savedHost("phone-box", "192.168.1.9", 2200, "me")));
        openAccountScreen();
        awaitJsTrue("document.querySelector('[data-testid=account-sync-email]')?.textContent.includes("
                + JSONObject.quote(EMAIL) + ") === true");
        setValue("[data-testid=account-sync-passphrase]", PASSPHRASE);
        tapDomCenter("[data-testid=account-sync-now]");
        awaitSyncMessageText("ok", "Synced: " + (accountHosts + 1) + " hosts in your account.");
        awaitJsTrue("!!document.querySelector('[data-testid=account-sync-host-web-box]')");
        assertEquals("no Google UI again", 1, google.interactive.get());
        assertEquals("still signed in", "true",
                evalString("document.querySelector('[data-testid=account-sync-status]')?.dataset.signedIn"));
        assertPaidWithTheAccessToken(sessions, afterTheHour, "after the hour");
        assertTrue("the access token was renewed silently on the way: " + sessions.refreshes, sessions.refreshes >= 1);
        assertNoSessionInWebView("after the hour", sessions);
        captureScreenshot("account-session-after-the-hour.png", "[data-testid=account-sync-message]");

        // Sign-out ends the session on the backend too, and forgets it on the phone.
        awaitJsTrue("!!document.querySelector('[data-testid=account-sign-out]:not([disabled])')");
        tapDomCenter("[data-testid=account-sign-out]");
        awaitJsTrue("document.querySelector('[data-testid=account-sync-status]')?.dataset.signedIn === 'false'");
        assertEquals("sign-out ends the session on the backend", 1, sessions.logouts);
        assertEquals("the session is ended with its own access token", FakeSessionBackend.ACCESS_TOKEN,
                sessions.logoutCredential());
        assertEquals("sign-out deletes the encrypted entries", baselineEntries, authPrefsEntryCount());
        assertEquals("sign-out forgets the Credential Manager account", 1, google.cleared.get());

        // A session the owner revoked on the server ends the same way. The next
        // request that needs it has nothing to renew with, and the phone is
        // signed out; what the phone saved on its own is not the session's to take.
        awaitJsTrue("!!document.querySelector('[data-testid=account-sign-in]:not([disabled])')");
        tapDomCenter("[data-testid=account-sign-in]");
        awaitJsTrue("document.querySelector('[data-testid=account-sync-email]')?.textContent.includes("
                + JSONObject.quote(EMAIL) + ") === true");
        assertEquals("a second sign-in is a second account chooser", 2, google.interactive.get());
        awaitBackend(() -> sessions.count("POST", "/auth/app/session") == 2, "the second session being opened");
        int refreshesBeforeRevoke = sessions.refreshes;
        sessions.revoke();
        setValue("[data-testid=account-sync-passphrase]", PASSPHRASE);
        tapDomCenter("[data-testid=account-sync-now]");
        awaitJsTrue("document.querySelector('[data-testid=account-settings-screen]')?.dataset.syncBusy === 'idle'"
                + " && document.querySelector('[data-testid=account-sync-status]')?.dataset.signedIn === 'false'");
        assertEquals("the phone tried once to renew the revoked session, and was refused",
                refreshesBeforeRevoke + 1, sessions.refreshes);
        assertEquals("a refused renewal leaves nothing stored", baselineEntries, authPrefsEntryCount());
        assertTrue("the hosts saved on this phone are kept",
                evalString("localStorage.getItem('" + HOSTS_KEY + "')").contains("phone-box"));
        captureScreenshot("account-session-revoked.png", "[data-testid=account-sync-message]");

        assertNoTokenInLogcat();
        assertNoSessionInLogcat(sessions);
        Log.i(SESSION_TAG, "EVIDENCE " + new JSONObject()
                .put("requests", sessions.requests.size())
                .put("uploads", sessions.puts.size())
                .put("refreshes", sessions.refreshes)
                .put("logouts", sessions.logouts)
                .put("hostsAfterTheHour", accountHosts + 1));
    }

    // ---- journey steps ------------------------------------------------------

    private void launchWithLocalHosts(JSONArray hosts) throws Exception {
        scenario = ActivityScenario.launch(LegacyShellLaunch.intent());
        awaitJsTrue("document.querySelector('[data-testid=build-status]')?.dataset.state === 'verified'", 45_000);
        // location.reload() only schedules the navigation: the old document
        // keeps answering evaluateJavascript (build check verified, Back ready,
        // Settings button present) until the new one commits, which on a
        // starved emulator takes seconds. Tag the old document so the wait
        // below can only pass on the reloaded one (#3034): without it the
        // Settings tap landed on the outgoing page and was lost.
        String staleDocument = "reload-" + SystemClock.uptimeMillis();
        evalRaw("window.__pocketshellStaleDocument = " + JSONObject.quote(staleDocument) + ";"
                + "localStorage.removeItem('" + ACCOUNT_HOSTS_KEY + "'); localStorage.removeItem('" + SHARED_SETTINGS_KEY + "');"
                + "localStorage.setItem('" + HOSTS_KEY + "', " + JSONObject.quote(hosts.toString()) + "); 'seeded'");
        // Wait for the storage write's callback before navigating. A reload
        // can cancel evaluateJavascript callbacks from the outgoing document;
        // do not turn that expected cancellation into a failed readiness check.
        scenario.onActivity(activity -> findWebView(activity.getWindow().getDecorView()).reload());
        String ready = "window.__pocketshellStaleDocument !== " + JSONObject.quote(staleDocument)
                + " && document.readyState === 'complete'"
                + " && document.querySelector('[data-testid=build-status]')?.dataset.state === 'verified'"
                + " && localStorage.getItem('" + ACCOUNT_HOSTS_KEY + "') === null";
        long deadline = SystemClock.uptimeMillis() + 45_000;
        String last = null;
        while (SystemClock.uptimeMillis() < deadline) {
            last = evalRawBounded(ready, Math.min(1_000, deadline - SystemClock.uptimeMillis()));
            if ("true".equals(last)) return;
            Thread.sleep(100);
        }
        throw new AssertionError("The reloaded document never became verified (last: " + last + ")");
    }

    private void openSettings() throws Exception {
        awaitJsTrue("document.querySelector('.app-shell')?.dataset.backButtonReady === 'true'"
                + " && document.querySelector('.app-shell')?.dataset.route === 'home'"
                + " && !!document.querySelector('[aria-label=Settings]')");
        tapDomCenter("[aria-label=Settings]");
        awaitRoute("settings");
    }

    private void openAccountScreen() throws Exception {
        openSettings();
        scrollIntoView("[data-testid=open-account-settings]");
        tapDomCenter("[data-testid=open-account-settings]");
        awaitRoute("settings-account");
        awaitJsTrue("!!document.querySelector('#account-settings-title')");
    }

    private void awaitSyncMessage(String kind) throws Exception {
        awaitJsTrue("document.querySelector('[data-testid=account-settings-screen]')?.dataset.syncBusy === 'idle'"
                + " && document.querySelector('[data-testid=account-sync-message]')?.dataset.kind === " + JSONObject.quote(kind),
                SYNC_TIMEOUT_MILLIS);
    }

    private void awaitSyncMessageText(String kind, String text) throws Exception {
        awaitJsTrue("document.querySelector('[data-testid=account-settings-screen]')?.dataset.syncBusy === 'idle'"
                + " && document.querySelector('[data-testid=account-sync-message]')?.dataset.kind === " + JSONObject.quote(kind)
                + " && document.querySelector('[data-testid=account-sync-message]')?.textContent.trim() === " + JSONObject.quote(text),
                SYNC_TIMEOUT_MILLIS);
    }

    private String syncMessage() throws Exception {
        return evalString("document.querySelector('[data-testid=account-sync-message]')?.textContent.trim()");
    }

    private void assertNoTokenInWebView(String when) throws Exception {
        String dump = evalString("JSON.stringify({local: Object.entries(localStorage), session: Object.entries(sessionStorage),"
                + " html: document.documentElement.outerHTML, cookie: document.cookie})");
        assertNotNull(dump);
        assertFalse("WebView state must not contain the ID token " + when, dump.contains(TOKEN_SIGNATURE));
        assertFalse("WebView state must not contain the token payload " + when, dump.contains(google.payloadSegment));
    }

    private void assertNoTokenInLogcat() throws Exception {
        String logcat = appLogcat();
        assertFalse("logcat must not contain the ID token", logcat.contains(TOKEN_SIGNATURE));
        assertFalse("logcat must not contain the token payload", logcat.contains(google.payloadSegment));
        assertFalse("logcat must not contain the sync passphrase", logcat.contains(PASSPHRASE));
    }

    /** logcat lines of this app's process only: another run's lines are not this run's evidence. */
    private String appLogcat() throws Exception {
        String pid = shell("pidof " + targetContext().getPackageName()).trim();
        assertTrue("the app process must be running: " + pid, pid.matches("\\d+"));
        String logcat = shell("logcat -d -v brief --pid=" + pid);
        assertTrue("same-run app logcat must be readable", !logcat.isEmpty());
        return logcat;
    }

    /** Neither the ID token nor any token of the app session reached the WebView or its storage. */
    private void assertNoSessionInWebView(String when, FakeSessionBackend sessions) throws Exception {
        assertNoTokenInWebView(when);
        String dump = evalString("JSON.stringify({local: Object.entries(localStorage), session: Object.entries(sessionStorage),"
                + " html: document.documentElement.outerHTML, cookie: document.cookie})");
        for (String token : sessions.tokens) {
            assertFalse("WebView state must not contain an app session token " + when, dump.contains(token));
        }
    }

    private void assertNoSessionInLogcat(FakeSessionBackend sessions) throws Exception {
        String logcat = appLogcat();
        for (String token : sessions.tokens) {
            assertFalse("logcat must not contain an app session token", logcat.contains(token));
        }
    }

    /**
     * From {@code from} on, every request was paid with the session's access
     * token, and there was one. The session's own creation and renewal under
     * {@code /auth/app/} are excluded: the ID token and the refresh token pay
     * for those.
     */
    private static void assertPaidWithTheAccessToken(FakeSessionBackend sessions, int from, String when) {
        List<FakeSessionBackend.Request> seen = new ArrayList<>();
        List<FakeSessionBackend.Request> all = new ArrayList<>(sessions.requests);
        for (int index = from; index < all.size(); index += 1) {
            if (!all.get(index).path().startsWith("/auth/app/")) seen.add(all.get(index));
        }
        assertFalse("the phone asked the backend nothing " + when, seen.isEmpty());
        for (FakeSessionBackend.Request request : seen) {
            assertEquals("every request " + when + " is paid with the access token: " + request,
                    FakeSessionBackend.ACCESS_TOKEN, request.credential());
        }
    }

    /** The sync backend answers in-process; a request is still made only once the app gets to it. */
    private void awaitBackend(Supplier<Boolean> condition, String what) throws Exception {
        long deadline = SystemClock.uptimeMillis() + WAIT_TIMEOUT_MILLIS;
        while (!condition.get()) {
            assertTrue("the sync backend never saw " + what, SystemClock.uptimeMillis() < deadline);
            Thread.sleep(100);
        }
    }

    private File authPrefsFile() {
        return new File(targetContext().getDataDir(), "shared_prefs/" + AUTH_PREFS + ".xml");
    }

    private String authPrefsXml() throws Exception {
        File file = authPrefsFile();
        return file.isFile() ? new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8) : "";
    }

    /**
     * Encrypted data entries in the prefs file (written synchronously by
     * commit()), excluding the two Tink keysets EncryptedSharedPreferences
     * stores alongside them under its reserved names.
     */
    private int authPrefsEntryCount() throws Exception {
        Matcher matcher = Pattern.compile("<string name=\"([^\"]*)\"").matcher(authPrefsXml());
        int count = 0;
        while (matcher.find()) {
            if (!matcher.group(1).startsWith("__androidx_security_crypto_encrypted_prefs_")) count += 1;
        }
        return count;
    }

    private static JSONObject savedHost(String name, String hostname, int port, String user) throws Exception {
        return new JSONObject().put("name", name).put("hostname", hostname).put("port", port).put("user", user)
                .put("keyHandleId", "");
    }

    private static List<String> names(JSONArray hosts) throws Exception {
        List<String> names = new ArrayList<>();
        for (int index = 0; index < hosts.length(); index += 1) names.add(hosts.getJSONObject(index).getString("name"));
        return names;
    }

    // ---- independent crypto oracle (javax.crypto, not the WebView) -----------

    private static JSONObject decrypt(String envelope) throws Exception {
        JSONObject fields = new JSONObject(envelope);
        assertEquals(1, fields.getInt("v"));
        assertEquals("pbkdf2-sha256", fields.getString("kdf"));
        assertEquals("the phone writes the desktop's full-strength KDF", 600_000, fields.getInt("iter"));
        byte[] salt = Base64.getDecoder().decode(fields.getString("salt"));
        byte[] iv = Base64.getDecoder().decode(fields.getString("iv"));
        byte[] ct = Base64.getDecoder().decode(fields.getString("ct"));
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(salt, fields.getInt("iter")), new GCMParameterSpec(128, iv));
        return new JSONObject(new String(cipher.doFinal(ct), StandardCharsets.UTF_8));
    }

    private static String encrypt(String plaintext) throws Exception {
        SecureRandom random = new SecureRandom();
        byte[] salt = new byte[16];
        byte[] iv = new byte[12];
        random.nextBytes(salt);
        random.nextBytes(iv);
        int iterations = 100_000;
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key(salt, iterations), new GCMParameterSpec(128, iv));
        byte[] ct = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        return new JSONObject().put("v", 1).put("kdf", "pbkdf2-sha256").put("iter", iterations)
                .put("salt", Base64.getEncoder().encodeToString(salt))
                .put("iv", Base64.getEncoder().encodeToString(iv))
                .put("ct", Base64.getEncoder().encodeToString(ct)).toString();
    }

    private static SecretKeySpec key(byte[] salt, int iterations) throws Exception {
        // ASCII passphrase: every provider's char-to-byte conversion agrees.
        byte[] key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(new PBEKeySpec(PASSPHRASE.toCharArray(), salt, iterations, 256)).getEncoded();
        return new SecretKeySpec(key, "AES");
    }

    // ---- fake edges ----------------------------------------------------------

    /**
     * Google's account chooser: a scripted ID token for one account, a fresh
     * one on every sign-in, living an hour from then, or the {@code seconds} a
     * journey gives it (#3199).
     */
    static final class FakeGoogle implements GoogleSyncSession.SignInProvider {
        final AtomicInteger interactive = new AtomicInteger();
        final AtomicInteger cleared = new AtomicInteger();
        private final long idTokenSeconds;
        volatile String token;
        volatile String payloadSegment;
        private volatile long expiresAtEpochSeconds;
        volatile SyncAuthException failure;

        FakeGoogle() {
            this(3600L);
        }

        FakeGoogle(long idTokenSeconds) {
            this.idTokenSeconds = idTokenSeconds;
        }

        @Override
        public String obtainIdToken() throws SyncAuthException {
            interactive.incrementAndGet();
            if (failure != null) throw failure;
            synchronized (this) {
                expiresAtEpochSeconds = System.currentTimeMillis() / 1000L + idTokenSeconds;
                payloadSegment = b64url("{\"sub\":\"journey-sub-3020\",\"email\":\"" + EMAIL + "\",\"exp\":"
                        + expiresAtEpochSeconds + "}");
                token = b64url("{\"alg\":\"RS256\",\"typ\":\"JWT\"}") + "." + payloadSegment + "." + TOKEN_SIGNATURE;
                return token;
            }
        }

        /** The ID token's {@code exp} has passed: the backend's authorizer refuses it from here on. */
        synchronized boolean idTokenExpired() {
            return System.currentTimeMillis() / 1000L >= expiresAtEpochSeconds;
        }

        @Override
        public void clearCredentialState() {
            cleared.incrementAndGet();
        }

        private static String b64url(String json) {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * The pocketshell-sync API: one encrypted slot with an optimistic version,
     * the JWT authorizer reduced to "the Bearer token is the one Google
     * issued", and an optional other-client write landing just before a PUT.
     */
    final class FakeSyncBackend implements GoogleSyncSession.Transport {
        final class Request {
            final String method;
            final String path;
            final boolean authorized;

            Request(String method, String path, boolean authorized) {
                this.method = method;
                this.path = path;
                this.authorized = authorized;
            }
        }

        final class Put {
            final int baseVersion;
            final String data;

            Put(int baseVersion, String data) {
                this.baseVersion = baseVersion;
                this.data = data;
            }
        }

        final List<Request> requests = Collections.synchronizedList(new ArrayList<>());
        final List<Put> puts = Collections.synchronizedList(new ArrayList<>());
        volatile String concurrentWrite;
        volatile int conflicts;
        private String data;
        private int version;

        synchronized void seed(String envelope, int atVersion) {
            data = envelope;
            version = atVersion;
        }

        /** Another device writes the account on the current version. */
        synchronized void writeElsewhere(String envelope) {
            data = envelope;
            version += 1;
        }

        @Override
        public synchronized GoogleSyncSession.Response send(String method, String url, Map<String, String> headers, String body) {
            String path = url.replaceFirst("^https://[^/]+", "");
            boolean authorized = ("Bearer " + google.token).equals(headers.get("Authorization"));
            requests.add(new Request(method, path, authorized));
            if (!authorized) return new GoogleSyncSession.Response(401, "{\"message\":\"Unauthorized\"}");
            if (!"/settings/main".equals(path)) return new GoogleSyncSession.Response(404, "{\"message\":\"no route\"}");
            try {
                if ("GET".equals(method)) {
                    if (data == null) return new GoogleSyncSession.Response(404, "{\"message\":\"not found\"}");
                    return new GoogleSyncSession.Response(200, new JSONObject().put("slot", "main").put("version", version)
                            .put("data", data).toString());
                }
                JSONObject put = new JSONObject(body);
                if (concurrentWrite != null) {
                    data = concurrentWrite;
                    version += 1;
                    concurrentWrite = null;
                }
                if (put.getInt("version") != version) {
                    conflicts += 1;
                    return new GoogleSyncSession.Response(409, new JSONObject().put("message", "version conflict")
                            .put("currentVersion", version).toString());
                }
                puts.add(new Put(put.getInt("version"), put.getString("data")));
                data = put.getString("data");
                version += 1;
                return new GoogleSyncSession.Response(200, new JSONObject().put("slot", "main").put("version", version).toString());
            } catch (Exception error) {
                return new GoogleSyncSession.Response(400, "{\"message\":\"bad request\"}");
            }
        }
    }

    /**
     * The pocketshell-sync API with app sessions (#3199): the JWT authorizer
     * reduced to "the Bearer token is the one Google issued and its hour has
     * not passed", the session routes issuing rotating pairs, and the
     * {@code /app} mirror of the settings slot taking the access token the
     * backend itself issued. Only the last pair is current: a rotated-out
     * token is dead the moment its successor exists, and {@link #revoke()} ends
     * the session as its owner can.
     */
    final class FakeSessionBackend implements GoogleSyncSession.Transport, GoogleSyncEnvironment.AppSessionFixture {
        /** The family every token of this backend carries; it must never leave native code. */
        static final String FAMILY = "journeyAppSession0000000";
        static final String ACCESS_TOKEN = "access token";
        private static final String ID_TOKEN = "id token";
        /**
         * An access token lives this long; the phone renews one a minute before
         * it expires, so it may be spent for fifteen seconds. Every journey
         * crosses that line and must renew silently, as a phone does each
         * quarter hour.
         */
        private static final int ACCESS_TOKEN_SECONDS = 75;

        /** One request as the backend saw it: which route, and what paid for it. */
        record Request(String method, String path, String credential) {
        }

        record Put(int baseVersion, String data) {
        }

        final List<Request> requests = Collections.synchronizedList(new ArrayList<>());
        final List<Put> puts = Collections.synchronizedList(new ArrayList<>());
        /** Every token this backend issued, for the leak checks. */
        final List<String> tokens = Collections.synchronizedList(new ArrayList<>());
        int logouts;
        int refreshes;
        private boolean revoked;
        private String data;
        private int version;
        private int issued;
        private String refreshToken;
        private String accessToken;

        synchronized void seed(String envelope, int atVersion) {
            data = envelope;
            version = atVersion;
        }

        /** Another device writes the account on the current version. */
        synchronized void writeElsewhere(String envelope) {
            data = envelope;
            version += 1;
        }

        /** The owner ends the session on the server: nothing of it is current any more. */
        synchronized void revoke() {
            revoked = true;
        }

        /** The account as it stands, for a journey writing it from "another device". */
        synchronized String account() {
            return data;
        }

        int count(String method, String path) {
            int found = 0;
            synchronized (requests) {
                for (Request request : requests) {
                    if (request.method().equals(method) && request.path().equals(path)) found += 1;
                }
            }
            return found;
        }

        /** What paid for the last logout; null when there was none. */
        String logoutCredential() {
            synchronized (requests) {
                for (int index = requests.size() - 1; index >= 0; index -= 1) {
                    Request request = requests.get(index);
                    if (request.path().equals("/app/logout")) return request.credential();
                }
            }
            return null;
        }

        @Override
        public synchronized GoogleSyncSession.Response send(String method, String url, Map<String, String> headers, String body) {
            String path = url.replaceFirst("^https://[^/]+", "");
            String credential = credential(headers.get("Authorization"));
            requests.add(new Request(method, path, credential));
            switch (path) {
                case "/auth/app/session": {
                    if (!ID_TOKEN.equals(credential)) return refused();
                    return pair(201);
                }
                case "/auth/app/refresh": {
                    refreshes += 1;
                    if (revoked || refreshToken == null || !("{\"refresh_token\":\"" + refreshToken + "\"}").equals(body)) {
                        return new GoogleSyncSession.Response(401, "{\"error\":\"invalid_token\"}");
                    }
                    return pair(200);
                }
                case "/app/logout": {
                    logouts += 1;
                    return new GoogleSyncSession.Response(204, "");
                }
                default: {
                    boolean app = path.startsWith("/app/");
                    if (!(app ? ACCESS_TOKEN : ID_TOKEN).equals(credential)) return refused();
                    return settings(method, app ? path.substring("/app".length()) : path, body);
                }
            }
        }

        /** The settings slot: what the phone reads and writes, behind whichever authorizer paid. */
        private GoogleSyncSession.Response settings(String method, String route, String body) {
            if (!"/settings/main".equals(route)) return new GoogleSyncSession.Response(404, "{\"message\":\"no route\"}");
            try {
                if ("GET".equals(method)) {
                    if (data == null) return new GoogleSyncSession.Response(404, "{\"message\":\"not found\"}");
                    return new GoogleSyncSession.Response(200, new JSONObject().put("slot", "main").put("version", version)
                            .put("data", data).toString());
                }
                JSONObject put = new JSONObject(body);
                if (put.getInt("version") != version) {
                    return new GoogleSyncSession.Response(409, new JSONObject().put("message", "version conflict")
                            .put("currentVersion", version).toString());
                }
                puts.add(new Put(put.getInt("version"), put.getString("data")));
                data = put.getString("data");
                version += 1;
                return new GoogleSyncSession.Response(200, new JSONObject().put("slot", "main").put("version", version).toString());
            } catch (Exception error) {
                return new GoogleSyncSession.Response(400, "{\"message\":\"bad request\"}");
            }
        }

        /** Issue the next pair; from now on only its access token is current. */
        private GoogleSyncSession.Response pair(int status) {
            issued += 1;
            refreshToken = token("psr_", issued);
            accessToken = token("psa_", issued);
            tokens.add(refreshToken);
            tokens.add(accessToken);
            try {
                return new GoogleSyncSession.Response(status, new JSONObject().put("token_id", "journey-session-0001")
                        .put("account_id", "google:journey-sub-3020").put("refresh_token", refreshToken).put("access_token", accessToken)
                        .put("token_type", "Bearer").put("expires_in", ACCESS_TOKEN_SECONDS)
                        .put("expires_at", System.currentTimeMillis() / 1000L + ACCESS_TOKEN_SECONDS).toString());
            } catch (org.json.JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
        }

        private static String token(String prefix, int number) {
            return prefix + FAMILY + "_" + String.format(Locale.ROOT, "%043d", (long) number);
        }

        /** What paid for a request: the ID token while its hour lasts, the current access token, or nothing known. */
        private String credential(String authorization) {
            if (authorization == null) return "none";
            if (!revoked && accessToken != null && authorization.equals("Bearer " + accessToken)) return ACCESS_TOKEN;
            if (google.token != null && authorization.equals("Bearer " + google.token)) {
                return google.idTokenExpired() ? "expired ID token" : ID_TOKEN;
            }
            return "unknown";
        }

        private static GoogleSyncSession.Response refused() {
            return new GoogleSyncSession.Response(401, "{\"message\":\"Unauthorized\"}");
        }
    }

    // ---- WebView plumbing (same idiom as JsSettingsSupportJourneyTest) -------

    private void awaitRoute(String route) throws Exception {
        awaitJsTrue("document.querySelector('.app-shell')?.dataset.route === " + JSONObject.quote(route));
    }

    private void pressBack() {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
    }

    private void setValue(String selector, String value) throws Exception {
        evalString("(() => {const node=document.querySelector(" + JSONObject.quote(selector) + ");"
                + "if(!node)throw new Error('missing ' + " + JSONObject.quote(selector) + ");"
                + "node.value=" + JSONObject.quote(value) + ";node.dispatchEvent(new Event('input',{bubbles:true}));"
                + "node.dispatchEvent(new Event('change',{bubbles:true}));return 'set';})()");
    }

    private void scrollIntoView(String selector) throws Exception {
        String found = evalRaw("(() => {const element = document.querySelector(" + JSONObject.quote(selector) + ");"
                + "if (!element) return false; element.scrollIntoView({block:'center',inline:'nearest',behavior:'instant'});"
                + "return true;})()");
        assertEquals("WebView target must exist: " + selector, "true", found);
        awaitJsTrue("(() => {const r = document.querySelector(" + JSONObject.quote(selector) + ").getBoundingClientRect();"
                + "return r.width > 0 && r.height > 0 && r.top >= 0 && r.bottom <= innerHeight;})()");
    }

    private void tapDomCenter(String selector) throws Exception {
        scrollIntoView(selector);
        JSONObject point = new JSONObject(evalString("(() => {const element = document.querySelector("
                + JSONObject.quote(selector) + "); if (!element) return JSON.stringify({missing: true});"
                + "const rect = element.getBoundingClientRect();"
                + "return JSON.stringify({x: rect.left + rect.width / 2, y: rect.top + rect.height / 2,"
                + "top: rect.top, bottom: rect.bottom, viewportWidth: innerWidth, viewportHeight: innerHeight});})()"));
        assertFalse("WebView target element must exist: " + selector, point.optBoolean("missing"));
        AtomicReference<float[]> screen = new AtomicReference<>();
        scenario.onActivity(activity -> {
            WebView webView = findWebView(activity.getWindow().getDecorView());
            assertNotNull(webView);
            int[] location = new int[2];
            webView.getLocationOnScreen(location);
            float scale = webView.getWidth() / (float) point.optDouble("viewportWidth");
            float x = location[0] + (float) point.optDouble("x") * scale;
            float y = location[1] + (float) point.optDouble("y") * scale;
            Rect visible = new Rect();
            assertTrue(webView.getGlobalVisibleRect(visible));
            assertTrue("tap point must be on the visible WebView: " + selector, visible.contains(Math.round(x), Math.round(y)));
            screen.set(new float[] {x, y});
        });
        float[] xy = screen.get();
        PhysicalTap.tap(xy[0], xy[1]);
    }

    private void captureScreenshot(String name, String markerSelector) throws Exception {
        awaitJsTrue("(() => {const node = document.querySelector(" + JSONObject.quote(markerSelector) + ");"
                + " if (!node) return false; node.scrollIntoView({block:'nearest',behavior:'instant'});"
                + " const r = node.getBoundingClientRect(); return r.height > 0 && r.top >= 0 && r.bottom <= innerHeight;})()");
        ScreenshotGuard.Frame capture = null;
        for (int attempt = 0; attempt < 5; attempt += 1) {
            capture = renderedScreenshot(name);
            if (!capture.isStaleRelativeTo(lastScreenshot)) break;
            capture = null;
            Thread.sleep(400);
        }
        assertNotNull("screenshot " + name + " stayed byte-identical to the previous capture", capture);
        lastScreenshot = capture;
        writeScreenshot(name, capture.bytes);
    }

    private ScreenshotGuard.Frame renderedScreenshot(String name) throws Exception {
        CountDownLatch rendered = new CountDownLatch(1);
        scenario.onActivity(activity -> {
            WebView webView = findWebView(activity.getWindow().getDecorView());
            assertNotNull(webView);
            webView.postVisualStateCallback(SystemClock.uptimeMillis(), new WebView.VisualStateCallback() {
                @Override
                public void onComplete(long requestId) {
                    rendered.countDown();
                }
            });
        });
        assertTrue("WebView must render before " + name, rendered.await(JS_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        Thread.sleep(250);
        Bitmap bitmap = InstrumentationRegistry.getInstrumentation().getUiAutomation().takeScreenshot();
        assertNotNull("screenshot " + name, bitmap);
        byte[] contentDigest = ScreenshotGuard.computeContentDigest(bitmap);
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, encoded));
        bitmap.recycle();
        byte[] bytes = encoded.toByteArray();
        assertTrue("screenshot must contain rendered UI: " + name, bytes.length > 1024);
        return new ScreenshotGuard.Frame(bytes, contentDigest);
    }

    private void writeScreenshot(String name, byte[] bytes) throws Exception {
        ContentValues media = new ContentValues();
        media.put(MediaStore.Images.Media.DISPLAY_NAME, name);
        media.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
        media.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/PocketShell/JsAccountSync/" + runId);
        media.put(MediaStore.Images.Media.IS_PENDING, 1);
        Uri uri = targetContext().getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, media);
        assertNotNull("screenshot export uri", uri);
        try (OutputStream output = targetContext().getContentResolver().openOutputStream(uri)) {
            assertNotNull(output);
            output.write(bytes);
        }
        media.clear();
        media.put(MediaStore.Images.Media.IS_PENDING, 0);
        assertEquals(1, targetContext().getContentResolver().update(uri, media, null, null));
    }

    private void awaitJsTrue(String expression) throws Exception {
        awaitJsTrue(expression, WAIT_TIMEOUT_MILLIS);
    }

    private void awaitJsTrue(String expression, long timeoutMillis) throws Exception {
        long deadline = SystemClock.uptimeMillis() + timeoutMillis;
        String last = "<not evaluated>";
        while (SystemClock.uptimeMillis() < deadline) {
            last = JsVisibility.pollRaw(this::evalRaw, expression);
            if ("true".equals(last)) return;
            Thread.sleep(100);
        }
        String state = evalRaw("JSON.stringify({route: document.querySelector('.app-shell')?.dataset.route,"
                + " message: document.querySelector('[data-testid=account-sync-message]')?.textContent ?? null})");
        throw new AssertionError("JavaScript condition did not become true: " + expression + " (last: " + last + ", state: " + state + ")");
    }

    private String evalString(String expression) throws Exception {
        Object decoded = new JSONTokener(evalRaw(expression)).nextValue();
        return decoded == null || decoded == JSONObject.NULL ? null : decoded.toString();
    }

    private String evalRaw(String expression) throws Exception {
        String result = evalRawBounded(expression, JS_TIMEOUT_SECONDS * 1_000);
        assertNotNull("timed out evaluating WebView JavaScript", result);
        return result;
    }

    /** Null means this evaluation lost its callback, e.g. during navigation. */
    private String evalRawBounded(String expression, long timeoutMillis) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> result = new AtomicReference<>();
        scenario.onActivity(activity -> {
            WebView webView = findWebView(activity.getWindow().getDecorView());
            assertNotNull("the packaged activity must contain its WebView", webView);
            webView.evaluateJavascript(expression, value -> {
                result.set(value);
                latch.countDown();
            });
        });
        return latch.await(Math.max(1, timeoutMillis), TimeUnit.MILLISECONDS) ? result.get() : null;
    }

    private String shell(String command) throws Exception {
        android.os.ParcelFileDescriptor output = InstrumentationRegistry.getInstrumentation().getUiAutomation().executeShellCommand(command);
        try (java.io.InputStream input = new android.os.ParcelFileDescriptor.AutoCloseInputStream(output)) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private Context targetContext() {
        return InstrumentationRegistry.getInstrumentation().getTargetContext();
    }

    private static WebView findWebView(View view) {
        if (view instanceof WebView) return (WebView) view;
        if (view instanceof android.view.ViewGroup group) {
            for (int index = 0; index < group.getChildCount(); index++) {
                WebView child = findWebView(group.getChildAt(index));
                if (child != null) return child;
            }
        }
        return null;
    }
}
