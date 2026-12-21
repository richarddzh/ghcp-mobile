package dev.mobile.relay;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.text.InputFilter;
import android.text.TextUtils;
import android.text.method.LinkMovementMethod;
import android.webkit.*;
import android.util.AtomicFile;
import android.view.*;
import android.widget.*;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import org.json.JSONArray;
import org.json.JSONObject;
import org.commonmark.ext.gfm.tables.TableCell;

public final class MainActivity extends Activity {
    private static final int INK = 0xff182338, BLUE = 0xff205ad2, MUTED = 0xff576983,
            PAPER = 0xffffffff, MIST = 0xfff3f6fb, SKY = 0xffe0ebff;
    private final ExecutorService worker = Executors.newFixedThreadPool(2);
    private final ExecutorService pictures = Executors.newSingleThreadExecutor();
    private final Set<String> collapsed = new HashSet<>();
    private final Map<String,String> drafts = new HashMap<>();
    private final Map<String,List<SessionTree.Outgoing>> outbox = new HashMap<>();
    private final List<JSONObject> messages = new ArrayList<>();
    private AtomicFile config, loginFile;
    private LocalData cache;
    private volatile JSONObject devices = new JSONObject();
    private JSONObject selected, options;
    private final Map<String,Relay> clients = new ConcurrentHashMap<>();
    private final Map<String,Relay.Health> states = new HashMap<>();
    private final Map<String,List<TextView>> indicators = new HashMap<>();
    private final Map<String,Long> checked = new HashMap<>();
    private final Set<String> checking = new HashSet<>();
    private final ExecutorService monitor = Executors.newFixedThreadPool(2);
    private boolean foreground;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!foreground) return;
            long now = android.os.SystemClock.elapsedRealtime();
            for (String id : indicators.keySet()) {
                Relay client = clients.get(id);
                if (client == null || now - checked.getOrDefault(id, -30000L) < 30000 || !checking.add(id)) continue;
                monitor.execute(() -> {
                    Relay.Health health;
                    try { health = client.health(); }
                    catch (Exception e) { health = Relay.Health.UNREACHABLE; }
                    Relay.Health result = health;
                    runOnUiThread(() -> {
                        checking.remove(id);
                        if (isDestroyed() || clients.get(id) != client) return;
                        checked.put(id, android.os.SystemClock.elapsedRealtime());
                        if (result != Relay.Health.READY || states.get(id) != Relay.Health.FAILED)
                            displayHealth(id, result);
                    });
                });
            }
            content.removeCallbacks(this);
            content.postDelayed(this, 5000);
        }
    };
    private JSONArray projects = new JSONArray();
    private Map<String,SessionTree.Group> groups = Collections.emptyMap();
    private String pc, project, draftKey;
    private Relay relay;
    private boolean busy, wide, settings, creating, more;
    private Future<?> pendingRead;
    private int generation;
    private TextView feedback, chatIndicator;
    private LinearLayout content;
    private FrameLayout stage;
    private LinearLayout preferences;
    private JSONObject newProject, form;
    private String parameter = "mode";
    private final android.util.LruCache<String,Markdown> rendered = new android.util.LruCache<String,Markdown>(512 * 1024) {
        @Override protected int sizeOf(String key, Markdown message) { return message.weight; }
    };
    private ProgressBar progress;
    private ListView nav, thread;
    private EditText input;
    private int navIndex, navY, anchor = -1, offset;

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }

    private LinearLayout box(boolean vertical, int color) {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(vertical ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        if (!vertical) v.setGravity(Gravity.CENTER_VERTICAL);
        v.setBackgroundColor(color);
        return v;
    }

    private GradientDrawable rounded(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private TextView text(String value, int size, int color) {
        TextView v = new TextView(this);
        v.setText(value);
        v.setTextSize(size);
        v.setTextColor(color);
        v.setPadding(dp(14), dp(10), dp(14), dp(10));
        return v;
    }

    private void fill(LinearLayout parent, View v) {
        boolean vertical = parent.getOrientation() == LinearLayout.VERTICAL;
        parent.addView(v, new LinearLayout.LayoutParams(vertical ? -1 : 0, vertical ? 0 : -2, 1));
    }

    private ImageButton icon(int resource, String label, Runnable action) {
        ImageButton b = new ImageButton(this);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        b.setImageResource(resource);
        b.setColorFilter(BLUE);
        b.setBackgroundResource(android.R.drawable.list_selector_background);
        b.setContentDescription(label);
        b.setTooltipText(label);
        b.setOnClickListener(v -> {
            if (resource == R.drawable.back || canNavigate()) action.run();
            else notice("正在处理，请稍候");
        });
        return b;
    }

    private LinearLayout bar(String label, boolean back) {
        LinearLayout line = box(false, PAPER);
        line.setMinimumHeight(dp(48));
        if (back) line.addView(icon(R.drawable.back, "返回", this::onBackPressed));
        TextView title = text(label, 16, INK);
        title.setPadding(dp(back ? 0 : 16), 0, dp(4), 0);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        fill(line, title);
        return line;
    }

    private void notice(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private void displayHealth(String id, Relay.Health health) {
        states.put(id, health);
        int color;
        switch (health) {
            case READY: case CONFIRMED: color = 0xff168451; break;
            case WAITING: color = 0xffb36a00; break;
            case FAILED: case STALE: color = 0xffbd3030; break;
            default: color = MUTED;
        }
        for (TextView dot : indicators.getOrDefault(id, Collections.emptyList())) {
            dot.setTextColor(color);
            dot.setContentDescription(health.label + "，点击检测");
            dot.setTooltipText(health.label);
        }
    }

    private TextView indicator(String id) {
        TextView dot = text("●", 14, MUTED);
        dot.setPadding(0, 0, 0, 0);
        dot.setGravity(Gravity.CENTER);
        dot.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        indicators.computeIfAbsent(id, ignored -> new ArrayList<>()).add(dot);
        displayHealth(id, states.getOrDefault(id, Relay.Health.UNKNOWN));
        dot.setOnClickListener(v -> {
            Relay client = clients.get(id);
            if (client == null) return;
            new AlertDialog.Builder(this).setTitle(client.machine).setMessage(states.get(id).label)
                    .setNegativeButton("关闭", null)
                    .setPositiveButton("检测响应", (dialog, index) -> fetch(() -> {
                        Relay.Health status = client.health();
                        if (status != Relay.Health.READY) return status;
                        try {
                            return client.execute(new JSONObject().put("op", "ping")).getBoolean("pong")
                                    ? Relay.Health.CONFIRMED : Relay.Health.FAILED;
                        } catch (Exception e) {
                            if (Thread.currentThread().isInterrupted()) throw e;
                            return Relay.Health.FAILED;
                        }
                    }, status -> {
                        displayHealth(id, status);
                        notice(status.label);
                    })).show();
        });
        return dot;
    }

    @Override protected void onStart() {
        super.onStart();
        foreground = true;
        tick.run();
    }

    @Override protected void onStop() {
        foreground = false;
        content.removeCallbacks(tick);
        super.onStop();
    }

    private <T> void run(Callable<T> job, Consumer<T> done) {
        execute(job, done, false);
    }

    private <T> void fetch(Callable<T> job, Consumer<T> done) {
        execute(job, done, true);
    }

    private void finishJob() {
        pendingRead = null;
        busy = false;
        progress.setVisibility(View.INVISIBLE);
        feedback.setVisibility(View.GONE);
    }

    private <T> void execute(Callable<T> job, Consumer<T> done, boolean reading) {
        execute(job, done, reading, () -> {});
    }

    private <T> void execute(Callable<T> job, Consumer<T> done, boolean reading, Runnable failed) {
        cancelRead();
        if (busy) return;
        busy = true;
        int ticket = ++generation;
        progress.setVisibility(View.VISIBLE);
        feedback.setVisibility(View.GONE);
        feedback.postDelayed(() -> {
            if (busy && generation == ticket && !isDestroyed() && !(reading && preferences != null)) {
                feedback.setText(reading ? "正在读取…  点击取消等待" : "正在处理…");
                feedback.setVisibility(View.VISIBLE);
            }
        }, 1000);
        Future<?> future = worker.submit(() -> {
            try {
                T result = job.call();
                runOnUiThread(() -> {
                    if (isDestroyed() || ticket != generation) return;
                    finishJob();
                    done.accept(result);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (isDestroyed() || ticket != generation) return;
                    finishJob();
                    failed.run();
                    feedback.setText(e instanceof Relay.Notice ? e.getMessage() :
                            "操作失败，请检查本地存储、网络和桌面状态。重发前请核对。");
                    feedback.setVisibility(View.VISIBLE);
                });
            }
        });
        if (reading) pendingRead = future;
    }

    private void cancelRead() {
        if (pendingRead == null) return;
        generation++;
        pendingRead.cancel(true);
        finishJob();
    }

    private boolean canNavigate() {
        cancelRead();
        return !busy;
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        LinearLayout root = box(true, PAPER);
        root.setOnApplyWindowInsetsListener((v, i) -> {
            v.setPadding(i.getSystemWindowInsetLeft(), i.getSystemWindowInsetTop(),
                    i.getSystemWindowInsetRight(), i.getSystemWindowInsetBottom());
            return i;
        });
        FrameLayout track = new FrameLayout(this);
        track.setBackgroundColor(0xffe4ebf5);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        progress.setPadding(0, 0, 0, 0);
        track.addView(progress, -1, -1);
        root.addView(track, -1, dp(2));
        stage = new FrameLayout(this);
        fill(root, stage);
        content = box(false, SKY);
        stage.addView(content, -1, -1);
        feedback = text("", 12, PAPER);
        feedback.setPadding(dp(12), dp(5), dp(12), dp(5));
        feedback.setBackground(rounded(0xd1223046, 14));
        feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        feedback.setVisibility(View.GONE);
        feedback.setOnClickListener(v -> {
            if (busy) cancelRead();
            else feedback.setVisibility(View.GONE);
        });
        FrameLayout.LayoutParams overlay = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        overlay.setMargins(dp(12), dp(52), dp(12), 0);
        stage.addView(feedback, overlay);
        setContentView(root);
        config = new AtomicFile(new File(getNoBackupFilesDir(), "pairing.bin"));
        loginFile = new AtomicFile(new File(getNoBackupFilesDir(), "login.bin"));
        run(() -> {
            cache = new LocalData(new File(getCacheDir(), "conversations"), deviceKey());
            if (!config.getBaseFile().exists()) return new JSONObject();
            JSONObject saved = read(config, "device");
            if (!saved.has("devices") && !saved.has("pairing")) {
                runOnUiThread(() -> notice("旧配对已停用，请在设置中重新扫码。"));
                return new JSONObject();
            }
            JSONObject restored = LocalData.devices(saved);
            for (Iterator<String> it = restored.keys(); it.hasNext();) {
                String id = it.next();
                JSONObject record = restored.getJSONObject(id);
                JSONObject value = record.getJSONObject("pairing");
                Relay client = new Relay(value);
                client.login.restore(record.getString("refresh"), store(value, client));
                clients.put(id, client);
            }
            return restored;
        }, saved -> {
            devices = saved;
            draw();
            if (Intent.ACTION_VIEW.equals(getIntent().getAction())) finishLogin(getIntent());
        });
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        remember();
        draw();
    }

    private void remember() {
        if (nav != null && nav.getChildCount() > 0) {
            navIndex = nav.getFirstVisiblePosition();
            navY = nav.getChildAt(0).getTop() - nav.getPaddingTop();
        }
        if (input != null) {
            if (input.length() == 0) drafts.remove(draftKey);
            else drafts.put(draftKey, input.getText().toString());
        }
        if (thread != null && thread.getChildCount() > 0) {
            anchor = thread.getFirstVisiblePosition();
            offset = thread.getChildAt(0).getTop() - thread.getPaddingTop();
        }
    }

    private void draw() {
        if (!busy) feedback.setVisibility(View.GONE);
        indicators.clear();
        chatIndicator = null;
        content.post(tick);
        wide = getResources().getConfiguration().screenWidthDp >= 720;
        content.removeAllViews();
        thread = null;
        input = null;
        nav = null;
        if (wide || selected == null || settings) {
            LinearLayout panel = box(true, PAPER);
            content.addView(panel, wide && !settings ? dp(302) : -1, -1);
            navigation(panel);
        }
        if (settings) return;
        if (wide) content.addView(new View(this), dp(1), -1);
        if (selected != null || wide) {
            LinearLayout chat = box(true, MIST);
            content.addView(chat, new LinearLayout.LayoutParams(0, -1, 1));
            if (selected != null) conversation(chat);
            else {
                chat.setGravity(Gravity.CENTER);
                chat.addView(text("选择一个 Session 开始对话", 16, MUTED));
            }
        }
    }

    private TextView row(int symbol, String name, int depth, boolean active, Runnable action) {
        TextView v = text(name, symbol == R.drawable.session ? 15 : 16, active ? BLUE : INK);
        v.setGravity(Gravity.CENTER_VERTICAL);
        v.setMinHeight(dp(52));
        v.setMaxLines(2);
        v.setEllipsize(TextUtils.TruncateAt.END);
        v.setPadding(dp(12 + Math.min(depth, 5) * 12), dp(10), dp(8), dp(10));
        v.setCompoundDrawablesWithIntrinsicBounds(symbol, 0, R.drawable.chevron, 0);
        v.setCompoundDrawablePadding(dp(10));
        android.graphics.drawable.Drawable arrow = v.getCompoundDrawables()[2].mutate();
        arrow.setTint(active ? BLUE : 0xff8494aa);
        v.setSelected(active);
        if (active) v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x33205ad2), rounded(active ? SKY : PAPER, 10), null));
        v.setOnClickListener(view -> { if (canNavigate()) action.run(); });
        return v;
    }

    private void navigation(LinearLayout panel) {
        String title = settings ? "设置" : pc == null ? "我的电脑" :
                groups.containsKey(project) ? groups.get(project).name : relay.machine;
        LinearLayout header = bar(title, settings || (!wide && pc != null));
        if (settings) header.addView(icon(R.drawable.scan, "扫码配对电脑",
                () -> startActivityForResult(new Intent(this, ScanActivity.class), 2)));
        else {
            if (!wide && pc != null) header.addView(indicator(pc));
            if (project != null) for (int i = 0; i < projects.length(); i++) {
                JSONObject p = projects.optJSONObject(i);
                if (project.equals(p.optString("id"))) {
                    header.addView(icon(R.drawable.add, SessionTree.CHAT.equals(project) ? "新建 Chat" : "新建 Session", () -> {
                        newProject = p;
                        parameters(false);
                    }));
                    break;
                }
            }
            if (pc != null) header.addView(icon(R.drawable.refresh, "刷新目录", () -> directory(true)));
            if (pc == null || wide) header.addView(icon(R.drawable.settings, "设置", () -> {
                remember();
                settings = true;
                draw();
            }));
        }
        panel.addView(header);
        nav = new ListView(this);
        nav.setDivider(new android.graphics.drawable.ColorDrawable(0xffe7edf5));
        nav.setDividerHeight(dp(1));
        nav.setPadding(dp(6), dp(4), dp(6), dp(12));
        List<Supplier<View>> rows = new ArrayList<>();
        fill(panel, nav);
        if (settings || pc == null || wide) {
            if (devices.length() == 0) rows.add(() -> row(R.drawable.scan, settings ? "扫描电脑二维码" : "前往设置添加电脑", 0, true, () -> {
                if (settings) startActivityForResult(new Intent(this, ScanActivity.class), 2);
                else { settings = true; draw(); }
            }));
            devices.keys().forEachRemaining(id -> {
                JSONObject value = devices.optJSONObject(id).optJSONObject("pairing");
                LinearLayout line = box(false, PAPER);
                fill(line, row(R.drawable.computer, value.optString("machine"),
                        0, id.equals(pc), () -> {
                            if (settings) manage(id, value);
                            else if (id.equals(pc)) { reset(); draw(); }
                            else connected(id, clients.get(id));
                        }));
                line.addView(indicator(id));
                rows.add(() -> line);
                if (wide && !settings && id.equals(pc)) projects(rows);
            });
        } else projects(rows);
        nav.setAdapter(new BaseAdapter() {
            public int getCount() { return rows.size(); }
            public Object getItem(int i) { return rows.get(i); }
            public long getItemId(int i) { return i; }
            public int getItemViewType(int i) { return IGNORE_ITEM_VIEW_TYPE; }
            public View getView(int i, View old, ViewGroup parent) { return rows.get(i).get(); }
        });
        if (!rows.isEmpty()) nav.setSelectionFromTop(Math.min(navIndex, rows.size() - 1), navY);
    }

    private void projects(List<Supplier<View>> rows) {
        groups.forEach((id, group) -> {
            boolean open = id.equals(project);
            boolean chat = SessionTree.CHAT.equals(id);
            if (wide || project == null) rows.add(() -> row(chat ? R.drawable.session : R.drawable.project, group.name + "  ·  " + group.count,
                    wide ? 1 : 0, open, () -> {
                        remember();
                        if (!wide) navIndex = navY = 0;
                        project = open ? null : id;
                        draw();
                    }));
            if (!open) return;
            if (group.count == 0) rows.add(() -> text(chat ? "暂无独立对话，可刷新目录" : "暂无对话，点 + 新建", 14, MUTED));
            for (SessionTree.Row item : group.roots) session(rows, item, wide ? 2 : 0);
        });
    }

    private void session(List<Supplier<View>> rows, SessionTree.Row entry, int depth) {
        boolean folded = collapsed.contains(entry.item.optString("id"));
        rows.add(() -> sessionRow(entry, depth, folded));
        if (!folded) for (SessionTree.Row child : entry.children) session(rows, child, depth + 1);
    }

    private View sessionRow(SessionTree.Row entry, int depth, boolean folded) {
        JSONObject item = entry.item;
        String id = item.optString("id");
        LinearLayout line = box(false, PAPER);
        line.setPadding(dp(Math.min(depth, 6) * 14), 0, 0, 0);
        if (!entry.children.isEmpty()) {
            ImageButton toggle = icon(R.drawable.chevron, folded ? "展开" : "折叠", () -> {
                remember();
                if (!collapsed.add(id)) collapsed.remove(id);
                draw();
            });
            toggle.setRotation(folded ? 0 : 90);
            line.addView(toggle);
        }
        fill(line, row(R.drawable.session, item.optString("name"), 0,
                selected != null && id.equals(selected.optString("id")), () -> open(item, null)));
        return line;
    }

    private void reset() {
        remember();
        selected = null;
        project = pc = null;
        relay = null;
        groups = Collections.emptyMap();
        projects = new JSONArray();
        messages.clear();
        collapsed.clear();
        navIndex = navY = 0;
    }

    @Override public void onBackPressed() {
        cancelRead();
        if (busy) { notice("正在处理，请稍候"); return; }
        if (preferences != null) {
            stage.removeView(preferences);
            preferences = null;
            newProject = form = null;
            content.setVisibility(View.VISIBLE);
            feedback.setVisibility(View.GONE);
            return;
        }
        remember();
        if (settings) settings = false;
        else if (selected != null) { selected = null; messages.clear(); }
        else if (project != null) { project = null; navIndex = navY = 0; }
        else if (pc != null) reset();
        else { super.onBackPressed(); return; }
        draw();
    }

    private void connected(String id, Relay next) {
        reset();
        pc = id;
        relay = next;
        draw();
        directory(false);
    }

    private void directory(boolean refresh) {
        String device = pc;
        Relay client = relay;
        fetch(() -> {
                    JSONObject data = cache.load(device, "directory", refresh, () -> client.execute(new JSONObject().put("op", "list")));
                    Map<String,SessionTree.Group> tree = SessionTree.build(data.getJSONArray("sessions"));
                    JSONArray catalog = data.getJSONArray("projects");
                    for (int i = 0; i < catalog.length(); i++) {
                        JSONObject p = catalog.getJSONObject(i);
                        tree.putIfAbsent(p.optString("id"), new SessionTree.Group(p.optString("name")));
                    }
                    return new AbstractMap.SimpleImmutableEntry<>(data, tree);
                },
                result -> {
                    remember();
                    groups = result.getValue();
                    projects = result.getKey().optJSONArray("projects");
                    JSONArray sessions = result.getKey().optJSONArray("sessions");
                    if (project != null && !groups.containsKey(project)) project = null;
                    if (selected != null && !creating) {
                        for (int i = 0; i < sessions.length(); i++) {
                            JSONObject item = sessions.optJSONObject(i);
                            if (item.optString("id").equals(selected.optString("id"))) selected = item;
                        }
                    }
                    if (wide && selected != null && !settings) {
                        // Keep the editor, IME and conversation scroll position intact.
                        LinearLayout panel = (LinearLayout) nav.getParent();
                        indicators.clear();
                        indicators.computeIfAbsent(pc, ignored -> new ArrayList<>()).add(chatIndicator);
                        panel.removeAllViews();
                        navigation(panel);
                    } else draw();
                });
    }

    private void open(JSONObject item, JSONObject initialOptions) {
        remember();
        selected = item;
        creating = initialOptions != null;
        draftKey = pc + ":" + creating + ":" + item.optString("id");
        options = initialOptions;
        anchor = -1;
        more = false;
        messages.clear();
        draw();
        if (!creating) history(false, false);
    }

    private void conversation(LinearLayout chat) {
        LinearLayout header = bar((creating ? "新建 · " : "") + selected.optString("name"), !wide || creating);
        chatIndicator = indicator(pc);
        header.addView(chatIndicator);
        if (!creating) header.addView(icon(R.drawable.refresh, "刷新对话", () -> history(false, true)));
        chat.addView(header);
        if (creating) {
            JSONObject workspace = options.optJSONObject("workspace");
            String details = options.optString("mode", "interactive") + " · " + options.optString("model", "默认模型");
            if (options.has("effort")) details += " · " + options.optString("effort");
            if ("repository".equals(workspace.optString("kind"))) {
                boolean isolated = options.optBoolean("worktree");
                details += (isolated ? " · 新 worktree · " : " · 共享 · ") +
                        (options.optString("branch").isEmpty() ? (isolated ? "默认分支" : "当前 HEAD") : options.optString("branch"));
            }
            chat.addView(text(details, 13, MUTED));
        }
        thread = new ListView(this);
        thread.setDivider(null);
        thread.setPadding(dp(12), dp(8), dp(12), dp(8));
        thread.setSelector(android.R.color.transparent);
        List<SessionTree.Outgoing> pending = outbox.computeIfAbsent(draftKey, ignored -> new ArrayList<>());
        thread.setAdapter(new BaseAdapter() {
            public int getCount() { return messages.size() + pending.size() + (more ? 1 : 0); }
            public Object getItem(int i) {
                int index = i - (more ? 1 : 0);
                if (index < 0) return null;
                return index < messages.size() ? messages.get(index) : pending.get(index - messages.size());
            }
            public long getItemId(int i) { return i; }
            public int getViewTypeCount() { return 3; }
            public int getItemViewType(int i) {
                if (more && i == 0) return 1;
                return i >= getCount() - pending.size() ? 2 : 0;
            }
            public View getView(int i, View old, ViewGroup parent) {
                if (getItemViewType(i) == 2) {
                    SessionTree.Outgoing item = (SessionTree.Outgoing) getItem(i);
                    LinearLayout line = box(true, MIST);
                    line.setGravity(Gravity.END);
                    line.setPadding(dp(32), dp(5), 0, 0);
                    TextView body = text(item.prompt, 16, INK);
                    body.setMaxWidth(dp(640));
                    body.setBackground(rounded(SKY, 18));
                    line.addView(body, -2, -2);
                    TextView status = text(item.status, 12, MUTED);
                    status.setPadding(0, dp(3), dp(8), dp(5));
                    line.addView(status, -2, -2);
                    return line;
                }
                JSONObject message = (JSONObject) getItem(i);
                if (message != null) return bubble(message, (LinearLayout) old);
                TextView earlier = text("加载更早的消息", 14, BLUE);
                earlier.setGravity(Gravity.CENTER);
                earlier.setOnClickListener(v -> history(true, false));
                return earlier;
            }
        });
        thread.setOnScrollListener(new AbsListView.OnScrollListener() {
            private boolean scrolling;
            public void onScrollStateChanged(AbsListView v, int state) { scrolling = state != SCROLL_STATE_IDLE; }
            public void onScroll(AbsListView v, int first, int count, int total) {
                if (v == thread && scrolling && first == 0 && more && !busy) history(true, false);
            }
        });
        fill(chat, thread);
        if (anchor >= 0) thread.setSelectionFromTop(anchor, offset);
        else bottom();
        if (selected.optBoolean("host")) {
            chat.addView(text("只读 · 更新电脑端并刷新目录后再试", 14, MUTED));
            return;
        }
        LinearLayout controls = box(false, PAPER);
        controls.setPadding(dp(4), dp(8), dp(6), dp(8));
        controls.addView(icon(R.drawable.tune, "模型、推理级别和模式", () -> parameters(false)));
        input = new EditText(this);
        input.setBackground(rounded(MIST, 22));
        input.setPadding(dp(16), dp(10), dp(16), dp(10));
        input.setHint(creating ? "输入首条指令" : "输入消息");
        input.setTextSize(16);
        input.setMaxLines(5);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(8000)});
        input.setText(drafts.get(draftKey));
        input.setSelection(input.length());
        fill(controls, input);
        ImageButton send = icon(R.drawable.send, "发送", this::send);
        send.setColorFilter(PAPER);
        send.setBackground(rounded(BLUE, 24));
        ((LinearLayout.LayoutParams) send.getLayoutParams()).leftMargin = dp(6);
        controls.addView(send);
        chat.addView(controls);
    }

    private View bubble(JSONObject item, LinearLayout line) {
        boolean mine = "user".equals(item.optString("role"));
        if (line == null) {
            line = box(true, MIST);
            line.addView(box(true, PAPER), -2, -2);
        }
        line.setGravity(mine ? Gravity.END : Gravity.START);
        line.setPadding(mine ? dp(32) : 0, dp(5), mine ? 0 : dp(32), dp(5));
        LinearLayout body = (LinearLayout) line.getChildAt(0);
        String ref = item.optString("ref");
        if (ref.equals(body.getTag())) return line;
        body.setBackground(rounded(mine ? SKY : PAPER, 18));
        body.setTag(ref);
        Markdown formatted = rendered.get(ref);
        if (formatted == null) {
            body.removeAllViews();
            body.addView(text("…", 16, MUTED));
            worker.execute(() -> {
                Markdown text = formatMessage(item);
                body.post(() -> {
                    if (!isDestroyed() && ref.equals(body.getTag())) showMessage(body, text);
                });
            });
        } else showMessage(body, formatted);
        return line;
    }

    private void showMessage(LinearLayout body, Markdown message) {
        body.removeAllViews();
        int start = 0;
        for (Markdown.Table table : message.tables) {
            addParagraph(body, message.out, start, table.position);
            LinearLayout page = box(true, PAPER);
            showTable(page, table, 1);
            LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-2, -2);
            layout.setMargins(dp(10), dp(8), dp(10), dp(8));
            body.addView(page, layout);
            start = table.position + 1;
        }
        addParagraph(body, message.out, start, message.out.length());
    }

    private void showTable(LinearLayout page, Markdown.Table table, int first) {
        page.removeAllViews();
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        TableLayout grid = new TableLayout(this);
        grid.setBackgroundColor(0xffcdd9e6);
        grid.setPadding(0, 0, 1, 1);
        // Bound the number of native cell views created when a bubble enters the viewport.
        int count = Math.max(1, 160 / table.rows.get(0).size());
        int end = Math.min(first + count, table.rows.size());
        for (int i = 0; i < end; i = i == 0 ? first : i + 1) {
            TableRow row = new TableRow(this);
            for (Markdown.Cell cell : table.rows.get(i)) {
                TextView value = text("", 14, INK);
                value.setMinWidth(dp(56));
                value.setMaxWidth(dp(240));
                value.setPadding(dp(10), dp(8), dp(10), dp(8));
                value.setBackgroundColor(i == 0 ? SKY : i % 2 == 0 ? MIST : PAPER);
                if (i == 0) value.setTypeface(Typeface.DEFAULT_BOLD);
                value.setGravity(Gravity.CENTER_VERTICAL | (cell.alignment == TableCell.Alignment.RIGHT ?
                        Gravity.RIGHT : cell.alignment == TableCell.Alignment.CENTER ? Gravity.CENTER_HORIZONTAL : Gravity.START));
                value.setTextIsSelectable(true);
                bindText(value, cell.text);
                TableRow.LayoutParams params = new TableRow.LayoutParams(-2, -1);
                params.setMargins(1, 1, 0, 0);
                row.addView(value, params);
            }
            grid.addView(row);
        }
        scroll.addView(grid);
        page.addView(scroll, -2, -2);
        if (first > 1 || end < table.rows.size()) {
            LinearLayout controls = box(false, PAPER);
            if (first > 1) controls.addView(icon(R.drawable.back, "表格上一页", () -> showTable(page, table, first - count)));
            controls.addView(text(first + "–" + (end - 1) + " / " + (table.rows.size() - 1), 13, MUTED));
            if (end < table.rows.size()) controls.addView(icon(R.drawable.chevron, "表格下一页", () -> showTable(page, table, end)));
            page.addView(controls);
        }
    }

    private void addParagraph(LinearLayout body, CharSequence content, int start, int end) {
        while (start < end && content.charAt(start) == '\n') start++;
        while (end > start && content.charAt(end - 1) == '\n') end--;
        if (start == end) return;
        TextView paragraph = text("", 16, INK);
        paragraph.setMaxWidth(dp(640));
        paragraph.setLineSpacing(dp(3), 1);
        paragraph.setTextIsSelectable(true);
        bindText(paragraph, content.subSequence(start, end));
        body.addView(paragraph, -2, -2);
    }

    private void bindText(TextView view, CharSequence content) {
        view.setText(content, TextView.BufferType.SPANNABLE);
        view.setMovementMethod(LinkMovementMethod.getInstance());
        android.text.Spannable text = (android.text.Spannable) view.getText();
        for (Markdown.Picture picture : text.getSpans(0, text.length(), Markdown.Picture.class)) {
            String device = pc, target = selected.optString("id");
            Relay client = relay;
            view.post(() -> {
                if (isDestroyed() || !view.isAttachedToWindow()) return;
                pictures.execute(() -> {
                    if (!view.isAttachedToWindow() || clients.get(device) != client) return;
                    try {
                        Preview file = loadPreview(client, device, target, picture.message, picture.link, false, 640);
                        if (file.image == null) throw new Relay.Notice("文件不是图片。");
                        runOnUiThread(() -> {
                            if (isDestroyed() || thread == null || !view.isAttachedToWindow() || view.getText() != text) return;
                            android.graphics.drawable.BitmapDrawable image =
                                    new android.graphics.drawable.BitmapDrawable(getResources(), file.image);
                            int limit = Math.min(view.getMaxWidth(), Math.max(dp(80), thread.getWidth() - dp(104)));
                            int w = file.image.getWidth(), h = file.image.getHeight();
                            float scale = Math.min((float) limit / w, (float) dp(260) / h);
                            image.setBounds(0, 0, Math.max(1, Math.round(w * scale)), Math.max(1, Math.round(h * scale)));
                            text.setSpan(new android.text.style.ImageSpan(image), text.getSpanStart(picture),
                                    text.getSpanEnd(picture), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        });
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (Exception e) {
                        runOnUiThread(() -> {
                            if (view.isAttachedToWindow() && view.getText() == text)
                                view.setError("图片加载失败，点击图片名称重试。");
                        });
                    }
                });
            });
        }
    }

    private void openWeb(String link) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(link).normalizeScheme())
                    .addCategory(Intent.CATEGORY_BROWSABLE));
        } catch (android.content.ActivityNotFoundException | SecurityException e) {
            notice("无法打开链接，请检查默认浏览器。");
        }
    }

    private Markdown formatMessage(JSONObject item) {
        String ref = item.optString("ref");
        Markdown formatted = rendered.get(ref);
        if (formatted == null) {
            boolean mine = "user".equals(item.optString("role"));
            String message = item.optString("id");
            formatted = Markdown.render(item.optString("text"), message,
                    mine ? null : link -> preview(message, link, false), this::openWeb);
            rendered.put(ref, formatted);
        }
        return formatted;
    }

    private void preview(String message, String link, boolean refresh) {
        String target = selected.optString("id");
        String device = pc;
        Relay client = relay;
        fetch(() -> loadPreview(client, device, target, message, link, refresh, 2560),
                file -> showPreview(file, () -> preview(message, link, true)));
    }

    private Preview loadPreview(Relay client, String device, String target, String message,
                                String link, boolean refresh, int limit) throws Exception {
        String topic = "preview:" + target + ":" + message + ":" + link;
        JSONObject file = cache.read(device, topic);
        if (file == null || refresh) {
            JSONObject result = client.preview(target, message, link, file);
            if (file != result && clients.get(device) == client) cache.write(device, topic, result);
            file = result;
        }
        byte[] bytes = Base64.getDecoder().decode(file.getString("data"));
        String name = file.getString("name"), kind = file.getString("kind");
        if (!"image".equals(kind)) return new Preview(name, kind, new String(bytes, StandardCharsets.UTF_8), null);
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        if (opts.outWidth < 1 || opts.outHeight < 1) throw new Relay.Notice("无法识别图片。");
        opts.inSampleSize = 1;
        while (Math.max(opts.outWidth, opts.outHeight) / opts.inSampleSize > limit) opts.inSampleSize *= 2;
        opts.inJustDecodeBounds = false;
        Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        if (bitmap == null) throw new Relay.Notice("图片解码失败。");
        return new Preview(name, kind, null, bitmap);
    }

    private static final class Preview {
        final String name, kind, text;
        final Bitmap image;
        Preview(String name, String kind, String text, Bitmap image) {
            this.name = name;
            this.kind = kind;
            this.text = text;
            this.image = image;
        }
    }

    private void showPreview(Preview file, Runnable refresh) {
        android.app.Dialog dialog = new android.app.Dialog(this, android.R.style.Theme_Material_Light_NoActionBar);
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        LinearLayout page = box(true, PAPER);
        page.setOnApplyWindowInsetsListener((v, i) -> {
            v.setPadding(i.getSystemWindowInsetLeft(), i.getSystemWindowInsetTop(),
                    i.getSystemWindowInsetRight(), i.getSystemWindowInsetBottom());
            return i;
        });
        LinearLayout header = bar(file.name, false);
        header.addView(icon(R.drawable.refresh, "刷新文件", () -> { dialog.dismiss(); refresh.run(); }));
        header.addView(icon(R.drawable.back, "返回对话", dialog::dismiss), 0);
        page.addView(header);
        if (file.image != null) {
            ImageView image = new ImageView(this);
            image.setContentDescription(file.name);
            image.setImageBitmap(file.image);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            fill(page, image);
        } else if ("html".equals(file.kind)) {
            WebView web = new WebView(this);
            WebSettings prefs = web.getSettings();
            prefs.setJavaScriptEnabled(false);
            prefs.setAllowFileAccess(false);
            prefs.setAllowContentAccess(false);
            prefs.setBlockNetworkLoads(true);
            prefs.setBuiltInZoomControls(true);
            prefs.setDisplayZoomControls(false);
            prefs.setCacheMode(WebSettings.LOAD_NO_CACHE);
            web.setWebViewClient(new WebViewClient() {
                @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) { return true; }
            });
            String policy = "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; "
                    + "style-src 'unsafe-inline'; img-src data:; form-action 'none'; base-uri 'none'\">"
                    + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">";
            web.loadData(Base64.getEncoder().encodeToString((policy + file.text).getBytes(StandardCharsets.UTF_8)),
                    "text/html;charset=utf-8", "base64");
            fill(page, web);
            dialog.setOnDismissListener(d -> { page.removeView(web); web.destroy(); });
        } else {
            ScrollView scroll = new ScrollView(this);
            TextView body = text(file.text, 14, INK);
            body.setTypeface(Typeface.MONOSPACE);
            body.setTextIsSelectable(true);
            scroll.addView(body);
            fill(page, scroll);
        }
        dialog.setContentView(page);
        dialog.show();
    }

    private void bottom() {
        ListView list = thread;
        list.post(() -> {
            if (list == thread && list.getCount() > 0) list.setSelection(list.getCount() - 1);
        });
    }

    private void history(boolean older, boolean refresh) {
        history(older, refresh, 0);
    }

    private void history(boolean older, boolean refresh, int retries) {
        if (busy || creating || (older && !more)) return;
        String target = selected.optString("id");
        String before = older ? messages.get(0).optString("id") : null;
        String device = pc;
        Relay client = relay;
        fetch(() -> {
            JSONObject page = cache.history(device, target, before, refresh, known -> client.history(target, before, known));
            JSONArray items = page.getJSONArray("messages");
            for (int i = 0; i < items.length(); i++) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                formatMessage(items.getJSONObject(i));
            }
            return page;
        }, page -> {
            JSONArray items = page.optJSONArray("messages");
            boolean hasMore = page.optBoolean("more");
            int start = older ? 0 : SessionTree.overlap(messages, items, hasMore);
            List<SessionTree.Outgoing> pending = outbox.get(draftKey);
            if (!older && pending.isEmpty() && SessionTree.unchanged(messages, items, start) && (start > 0 || more == hasMore)) {
                if (messages.isEmpty()) notice("暂无消息");
                return;
            }
            int first = thread.getFirstVisiblePosition();
            View top = thread.getChildAt(0);
            int y = top == null ? 0 : top.getTop() - thread.getPaddingTop();
            View last = thread.getChildAt(thread.getChildCount() - 1);
            boolean follow = messages.isEmpty() || (thread.getLastVisiblePosition() == thread.getCount() - 1 &&
                    last != null && last.getBottom() <= thread.getHeight() + dp(16));
            int previous = thread.getCount();
            if (!older) {
                SessionTree.Outgoing.reconcile(pending, items);
                if (start > 0) hasMore = more;
                messages.subList(start, messages.size()).clear();
            }
            for (int i = 0; i < items.length(); i++) messages.add(start + i, items.optJSONObject(i));
            more = hasMore && !messages.isEmpty();
            ((BaseAdapter) thread.getAdapter()).notifyDataSetChanged();
            if (older) thread.setSelectionFromTop(first + thread.getCount() - previous, y);
            else if (follow) bottom();
            else thread.setSelectionFromTop(first, y);
            if (retries > 0 && !pending.isEmpty()) {
                int ticket = generation;
                ListView list = thread;
                list.postDelayed(() -> {
                    if (foreground && ticket == generation && thread == list && preferences == null && !busy)
                        history(false, true, retries - 1);
                }, 2500);
            }
        });
    }

    private void send() {
        String prompt = input.getText().toString();
        if (prompt.trim().isEmpty()) { input.setError("请输入指令"); return; }
        List<SessionTree.Outgoing> pending = outbox.get(draftKey);
        SessionTree.Outgoing outgoing = new SessionTree.Outgoing(prompt, messages);
        pending.add(outgoing);
        ((BaseAdapter) thread.getAdapter()).notifyDataSetChanged();
        bottom();
        input.setText("");
        execute(() -> {
            JSONObject cmd = new JSONObject().put("op", creating ? "create" : "send")
                    .put("target", selected.getString("id")).put("prompt", prompt);
            if (creating && options != null) cmd.put("preferences", new JSONObject()
                    .put("mode", options.optString("mode", "interactive"))
                    .put("model", options.optString("model")).put("effort", options.optString("effort"))
                    .put("worktree", options.optBoolean("worktree")).put("branch", options.optString("branch")));
            return relay.execute(cmd).getString("receipt");
        }, receipt -> {
            outgoing.status = "已提交 · 等待同步";
            if (creating) {
                pending.remove(outgoing);
                notice(receipt);
                onBackPressed();
                directory(true);
            } else {
                ((BaseAdapter) thread.getAdapter()).notifyDataSetChanged();
                history(false, true, 2);
            }
        }, false, () -> {
            if (input.length() == 0) {
                pending.remove(outgoing);
                input.setText(prompt);
                input.setSelection(input.length());
            } else outgoing.status = "未确认 · 请核对后再发送";
            ((BaseAdapter) thread.getAdapter()).notifyDataSetChanged();
        });
    }

    private void parameters(boolean refresh) {
        boolean setup = newProject != null || creating;
        if (!refresh) {
            parameter = "mode";
            form = newProject == null ? options : null;
        }
        if (!refresh && form != null) { choices(); return; }
        LinearLayout header = settingsHeader();
        TextView loading = text("正在加载配置…", 15, MUTED);
        loading.setGravity(Gravity.CENTER);
        fill(preferences, loading);
        String target = (newProject != null ? newProject : selected).optString("id");
        String op = setup ? "catalog" : "options";
        String device = pc;
        Relay client = relay;
        execute(() -> cache.load(device, (setup ? "catalog-v2" : op) + ":" + target, refresh, () -> {
            JSONObject result = client.execute(new JSONObject().put("op", op).put("target", target));
            if (result.optJSONArray("models") == null || (setup && result.optJSONObject("workspace") == null))
                throw new Relay.Notice("请更新电脑端 extension 并重启 App。已有 Session 还需在电脑上打开。");
            return result;
        }), result -> {
            if (setup && form != null) {
                try {
                    for (String field : Arrays.asList("mode", "model", "effort", "worktree", "branch"))
                        if (form.has(field)) result.put(field, form.get(field));
                } catch (org.json.JSONException e) { loading.setText("配置无效，请返回后重试"); return; }
            }
            form = result;
            if (!setup) options = result;
            choices();
        }, true, () -> {
            loading.setText("配置加载失败，点击右上角重试或返回取消");
            header.addView(icon(R.drawable.refresh, "重新加载配置", () -> parameters(true)));
        });
    }

    private LinearLayout settingsHeader() {
        if (preferences == null) {
            if (input != null) {
                getSystemService(android.view.inputmethod.InputMethodManager.class)
                        .hideSoftInputFromWindow(input.getWindowToken(), 0);
                input.clearFocus();
            }
            preferences = box(true, MIST);
            stage.addView(preferences, 1, new FrameLayout.LayoutParams(-1, -1));
            content.setVisibility(View.INVISIBLE);
        }
        preferences.removeAllViews();
        JSONObject target = newProject != null ? newProject : selected;
        LinearLayout header = bar((newProject != null || creating ? "新建 · " : "对话设置 · ") + target.optString("name"), true);
        preferences.addView(header);
        return header;
    }

    private void choices() {
        LinearLayout header = settingsHeader();
        header.addView(icon(R.drawable.refresh, "刷新可用选项", () -> parameters(true)));
        boolean setup = newProject != null || creating;
        JSONObject workspace = form.optJSONObject("workspace");
        boolean repo = setup && "repository".equals(workspace.optString("kind"));
        if (setup) {
            TextView next = text(newProject != null ? "下一步" : "完成", 15, BLUE);
            next.setMinHeight(dp(48));
            next.setGravity(Gravity.CENTER);
            next.setOnClickListener(v -> {
                if (!canNavigate()) return;
                if (repo && !form.optString("branch").isEmpty()) {
                    JSONArray branches = workspace.optJSONArray("branches");
                    boolean found = false;
                    for (int i = 0; i < branches.length(); i++)
                        if (form.optString("branch").equals(branches.optString(i))) { found = true; break; }
                    if (!found) {
                        parameter = "branch";
                        choices();
                        notice("所选分支已不可用，请重新选择。");
                        return;
                    }
                }
                JSONObject item = newProject, draft = form;
                onBackPressed();
                if (item != null) open(item, draft);
                else {
                    remember();
                    options = draft;
                    draw();
                }
            });
            header.addView(next);
        }
        LinearLayout tabs = box(false, PAPER);
        String[] fields = {"mode", "model", "effort", "branch"};
        String[] labels = {"模式", "模型", "推理级别", "分支"};
        for (int i = 0; i < (repo ? 4 : 3); i++) {
            String field = fields[i];
            boolean active = field.equals(parameter);
            TextView tab = text(labels[i], 15, active ? BLUE : MUTED);
            tab.setGravity(Gravity.CENTER);
            tab.setMinHeight(dp(48));
            tab.setPadding(dp(4), 0, dp(4), 0);
            tab.setSelected(active);
            if (active) {
                tab.setBackground(rounded(SKY, 12));
                tab.setTypeface(Typeface.DEFAULT_BOLD);
            }
            tab.setOnClickListener(v -> {
                if (canNavigate()) { parameter = field; choices(); }
            });
            fill(tabs, tab);
        }
        preferences.addView(tabs);
        List<String> names = new ArrayList<>(), values = new ArrayList<>();
        JSONArray models = form.optJSONArray("models");
        if ("branch".equals(parameter) && repo) {
            Switch toggle = new Switch(this);
            toggle.setText("新建 worktree");
            toggle.setPadding(dp(14), 0, dp(14), 0);
            toggle.setMinHeight(dp(48));
            boolean isolated = form.optBoolean("worktree");
            toggle.setChecked(isolated);
            toggle.setOnCheckedChangeListener((v, enabled) -> change("worktree", enabled));
            preferences.addView(toggle);
            preferences.addView(text(isolated ? "从所选分支创建独立工作区" : "切换分支会影响共用此目录的其他 Session", 13, MUTED));
            names.add(isolated ? "Project 默认分支" : "保持当前 HEAD");
            values.add("");
            JSONArray branches = workspace.optJSONArray("branches");
            for (int i = 0; i < branches.length(); i++) {
                String branch = branches.optString(i);
                names.add(branch.equals(workspace.optString("current")) ? branch + " · 上次读取时的 HEAD" : branch);
                values.add(branch);
            }
        } else {
            String hint = !setup ? "选择后直接应用到当前 Session" : repo ?
                    (form.optBoolean("worktree") ? "新建 worktree" : "共享目录") + " · 点「分支」调整工作区" :
                    "chat".equals(workspace.optString("kind")) ? "独立 Chat，不关联 Project" :
                    "collection".equals(workspace.optString("kind")) ? "Collection 使用独立 worktree" : "使用所选文件夹";
            preferences.addView(text(hint, 13, MUTED));
        }
        if ("mode".equals(parameter)) {
            values.addAll(Arrays.asList("interactive", "plan", "autopilot"));
            names.addAll(Arrays.asList("Interactive · 交互", "Plan · 规划", "Autopilot · 自主执行"));
        } else if (!"branch".equals(parameter)) for (int i = 0; i < models.length(); i++) {
            JSONObject model = models.optJSONObject(i);
            if ("model".equals(parameter)) {
                names.add(model.optString("name"));
                values.add(model.optString("id"));
            } else if (model.optString("id").equals(form.optString("model"))) {
                JSONArray efforts = model.optJSONArray("efforts");
                for (int j = 0; efforts != null && j < efforts.length(); j++) {
                    names.add(efforts.optString(j));
                    values.add(efforts.optString(j));
                }
            }
        }
        if (values.isEmpty()) {
            preferences.addView(text("effort".equals(parameter) ? "请先选择支持推理级别的模型。" : "暂无可用模型，请刷新。", 15, MUTED));
            return;
        }
        int current = values.indexOf(form.optString(parameter, "mode".equals(parameter) ? "interactive" : ""));
        if (current < 0) preferences.addView(text("当前：默认或不可用", 14, MUTED));
        ListView list = new ListView(this);
        list.setBackgroundColor(PAPER);
        list.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
        list.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_single_choice, names));
        if (current >= 0) {
            list.setItemChecked(current, true);
            list.setSelection(current);
        }
        list.setOnItemClickListener((parent, v, index, id) -> {
            list.clearChoices();
            if (current >= 0) list.setItemChecked(current, true);
            list.invalidateViews();
            if (index != current && canNavigate()) change(parameter, values.get(index));
        });
        fill(preferences, list);
    }

    private void change(String field, Object value) {
        if (newProject != null || creating) {
            try {
                if (form == options) form = new JSONObject(form, new String[]{
                        "workspace", "models", "mode", "model", "effort", "worktree", "branch"});
                if ("model".equals(field)) form.remove("effort");
                form.put(field, value);
                choices();
            } catch (org.json.JSONException e) { notice("无法保存新建选项"); }
            return;
        }
        run(() -> {
            String target = selected.getString("id");
            JSONObject result = relay.execute(new JSONObject().put("op", "configure").put("target", target)
                    .put("field", field).put("value", value).put("expectedModel", options.optString("model")));
            if (!result.has("models")) throw new Relay.Notice("deferred".equals(result.optString("unavailable"))
                    ? "模型切换已排队，稍后请刷新选项。" : "请在桌面确认设置并刷新选项。");
            cache.write(pc, "options:" + target, result);
            return result;
        }, result -> { form = options = result; choices(); });
    }

    private void manage(String id, JSONObject value) {
        new AlertDialog.Builder(this).setTitle(value.optString("machine")).setMessage(value.optString("url"))
                .setPositiveButton("重新登录 Azure", (d, i) -> signIn(value))
                .setNeutralButton("移除电脑", (d, i) -> new AlertDialog.Builder(this)
                        .setMessage("移除此电脑的登录信息和本地缓存？")
                        .setPositiveButton("移除", (dialog, index) -> run(() -> {
                            cache.clear(id);
                            synchronized (clients) {
                                JSONObject copy = new JSONObject(devices.toString());
                                copy.remove(id);
                                save(config, "device", new JSONObject().put("devices", copy));
                                clients.remove(id);
                                devices = copy;
                            }
                            return id;
                        }, removed -> {
                            states.remove(removed);
                            checked.remove(removed);
                            rendered.evictAll();
                            if (id.equals(pc)) reset();
                            drafts.keySet().removeIf(key -> key.startsWith(id + ":"));
                            outbox.keySet().removeIf(key -> key.startsWith(id + ":"));
                            draw();
                        })).setNegativeButton("取消", null).show()).show();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || request != 2) return;
        try {
            JSONObject value = new JSONObject(data.getStringExtra("pairing"));
            Relay candidate = new Relay(value);
            new AlertDialog.Builder(this).setTitle("确认电脑和 Azure 应用")
                    .setMessage(candidate.machine + "\n" + candidate.container + "\nTenant: " + value.getString("tenantId")
                            + "\nClient ID: " + value.getString("clientId") + "\n请与自己的电脑核对后再登录。")
                    .setPositiveButton("登录 Azure", (dialog, which) -> signIn(value))
                    .setNegativeButton("取消", null).show();
        } catch (Exception e) { notice("无效的配对二维码，请检查电脑端版本。"); }
    }

    private void signIn(JSONObject value) {
        run(() -> {
            Relay candidate = new Relay(value);
            String url = candidate.login.authorize();
            save(loginFile, "login", candidate.login.pendingLogin().put("pairing", value));
            return url;
        }, url -> {
            try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); }
            catch (android.content.ActivityNotFoundException e) {
                loginFile.delete();
                notice("无法打开 Azure 登录，请检查系统浏览器。");
            }
        });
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
            notice("没有匹配的登录请求，请重新发起 Azure 登录。");
            return;
        }
        run(() -> {
            JSONObject saved = read(loginFile, "login");
            JSONObject value = saved.getJSONObject("pairing");
            Relay next = new Relay(value);
            next.login.resumeLogin(saved, uri.getQueryParameter("state"));
            loginFile.delete();
            next.login.complete(uri.getQueryParameter("state"), uri.getQueryParameter("code"));
            next.login.persist(token -> saveClient(value, next, token, false), store(value, next));
            return new AbstractMap.SimpleImmutableEntry<>(LocalData.id(value), next);
        }, result -> {
            settings = false;
            notice("已配对");
            connected(result.getKey(), result.getValue());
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

    private AzureLogin.Store store(JSONObject value, Relay client) {
        return token -> saveClient(value, client, token, true);
    }

    private void saveClient(JSONObject value, Relay client, String token, boolean requireExisting) throws Exception {
        String id = LocalData.id(value);
        synchronized (clients) {
            if (requireExisting && clients.get(id) != client) throw new Relay.Notice("配对已更改。");
            JSONObject copy = new JSONObject(devices.toString());
            copy.put(id, new JSONObject().put("pairing", value).put("refresh", token));
            save(config, "device", new JSONObject().put("devices", copy));
            clients.put(id, client);
            devices = copy;
        }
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

    @Override protected void onDestroy() {
        monitor.shutdownNow();
        pictures.shutdownNow();
        worker.shutdownNow();
        super.onDestroy();
    }
}
