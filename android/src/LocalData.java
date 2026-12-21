package dev.mobile.relay;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import javax.crypto.SecretKey;
import org.json.JSONArray;
import org.json.JSONObject;

final class LocalData {
    private final File directory;
    private final SecretKey key;
    private static final int LIMIT = 32 * 1024 * 1024;

    LocalData(File directory, SecretKey key) {
        this.directory = directory;
        this.key = key;
    }

    private static String hash(String value) throws Exception {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    static String id(JSONObject pairing) throws Exception {
        return hash(pairing.getString("url") + ":" + pairing.getString("key"));
    }

    static JSONObject devices(JSONObject saved) throws Exception {
        if (saved.has("devices")) return saved.getJSONObject("devices");
        if (!saved.has("pairing")) throw new Relay.Notice("请在设置中重新扫码登录 Azure。");
        return new JSONObject().put(id(saved.getJSONObject("pairing")), saved);
    }

    private File file(String pc, String topic) throws Exception {
        return new File(directory, pc + "." + hash(topic));
    }

    synchronized JSONObject read(String pc, String topic) throws Exception {
        File file = file(pc, topic);
        if (!file.exists()) return null;
        try {
            byte[] data = Envelope.decrypt(key, file.getName(), Files.readAllBytes(file.toPath()));
            return new JSONObject(new String(data, StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException | org.json.JSONException e) {
            Files.deleteIfExists(file.toPath());
            throw new Relay.Notice("本地缓存损坏，已清除该项。请重新打开或刷新。");
        }
    }

    synchronized void write(String pc, String topic, JSONObject value) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        Files.createDirectories(directory.toPath());
        File file = file(pc, topic);
        byte[] data = Envelope.encrypt(key, file.getName(), value.toString().getBytes(StandardCharsets.UTF_8));
        File tmp = new File(directory, file.getName() + ".tmp");
        Files.write(tmp.toPath(), data);
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        File[] entries = entries();
        Arrays.sort(entries, Comparator.comparingLong(File::lastModified).reversed());
        long total = 0;
        for (File entry : entries) if ((total += entry.length()) > LIMIT) Files.deleteIfExists(entry.toPath());
    }

    private File[] entries() throws IOException {
        File[] files = directory.listFiles();
        if (files == null) throw new IOException("Cache unavailable");
        return files;
    }

    synchronized void clear(String pc) throws IOException {
        if (!directory.exists()) return;
        for (File entry : entries())
            if (entry.getName().startsWith(pc + ".")) Files.deleteIfExists(entry.toPath());
    }

    interface Fetch { JSONObject get() throws Exception; }

    JSONObject load(String pc, String topic, boolean refresh, Fetch fetch) throws Exception {
        if (!refresh) {
            JSONObject hit = read(pc, topic);
            if (hit != null) return hit;
        }
        JSONObject result = fetch.get();
        write(pc, topic, result);
        return result;
    }

    interface PageFetch { JSONObject get(JSONArray known) throws Exception; }

    JSONObject history(String pc, String session, String before, boolean refresh, PageFetch fetch) throws Exception {
        String topic = "history:" + session + ":" + (before == null ? "" : before);
        JSONObject hit = read(pc, topic);
        if (!refresh && hit != null) return hit;
        JSONArray known = hit == null ? new JSONArray() : hit.getJSONArray("messages");
        JSONObject page = fetch.get(known);
        JSONArray items = page.getJSONArray("messages");
        if (hit != null && known.length() == items.length() && hit.getBoolean("more") == page.getBoolean("more")) {
            int i = 0;
            while (i < items.length() && known.getJSONObject(i).getString("ref")
                    .equals(items.getJSONObject(i).getString("ref"))) i++;
            if (i == items.length()) return hit;
        }
        if (hit != null && page.getBoolean("more") && items.length() > 0) {
            // Keep the previous page chain reachable when the latest window shifts.
            String cursor = items.getJSONObject(0).getString("id");
            JSONArray prefix = new JSONArray();
            for (int i = 0; i < known.length(); i++) {
                JSONObject old = known.getJSONObject(i);
                if (old.getString("id").equals(cursor)) {
                    if (i > 0) write(pc, "history:" + session + ":" + cursor,
                            new JSONObject().put("messages", prefix).put("more", hit.getBoolean("more")));
                    break;
                }
                prefix.put(old);
            }
        }
        write(pc, topic, page);
        return page;
    }
}
