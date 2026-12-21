package dev.mobile.relay;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONObject;

final class AzureLogin {
    static final String REDIRECT = "dev.mobile.relay://auth";
    private static final String SCOPE = "https://storage.azure.com/user_impersonation offline_access";
    private static final String GUID = "(?i)[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}";
    private final String endpoint, client;
    private String verifier, state, access, refresh;
    private long expires, loginDeadline;
    interface Store { void save(String refresh) throws Exception; }
    private Store store;

    AzureLogin(String tenant, String client) throws IOException {
        if (!tenant.matches(GUID) || !client.matches(GUID)) throw new IOException("Invalid Entra configuration");
        endpoint = "https://login.microsoftonline.com/" + tenant + "/oauth2/v2.0/";
        this.client = client;
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String random() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return encode(bytes);
    }

    private static String form(String... fields) throws IOException {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < fields.length; i += 2) {
            if (i > 0) result.append('&');
            result.append(fields[i]).append('=').append(URLEncoder.encode(fields[i + 1], "UTF-8"));
        }
        return result.toString();
    }

    String authorize() throws Exception {
        state = random();
        verifier = random();
        loginDeadline = System.currentTimeMillis() + 15 * 60_000L;
        String challenge = encode(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        return endpoint + "authorize?" + form("client_id", client, "response_type", "code",
                "redirect_uri", REDIRECT, "scope", SCOPE, "state", state, "prompt", "select_account",
                "code_challenge_method", "S256", "code_challenge", challenge);
    }

    JSONObject pendingLogin() throws Exception {
        return new JSONObject().put("state", state).put("verifier", verifier).put("deadline", loginDeadline);
    }

    void resumeLogin(JSONObject saved, String returnedState) throws Exception {
        if (!saved.getString("state").equals(returnedState))
            throw new Relay.Notice("登录回调与当前配对不匹配，请返回最近打开的登录页面。");
        if (saved.getLong("deadline") <= System.currentTimeMillis())
            throw new Relay.Notice("登录已超时，请重新发起 Azure 登录。");
        state = returnedState;
        verifier = saved.getString("verifier");
        loginDeadline = saved.getLong("deadline");
    }

    void complete(String returnedState, String code) throws Exception {
        if (state == null || !state.equals(returnedState) || loginDeadline <= System.currentTimeMillis()
                || code == null || code.isEmpty())
            throw new Relay.Notice("Azure 登录未完成，请检查应用注册及授权后重试。");
        state = null;
        exchange(form("grant_type", "authorization_code", "code", code,
                "redirect_uri", REDIRECT, "code_verifier", verifier));
        verifier = null;
    }

    void restore(String token, Store store) {
        refresh = token;
        this.store = store;
    }

    void persist(Store store) throws Exception {
        persist(store, store);
    }

    void persist(Store initial, Store store) throws Exception {
        initial.save(refresh);
        this.store = store;
    }

    synchronized String bearer() throws Exception {
        if (access == null || System.currentTimeMillis() >= expires) {
            if (refresh == null || refresh.isEmpty()) throw new Relay.Notice("请重新登录 Azure。");
            exchange(form("grant_type", "refresh_token", "refresh_token", refresh));
        }
        return "Bearer " + access;
    }

    synchronized void invalidate() { access = null; }

    private void exchange(String grant) throws Exception {
        byte[] body = (form("client_id", client, "scope", SCOPE) + "&" + grant).getBytes(StandardCharsets.UTF_8);
        HttpsURLConnection conn = (HttpsURLConnection)new URL(endpoint + "token").openConnection();
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            conn.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = conn.getOutputStream()) { out.write(body); }
            int status = conn.getResponseCode();
            if (status != 200) throw new Relay.Notice("Azure 登录失败（HTTP " + status + "），请检查授权或重新登录。");
            JSONObject json = new JSONObject(new String(Relay.read(conn.getInputStream(), 65536), StandardCharsets.UTF_8));
            String next = json.optString("refresh_token", refresh);
            if (next == null || next.isEmpty() || !"Bearer".equalsIgnoreCase(json.getString("token_type")))
                throw new Relay.Notice("Azure 未返回可用的登录凭据，请重新登录。");
            if (store != null && !next.equals(refresh)) store.save(next);
            refresh = next;
            expires = System.currentTimeMillis() + (json.getLong("expires_in") - 120) * 1000L;
            access = json.getString("access_token");
        } finally { conn.disconnect(); }
    }
}
