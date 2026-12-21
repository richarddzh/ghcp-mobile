package dev.mobile.relay;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.text.InputFilter;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.*;
import java.io.File;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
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
    private TextView status, machine;
    private Button connect, refresh, create;
    private ProgressBar progress;
    private Relay relay;
    private JSONArray projects = new JSONArray();
    private File config;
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
        TextView title = text("Sessions", 30, INK);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        page.addView(title);
        machine = text("尚未配对电脑", 15, MUTED);
        page.addView(machine);
        LinearLayout actions = new LinearLayout(this);
        connect = button("配对电脑", v -> new AlertDialog.Builder(this).setTitle("配对电脑")
                .setItems(new String[]{"扫描电脑二维码", "导入 pairing.json"}, (dialog, index) -> {
                    if (index == 0) startActivityForResult(new Intent(this, ScanActivity.class), 2);
                    else startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                            .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 1);
                }).show());
        refresh = button("刷新", v -> submit("list", null, null));
        create = button("新建 Session", v -> chooseProject());
        actions.addView(connect);
        actions.addView(refresh);
        actions.addView(create, new LinearLayout.LayoutParams(0, -2, 1));
        page.addView(actions);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        page.addView(progress);
        status = text("", 14, MUTED);
        page.addView(status);
        ScrollView scroll = new ScrollView(this);
        rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(rows);
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(page);
        config = new File(getNoBackupFilesDir(), "pairing.bin");
        if (config.exists()) load(null);
        else update(false, "点击「配对电脑」扫描服务端二维码，即可浏览该电脑的 Session。");
    }

    private void update(boolean running, String message) {
        busy = running;
        connect.setEnabled(!busy);
        refresh.setEnabled(!busy && relay != null);
        create.setEnabled(!busy && projects.length() > 0);
        progress.setVisibility(busy ? View.VISIBLE : View.INVISIBLE);
        status.setText(message);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null) return;
        if (request == 1 && data.getData() != null) load(new Intent().setData(data.getData()));
        if (request == 2 && data.hasExtra("pairing")) load(data);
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

    private void load(Intent file) {
        update(true, "正在读取配对信息…");
        worker.execute(() -> {
            try {
                SecretKey local = deviceKey();
                byte[] bytes;
                if (file == null) bytes = Envelope.decrypt(local, "device", Files.readAllBytes(config.toPath()));
                else if (file.hasExtra("pairing")) {
                    String payload = file.getStringExtra("pairing");
                    bytes = payload.getBytes(StandardCharsets.UTF_8);
                } else bytes = Relay.read(getContentResolver().openInputStream(file.getData()), 16384);
                Relay next = new Relay(bytes, file != null && file.hasExtra("pairing"));
                JSONObject first = null;
                if (file != null) {
                    first = next.execute(new JSONObject().put("op", "list"));
                    first.getJSONArray("sessions");
                    first.getJSONArray("projects");
                    Files.write(config.toPath(), Envelope.encrypt(local, "device", bytes));
                }
                JSONObject verified = first;
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    relay = next;
                    machine.setText("电脑 · " + next.machine);
                    rows.removeAllViews();
                    projects = new JSONArray();
                    if (verified == null) submit("list", null, null);
                    else render(verified.optJSONArray("sessions"), verified.optJSONArray("projects"));
                });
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
        update(true, "正在等待桌面 App 回执…");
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
                        update(false, "已收到桌面回执。点击刷新查看最新列表。");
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
        projects = available;
        rows.removeAllViews();
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject item = sessions.optJSONObject(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(14), dp(10), dp(14), dp(10));
            row.setBackgroundColor(0xffffffff);
            boolean host = item.optBoolean("host");
            row.addView(text(item.optString("group") + (host ? "   /   当前唯一运行入口 · 只读" : "   /   发送指令  ›"), 13, host ? MUTED : BLUE));
            row.addView(text(label(item), 17, INK));
            if (!host) row.setOnClickListener(v -> compose("send", item));
            LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
            layout.bottomMargin = dp(9);
            rows.addView(row, layout);
        }
        update(false, sessions.length() + " 个 Session · " + projects.length() + " 个 Project");
    }

    @Override protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }
}
