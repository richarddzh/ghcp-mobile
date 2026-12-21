package dev.mobile.relay;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.util.AtomicFile;
import android.os.Bundle;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.text.InputFilter;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.*;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import org.json.JSONArray;
import org.json.JSONObject;

public final class MainActivity extends Activity {
    private static final int INK = 0xff172337, BLUE = 0xff1857bc, MUTED = 0xff52647a;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private LinearLayout rows;
    private TextView status, machine, title;
    private ScrollView scroll;
    private JSONArray sessions = new JSONArray();
    private final Set<String> collapsed = new HashSet<>();
    private final ArrayList<JSONObject> messages = new ArrayList<>();
    private JSONObject selected;
    private boolean more;
    private int treeY;
    private Button connect, refresh, create;
    private ProgressBar progress;
    private Relay relay;
    private JSONArray projects = new JSONArray();
    private AtomicFile config, loginFile;
    private JSONObject pairing;
    private boolean busy;

    private int dp(int size) { return Math.round(size * getResources().getDisplayMetrics().density); }

    private TextView text(String value, int size, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setPadding(0, dp(5), 0, dp(5));
        return view;
    }

    private Button button(String label, View.OnClickListener handler) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextColor(BLUE);
        button.setOnClickListener(handler);
        return button;
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(0xfff3f6fb);
        page.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(dp(18) + insets.getSystemWindowInsetLeft(), dp(16) + insets.getSystemWindowInsetTop(),
                    dp(18) + insets.getSystemWindowInsetRight(), dp(12) + insets.getSystemWindowInsetBottom());
            return insets;
        });
        page.addView(text("COPILOT  /  RELAY", 13, BLUE));
        title = text("Sessions", 30, INK);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        page.addView(title);
        machine = text("尚未配对电脑", 15, MUTED);
        page.addView(machine);
        LinearLayout actions = new LinearLayout(this);
        connect = button("配对电脑", v -> {
            if (selected != null) { closeSession(); return; }
            loginFile.delete();
            machine.setText(relay == null ? "尚未配对电脑" : "已配对 · " + relay.machine);
            if (pairing == null) startActivityForResult(new Intent(this, ScanActivity.class), 2);
            else new AlertDialog.Builder(this).setTitle("配对电脑")
                    .setItems(new String[]{"重新登录 Azure", "扫描电脑二维码", "移除本机配对和登录"}, (dialog, index) -> {
                        if (index == 0) signIn(pairing);
                        else if (index == 1) startActivityForResult(new Intent(this, ScanActivity.class), 2);
                        else {
                            config.delete();
                            if (config.getBaseFile().exists()) { update(false, "移除失败，请清除应用数据。"); return; }
                            pairing = null;
                            relay = null;
                            projects = new JSONArray();
                            rows.removeAllViews();
                            machine.setText("尚未配对电脑");
                            update(false, "本机配对已移除，浏览器登录状态不变。");
                        }
                    }).show();
        });
        refresh = button("刷新", v -> {
            if (selected == null) submit("list", null, null);
            else loadHistory(false);
        });
        create = button("新建 Session", v -> {
            if (selected == null) chooseProject();
            else compose("send", selected);
        });
        actions.addView(connect);
        actions.addView(refresh);
        actions.addView(create, new LinearLayout.LayoutParams(0, -2, 1));
        page.addView(actions);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        page.addView(progress);
        status = text("", 14, MUTED);
        page.addView(status);
        scroll = new ScrollView(this);
        scroll.setOnScrollChangeListener((v, x, y, oldX, oldY) -> {
            if (selected != null && more && !busy && y < oldY && y <= dp(32)) loadHistory(true);
        });
        rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(rows);
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(page);
        config = new AtomicFile(new File(getNoBackupFilesDir(), "pairing.bin"));
        loginFile = new AtomicFile(new File(getNoBackupFilesDir(), "login.bin"));
        if (Intent.ACTION_VIEW.equals(getIntent().getAction()))
            finishLogin(getIntent());
        else if (config.getBaseFile().exists()) load();
        else update(false, "点击「配对电脑」扫码并登录 Azure。");
    }

    private void update(boolean running, String message) {
        busy = running;
        connect.setEnabled(!busy);
        refresh.setEnabled(!busy && relay != null);
        create.setEnabled(!busy && (selected == null ? projects.length() > 0 : !selected.optBoolean("host")));
        progress.setVisibility(busy ? View.VISIBLE : View.INVISIBLE);
        status.setText(selected != null && selected.optBoolean("host")
                ? "当前电脑端不支持直接发送。请更新电脑服务和 extension，重启 Copilot App 后刷新列表。\n" + message : message);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null) return;
        if (request == 2 && data.hasExtra("pairing")) {
            try {
                JSONObject value = new JSONObject(data.getStringExtra("pairing"));
                Relay candidate = new Relay(value);
                new AlertDialog.Builder(this).setTitle("确认电脑和 Azure 应用")
                        .setMessage(candidate.machine + "\n" + candidate.container + "\nTenant: " + value.getString("tenantId")
                                + "\nClient ID: " + value.getString("clientId") + "\n请与自己的电脑核对后再登录。")
                        .setPositiveButton("登录 Azure", (dialog, which) -> signIn(value))
                        .setNegativeButton("取消", null).show();
            } catch (Exception e) {
                update(false, e instanceof Relay.Notice ? e.getMessage() : "无效的配对二维码。");
            }
        }
    }

    private void signIn(JSONObject value) {
        String url;
        try {
            Relay candidate = new Relay(value);
            url = candidate.login.authorize();
            boolean switching = pairing != null && !pairing.getString("key").equals(value.getString("key"));
            save(loginFile, "login", candidate.login.pendingLogin().put("pairing", value).put("switching", switching));
            machine.setText("等待 Azure 登录 · " + candidate.machine);
            update(false, "请在浏览器登录 Azure。若已取消，请重新点击「配对电脑」。");
        } catch (Exception e) {
            update(false, "无法安全保存登录请求，请检查手机存储空间和系统密钥库。");
            return;
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (android.content.ActivityNotFoundException e) {
            loginFile.delete();
            machine.setText(relay == null ? "尚未配对电脑" : "已配对 · " + relay.machine);
            update(false, "无法打开 Azure 登录，请检查系统浏览器。");
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (Intent.ACTION_VIEW.equals(intent.getAction()) && !busy) finishLogin(intent);
    }

    private void finishLogin(Intent intent) {
        Uri uri = intent.getData();
        setIntent(new Intent(this, MainActivity.class));
        if (uri == null || !uri.isHierarchical() || !"dev.mobile.relay".equals(uri.getScheme())
                || !"auth".equals(uri.getEncodedAuthority()) || !("".equals(uri.getPath()) || "/".equals(uri.getPath()))
                || !loginFile.getBaseFile().exists()) {
            if (relay == null && config.getBaseFile().exists()) load();
            else update(false, "没有匹配的登录请求，请重新发起 Azure 登录。");
            return;
        }
        machine.setText("正在验证 Azure 登录…");
        update(true, "正在处理浏览器返回的登录结果…");
        worker.execute(() -> {
            String failure = "无法读取登录请求，请重新发起 Azure 登录。";
            try {
                JSONObject saved = read(loginFile, "login");
                JSONObject value = saved.getJSONObject("pairing");
                Relay next = new Relay(value);
                next.login.resumeLogin(saved, uri.getQueryParameter("state"));
                loginFile.delete();
                failure = "Azure 登录请求失败，请检查网络并重新登录。";
                next.login.complete(uri.getQueryParameter("state"), uri.getQueryParameter("code"));
                boolean switching = saved.getBoolean("switching");
                if (switching) {
                    failure = "新电脑连接失败，已保留原配对。";
                    runOnUiThread(() -> machine.setText("正在验证新电脑 · " + next.machine));
                } else {
                    failure = "Azure 已登录，但无法保存配对，请检查手机存储空间和系统密钥库。";
                }
                JSONObject result = next.savePairing(switching, store(value));
                runOnUiThread(() -> connected(value, next, result));
            } catch (Exception e) {
                String message = e instanceof Relay.Notice ? e.getMessage() : failure;
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    if (relay == null && config.getBaseFile().exists()) {
                        load();
                        new AlertDialog.Builder(this).setTitle("未更改原配对").setMessage(message)
                                .setPositiveButton("关闭", null).show();
                    } else {
                        machine.setText(relay == null ? "配对未完成" : "已配对 · " + relay.machine);
                        update(false, message);
                    }
                });
            }
        });
    }

    private SecretKey deviceKey() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias("relay")) return (SecretKey) store.getKey("relay", null);
        KeyGenerator generator = KeyGenerator.getInstance("AES", "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder("relay", KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").setKeySize(256).build());
        return generator.generateKey();
    }

    private AzureLogin.Store store(JSONObject value) {
        return token -> save(config, "device", new JSONObject().put("pairing", value).put("refresh", token));
    }

    private void save(AtomicFile file, String purpose, JSONObject value) throws Exception {
        byte[] encrypted = Envelope.encrypt(deviceKey(), purpose, value.toString().getBytes(StandardCharsets.UTF_8));
        FileOutputStream out = file.startWrite();
        try {
            out.write(encrypted);
            file.finishWrite(out);
        } catch (java.io.IOException e) {
            file.failWrite(out);
            throw e;
        }
    }

    private JSONObject read(AtomicFile file, String purpose) throws Exception {
        byte[] bytes = Envelope.decrypt(deviceKey(), purpose, file.readFully());
        return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
    }

    private void connected(JSONObject value, Relay next, JSONObject result) {
        if (isDestroyed()) return;
        pairing = value;
        relay = next;
        machine.setText("已配对 · " + next.machine);
        rows.removeAllViews();
        projects = new JSONArray();
        if (result == null) submit("list", null, null);
        else render(result.optJSONArray("sessions"), result.optJSONArray("projects"));
    }

    private void load() {
        update(true, "正在读取配对信息…");
        worker.execute(() -> {
            try {
                JSONObject saved = read(config, "device");
                if (!saved.has("pairing")) {
                    config.delete();
                    throw new Relay.Notice("旧配对已停用，请升级电脑服务后重新扫码登录 Azure。");
                }
                JSONObject value = saved.getJSONObject("pairing");
                Relay next = new Relay(value);
                next.login.restore(saved.getString("refresh"), store(value));
                runOnUiThread(() -> connected(value, next, null));
            } catch (Exception e) {
                String message = e instanceof Relay.Notice ? e.getMessage() : "配对失败，请检查二维码、桌面服务和网络。";
                runOnUiThread(() -> update(false, message));
            }
        });
    }

    private void chooseProject() {
        String[] names = new String[projects.length()];
        for (int i = 0; i < names.length; i++) names[i] = label(projects.optJSONObject(i));
        new AlertDialog.Builder(this).setTitle("选择 Project").setItems(names,
                (dialog, i) -> compose("create", projects.optJSONObject(i))).show();
    }

    private String label(JSONObject item) {
        String id = item.optString("id");
        return item.optString("name") + "  ·  " + id.substring(0, Math.min(8, id.length()));
    }

    private void compose(String op, JSONObject item) {
        if (busy) return;
        EditText prompt = new EditText(this);
        prompt.setHint("输入给 Copilot 的指令");
        prompt.setMinLines(4);
        prompt.setMaxLines(9);
        prompt.setGravity(Gravity.TOP);
        prompt.setFilters(new InputFilter[]{new InputFilter.LengthFilter(8000)});
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(label(item)).setView(prompt)
                .setNegativeButton("取消", null).setPositiveButton(op.equals("send") ? "发送" : "创建并发送", null).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String message = prompt.getText().toString();
            if (message.trim().isEmpty()) { prompt.setError("请输入指令"); return; }
            dialog.dismiss();
            submit(op, item.optString("id"), message);
        });
    }

    private void submit(String op, String target, String prompt) {
        update(true, op.equals("list") ? "正在获取 Session 列表，等待电脑响应…" : "正在等待桌面 App 回执…");
        worker.execute(() -> {
            try {
                JSONObject result = relay.execute(new JSONObject().put("op", op).put("target", target).put("prompt", prompt));
                if (op.equals("list")) {
                    JSONArray sessions = result.getJSONArray("sessions");
                    JSONArray available = result.getJSONArray("projects");
                    runOnUiThread(() -> render(sessions, available));
                } else {
                    String receipt = result.getString("receipt");
                    runOnUiThread(() -> {
                        if (isDestroyed()) return;
                        update(false, selected == null ? "已收到桌面回执。点击刷新查看最新列表。" : "已收到桌面回执。点击刷新查看最新回答。");
                        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("桌面回执").setMessage(receipt)
                                .setPositiveButton("关闭", null).create();
                        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
                        dialog.show();
                    });
                }
            } catch (Exception e) {
                String message = e instanceof Relay.Notice ? e.getMessage() : "通信或解密失败，请检查网络、配对和桌面状态。重发前请核对。";
                runOnUiThread(() -> update(false, message));
            }
        });
    }

    private void render(JSONArray sessions, JSONArray available) {
        this.sessions = sessions;
        projects = available;
        rows.removeAllViews();
        SessionTree.build(sessions).forEach((id, group) -> {
            String key = "project:" + id;
            TextView header = text((collapsed.contains(key) ? "▸  " : "▾  ") + group.name + "   ·   " + group.count, 16, BLUE);
            header.setTypeface(Typeface.DEFAULT_BOLD);
            header.setPadding(dp(8), dp(14), dp(8), dp(14));
            header.setOnClickListener(v -> toggle(key));
            rows.addView(header);
            if (!collapsed.contains(key)) for (SessionTree.Row row : group.roots) addSession(row, 0);
        });
        update(false, sessions.length() + " 个 Session · " + projects.length() + " 个 Project");
    }

    private void toggle(String key) {
        if (busy) return;
        if (!collapsed.add(key)) collapsed.remove(key);
        render(sessions, projects);
    }

    private void addSession(SessionTree.Row entry, int depth) {
        JSONObject item = entry.item;
        String id = item.optString("id");
        LinearLayout row = new LinearLayout(this);
        row.setBackgroundColor(0xffffffff);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8 + Math.min(depth, 6) * 16), dp(2), dp(10), dp(2));
        if (!entry.children.isEmpty()) {
            TextView arrow = text(collapsed.contains(id) ? "▸" : "▾", 20, BLUE);
            arrow.setGravity(Gravity.CENTER);
            arrow.setContentDescription("展开或折叠子 Session");
            arrow.setOnClickListener(v -> toggle(id));
            row.addView(arrow, dp(44), dp(48));
        }
        TextView name = text((depth > 0 ? "└  " : "") + item.optString("name") +
                (item.optBoolean("host") ? "  ·  只读" : ""), 16, INK);
        name.setMinHeight(dp(48));
        name.setGravity(Gravity.CENTER_VERTICAL);
        name.setOnClickListener(v -> {
            if (busy) return;
            treeY = scroll.getScrollY();
            selected = item;
            title.setText(item.optString("name"));
            title.setTextSize(20);
            title.setMaxLines(2);
            connect.setText("返回");
            create.setText(item.optBoolean("host") ? "只读" : "发送指令");
            rows.removeAllViews();
            loadHistory(false);
        });
        row.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
        rows.addView(row);
        if (!collapsed.contains(id)) for (SessionTree.Row child : entry.children) addSession(child, depth + 1);
    }

    @Override public void onBackPressed() {
        if (selected == null) super.onBackPressed();
        else if (!busy) closeSession();
    }

    private void closeSession() {
        selected = null;
        messages.clear();
        more = false;
        title.setText("Sessions");
        title.setTextSize(30);
        connect.setText("配对电脑");
        create.setText("新建 Session");
        render(sessions, projects);
        scroll.post(() -> scroll.scrollTo(0, treeY));
    }

    private void loadHistory(boolean older) {
        if (busy || selected == null || (older && !more)) return;
        String target = selected.optString("id");
        String before = older ? messages.get(0).optString("id") : null;
        update(true, older ? "正在加载更早的消息…" : "正在获取最新消息…");
        worker.execute(() -> {
            try {
                JSONObject page = relay.history(target, before);
                JSONArray items = page.getJSONArray("messages");
                boolean hasMore = page.getBoolean("more");
                runOnUiThread(() -> {
                    if (!isDestroyed()) showHistory(items, older, hasMore);
                });
            } catch (Exception e) {
                String message = e instanceof Relay.Notice ? e.getMessage() : "获取对话失败，请检查网络、电脑服务版本和配对。";
                runOnUiThread(() -> update(false, message));
            }
        });
    }

    private View messageView(JSONObject message) {
        boolean user = "user".equals(message.optString("role"));
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(8), dp(14), dp(12));
        card.setBackgroundColor(user ? 0xffe4efff : 0xffffffff);
        TextView author = text(user ? "你" : "Copilot", 13, user ? BLUE : MUTED);
        author.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(author);
        TextView body = text("", 16, INK);
        body.setText(Markdown.render(message.optString("text")));
        body.setTextIsSelectable(true);
        body.setLineSpacing(dp(3), 1);
        card.addView(body);
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.bottomMargin = dp(10);
        card.setLayoutParams(layout);
        return card;
    }

    private void showHistory(JSONArray items, boolean older, boolean hasMore) {
        int previousHeight = rows.getHeight(), previousY = scroll.getScrollY();
        int start = older ? 0 : SessionTree.overlap(messages, items, hasMore);
        if (!older && SessionTree.unchanged(messages, items, start) && (start > 0 || more == hasMore)) {
            update(false, messages.isEmpty() ? "此 Session 暂无对话" : "已是最新 · " + messages.size() + " 条消息");
            return;
        }
        if (more) rows.removeViewAt(0);
        if (!older) {
            hasMore = start > 0 ? more : hasMore;
            rows.removeViews(start, rows.getChildCount() - start);
            messages.subList(start, messages.size()).clear();
        }
        for (int i = 0; i < items.length(); i++) {
            JSONObject message = items.optJSONObject(i);
            messages.add(start + i, message);
            rows.addView(messageView(message), start + i);
        }
        showOlderButton(hasMore);
        update(false, messages.isEmpty() ? "此 Session 暂无对话" :
                "已加载 " + messages.size() + " 条消息" + (more ? " · 上滑查看更早消息" : " · 已到开头"));
        scroll.post(() -> scroll.scrollTo(0, older ? previousY + rows.getHeight() - previousHeight : rows.getHeight()));
    }

    private void showOlderButton(boolean hasMore) {
        more = hasMore && !messages.isEmpty();
        if (more) rows.addView(button("加载更早的消息", v -> loadHistory(true)), 0);
    }

    @Override protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }
}
