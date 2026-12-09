package io.github.abxian.clipboardvault;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

public final class MainActivity extends Activity {
    private static final int PAPER = 0xFFF8F6FB;
    private static final int INK = 0xFF291E3A;
    private static final int MUTED = 0xFF6F627E;
    private static final int PRIMARY = 0xFF65469E;
    private static final int WASH = 0xFFEEE7F8;
    private static final int WHITE = 0xFFFFFFFF;

    private static final String OWN_COPY = "io.github.abxian.clipboardvault.HISTORY_COPY";
    private static final String SENSITIVE = "android.content.extra.IS_SENSITIVE";
    private record AutoDraft(long timestamp, Workspace.Draft draft) {}

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private final List<Workspace.Clip> visible = new ArrayList<>();
    private List<Workspace.Clip> history = Collections.emptyList();
    private ConnectionStore store;
    private Workspace workspace;
    private Workspace.Draft retry;
    private final ArrayDeque<AutoDraft> automatic = new ArrayDeque<>();
    private ClipboardManager clipboard;
    private boolean autoUpload;
    private long observedAt = -1;
    private boolean waitForRetry;
    private final ClipboardManager.OnPrimaryClipChangedListener clipboardChanged = this::captureAutomatically;
    private LinearLayout root;
    private LinearLayout editorPanel;
    private EditText composer;
    private EditText query;
    private Spinner sort;
    private TextView status;
    private TextView empty;
    private Button sendButton;
    private HistoryAdapter adapter;
    private String draftText = "";
    private boolean setup;
    private boolean busy;
    private boolean active;
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (!active) return;
            waitForRetry = false;
            if (!setup && workspace != null && !busy && !flushAutomatic()) refresh(false);
            main.postDelayed(this, 8_000);
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        store = new ConnectionStore(this);
        clipboard = getSystemService(ClipboardManager.class);
        autoUpload = store.autoUpload();
        observedAt = store.uploadedAt();
        acceptShare(getIntent());
        showPairing("");
        work(store::load, previous -> {
            if (previous != null) {
                workspace = previous;
                showHistory();
                refresh(true);
                captureAutomatically();
            }
        }, error -> message("连接凭据无法读取，请重新连接。"));
    }

    @Override public void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        acceptShare(intent);
    }

    @Override protected void onResume() {
        super.onResume();
        active = true;
        clipboard.addPrimaryClipChangedListener(clipboardChanged);
        main.post(poll);
    }

    @Override protected void onPause() {
        active = false;
        clipboard.removePrimaryClipChangedListener(clipboardChanged);
        main.removeCallbacks(poll);
        super.onPause();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && clipboard != null) captureAutomatically();
    }

    @Override protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        network.shutdownNow();
        super.onDestroy();
    }

    private void acceptShare(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())
                || intent.getType() == null || !intent.getType().startsWith("text/")) return;
        CharSequence shared = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (shared == null) return;
        draftText = shared.toString();
        if (composer != null) {
            composer.setText(draftText);
            message("确认文字后点「发送」。");
        }
    }

    private void showPairing(String initialOrigin) {
        if (composer != null) draftText = composer.getText().toString();
        composer = null;
        setup = true;
        makeRoot();
        ScrollView body = new ScrollView(this);
        root.addView(body, new LinearLayout.LayoutParams(-1, -1));
        LinearLayout form = column();
        body.addView(form);
        form.addView(heading("连接工作区", 24));
        form.addView(label("在网页的「连接设备」中用手机名称生成令牌，然后填写工作区地址。"));
        EditText origin = entry("https://工作区地址", R.id.origin,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        origin.setText(initialOrigin);
        form.addView(origin, padded(-1, -2, 16));
        EditText token = entry("设备令牌", R.id.token,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        form.addView(token, padded(-1, -2, 10));
        Button connect = button("连接", true);
        connect.setId(R.id.connect);
        form.addView(connect, padded(-1, -2, 12));
        status = statusLine();
        form.addView(status, padded(-1, -2, 8));
        if (workspace != null) {
            Button back = button("返回历史", false);
            back.setOnClickListener(v -> { if (!busy) showHistory(); });
            form.addView(back, padded(-1, -2, 10));
            Button forget = button("断开本机连接", false);
            forget.setOnClickListener(v -> {
                if (busy) return;
                store.clear();
                workspace = null;
                history = Collections.emptyList();
                draftText = "";
                retry = null;
                resetAutomatic();
                showPairing("");
                message("已断开本机连接，可在网页撤销该设备的令牌。");
            });
            form.addView(forget, padded(-1, -2, 8));
        }
        connect.setOnClickListener(v -> {
            if (busy) return;
            Workspace candidate;
            try {
                candidate = new Workspace(origin.getText().toString(), token.getText().toString());
            } catch (IllegalArgumentException error) {
                message(error.getMessage());
                return;
            } catch (Exception error) {
                message("工作区地址格式有误。");
                return;
            }
            hideKeyboard();
            connect.setEnabled(false);
            message("正在连接…");
            work(() -> {
                List<Workspace.Clip> rows = candidate.clips();
                store.save(candidate);
                return rows;
            }, rows -> {
                workspace = candidate;
                retry = null;
                resetAutomatic();
                history = rows;
                showHistory();
                message(draftText.isEmpty() ? "已连接" : "确认文字后点「发送」。");
            }, error -> {
                connect.setEnabled(true);
                message(errorText(error));
            });
        });
    }

    private void showHistory() {
        setup = false;
        makeRoot();
        LinearLayout bar = row();
        TextView title = heading("剪贴匣", 25);
        bar.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Button sync = button("刷新", false);
        sync.setOnClickListener(v -> refresh(true));
        bar.addView(sync);
        Button settings = button("连接", false);
        settings.setId(R.id.settings);
        settings.setOnClickListener(v -> { if (!busy) showPairing(workspace.origin); });
        bar.addView(settings);
        root.addView(bar);

        Switch auto = new Switch(this);
        auto.setId(R.id.auto_upload);
        auto.setText("自动上传剪贴板");
        auto.setTextColor(INK);
        auto.setMinHeight(dp(44));
        auto.setChecked(autoUpload);
        auto.setOnCheckedChangeListener((view, enabled) -> {
            autoUpload = enabled;
            store.setAutoUpload(enabled);
            if (enabled) {
                captureAutomatically();
            } else {
                automatic.clear();
                observedAt = store.uploadedAt();
            }
        });
        root.addView(auto);
        root.addView(label("打开或返回剪贴匣时同步最新文字"));


        LinearLayout compose = column();
        editorPanel = compose;
        compose.setBackground(shape(WASH, 18));
        compose.setPadding(dp(12), dp(7), dp(12), dp(6));
        root.addView(compose, padded(-1, -2, 8));
        composer = entry("粘贴或输入文字、链接", R.id.draft,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        composer.setMinLines(2);
        composer.setMaxLines(4);
        composer.setText(draftText);
        compose.addView(composer);
        LinearLayout actions = row();
        actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        Button paste = button("读取剪贴板", false);
        paste.setOnClickListener(v -> paste());
        actions.addView(paste);
        sendButton = button("发送", true);
        sendButton.setId(R.id.send);
        sendButton.setOnClickListener(v -> send());
        actions.addView(sendButton);
        compose.addView(actions);

        LinearLayout controls = row();
        query = entry("搜索正文或设备", R.id.search, InputType.TYPE_CLASS_TEXT);
        query.setSingleLine(true);
        query.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { filter(); }
            @Override public void afterTextChanged(Editable s) {}
        });
        controls.addView(query, new LinearLayout.LayoutParams(0, -2, 1));
        sort = new Spinner(this);
        ArrayAdapter<String> orders = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item,
                new String[]{"最新在前", "最早在前", "收藏优先", "仅收藏"});
        orders.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sort.setAdapter(orders);
        sort.setContentDescription("历史排序");
        sort.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) { filter(); }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        controls.addView(sort, new LinearLayout.LayoutParams(dp(115), dp(48)));
        root.addView(controls, padded(-1, -2, 10));

        status = statusLine();
        root.addView(status);
        empty = label("还没有同步记录");
        root.addView(empty);
        ListView list = new ListView(this);
        list.setDivider(null);
        list.setClipToPadding(false);
        adapter = new HistoryAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> copy(visible.get(position).text()));
        root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        filter();
        main.post(this::captureAutomatically);
    }

    private void makeRoot() {
        editorPanel = null;
        root = column();
        root.setBackgroundColor(PAPER);
        root.setPadding(dp(16), dp(12), dp(16), dp(10));
        root.setFocusableInTouchMode(true);
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                var keyboard = insets.getInsets(WindowInsets.Type.ime());
                if (editorPanel != null && query != null) {
                    boolean searching = query.hasFocus() && insets.isVisible(WindowInsets.Type.ime());
                    editorPanel.setVisibility(searching ? View.GONE : View.VISIBLE);
                }
                view.setPadding(dp(16) + bars.left, dp(12) + bars.top,
                        dp(16) + bars.right, dp(10) + Math.max(bars.bottom, keyboard.bottom));
                return insets;
            });
        }
        setContentView(root);
        root.requestFocus();
    }

    private void filter() {
        if (adapter == null || setup || query == null || sort == null || empty == null) return;
        String search = query.getText().toString().trim().toLowerCase(Locale.ROOT);
        int order = sort.getSelectedItemPosition();
        visible.clear();
        for (Workspace.Clip clip : history) {
            if (order == 3 && !clip.pinned()) continue;
            if (clip.text().toLowerCase(Locale.ROOT).contains(search)
                    || clip.device().toLowerCase(Locale.ROOT).contains(search)) visible.add(clip);
        }
        if (order == 1) Collections.reverse(visible);
        if (order == 2) visible.sort(Comparator.comparing(Workspace.Clip::pinned).reversed());
        empty.setText(search.isEmpty() ? "还没有同步记录" : "没有匹配的记录");
        empty.setVisibility(visible.isEmpty() ? View.VISIBLE : View.GONE);
        adapter.notifyDataSetChanged();
    }

    private void paste() {
        ClipData clip = clipboard.getPrimaryClip();
        CharSequence text = clip == null || clip.getItemCount() == 0 ? null : clip.getItemAt(0).getText();
        if (text == null || text.length() == 0) {
            message("剪贴板没有可发送的文字。");
            return;
        }
        composer.setText(text);
        composer.setSelection(composer.length());
        message("确认文字后点「发送」。");
    }

    private void copy(String text) {
        ClipData clip = ClipData.newPlainText("剪贴匣", text);
        PersistableBundle tags = new PersistableBundle();
        tags.putBoolean(OWN_COPY, true);
        clip.getDescription().setExtras(tags);
        clipboard.setPrimaryClip(clip);
        message("已复制到本机");
    }

    private void resetAutomatic() {
        automatic.clear();
        autoUpload = false;
        observedAt = -1;
        waitForRetry = false;
        store.setAutoUpload(false);
        store.setUploadedAt(-1);
    }

    private void captureAutomatically() {
        if (!autoUpload || !active || !hasWindowFocus() || setup || workspace == null) return;
        ClipDescription description = clipboard.getPrimaryClipDescription();
        if (description == null || description.getTimestamp() == observedAt || ignored(description)) return;
        ClipData clipped = clipboard.getPrimaryClip();
        if (clipped == null || clipped.getItemCount() != 1 || ignored(clipped.getDescription())) return;
        CharSequence value = clipped.getItemAt(0).getText();
        if (value == null) return;
        String text = value.toString();
        long timestamp = clipped.getDescription().getTimestamp();
        if (timestamp == observedAt || text.trim().isEmpty() || text.trim().equals(workspace.token())
                || text.getBytes(StandardCharsets.UTF_8).length > Workspace.MAX_TEXT_BYTES) return;
        if (automatic.size() >= 20) {
            message("自动上传队列已满，请检查连接后再试。");
            return;
        }
        observedAt = timestamp;
        automatic.addLast(new AutoDraft(timestamp, new Workspace.Draft(UUID.randomUUID(), text)));
        flushAutomatic();
    }

    private boolean ignored(ClipDescription description) {
        PersistableBundle extras = description.getExtras();
        return extras != null && (extras.getBoolean(OWN_COPY) || extras.getBoolean(SENSITIVE));
    }

    private boolean flushAutomatic() {
        if (!autoUpload || !active || !hasWindowFocus() || setup || busy || waitForRetry || workspace == null) {
            return false;
        }
        AutoDraft item = automatic.peekFirst();
        if (item == null) return false;
        Workspace destination = workspace;
        work(() -> destination.send(item.draft()), merged -> {
            automatic.remove(item);
            store.setUploadedAt(item.timestamp());
            if (automatic.isEmpty()) refresh(false);
        }, error -> {
            waitForRetry = true;
            message("自动上传待重试。 " + errorText(error));
        });
        return true;
    }

    private void send() {
        if (busy || workspace == null) return;
        String text = composer.getText().toString();
        if (text.trim().isEmpty()) {
            message("请先输入或读取文字。");
            return;
        }
        if (text.getBytes(StandardCharsets.UTF_8).length > Workspace.MAX_TEXT_BYTES) {
            message("文本超过 64 KiB 上限。");
            return;
        }
        if (retry == null || !retry.text().equals(text)) retry = new Workspace.Draft(UUID.randomUUID(), text);
        Workspace.Draft draft = retry;
        sendButton.setEnabled(false);
        hideKeyboard();
        message("正在发送…");
        work(() -> workspace.send(draft), merged -> {
            retry = null;
            if (composer.getText().toString().equals(text)) {
                composer.setText("");
                draftText = "";
            }
            sendButton.setEnabled(true);
            message(merged ? "已存在，已移到顶部" : "已发送");
            refresh(false);
        }, error -> {
            sendButton.setEnabled(true);
            message(errorText(error));
        });
    }

    private void refresh(boolean report) {
        if (busy || workspace == null) return;
        if (report) message("正在同步…");
        work(workspace::clips, rows -> {
            if (!rows.equals(history)) {
                history = rows;
                filter();
            }
            if (report) message("同步完成");
        }, error -> { if (report) message(errorText(error)); });
    }

    private <T> void work(Callable<T> call, Consumer<T> success, Consumer<Exception> failure) {
        busy = true;
        network.execute(() -> {
            try {
                T value = call.call();
                main.post(() -> {
                    busy = false;
                    if (!isDestroyed()) {
                        success.accept(value);
                        flushAutomatic();
                    }
                });
            } catch (Exception error) {
                main.post(() -> {
                    busy = false;
                    if (!isDestroyed()) failure.accept(error);
                });
            }
        });
    }

    private String errorText(Exception error) {
        return error instanceof Workspace.ApiError ? error.getMessage() : "无法连接或保存设置，请检查地址、网络和令牌。";
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private LinearLayout row() {
        LinearLayout view = new LinearLayout(this);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    private int dp(int value) { return Math.round(getResources().getDisplayMetrics().density * value); }

    private LinearLayout.LayoutParams padded(int width, int height, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(width, height);
        params.topMargin = dp(margin);
        return params;
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private TextView heading(String text, int size) {
        TextView label = label(text);
        label.setTextSize(size);
        label.setTextColor(INK);
        label.setTypeface(null, Typeface.BOLD);
        return label;
    }

    private TextView label(String text) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextColor(MUTED);
        label.setTextSize(14);
        return label;
    }

    private TextView statusLine() {
        TextView line = label("");
        line.setId(R.id.status);
        line.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        line.setMinHeight(dp(25));
        line.setGravity(Gravity.CENTER_VERTICAL);
        return line;
    }

    private void message(String text) {
        status.setText(text);
    }

    private Button button(String text, boolean solid) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setBackgroundTintList(ColorStateList.valueOf(solid ? PRIMARY : WASH));
        button.setTextColor(solid ? WHITE : PRIMARY);
        button.setMinHeight(dp(48));
        return button;
    }

    private EditText entry(String hint, int id, int type) {
        EditText field = new EditText(this);
        field.setId(id);
        field.setHint(hint);
        field.setInputType(type);
        field.setTextColor(INK);
        field.setHintTextColor(MUTED);
        field.setTextSize(16);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        return field;
    }

    private void hideKeyboard() {
        View focused = getCurrentFocus();
        if (focused != null) getSystemService(InputMethodManager.class).hideSoftInputFromWindow(focused.getWindowToken(), 0);
        root.requestFocus();
    }

    private final class HistoryAdapter extends BaseAdapter {
        @Override public int getCount() { return visible.size(); }
        @Override public Object getItem(int position) { return visible.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout card;
            if (convertView instanceof LinearLayout recycled) {
                card = recycled;
            } else {
                card = column();
                card.setBackground(shape(WHITE, 14));
                card.setPadding(dp(14), dp(10), dp(14), dp(12));
                card.setMinimumHeight(dp(72));
                TextView meta = label("");
                meta.setTextSize(12);
                card.addView(meta);
                TextView body = label("");
                body.setTextColor(INK);
                body.setMaxLines(4);
                body.setEllipsize(TextUtils.TruncateAt.END);
                card.addView(body, padded(-1, -2, 4));
            }
            Workspace.Clip clip = visible.get(position);
            String stamp = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                    .format(new Date((long) (clip.lastCopied() * 1000)));
            ((TextView) card.getChildAt(0)).setText((clip.pinned() ? "★  " : "") + "上传设备：" + clip.device() + "  ·  " + stamp);
            ((TextView) card.getChildAt(1)).setText(clip.text());
            return card;
        }
    }
}
