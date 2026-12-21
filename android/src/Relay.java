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
    private final String container, sas;
    private final SecretKeySpec key;

    Relay(byte[] config, boolean scanned) throws Exception {
        if (config.length > 16384) throw new Notice("配对信息过长");
        JSONObject json = new JSONObject(new String(config, StandardCharsets.UTF_8));
        if ((scanned || json.has("version")) && !Integer.valueOf(1).equals(json.opt("version")))
            throw new Notice("不支持的配对版本");
        String url = json.getString("url");
        if (!url.matches("https://[a-z0-9]{3,24}\\.blob\\.core\\.windows\\.net/[a-z0-9-]{3,63}\\?[^#\\s]+"))
            throw new IOException("Invalid container");
        int split = url.indexOf('?');
        container = url.substring(0, split);
        machine = json.optString("machine", new URL(container).getHost());
        if (machine.trim().isEmpty() || machine.length() > 255) throw new IOException("Invalid machine");
        sas = url.substring(split);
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

    private byte[] request(String path, byte[] upload) throws IOException {
        HttpsURLConnection conn = (HttpsURLConnection) new URL(container + "/" + path + sas).openConnection();
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("x-ms-version", "2023-11-03");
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
            if (code == 403) throw new Notice("Storage 拒绝访问，请检查 SAS 权限及有效期。");
            if (code != (upload == null ? 200 : 201)) throw new Notice("Storage HTTP " + code);
            return upload == null ? read(conn.getInputStream(), 4194304) : null;
        } finally { conn.disconnect(); }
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
        throw new Notice("超时。桌面仍可能在 5 分钟内接收请求，请先核对再重发。");
    }
}
