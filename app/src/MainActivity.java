package dev.phoneswitch.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.ArrayAdapter;
import android.widget.TextView;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** A native remote for the switch. All work is done by the "panel" process on this phone; the app talks to it over loopback. */
public final class MainActivity extends Activity {
    private interface Done { void run(JSONObject answer) throws JSONException; }
    private static final class Refused extends IOException { Refused(String m) { super(m); } }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private LinearLayout page, data, networkBox, panelBox, hostBox;
    private TextView state, detail, hostTitle;
    private ImageView qr;
    private Button power, restart, settingsButton;
    private JSONObject status, settings;
    private String panelPassword = "", shownHosts = "", shownAccess = "";
    private boolean visible;
    private volatile boolean starting;
    private int session; // grows on every resume, so an old polling chain stops

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        page = column();
        int side = dp(16);
        page.setPadding(side, side, side, dp(32));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(page);
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return insets;
        });
        setContentView(scroll);
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        getWindow().getInsetsController().setSystemBarsAppearance(dark ? 0 : light, light);

        TextView title = text("PhoneSwitch", 24, R.color.text);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        page.addView(title);
        page.addView(state = text("Связываюсь со свитчем…", 16, R.color.muted));
        page.addView(detail = text("", 14, R.color.muted));
        LinearLayout actions = new LinearLayout(this);
        actions.addView(power = button("Включить", true, v -> power()), weight());
        actions.addView(restart = button("Перезапустить", false, v -> confirm("Перезапустить точку?",
                "Все хосты потеряют связь примерно на 15 секунд.", () -> send("/restart", new JSONObject()))), weight());
        page.addView(actions, top(16));

        LinearLayout outer = page;
        outer.addView(data = column());
        page = data;
        heading("Подключение к Wi-Fi");
        qr = new ImageView(this);
        qr.setContentDescription("QR-код для подключения к Wi-Fi");
        LinearLayout.LayoutParams q = new LinearLayout.LayoutParams(dp(256), dp(256));
        q.gravity = Gravity.CENTER_HORIZONTAL;
        page.addView(qr, q);
        TextView hint = text("Наведите камеру другого телефона на код", 14, R.color.muted);
        hint.setGravity(Gravity.CENTER);
        page.addView(hint, top(8));
        page.addView(networkBox = box(), top(12));

        heading("Панель управления в браузере");
        page.addView(panelBox = box());

        hostTitle = heading("Хосты");
        page.addView(hostBox = box());

        page.addView(settingsButton = button("Настройки точки", false, v -> editSettings()), top(24));
        data.setVisibility(View.GONE);
        page = outer;
        page.addView(button("Выбрать Wi-Fi с интернетом", false, v -> startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS))), top(8));
        enable(false);
        if (Starter.linked(this)) requestPermissions(new String[] {android.Manifest.permission.POST_NOTIFICATIONS}, 0); // asks once
    }

    @Override protected void onResume() { super.onResume(); visible = true; int id = ++session; poll(id); }
    @Override protected void onPause() { super.onPause(); visible = false; ui.removeCallbacksAndMessages(null); }

    // ---------------------------------------------------------------- state

    private void poll(int id) {
        if (!visible || id != session) return;
        network.execute(() -> {
            JSONObject s = null, a = null;
            String problem = null;
            try {
                s = call("/status", null);
                a = call("/access", null);
            } catch (Refused e) {
                problem = e.getMessage();
            } catch (IOException | JSONException e) {
                problem = !Starter.linked(this) ? "Программа свитча не запущена. Так бывает после перезагрузки телефона: подключите его кабелем к Mac и выполните phone-switch start."
                        : Starter.debuggingOn(this) || Starter.canSwitch(this) ? "Программа свитча не запущена. Нажмите «Запустить»."
                        : "Программа свитча не запущена. Нажмите «Запустить» и включите «Отладку по Wi-Fi»: без неё Android не даёт управлять точкой.";
            }
            JSONObject st = s, ac = a;
            String p = problem;
            ui.post(() -> {
                if (!visible || id != session) return;
                try { if (p != null) offline(p); else show(st, ac); } catch (JSONException e) { offline("Программа свитча и приложение разных версий."); }
                ui.postDelayed(() -> poll(id), 3000);
            });
        });
    }

    private void offline(String problem) {
        status = null;
        if (starting) return;
        data.setVisibility(View.GONE);
        state.setText("Свитч недоступен");
        state.setTextColor(getColor(R.color.bad));
        detail.setText(problem);
        enable(false);
        power.setText("Запустить");
        power.setEnabled(Starter.linked(this));
    }

    /** The switch program is not running: start it through wireless debugging, or open the setting for it. */
    private void launch() {
        if (!Starter.debuggingOn(this) && !Starter.canSwitch(this)) {
            new AlertDialog.Builder(this).setTitle("Включите «Отладку по Wi-Fi»")
                    .setMessage("Она в настройках для разработчиков. Включите её, затем вернитесь сюда и нажмите «Запустить».").setNegativeButton("Отмена", null)
                    .setPositiveButton("Открыть настройки", (d, i) -> startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))).show();
            return;
        }
        starting = true;
        state.setText("Запускаю свитч…");
        state.setTextColor(getColor(R.color.muted));
        detail.setText("Обычно до 20 секунд, без Wi-Fi до минуты.");
        enable(false);
        new Thread(() -> {
            String problem = null;
            try { Starter.start(this); } catch (Starter.Problem e) { problem = e.getMessage(); }
            String p = problem;
            starting = false;
            ui.post(() -> { if (p != null) { offline(p); tell(p); } });
        }).start();
    }

    private void enable(boolean on) { for (Button b : new Button[] {power, restart, settingsButton}) b.setEnabled(on); }

    private void show(JSONObject s, JSONObject access) throws JSONException {
        status = s;
        data.setVisibility(View.VISIBLE);
        boolean running = s.getBoolean("running"), busy = s.getBoolean("busy");
        long resume = s.getLong("resumeAt");
        boolean paused = resume > 1;
        state.setText(paused ? "Точка на паузе до " + java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(new java.util.Date(resume))
                : busy ? "Точка перезапускается…" : running ? "Точка работает" : "Точка выключена");
        state.setTextColor(getColor(running && !busy ? R.color.good : R.color.muted));
        String uplink = s.getString("uplink");
        detail.setText((s.getBoolean("internet") ? "Интернет есть" : "Интернета нет") + (uplink.isEmpty() ? ", телефон не подключён к Wi-Fi" : ", источник: " + uplink)
                + "\n" + (running && s.getInt("hotspotMhz") > 0 ? "Частота точки " + s.getInt("hotspotMhz") + " МГц, " : "") + "телефон " + s.getDouble("temperature") + " °C");
        enable(!busy || paused);
        restart.setEnabled(running && !busy);
        settingsButton.setEnabled(!busy);
        power.setText(running && !busy ? "Выключить" : "Включить");

        settings = access.getJSONObject("settings");
        panelPassword = access.getString("panelPassword");
        String address = s.getString("address"), key = access + address;
        if (!key.equals(shownAccess)) {
            shownAccess = key;
            drawQr(access.getJSONArray("rows"));
            networkBox.removeAllViews();
            row(networkBox, "Имя сети", settings.getString("ssid"), false);
            row(networkBox, "Пароль Wi-Fi", settings.getString("password"), true);
            row(networkBox, "Адрес свитча", address.isEmpty() ? "появится, когда точка включится" : address, false);
            panelBox.removeAllViews();
            row(panelBox, "Адрес", "http://phoneswitch.local:8080", false);
            if (!address.isEmpty()) row(panelBox, "Если имя не открывается", "http://" + address + ":8080", false);
            row(panelBox, "Имя пользователя", "admin", false);
            row(panelBox, "Пароль панели", panelPassword, true);
        }
        JSONArray hosts = s.getJSONArray("hosts");
        if (!hosts.toString().equals(shownHosts)) {
            shownHosts = hosts.toString();
            hostBox.removeAllViews();
            int connected = 0;
            for (int i = 0; i < hosts.length(); i++) {
                JSONObject h = hosts.getJSONObject(i);
                if (!h.getBoolean("blocked")) connected++;
                String name = nameOf(h), ip = h.getString("ip");
                View v = row(hostBox, h.getBoolean("blocked") ? "Заблокирован" : ip.isEmpty() ? "адрес задан вручную" : ip, name, false);
                v.setContentDescription(name + ", действия");
                v.setOnClickListener(x -> hostMenu(h));
            }
            if (hosts.length() == 0) hostBox.addView(padded(text("Пока никто не подключён", 16, R.color.muted)));
            hostTitle.setText("Хосты: " + connected);
        }
    }

    private static String nameOf(JSONObject h) {
        for (String k : new String[] {"label", "name", "mac"}) if (!h.optString(k).isEmpty()) return h.optString(k);
        return "Без имени";
    }

    private void drawQr(JSONArray rows) throws JSONException {
        int n = rows.length(), quiet = 4, full = n + 2 * quiet;
        Bitmap b = Bitmap.createBitmap(full, full, Bitmap.Config.ARGB_8888);
        b.eraseColor(Color.WHITE);
        for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) if (rows.getString(y).charAt(x) == '1') b.setPixel(x + quiet, y + quiet, Color.BLACK);
        BitmapDrawable d = new BitmapDrawable(getResources(), b);
        d.setFilterBitmap(false); // sharp squares
        d.setAntiAlias(false);
        qr.setScaleType(ImageView.ScaleType.FIT_XY);
        qr.setImageDrawable(d);
    }

    // ---------------------------------------------------------------- actions

    private void power() {
        if (status == null) { launch(); return; }
        if (!status.optBoolean("running") || status.optBoolean("busy")) { send("/start", new JSONObject()); return; }
        String[] names = {"До ручного включения", "На 10 минут", "На 1 час", "На 8 часов"};
        int[] minutes = {0, 10, 60, 480};
        new AlertDialog.Builder(this).setTitle("Выключить точку? Хосты потеряют связь")
                .setItems(names, (d, i) -> send("/stop", object("minutes", minutes[i]))).setNegativeButton("Отмена", null).show();
    }

    private void hostMenu(JSONObject h) {
        boolean blocked = h.optBoolean("blocked");
        String mac = h.optString("mac"), ip = h.optString("ip");
        String[] items = {"Переименовать", blocked ? "Разблокировать" : "Заблокировать", "Скопировать адрес", "Проверить связь"};
        new AlertDialog.Builder(this).setTitle(nameOf(h)).setItems(ip.isEmpty() ? new String[] {items[0], items[1]} : items, (d, i) -> {
            if (i == 0) {
                EditText e = new EditText(this);
                e.setText(nameOf(h));
                new AlertDialog.Builder(this).setTitle("Имя хоста").setView(framed(e)).setNegativeButton("Отмена", null)
                        .setPositiveButton("Сохранить", (x, y) -> { JSONObject o = object("mac", mac); put(o, "name", e.getText().toString()); send("/host", o); }).show();
            } else if (i == 1) {
                confirm(items[1] + "?", "Точка перезапустится, все хосты потеряют связь примерно на 15 секунд.",
                        () -> { JSONObject o = object("mac", mac); put(o, "blocked", !blocked); send("/host", o); });
            } else if (i == 2) {
                copy(ip, false);
            } else {
                send("/ping", object("ip", ip), r -> tell(r.isNull("ms") ? "Не отвечает на ping. Возможно, его блокирует файрвол." : "Отвечает за " + r.getInt("ms") + " мс"));
            }
        }).show();
    }

    private void editSettings() {
        if (settings == null) return;
        LinearLayout form = column();
        EditText ssid = field(form, "Имя сети", "ssid", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        EditText password = field(form, "Пароль Wi-Fi, от 8 символов", "password", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        String[] bandKeys = {"auto", "2", "5"}, secKeys = {"wpa2", "mixed"};
        Spinner band = choice(form, "Диапазон (Android может выбрать другой)", new String[] {"Автоматически", "2,4 ГГц", "5 ГГц"}, bandKeys, "band");
        Spinner security = choice(form, "Защита", new String[] {"WPA2, подходит всем", "WPA2 и WPA3"}, secKeys, "security");
        EditText max = field(form, "Сколько устройств пускать, 0–16 (0: сколько сможет телефон)", "max_clients", InputType.TYPE_CLASS_NUMBER);
        EditText idle = field(form, "Выключать без хостов через, минут (0: никогда)", "idle_minutes", InputType.TYPE_CLASS_NUMBER);
        CheckBox hidden = check(form, "Скрыть имя сети", "hidden"), isolation = check(form, "Не давать хостам видеть друг друга", "isolation");
        ScrollView scroll = new ScrollView(this);
        scroll.addView(framed(form));
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Настройки точки").setView(scroll)
                .setNegativeButton("Отмена", null).setPositiveButton("Сохранить", null).create();
        dialog.show();
        // Set here, so that a refused value keeps the form open.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> confirm("Перезапустить точку?",
                "Хосты потеряют связь примерно на 15 секунд. Если изменилось имя или пароль, им придётся подключиться заново.", () -> {
                    JSONObject o = object("ssid", ssid.getText().toString().trim());
                    put(o, "password", password.getText().toString());
                    put(o, "band", bandKeys[band.getSelectedItemPosition()]);
                    put(o, "security", secKeys[security.getSelectedItemPosition()]);
                    put(o, "max_clients", max.getText().toString());
                    put(o, "idle_minutes", idle.getText().toString());
                    put(o, "hidden", hidden.isChecked() ? "1" : "0");
                    put(o, "isolation", isolation.isChecked() ? "1" : "0");
                    send("/settings", o, r -> { dialog.dismiss(); if (!r.getBoolean("restart")) tell("Изменений нет."); });
                }));
    }

    private void send(String path, JSONObject body) { send(path, body, r -> { }); }

    private void send(String path, JSONObject body, Done done) {
        network.execute(() -> {
            try {
                JSONObject r = call(path, body);
                ui.post(() -> { try { done.run(r); } catch (JSONException e) { tell("Неожиданный ответ свитча."); } });
            } catch (IOException | JSONException e) {
                ui.post(() -> tell(e instanceof Refused ? e.getMessage() : "Нет связи с программой свитча."));
            }
        });
    }

    private JSONObject call(String path, JSONObject body) throws IOException, JSONException {
        File token = new File(getFilesDir(), "token");
        if (!token.exists()) throw new Refused("Приложение не связано со свитчем. Выполните на Mac: phone-switch app");
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:8081" + path).openConnection(java.net.Proxy.NO_PROXY);
        try {
            c.setConnectTimeout(2000);
            c.setReadTimeout(12000);
            c.setRequestProperty("Authorization", "Bearer " + new String(Files.readAllBytes(token.toPath()), StandardCharsets.UTF_8).trim());
            if (body != null) {
                c.setDoOutput(true);
                c.getOutputStream().write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            boolean ok = c.getResponseCode() == 200;
            try (InputStream in = ok ? c.getInputStream() : c.getErrorStream()) {
                JSONObject r = new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                if (!ok) throw new Refused(r.optString("error", "Свитч отказал"));
                return r;
            }
        } finally {
            c.disconnect();
        }
    }

    private static JSONObject object(String k, Object v) { JSONObject o = new JSONObject(); put(o, k, v); return o; }
    private static void put(JSONObject o, String k, Object v) { try { o.put(k, v); } catch (JSONException e) { throw new IllegalArgumentException(e); } }

    // ---------------------------------------------------------------- views

    private void tell(String message) { if (visible) new AlertDialog.Builder(this).setMessage(message).setPositiveButton("Понятно", null).show(); }
    private void confirm(String title, String message, Runnable yes) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(message).setNegativeButton("Отмена", null).setPositiveButton("Да", (d, i) -> yes.run()).show();
    }

    private void copy(String value, boolean secret) {
        ClipData clip = ClipData.newPlainText("PhoneSwitch", value);
        if (secret) { PersistableBundle b = new PersistableBundle(); b.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true); clip.getDescription().setExtras(b); }
        getSystemService(ClipboardManager.class).setPrimaryClip(clip); // Android shows its own confirmation
    }

    /** A labelled value. Tap copies it; a secret is masked and has a button to reveal it. */
    private View row(LinearLayout box, String label, String value, boolean secret) {
        LinearLayout r = new LinearLayout(this), words = column();
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(16), dp(10), dp(8), dp(10));
        r.setMinimumHeight(dp(56));
        TextView v = text(secret ? "••••••••" : value, 16, R.color.text);
        words.addView(text(label, 14, R.color.muted));
        words.addView(v);
        r.addView(words, weight());
        if (secret) {
            Button b = button("Показать", false, null);
            b.setOnClickListener(x -> { boolean hide = b.getText().equals("Скрыть"); v.setText(hide ? "••••••••" : value); b.setText(hide ? "Показать" : "Скрыть"); });
            r.addView(b, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)));
        }
        r.setOnClickListener(x -> copy(value, secret));
        r.setContentDescription(label + (secret ? "" : ": " + value) + ". Нажмите, чтобы скопировать");
        if (box.getChildCount() > 0) {
            View line = new View(this);
            line.setBackgroundColor(getColor(R.color.line));
            box.addView(line, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        }
        box.addView(r);
        return r;
    }

    private EditText field(LinearLayout form, String label, String key, int type) {
        EditText e = new EditText(this);
        e.setInputType(type);
        e.setText(settings.optString(key));
        labelled(form, label, e);
        return e;
    }

    private Spinner choice(LinearLayout form, String label, String[] names, String[] keys, String key) {
        Spinner s = new Spinner(this);
        s.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, names));
        for (int i = 0; i < keys.length; i++) if (keys[i].equals(settings.optString(key))) s.setSelection(i);
        s.setMinimumHeight(dp(48));
        labelled(form, label, s);
        return s;
    }

    private CheckBox check(LinearLayout form, String label, String key) {
        CheckBox c = new CheckBox(this);
        c.setText(label);
        c.setTextSize(16);
        c.setMinHeight(dp(48));
        c.setChecked(settings.optString(key).equals("1"));
        form.addView(c, top(4));
        return c;
    }

    private void labelled(LinearLayout form, String label, View v) {
        TextView t = text(label, 14, R.color.muted);
        v.setId(View.generateViewId());
        t.setLabelFor(v.getId());
        form.addView(t, top(12));
        form.addView(v);
    }

    private TextView heading(String s) {
        TextView t = text(s, 16, R.color.text);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setAccessibilityHeading(true);
        LinearLayout.LayoutParams p = top(32);
        p.bottomMargin = dp(8);
        page.addView(t, p);
        return t;
    }

    private LinearLayout box() {
        LinearLayout b = column();
        GradientDrawable g = new GradientDrawable();
        g.setColor(getColor(R.color.raised));
        g.setCornerRadius(dp(8));
        g.setStroke(1, getColor(R.color.line));
        b.setBackground(g);
        return b;
    }

    private Button button(String label, boolean main, View.OnClickListener click) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(16);
        b.setMinHeight(dp(48));
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setStateListAnimator(null);
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(8));
        g.setColor(getColor(main ? R.color.accent : R.color.raised));
        g.setStroke(dp(1), getColor(main ? R.color.accent : R.color.line));
        b.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x33888888), g, null));
        int on = getColor(main ? R.color.on : R.color.accent);
        b.setTextColor(new android.content.res.ColorStateList(new int[][] {{-android.R.attr.state_enabled}, {}}, new int[] {on & 0x80ffffff, on}));
        b.setOnClickListener(click);
        return b;
    }

    private TextView text(String s, int sp, int color) { TextView t = new TextView(this); t.setText(s); t.setTextSize(sp); t.setTextColor(getColor(color)); return t; }
    private LinearLayout column() { LinearLayout l = new LinearLayout(this); l.setOrientation(LinearLayout.VERTICAL); return l; }
    private View padded(View v) { v.setPadding(dp(16), dp(16), dp(16), dp(16)); return v; }
    private View framed(View v) { LinearLayout l = column(); l.setPadding(dp(24), dp(8), dp(24), dp(8)); l.addView(v); return l; }
    private LinearLayout.LayoutParams weight() { LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1); p.setMargins(dp(2), 0, dp(2), 0); return p; }
    private LinearLayout.LayoutParams top(int dp) { LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT); p.topMargin = dp(dp); return p; }
    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
