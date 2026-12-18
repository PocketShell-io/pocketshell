package com.pocketshell.app;

import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The phone's durable sign-in (pocketshell#3199): the app session the sync
 * backend issues after one interactive Google sign-in.
 *
 * <p>Two tokens name one session. The <b>refresh token</b> lives as long as
 * the session (until sign-out, the owner's revoke, or 90 idle days) and is
 * presented only to {@code POST /auth/app/refresh}. The <b>access token</b>
 * is the bearer of every {@code /app/*} route and lives {@link
 * #ACCESS_REFRESH_MARGIN_SECONDS} + its own {@code expires_in}. Every
 * refresh rotates both.
 *
 * <p>At rest this is one JSON string in the Keystore-encrypted sign-in
 * record; in memory it is the only place either token exists. Neither ever
 * crosses the Capacitor bridge, is logged, or appears in a message:
 * {@link #toString()} names neither.
 */
final class AppSession {
    /** {@code psr_<24 chars>_<43 chars>}: the refresh token, the long-lived secret. */
    static final Pattern REFRESH_TOKEN = Pattern.compile("psr_[A-Za-z0-9_-]{24}_[A-Za-z0-9_-]{43}");
    /** {@code psa_<24 chars>_<43 chars>}: the access token, the route bearer. */
    static final Pattern ACCESS_TOKEN = Pattern.compile("psa_[A-Za-z0-9_-]{24}_[A-Za-z0-9_-]{43}");
    /** A Google {@code sub}, as the backend accepts it. */
    private static final Pattern SUBJECT = Pattern.compile("[0-9A-Za-z_-]{1,128}");
    /**
     * The access token is refreshed this long before it expires, so a
     * request never leaves with a token that dies on the way.
     */
    static final long ACCESS_REFRESH_MARGIN_SECONDS = 60L;
    /**
     * A sanity bound on the backend's answer, far above its 15 minutes — not
     * the backend's policy: a client that refused a longer lifetime the backend
     * later chose would fail every renewal, and with it the sign-in.
     */
    static final long MAX_ACCESS_LIFETIME_SECONDS = 24 * 60 * 60L;

    final String refreshToken;
    final String accessToken;
    /** Unix seconds, on this phone's clock, when the access token must not be spent any more. */
    final long refreshBeforeEpochSeconds;
    /** The Google {@code sub} the session was minted for: the pairing and vault namespace. */
    final String subject;
    /** The account's email for the Account screen; null when the backend sent none. */
    final String email;

    private AppSession(String refreshToken, String accessToken, long refreshBeforeEpochSeconds, String subject, String email) {
        this.refreshToken = refreshToken;
        this.accessToken = accessToken;
        this.refreshBeforeEpochSeconds = refreshBeforeEpochSeconds;
        this.subject = subject;
        this.email = email;
    }

    /** Both tokens must name the same session. */
    static boolean sameFamily(String refreshToken, String accessToken) {
        return refreshToken != null && accessToken != null && REFRESH_TOKEN.matcher(refreshToken).matches()
                && ACCESS_TOKEN.matcher(accessToken).matches() && refreshToken.substring(4, 28).equals(accessToken.substring(4, 28));
    }

    /** A session for {@code subject} from the backend's creation or refresh answer. */
    static AppSession issue(String refreshToken, String accessToken, long lifetimeSeconds, long nowEpochSeconds, String subject, String email) {
        if (!sameFamily(refreshToken, accessToken)) throw new IllegalArgumentException("malformed app session tokens");
        if (subject == null || !SUBJECT.matcher(subject).matches()) throw new IllegalArgumentException("malformed app session subject");
        if (lifetimeSeconds <= 0L || lifetimeSeconds > MAX_ACCESS_LIFETIME_SECONDS) throw new IllegalArgumentException("malformed app session lifetime");
        return new AppSession(refreshToken, accessToken,
                nowEpochSeconds + lifetimeSeconds - ACCESS_REFRESH_MARGIN_SECONDS, subject, email);
    }

    /** The next pair of this session, keeping who it is for. */
    AppSession rotated(String nextRefreshToken, String nextAccessToken, long lifetimeSeconds, long nowEpochSeconds) {
        if (!nextRefreshToken.substring(4, 28).equals(subjectFamily())) throw new IllegalArgumentException("rotated into another session");
        return issue(nextRefreshToken, nextAccessToken, lifetimeSeconds, nowEpochSeconds, subject, email);
    }

    private String subjectFamily() {
        return refreshToken.substring(4, 28);
    }

    /** Whether the access token may be spent now; false means refresh first. */
    boolean accessUsable(long nowEpochSeconds) {
        return nowEpochSeconds < refreshBeforeEpochSeconds;
    }

    String toJson() {
        try {
            return new JSONObject().put("refresh", refreshToken).put("access", accessToken)
                    .put("refreshBefore", refreshBeforeEpochSeconds).put("sub", subject)
                    .put("email", email == null ? JSONObject.NULL : email).toString();
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** The stored record, or null when it is absent, unreadable or not a session. */
    static AppSession parse(String json) {
        if (json == null || json.isEmpty()) return null;
        try {
            JSONObject value = new JSONObject(json);
            String refresh = value.optString("refresh", "");
            String access = value.optString("access", "");
            String sub = value.optString("sub", "");
            if (!sameFamily(refresh, access) || !SUBJECT.matcher(sub).matches()) return null;
            long refreshBefore = value.getLong("refreshBefore");
            String mail = value.isNull("email") ? null : value.optString("email", null);
            return new AppSession(refresh, access, refreshBefore, sub, mail);
        } catch (JSONException unreadable) {
            return null;
        }
    }

    @Override public String toString() {
        return "AppSession{subject=" + subject + ", refreshBefore=" + refreshBeforeEpochSeconds + ", tokens=<redacted>}";
    }
}
