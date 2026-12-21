package dev.mobile.relay;

import java.io.*;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import java.util.LinkedHashMap;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONObject;
import org.json.JSONArray;

final class Relay {
    final String machine;
    final String container;
    final AzureLogin login;
    private final SecretKeySpec key;
    private final LinkedHashMap<String,byte[]> cache = new LinkedHashMap<>(32, .75f, true);
    private int cachedBytes;

    Relay(JSONObject json) throws Exception {
        if (!Integer.valueOf(2).equals(json.opt("version")) || json.length() != 6)
            throw new Notice("请升级电脑端并重新扫描 Azure 登录版二维码。");
        String url = json.getString("url");
        if (!url.matches("https://[a-z0-9]{3,24}\\.blob\\.core\\.windows\\.net/[a-z0-9-]{3,63}"))
            throw new IOException("Invalid container");
        container = url;
        machine = json.getString("machine");
        if (machine.trim().isEmpty() || machine.length() > 255) throw new IOException("Invalid machine");
        login = new AzureLogin(json.getString("tenantId"), json.getString("clientId"));
        byte[] bytes = Base64.getDecoder().decode(json.getString("key"));
        if (bytes.length != 32) throw new IOException("Invalid key");
        key = new SecretKeySpec(bytes, "AES");
    }

    static byte[] read(InputStream input, int limit) throws IOException {
        try (InputStream stream = input) {
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            byte[] block = new byte[8192];
            int size;
            while ((size = stream.read(block)) != -1) {
                if (result.size() + size > limit) throw new IOException("Too large");
                result.write(block, 0, size);
            }
            return result.toByteArray();
        }
    }

    static final class Notice extends IOException {
        Notice(String message) { super(message); }
    }

    private byte[] request(String path, byte[] upload) throws Exception {
        HttpsURLConnection conn = (HttpsURLConnection) new URL(container + "/" + path).openConnection();
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("x-ms-version", "2023-11-03");
            conn.setRequestProperty("Authorization", login.bearer());
            conn.setRequestProperty("x-ms-date", java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
                    .format(java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)));
            if (upload != null) {
                conn.setRequestMethod("PUT");
                conn.setDoOutput(true);
                conn.setRequestProperty("x-ms-blob-type", "BlockBlob");
                conn.setRequestProperty("If-None-Match", "*");
                conn.setFixedLengthStreamingMode(upload.length);
                try (OutputStream out = conn.getOutputStream()) { out.write(upload); }
            }
            int code = conn.getResponseCode();
            if (code == 404 && upload == null && "BlobNotFound".equals(conn.getHeaderField("x-ms-error-code"))) return null;
            if (code == 409 || code == 412) throw new Notice("上一条请求仍在 inbox，请检查桌面连接，稍后再试。");
            if (code == 401) {
                login.invalidate();
                throw new Notice("Azure 登录失效，请重新登录。重发前请核对桌面状态。");
            }
            if (code == 403) throw new Notice("Storage 拒绝访问，请检查 Azure 账号的 Blob 数据权限和网络策略。");
            if (code != (upload == null ? 200 : 201)) throw new Notice("Storage HTTP " + code);
            return upload == null ? read(conn.getInputStream(), 4194304) : null;
        } finally { conn.disconnect(); }
    }

    JSONObject savePairing(boolean switching, AzureLogin.Store store) throws Exception {
        // Only replacing a working pairing requires a live reply from the new PC.
        JSONObject first = null;
        if (switching) {
            first = execute(new JSONObject().put("op", "list"));
            first.getJSONArray("sessions");
            first.getJSONArray("projects");
        }
        login.persist(store);
        return first;
    }

    JSONObject history(String target, String before) throws Exception {
        JSONArray cached = new JSONArray();
        int skip = cache.size() - 12;
        for (String hash : cache.keySet()) if (skip-- <= 0) cached.put(hash);
        JSONObject page = execute(new JSONObject().put("op", "history").put("target", target)
                .put("before", before).put("cached", cached));
        switch (page.optString("unavailable")) {
            case "cursor": throw new Notice("历史记录已变化，请返回并重新打开 Session。");
            case "local": throw new Notice("电脑无法读取这段本地历史。云端、远程或未保存在本机的 Session 暂不支持查看。");
            case "target": throw new Notice("当前入口看不到这个 Session，请刷新列表。");
        }
        JSONArray refs = page.getJSONArray("refs"), messages = new JSONArray();
        if (refs.length() > 12) throw new Notice("消息页超出限制。");
        for (int i = 0; i < refs.length(); i++) {
            String hash = refs.getString(i);
            if (!hash.matches("[a-f0-9]{64}")) throw new Notice("消息引用无效。");
            String path = "messages/" + hash;
            byte[] data = cache.get(hash);
            boolean missing = data == null;
            if (missing) data = request(path, null);
            if (data == null) throw new Notice("消息缓存已过期，请刷新。");
            JSONObject message = new JSONObject(new String(Envelope.decrypt(key, path, data), StandardCharsets.UTF_8));
            messages.put(message.put("ref", hash));
            if (missing) {
                cache.put(hash, data);
                cachedBytes += data.length;
                while (cachedBytes > 8 * 1024 * 1024)
                    cachedBytes -= cache.remove(cache.keySet().iterator().next()).length;
            }
        }
        return page.put("messages", messages);
    }

    JSONObject execute(JSONObject command) throws Exception {
        String id = UUID.randomUUID().toString();
        command.put("id", id).put("time", System.currentTimeMillis());
        request("inbox", Envelope.encrypt(key, "inbox", command.toString().getBytes(StandardCharsets.UTF_8)));
        String path = "replies/" + id;
        for (int attempt = 0; attempt < 30; attempt++) {
            Thread.sleep(1500);
            byte[] bytes = request(path, null);
            if (bytes == null) continue;
            JSONObject result = new JSONObject(new String(Envelope.decrypt(key, path, bytes), StandardCharsets.UTF_8));
            switch (result.getString("status")) {
                case "ok": return result;
                case "pending": continue;
                default: throw new Notice("history".equals(command.getString("op")) ?
                        "无法读取对话，请更新电脑服务和 extension 并重启 Copilot App。" : "桌面未确认操作，请在 App 中核对后再试。");
            }
        }
        if ("list".equals(command.getString("op")) || "history".equals(command.getString("op")))
            throw new Notice("电脑未及时返回列表。请确认服务显示 Connected runtimes，再点击「刷新」。");
        throw new Notice("超时。桌面仍可能在 5 分钟内接收请求，请先核对再重发。");
    }
}
