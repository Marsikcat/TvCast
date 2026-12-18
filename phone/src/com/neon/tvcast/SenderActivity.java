package com.neon.tvcast;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import java.io.IOException;
import java.util.Map;

public final class SenderActivity extends Activity {
    private static final int CAPTURE_REQUEST = 70;
    private static final int QR_REQUEST = 71;
    private static final int CAMERA_REQUEST = 72;
    private static final int AUDIO_REQUEST = 73;
    private EditText address;
    private EditText pin;
    private TextView status;
    private String pendingAddress;
    private String pendingPin;
    private Button find;
    private Switch sound;
    private int preset;
    private LinearLayout controls;
    private LinearLayout sessionCard;
    private TextView sessionMessage;
    private Button stop;
    private android.widget.Chronometer timer;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable refreshSession = this::refreshSession;
    private CastProgress shownProgress;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(PhoneUi.BACK);
        getWindow().setNavigationBarColor(PhoneUi.BACK);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        SharedPreferences prefs = getPreferences(MODE_PRIVATE);
        if (state != null) {
            pendingAddress = state.getString("address");
            pendingPin = state.getString("pin");
        }
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(PhoneUi.BACK);
        FrameLayout content = new FrameLayout(this);
        scroll.addView(content);
        content.addView(new Horizon(this, true), new FrameLayout.LayoutParams(-1, dp(202), Gravity.TOP));
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(18), dp(18), dp(18), dp(22));
        form.setFocusableInTouchMode(true);
        int width = Math.min(getResources().getDisplayMetrics().widthPixels, dp(520));
        content.addView(form, new FrameLayout.LayoutParams(width, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        addHeader(form);
        form.addView(new android.widget.Space(this), row(dp(62), 0));

        controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        sessionCard = card();
        sessionCard.setVisibility(View.GONE);
        form.addView(sessionCard, row(-2, 0));
        timer = new android.widget.Chronometer(this);
        timer.setTextSize(36);
        timer.setTextColor(PhoneUi.ACCENT);
        timer.setGravity(Gravity.CENTER);
        timer.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        sessionCard.addView(timer, row(-2, 4));
        sessionMessage = PhoneUi.label(this, "", 16, PhoneUi.TEXT, false);
        sessionMessage.setGravity(Gravity.CENTER);
        sessionMessage.setLineSpacing(dp(6), 1f);
        sessionCard.addView(sessionMessage, row(-2, 8));
        stop = PhoneUi.button(this, "Остановить трансляцию", false);
        decorate(stop, Glyph.STOP, PhoneUi.ACCENT);
        stop.setOnClickListener(v -> stopService(new Intent(this, CaptureService.class)));
        sessionCard.addView(stop, row(dp(54), 22));

        form.addView(controls, row(-2, 0));
        Button scan = PhoneUi.button(this, "Сканировать QR с телевизора", true);
        decorate(scan, Glyph.SCAN, PhoneUi.ON_ACCENT);
        scan.setOnClickListener(v -> scanQr());
        controls.addView(scan, row(dp(58), 0));

        LinearLayout connection = card();
        controls.addView(connection, row(-2, 16));
        LinearLayout cardHeader = new LinearLayout(this);
        cardHeader.setGravity(Gravity.CENTER_VERTICAL);
        connection.addView(cardHeader, row(-2, 0));
        TextView tv = PhoneUi.label(this, "Телевизор", 19, PhoneUi.TEXT, true);
        decorate(tv, Glyph.SCREEN, PhoneUi.ACCENT);
        cardHeader.addView(tv, new LinearLayout.LayoutParams(0, -2, 1));
        find = PhoneUi.button(this, "Найти", false);
        decorate(find, Glyph.REFRESH, PhoneUi.ACCENT);
        find.setOnClickListener(v -> findTv(true));
        cardHeader.addView(find, new LinearLayout.LayoutParams(-2, dp(42)));
        status = PhoneUi.label(this, "Откройте «Экран по сети» на ТВ", 14, PhoneUi.MUTED, false);
        status.setLineSpacing(dp(2), 1f);
        connection.addView(status, row(-2, 9));

        address = field(connection, "IP-адрес телевизора", InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI, 15);
        address.setText(state == null ? prefs.getString("tv", "") : state.getString("hostField"));
        address.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_NEXT);
        decorate(address, Glyph.WIFI, PhoneUi.MUTED);
        connection.addView(PhoneUi.label(this, "Код с экрана ТВ", 14, PhoneUi.MUTED, false), row(-2, 16));
        pin = new PhoneCode(this);
        connection.addView(pin, row(dp(54), 8));
        if (state != null) pin.setText(state.getString("pinField"));
        pin.setOnEditorActionListener((view, action, event) -> {
            if (action != android.view.inputmethod.EditorInfo.IME_ACTION_DONE) return false;
            requestCapture();
            return true;
        });
        Button start = PhoneUi.button(this, "Начать трансляцию", false);
        decorate(start, Glyph.CAST, PhoneUi.ACCENT);
        start.setOnClickListener(v -> requestCapture());
        connection.addView(start, row(dp(52), 16));
        addStreamingOptions(prefs);
        setContentView(scroll);
        form.requestFocus();
        if (!CaptureService.progress().active && (state == null || address.length() == 0)) findTv(false);
    }

    private void addStreamingOptions(SharedPreferences prefs) {
        LinearLayout options = card();
        controls.addView(options, row(-2, 14));
        TextView mode = PhoneUi.label(this, "Режим трансляции", 18, PhoneUi.TEXT, true);
        decorate(mode, Glyph.VIDEO, PhoneUi.ACCENT);
        options.addView(mode, row(-2, 0));
        RadioGroup group = new RadioGroup(this);
        group.setOrientation(LinearLayout.HORIZONTAL);
        group.setPadding(dp(4), dp(4), dp(4), dp(4));
        group.setBackground(PhoneUi.shape(this, PhoneUi.FIELD, 13, PhoneUi.BORDER));
        options.addView(group, row(-2, 12));
        String[] names = { "Авто", "720p60", "720p30" };
        String[] hints = { "До 1080p и 60 кадров/с", "60 кадров/с при меньшей нагрузке на сеть",
                "30 кадров/с для экономии трафика" };
        TextView hint = PhoneUi.label(this, "", 14, PhoneUi.MUTED, false);
        options.addView(hint, row(-2, 10));
        for (int i = 0; i < names.length; i++) {
            RadioButton button = PhoneUi.choice(this, names[i]);
            button.setContentDescription(names[i] + ". " + hints[i]);
            group.addView(button, new RadioGroup.LayoutParams(0, dp(44), 1f));
        }
        preset = prefs.getInt("preset", 0);
        if (preset < 0 || preset >= names.length) preset = 0;
        group.check(group.getChildAt(preset).getId());
        hint.setText(hints[preset]);
        group.setOnCheckedChangeListener((parent, id) -> {
            int index = parent.indexOfChild(parent.findViewById(id));
            if (index < 0) return;
            preset = index;
            hint.setText(hints[index]);
            prefs.edit().putInt("preset", index).apply();
        });
        if (Build.VERSION.SDK_INT < 29) return;
        View divider = new View(this);
        divider.setBackgroundColor(PhoneUi.BORDER);
        options.addView(divider, row(dp(1), 14));
        sound = new Switch(this);
        sound.setText("Передавать звук");
        sound.setTextColor(PhoneUi.TEXT);
        sound.setTextSize(16);
        decorate(sound, Glyph.AUDIO, PhoneUi.ACCENT);
        sound.setThumbTintList(PhoneUi.toggleColors(PhoneUi.ACCENT, PhoneUi.MUTED));
        sound.setTrackTintList(PhoneUi.toggleColors(0xFF845347, PhoneUi.BORDER));
        boolean granted = checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
        sound.setChecked(prefs.getBoolean("sound", granted || !prefs.getBoolean("audioAsked", false)));
        sound.setOnCheckedChangeListener((view, enabled) -> prefs.edit()
                .putBoolean("sound", enabled).apply());
        options.addView(sound, row(dp(48), 6));
    }

    private void decorate(TextView label, int icon, int color) {
        label.setCompoundDrawables(new Glyph(icon, color, dp(21)), null, null, null);
        label.setCompoundDrawablePadding(dp(9));
    }

    private void addHeader(LinearLayout form) {
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = PhoneUi.label(this, "Экран на ТВ", 26, PhoneUi.TEXT, true);
        title.setCompoundDrawables(new Glyph(Glyph.CAST, PhoneUi.ACCENT, dp(31)), null, null, null);
        title.setCompoundDrawablePadding(dp(10));
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        android.widget.ImageButton help = new android.widget.ImageButton(this);
        help.setBackground(PhoneUi.shape(this, 0xAD171423, 24, 0x50FFEEE4));
        help.setImageDrawable(new Glyph(Glyph.HELP, PhoneUi.TEXT, dp(24)));
        help.setContentDescription("Как подключить телевизор");
        help.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle("Как подключиться")
                .setMessage("1. Подключите телефон и ТВ к одной сети. На телевизоре откройте «Экран по сети».\n\n"
                        + "2. Отсканируйте QR-код в этом приложении или введите IP-адрес и шесть цифр с телевизора.\n\n"
                        + "3. Разрешите показ экрана. Остановить трансляцию можно здесь или в уведомлении.")
                .setPositiveButton("Понятно", null).show());
        header.addView(help, new LinearLayout.LayoutParams(dp(46), dp(46)));
        form.addView(header, row(-2, 0));
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(16), dp(16), dp(16));
        card.setBackground(PhoneUi.shape(this, PhoneUi.CARD, 19, PhoneUi.BORDER));
        return card;
    }

    private LinearLayout.LayoutParams row(int height, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, height);
        params.topMargin = dp(margin);
        return params;
    }

    private int dp(int size) { return PhoneUi.dp(this, size); }

    @Override protected void onResume() {
        super.onResume();
        refreshSession();
    }

    @Override protected void onPause() {
        ui.removeCallbacks(refreshSession);
        timer.stop();
        shownProgress = null;
        super.onPause();
    }

    private void refreshSession() {
        CastProgress progress = CaptureService.progress();
        if (shownProgress != progress) {
            shownProgress = progress;
            controls.setVisibility(progress.active ? View.GONE : View.VISIBLE);
            sessionCard.setVisibility(progress.message.isEmpty() ? View.GONE : View.VISIBLE);
            sessionMessage.setText(progress.message);
            stop.setVisibility(progress.active ? View.VISIBLE : View.GONE);
            timer.setVisibility(progress.active ? View.VISIBLE : View.GONE);
            if (progress.active) {
                if (timer.getBase() != CaptureService.sessionStart()) timer.setBase(CaptureService.sessionStart());
                timer.start();
            } else {
                timer.stop();
            }
        }
        ui.postDelayed(refreshSession, 300);
    }

    private void findTv(boolean requested) {
        if (!find.isEnabled()) return;
        find.setEnabled(false);
        status.setText("Поиск телевизора в сети…");
        new Thread(() -> {
            try {
                Map<String, String> devices = Discovery.find();
                runOnUiThread(() -> showDevices(devices, requested));
            } catch (IOException error) {
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    find.setEnabled(true);
                    status.setText("Введите адрес с экрана телевизора");
                });
            }
        }, "TvCastFindTv").start();
    }

    private void showDevices(Map<String, String> devices, boolean requested) {
        if (isDestroyed() || isFinishing()) return;
        find.setEnabled(true);
        if (CaptureService.progress().active || pendingPin != null) return;
        if (devices.isEmpty()) {
            status.setText("Укажите IP-адрес с экрана телевизора");
            return;
        }
        String[] hosts = devices.keySet().toArray(new String[0]);
        if (hosts.length == 1) {
            if (requested || (!address.hasFocus() && pin.length() == 0 && !pin.hasFocus())) {
                selectTv(hosts[0], devices.get(hosts[0]));
            } else {
                status.setText("Проверьте IP-адрес с экрана ТВ");
            }
        } else if (hasWindowFocus() && (requested || address.length() == 0)) {
            String[] labels = new String[hosts.length];
            for (int i = 0; i < hosts.length; i++) labels[i] = devices.get(hosts[i]) + "  " + hosts[i];
            new AlertDialog.Builder(this).setTitle("Телевизоры в сети")
                    .setItems(labels, (dialog, index) -> selectTv(hosts[index], devices.get(hosts[index])))
                    .setNegativeButton("Отмена", null).show();
            status.setText("Выберите телевизор или введите IP-адрес");
        } else {
            status.setText("Найдено несколько ТВ. Нажмите «Найти»");
        }
    }

    private void selectTv(String host, String name) {
        address.setText(host);
        status.setText(name + " · введите код с экрана");
    }

    private EditText field(LinearLayout form, String hint, int inputType, int length) {
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setInputType(inputType);
        field.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        field.setHint(hint);
        field.setTextSize(16);
        field.setTextColor(PhoneUi.TEXT);
        field.setHintTextColor(PhoneUi.MUTED);
        field.setBackground(PhoneUi.shape(this, PhoneUi.FIELD, 11, PhoneUi.BORDER));
        field.setPadding(dp(14), 0, dp(14), 0);
        if (inputType == InputType.TYPE_CLASS_NUMBER) {
            field.setTypeface(Typeface.MONOSPACE);
        }
        field.setFilters(new InputFilter[] { new InputFilter.LengthFilter(length) });
        form.addView(field, row(dp(52), 10));
        return field;
    }

    private void requestCapture() {
        String host = address.getText().toString().trim();
        String code = pin.getText().toString().trim();
        if (!Pairing.isV4(host)) {
            address.requestFocus();
            address.setError("Введите IP-адрес с экрана ТВ");
            return;
        }
        if (!code.matches("[0-9]{6}")) {
            pin.requestFocus();
            android.widget.Toast.makeText(this, "Введите все шесть цифр с экрана ТВ", android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        pendingAddress = host;
        pendingPin = code;
        if (sound != null && sound.isChecked()
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("audioAsked", true).apply();
            requestPermissions(new String[] { Manifest.permission.RECORD_AUDIO }, AUDIO_REQUEST);
        } else {
            requestProjection();
        }
    }

    private void requestProjection() {
        MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
        startActivityForResult(manager.createScreenCaptureIntent(), CAPTURE_REQUEST);
    }

    private void scanQr() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] { Manifest.permission.CAMERA }, CAMERA_REQUEST);
        } else {
            startActivityForResult(new Intent(this, QrScannerActivity.class), QR_REQUEST);
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == AUDIO_REQUEST) {
            if (sound != null && (results.length == 0 || results[0] != PackageManager.PERMISSION_GRANTED)) {
                sound.setChecked(false);
                android.widget.Toast.makeText(this, "Без разрешения будет передаваться только экран",
                        android.widget.Toast.LENGTH_LONG).show();
            }
            if (pendingAddress != null && pendingPin != null) requestProjection();
            return;
        }
        if (request != CAMERA_REQUEST) return;
        if (results.length == 1 && results[0] == PackageManager.PERMISSION_GRANTED) {
            scanQr();
        } else {
            status.setText("Адрес и код с ТВ можно ввести вручную");
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("address", pendingAddress);
        state.putString("pin", pendingPin);
        state.putString("hostField", address.getText().toString());
        state.putString("pinField", pin.getText().toString());
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == QR_REQUEST && result == RESULT_OK && data != null) {
            String payload = data.getStringExtra("pairing");
            Pairing pairing = payload == null ? null : Pairing.decode(payload);
            if (pairing != null) {
                address.setText(pairing.host);
                pin.setText(pairing.pin);
                requestCapture();
            }
            return;
        }
        if (request != CAPTURE_REQUEST) return;
        if (result != RESULT_OK || data == null || pendingAddress == null || pendingPin == null) {
            pendingPin = null;
            pendingAddress = null;
            status.setText("Разрешение на захват экрана не получено");
            return;
        }
        DisplayMetrics display = new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(display);
        if (Build.VERSION.SDK_INT >= 30) {
            android.graphics.Rect bounds = getWindowManager().getMaximumWindowMetrics().getBounds();
            display.widthPixels = bounds.width();
            display.heightPixels = bounds.height();
        }
        getPreferences(MODE_PRIVATE).edit().putString("tv", pendingAddress).apply();
        Intent begin = new Intent(this, CaptureService.class);
        begin.putExtra("host", pendingAddress);
        begin.putExtra("pin", pendingPin);
        pendingPin = null;
        pendingAddress = null;
        begin.putExtra("preset", preset);
        begin.putExtra("audio", sound != null && sound.isChecked());
        begin.putExtra("permission", data);
        begin.putExtra("result", result);
        begin.putExtra("width", display.widthPixels);
        begin.putExtra("height", display.heightPixels);
        begin.putExtra("dpi", display.densityDpi);
        pin.setText("");
        startForegroundService(begin);
        status.setText("Для нового подключения введите код с ТВ");
    }

}
