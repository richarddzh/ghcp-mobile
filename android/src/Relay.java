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

    static class Notice extends IOException {
        Notice(String message) { super(message); }
    }

    private static final class InboxBusy extends Notice {
        InboxBusy() { super("上一条请求仍在 inbox，请检查桌面连接，稍后再试。"); }
    }

    private byte[] request(String path, byte[] upload) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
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
            if (code == 409 || code == 412) throw new InboxBusy();
            if (code == 401) {
                login.invalidate();
                throw new Notice("Azure 登录失效，请重新登录。重发前请核对桌面状态。");
            }
            if (code == 403) throw new Notice("Storage 拒绝访问，请检查 Azure 账号的 Blob 数据权限和网络策略。");
            if (code != (upload == null ? 200 : 201)) throw new Notice("Storage HTTP " + code);
            return upload == null ? read(conn.getInputStream(), path.startsWith("files/") ? 4259840 : 4194304) : null;
        } finally { conn.disconnect(); }
    }

    enum Health {
        UNKNOWN("尚未收到心跳，请检查服务版本或启动电脑服务"),
        STALE("心跳已过期，电脑可能离线或服务卡住"),
        WAITING("服务在线，等待 Copilot App 接入"),
        READY("服务在线，Copilot 已接入"),
        CONFIRMED("Copilot 已响应检测请求"),
        FAILED("检测请求没有成功，请检查电脑服务和 Copilot App"),
        UNREACHABLE("手机无法读取心跳，请检查网络、Azure 登录和 Storage 权限");

        final String label;
        Health(String label) { this.label = label; }

        static Health from(JSONObject status, long now) throws Exception {
            if (status == null) return UNKNOWN;
            long age = now - status.getLong("time");
            if (age < -30000 || age > 90000) return STALE;
            return status.getBoolean("connected") ? READY : WAITING;
        }
    }

    Health health() throws Exception {
        byte[] bytes = request("health", null);
        JSONObject status = bytes == null ? null :
                new JSONObject(new String(Envelope.decrypt(key, "health", bytes), StandardCharsets.UTF_8));
        return Health.from(status, System.currentTimeMillis());
    }

    JSONObject history(String target, String before, JSONArray known) throws Exception {
        LinkedHashMap<String,JSONObject> local = new LinkedHashMap<>();
        for (int i = Math.max(0, known.length() - 12); i < known.length(); i++) {
            JSONObject item = known.getJSONObject(i);
            local.put(item.getString("ref"), item);
        }
        JSONArray cached = new JSONArray();
        for (String hash : local.keySet()) cached.put(hash);
        JSONObject page = execute(new JSONObject().put("op", "history").put("target", target)
                .put("before", before).put("cached", cached));
        switch (page.optString("unavailable")) {
            case "cursor": throw new Notice("历史记录已变化，请刷新对话。");
            case "local": throw new Notice("电脑无法读取这段本地历史。云端、远程或未保存在本机的 Session 暂不支持查看。");
            case "target": throw new Notice("当前入口看不到这个 Session，请刷新列表。");
        }
        JSONArray refs = page.getJSONArray("refs"), messages = new JSONArray();
        if (refs.length() > 12) throw new Notice("消息页超出限制。");
        for (int i = 0; i < refs.length(); i++) {
            String hash = refs.getString(i);
            if (!hash.matches("[a-f0-9]{64}")) throw new Notice("消息引用无效。");
            if (local.containsKey(hash)) {
                messages.put(local.get(hash));
                continue;
            }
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

    JSONObject preview(String target, String message, String link, JSONObject cached) throws Exception {
        JSONObject reply = execute(new JSONObject().put("op", "preview").put("target", target)
                .put("message", message).put("link", link).put("cached", cached == null ? null : cached.getString("ref")));
        String ref = reply.optString("ref");
        if (!ref.matches("[a-f0-9]{64}"))
            throw new Notice("无法预览，请检查文件位置、格式、大小和电脑端版本。");
        if (cached != null && ref.equals(cached.getString("ref"))) return cached;
        String path = "files/" + ref;
        byte[] bytes = request(path, null);
        if (bytes == null) throw new Notice("文件缓存已过期，请重试。");
        return new JSONObject(new String(Envelope.decrypt(key, path, bytes), StandardCharsets.UTF_8)).put("ref", ref);
    }

    // Background thumbnails and foreground actions share one conditional-create inbox.
    private final java.util.concurrent.locks.ReentrantLock inbox = new java.util.concurrent.locks.ReentrantLock(true);

    JSONObject execute(JSONObject command) throws Exception {
        inbox.lockInterruptibly();
        try { return exchange(command); }
        finally { inbox.unlock(); }
    }

    private JSONObject exchange(JSONObject command) throws Exception {
        String id = UUID.randomUUID().toString();
        command.put("id", id).put("time", System.currentTimeMillis());
        byte[] envelope = Envelope.encrypt(key, "inbox", command.toString().getBytes(StandardCharsets.UTF_8));
        // The preceding receipt can become visible just before the relay deletes its inbox.
        for (int attempt = 0; ; attempt++) {
            try {
                request("inbox", envelope);
                break;
            } catch (InboxBusy e) {
                if (attempt >= 2 || !java.util.Arrays.asList("history", "catalog", "options", "preview").contains(command.optString("op"))) throw e;
                Thread.sleep(1500);
            }
        }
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
                        "无法读取对话，请更新电脑服务和 extension 并重启 Copilot App。" : "桌面未确认操作，请核对电脑端版本、Session 状态和权限。");
            }
        }
        if (java.util.Arrays.asList("list", "history", "preview", "options", "catalog", "ping").contains(command.getString("op")))
            throw new Notice("电脑未响应，请检查服务后刷新。");
        throw new Notice("超时。桌面仍可能在 5 分钟内接收请求，请先核对再重发。");
    }
}
