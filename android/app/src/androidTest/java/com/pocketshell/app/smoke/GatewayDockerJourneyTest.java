package com.pocketshell.app.smoke;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;

import androidx.security.crypto.EncryptedSharedPreferences;
import androidx.security.crypto.MasterKey;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.pocketshell.app.GoogleSyncEnvironment;
import com.pocketshell.app.GoogleSyncSession;
import com.pocketshell.app.MainActivity;
import com.pocketshell.app.SharedShellLaunch;
import com.pocketshell.app.SyncAuthException;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.FixMethodOrder;
import org.junit.runners.MethodSorters;
import org.junit.runner.RunWith;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Packaged trusted-vault journeys through the real TLS gateway, enrolled agent,
 * private sshd, CLI, aplexer and PTY. Only Google and the native sync API edge
 * are faked; account slots are authenticated core-generated encrypted records.
 * The visible Google/unlock/server controls drive every normal connection.
 * The host-side controller records independent pin, login, session and file
 * evidence. NAME_ASCENDING deliberately runs the fresh-HOME creation case first
 * against a new per-run Docker host; both before/after inventories are checked.
 */
@RunWith(AndroidJUnit4.class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public final class GatewayDockerJourneyTest {
    private static final String TAG = "PocketshellGatewayLane";
    private static final long JS_TIMEOUT_SECONDS = 15;
    private static final long WAIT_TIMEOUT_MILLIS = 45_000;
    private static final String PASSPHRASE = "gateway lane passphrase";
    private static final String AUTH_PREFS = "pocketshell-sync-auth";
    private static final String HOSTS_KEY = "pocketshell.android.hosts.v1";
    private static final String SHARED_SETTINGS_KEY = "pocketshell.settings.v1";
    private static final String DEVICE_HOST = "gw-dev";
    private static final String MISSING_HOST = "gw-missing";
    private static final String VISIBLE_TERMINAL =
            "([...document.querySelectorAll('.xterm-rows')].find((n)=>n.offsetParent!==null)?.innerText ?? '')";
    private static final String VISIBLE_TEXTAREA =
            "[...document.querySelectorAll('.xterm')].find((n)=>n.offsetParent!==null)?.querySelector('.xterm-helper-textarea')";
    private static final String PICKER_ERROR = "(document.querySelector('.picker p.error')?.textContent ?? '').trim()";

    /** #2946: per-test dismiss-and-probe before each test's first injected input. */
    @Rule
    public final AndroidInputGuardRule inputGuard = new AndroidInputGuardRule();

    ActivityScenario<MainActivity> scenario;
    JSONObject hello;
    private FakeGoogle google;
    FakeSyncBackend backend;
    String run;
    private String phoneFingerprint;
    private final JSONArray previousDials = new JSONArray();

    @Before
    public void installFakeEdges() throws Exception {
        installFakeEdges(false);
    }

    void installFakeEdges(boolean preserveAccount) throws Exception {
        assertTrue("the gateway lane runs on API 35+", Build.VERSION.SDK_INT >= 35);
        run = requiredArgument("gatewayRunId");
        assertTrue("run id must be path safe", run.matches("[A-Za-z0-9][A-Za-z0-9_-]{2,48}"));
        hello = controller(new JSONObject().put("op", "hello"));
        String expiry = InstrumentationRegistry.getArguments().getString("gatewayFakeGoogleExpiry");
        google = expiry == null
                ? new FakeGoogle(hello.getString("sub"), hello.getString("email"))
                : new FakeGoogle(hello.getString("sub"), hello.getString("email"), Long.parseLong(expiry));
        backend = new FakeSyncBackend();
        backend.seed(encrypt(accountHosts().toString()));
        GoogleSyncEnvironment.installForTesting(activity -> google, backend);
        if (!preserveAccount) {
            for (String prefs : new String[]{AUTH_PREFS, "pocketshell-gateway-pairings", "pocketshell-trusted-host-revisions", "pocketshell_vault_device_v1"})
                clearFixturePreferences(prefs);
        }
    }

    /**
     * Keep the backing preferences and encryption keysets alive: the process-wide
     * native pairing store retains its encrypted preferences across activities.
     * Deleting a file evicts only Context's cache and leaves that retained object
     * serving the previous method's trust revision. Clearing through its editor
     * resets both retained readers and disk without weakening native rollback.
     */
    @SuppressWarnings("deprecation")
    private void clearFixturePreferences(String name) throws Exception {
        Context context = targetContext().getApplicationContext();
        SharedPreferences preferences;
        if (name.equals("pocketshell_vault_device_v1")) {
            preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE);
        } else {
            MasterKey key = new MasterKey.Builder(context)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build();
            preferences = EncryptedSharedPreferences.create(context, name, key,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM);
        }
        assertTrue("fixture preferences clear committed: " + name, preferences.edit().clear().commit());
        assertTrue("fixture preferences have no prior method records: " + name, preferences.getAll().isEmpty());
    }

    @After
    public void restore() throws Exception {
        restore(false);
    }

    void restore(boolean preserveAccount) throws Exception {
        try {
            // A failed refusal step must not leave the next test's host offline.
            if (!controller(new JSONObject().put("op", "presence")).optBoolean("online")) {
                controller(new JSONObject().put("op", "agent-start").put("phase", "restore"));
            }
        } finally {
            if (scenario != null) {
                try {
                    evalRaw("['" + HOSTS_KEY + "','" + SHARED_SETTINGS_KEY + "','pocketshell.trustedServers.v1'].forEach((key) => localStorage.removeItem(key)); 'reset'");
                } catch (Throwable ignored) {
                    // The activity may already be gone after a failure.
                }
                scenario.close();
            }
            GoogleSyncEnvironment.resetForTesting();
            if (!preserveAccount) clearFixturePreferences(AUTH_PREFS);
        }
    }

    /**
     * Every non-happy route is refused before any SSH login: a pin that is
     * not the host's key (sshd sees the bridged connection and ZERO userauth
     * attempts), a routing token the gateway cannot verify (4401), a device
     * the gateway does not know (4404), and an enrolled device whose agent is
     * offline (4503) — reported as offline, never as a sign-in failure. No
     * dial is ever made as plain SSH.
     */
    @Test
    public void refusesPinMismatchUnverifiedTokenUnknownAndOfflineDevicesBeforeAnyLogin() throws Exception {
        selectVariant("active");
        launchSignedInAndUnlocked();
        authorizeVault("authorize");

        // 1. 4401: the gateway cannot verify the routing token. First, so this
        // activity's native token cache holds no valid token to reuse.
        backend.signWithWrongKey = true;
        int mark = controller(new JSONObject().put("op", "mark")).getInt("mark");
        String error = dialExpectingError(DEVICE_HOST);
        assertEquals("4401 tells the user to sign in again", "Your sign-in expired — sign in again and retry.", error);
        JSONObject unauthorized = sshdSince(mark, "unauthorized-4401");
        assertEquals("a refused token never reaches sshd: " + unauthorized, 0, unauthorized.getInt("connections"));
        backend.signWithWrongKey = false;

        // 2. Valid authenticated descriptor carrying a pin that is not the host's.
        restartWithVariant("wrongPin");
        mark = controller(new JSONObject().put("op", "mark")).getInt("mark");
        error = dialExpectingError(DEVICE_HOST);
        assertTrue("a pin mismatch names the authenticated trust refusal: " + error,
                error.startsWith("The host's SSH key does not match the key this phone paired for that device."));
        assertFalse("a gateway dial never offers a trust prompt", exists("[data-testid=host-key-trust-gate]"));
        JSONObject mismatch = sshdSince(mark, "pin-mismatch");
        assertTrue("the mismatched dial reached the host's sshd through the gateway: " + mismatch,
                mismatch.getInt("connections") >= 1);
        assertEquals("a pin mismatch makes ZERO userauth attempts: " + mismatch, 0, mismatch.getJSONArray("userauth").length());
        screenshot("pin-mismatch");
        assertInstalledTrustedRevision(2);

        // The next isolated descriptor contains the unknown enrolled route.

        // 3. 4404: a device the gateway has never enrolled.
        restartWithVariant("missing");
        mark = controller(new JSONObject().put("op", "mark")).getInt("mark");
        error = dialExpectingError(MISSING_HOST);
        assertEquals("an unknown device is not registered", "That host is not registered on the gateway.", error);
        JSONObject notFound = sshdSince(mark, "not-found-4404");
        assertEquals(0, notFound.getInt("connections"));

        restartWithVariant("restoredPin");

        // 4. 4503: the enrolled device's agent is offline (the gateway's own presence says so).
        assertFalse(controller(new JSONObject().put("op", "agent-stop").put("phase", "offline")).optBoolean("online", true));
        mark = controller(new JSONObject().put("op", "mark")).getInt("mark");
        error = dialExpectingError(DEVICE_HOST);
        assertEquals("an offline device is reported as offline, not as a login failure",
                "The host is not connected to the gateway right now — check that its agent is running.", error);
        assertFalse("offline is not a sign-in failure: " + error, error.toLowerCase(java.util.Locale.ROOT).contains("sign"));
        screenshot("device-offline");
        assertInstalledTrustedRevision(3);
        JSONObject offline = sshdSince(mark, "offline-4503");
        assertEquals(0, offline.getInt("connections"));
        assertTrue(controller(new JSONObject().put("op", "agent-start").put("phase", "online-again")).optBoolean("online"));

        JSONArray dials = nativeDials();
        assertTrue("every refused route was a native gateway dial: " + dials, dials.length() >= 4);
        assertEveryDialWentThroughTheGateway(dials);
        assertNoRoutingTokenEscaped();
        Log.i(TAG, "GATEWAY_REFUSALS " + new JSONObject().put("dials", dials.length())
                .put("mints", backend.mints.size()).put("mismatch", mismatch).put("offline", offline));
    }

    /**
     * The happy path through the real gateway: the host's sessions are
     * listed, one is attached, typed into (the host's own file proves it),
     * resized (the host's `stty size` follows the pane), and after the tunnel
     * drops the controller re-dials through the gateway with a fresh token
     * and the same session keeps working.
     */
    @Test
    public void dialsTheEnrolledHostThroughTheGatewayListsAttachesTypesResizesAndReconnects() throws Exception {
        launchSignedInAndUnlocked();
        authorizeVault("authorize");

        int mark = controller(new JSONObject().put("op", "mark")).getInt("mark");
        tapHost(DEVICE_HOST);
        awaitJsTrue("!!document.querySelector('button[title=\"Back to hosts\"]') || " + PICKER_ERROR + " !== ''");
        assertEquals("the gateway dial connects", "", evalString(PICKER_ERROR));
        assertFalse("no trust prompt for a pinned gateway host", exists("[data-testid=host-key-trust-gate]"));
        JSONObject login = sshdSince(mark, "connect");
        assertTrue("the host accepted the decrypted vault key over the gateway: " + login,
                acceptedFingerprints(login).contains(phoneFingerprint));

        // The host's aplexer sessions, listed through the gateway.
        if (exists("button[aria-label=\"Back to sessions\"]")) click("button[aria-label=\"Back to sessions\"]");
        String folder = hello.getString("sessionFolder");
        awaitJsTrue("[...document.querySelectorAll('.dir-header')].some((n)=>n.textContent.includes(" + JSONObject.quote(folder) + "))");
        evalString("(() => {const row=[...document.querySelectorAll('.dir-header')].find((n)=>n.textContent.includes("
                + JSONObject.quote(folder) + ")); if(!row) throw new Error('no folder row'); "+ JsVisibility.clickNode("row", "folder row") + "return 'ok';})()");
        awaitJsTrue(VISIBLE_TERMINAL + ".includes('$')");

        // Terminal I/O: the shell runs what was typed; the host keeps its own copy.
        String io = "gwlane-io-" + run + ".txt";
        typeCommand("echo GWLANE_$((6*7))_" + run + " | tee ~/" + io);
        awaitJsTrue(VISIBLE_TERMINAL + ".includes('GWLANE_42')");
        assertEquals("GWLANE_42_" + run, hostFile(io, "io").trim());
        screenshot("terminal-io");

        // Resize: shrink the WebView; the pane refits and the host's PTY follows.
        int rowsBefore = visibleRows();
        String sizeBefore = "gwlane-size1-" + run + ".txt";
        typeCommand("stty size > ~/" + sizeBefore);
        int hostRowsBefore = hostRows(sizeBefore, "size-before");
        setWebViewHeightFraction(0.6f);
        awaitJsTrue("(() => {const r=[...document.querySelectorAll('.xterm-rows')].find((n)=>n.offsetParent!==null);"
                + " return !!r && r.children.length > 0 && r.children.length < " + rowsBefore + ";})()");
        // The shrink lands in more than one frame (a proportional frame, then the
        // refit to the final height, #3092): read the pane only once its row
        // count has held for several polls, so it is compared with the host
        // PTY's settled size, never an intermediate frame.
        int rowsAfter = settledVisibleRows();
        String sizeAfter = "gwlane-size2-" + run + ".txt";
        typeCommand("stty size > ~/" + sizeAfter);
        int hostRowsAfter = hostRows(sizeAfter, "size-after");
        if (rowsAfter != hostRowsAfter) {
            // If the pane's intermediate frame held through the initial settle window
            // on a slow runner (#3092), read the settled pane rows now that the host
            // has processed the resize.
            rowsAfter = settledVisibleRows();
        }
        setWebViewHeightFraction(1f);
        assertTrue("the host PTY shrank with the pane: " + hostRowsBefore + " -> " + hostRowsAfter
                + " (pane " + rowsBefore + " -> " + rowsAfter + ")", hostRowsAfter < hostRowsBefore);
        assertEquals("the host PTY has the pane's rows after the resize", rowsAfter, hostRowsAfter);

        // Reconnect: the tunnel drops; the controller (the one recovery owner)
        // re-dials through the gateway and the session keeps working.
        int dialsBefore = nativeDials().length();
        mark = controller(new JSONObject().put("op", "mark")).getInt("mark");
        assertTrue(controller(new JSONObject().put("op", "drop").put("phase", "reconnect")).optBoolean("dropped"));
        long deadline = SystemClock.uptimeMillis() + 90_000;
        while (nativeDials().length() <= dialsBefore && SystemClock.uptimeMillis() < deadline) Thread.sleep(250);
        assertTrue("the dropped tunnel was re-dialled", nativeDials().length() > dialsBefore);
        String after = "gwlane-reconnected-" + run + ".txt";
        long typedDeadline = SystemClock.uptimeMillis() + 90_000;
        String content = "";
        while (SystemClock.uptimeMillis() < typedDeadline) {
            if (exists(VISIBLE_TEXTAREA_SELECTOR) && "connected".equals(connectionPhase())) {
                typeCommand("echo GWLANE_BACK_$((6*7))_" + run + " > ~/" + after);
                SystemClock.sleep(1_500);
                content = hostFile(after, "reconnect-io").trim();
                if (!content.isEmpty()) break;
            }
            Thread.sleep(500);
        }
        assertEquals("typing works again after the gateway reconnect", "GWLANE_BACK_42_" + run, content);
        screenshot("after-reconnect");
        JSONObject relogin = sshdSince(mark, "reconnect");
        assertTrue("the reconnect logged in again with the vault key, through the gateway: " + relogin,
                acceptedFingerprints(relogin).contains(phoneFingerprint));

        JSONArray dials = nativeDials();
        assertEveryDialWentThroughTheGateway(dials);
        assertTrue("each gateway dial minted or reused a native token (" + backend.mints.size() + " mints)",
                backend.mints.size() >= 1);
        assertNoRoutingTokenEscaped();
        Log.i(TAG, "GATEWAY_HAPPY " + new JSONObject().put("dials", dials.length()).put("mints", backend.mints.size())
                .put("rows", new JSONArray().put(hostRowsBefore).put(hostRowsAfter)));
    }

    /** One visible vault unlock decrypts the managed credential and pin; no manual key or pairing form. */
    @Test
    public void dialsTheGatewayHostWithTheAccountVaultKeyAfterOneUnlockAndNoKeyPicker() throws Exception {
        selectVariant("active");
        launchSignedInAndUnlocked();
        String vaultFingerprint = authorizeVault("vault-authorize");
        evalRaw("window.__psSawKeyPicker = false; new MutationObserver(() => {"
                + " if (document.querySelector('[data-testid=account-host-key-gate]')) window.__psSawKeyPicker = true; })"
                + ".observe(document.body, {childList: true, subtree: true}); 'watching'");
        screenshot("vault-unlocked-gateway-hosts");

        int mark = controller(new JSONObject().put("op", "mark")).getInt("mark");
        tapHost(DEVICE_HOST);
        awaitJsTrue("!!document.querySelector('button[title=\"Back to hosts\"]') || " + PICKER_ERROR + " !== ''", 120_000);
        assertEquals("the gateway dial connects with the vault key", "", evalString(PICKER_ERROR));
        assertEquals("no key picker at any point", "false", evalRaw("window.__psSawKeyPicker === true"));
        assertFalse("no trust prompt for a pinned gateway host", exists("[data-testid=host-key-trust-gate]"));
        JSONObject login = sshdSince(mark, "vault-connect");
        assertTrue("the host accepted the VAULT key over the gateway: " + login,
                acceptedFingerprints(login).contains(vaultFingerprint));
        screenshot("vault-gateway-connected");

        JSONArray dials = nativeDials();
        assertEveryDialWentThroughTheGateway(dials);
        for (int i = 0; i < dials.length(); i++) {
            assertTrue("the dial used the vault's in-memory handle: " + dials.getJSONObject(i),
                    dials.getJSONObject(i).getString("handleId").startsWith("ephemeral-"));
        }
        assertEquals("the phone never writes the account", 0, backend.writes);
        assertNoRoutingTokenEscaped();
        String pid = shell("pidof " + targetContext().getPackageName()).trim();
        String logcat = shell("logcat -d -v brief --pid=" + pid);
        assertFalse("the vault passphrase never reaches logcat", logcat.contains("pocketshell-vault-test-passphrase"));
        assertFalse("no key material in logcat", logcat.contains("PRIVATE KEY-----"));
        Log.i(TAG, "GATEWAY_VAULT " + new JSONObject().put("dials", dials.length()).put("vaultFingerprint", vaultFingerprint));
    }

    // ---- the journey's steps -------------------------------------------------

    /** Fresh authenticated vault descriptors drive the real picker, pairing, home-shell create and terminal. */
    @Test
    public void connectsTrustedVaultServerWithoutManualPairingAndCreatesHomeTerminal() throws Exception {
        // This alphabetically first method is the fresh-HOME production case.
        assertEquals("the fixture did not pre-create a HOME shell", 0,
                controller(new JSONObject().put("op", "home-sessions").put("phase", "trusted-before")).getInt("count"));
        JSONObject fixture = new JSONObject(shell("cat " + requiredArgument("vaultFixture")));
        backend.vaultSlots = new JSONObject(fixture.getJSONObject("slots").toString());
        String trustedSlot = null;
        java.util.Iterator<String> slotNames = backend.vaultSlots.keys();
        while (slotNames.hasNext()) { String slot = slotNames.next(); if (slot.startsWith("th-")) trustedSlot = slot; }
        assertNotNull("the runner staged a real encrypted trusted descriptor", trustedSlot);
        JSONObject stagedSlots = backend.vaultSlots;
        JSONObject descriptorSlot = backend.vaultSlots.getJSONObject(trustedSlot);
        String originalDescriptor = descriptorSlot.getString("data");
        JSONObject corrupted = new JSONObject(originalDescriptor);
        String ciphertext = corrupted.getString("ct");
        corrupted.put("ct", (ciphertext.startsWith("A") ? "B" : "A") + ciphertext.substring(1));
        descriptorSlot.put("data", corrupted.toString());
        backend.seed(encrypt(new JSONObject().put("hosts", new JSONArray()).toString()));
        JSONObject authorized = controller(new JSONObject().put("op", "authorize")
                .put("publicKey", fixture.getString("publicKey")).put("phase", "trusted-authorize"));
        selectVariant("beforeRegistration");
        scenario = ActivityScenario.launch(SharedShellLaunch.intent());
        awaitFreshSignedOutPicker();
        evalRaw("localStorage.setItem('" + HOSTS_KEY + "','[]'); localStorage.removeItem('ps.lastFolder.gw-dev'); localStorage.removeItem('ps.lastFolder.gw-missing'); 'empty'");
        click("[data-testid=server-google-login]");
        awaitJsTrue("!!document.querySelector('[data-testid=vault-unlock-gate]')", 60_000);
        setValue("[data-testid=vault-unlock-passphrase]", "pocketshell-vault-test-passphrase gateway");
        click("[data-testid=vault-unlock-submit]");
        awaitJsTrue("!document.querySelector('[data-testid=vault-unlock-gate]') && !document.querySelector('[data-testid=trusted-server-connect]') && [...document.querySelectorAll('.trusted-servers button')].some(n=>n.textContent.trim()==='Refresh servers')", 120_000);
        // A second client registers after this phone unlocked an older index.
        // Refresh must fetch the authenticated header/index before discovering it.
        backend.vaultSlots = stagedSlots;
        int beforeRegistration = backend.trustedReads;
        refreshServers();
        awaitTrustedReadAfter(beforeRegistration);
        awaitJsTrue("!!document.querySelector('.trusted-servers [role=alert]') && !document.querySelector('[data-testid=trusted-server-connect]')", 120_000);
        screenshot("trusted-vault-tampered");
        JSONObject foreign = new JSONObject(originalDescriptor).put("accountId", "google:foreign-subject");
        descriptorSlot.put("data", foreign.toString());
        int beforeForeign = backend.trustedReads;
        refreshServers();
        awaitTrustedReadAfter(beforeForeign);
        awaitJsTrue("!!document.querySelector('.trusted-servers [role=alert]') && !document.querySelector('[data-testid=trusted-server-connect]')", 120_000);
        screenshot("trusted-vault-foreign");
        descriptorSlot.put("data", originalDescriptor);
        int beforeValid = backend.trustedReads;
        refreshServers();
        awaitTrustedReadAfter(beforeValid);
        awaitJsTrue("!!document.querySelector('[data-testid=trusted-server-connect]:not([disabled])')", 120_000);
        assertEquals("cloud descriptor discovery saves no phone host row", "[]", evalString("localStorage.getItem('" + HOSTS_KEY + "')"));
        installDialRecorder();
        installTrustedPtyDiagnostics();
        screenshot("trusted-vault-servers");
        int mark = controller(new JSONObject().put("op", "mark")).getInt("mark");
        click("[data-testid=trusted-server-connect]");
        awaitJsTrue(VISIBLE_TERMINAL + ".includes('$')", 120_000);
        assertEquals("normal server tap created exactly one HOME shell", 1,
                controller(new JSONObject().put("op", "home-sessions").put("phase", "trusted-after")).getInt("count"));
        assertFalse("no manual key chooser", exists("[data-testid=account-host-key-gate]"));
        assertFalse("no host pin prompt", exists("[data-testid=host-key-trust-gate]"));
        assertTrue("native SSH authenticated with the vault key", acceptedFingerprints(sshdSince(mark, "trusted-connect"))
                .contains(authorized.getString("fingerprint")));
        String file = "gwlane-trusted-io-" + run + ".txt";
        // Force the same narrow terminal that soft-wrapped a long CI run id in #3106.
        // The visible receipt is deliberately short; the independent host oracle
        // verifies the full run-unique payload and that the new shell's cwd is HOME.
        setWebViewWidthFraction(0.55f);
        try {
            awaitJsTrue("document.querySelector('.xterm-screen')?.getBoundingClientRect().width < 350");
            logTrustedPtyDiagnostics("before-typing");
            typeCommand("echo GWTRUST$((6*7))_" + run + " | tee ./" + file);
            awaitJsTrue(VISIBLE_TERMINAL + ".includes('GWTRUST42')");
            String content = awaitTrustedHostFile(file, "GWTRUST42_" + run);
            assertEquals("GWTRUST42_" + run, content);
            logTrustedPtyDiagnostics("completed");
            screenshot("trusted-vault-terminal");
        } catch (AssertionError | Exception failure) {
            captureTrustedFailure(file);
            throw failure;
        } finally { setWebViewWidthFraction(1f); }
        assertEveryDialWentThroughTheGateway(nativeDials());
        assertEquals("no cloud writes from the phone", 0, backend.writes);
        assertNoRoutingTokenEscaped();
    }

    /** An account-only direct endpoint uses normal SSH trust beside the authenticated Gateway route. */
    @Test
    public void usesAccountOnlyDirectSshAlongsideTrustedGatewayForRealTerminals() throws Exception {
        selectVariant("active");
        JSONObject account = accountHosts();
        account.getJSONArray("hosts").put(new JSONObject().put("name", "account-direct").put("hostname", "localhost")
                .put("port", hello.getInt("directPort")).put("user", hello.getString("user")));
        backend.seed(encrypt(account.toString()));
        String fingerprint = authorizeVault("account-direct-gateway-authorize");
        JSONObject directAuth = controller(new JSONObject().put("op", "direct-authorize")
                .put("publicKey", fixture().getString("publicKey")).put("phase", "account-direct-authorize"));
        assertEquals("the same vault credential is authorized on the distinct direct host", fingerprint, directAuth.getString("fingerprint"));
        launchSignedInAndUnlocked();
        awaitJsTrue("[...document.querySelectorAll('.host-row')].some(n=>n.textContent.includes('account-direct'))");
        assertEquals("fresh phone has no local copy of the account-only host", "[]", evalString("localStorage.getItem('" + HOSTS_KEY + "')"));
        assertTrue("authenticated Gateway remains alongside the direct account row", exists("[data-testid=trusted-server-connect]"));
        // No remembered TOFU from another run may turn first-contact proof into a cached-key test.
        evalRaw("Object.keys(localStorage).filter(k=>k.startsWith('pocketshell.ssh.host-key.')).forEach(k=>localStorage.removeItem(k));'untrusted'");
        screenshot("account-direct-picker");
        evalRaw("(() => {const row=[...document.querySelectorAll('.host-row')].find(n=>n.textContent.includes('account-direct'));"
                + "if(!row)throw Error('account-only direct row missing');" + JsVisibility.clickNode("row", "account-direct row") + "return 'clicked';})()");
        awaitJsTrue("!!document.querySelector('[data-testid=host-key-decision]')", 120_000);
        assertFalse("verified account binding never asks for a phone key", exists("[data-testid=account-host-key-gate]"));
        assertEquals("first-contact prompt is the distinct direct host's real key", hello.getString("directFingerprint"),
                evalString("document.querySelector('[data-testid=host-key-fingerprint]').textContent.trim()"));
        screenshot("account-direct-trust");
        click("[data-testid=trust-host-key]");
        awaitJsTrue("!!document.querySelector('button[title=\"Back to hosts\"]')", 120_000);
        if (exists("button[aria-label=\"Back to sessions\"]")) click("button[aria-label=\"Back to sessions\"]");
        String folder = hello.getString("sessionFolder");
        awaitJsTrue("[...document.querySelectorAll('.dir-header')].some(n=>n.textContent.includes(" + JSONObject.quote(folder) + "))");
        JsVisibility.expectClicked(evalString(JsVisibility.click("[...document.querySelectorAll('.dir-header')].find(n=>n.textContent.includes(" + JSONObject.quote(folder) + "))")));
        awaitJsTrue(VISIBLE_TERMINAL + ".includes('$')", 120_000);
        String file = "gwlane-account-direct-" + run + ".txt";
        typeCommand("echo ACDIRECT$((6*7))_" + run + " | tee ~/" + file);
        awaitJsTrue(VISIBLE_TERMINAL + ".includes('ACDIRECT42')");
        JSONObject directFile = null;
        long deadline = SystemClock.uptimeMillis() + WAIT_TIMEOUT_MILLIS;
        do {
            directFile = controller(new JSONObject().put("op", "direct-host-file").put("name", file).put("phase", "account-direct-io"));
            if (("ACDIRECT42_" + run + "\n").equals(directFile.optString("content"))) break;
            Thread.sleep(100);
        } while (SystemClock.uptimeMillis() < deadline);
        assertTrue("direct shell created a real regular file", directFile.getBoolean("exists") && "regular".equals(directFile.getString("type")));
        assertEquals("independent direct host exec succeeded", 0, directFile.getInt("hostExecExitCode"));
        assertEquals("independent direct file read succeeded", 0, directFile.getInt("readExitCode"));
        assertEquals("typed bytes executed on the direct host", "ACDIRECT42_" + run + "\n", directFile.getString("content"));
        Log.i(TAG, "ACCOUNT_DIRECT_VISIBLE_TERMINAL " + JSONObject.quote(evalString(VISIBLE_TERMINAL)));
        OnboardingViewportCapture.capture(scenario, evalString("JSON.stringify((()=>{const r=[...document.querySelectorAll('.xterm-screen')].find(n=>n.offsetParent!==null).getBoundingClientRect();return {left:r.left,top:r.top,right:r.right,bottom:r.bottom,innerWidth};})())"), run, "account-direct-terminal-viewport");
        screenshot("account-direct-terminal");
        JSONArray directDials = nativeDials();
        assertTrue("a real native direct SSH dial was observed", directDials.length() > 0);
        for (int i = 0; i < directDials.length(); i++) {
            JSONObject dial = directDials.getJSONObject(i);
            assertTrue("direct endpoint never becomes a Gateway dial", dial.isNull("gateway"));
            assertEquals("localhost", dial.getString("hostname"));
            assertEquals(hello.getInt("directPort"), dial.getInt("port"));
            assertEquals("key-handle", dial.getString("credentialKind"));
        }
        assertEquals("direct SSH never adopts the account host on the phone", "[]", evalString("localStorage.getItem('" + HOSTS_KEY + "')"));
        JSONObject firstDirectConnection = nativeConnectionRef(directDials.length() - 1);
        assertEquals("the first direct native transport is live", "connected", nativeConnectionState(firstDirectConnection, "direct-before-resume"));
        backToHosts();
        awaitJsTrue("[...document.querySelectorAll('.host-row')].some(n=>n.textContent.includes('account-direct'))");
        JsVisibility.expectClicked(evalString(JsVisibility.click("[...document.querySelectorAll('.host-row')].find(n=>n.textContent.includes('account-direct'))")));
        awaitJsTrue("!!document.querySelector('button[title=\"Back to hosts\"]')", 120_000);
        awaitJsTrue(VISIBLE_TERMINAL + ".replace(/\\s+/g,'').includes(" + JSONObject.quote("ACDIRECT42_" + run) + ")", 120_000);
        assertEquals("returning to the connected account row resumes without another native dial", directDials.length(), nativeDials().length());
        assertEquals("resume retains the same live native transport", "connected", nativeConnectionState(firstDirectConnection, "direct-after-resume"));
        screenshot("account-direct-resumed-terminal");
        backToHosts();
        awaitJsTrue("!!document.querySelector('[data-testid=trusted-server-connect]:not([disabled])')");
        awaitJsTrue("[...document.querySelectorAll('.host-row')].some(n=>n.textContent.includes('account-direct'))", 15_000);
        int gatewayMark = controller(new JSONObject().put("op", "mark")).getInt("mark");
        tapHost(DEVICE_HOST);
        awaitJsTrue(VISIBLE_TERMINAL + ".includes('$')", 120_000);
        assertTrue("Gateway still authenticates with its verified vault key", acceptedFingerprints(sshdSince(gatewayMark, "account-direct-gateway-connect")).contains(fingerprint));
        JSONArray allDials = nativeDials();
        assertTrue("a separate Gateway dial followed the direct dial", allDials.length() > directDials.length());
        for (int i = directDials.length(); i < allDials.length(); i++)
            assertNotNull("Gateway path retains its transport marker", allDials.getJSONObject(i).optJSONObject("gateway"));
        screenshot("account-direct-gateway-terminal");
        JSONObject gatewayConnection = nativeConnectionRef(allDials.length() - 1);
        assertEquals("the Gateway native transport is live", "connected", nativeConnectionState(gatewayConnection, "gateway-before-direct-switch"));
        backToHosts();
        awaitJsTrue("[...document.querySelectorAll('.host-row')].some(n=>n.textContent.includes('account-direct'))");
        JsVisibility.expectClicked(evalString(JsVisibility.click("[...document.querySelectorAll('.host-row')].find(n=>n.textContent.includes('account-direct'))")));
        awaitJsTrue("!!document.querySelector('button[title=\"Back to hosts\"]')", 120_000);
        awaitJsTrue(VISIBLE_TERMINAL + ".replace(/\\s+/g,'').includes(" + JSONObject.quote("ACDIRECT42_" + run) + ")", 120_000);
        JSONArray reverseDials = nativeDials();
        // androidApi retains one controller per host; reconnecting a usable
        // direct controller reauthorizes its target without another native dial.
        assertEquals("Gateway to direct resumes the existing pooled transport without another native dial", allDials.length(), reverseDials.length());
        assertEquals("the original direct native transport remains live", "connected", nativeConnectionState(firstDirectConnection, "direct-after-gateway-return"));
        // A previously visible receipt alone could be stale. New input must
        // execute on the distinct direct host after the Gateway round trip.
        String returnFile = "gwlane-account-direct-return-" + run + ".txt";
        typeCommand("echo ACDIRECTRETURN$((6*7))_" + run + " | tee ~/" + returnFile);
        awaitJsTrue(VISIBLE_TERMINAL + ".replace(/\\s+/g,'').includes(" + JSONObject.quote("ACDIRECTRETURN42_" + run) + ")", 120_000);
        JSONObject returnedFile = null;
        deadline = SystemClock.uptimeMillis() + WAIT_TIMEOUT_MILLIS;
        do {
            returnedFile = controller(new JSONObject().put("op", "direct-host-file").put("name", returnFile).put("phase", "account-direct-return-io"));
            if (("ACDIRECTRETURN42_" + run + "\n").equals(returnedFile.optString("content"))) break;
            Thread.sleep(100);
        } while (SystemClock.uptimeMillis() < deadline);
        assertTrue("returned direct shell created a real regular file", returnedFile.getBoolean("exists") && "regular".equals(returnedFile.getString("type")));
        assertEquals("independent returned direct host exec succeeded", 0, returnedFile.getInt("hostExecExitCode"));
        assertEquals("independent returned direct file read succeeded", 0, returnedFile.getInt("readExitCode"));
        assertEquals("fresh typed bytes reached the direct host after Gateway", "ACDIRECTRETURN42_" + run + "\n", returnedFile.getString("content"));
        screenshot("account-direct-returned-terminal");
        assertEquals("direct host stays account-only while authenticated Gateway trust is retained", "true",
                evalString("String((()=>{const rows=JSON.parse(localStorage.getItem('" + HOSTS_KEY + "')??'[]');return !rows.some(r=>r.name==='account-direct') && rows.some(r=>r.name==='gw-dev' && r.trustedVault);})())"));
        assertEquals("connecting writes no account settings", 0, backend.writes);
        assertNoRoutingTokenEscaped();
        Log.i(TAG, "ACCOUNT_DIRECT " + new JSONObject().put("directDials", directDials.length()).put("gatewayDials", allDials.length() - directDials.length())
                .put("noLocalCopy", true).put("normalTofu", true).put("vaultCredential", true).put("hostFile", file)
                .put("resumeReusedNativeTransport", true).put("reverseDirectDials", reverseDials.length() - allDials.length())
                .put("returnedHostFile", returnFile).put("returnReusedNativeTransport", true));
    }

    /**
     * #3189 review B2: opening a saved server never waits on the backend identity check. Signed in with
     * the vault remembered, the app is relaunched cold with GET /me held open on the sync service (every
     * other route answers). A tap on the server reaches the native gateway dial and a real terminal while
     * /me is still held; the tap-to-dial time is measured from page timestamps.
     */
    @Test
    public void opensATrustedServerToARealTerminalWhileTheIdentityCheckIsStalled() throws Exception {
        selectVariant("active");
        String fingerprint = authorizeVault("me-stalled-authorize");
        launchSignedInLocked();
        click("[data-testid=vault-unlock-remember]");
        awaitJsTrue("document.querySelector('[data-testid=vault-unlock-remember]')?.checked === true");
        submitAuthLossVaultPhrase();
        awaitJsTrue("!!document.querySelector('[data-testid=trusted-server-connect]:not([disabled])')", 120_000);
        // Past the 60 s in-memory identity reuse, so the relaunch's background check really goes to /me.
        Thread.sleep(62_000L);
        backend.meGate = new java.util.concurrent.CountDownLatch(1);
        try {
            int meReadsBefore = backend.meReads;
            scenario.close();
            scenario = ActivityScenario.launch(SharedShellLaunch.intent());
            awaitJsTrue("!!document.querySelector('[data-testid=trusted-server-connect]:not([disabled])')", 120_000);
            long heldDeadline = SystemClock.uptimeMillis() + 30_000;
            while (backend.meHeld.get() == 0 && SystemClock.uptimeMillis() < heldDeadline) Thread.sleep(50);
            assertTrue("the relaunch's identity check is held at /me", backend.meHeld.get() > 0);
            installDialRecorder();
            int mark = controller(new JSONObject().put("op", "mark")).getInt("mark");
            evalRaw("window.__meStalledTapAt = Date.now(); 'marked'");
            tapHost(DEVICE_HOST);
            awaitJsTrue("(window.__gwDials?.length ?? 0) > 0", 60_000);
            long tapToDialMs = Long.parseLong(evalString("String(window.__gwDials[0].at - window.__meStalledTapAt)"));
            assertTrue("/me is still held when the dial starts", backend.meHeld.get() > 0);
            assertTrue("a tap reaches the native gateway dial without /me, took " + tapToDialMs + " ms", tapToDialMs < 5_000);
            awaitJsTrue(VISIBLE_TERMINAL + ".includes('$')", 120_000);
            boolean terminalWhileMeHeld = backend.meHeld.get() > 0;
            assertTrue("a real terminal while /me is still held", terminalWhileMeHeld);
            assertEquals("no /me answer was needed to open", meReadsBefore, backend.meReads);
            assertTrue("the real SSH server accepted the vault key", acceptedFingerprints(sshdSince(mark, "me-stalled-connect")).contains(fingerprint));
            screenshot("me-stalled-terminal");
            Log.i(TAG, "ME_STALLED_OPEN " + new JSONObject().put("tapToDialMs", tapToDialMs)
                    .put("meHeldAtDial", true).put("terminalWhileMeHeld", terminalWhileMeHeld).put("meAnswers", backend.meReads - meReadsBefore));
        } finally {
            java.util.concurrent.CountDownLatch gate = backend.meGate;
            backend.meGate = null;
            if (gate != null) gate.countDown();
        }
    }

    /** Real native expiry/renewal rejection, shared cleanup, same-vault reauthentication and PTY recovery. */
    @Test
    public void onboardingExistingVaultRequiresGoogleThenRejectsWrongPhraseBeforeOneUnlockAndRealTerminal() throws Exception {
        selectVariant("active");
        String fingerprint=authorizeVault("onboarding-authorize");
        String ciphertext=backend.vaultSlots.toString();
        backend.unavailableMe=true;
        scenario=ActivityScenario.launch(SharedShellLaunch.intent());
        awaitFreshSignedOutPicker();
        observeOnboardingGates();
        assertFalse("no vault secret before Google",exists("[data-testid=vault-unlock-gate]"));
        screenshot("onboarding-before-google");
        int vaultHeaderReadsBefore = (int) new java.util.ArrayList<>(backend.reads).stream().filter("/settings/vault"::equals).count();
        click("[data-testid=server-google-login]");
        // #3189 review B2 (maintainer decision): the backend identity check (/me) is off the open path.
        // With /me unavailable the vault still asks for its passphrase, because the sync service itself
        // accepted the signed-in credential on the authenticated vault header read; the failed identity
        // check is the quiet, retrying "not synced" state behind it, not an alert and not a block.
        awaitJsTrue("!!document.querySelector('[data-testid=vault-unlock-form]')",60_000);
        assertEquals("the vault form needed no /me answer", 0, backend.meReads);
        assertTrue("the vault form follows the sync service accepting the credential (its authenticated vault header read)",
                new java.util.ArrayList<>(backend.reads).stream().filter("/settings/vault"::equals).count() > vaultHeaderReadsBefore);
        awaitJsTrue("document.querySelector('[data-testid=account-chip]')?.dataset.syncPhase === 'offline'",60_000);
        screenshot("onboarding-account-unavailable");
        backend.unavailableMe=false;
        setValue("[data-testid=vault-unlock-passphrase]","this is the wrong vault phrase");
        click("[data-testid=vault-unlock-submit]");
        awaitJsTrue("document.querySelector('[data-testid=vault-unlock-error]')?.textContent.includes(\"didn't unlock\")",120_000);
        assertFalse("wrong phrase never exposes a trusted server",exists("[data-testid=trusted-server-connect]"));
        assertEquals("wrong phrase never writes encrypted state",ciphertext,backend.vaultSlots.toString());
        screenshot("onboarding-wrong-phrase");
        submitAuthLossVaultPhrase();
        awaitJsTrue("!!document.querySelector('[data-testid=trusted-server-connect]:not([disabled])')",120_000);
        assertEquals("one existing-vault prompt, including the failed phrase",1,onboardingGates().getInt("unlock"));
        assertEquals("existing vault is never offered setup",0,onboardingGates().getInt("create"));
        installDialRecorder();
        installVaultCustodyWitness();
        int mark=controller(new JSONObject().put("op","mark")).getInt("mark");
        tapHost(DEVICE_HOST);
        awaitJsTrue(VISIBLE_TERMINAL+".includes('$')",120_000);
        assertTrue("onboarding reaches real SSH with the vault's key",acceptedFingerprints(sshdSince(mark,"onboarding-connect")).contains(fingerprint));
        String file="gwlane-onboarding-io-"+run+".txt";
        typeCommand("echo GWONBOARD$((6*7))_"+run+" | tee ./"+file);
        awaitJsTrue(VISIBLE_TERMINAL+".includes('GWONBOARD42')");
        JSONObject host=awaitOnboardingHostFile(file,"GWONBOARD42_"+run);
        screenshot("onboarding-existing-terminal");
        OnboardingViewportCapture.capture(scenario,evalString("JSON.stringify((()=>{const r=[...document.querySelectorAll('.xterm-screen')].find(n=>n.offsetParent!==null).getBoundingClientRect();return {left:r.left,top:r.top,right:r.right,bottom:r.bottom,innerWidth:innerWidth};})())"),run,"onboarding-existing-terminal-viewport");
        Log.i(TAG,"ONBOARDING_VISIBLE_TERMINAL "+evalString(VISIBLE_TERMINAL));
        backToHosts();
        awaitJsTrue("!!document.querySelector('[data-testid=trusted-server-connect]:not([disabled])')");
        lockVaultThroughSettings();
        assertTrue("the real user Lock released a held native vault credential",Integer.parseInt(evalString("String(window.__gwVaultWitness.released)"))>0);
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
        awaitJsTrue("!document.querySelector('.overlay-panel[aria-label=Settings]')");
        assertEquals("existing-vault onboarding has no cloud writes",0,backend.writes);
        assertEquals("Google once; the account-service failure is retried without a second chooser (#3189)",1,google.interactiveCalls);
        assertEveryDialWentThroughTheGateway(nativeDials());
        Log.i(TAG,"ONBOARDING_EXISTING "+new JSONObject().put("unlockGates",onboardingGates().getInt("unlock"))
                .put("createGates",onboardingGates().getInt("create")).put("interactive",google.interactiveCalls)
                .put("wrongPhraseRefused",true).put("identityCheckOffOpenPath",true).put("nativeLockConfirmed",true).put("cloudWrites",backend.writes).put("hostFile",host.getString("name")));
    }

    @Test
    public void onboardingCreatesMissingVaultAtomicallyInAppAndReopensItWithoutWeb() throws Exception {
        backend.atomicInitialization=true;backend.vaultEpoch=3;backend.vaultSlots=new JSONObject();backend.seed(null);
        scenario=ActivityScenario.launch(SharedShellLaunch.intent());
        awaitFreshSignedOutPicker();
        observeOnboardingGates();
        assertFalse("new accounts do not first ask for an existing phrase",exists("[data-testid=vault-unlock-gate]"));
        click("[data-testid=server-google-login]");
        awaitJsTrue("!!document.querySelector('[data-testid=vault-setup]')",60_000);
        assertFalse("missing vault uses setup, never the old unlock form",exists("[data-testid=vault-unlock-form]"));
        screenshot("onboarding-create-first-vault");
        scrollVisible("[data-testid=vault-setup-cancel]");
        click("[data-testid=vault-setup-cancel]");
        awaitJsTrue("!document.querySelector('[data-testid=vault-unlock-gate]')");
        assertEquals("cancel before submission has no initialization effect",0,backend.initializations);
        click("[data-testid=server-vault-unlock]");
        awaitJsTrue("!!document.querySelector('[data-testid=vault-setup]')");
        String phrase="unrelated long words for new vault";
        setValue("[data-testid=vault-setup-new]",phrase);
        setValue("[data-testid=vault-setup-again]","different confirmation phrase");
        click("[data-testid=vault-setup-understood]");
        assertTrue("mismatched confirmation cannot create a vault",Boolean.parseBoolean(evalRaw("document.querySelector('[data-testid=vault-setup-create]').disabled")));
        setValue("[data-testid=vault-setup-again]",phrase);
        backend.unavailableInitialize=true;
        scrollVisible("[data-testid=vault-setup-create]");
        click("[data-testid=vault-setup-create]");
        awaitJsTrue("!!document.querySelector('[data-testid=vault-setup] [role=alert]')",120_000);
        assertEquals("unavailable initialization leaves no partial vault",0,backend.vaultSlots.length());
        assertEquals("unavailable initialization leaves no verifier",null,backend.initializedAuth);
        screenshot("onboarding-create-unavailable");
        logSetupGeometry();
        OnboardingViewportCapture.capture(scenario,evalString("JSON.stringify((()=>{const r=document.querySelector('.vault-setup-dialog').getBoundingClientRect();return {left:r.left,top:r.top,right:r.right,bottom:r.bottom,innerWidth:innerWidth};})())"),run,"onboarding-setup-viewport");
        backend.unavailableInitialize=false;
        scrollVisible("[data-testid=vault-setup-create]");
        click("[data-testid=vault-setup-create]");
        awaitJsTrue("!document.querySelector('[data-testid=vault-unlock-gate]') && [...document.querySelectorAll('.trusted-servers button')].some(n=>n.textContent.trim()==='Refresh servers')",120_000);
        assertEquals("one atomic creation, no slot PUT",1,backend.initializations);
        assertEquals("atomic creation committed header and verifier at the actual epoch",3,new JSONObject(backend.vaultSlots.getJSONObject("vault").getString("data")).getInt("epoch"));
        assertTrue("new vault has a verifier",backend.initializedAuth!=null);
        assertFalse("empty vault invents no servers",exists("[data-testid=trusted-server-connect]"));
        assertFalse("the actual passphrase is never uploaded",backend.initializationBody.contains(phrase));
        screenshot("onboarding-created-empty-servers");
        String ciphertext=backend.vaultSlots.toString();
        click("[data-testid=server-use-local]");
        awaitJsTrue("document.querySelector('.trusted-servers')?.textContent.includes('SSH without an account')");
        assertFalse("local mode does not reopen the account vault",exists("[data-testid=vault-unlock-gate]"));
        click("[data-testid=server-google-login]");
        awaitJsTrue("!!document.querySelector('[data-testid=vault-unlock-form]')",60_000);
        assertFalse("the same vault is unlocked rather than created twice",exists("[data-testid=vault-setup]"));
        setValue("[data-testid=vault-unlock-passphrase]",phrase);
        click("[data-testid=vault-unlock-submit]");
        awaitJsTrue("!document.querySelector('[data-testid=vault-unlock-gate]') && [...document.querySelectorAll('.trusted-servers button')].some(n=>n.textContent.trim()==='Refresh servers')",120_000);
        assertEquals("returning preserves the encrypted vault",ciphertext,backend.vaultSlots.toString());
        assertEquals("returning never creates a second vault",1,backend.initializations);
        assertEquals("two setup sheets: initial then explicit reopen after Cancel",2,onboardingGates().getInt("create"));
        assertEquals("returning from local mode asks once for the existing vault",1,onboardingGates().getInt("unlock"));
        screenshot("onboarding-created-vault-reopened");
        Log.i(TAG,"ONBOARDING_CREATED "+new JSONObject().put("epoch",backend.vaultEpoch).put("initializations",backend.initializations)
                .put("initializeAttempts",backend.initializeAttempts).put("createGates",onboardingGates().getInt("create"))
                .put("unlockGates",onboardingGates().getInt("unlock")).put("interactive",google.interactiveCalls)
                .put("ciphertextPreserved",true).put("plaintextUploaded",false).put("emptyServers",true));
    }

    @Test
    public void recoversNativeAuthLossWithoutSignOutAndPreservesVaultTrustBeforeRealTerminal() throws Exception {
        selectVariant("active");
        String fingerprint = authorizeVault("authloss-authorize");
        // Fresh broker tokens are valid, but cannot cover another dial's full20s+5s reuse budget.
        backend.routingLifetimeSeconds = 20;
        launchSignedInLocked();
        click("[data-testid=vault-unlock-remember]");
        awaitJsTrue("document.querySelector('[data-testid=vault-unlock-remember]')?.checked === true");
        submitAuthLossVaultPhrase();
        awaitJsTrue("!!document.querySelector('[data-testid=trusted-server-connect]:not([disabled])')", 120_000);
        installDialRecorder();
        installVaultCustodyWitness();
        int mark = controller(new JSONObject().put("op", "mark")).getInt("mark");
        tapHost(DEVICE_HOST);
        awaitJsTrue(VISIBLE_TERMINAL + ".includes('$')", 120_000);
        assertTrue("the real SSH server accepted the authenticated vault key",
                acceptedFingerprints(sshdSince(mark, "authloss-connect")).contains(fingerprint));
        screenshot("authloss-initial-terminal");
        backToHosts();
        awaitJsTrue("!!document.querySelector('[data-testid=trusted-server-connect]:not([disabled])')");
        assertInstalledTrustedRevision(1);
        JSONObject binding = authLossPublicTrust();
        String ciphertext = backend.vaultSlots.toString();
        JSONObject protectedBytes = authLossProtectedBytes();
        int pureLossByteIntervals=0,reauthTrustChecks=0;
        assertTrue("the remembered fixture scope really exists", targetContext()
                .getSharedPreferences("pocketshell_vault_device_v1", Context.MODE_PRIVATE)
                .contains("remembered:" + hello.getString("email").toLowerCase(java.util.Locale.ROOT)));

        // A verified identity is reused for 60 seconds (#3137), so a Refresh only
        // crosses real native account verification (/me) once that reuse window has lapsed.
        Thread.sleep(62_000L); // GoogleSyncSession.VERIFIED_IDENTITY_TTL_SECONDS (60s) + margin
        // A normal Refresh meets a refused credential: the session ends, shown as signed out (#3189).
        int signInsBeforeLoss1 = google.interactiveCalls;
        backend.rejectNext("/me");
        refreshServers();
        awaitAuthLossGoogleAction();
        assertEquals("a refused token opens no sign-in UI by itself (#3189)", signInsBeforeLoss1, google.interactiveCalls);
        assertEquals("the /me challenge was consumed", 1, backend.authChallenges);
        assertEquals("loss must not change encrypted account slots", ciphertext, backend.vaultSlots.toString());
        assertEquals("loss must not delete or rewrite protected custody", protectedBytes.toString(), authLossProtectedBytes().toString());
        pureLossByteIntervals++;
        screenshot("authloss-login-required");

        // The selected Remember policy legitimately unlocks silently after verified Google reauthentication.
        int recallsBefore=rememberedRecalls();
        click("[data-testid=server-reauth-sign-in]");
        awaitJsTrue("!!document.querySelector('[data-testid=trusted-servers-list] [data-testid=trusted-server-connect]:not([disabled])')",120_000);
        assertFalse("remembered reauthentication does not add a passphrase sheet",exists("[data-testid=vault-unlock-gate]"));
        assertTrue("the actual native recall returned the remembered record",rememberedRecalls()>recallsBefore);
        int rememberedReauths=1;
        assertEquals("normal interactive login reuses the same provider identity", 2, google.interactiveCalls);
        assertInstalledTrustedRevision(1);
        assertEquals("first remembered reauthentication retains the same logical trust floor and binding",binding.toString(),authLossPublicTrust().toString());
        reauthTrustChecks++;
        // A normal authenticated directory load may save an unchanged floor
        // with fresh encryption. Compare raw bytes only within a pure-loss
        // interval, and separately require the same logical trust after login.
        awaitJsTrue("document.querySelector('[data-testid=account-chip]')?.dataset.syncPhase === 'synced'", 120_000);
        JSONObject beforeUnlockLoss=authLossProtectedBytes();
        lockVaultThroughSettings();
        assertEquals("explicit user Lock preserves the sealed remember bytes",protectedBytes.getString("pocketshell_vault_device_v1"),authLossProtectedBytes().getString("pocketshell_vault_device_v1"));
        assertEquals("explicit user Lock preserves this interval's complete protected custody",beforeUnlockLoss.toString(),authLossProtectedBytes().toString());
        click("[data-testid=vault-unlock]");
        awaitJsTrue("!!document.querySelector('[data-testid=vault-unlock-gate]')",60_000);
        int signInsBeforeLoss2 = google.interactiveCalls;
        backend.rejectNext("/vault/status");
        submitAuthLossVaultPhrase();
        awaitAuthLossGoogleAction();
        assertEquals("the pending unlock's loss opens no sign-in UI by itself (#3189)", signInsBeforeLoss2, google.interactiveCalls);
        assertEquals("both one-shot native HTTP challenges were consumed", 2, backend.authChallenges);
        assertEquals("pending unlock loss preserves all ciphertext", ciphertext, backend.vaultSlots.toString());
        assertEquals("pending unlock loss preserves protected custody bytes", beforeUnlockLoss.toString(), authLossProtectedBytes().toString());
        pureLossByteIntervals++;
        screenshot("authloss-unlock-cancelled");
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
        awaitJsTrue("!document.querySelector('.overlay-panel[aria-label=Settings]')");

        recallsBefore=rememberedRecalls();
        click("[data-testid=server-reauth-sign-in]");
        awaitJsTrue("!!document.querySelector('[data-testid=trusted-servers-list] [data-testid=trusted-server-connect]:not([disabled])')",120_000);
        assertTrue("native remembered unlock after pending-form auth loss",rememberedRecalls()>recallsBefore);
        rememberedReauths++;
        assertEquals("three normal same-account Google logins, no manual sign-out", 3, google.interactiveCalls);
        assertInstalledTrustedRevision(1);
        assertEquals("same authenticated vault, scope, pin, key and floor after reauthentication", binding.toString(), authLossPublicTrust().toString());
        reauthTrustChecks++;
        assertEquals("same encrypted vault and descriptor bytes after recovery", ciphertext, backend.vaultSlots.toString());
        assertEquals("same remembered ciphertext bytes after recovery", protectedBytes.getString("pocketshell_vault_device_v1"),
                authLossProtectedBytes().getString("pocketshell_vault_device_v1"));
        // The two losses really wiped the original native lease. Remembered
        // directory loading does not grant a replacement SSH credential.
        // A click on a still-live workspace only navigates there. First let
        // its old stream drop: recovery must refuse the wiped lease BEFORE
        // a broker call. Then normal server Retry may grant a fresh lease.
        int beforeStaleDrop=nativeDials().length();
        JSONObject beforeStaleRefusal=authLossProtectedBytes();
        assertTrue("old retained stream was dropped",controller(new JSONObject().put("op","drop")
                .put("phase","authloss-expired-lease")).getBoolean("dropped"));
        awaitJsTrue("window.__gwDials.length>"+beforeStaleDrop
                +" && window.__gwDialResults.length===window.__gwDials.length"
                +" && window.__pocketshellConnectionJournal.at(-1)?.phase==='lost'",120_000);
        boolean staleLeaseRefusedBeforeBroker="GATEWAY_UNPAIRED".equals(evalString("window.__gwDialResults.at(-1)?.code??''"));
        assertTrue("wiped old lease is refused before any broker request",staleLeaseRefusedBeforeBroker);
        assertEquals("stale lease refusal cannot consume the later broker challenge",0,backend.gatewayAuthChallenges);
        assertEquals("stale lease refusal opens no sign-in UI",3,google.interactiveCalls);
        assertEquals("stale lease refusal preserves all protected bytes",beforeStaleRefusal.toString(),authLossProtectedBytes().toString());
        // The same explicit server click a user makes from the lost picker
        // now resolves credentials, before the separate broker-owned loss.
        int heldBeforeResume=Integer.parseInt(evalString("String(window.__gwVaultWitness.held)"));
        tapHost(DEVICE_HOST);
        awaitJsTrue(VISIBLE_TERMINAL+".includes('$')",120_000);
        boolean freshLeaseBeforeBrokerLoss=Integer.parseInt(evalString("String(window.__gwVaultWitness.held)"))>heldBeforeResume;
        assertTrue("normal server click obtains a current native vault lease",freshLeaseBeforeBrokerLoss);
        backToHosts();
        awaitJsTrue("!!document.querySelector('[data-testid=trusted-server-connect]:not([disabled])')");
        assertInstalledTrustedRevision(1);
        assertEquals("explicit server resume keeps the same account, vault, epoch, descriptor and floor",binding.toString(),authLossPublicTrust().toString());
        assertEquals("explicit server resume preserves the original sealed remember blob",protectedBytes.getString("pocketshell_vault_device_v1"),authLossProtectedBytes().getString("pocketshell_vault_device_v1"));
        assertEquals("explicit server resume preserves every encrypted cloud slot",ciphertext,backend.vaultSlots.toString());
        // The picker's own load after "Back to hosts" may re-save the unchanged floor with fresh
        // encryption; take this pure-loss interval's snapshot only once that load has settled (#3189 chip phase).
        awaitJsTrue("document.querySelector('[data-testid=account-chip]')?.dataset.syncPhase === 'synced'", 120_000);
        JSONObject beforeGatewayLoss=authLossProtectedBytes();
        int beforeDropDials = nativeDials().length();
        int recoveryMark = controller(new JSONObject().put("op", "mark")).getInt("mark");
        int signInsBeforeLoss3 = google.interactiveCalls;
        backend.rejectNext("/gateway/token");
        assertTrue("existing fixture stream-drop completed", controller(new JSONObject().put("op", "drop")
                .put("phase", "authloss-recovery")).getBoolean("dropped"));
        // Observe the one existing recovery owner. Never fake a disconnected app state.
        awaitJsTrue("(window.__gwDials?.length ?? 0) > " + beforeDropDials
                + " && window.__gwDialResults?.length === window.__gwDials.length"
                + " && ['lost','connected','live'].includes(window.__pocketshellConnectionJournal?.at(-1)?.phase)", 120_000);
        int preTapDials = nativeDials().length();
        String recoveryPhase = evalString("window.__pocketshellConnectionJournal.at(-1).phase");
        boolean brokerDialUsesFreshLease=!Boolean.parseBoolean(evalString("String(window.__gwDials[0]?.handleId===window.__gwDials.at(-1)?.handleId)"));
        assertTrue("broker-loss recovery never reuses the wiped initial lease",brokerDialUsesFreshLease);
        Log.i(TAG,"AUTH_LOSS_RECOVERY_SETTLED "+new JSONObject().put("phase",recoveryPhase)
                .put("dials",preTapDials).put("settlements",new JSONArray(evalString("JSON.stringify(window.__gwDialResults)")))
                .put("leaseLifecycle",new JSONObject(evalString("JSON.stringify(window.__gwVaultWitness)")))
                .put("sameHandleAsInitial",evalString("String(window.__gwDials[0]?.handleId===window.__gwDials.at(-1)?.handleId)"))
                .put("ownerPhases",new JSONArray(evalString("JSON.stringify((window.__pocketshellConnectionJournal??[]).slice(-12).map(e=>e.phase))")))
                .put("gatewayChallenges",backend.gatewayAuthChallenges).put("backgroundSignIns",google.interactiveCalls-signInsBeforeLoss3));
        assertEquals("the real SSH-owned GatewaySyncSession consumed the broker challenge", 1, backend.gatewayAuthChallenges);
        assertEquals("gateway-owned loss opens no sign-in UI by itself (#3189)", signInsBeforeLoss3, google.interactiveCalls);
        refreshServers();
        awaitAuthLossGoogleAction();
        assertEquals("gateway loss preserves every encrypted cloud slot", ciphertext, backend.vaultSlots.toString());
        assertEquals("gateway loss preserves protected custody bytes", beforeGatewayLoss.toString(), authLossProtectedBytes().toString());
        pureLossByteIntervals++;
        recallsBefore=rememberedRecalls();
        click("[data-testid=server-reauth-sign-in]");
        awaitJsTrue("!!document.querySelector('[data-testid=trusted-servers-list] [data-testid=trusted-server-connect]:not([disabled])')",120_000);
        assertTrue("native remembered unlock after gateway-owned auth loss",rememberedRecalls()>recallsBefore);
        rememberedReauths++;
        assertEquals("normal Google reauthentication must repair existing gateway session consumers", 4, google.interactiveCalls);
        assertInstalledTrustedRevision(1);
        assertEquals("existing gateway identity now reads the unchanged binding and floors", binding.toString(), authLossPublicTrust().toString());
        reauthTrustChecks++;
        tapHost(DEVICE_HOST);
        awaitJsTrue(VISIBLE_TERMINAL + ".includes('$')", 120_000);
        assertTrue("post-loss recovery established a NEW SSH authentication with the same vault key",
                acceptedFingerprints(sshdSince(recoveryMark, "authloss-recovered-connect")).contains(fingerprint));
        String file = "gwlane-authloss-io-" + run + ".txt";
        typeCommand("echo GWAUTH$((6*7))_" + run + " | tee ./" + file);
        awaitJsTrue(VISIBLE_TERMINAL + ".includes('GWAUTH42')");
        JSONObject host = awaitAuthLossHostFile(file, "GWAUTH42_" + run);
        assertEquals("GWAUTH42_" + run, host.getString("content").trim());
        screenshot("authloss-recovered-terminal");
        assertEquals("final native SSH recovery retains the same vault binding and floor", binding.toString(), authLossPublicTrust().toString());
        assertEquals("final SSH recovery preserves remembered ciphertext", protectedBytes.getString("pocketshell_vault_device_v1"),
                authLossProtectedBytes().getString("pocketshell_vault_device_v1"));
        assertEquals("final SSH recovery preserves encrypted account slots", ciphertext, backend.vaultSlots.toString());
        assertEquals("no signOut/provider-clear call", 0, google.clearCalls);
        assertEquals("no cloud PUT or DELETE", 0, backend.writes);
        assertNoRoutingTokenEscaped();
        Log.i(TAG, "AUTH_LOSS_CUSTODY " + new JSONObject().put("losses", backend.authChallenges)
                .put("backgroundSignIns", google.interactiveCalls - 4 /* the four explicit sign-in taps */).put("interactive", google.interactiveCalls)
                .put("gatewayChallenges", backend.gatewayAuthChallenges)
                .put("rememberedReauths",rememberedReauths).put("manualLockConfirmed",true)
                .put("pureLossByteIntervals",pureLossByteIntervals).put("reauthTrustChecks",reauthTrustChecks)
                .put("freshLeaseBeforeBrokerLoss",freshLeaseBeforeBrokerLoss).put("brokerDialUsesFreshLease",brokerDialUsesFreshLease)
                .put("staleLeaseRefusedBeforeBroker",staleLeaseRefusedBeforeBroker)
                .put("signOuts", google.clearCalls).put("cloudWrites", backend.writes)
                .put("encryptedSlotsUnchanged", true).put("protectedBytesSurviveLoss", true)
                .put("rememberBytesUnchanged", true).put("scopeStable", true).put("floor", 1)
                .put("beforeDropDials", beforeDropDials).put("preTapDials", preTapDials)
                .put("finalDials", nativeDials().length()).put("recoveryPhaseBeforeTap", recoveryPhase));
    }

    /**
     * pocketshell#3199, the maintainer's stranded terminal (2026-12-18). A
     * gateway connection whose reconnect the broker refused for want of a
     * sign-in gives up after one dial: "Could not reconnect … Sign in to your
     * PocketShell account", its terminal frozen behind a Reconnect button.
     * Signing in again is the whole cure. On a phone the only way to sign in
     * leaves the workspace (the pane lets go of its terminal), so the sign-in
     * hands the stranded connection to the platform (src/session/signInRecovery.ts),
     * which dials it — the dial that button makes — once the sign-in's account
     * entry has the key vault ready. The connection is back up behind the
     * picker before anything is tapped, and the user's return to the host
     * attaches a terminal to it: no dial, no Reconnect.
     *
     * <p>Named to run after {@link #connectsTrustedVaultServerWithoutManualPairingAndCreatesHomeTerminal},
     * which must stay the class's first method (its fresh-HOME case).
     */
    @Test
    public void revivesTheGatewayConnectionASignInLossStranded() throws Exception {
        selectVariant("active");
        String fingerprint = authorizeVault("revive-authorize");
        // Fresh broker tokens are valid, but cannot cover another dial's full 20s+5s reuse budget.
        backend.routingLifetimeSeconds = 20;
        launchSignedInLocked();
        // Remembered, so the sign-in below unlocks the vault silently again.
        click("[data-testid=vault-unlock-remember]");
        awaitJsTrue("document.querySelector('[data-testid=vault-unlock-remember]')?.checked === true");
        submitAuthLossVaultPhrase();
        awaitJsTrue("!!document.querySelector('[data-testid=trusted-server-connect]:not([disabled])')", 120_000);
        installDialRecorder();
        int mark = controller(new JSONObject().put("op", "mark")).getInt("mark");
        tapHost(DEVICE_HOST);
        awaitJsTrue(VISIBLE_TERMINAL + ".includes('$')", 120_000);
        assertTrue("the real SSH server accepted the authenticated vault key",
                acceptedFingerprints(sshdSince(mark, "revive-connect")).contains(fingerprint));
        String before = "gwlane-revive-before-" + run + ".txt";
        typeCommand("echo GWREVIVE_BEFORE_$((6*7))_" + run + " | tee ./" + before);
        awaitJsTrue(VISIBLE_TERMINAL + ".includes('GWREVIVE_BEFORE_42')");
        assertEquals("GWREVIVE_BEFORE_42_" + run, awaitRevivalHostFile(before, "GWREVIVE_BEFORE_42_" + run).getString("content").trim());
        screenshot("revive-initial-terminal");

        // The sign-in is lost while the terminal is open. The cached token
        // has spent its budget, so the reconnect that follows the dropped
        // tunnel needs the broker, which refuses.
        Thread.sleep(26_000L);
        int dialsBefore = nativeDials().length();
        int signInsBeforeLoss = google.interactiveCalls;
        backend.rejectNext("/gateway/token");
        assertTrue("the fixture dropped the open tunnel",
                controller(new JSONObject().put("op", "drop").put("phase", "revive-strand")).getBoolean("dropped"));
        awaitJsTrue("(window.__gwDials?.length ?? 0) > " + dialsBefore
                + " && window.__gwDialResults?.length === window.__gwDials.length"
                + " && window.__pocketshellConnectionJournal?.at(-1)?.phase === 'lost'", 120_000);
        assertEquals("the real broker exchange was refused exactly once", 1, backend.gatewayAuthChallenges);
        assertEquals("a refused sign-in opens no Google UI by itself (#3189)", signInsBeforeLoss, google.interactiveCalls);
        String banner = evalString("(document.querySelector('.link-lost-text')?.textContent ?? '').trim()");
        assertTrue("the banner from the phone names the cure: " + banner, banner.contains("Sign in to your PocketShell account"));
        assertTrue("the terminal stays on screen, frozen, behind the banner", exists(VISIBLE_TEXTAREA_SELECTOR));
        int journalAtLoss = Integer.parseInt(evalString("String((window.__pocketshellConnectionJournal ?? []).length)"));
        int beforeRevival = controller(new JSONObject().put("op", "mark")).getInt("mark");
        screenshot("revive-stranded");

        // The user goes to sign in: the picker's banner and its Sign in.
        // That tap is the last thing they do.
        backToHosts();
        awaitJsTrue("!!document.querySelector('[data-testid=trusted-server-connect]:not([disabled])')");
        refreshServers();
        awaitAuthLossGoogleAction();
        screenshot("revive-sign-in-offered");
        int dialsBeforeRevival = nativeDials().length();
        click("[data-testid=server-reauth-sign-in]");
        // The sign-in revives the stranded connection by itself: no Reconnect
        // tap, no host tap. Its terminal went with the workspace, so what comes
        // back is the same connection with its transport up.
        String backOnItsFeet = "(window.__pocketshellConnectionJournal ?? []).slice(" + journalAtLoss
                + ").some((e) => e.phase === 'connected' || e.phase === 'live')";
        long reviveDeadline = SystemClock.uptimeMillis() + 120_000;
        while (!"true".equals(evalRaw(backOnItsFeet)) && SystemClock.uptimeMillis() < reviveDeadline) Thread.sleep(300);
        Log.i(TAG, "SIGN_IN_REVIVAL_JOURNAL " + evalString("JSON.stringify({since: (window.__pocketshellConnectionJournal ?? []).slice("
                + journalAtLoss + ").map((e) => [e.phase, e.error ?? null]),"
                + " lastDials: (window.__gwDialResults ?? []).slice(-3).map((d) => d.code ?? d.error ?? null)})"));
        awaitJsTrue(backOnItsFeet, 15_000);
        assertEquals("one sign-in is the whole cure", signInsBeforeLoss + 1, google.interactiveCalls);
        assertEquals("the sign-in alone dialled the stranded connection, exactly once", dialsBeforeRevival + 1, nativeDials().length());
        screenshot("revive-revived");

        // Back on the host: the connection is already up, so the tap attaches a
        // terminal to it — nothing is dialled, nothing asks for a Reconnect —
        // and the terminal works.
        awaitJsTrue("!!document.querySelector('[data-testid=trusted-server-connect]:not([disabled])')", 120_000);
        tapHost(DEVICE_HOST);
        awaitJsTrue(VISIBLE_TERMINAL + ".includes('$')", 120_000);
        awaitJsTrue("!document.querySelector('.link-lost-text')", 10_000);
        assertEquals("the host was not dialled again on the tap: the sign-in had it up", dialsBeforeRevival + 1, nativeDials().length());
        String after = "gwlane-revive-after-" + run + ".txt";
        typeCommand("echo GWREVIVE_AFTER_$((6*7))_" + run + " | tee ./" + after);
        awaitJsTrue(VISIBLE_TERMINAL + ".includes('GWREVIVE_AFTER_42')");
        assertEquals("GWREVIVE_AFTER_42_" + run, awaitRevivalHostFile(after, "GWREVIVE_AFTER_42_" + run).getString("content").trim());
        screenshot("revive-recovered-terminal");
        JSONObject revived = sshdSince(beforeRevival, "revive-recovered-connect");
        assertTrue("the revival logged in to the host again, through the gateway, with the same vault key: " + revived,
                revived.getInt("connections") >= 1 && acceptedFingerprints(revived).contains(fingerprint));
        JSONArray dials = nativeDials();
        assertEveryDialWentThroughTheGateway(dials);
        assertEquals("no signOut/provider-clear call", 0, google.clearCalls);
        assertNoRoutingTokenEscaped();
        Log.i(TAG,"SIGN_IN_REVIVAL "+new JSONObject().put("journalAtLoss",journalAtLoss)
                .put("dials",dials.length()).put("gatewayChallenges",backend.gatewayAuthChallenges)
                .put("interactive",google.interactiveCalls).put("backgroundSignIns",google.interactiveCalls-signInsBeforeLoss-1)
                .put("beforeFile",before).put("afterFile",after).put("recoveredLogins",revived.getInt("connections"))
                .put("dialsByTheSignIn",dials.length()-dialsBeforeRevival));
    }

    private void submitAuthLossVaultPhrase() throws Exception {
        setValue("[data-testid=vault-unlock-passphrase]", "pocketshell-vault-test-passphrase gateway");
        click("[data-testid=vault-unlock-submit]");
    }

    /** A host tool from the compact workspace's overflow (⋮) sheet; the phone has no Settings icon strip (#3121). */
    private void openHostTool(String tool) throws Exception {
        JsVisibility.tapVisible(".workspace button[aria-label=More]", this::evalRaw);
        String row = "[data-testid=host-overflow-" + tool + "]";
        awaitJsTrue("!!document.querySelector('" + row + "')");
        click(row);
    }

    /**
     * Settings from wherever the journey stands: the host list has the picker's
     * own header gear; inside a workspace it is a row of the ⋮ menu (#3121).
     */
    private void openSettingsFromCurrentScreen() throws Exception {
        String pickerGear = ".picker .header-actions button[title=Settings]";
        if ("true".equals(evalString("String(!!document.querySelector('" + pickerGear + "'))"))) click(pickerGear);
        else openHostTool("settings");
    }

    private void lockVaultThroughSettings() throws Exception {
        openSettingsFromCurrentScreen();
        awaitJsTrue("!!document.querySelector('#settings-tab-advanced')");
        click("#settings-tab-advanced");
        awaitJsTrue("!!document.querySelector('[data-testid=vault-lock]')");
        evalString("(()=>{document.querySelector('[data-testid=vault-lock]').scrollIntoView({block:'center'});return 'visible';})()");
        click("[data-testid=vault-lock]");
        awaitJsTrue("document.querySelector('[data-testid=vault-settings] [role=status]')?.textContent.includes('Vault locked.')");
    }

    private void scrollVisible(String selector) throws Exception {
        evalString("(()=>{const e=document.querySelector("+JSONObject.quote(selector)+");if(!e)throw new Error('missing control');e.scrollIntoView({block:'nearest'});return 'visible';})()");
    }

    private void installVaultCustodyWitness() throws Exception {
        evalRaw("(()=>{window.__gwVaultWitness={recalls:0,released:0,held:0,events:[]};const call=window.Capacitor.nativePromise.bind(window.Capacitor);"
                +"window.Capacitor.nativePromise=function(plugin,method,options){const result=call(plugin,method,options);return result.then(reply=>{"
                +"if(plugin==='VaultDeviceKey' && method==='recall' && typeof reply?.record==='string')window.__gwVaultWitness.recalls++;"
                +"if(plugin==='SshKeyVault' && method==='holdVaultKey'){window.__gwVaultWitness.held++;window.__gwVaultWitness.events.push('held');}"
                +"if(plugin==='SshKeyVault' && method==='releaseVaultKeys'){window.__gwVaultWitness.released+=Number(reply?.released??0);window.__gwVaultWitness.events.push('released:'+Number(reply?.released??0));}"
                +"return reply;});};return 'observing';})()");
    }

    private int rememberedRecalls() throws Exception {return Integer.parseInt(evalString("String(window.__gwVaultWitness.recalls)"));}

    /**
     * #3189: a lost sign-in is shown, not acted on — the saved rows stay behind
     * one "You're signed out — Sign in" banner, the chip reads Signed out, and no
     * vault sheet or Google UI opens by itself.
     */
    private void awaitAuthLossGoogleAction() throws Exception {
        awaitJsTrue("!!document.querySelector('[data-testid=server-reauth-sign-in]')"
                + " && document.querySelector('[data-testid=account-chip]')?.dataset.syncPhase === 'reauth'"
                + " && !document.querySelector('[data-testid=vault-unlock-gate]')", 120_000);
    }

    /** Hash opaque on-device persistence only; no token, remembered DEK, or PEM enters diagnostics. */
    private JSONObject authLossProtectedBytes() throws Exception {
        JSONObject result = new JSONObject();
        for (String name : new String[]{"pocketshell-gateway-pairings", "pocketshell-trusted-host-revisions", "pocketshell_vault_device_v1"}) {
            File file = new File(new File(targetContext().getDataDir(), "shared_prefs"), name + ".xml");
            assertTrue("protected fixture record must exist: " + name, file.isFile());
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file.toPath()));
            result.put(name, Base64.getEncoder().encodeToString(digest));
        }
        return result;
    }

    /** Only read existing public native identity/pairing/floor metadata. Never install or erase it. */
    private JSONObject authLossPublicTrust() throws Exception {
        evalRaw("(() => {window.__gwAuthTrust=null; (async()=>{try{"
                + "const api=window.Capacitor.Plugins; const account=await api.GoogleSync.accountId();"
                + "const rows=await api.GatewayPairing.list({requestId:'authloss-read-only'});"
                + "const row=rows.pairings.find(r=>r.deviceId===" + JSONObject.quote(hello.getString("deviceId")) + ");"
                + "const floors=await api.GatewayPairing.trustedRevisions({accountId:account.accountId,vaultId:row.vaultId});"
                + "delete row.pairedAtEpochMs; window.__gwAuthTrust={row,floors:floors.floors,"
                + "sameAccount:account.accountId===" + JSONObject.quote("google:" + hello.getString("sub")) + "};"
                + "}catch(e){window.__gwAuthTrust={error:String(e?.message??e)};}})();return 'reading';})()");
        awaitJsTrue("window.__gwAuthTrust!==null");
        JSONObject result = new JSONObject(evalString("JSON.stringify(window.__gwAuthTrust)"));
        assertFalse("public trust metadata readable", result.has("error"));
        assertTrue("native verified identity stays in the fixture account", result.getBoolean("sameAccount"));
        return result;
    }

    private JSONObject awaitAuthLossHostFile(String name, String content) throws Exception {
        return awaitHostFile(name, content, "authloss-io");
    }

    /** The revival journey's host files, under their own phase for the result checker (#3199). */
    private JSONObject awaitRevivalHostFile(String name, String content) throws Exception {
        return awaitHostFile(name, content, "revive-io");
    }

    private JSONObject awaitHostFile(String name, String content, String phase) throws Exception {
        long deadline = SystemClock.uptimeMillis() + WAIT_TIMEOUT_MILLIS;
        JSONObject reply;
        do {
            reply = controller(new JSONObject().put("op", "host-file").put("name", name).put("phase", phase));
            if (reply.optBoolean("exists") && "regular".equals(reply.optString("type")) && reply.optInt("readExitCode", -1) == 0
                    && content.equals(reply.optString("content").trim())) return reply;
            Thread.sleep(100);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("independent Docker terminal file missing or wrong: " + reply);
    }

    private JSONObject awaitOnboardingHostFile(String name,String content) throws Exception {
        long deadline=SystemClock.uptimeMillis()+WAIT_TIMEOUT_MILLIS;
        JSONObject reply;
        do {
            reply=controller(new JSONObject().put("op","host-file").put("name",name).put("phase","onboarding-io"));
            if(reply.optBoolean("exists") && "regular".equals(reply.optString("type")) && reply.optInt("readExitCode",-1)==0
                    && content.equals(reply.optString("content").trim())) return reply;
            Thread.sleep(100);
        } while(SystemClock.uptimeMillis()<deadline);
        throw new AssertionError("independent onboarding terminal file missing or wrong: "+reply);
    }

    private void observeOnboardingGates() throws Exception {
        evalRaw("(() => {window.__gwOnboardingGates={create:0,unlock:0};const seen=new WeakSet();"
                +"const record=()=>{for(const gate of document.querySelectorAll('[data-testid=vault-unlock-gate]')){"
                +"if(seen.has(gate))continue;seen.add(gate);window.__gwOnboardingGates[gate.querySelector('[data-testid=vault-setup]')?'create':'unlock']++;}};"
                +"new MutationObserver(record).observe(document.body,{childList:true,subtree:true});record();return 'observing';})()");
    }

    private JSONObject onboardingGates() throws Exception {return new JSONObject(evalString("JSON.stringify(window.__gwOnboardingGates)"));}

    private void logSetupGeometry() throws Exception {
        Log.i(TAG,"ONBOARDING_SETUP_DOM "+evalString("JSON.stringify((()=>{const rect=e=>{if(!e)return null;const r=e.getBoundingClientRect();return {left:r.left,top:r.top,right:r.right,bottom:r.bottom};};const style=getComputedStyle(document.documentElement);const selectors=['.vault-scrim','.vault-setup-dialog','[data-testid=vault-setup]','[data-testid=vault-setup-new]','[data-testid=vault-setup-again]','[data-testid=vault-setup-create]','[data-testid=vault-setup-cancel]'];return {innerWidth,innerHeight,dpr:devicePixelRatio,visualViewport:visualViewport?{width:visualViewport.width,height:visualViewport.height,offsetTop:visualViewport.offsetTop,offsetLeft:visualViewport.offsetLeft,scale:visualViewport.scale}:null,insets:{top:style.getPropertyValue('--ps-inset-top'),bottom:style.getPropertyValue('--ps-inset-bottom')},bounds:Object.fromEntries(selectors.map(s=>[s,rect(document.querySelector(s))]))};})())"));
        scenario.onActivity(activity->{
            android.graphics.Rect visible=new android.graphics.Rect();WebView view=activity.getBridge().getWebView();view.getWindowVisibleDisplayFrame(visible);
            androidx.core.view.WindowInsetsCompat insets=androidx.core.view.ViewCompat.getRootWindowInsets(view);
            int[] origin=new int[2];view.getLocationOnScreen(origin);
            Log.i(TAG,"ONBOARDING_SETUP_NATIVE origin="+origin[0]+","+origin[1]+" view="+view.getWidth()+"x"+view.getHeight()+" frame="+visible
                +" bars="+(insets==null?"null":insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars()))
                +" ime="+(insets==null?"null":insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())));
        });
    }

    private void refreshServers() throws Exception {
        evalString("(() => {const b=[...document.querySelectorAll('.trusted-servers button')].find(n=>n.textContent.trim()==='Refresh servers');"
                +"if(!b)throw new Error('no Refresh servers action');"+JsVisibility.clickNode("b","Refresh servers")+"return 'clicked';})()");
    }

    /** Metadata-only PTY witness; forwards original native arguments/results unchanged. */
    private void installTrustedPtyDiagnostics() throws Exception {
        assertEquals("installed", evalString("(() => {"
                + "window.__gwPty=[];window.__gwPtyDropped=0;"
                + "const push=e=>{if(window.__gwPty.length<512)window.__gwPty.push(e);else window.__gwPtyDropped++;};"
                + "const bytes=s=>{try{return atob(s??'').length;}catch{return -1;}};"
                + "const nativePromise=window.Capacitor.nativePromise.bind(window.Capacitor);"
                + "window.Capacitor.nativePromise=(plugin,method,options)=>{"
                + "if(plugin!=='SshCapability'||!['openPty','writePty','readPty','closePty'].includes(method))return nativePromise(plugin,method,options);"
                + "const ref=o=>({connectionId:o?.connectionId??null,generationId:o?.generationId??null,channelId:o?.channelId??null,sequence:o?.sequence??null});"
                + "push({at:Date.now(),kind:'call',method,...ref(options),byteCount:method==='writePty'?bytes(options?.dataBase64):0,attachCommand:method==='openPty'&&String(options?.command??'').includes('pocketshell sessions attach')});"
                + "return nativePromise(plugin,method,options).then(result=>{push({at:Date.now(),kind:'result',method,...ref(result),byteCount:method==='readPty'?bytes(result?.dataBase64):0,eof:result?.eof===true});return result;},error=>{push({at:Date.now(),kind:'rejected',method,...ref(options)});throw error;});"
                + "};return 'installed';})()"));
    }

    private void logTrustedPtyDiagnostics(String stage) throws Exception {
        JSONObject evidence = new JSONObject(evalString("JSON.stringify((() => {"
                + "const t=[...document.querySelectorAll('.terminal-pane textarea')].find(n=>n.offsetParent!==null)??[...document.querySelectorAll('.xterm-helper-textarea')].find(n=>n.offsetParent!==null);"
                + "const r=t?.getBoundingClientRect();"
                + "return {innerWidth,innerHeight,terminalTextareaPresent:!!t,terminalFocused:!!t&&document.activeElement===t,textareaValueLength:t?.value?.length??0,selectionStart:t?.selectionStart??null,selectionEnd:t?.selectionEnd??null,textareaRect:r?{x:r.x,y:r.y,width:r.width,height:r.height}:null,pty:window.__gwPty??[],ptyDropped:window.__gwPtyDropped??0,journal:(window.__pocketshellConnectionJournal??[]).slice(-8).map(e=>({phase:e.phase,selectedId:e.selectedId,transportId:e.transportId,generationId:e.generationId}))};"
                + "})())"));
        JSONArray events = evidence.getJSONArray("pty");
        evidence.remove("pty");
        Log.i(TAG, "GATEWAY_TRUSTED_PTY " + evidence.put("stage", stage).put("ptyEvents", events.length()));
        for (int i = 0; i < events.length(); i++)
            Log.i(TAG, "GATEWAY_TRUSTED_PTY_EVENT " + events.getJSONObject(i).put("stage", stage));
    }

    private void captureTrustedFailure(String name) {
        try { screenshot("trusted-vault-terminal"); }
        catch (Throwable unavailable) { Log.w(TAG, "trusted native frame unavailable: " + unavailable.getClass().getSimpleName()); }
        try { logTrustedPtyDiagnostics("failed-before-width-restore"); }
        catch (Throwable unavailable) { Log.w(TAG, "trusted PTY evidence unavailable: " + unavailable.getClass().getSimpleName()); }
        try {
            JSONObject metadata = controller(new JSONObject().put("op", "host-file").put("name", name).put("phase", "trusted-io"));
            metadata.remove("content");
            Log.i(TAG, "GATEWAY_TRUSTED_FILE_FAILURE " + metadata);
        } catch (Throwable unavailable) { Log.w(TAG, "trusted host evidence unavailable: " + unavailable.getClass().getSimpleName()); }
    }

    /** One typed command; independently observe actual completion without retyping. */
    private String awaitTrustedHostFile(String name, String expected) throws Exception {
        long deadline = SystemClock.uptimeMillis() + 20_000;
        JSONObject reply = null;
        String content = "";
        do {
            reply = controller(new JSONObject().put("op", "host-file").put("name", name).put("phase", "trusted-io"));
            content = reply.getString("content").trim();
            JSONObject metadata = new JSONObject(reply.toString());
            metadata.remove("content");
            Log.i(TAG, "GATEWAY_TRUSTED_FILE " + metadata);
            assertEquals("independent host exec succeeds: " + reply, 0, reply.getInt("hostExecExitCode"));
            if (expected.equals(content) && reply.optBoolean("exists") && "regular".equals(reply.optString("type")) && reply.getInt("readExitCode") == 0) break;
            Thread.sleep(100);
        } while (SystemClock.uptimeMillis() < deadline);
        assertNotNull("independent file status was read", reply);
        assertTrue("the command created the independent host file: " + reply, reply.getBoolean("exists"));
        assertEquals("the command wrote a regular file", "regular", reply.getString("type"));
        assertTrue("the independent file has bytes", reply.getLong("sizeBytes") > 0);
        assertEquals("independent host read succeeds: " + reply, 0, reply.getInt("readExitCode"));
        assertEquals("independent host read has no error", "", reply.getString("readStderr"));
        return content;
    }

    private void awaitTrustedReadAfter(int previous) throws Exception {
        long deadline = SystemClock.uptimeMillis() + WAIT_TIMEOUT_MILLIS;
        while (backend.trustedReads <= previous && SystemClock.uptimeMillis() < deadline) Thread.sleep(50);
        assertTrue("the new encrypted descriptor was fetched through native /settings", backend.trustedReads > previous);
    }

    JSONObject fixture() throws Exception {
        return new JSONObject(shell("cat " + requiredArgument("vaultFixture")));
    }

    void selectVariant(String variant) throws Exception {
        backend.vaultSlots = new JSONObject(fixture().getJSONObject("variants").getJSONObject(variant).toString());
    }

    String authorizeVault(String phase) throws Exception {
        phoneFingerprint = controller(new JSONObject().put("op", "authorize")
                .put("publicKey", fixture().getString("publicKey")).put("phase", phase)).getString("fingerprint");
        return phoneFingerprint;
    }

    /**
     * A fresh signed-out start. #3189 keeps the saved server list when a sign-in is lost (rows plus a
     * "You're signed out" banner); a journey that starts from no account at all drops a list an earlier
     * journey left and reloads, so it begins where a first launch does.
     */
    private void awaitFreshSignedOutPicker() throws Exception {
        awaitJsTrue("!!document.querySelector('[data-testid=server-google-login]')"
                + " || !!document.querySelector('[data-testid=server-reauth]')", 60_000);
        if (exists("[data-testid=server-reauth]")) {
            evalRaw("localStorage.removeItem('pocketshell.trustedServers.v1'); location.reload(); 'reload'");
            awaitJsTrue("!!document.querySelector('[data-testid=server-google-login]')", 60_000);
        }
    }

    void launchSignedInLocked() throws Exception {
        scenario = ActivityScenario.launch(SharedShellLaunch.intent());
        awaitFreshSignedOutPicker();
        evalRaw("localStorage.removeItem('" + SHARED_SETTINGS_KEY + "'); localStorage.setItem('" + HOSTS_KEY + "','[]'); localStorage.removeItem('ps.lastFolder.gw-dev'); localStorage.removeItem('ps.lastFolder.gw-missing'); 'empty'");
        click("[data-testid=server-google-login]");
        awaitJsTrue("!!document.querySelector('[data-testid=vault-unlock-gate]')", 60_000);
    }

    /** Only the Google provider and sync API are fake: normal visible sign-in and vault unlock. */
    void launchSignedInAndUnlocked() throws Exception {
        if (backend.vaultSlots == null) selectVariant("active");
        launchSignedInLocked();
        setValue("[data-testid=vault-unlock-passphrase]", "pocketshell-vault-test-passphrase gateway");
        click("[data-testid=vault-unlock-submit]");
        awaitJsTrue("!!document.querySelector('[data-testid=trusted-server-connect]:not([disabled])')", 120_000);
        installDialRecorder();
    }

    /** Relaunch refusal cases with normal authentication; protected trust floors remain intact. */
    private void restartWithVariant(String variant) throws Exception {
        JSONArray recent = new JSONArray(evalString("JSON.stringify(window.__gwDials ?? [])"));
        for (int i = 0; i < recent.length(); i++) previousDials.put(recent.get(i));
        scenario.close(); scenario = null;
        for (String prefs : new String[]{AUTH_PREFS, "pocketshell_vault_device_v1"})
            clearFixturePreferences(prefs);
        selectVariant(variant);
        launchSignedInAndUnlocked();
    }

    /** Read only public native pairing/floor metadata; never install, remove or reset trust here. */
    private void assertInstalledTrustedRevision(int expected) throws Exception {
        String slot = null;
        java.util.Iterator<String> names = backend.vaultSlots.keys();
        while (names.hasNext()) {
            String name = names.next();
            if (name.startsWith("th-") && new JSONObject(backend.vaultSlots.getJSONObject(name).getString("data"))
                    .getString("deviceId").equals(hello.getString("deviceId"))) slot = name;
        }
        assertNotNull("the primary descriptor slot exists", slot);
        evalRaw("(() => {window.__gwTrustRead=null; const plugin=window.Capacitor.Plugins.GatewayPairing;"
                + "(async()=>{try{const rows=await plugin.list({requestId:'gwlane-read-trust'});"
                + "const row=rows.pairings.find(r=>r.deviceId===" + JSONObject.quote(hello.getString("deviceId")) + ");"
                + "const result=await plugin.trustedRevisions({accountId:" + JSONObject.quote("google:" + hello.getString("sub"))
                + ",vaultId:row.vaultId});window.__gwTrustRead={revision:row.trustedRevision,floor:result.floors["
                + JSONObject.quote(slot) + "]};}catch(e){window.__gwTrustRead={error:String(e?.message??e)};}})();return 'reading';})()");
        awaitJsTrue("window.__gwTrustRead !== null");
        JSONObject state = new JSONObject(evalString("JSON.stringify(window.__gwTrustRead)"));
        assertFalse("native trust metadata is readable: " + state, state.has("error"));
        assertEquals("the native pairing retains its authenticated revision", expected, state.getInt("revision"));
        assertEquals("the native rollback floor remains enforced", expected, state.getInt("floor"));
        Log.i(TAG, "TRUSTED_REVISION " + state);
    }

    /** Tap an account host and return the picker's error (the dial must fail). */
    private String dialExpectingError(String host) throws Exception {
        evalRaw("(() => {const e=document.querySelector('.picker p.error'); if(e) e.textContent=''; return 'ok';})()");
        tapHost(host);
        awaitJsTrue(PICKER_ERROR + " !== '' || !!document.querySelector('button[title=\"Back to hosts\"]')", 120_000);
        String error = evalString(PICKER_ERROR);
        assertFalse("the dial must be refused, not connected", exists("button[title=\"Back to hosts\"]"));
        Log.i(TAG, "refused " + host + ": " + error);
        return error;
    }

    /**
     * Taps the host's Connect button. The visibility guard returns 'FAILED: ...' without clicking when the
     * button is missing, hidden or covered (a list still refreshing, a sheet still sliding), and that string
     * used to be dropped, so the journey went on to wait for a dial that never started. Retry until the
     * click lands, then fail with the page-side reason.
     */
    void tapHost(String name) throws Exception {
        String script = "(() => {const button=[...document.querySelectorAll('[data-testid=trusted-server-connect]')].find((n)=>"
                + "n.textContent.includes(" + JSONObject.quote(name) + "));"
                + "if(!button) return 'FAILED: no trusted server ' + " + JSONObject.quote(name) + ";"
                + JsVisibility.clickNode("button", "trusted server " + name) + "return 'ok';})()";
        long deadline = SystemClock.uptimeMillis() + 15_000;
        String raw;
        do {
            try {
                raw = evalRaw(script);
            } catch (AssertionError guardFailure) {
                raw = String.valueOf(guardFailure.getMessage()); // evalRaw rethrows a guard 'FAILED: ...'; retry
            }
            if ("\"ok\"".equals(raw)) return;
            Thread.sleep(250);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("tapHost never clicked " + name + ": " + raw);
    }

    void typeCommand(String command) throws Exception {
        scenario.onActivity(activity -> activity.getBridge().getWebView().requestFocus());
        String result = evalString("JSON.stringify((() => {"
                + "const textarea=" + VISIBLE_TEXTAREA + ";"
                + "if(!textarea) throw new Error('no visible terminal'); textarea.focus();"
                + "const transfer=new DataTransfer();transfer.setData('text/plain'," + JSONObject.quote(command) + ");"
                + "textarea.dispatchEvent(new ClipboardEvent('paste',{clipboardData:transfer,bubbles:true,cancelable:true}));"
                + "return {focused:document.activeElement===textarea};})())");
        assertTrue("the terminal holds focus for typing: " + result, new JSONObject(result).getBoolean("focused"));
        awaitJsTrue(VISIBLE_TERMINAL + ".includes(" + JSONObject.quote(command.substring(0, Math.min(8, command.length()))) + ")");
        // Remote echo is asynchronous; initial paste focus is no longer a
        // precondition for the later hardware Enter (CI run 43710655205).
        // Reacquire the currently visible textarea, then arm a receipt that an
        // unrelated keyup cannot consume. Do not resend Enter on a timeout.
        awaitNativeWebViewFocus();
        assertEquals("terminal owns the hardware Enter", "focused", evalString(terminalEnterScript()));
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER);
        awaitJsTrue("(window.__gwKeyUps ?? []).includes('Enter')");
    }

    /**
     * sendKeyDownUpSync is delivered to the focused window's focused view, so the
     * activity must hold window focus and the WebView view focus at that instant;
     * a transient focus loss during remote echo otherwise drops the Enter silently
     * (CI runs 43710655205, 43722666042). Wait for both, never resend the key.
     */
    private void awaitNativeWebViewFocus() throws Exception {
        inputGuard.beforeFirstInjectedInput("typeCommand", this::evalRaw,
                action -> scenario.onActivity(action::accept));
        long deadline = SystemClock.uptimeMillis() + WAIT_TIMEOUT_MILLIS;
        String last = "";
        while (SystemClock.uptimeMillis() < deadline) {
            final String[] state = new String[1];
            final boolean[] ready = new boolean[1];
            scenario.onActivity(activity -> {
                android.webkit.WebView webView = activity.getBridge().getWebView();
                webView.requestFocus();
                ready[0] = activity.hasWindowFocus() && webView.hasWindowFocus() && webView.isFocused();
                state[0] = "activityWindowFocus=" + activity.hasWindowFocus()
                        + ", webViewWindowFocus=" + webView.hasWindowFocus()
                        + ", webViewFocused=" + webView.isFocused();
            });
            last = state[0];
            if (ready[0]) return;
            SystemClock.sleep(250);
        }
        fail("native WebView never held window and view focus before hardware Enter: " + last);
    }

    private static String terminalEnterScript() {
        return "(() => {const textarea=" + VISIBLE_TEXTAREA + ";"
                + "if(!textarea) throw new Error('no visible terminal'); textarea.focus();"
                + "if(document.activeElement!==textarea) throw new Error('terminal did not take focus');"
                + "window.__gwKeyUps=[]; const receipt=(e)=>{if(e.key!=='Enter') return;"
                + "window.__gwKeyUps.push(e.key); textarea.removeEventListener('keyup',receipt);};"
                + "textarea.addEventListener('keyup',receipt); return 'focused';})()";
    }

    /** The visible pane's row count once it has stayed the same for 4 consecutive polls ~250 ms apart. */
    private int settledVisibleRows() throws Exception {
        long deadline = SystemClock.uptimeMillis() + WAIT_TIMEOUT_MILLIS;
        int last = visibleRows();
        List<Integer> seen = new ArrayList<>(List.of(last));
        int steady = 0;
        while (steady < 3) {
            assertTrue("the pane's row count never settled after the resize (seen " + seen + ")",
                    SystemClock.uptimeMillis() < deadline);
            Thread.sleep(250);
            int now = visibleRows();
            if (now != last) seen.add(now);
            steady = (now == last && now > 0) ? steady + 1 : 0;
            last = now;
        }
        Log.i(TAG, "GATEWAY_RESIZE_ROWS " + seen);
        return last;
    }

    private int visibleRows() throws Exception {
        return Integer.parseInt(evalString("String([...document.querySelectorAll('.xterm-rows')].find((n)=>n.offsetParent!==null)?.children.length ?? 0)"));
    }

    private int hostRows(String file, String phase) throws Exception {
        long deadline = SystemClock.uptimeMillis() + 20_000;
        String content = "";
        while (SystemClock.uptimeMillis() < deadline) {
            content = hostFile(file, phase).trim();
            if (content.matches("\\d+ \\d+")) return Integer.parseInt(content.split(" ")[0]);
            Thread.sleep(300);
        }
        throw new AssertionError("the host never wrote its terminal size to " + file + ": " + content);
    }

    String hostFile(String name, String phase) throws Exception {
        return controller(new JSONObject().put("op", "host-file").put("name", name).put("phase", phase)).getString("content");
    }

    private void setWebViewWidthFraction(float fraction) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        scenario.onActivity(activity -> {
            WebView webView = activity.getBridge().getWebView();
            ViewGroup.LayoutParams params = webView.getLayoutParams();
            View parent = (View) webView.getParent();
            params.width = fraction >= 1f ? ViewGroup.LayoutParams.MATCH_PARENT : Math.round(parent.getWidth() * fraction);
            webView.setLayoutParams(params);
            done.countDown();
        });
        assertTrue(done.await(5, TimeUnit.SECONDS));
    }

    private void setWebViewHeightFraction(float fraction) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        scenario.onActivity(activity -> {
            WebView webView = activity.getBridge().getWebView();
            ViewGroup.LayoutParams params = webView.getLayoutParams();
            View parent = (View) webView.getParent();
            params.height = fraction >= 1f ? ViewGroup.LayoutParams.MATCH_PARENT : Math.round(parent.getHeight() * fraction);
            webView.setLayoutParams(params);
            done.countDown();
        });
        assertTrue(done.await(5, TimeUnit.SECONDS));
    }

    private String connectionPhase() throws Exception {
        return evalString("String([...(window.__pocketshellConnectionJournal ?? [])].at(-1)?.phase === 'live' ? 'connected' : 'pending')");
    }

    private static final String VISIBLE_TEXTAREA_SELECTOR = ".xterm .xterm-helper-textarea";

    JSONObject sshdSince(int mark, String phase) throws Exception {
        return controller(new JSONObject().put("op", "sshd-since").put("mark", mark).put("phase", phase));
    }

    static List<String> acceptedFingerprints(JSONObject sshd) throws Exception {
        List<String> out = new ArrayList<>();
        JSONArray accepted = sshd.getJSONArray("accepted");
        for (int i = 0; i < accepted.length(); i++) out.add(accepted.getJSONObject(i).getString("fingerprint"));
        return out;
    }

    /** Every native connect() the app made, with what it asked for (failed dials included). */
    void installDialRecorder() throws Exception {
        assertEquals("installed", evalString("(() => {window.__gwDials=[];window.__gwDialResults=[];"
                + "const nativePromise=window.Capacitor.nativePromise.bind(window.Capacitor);"
                + "window.Capacitor.nativePromise=(plugin,method,options)=>{"
                + "if(plugin==='SshCapability'&&method==='connect') window.__gwDials.push({at:Date.now(),"
                + "gateway:options?.gateway ?? null, link:options?.link ?? null, hostname:String(options?.hostname ?? ''),port:Number(options?.port ?? 0),"
                + "credentialKind:String(options?.credential?.kind ?? ''), handleId:String(options?.credential?.handleId ?? ''),"
                + " expectedHostKey:options?.expectedHostKey ?? null});"
                + "const pending=nativePromise(plugin,method,options);if(plugin!=='SshCapability'||method!=='connect')return pending;"
                + "const index=window.__gwDials.length-1;return pending.then(result=>{window.__gwDialResults.push({index,outcome:'fulfilled',connectionId:result.connectionId,generationId:result.generationId});return result;},"
                + "error=>{const code=/^[A-Z][A-Z0-9_]{0,63}$/.test(error?.code??'')?error.code:'OTHER';window.__gwDialResults.push({index,outcome:'rejected',code});throw error;});}; return 'installed';})()"));
    }

    JSONArray nativeDials() throws Exception {
        JSONArray result = new JSONArray(previousDials.toString());
        JSONArray current = new JSONArray(evalString("JSON.stringify(window.__gwDials ?? [])"));
        for (int i = 0; i < current.length(); i++) result.put(current.get(i));
        return result;
    }

    /** Public native transport identity from a successful shipping connect, never a fake id. */
    private JSONObject nativeConnectionRef(int dialIndex) throws Exception {
        JSONObject result = new JSONObject(evalString("JSON.stringify((window.__gwDialResults??[]).find(r=>r.index==="
                + dialIndex + "&&r.outcome==='fulfilled')??{})"));
        assertTrue("successful native dial exposes its connection identity: " + result, result.has("connectionId") && result.has("generationId"));
        return result;
    }

    /** Read-only shipping native state verifies the transport behind a visible terminal. */
    private String nativeConnectionState(JSONObject reference, String phase) throws Exception {
        JSONObject request = new JSONObject().put("requestId", "account-direct-" + phase)
                .put("connectionId", reference.getString("connectionId")).put("generationId", reference.getString("generationId"));
        evalRaw("(() => {window.__gwConnectionRead=null;window.Capacitor.nativePromise('SshCapability','getConnectionState',"
                + request + ").then(r=>{window.__gwConnectionRead={state:r.state};},e=>{window.__gwConnectionRead={error:String(e?.code??e)};});return 'reading';})()");
        awaitJsTrue("window.__gwConnectionRead!==null");
        JSONObject reply = new JSONObject(evalString("JSON.stringify(window.__gwConnectionRead)"));
        assertFalse("native transport state is readable: " + reply, reply.has("error"));
        return reply.getString("state");
    }

    /** D28: no gateway host is ever dialled as plain SSH. */
    void assertEveryDialWentThroughTheGateway(JSONArray dials) throws Exception {
        assertTrue("the recorder saw native dials", dials.length() > 0);
        for (int i = 0; i < dials.length(); i++) {
            JSONObject dial = dials.getJSONObject(i);
            JSONObject gateway = dial.optJSONObject("gateway");
            assertNotNull("dial " + i + " went through the gateway: " + dial, gateway);
            assertEquals(hello.getString("serverUrl"), gateway.getString("serverUrl"));
            assertTrue("no link marker: " + dial, dial.isNull("link"));
            assertEquals("a stored key, never a password", "key-handle", dial.getString("credentialKind"));
            assertTrue("the pin never comes from JS: " + dial, dial.isNull("expectedHostKey"));
        }
    }

    /** The routing tokens the fake broker minted never reach WebView state or the app's logcat. */
    private void assertNoRoutingTokenEscaped() throws Exception {
        String dump = evalString("JSON.stringify({local: Object.entries(localStorage), session: Object.entries(sessionStorage),"
                + " html: document.documentElement.outerHTML, dials: window.__gwDials})");
        String pid = shell("pidof " + targetContext().getPackageName()).trim();
        String logcat = shell("logcat -d -v brief --pid=" + pid);
        for (String token : backend.mints) {
            String signature = token.substring(token.lastIndexOf('.') + 1);
            assertFalse("a routing token reached WebView state", dump.contains(signature));
            assertFalse("a routing token reached logcat", logcat.contains(signature));
        }
        assertFalse("the Google ID token reached WebView state", dump.contains(FakeGoogle.SIGNATURE));
    }

    // ---- the account: two gateway hosts as the desktop wrote them -------------

    private JSONObject accountHosts() throws Exception {
        JSONObject device = new JSONObject().put("serverUrl", hello.getString("serverUrl")).put("deviceId", hello.getString("deviceId"));
        JSONObject missing = new JSONObject().put("serverUrl", hello.getString("serverUrl")).put("deviceId", hello.getString("missingDeviceId"));
        return new JSONObject().put("hosts", new JSONArray()
                .put(new JSONObject().put("name", DEVICE_HOST).put("hostname", "gw-dev.gateway").put("port", 22)
                        .put("user", hello.getString("user")).put("gateway", device))
                .put(new JSONObject().put("name", MISSING_HOST).put("hostname", "gw-missing.gateway").put("port", 22)
                        .put("user", hello.getString("user")).put("gateway", missing)));
    }

    private static String encrypt(String plaintext) throws Exception {
        SecureRandom random = new SecureRandom();
        byte[] salt = new byte[16];
        byte[] iv = new byte[12];
        random.nextBytes(salt);
        random.nextBytes(iv);
        int iterations = 100_000;
        byte[] key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(new PBEKeySpec(PASSPHRASE.toCharArray(), salt, iterations, 256)).getEncoded();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        byte[] ct = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        return new JSONObject().put("v", 1).put("kdf", "pbkdf2-sha256").put("iter", iterations)
                .put("salt", Base64.getEncoder().encodeToString(salt))
                .put("iv", Base64.getEncoder().encodeToString(iv))
                .put("ct", Base64.getEncoder().encodeToString(ct)).toString();
    }

    // ---- fake edges -----------------------------------------------------------

    /** Google's account chooser: a scripted ID token for the run's account. */
    static final class FakeGoogle implements GoogleSyncSession.SignInProvider {
        static final String SIGNATURE = "FAKEGOOGLEIDTOKEN3086gwlaneDoNotLeak";
        final String token;
        volatile int interactiveCalls;
        volatile int clearCalls;

        FakeGoogle(String sub, String email) {
            this(sub, email, System.currentTimeMillis() / 1000L + 3600L);
        }

        FakeGoogle(String sub, String email, long exp) {
            token = b64url("{\"alg\":\"RS256\",\"typ\":\"JWT\"}") + "."
                    + b64url("{\"sub\":\"" + sub + "\",\"email\":\"" + email + "\",\"exp\":" + exp + "}") + "." + SIGNATURE;
        }

        @Override
        public synchronized String obtainIdToken() throws SyncAuthException {
            // #3189: the only provider call is the user's own Sign in tap; a loss must
            // leave interactiveCalls unchanged until that tap (asserted after each loss).
            interactiveCalls++;
            return token;
        }

        @Override
        public void clearCredentialState() {
            clearCalls++;
        }
    }

    static String b64url(String json) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * The pocketshell-sync API: the encrypted account slot, and the broker's
     * {@code POST /gateway/token}, which signs a broker-shaped routing token
     * (RS256, iss/aud/scope/sub/email, 4 minutes) with the run's broker key
     * — or, while {@link #signWithWrongKey}, with a key the gateway does not
     * know (the 4401 step). The token's time claims come from the GATEWAY
     * HOST's clock ({@link #gatewayHostClockMs()}), never this device's:
     * the gateway checks iat/nbf against its own clock with no leeway, the
     * real broker shares that clock, and an emulator's is its own.
     */
    final class FakeSyncBackend implements GoogleSyncSession.Transport {
        final List<String> mints = Collections.synchronizedList(new ArrayList<>());
        volatile boolean signWithWrongKey;
        private final PrivateKey brokerKey;
        private final PrivateKey wrongKey;
        private final String kid;
        private String data;
        /** Key-vault W4: the account's `vault` / `vk-*` slots, when the journey has a vault. */
        JSONObject vaultSlots;
        int writes;
        volatile int trustedReads;
        volatile boolean unavailableMe;
        volatile boolean vaultHeaderOffline;
        volatile CountDownLatch vaultHeaderGate;
        final CountDownLatch vaultHeaderRequested = new CountDownLatch(1);
        volatile boolean atomicInitialization;
        volatile boolean unavailableInitialize;
        volatile int vaultEpoch=1;
        volatile int meReads;
        volatile int initializations;
        volatile int initializeAttempts;
        volatile String initializedAuth;
        volatile String initializationBody;
        private String nextUnauthorizedPath;
        volatile int authChallenges;
        volatile int gatewayAuthChallenges;
        volatile long routingLifetimeSeconds = 240;
        synchronized void rejectNext(String path) { nextUnauthorizedPath = path; }
        /** #3189: when set, GET /me is held here (outside the lock, so every other route still answers). */
        volatile java.util.concurrent.CountDownLatch meGate;
        final java.util.concurrent.atomic.AtomicInteger meHeld = new java.util.concurrent.atomic.AtomicInteger();
        final List<String> reads = Collections.synchronizedList(new ArrayList<>());

        FakeSyncBackend() throws Exception {
            byte[] der = Base64.getDecoder().decode(requiredArgument("gatewayBrokerKeyPkcs8Base64"));
            brokerKey = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            wrongKey = generator.generateKeyPair().getPrivate();
            kid = requiredArgument("gatewayBrokerKid");
        }

        synchronized void seed(String envelope) {
            data = envelope;
        }

        @Override
        public GoogleSyncSession.Response send(String method, String url, Map<String, String> headers, String body) throws IOException {
            String path = url.replaceFirst("^https://[^/]+", "");
            if ("GET".equals(method) && "/settings/vault".equals(path)) {
                if (vaultHeaderOffline) throw new java.net.SocketTimeoutException("vault header fixture is offline");
                CountDownLatch vaultGate = vaultHeaderGate;
                if (vaultGate != null) {
                    vaultHeaderRequested.countDown();
                    try {
                        if (!vaultGate.await(60, TimeUnit.SECONDS))
                            throw new java.net.SocketTimeoutException("vault header fixture gate was not released");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException("vault header fixture was interrupted", interrupted);
                    }
                }
            }
            java.util.concurrent.CountDownLatch gate = meGate;
            if (gate != null && "GET".equals(method) && "/me".equals(path)) {
                meHeld.incrementAndGet();
                try { gate.await(10, java.util.concurrent.TimeUnit.MINUTES); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                finally { meHeld.decrementAndGet(); }
            }
            return sendLocked(method, url, headers, body);
        }

        private synchronized GoogleSyncSession.Response sendLocked(String method, String url, Map<String, String> headers, String body) {
            String path = url.replaceFirst("^https://[^/]+", "");
            if ("GET".equals(method)) reads.add(path);
            if (("GET".equals(method) || ("POST".equals(method) && "/gateway/token".equals(path))) && path.equals(nextUnauthorizedPath)) {
                nextUnauthorizedPath = null;
                authChallenges++;
                if ("/gateway/token".equals(path)) gatewayAuthChallenges++;
                return new GoogleSyncSession.Response(401, "{\"message\":\"Unauthorized\"}");
            }
            if (!("Bearer " + google.token).equals(headers.get("Authorization"))) {
                return new GoogleSyncSession.Response(401, "{\"message\":\"Unauthorized\"}");
            }
            try {
                if ("GET".equals(method) && "/me".equals(path)) {
                    if(unavailableMe) return new GoogleSyncSession.Response(503,"{\"message\":\"account service unavailable\"}");
                    meReads++;
                    return new GoogleSyncSession.Response(200,new JSONObject().put("sub", hello.getString("sub")).put("email", hello.getString("email")).toString());
                }
                if(atomicInitialization && "GET".equals(method) && "/vault/status".equals(path)) {
                    JSONObject status=new JSONObject().put("epoch",vaultEpoch).put("hasVerifier",initializedAuth!=null).put("retryAfter",0);
                    if(vaultSlots.has("vault")) status.put("kdf",new JSONObject(vaultSlots.getJSONObject("vault").getString("data")).getJSONObject("kdf"));
                    return new GoogleSyncSession.Response(200,status.toString());
                }
                if(atomicInitialization && "POST".equals(method) && "/vault/initialize".equals(path)) {
                    initializeAttempts++;
                    if(unavailableInitialize) return new GoogleSyncSession.Response(503,"{\"error\":\"vault_not_configured\"}");
                    JSONObject request=new JSONObject(body);
                    if(request.length()!=3 || !request.has("data") || !request.has("auth") || !request.has("epoch")
                            || !request.getString("auth").matches("[A-Za-z0-9_-]{43}")) return new GoogleSyncSession.Response(400,"{\"error\":\"invalid_request\"}");
                    JSONObject header=new JSONObject(request.getString("data"));
                    if(request.getInt("epoch")!=vaultEpoch || header.getInt("epoch")!=vaultEpoch) return new GoogleSyncSession.Response(409,"{\"error\":\"epoch_mismatch\"}");
                    if(initializedAuth!=null || vaultSlots.has("vault")) return new GoogleSyncSession.Response(409,"{\"error\":\"vault_exists\"}");
                    if(header.getInt("v")!=1 || !"argon2id".equals(header.getJSONObject("kdf").getString("alg"))
                            || !header.has("wrappedDek") || !header.has("check") || !header.has("index")) return new GoogleSyncSession.Response(400,"{\"error\":\"invalid_request\"}");
                    // One synchronized fixture transaction, matching the native backend edge:
                    // either both header and verifier exist, or neither does.
                    vaultSlots.put("vault",new JSONObject().put("version",1).put("data",request.getString("data")));
                    initializedAuth=request.getString("auth");initializationBody=body;initializations++;writes++;
                    return new GoogleSyncSession.Response(201,new JSONObject().put("ok",true).put("version",1).put("epoch",vaultEpoch).toString());
                }
                if(atomicInitialization && "POST".equals(method) && "/vault/verify".equals(path)) {
                    if(initializedAuth==null) return new GoogleSyncSession.Response(404,"{\"error\":\"no_verifier\"}");
                    boolean matches=MessageDigest.isEqual(initializedAuth.getBytes(StandardCharsets.US_ASCII),new JSONObject(body).optString("auth").getBytes(StandardCharsets.US_ASCII));
                    return new GoogleSyncSession.Response(matches?200:401,matches?new JSONObject().put("ok",true).put("epoch",vaultEpoch).toString():"{\"error\":\"wrong_passphrase\",\"retryAfter\":0}");
                }
                if ("GET".equals(method) && "/settings".equals(path)) {
                    JSONArray slots = new JSONArray();
                    if (vaultSlots != null) {
                        java.util.Iterator<String> keys = vaultSlots.keys();
                        while (keys.hasNext()) {
                            String key = keys.next();
                            JSONObject row = vaultSlots.getJSONObject(key);
                            slots.put(new JSONObject().put("slot", key).put("version", row.getInt("version"))
                                    .put("size", row.getString("data").length()).put("updatedAt", "2026-11-05T00:00:00.000Z"));
                        }
                    }
                    return new GoogleSyncSession.Response(200, new JSONObject().put("slots", slots).toString());
                }
                if ("POST".equals(method) && "/gateway/token".equals(path)) {
                    if (body != null && !body.isEmpty()) return new GoogleSyncSession.Response(400, "{\"error\":\"bad_request\"}");
                    long hostTimeMs = gatewayHostClockMs();
                    long now = hostTimeMs / 1000L;
                    long lifetime = routingLifetimeSeconds;
                    String token = sign(new JSONObject().put("iss", hello.getString("issuer")).put("aud", "pocketshell-gateway")
                            .put("scope", "pocketshell.gateway").put("sub", hello.getString("sub"))
                            .put("email", hello.getString("email")).put("email_verified", true)
                            .put("nbf", now - 1).put("iat", now).put("exp", now + lifetime));
                    mints.add(token);
                    // Time claims only; a token never reaches a log line.
                    Log.i(TAG, "GATEWAY_MINT " + new JSONObject().put("iat", now).put("nbf", now - 1).put("exp", now + lifetime)
                            .put("hostTimeMs", hostTimeMs).put("lifetimeSeconds", lifetime));
                    return new GoogleSyncSession.Response(200, new JSONObject().put("token", token).put("token_type", "Bearer")
                            .put("expires_in", lifetime).put("expires_at", now + lifetime).toString());
                }
                if ("GET".equals(method) && path.startsWith("/settings/") && vaultSlots != null
                        && vaultSlots.has(path.substring("/settings/".length())) && !"/settings/main".equals(path)) {
                    String slot = path.substring("/settings/".length());
                    if (slot.startsWith("th-")) trustedReads++;
                    JSONObject stored = vaultSlots.getJSONObject(slot);
                    return new GoogleSyncSession.Response(200, new JSONObject().put("slot", slot)
                            .put("version", stored.getInt("version")).put("data", stored.getString("data")).toString());
                }
                if ("PUT".equals(method) || "DELETE".equals(method)) writes += 1;
                if ("GET".equals(method) && "/settings/main".equals(path)) {
                    if(data==null) return new GoogleSyncSession.Response(404,"{\"message\":\"no slot\"}");
                    return new GoogleSyncSession.Response(200, new JSONObject().put("slot", "main").put("version", 1)
                            .put("data", data).toString());
                }
                return new GoogleSyncSession.Response(404, "{\"message\":\"no route\"}");
            } catch (Exception error) {
                return new GoogleSyncSession.Response(500, "{\"message\":\"fixture error\"}");
            }
        }

        /**
         * The gateway host's clock, read from the lane controller at this
         * mint (it runs beside the gateway container on one kernel clock, and
         * stamps the answer before writing it, so it is never ahead of the
         * gateway's "now"). The runner keeps this device's clock seconds ahead
         * of that clock (scripts/lib/gateway-phone-clock.sh): a token stamped
         * from the device's was refused with 4401 "iat missing or in the
         * future" whenever an emulator led its host (main run 45261502924
         * read as "Your sign-in expired" at the pin-mismatch dial). A
         * controller that cannot answer fails the mint loudly; nothing falls
         * back to the device's clock.
         */
        private long gatewayHostClockMs() throws IOException {
            try {
                return controller(new JSONObject().put("op", "clock")).getLong("hostTimeMs");
            } catch (Exception | AssertionError error) {
                Log.e(TAG, "GATEWAY_CLOCK_UNAVAILABLE: the lane controller did not answer the gateway clock", error);
                throw new IOException("the gateway lane controller's clock is unavailable", error);
            }
        }

        private String sign(JSONObject claims) throws Exception {
            String input = b64url(new JSONObject().put("alg", "RS256").put("typ", "JWT").put("kid", kid).toString())
                    + "." + b64url(claims.toString());
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(signWithWrongKey ? wrongKey : brokerKey);
            signer.update(input.getBytes(StandardCharsets.US_ASCII));
            return input + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(signer.sign());
        }
    }

    // ---- the runner's host controller ------------------------------------------

    JSONObject controller(JSONObject request) throws Exception {
        int port = Integer.parseInt(requiredArgument("gatewayControllerPort"));
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("10.0.2.2", port), 10_000);
            socket.setSoTimeout(150_000);
            OutputStream out = socket.getOutputStream();
            out.write((request.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            String line = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8)).readLine();
            assertNotNull("the gateway lane controller closed without an answer to " + request, line);
            JSONObject reply = new JSONObject(line);
            assertTrue("the gateway lane controller failed " + request + ": " + reply, reply.optBoolean("ok"));
            return reply;
        }
    }

    // ---- WebView plumbing --------------------------------------------------------

    private String requiredArgument(String name) {
        String value = InstrumentationRegistry.getArguments().getString(name);
        assertNotNull("pass instrumentation argument " + name + " (scripts/connected-js-gateway-docker.sh does)", value);
        return value;
    }

    private boolean exists(String selector) throws Exception {
        return "true".equals(evalRaw("!!document.querySelector(" + JSONObject.quote(selector) + ")"));
    }

    private void setValue(String selector, String value) throws Exception {
        evalString("(() => {const node=document.querySelector(" + JSONObject.quote(selector) + ");"
                + "if(!node)throw new Error('missing ' + " + JSONObject.quote(selector) + ");"
                + "node.value=" + JSONObject.quote(value) + ";node.dispatchEvent(new Event('input',{bubbles:true}));"
                + "node.dispatchEvent(new Event('change',{bubbles:true}));return 'set';})()");
    }

    /**
     * The phone layout shows a folder's pane with the app bar; "Back to hosts" lives on the session list.
     * Walk back to the list first when the pane is up (#3121), then leave it.
     */
    private void backToHosts() throws Exception {
        if ("true".equals(evalString("String(!!document.querySelector('button[aria-label=\\\"Back to sessions\\\"]'))"))) {
            click("button[aria-label=\"Back to sessions\"]");
        }
        click("button[title=\"Back to hosts\"]");
    }

    private void click(String selector) throws Exception {
        JsVisibility.tap(selector, this::evalRaw);
    }

    void awaitJsTrue(String expression) throws Exception {
        awaitJsTrue(expression, WAIT_TIMEOUT_MILLIS);
    }

    void awaitJsTrue(String expression, long timeoutMillis) throws Exception {
        long deadline = SystemClock.uptimeMillis() + timeoutMillis;
        String last = "<not evaluated>";
        while (SystemClock.uptimeMillis() < deadline) {
            last = JsVisibility.pollRaw(this::evalRaw, expression);
            if ("true".equals(last)) return;
            Thread.sleep(150);
        }
        String state = evalRaw("JSON.stringify({screen: (document.body?.innerText ?? '').slice(0, 800),"
                + " journal: (window.__pocketshellConnectionJournal ?? []).slice(-8), dials: window.__gwDials ?? null})");
        throw new AssertionError("WebView condition did not become true: " + expression + " (last: " + last + "; state: " + state + ")");
    }

    private String evalString(String expression) throws Exception {
        Object decoded = new JSONTokener(evalRaw(expression)).nextValue();
        return decoded == null || decoded == JSONObject.NULL ? null : decoded.toString();
    }

    String evalRaw(String expression) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> result = new AtomicReference<>();
        scenario.onActivity(activity -> {
            WebView webView = activity.getBridge().getWebView();
            assertNotNull("the packaged activity must contain its WebView", webView);
            webView.evaluateJavascript(expression, value -> {
                result.set(value);
                latch.countDown();
            });
        });
        assertTrue("timed out evaluating WebView JavaScript", latch.await(JS_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        return JsVisibility.failOnGuard(result.get());
    }

    /** Evidence only: the runner pulls /data/local/tmp/gwlane-*.png into the run's artifacts. */
    private void screenshot(String name) throws Exception {
        shell("screencap -p /data/local/tmp/gwlane-" + name + ".png");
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
}
