package dev.mobile.relay;

import java.io.*;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONObject;

final class Relay {
    final String machine;
    final String container;
    final AzureLogin login;
    private final SecretKeySpec key;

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
                default: throw new Notice("桌面未确认操作，请在 App 中核对后再试。");
            }
        }
        if ("list".equals(command.getString("op")))
            throw new Notice("电脑未及时返回列表。请确认服务显示 Connected runtimes，再点击「刷新」。");
        throw new Notice("超时。桌面仍可能在 5 分钟内接收请求，请先核对再重发。");
    }
}
