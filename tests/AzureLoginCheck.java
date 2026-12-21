package dev.mobile.relay;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.util.*;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONObject;
import org.json.JSONArray;

public final class AzureLoginCheck {
    private static int exchanges;
    private static String challenge, saved;

    private static Map<String,String> params(String form) throws Exception {
        Map<String,String> values = new HashMap<>();
        for (String field : form.split("&")) {
            String[] parts = field.split("=", 2);
            values.put(parts[0], URLDecoder.decode(parts[1], "UTF-8"));
        }
        return values;
    }

    private static final class TokenEndpoint extends HttpsURLConnection {
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        TokenEndpoint(URL url) { super(url); }
        public String getCipherSuite() { return null; }
        public Certificate[] getLocalCertificates() { return null; }
        public Certificate[] getServerCertificates() { return null; }
        public void connect() {}
        public void disconnect() {}
        public boolean usingProxy() { return false; }
        public OutputStream getOutputStream() { return body; }
        public int getResponseCode() { return 200; }
        public InputStream getInputStream() throws IOException {
            try {
                assert !getInstanceFollowRedirects();
                assert url.getHost().equals("login.microsoftonline.com");
                Map<String,String> form = params(body.toString("UTF-8"));
                assert !form.containsKey("client_secret");
                if (++exchanges == 1) {
                    assert "authorization_code".equals(form.get("grant_type"));
                    assert "a+b=".equals(form.get("code"));
                    byte[] hash = MessageDigest.getInstance("SHA-256").digest(
                            form.get("code_verifier").getBytes(StandardCharsets.US_ASCII));
                    assert challenge.equals(Base64.getUrlEncoder().withoutPadding().encodeToString(hash));
                } else {
                    assert "refresh_token".equals(form.get("grant_type"));
                    assert "refresh1".equals(form.get("refresh_token"));
                }
                return new ByteArrayInputStream(new JSONObject().put("access_token", "access" + exchanges)
                        .put("token_type", "Bearer").put("expires_in", 3600)
                        .put("refresh_token", "refresh" + exchanges).toString().getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) { throw new IOException(e); }
        }
    }

    public static void main(String[] args) throws Exception {
        JSONArray sessions = new JSONArray("[{\"id\":\"child\",\"project\":\"p\",\"parent\":\"root\"},"
                + "{\"id\":\"root\",\"project\":\"p\"},{\"id\":\"other\",\"project\":\"other\",\"parent\":\"root\"}]");
        Map<String,SessionTree.Group> tree = SessionTree.build(sessions);
        assert tree.get("p").roots.size() == 1 && tree.get("p").roots.get(0).children.size() == 1;
        assert tree.get("other").roots.size() == 1;
        List<JSONObject> loaded = Arrays.asList(new JSONObject().put("id","old"),
                new JSONObject().put("id","new").put("ref","r"));
        JSONArray latest = new JSONArray().put(loaded.get(1));
        assert SessionTree.overlap(loaded, latest, true) == 1;
        assert SessionTree.unchanged(loaded, latest, 1);
        latest.put(new JSONObject().put("id","appended"));
        assert !SessionTree.unchanged(loaded, latest, 1);
        assert SessionTree.overlap(loaded, latest, false) == 0;
        URL.setURLStreamHandlerFactory(protocol -> new URLStreamHandler() {
            protected URLConnection openConnection(URL url) { return new TokenEndpoint(url); }
        });
        JSONObject pairing = new JSONObject().put("version", 2).put("machine", "pc")
                .put("url", "https://sample.blob.core.windows.net/test")
                .put("key", Base64.getEncoder().encodeToString(new byte[32]))
                .put("clientId", UUID.randomUUID().toString()).put("tenantId", UUID.randomUUID().toString());
        AzureLogin login = new Relay(pairing).login;
        Map<String,String> query = params(new URI(login.authorize()).getRawQuery());
        challenge = query.get("code_challenge");
        assert "S256".equals(query.get("code_challenge_method"));
        assert "dev.mobile.relay://auth".equals(query.get("redirect_uri"));
        JSONObject pending = new JSONObject(login.pendingLogin().toString());
        Relay recreated = new Relay(pairing);
        login = recreated.login;
        try { login.resumeLogin(pending, "wrong"); throw new AssertionError(); }
        catch (Relay.Notice expected) { assert exchanges == 0; }
        try { login.resumeLogin(new JSONObject(pending.toString()).put("deadline", 1), query.get("state")); throw new AssertionError(); }
        catch (Relay.Notice expected) { assert exchanges == 0; }
        login.resumeLogin(pending, query.get("state"));
        try { login.complete("wrong", "a+b="); throw new AssertionError(); }
        catch (Relay.Notice expected) { assert exchanges == 0; }
        login.complete(query.get("state"), "a+b=");
        try { login.complete(query.get("state"), "a+b="); throw new AssertionError(); }
        catch (Relay.Notice expected) { assert exchanges == 1; }
        JSONObject first = recreated.savePairing(false, token -> saved = token);
        assert first == null && "refresh1".equals(saved);
        assert "Bearer access1".equals(login.bearer());
        AzureLogin restarted = new Relay(pairing).login;
        restarted.restore(saved, token -> saved = token);
        assert "Bearer access2".equals(restarted.bearer());
        assert "refresh2".equals(saved);
        try { new Relay(pairing.put("url", pairing.getString("url") + "?sig=test")); throw new AssertionError(); }
        catch (IOException expected) { assert exchanges == 2; }
    }
}
