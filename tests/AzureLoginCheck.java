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
import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.ext.gfm.tables.TableCell;
import org.commonmark.node.*;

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
        assert Markdown.web("https://github.com/example/project/tree/main/models/renders");
        assert Markdown.web("HTTP://example.com/test?a=b#section");
        assert !Markdown.web("javascript:alert(1)");
        assert !Markdown.web("file:///example.png");
        assert !Markdown.web("https://github.com@example.com/");
        assert !Markdown.web("https:///missing-host");
        String table = "项目 | 状态 | 数量\n:--- | :---: | ---:\nA\\|B | **完成** | 42\n空 | | 0";
        Node document = Markdown.PARSER.parse("前文\n\n" + table + "\n\n后文\n\n```\n" + table + "\n```");
        Node block = document.getFirstChild().getNext();
        assert block instanceof TableBlock && block.getNext() instanceof Paragraph;
        assert document.getLastChild() instanceof FencedCodeBlock;
        Markdown.Table grid = new Markdown.Table(block, 0, cell -> {
            Node child = cell.getFirstChild();
            if (child == null) return "";
            if (child instanceof StrongEmphasis) child = child.getFirstChild();
            return ((Text) child).getLiteral();
        });
        assert grid.rows.size() == 3 && grid.rows.get(0).size() == 3;
        assert grid.rows.get(0).get(0).text.equals("项目");
        assert grid.rows.get(1).get(0).text.equals("A|B");
        assert grid.rows.get(1).get(1).text.equals("完成");
        assert grid.rows.get(1).get(1).alignment == TableCell.Alignment.CENTER;
        assert grid.rows.get(2).get(1).text.length() == 0;
        assert grid.rows.get(2).get(2).alignment == TableCell.Alignment.RIGHT;
        assert Markdown.PARSER.parse("a | b\nc | d").getFirstChild() instanceof Paragraph;
        JSONObject old = new JSONObject().put("id", "old").put("role", "user").put("text", "again");
        List<SessionTree.Outgoing> pendingMessages = new ArrayList<>();
        for (int i = 0; i < 2; i++)
            pendingMessages.add(new SessionTree.Outgoing("again", Collections.singletonList(old)));
        JSONArray history = new JSONArray().put(old).put(new JSONObject().put("role", "assistant")
                .put("id", "reply").put("text", "again"));
        SessionTree.Outgoing.reconcile(pendingMessages, history);
        assert pendingMessages.size() == 2;
        history.put(new JSONObject(old.toString()).put("id", "first"));
        SessionTree.Outgoing.reconcile(pendingMessages, history);
        SessionTree.Outgoing.reconcile(pendingMessages, history);
        assert pendingMessages.size() == 1;
        history.put(new JSONObject(old.toString()).put("id", "second"));
        SessionTree.Outgoing.reconcile(pendingMessages, history);
        assert pendingMessages.isEmpty();
        JSONObject health = new JSONObject().put("time", 100000).put("connected", true);
        assert Relay.Health.from(null, 100000) == Relay.Health.UNKNOWN;
        assert Relay.Health.from(health, 110000) == Relay.Health.READY;
        assert Relay.Health.from(health, 190001) == Relay.Health.STALE;
        assert Relay.Health.from(health.put("connected", false), 105000) == Relay.Health.WAITING;
        JSONArray sessions = new JSONArray("[{\"id\":\"child\",\"project\":\"p\",\"parent\":\"root\"},"
                + "{\"id\":\"root\",\"project\":\"p\"},{\"id\":\"other\",\"project\":\"other\",\"parent\":\"root\"}]");
        Map<String,SessionTree.Group> tree = SessionTree.build(sessions);
        assert tree.get("p").roots.size() == 1 && tree.get("p").roots.get(0).children.size() == 1;
        assert tree.get("other").roots.size() == 1;
        sessions.put(new JSONObject().put("id", "solo").put("group", "chat").put("parent", "root"));
        sessions.put(new JSONObject().put("id", "nested").put("project", JSONObject.NULL).put("parent", "solo"));
        sessions.put(new JSONObject().put("id", "standalone").put("project", "adhoc:chat"));
        sessions.put(new JSONObject().put("id", "repo").put("project", "real").put("group", "Chat"));
        tree = SessionTree.build(sessions);
        assert tree.keySet().iterator().next().equals(SessionTree.CHAT);
        SessionTree.Group chats = tree.get(SessionTree.CHAT);
        assert chats.count == 3 && chats.roots.size() == 2;
        assert chats.roots.get(0).children.get(0).item.getString("id").equals("nested");
        assert tree.get("real").count == 1 && tree.get("p").count == 2;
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
        login.persist(token -> saved = token);
        assert "refresh1".equals(saved);
        checkCache(pairing);
        assert "Bearer access1".equals(login.bearer());
        AzureLogin restarted = new Relay(pairing).login;
        restarted.restore(saved, token -> saved = token);
        assert "Bearer access2".equals(restarted.bearer());
        assert "refresh2".equals(saved);
        try { new Relay(pairing.put("url", pairing.getString("url") + "?sig=test")); throw new AssertionError(); }
        catch (IOException expected) { assert exchanges == 2; }
    }

    private static void checkCache(JSONObject pairing) throws Exception {
        String pc = LocalData.id(pairing);
        JSONObject legacy = new JSONObject().put("pairing", pairing).put("refresh", saved);
        JSONObject devices = LocalData.devices(legacy).put("other", new JSONObject());
        assert LocalData.devices(new JSONObject().put("devices", devices)).getJSONObject(pc) == legacy;
        File folder = java.nio.file.Files.createTempDirectory("relay-cache").toFile();
        javax.crypto.SecretKey key = javax.crypto.KeyGenerator.getInstance("AES").generateKey();
        LocalData cache = new LocalData(folder, key);
        JSONObject a = new JSONObject().put("id","a").put("ref","a");
        JSONObject b = new JSONObject().put("id","b").put("ref","b");
        JSONObject c = new JSONObject().put("id","c").put("ref","c");
        cache.load(pc, "directory", false, () -> new JSONObject().put("count", 1));
        try {
            cache.load(pc, "directory", true, () -> {
                Thread.currentThread().interrupt();
                return new JSONObject().put("count", 2);
            });
            throw new AssertionError("Cancelled refresh replaced cached data");
        } catch (InterruptedException expected) {
            Thread.interrupted();
        }
        assert cache.read(pc, "directory").getInt("count") == 1;
        cache.history(pc, "s", null, false, known -> new JSONObject()
                .put("messages", new JSONArray().put(a).put(b)).put("more", true));
        cache.history(pc, "s", "a", false, known -> new JSONObject()
                .put("messages", new JSONArray()).put("more", false));
        LocalData reboot = new LocalData(folder, key);
        LocalData.PageFetch offline = known -> { throw new AssertionError("Unexpected history fetch"); };
        assert reboot.load(pc, "directory", false, () -> { throw new AssertionError(); }).getInt("count") == 1;
        assert reboot.history(pc, "s", null, false, offline).getJSONArray("messages").length() == 2;
        reboot.history(pc, "s", null, true, known -> {
            assert known.length() == 2;
            return new JSONObject().put("messages", new JSONArray().put(b).put(c)).put("more", true);
        });
        assert reboot.history(pc, "s", "b", false, offline).getJSONArray("messages")
                .getJSONObject(0).getString("id").equals("a");
        assert !reboot.history(pc, "s", "a", false, offline).getBoolean("more");
        assert reboot.read("other", "directory") == null;
        reboot.write("other", "directory", legacy);
        reboot.clear(pc);
        assert reboot.read(pc, "directory") == null && reboot.read("other", "directory") != null;
        reboot.clear("other");
        java.nio.file.Files.delete(folder.toPath());
    }
}
