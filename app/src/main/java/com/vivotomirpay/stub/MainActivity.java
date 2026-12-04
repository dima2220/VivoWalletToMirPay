package com.vivotomirpay.stub;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import rikka.shizuku.Shizuku;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Главное окно настроек — Material You (Material 3), редизайн 2.5.
 *
 * ДВЕ вкладки вместо четырёх:
 *   «Действия» — hero-карточка действия двойного нажатия с кнопкой
 *   «Запустить сейчас», пресеты-чипы, экран блокировки, меню действий, журнал;
 *   «Настройки» — Shizuku, обработчик кнопки питания, вибрация, VPN,
 *   ассистент, о программе.
 *
 * Крупные элементы: кнопки от 48 dp, чипы 13.5 sp, строки списков от 52 dp.
 * Цвета — динамические (Material You) на Android 12+ через Ui, статичные M3 —
 * на старых. Все строки — в ресурсах: values (русский) + values-en (английский).
 */
public class MainActivity extends Activity
        implements Shizuku.OnRequestPermissionResultListener {

    private Ui ui;

    /** Панель вкладок и страницы (редизайн 2.5: две вкладки). */
    private LinearLayout tabBar;
    private final List<View> tabPages = new ArrayList<>();
    private final List<LinearLayout> tabHeaders = new ArrayList<>();
    /** Статус Shizuku (вкладка «Настройки»). */
    private TextView shizukuStatusView;
    private Shizuku.OnBinderReceivedListener binderReceivedListener;
    private Shizuku.OnBinderDeadListener binderDeadListener;

    private TextView statusPill;
    private TextView handlerDetails;
    private TextView mainActionTitle;
    private TextView mainActionSubtitle;
    private ImageView mainActionIcon;
    private TextView lockChipTorch;
    private TextView lockChipCamera;
    private TextView[] patternChipViews;
    private TextView[] vpnChipViews;
    private TextView lockSwitchHint;
    private TextView vibrateDurationLabel;
    private TextView vpnStatusLine;
    private TextView assistantStatusView;
    private TextView logTextView;
    private TextView menuSummaryView;
    private String currentDefaultSwipePkg = null;

    private AlertDialog currentDialog;
    /** true после успешного buildUi — в безопасном режиме onResume ничего не трогает. */
    private boolean uiReady = false;

    // Чипы-пресеты действия и их id — для обновления подсветки при смене выбора
    // (иначе после выбора нового действия чип продолжает подсвечивать прошлое).
    private final List<TextView> presetChipViews = new ArrayList<>();
    private final List<String> presetChipIds = new ArrayList<>();

    /** Колбэк выбора действия из пикера. */
    private interface OnActionPicked {
        void onPicked(String actionId);
    }

    /** Псевдо-id ячейки «Ярлык приложения» в пикере (не действие). */
    private static final String PICKER_SHORTCUT_CELL = "picker:shortcut_cell";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Ловушка падений: стек сохраняется в crash_last.txt и показывается
        // в журнале на вкладке «Действия» — причину видно без logcat.
        CrashReporter.install(this);
        try {
            ui = new Ui(this);
            buildUi();
        } catch (Throwable t) {
            // Безопасный режим: вместо вечного вылета открываем экран с ошибкой.
            CrashReporter.append(this, "startup", t);
            buildEmergencyUi(t);
            return;
        }
        // Слушатели Shizuku: обновляем статус, когда сервер появляется/исчезает
        // и когда пользователь отвечает на диалог разрешения. Регистрация обёрнута
        // в try/catch: если окружение Shizuku недоступно (приложение Shizuku
        // снесено или остановлено, binder-механика сломана), это не должно
        // убивать приложение — статус просто не будет обновляться живьём.
        try {
            Shizuku.addRequestPermissionResultListener(this);
            binderReceivedListener = () -> runOnUiThread(this::refreshAllStates);
            binderDeadListener = () -> runOnUiThread(this::refreshAllStates);
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener);
            Shizuku.addBinderDeadListener(binderDeadListener);
        } catch (Throwable t) {
            CrashReporter.append(this, "shizuku-reg", t);
        }
    }

    @Override
    protected void onDestroy() {
        try {
            Shizuku.removeRequestPermissionResultListener(this);
            if (binderReceivedListener != null) {
                Shizuku.removeBinderReceivedListener(binderReceivedListener);
            }
            if (binderDeadListener != null) {
                Shizuku.removeBinderDeadListener(binderDeadListener);
            }
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionResult(int requestCode, int grantResult) {
        if (!uiReady) return;
        refreshAllStates();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!uiReady) return; // безопасный режим — основных экранов нет
        refreshAllStates();
    }

    // =========================================================================
    // Построение UI
    // =========================================================================

    private void buildUi() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(ui.c(Ui.SURFACE));

        // --- Верхняя панель: бейдж-иконка + название + чип версии ----------
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        int tbPad = (int) ui.dp(18);
        topBar.setPadding(tbPad, (int) ui.dp(14), tbPad, (int) ui.dp(8));

        LinearLayout badgeTile = new LinearLayout(this);
        badgeTile.setGravity(Gravity.CENTER);
        badgeTile.setBackground(ui.rounded(ui.c(Ui.PRIMARY_CONTAINER), 14));
        int bp = (int) ui.dp(6);
        badgeTile.setPadding(bp, bp, bp, bp);
        ImageView appBadge = new ImageView(this);
        try {
            appBadge.setImageDrawable(getPackageManager()
                    .getApplicationIcon(getPackageName()));
        } catch (Exception e) {
            appBadge.setImageResource(R.drawable.ic_launcher);
        }
        badgeTile.addView(appBadge, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        topBar.addView(badgeTile, new LinearLayout.LayoutParams(
                (int) ui.dp(38), (int) ui.dp(38)));

        TextView title = new TextView(this);
        title.setText(getString(R.string.header_title));
        title.setTextColor(ui.c(Ui.ON_SURFACE));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        title.setTypeface(ui.medium());
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.leftMargin = (int) ui.dp(12);
        topBar.addView(title, titleLp);

        TextView versionChip = new TextView(this);
        versionChip.setText(appVersion());
        versionChip.setTextColor(ui.c(Ui.PRIMARY));
        versionChip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        versionChip.setTypeface(ui.medium());
        versionChip.setBackground(ui.roundedStroke(ui.alpha(Ui.SURFACE_HIGH, 0xCC), 99,
                ui.c(Ui.OUTLINE), 1));
        int vpad = (int) ui.dp(10);
        versionChip.setPadding(vpad, (int) ui.dp(4), vpad, (int) ui.dp(4));
        topBar.addView(versionChip, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        page.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // --- Статус-пилюля обработчика: важна всегда, висит над обеими вкладками
        statusPill = new TextView(this);
        statusPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusPill.setTypeface(ui.medium());
        statusPill.setPadding((int) ui.dp(16), (int) ui.dp(11), (int) ui.dp(16), (int) ui.dp(11));
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pillLp.leftMargin = (int) ui.dp(16);
        pillLp.rightMargin = (int) ui.dp(16);
        pillLp.bottomMargin = (int) ui.dp(10);
        page.addView(statusPill, pillLp);

        // --- Страницы вкладок ----------------------------------------------
        android.widget.FrameLayout pager = new android.widget.FrameLayout(this);
        for (int i = 0; i < 2; i++) {
            ScrollView sv = new ScrollView(this);
            sv.setFillViewport(true);
            sv.setVerticalScrollBarEnabled(false);
            sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
            LinearLayout content = new LinearLayout(this);
            content.setOrientation(LinearLayout.VERTICAL);
            int pad = (int) ui.dp(16);
            content.setPadding(pad, (int) ui.dp(2), pad, (int) ui.dp(24));
            try {
                if (i == 0) buildActionsTab(content);
                else buildSettingsTab(content);
            } catch (Throwable t) {
                // Одна сломанная вкладка не роняет приложение — показываем причину.
                CrashReporter.append(this, "tab#" + i, t);
                TextView err = new TextView(this);
                err.setText(getString(R.string.tab_error_fmt,
                        t.getClass().getSimpleName() + ": " + t.getMessage()));
                err.setTextColor(0xFFB3261E);
                err.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                err.setPadding(0, (int) ui.dp(16), 0, 0);
                content.addView(err);
            }
            sv.addView(content);
            sv.setVisibility(i == 0 ? View.VISIBLE : View.GONE);
            tabPages.add(sv);
            pager.addView(sv, new android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
        }
        page.addView(pager, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // --- Нижняя навигация (Material 3 navigation bar) --------------------
        View navDivider = new View(this);
        navDivider.setBackgroundColor(ui.alpha(Ui.OUTLINE, 0x3C));
        page.addView(navDivider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, (int) ui.dp(1))));

        tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setBackgroundColor(ui.c(Ui.CARD));
        tabBar.setPadding((int) ui.dp(6), (int) ui.dp(6), (int) ui.dp(6), (int) ui.dp(4));
        String[] tabTitles = {
                getString(R.string.tab_actions),
                getString(R.string.tab_settings)
        };
        int[] tabIcons = {
                R.drawable.ic_action_bolt,
                R.drawable.ic_action_settings
        };
        for (int i = 0; i < tabTitles.length; i++) {
            LinearLayout cell = makeTabCell(tabTitles[i], tabIcons[i], i);
            tabHeaders.add(cell);
            tabBar.addView(cell, new LinearLayout.LayoutParams(
                    0, (int) ui.dp(64), 1f));
        }
        page.addView(tabBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(page);
        selectTab(0);
        uiReady = true;
    }

    /** Экран безопасного режима: приложение открывается и показывает причину сбоя.
     *  Намеренно не использует Ui — он может быть не создан. */
    private void buildEmergencyUi(Throwable t) {
        float d = getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFFFDFBFF);
        int p = Math.round(20 * d);
        root.setPadding(p, Math.round(28 * d), p, p);

        TextView head = new TextView(this);
        head.setText(getString(R.string.emergency_title));
        head.setTextColor(0xFFB3261E);
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        head.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        root.addView(head);

        TextView hint = new TextView(this);
        hint.setText(getString(R.string.emergency_hint));
        hint.setTextColor(0xFF49454F);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        hint.setPadding(0, Math.round(12 * d), 0, 0);
        root.addView(hint);

        TextView trace = new TextView(this);
        String stored = CrashReporter.lastTrace(this);
        String body = android.util.Log.getStackTraceString(t);
        trace.setText(stored.isEmpty() ? body : body + "\n\n— — —\n" + stored);
        trace.setTextColor(0xFF1C1B1F);
        trace.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        trace.setTextIsSelectable(true);
        root.addView(trace, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        setContentView(sv);
    }

    // =========================================================================
    // Вкладка «Действия»: hero-действие, пресеты, локскрин, меню, журнал
    // =========================================================================

    private void buildActionsTab(LinearLayout root) {
        // --- Hero-карточка действия двойного нажатия -------------------------
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setBackground(ui.rounded(ui.c(Ui.PRIMARY), 26));
        int hp = (int) ui.dp(18);
        hero.setPadding(hp, hp, hp, hp);

        TextView heroLabel = new TextView(this);
        heroLabel.setText(getString(R.string.hero_label).toUpperCase(Locale.getDefault()));
        heroLabel.setTextColor(ui.alpha(Ui.ON_PRIMARY, 0xC0));
        heroLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        heroLabel.setTypeface(ui.medium());
        heroLabel.setLetterSpacing(0.08f);
        hero.addView(heroLabel);

        LinearLayout mainRow = targetActionRow();
        hero.addView(mainRow);
        mainRow.setOnClickListener(v -> showActionPicker(
                getString(R.string.picker_title_main),
                PrefsHelper.getTargetPackage(MainActivity.this),
                picked -> {
                    PrefsHelper.setTargetPackage(MainActivity.this, picked);
                    refreshAllStates();
                }));

        android.widget.Button runNow = buttonHeroAction(getString(R.string.btn_run_now));
        runNow.setOnClickListener(v -> runCurrentActionNow());
        LinearLayout.LayoutParams runLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        runLp.topMargin = (int) ui.dp(14);
        hero.addView(runNow, runLp);
        root.addView(hero, cardMargin());

        // --- Пресеты ----------------------------------------------------------
        LinearLayout presetsCard = card();
        presetsCard.addView(sectionHeader(R.drawable.ic_action_app, getString(R.string.card_action_title)));
        presetsCard.addView(chipsRow(new String[]{
                getString(R.string.preset_mirpay),
                getString(R.string.preset_wallet)
        }, new String[]{
                "ru.nspk.mirpay", "com.vivo.wallet"
        }, 0));
        presetsCard.addView(chipsRow(new String[]{
                getString(R.string.preset_torch),
                getString(R.string.preset_camera),
                getString(R.string.preset_vpn),
                getString(R.string.preset_cts),
                getString(R.string.preset_menu)
        }, new String[]{
                PrefsHelper.SPECIAL_TORCH,
                PrefsHelper.SPECIAL_CAMERA,
                PrefsHelper.SPECIAL_VPN,
                PrefsHelper.SPECIAL_CIRCLE_TO_SEARCH,
                PrefsHelper.SPECIAL_MENU
        }, (int) ui.dp(8)));
        presetsCard.addView(hint(getString(R.string.card_action_hint)), hintLp());
        root.addView(presetsCard, cardMargin());

        // --- Экран блокировки ---------------------------------------------------
        // На заблокированном экране — только фонарик или камера.
        LinearLayout lockCard = card();
        lockCard.addView(sectionHeader(R.drawable.ic_action_lock, getString(R.string.card_lock_title)));

        Switch lockSwitch = makeSwitch(getString(R.string.switch_lock),
                PrefsHelper.isLockscreenEnabled(this));
        lockSwitch.setOnCheckedChangeListener((b, checked) -> {
            PrefsHelper.setLockscreenEnabled(MainActivity.this, checked);
            refreshAllStates();
        });
        lockCard.addView(lockSwitch, switchLp());

        lockSwitchHint = hint("");
        lockCard.addView(lockSwitchHint, hintLp());

        lockCard.addView(targetLabel(getString(R.string.lock_action_label)));
        lockCard.addView(lockChips());
        root.addView(lockCard, cardMargin());

        // --- Меню действий --------------------------------------------------------
        LinearLayout menuCard = card();
        menuCard.addView(sectionHeader(R.drawable.ic_action_menu, getString(R.string.card_menu_title)));
        menuSummaryView = new TextView(this);
        menuSummaryView.setTextColor(ui.c(Ui.ON_SURFACE));
        menuSummaryView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        menuCard.addView(menuSummaryView, rowMargin());

        LinearLayout menuBtnRow = new LinearLayout(this);
        menuBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        android.widget.Button previewBtn = buttonTonal(getString(R.string.btn_menu_preview));
        previewBtn.setOnClickListener(v -> {
            try {
                startActivity(new Intent(this, MenuActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION));
            } catch (Exception ignored) {
            }
        });
        menuBtnRow.addView(previewBtn, halfWeight(true));
        android.widget.Button editBtn = buttonPrimary(getString(R.string.btn_menu_edit));
        editBtn.setOnClickListener(v -> {
            try {
                startActivity(new Intent(this, MenuEditorActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION));
            } catch (Exception ignored) {
            }
        });
        menuBtnRow.addView(editBtn, halfWeight(false));
        menuCard.addView(menuBtnRow, rowMargin());
        root.addView(menuCard, cardMargin());

        // --- Журнал --------------------------------------------------------------
        LinearLayout logCard = card();
        logCard.addView(sectionHeader(R.drawable.ic_action_log, getString(R.string.card_log_title)));

        logTextView = new TextView(this);
        logTextView.setTextColor(ui.c(Ui.ON_SURFACE_VARIANT));
        logTextView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        logTextView.setTypeface(Typeface.MONOSPACE);
        logTextView.setBackground(ui.rounded(ui.alpha(Ui.SURFACE_HIGH, 0x66), 16));
        int pLog = (int) ui.dp(14);
        logTextView.setPadding(pLog, pLog, pLog, pLog);
        LinearLayout.LayoutParams logLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        logLp.topMargin = (int) ui.dp(8);
        logCard.addView(logTextView, logLp);

        android.widget.Button diagBtn = buttonTonal(getString(R.string.btn_shortcut_diag));
        diagBtn.setOnClickListener(v -> runShortcutDiagnostics());
        logCard.addView(diagBtn, rowMargin());
        logCard.addView(hint(getString(R.string.btn_shortcut_diag_hint)), hintLp());

        android.widget.Button clearLogBtn = buttonOutline(getString(R.string.btn_log_clear));
        clearLogBtn.setOnClickListener(v -> {
            PrefsHelper.clearTriggerLog(MainActivity.this);
            refreshAllStates();
        });
        LinearLayout.LayoutParams clearLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clearLp.topMargin = (int) ui.dp(10);
        logCard.addView(clearLogBtn, clearLp);
        root.addView(logCard, cardMargin());
    }

    /**
     * Диагностика ярлыка: запускает назначенный ярлык (главное действие или
     * первый ярлык меню) тем же каскадом, что и двойное нажатие кнопки, и
     * показывает пошаговый отчёт в диалоге: состояние Shizuku, привязка
     * UserService, состояние ярлыка в системе, результат каждого способа
     * запуска с временем и итог. Так тихий отказ («ошибок нет, ярлык не
     * запускается») становится видимым без logcat — по одному экрану.
     */
    private void runShortcutDiagnostics() {
        String actionId = null;
        String main = PrefsHelper.getTargetPackage(this);
        if (main != null && main.startsWith(PrefsHelper.SPECIAL_SHORTCUT_PREFIX)) {
            actionId = main;
        } else {
            try {
                org.json.JSONArray arr = PrefsHelper.getMenuItems(this);
                for (int i = 0; i < arr.length(); i++) {
                    String a = arr.optString(i, "").trim();
                    if (a.startsWith(PrefsHelper.SPECIAL_SHORTCUT_PREFIX)) {
                        actionId = a;
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (actionId == null) {
            try {
                android.widget.Toast.makeText(this, getString(R.string.diag_no_shortcut),
                        android.widget.Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) {
            }
            return;
        }
        final String chosen = actionId;
        try {
            android.widget.Toast.makeText(this, getString(R.string.diag_running),
                    android.widget.Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
        new Thread(() -> {
            String status = "";
            try {
                status = ActionRunner.runAction(this, chosen, null);
            } catch (Throwable ignored) {
            }
            String report = ShortcutAction.lastStepReport();
            String journal = status == null ? "" : status;
            final String text = (report == null || report.isEmpty() ? "" : report + "\n\n")
                    + (journal.isEmpty() ? "" : getString(R.string.diag_final, journal));
            runOnUiThread(() -> {
                try {
                    TextView tv = new TextView(this);
                    tv.setText(text);
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                    tv.setTypeface(Typeface.MONOSPACE);
                    int p = (int) ui.dp(16);
                    tv.setPadding(p, p, p, p);
                    android.widget.ScrollView sc = new android.widget.ScrollView(this);
                    sc.addView(tv);
                    new AlertDialog.Builder(this)
                            .setTitle(getString(R.string.diag_title))
                            .setView(sc)
                            .setPositiveButton(android.R.string.ok, null)
                            .show();
                } catch (Throwable ignored) {
                }
                refreshAllStates();
            });
        }, "dpk-diag").start();
    }

    // =========================================================================
    // Вкладка «Настройки»: Shizuku, обработчик, вибрация, VPN, ассистент, о программе
    // =========================================================================

    private void buildSettingsTab(LinearLayout root) {
        // --- Карточка: Shizuku ------------------------------------------------
        LinearLayout shizukuCard = card();
        shizukuCard.addView(sectionHeader(R.drawable.ic_action_search, getString(R.string.card_shizuku_title)));
        shizukuStatusView = new TextView(this);
        shizukuStatusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        shizukuStatusView.setPadding((int) ui.dp(2), (int) ui.dp(2), (int) ui.dp(2), (int) ui.dp(12));
        shizukuCard.addView(shizukuStatusView);

        LinearLayout shRow = new LinearLayout(this);
        shRow.setOrientation(LinearLayout.HORIZONTAL);
        android.widget.Button openBtn = buttonOutline(getString(R.string.btn_shizuku_open));
        openBtn.setOnClickListener(v -> {
            if (!ShizukuHelper.launchShizukuApp(MainActivity.this)) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW,
                            Uri.parse("https://shizuku.rikka.app/"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (Exception ignored) {
                }
            }
        });
        shRow.addView(openBtn, halfWeight(true));
        android.widget.Button grantBtn = buttonPrimary(getString(R.string.btn_shizuku_grant));
        grantBtn.setOnClickListener(v -> ShizukuHelper.requestPermission(MainActivity.this));
        shRow.addView(grantBtn, halfWeight(false));
        shizukuCard.addView(shRow, rowMargin());

        android.widget.Button fixBtn = buttonTonal(getString(R.string.btn_shizuku_fix));
        fixBtn.setOnClickListener(v -> runAssistantFix());
        shizukuCard.addView(fixBtn, rowMargin());
        shizukuCard.addView(hint(getString(R.string.shizuku_fix_hint)), hintLp());
        root.addView(shizukuCard, cardMargin());

        // --- Карточка: обработчик кнопки питания -------------------------------
        LinearLayout handlerCard = card();
        handlerCard.addView(sectionHeader(R.drawable.ic_action_bolt, getString(R.string.card_handler_title)));
        handlerDetails = new TextView(this);
        handlerDetails.setTextColor(ui.c(Ui.ON_SURFACE_VARIANT));
        handlerDetails.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        handlerDetails.setPadding((int) ui.dp(2), (int) ui.dp(4), (int) ui.dp(2), (int) ui.dp(12));
        handlerCard.addView(handlerDetails);

        android.widget.Button testBtn = buttonPrimary(getString(R.string.btn_test));
        testBtn.setOnClickListener(v -> {
            Intent test = new Intent(MainActivity.this, SwipeEntryActivity.class);
            test.setAction(SwipeEntryActivity.ACTION_VIVO_SWIPE);
            test.putExtra("lb_from", "2");
            startActivity(test);
        });
        handlerCard.addView(testBtn, rowMargin());
        handlerCard.addView(hint(getString(R.string.btn_test_hint)), hintLp());

        android.widget.Button resolveBtn = buttonTonal(getString(R.string.btn_resolve));
        resolveBtn.setOnClickListener(v -> triggerVivoSwipeIntent());
        handlerCard.addView(resolveBtn, rowMargin());
        handlerCard.addView(hint(getString(R.string.btn_resolve_hint)), hintLp());

        android.widget.Button infoBtn = buttonOutline(getString(R.string.btn_appinfo));
        infoBtn.setOnClickListener(v -> {
            String pkg = currentDefaultSwipePkg != null ? currentDefaultSwipePkg : getPackageName();
            openAppDetails(pkg);
        });
        handlerCard.addView(infoBtn, rowMargin());
        handlerCard.addView(hint(getString(R.string.btn_appinfo_hint)), hintLp());
        root.addView(handlerCard, cardMargin());

        // --- Карточка: вибрация -----------------------------------------------
        LinearLayout vibCard = card();
        vibCard.addView(sectionHeader(R.drawable.ic_action_vibrate, getString(R.string.card_vibration_title)));

        Switch vibSwitch = makeSwitch(getString(R.string.switch_vibrate),
                PrefsHelper.isVibrateEnabled(this));
        vibSwitch.setOnCheckedChangeListener((b, checked) -> {
            PrefsHelper.setVibrateEnabled(MainActivity.this, checked);
            Vibe.trigger(MainActivity.this);
            refreshAllStates();
        });
        vibCard.addView(vibSwitch, switchLp());

        vibrateDurationLabel = new TextView(this);
        vibrateDurationLabel.setTextColor(ui.c(Ui.ON_SURFACE_VARIANT));
        vibrateDurationLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        vibCard.addView(vibrateDurationLabel);

        SeekBar seek = new SeekBar(this);
        seek.setMax(480); // 20..500 мс
        seek.setProgress(PrefsHelper.getVibrateDurationMs(this) - 20);
        seek.getThumb().setColorFilter(ui.c(Ui.PRIMARY), android.graphics.PorterDuff.Mode.SRC_IN);
        seek.getProgressDrawable().setColorFilter(ui.c(Ui.PRIMARY), android.graphics.PorterDuff.Mode.SRC_IN);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                int ms = progress + 20;
                PrefsHelper.setVibrateDurationMs(MainActivity.this, ms);
                updateVibrateDurationLabel();
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {
            }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                Vibe.trigger(MainActivity.this);
            }
        });
        LinearLayout.LayoutParams seekLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        seekLp.topMargin = (int) ui.dp(2);
        vibCard.addView(seek, seekLp);

        TextView patternLabel = new TextView(this);
        patternLabel.setText(getString(R.string.vibrate_pattern_label));
        patternLabel.setTextColor(ui.c(Ui.ON_SURFACE_VARIANT));
        patternLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        LinearLayout.LayoutParams patternLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        patternLp.topMargin = (int) ui.dp(10);
        patternLp.bottomMargin = (int) ui.dp(6);
        vibCard.addView(patternLabel, patternLp);

        vibCard.addView(patternChips());
        root.addView(vibCard, cardMargin());

        // --- Карточка: VPN -----------------------------------------------------
        LinearLayout vpnCard = card();
        vpnCard.addView(sectionHeader(R.drawable.ic_action_vpn, getString(R.string.card_vpn_title)));

        vpnCard.addView(vpnClientChips());
        vpnStatusLine = new TextView(this);
        vpnStatusLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        vpnStatusLine.setPadding((int) ui.dp(2), (int) ui.dp(8), (int) ui.dp(2), 0);
        vpnCard.addView(vpnStatusLine);
        vpnCard.addView(hint(getString(R.string.card_vpn_hint)), hintLp());
        root.addView(vpnCard, cardMargin());

        // --- Карточка: ассистент ------------------------------------------------
        LinearLayout assistCard = card();
        assistCard.addView(sectionHeader(R.drawable.ic_action_assistant, getString(R.string.card_assistant_title)));
        assistantStatusView = new TextView(this);
        assistantStatusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        assistantStatusView.setPadding((int) ui.dp(2), 0, (int) ui.dp(2), (int) ui.dp(10));
        assistCard.addView(assistantStatusView);

        android.widget.Button assistantBtn = buttonOutline(getString(R.string.btn_assistant));
        assistantBtn.setOnClickListener(v -> openDefaultAssistantSettings());
        assistCard.addView(assistantBtn, rowMargin());
        assistCard.addView(hint(getString(R.string.assistant_hint)), hintLp());
        root.addView(assistCard, cardMargin());

        // --- Карточка: о программе ----------------------------------------------
        LinearLayout aboutCard = card();
        aboutCard.addView(sectionHeader(R.drawable.ic_action_app, getString(R.string.about_title)));
        aboutCard.addView(hint(getString(R.string.about_body)), hintLp());

        android.widget.Button ghBtn = buttonOutline(getString(R.string.about_github_btn));
        ghBtn.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://github.com/dima2220/VivoWalletToMirPay"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception ignored) {
            }
        });
        aboutCard.addView(ghBtn, rowMargin());
        aboutCard.addView(hint(getString(R.string.about_license)), hintLp());
        root.addView(aboutCard, cardMargin());
    }

    /** «Починить ассистента» — пишет сервис Google в secure settings через Shizuku. */
    private void runAssistantFix() {
        if (!ShizukuHelper.isUsable()) {
            android.widget.Toast.makeText(this,
                    R.string.shizuku_need_access, android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        android.widget.Toast.makeText(this,
                R.string.shizuku_fix_started, android.widget.Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            final ShizukuHelper.ShellResult r = ShizukuHelper.fixAssistant();
            runOnUiThread(() -> {
                android.widget.Toast.makeText(this,
                        r.ok() && r.stdErr.isEmpty()
                                ? R.string.shizuku_fix_ok : R.string.shizuku_fix_fail,
                        android.widget.Toast.LENGTH_LONG).show();
                refreshAllStates();
            });
        }, "fix-assistant").start();
    }

    /**
     * Кнопка «Запустить сейчас» в hero-карточке: выполняет выбранное действие
     * тем же ActionRunner, что и двойное нажатие, и показывает итог всплывашкой.
     * Контекст — активность (она видима), поэтому и «скриншот → Lens», и
     * прямые запуски активностей ярлыков разрешены системой.
     */
    private void runCurrentActionNow() {
        final String actionId = PrefsHelper.getTargetPackage(this);
        if (actionId == null || actionId.trim().isEmpty()) {
            android.widget.Toast.makeText(this,
                    R.string.action_none_selected, android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        new Thread(() -> {
            final String status = ActionRunner.runAction(MainActivity.this, actionId, null);
            runOnUiThread(() -> android.widget.Toast.makeText(MainActivity.this,
                    status, android.widget.Toast.LENGTH_LONG).show());
        }, "dpk-test").start();
    }

    private String appVersion() {
        try {
            return getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    // =========================================================================
    // Панель вкладок
    // =========================================================================

    /** Ячейка нижней навигации: пилюля-индикатор вокруг иконки + подпись (M3). */
    private LinearLayout makeTabCell(String title, int iconRes, final int index) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER);
        cell.setClickable(true);

        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER);
        pill.setPadding((int) ui.dp(22), (int) ui.dp(5), (int) ui.dp(22), (int) ui.dp(5));
        ImageView iv = new ImageView(this);
        iv.setImageResource(iconRes);
        iv.setColorFilter(ui.c(Ui.ON_SURFACE_VARIANT), android.graphics.PorterDuff.Mode.SRC_IN);
        pill.addView(iv, new LinearLayout.LayoutParams((int) ui.dp(24), (int) ui.dp(24)));
        // Явное центрирование пилюли и подписи по горизонтали: подпись получает
        // всю ширину ячейки и центрирует текст сама — иначе на части прошивок
        // подпись съезжает относительно иконки.
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pillLp.gravity = Gravity.CENTER_HORIZONTAL;
        cell.addView(pill, pillLp);

        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTextColor(ui.c(Ui.ON_SURFACE_VARIANT));
        tv.setPadding(0, (int) ui.dp(4), 0, 0);
        tv.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.addView(tv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        cell.setOnClickListener(v -> selectTab(index));
        return cell;
    }

    /** Переключение вкладок: страницы GONE/VISIBLE + стиль ячейки навигации. */
    private void selectTab(int index) {
        for (int i = 0; i < tabPages.size(); i++) {
            tabPages.get(i).setVisibility(i == index ? View.VISIBLE : View.GONE);
        }
        for (int i = 0; i < tabHeaders.size(); i++) {
            LinearLayout cell = tabHeaders.get(i);
            boolean sel = i == index;
            LinearLayout pill = (LinearLayout) cell.getChildAt(0);
            ImageView iv = (ImageView) pill.getChildAt(0);
            TextView tv = (TextView) cell.getChildAt(1);
            if (sel) {
                pill.setBackground(ui.rounded(ui.c(Ui.PRIMARY_CONTAINER), 18));
                iv.setColorFilter(ui.c(Ui.ON_PRIMARY_CONTAINER),
                        android.graphics.PorterDuff.Mode.SRC_IN);
                tv.setTextColor(ui.c(Ui.PRIMARY));
                tv.setTypeface(ui.medium());
            } else {
                pill.setBackground(null);
                iv.setColorFilter(ui.c(Ui.ON_SURFACE_VARIANT),
                        android.graphics.PorterDuff.Mode.SRC_IN);
                tv.setTextColor(ui.c(Ui.ON_SURFACE_VARIANT));
                tv.setTypeface(Typeface.DEFAULT);
            }
        }
    }

    // =========================================================================
    // Обновление состояний
    // =========================================================================

    private void refreshAllStates() {
        // Страховка: слушатели Shizuku могут дернуть обновление синхронно прямо
        // из onCreate (sticky) — до/вместо полноценной вкладки. Не падаем, если
        // хоть что-то из базовых видов не построилось.
        if (!uiReady || mainActionTitle == null || statusPill == null || logTextView == null) return;
        PackageManager pm = getPackageManager();
        Intent testIntent = new Intent(SwipeEntryActivity.ACTION_VIVO_SWIPE);
        testIntent.addCategory(Intent.CATEGORY_DEFAULT);
        Intent baseappIntent = new Intent(SwipeEntryActivity.ACTION_VIVO_SWIPE_BASEAPP);
        baseappIntent.addCategory(Intent.CATEGORY_DEFAULT);

        // Новые OriginOS (iQOO Neo 10 и др.) посылают NFC_BASEAPP_SWIPE_ACTIVITY,
        // старые — NFC_BUS_SWINGSPLASH. Дефолтный обработчик ищем по новому
        // action с откатом к старому.
        ResolveInfo defaultRi = pm.resolveActivity(baseappIntent, PackageManager.MATCH_DEFAULT_ONLY);
        if (defaultRi == null) {
            defaultRi = pm.resolveActivity(testIntent, PackageManager.MATCH_DEFAULT_ONLY);
        }
        // Обработчики обоих action, объединённо и без дубликатов.
        Map<ComponentName, ResolveInfo> handlers = new LinkedHashMap<>();
        for (Intent intent : new Intent[]{testIntent, baseappIntent}) {
            for (ResolveInfo ri : pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)) {
                if (ri.activityInfo != null) {
                    handlers.put(new ComponentName(
                            ri.activityInfo.packageName, ri.activityInfo.name), ri);
                }
            }
        }
        List<ResolveInfo> allHandlers = new ArrayList<>(handlers.values());

        currentDefaultSwipePkg = null;
        boolean ourAppIsDefault = false;
        if (defaultRi != null && defaultRi.activityInfo != null) {
            String defPkg = defaultRi.activityInfo.packageName;
            if (!"android".equals(defPkg) && !defPkg.toLowerCase(Locale.ROOT).contains("resolver")) {
                currentDefaultSwipePkg = defPkg;
                ourAppIsDefault = getPackageName().equals(defPkg);
            }
        }

        if (ourAppIsDefault) {
            stylePill(getString(R.string.status_default_ok),
                    ui.c(Ui.SUCCESS_CONTAINER), ui.c(Ui.ON_SUCCESS_CONTAINER));
        } else if (currentDefaultSwipePkg != null) {
            stylePill(getString(R.string.status_default_other, currentDefaultSwipePkg),
                    ui.c(Ui.PRIMARY_CONTAINER), ui.c(Ui.ON_PRIMARY_CONTAINER));
        } else {
            stylePill(getString(R.string.status_default_none),
                    ui.c(Ui.SURFACE_HIGH), ui.c(Ui.ON_SURFACE_VARIANT));
        }

        StringBuilder sb = new StringBuilder();
        sb.append(getString(R.string.handler_status_registered, allHandlers.size())).append('\n');
        for (ResolveInfo ri : allHandlers) {
            if (ri.activityInfo != null) {
                sb.append("• ").append(ri.loadLabel(pm))
                        .append(" (").append(ri.activityInfo.packageName).append(")\n");
            }
        }
        handlerDetails.setText(sb.toString().trim());

        refreshMainAction();
        refreshLockCard();
        refreshVpnCard();
        refreshPresetChips();
        refreshShizukuCard();
        refreshMenuSummary();

        if (assistantStatusView != null) {
            String assistant = readDefaultAssistant();
            boolean isGemini = assistant != null
                    && assistant.toLowerCase(Locale.ROOT).contains("com.google.android.apps.bard");
            boolean isGoogle = assistant != null
                    && assistant.toLowerCase(Locale.ROOT).contains("com.google.android.googlequicksearchbox");
            if (isGemini) {
                assistantStatusView.setText(getString(R.string.assistant_ok, assistant));
                assistantStatusView.setTextColor(ui.c(Ui.ON_SUCCESS_CONTAINER));
            } else if (isGoogle) {
                assistantStatusView.setText(getString(R.string.assistant_google, assistant));
                assistantStatusView.setTextColor(ui.c(Ui.PRIMARY));
            } else {
                assistantStatusView.setText(getString(R.string.assistant_warn, assistant));
                assistantStatusView.setTextColor(ui.c(Ui.ON_SURFACE_VARIANT));
            }
        }

        String log = PrefsHelper.getLastTriggerLog(this);
        logTextView.setText(log == null || log.trim().isEmpty()
                ? getString(R.string.log_empty) : log);
        showCrashTraceIfAny();
    }

    /** Последнее падение (если было): стек красным прямо в журнале; нажатие — скрыть. */
    private void showCrashTraceIfAny() {
        String crash = CrashReporter.lastTrace(this);
        if (crash.isEmpty()) {
            logTextView.setTextColor(ui.c(Ui.ON_SURFACE_VARIANT));
            logTextView.setOnClickListener(null);
            logTextView.setClickable(false);
            return;
        }
        String head = crash.length() > 900 ? crash.substring(0, 900) + " …" : crash;
        logTextView.append("\n\n— — —\n"
                + getString(R.string.crash_notice) + "\n\n" + head);
        logTextView.setTextColor(0xFFB3261E);
        logTextView.setClickable(true);
        logTextView.setOnClickListener(v -> {
            CrashReporter.clear(MainActivity.this);
            refreshAllStates();
        });
    }

    private void refreshMainAction() {
        if (mainActionIcon == null || mainActionTitle == null || mainActionSubtitle == null) return;
        String id = PrefsHelper.getTargetPackage(this);
        mainActionTitle.setText(displayNameFor(id));
        mainActionSubtitle.setText(subtitleFor(id));

        // Иконка: для приложений и ярлыков — настоящая иконка приложения,
        // для спец-действий — векторная (подкрашенная в цвет «на акценте»).
        android.graphics.drawable.Drawable appDrawable = null;
        String iconPkg = null;
        if (id != null && !id.trim().isEmpty()) {
            if (id.startsWith(PrefsHelper.SPECIAL_SHORTCUT_PREFIX)) {
                String[] parts = PrefsHelper.shortcutPartsOf(id);
                iconPkg = parts != null && parts.length > 0 ? parts[0] : null;
            } else {
                iconPkg = PrefsHelper.appPackageOf(id);
                if (iconPkg == null
                        && !id.startsWith(PrefsHelper.SPECIAL_PREFIX)) {
                    iconPkg = id;
                }
            }
        }
        if (iconPkg != null) {
            try {
                appDrawable = getPackageManager().getApplicationIcon(iconPkg);
            } catch (Exception ignored) {
            }
        }
        if (appDrawable != null) {
            mainActionIcon.setImageDrawable(appDrawable);
            mainActionIcon.setColorFilter(null);
        } else {
            mainActionIcon.setImageResource(iconFor(id));
            // Иконка всегда «on-primary» — она сидит на полупрозрачной плитке
            // внутри акцентной hero-карточки.
            mainActionIcon.setColorFilter(ui.c(Ui.ON_PRIMARY), android.graphics.PorterDuff.Mode.SRC_IN);
        }
    }

    private void refreshLockCard() {
        boolean enabled = PrefsHelper.isLockscreenEnabled(this);
        lockSwitchHint.setText(enabled
                ? getString(R.string.lock_hint_on)
                : getString(R.string.lock_hint_off));
        refreshLockChips();
        updateVibrateDurationLabel();
    }

    /** На заблокированном экране — только фонарик или камера. */
    private View lockChips() {
        FlowLayout flow = new FlowLayout(this, 6);
        lockChipTorch = selectableChip(getString(R.string.name_torch));
        lockChipCamera = selectableChip(getString(R.string.name_camera));
        lockChipTorch.setOnClickListener(v -> {
            PrefsHelper.setLockscreenAction(MainActivity.this, PrefsHelper.SPECIAL_TORCH);
            refreshLockChips();
        });
        lockChipCamera.setOnClickListener(v -> {
            PrefsHelper.setLockscreenAction(MainActivity.this, PrefsHelper.SPECIAL_CAMERA);
            refreshLockChips();
        });
        flow.addView(lockChipTorch, chipLp());
        flow.addView(lockChipCamera, chipLp());
        return flow;
    }

    private void refreshLockChips() {
        if (lockChipTorch == null || lockChipCamera == null) return;
        // Если в сохранённой настройке осталось что-то кроме фонарика/камеры — считаем фонарик.
        boolean camera = PrefsHelper.SPECIAL_CAMERA.equals(PrefsHelper.getLockscreenAction(this));
        styleSelectableChip(lockChipTorch, !camera);
        styleSelectableChip(lockChipCamera, camera);
    }

    private void updateVibrateDurationLabel() {
        if (vibrateDurationLabel != null) {
            vibrateDurationLabel.setText(getString(R.string.vibrate_duration_label,
                    PrefsHelper.getVibrateDurationMs(this)));
        }
    }

    private void refreshVpnCard() {
        String setting = PrefsHelper.getVpnClient(this);
        String resolved = VpnController.resolveClientPackage(this, setting);
        boolean vpnActive = VpnController.isAnyVpnActive(this);
        String resolvedName = resolved == null
                ? getString(R.string.vpn_none_found)
                : VpnController.clientLabel(resolved);
        vpnStatusLine.setText(getString(
                resolved == null ? R.string.vpn_status_not_installed_short : R.string.vpn_status_installed,
                resolvedName)
                + " · "
                + getString(vpnActive ? R.string.vpn_state_active : R.string.vpn_state_inactive));
        vpnStatusLine.setTextColor(ui.c(Ui.ON_SURFACE_VARIANT));
    }

    private void refreshMenuSummary() {
        if (menuSummaryView == null) return;
        int count = PrefsHelper.getMenuItems(this).length();
        menuSummaryView.setText(getString(R.string.menu_summary_fmt, Math.min(count, PrefsHelper.MAX_MENU_ITEMS)));
    }

    /** Строка статуса Shizuku на вкладке «Настройки». */
    private void refreshShizukuCard() {
        if (shizukuStatusView == null) return;
        if (!ShizukuHelper.isRunning()) {
            shizukuStatusView.setText(getString(ShizukuHelper.isShizukuInstalled(this)
                    ? R.string.shizuku_status_not_running
                    : R.string.shizuku_status_not_installed));
            shizukuStatusView.setTextColor(ui.c(Ui.ON_SURFACE_VARIANT));
        } else if (!ShizukuHelper.isGranted()) {
            shizukuStatusView.setText(getString(R.string.shizuku_status_not_granted));
            shizukuStatusView.setTextColor(ui.c(Ui.PRIMARY));
        } else {
            shizukuStatusView.setText(getString(R.string.shizuku_status_ready));
            shizukuStatusView.setTextColor(ui.c(Ui.ON_SUCCESS_CONTAINER));
        }
    }

    // =========================================================================
    // Диалог выбора действия
    // =========================================================================

    private void showActionPicker(String headerText, String currentId, final OnActionPicked callback) {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int p = (int) ui.dp(18);
        content.setPadding(p, (int) ui.dp(16), p, (int) ui.dp(8));

        // Своий заголовок — компактный, вместо системного «огромного».
        TextView header = new TextView(this);
        header.setText(headerText);
        header.setTextColor(ui.c(Ui.ON_SURFACE));
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        header.setTypeface(ui.medium());
        header.setPadding((int) ui.dp(2), 0, 0, 0);
        content.addView(header);

        // Спец-действия — сетка 2 колонки.
        TextView specialsHeader = dialogSectionHeader(getString(R.string.picker_section_specials));
        content.addView(specialsHeader);

        String[][] specials = {
                {PrefsHelper.SPECIAL_TORCH, getString(R.string.name_torch)},
                {PrefsHelper.SPECIAL_CAMERA, getString(R.string.name_camera)},
                {PrefsHelper.SPECIAL_VPN, getString(R.string.name_vpn)},
                {PrefsHelper.SPECIAL_MENU, getString(R.string.name_menu)},
                {PrefsHelper.SPECIAL_CIRCLE_TO_SEARCH, getString(R.string.name_cts)},
                {PrefsHelper.SPECIAL_GEMINI, getString(R.string.name_gemini)},
                {PrefsHelper.SPECIAL_CTS_LENS, getString(R.string.name_cts_lens)},
                {PICKER_SHORTCUT_CELL, getString(R.string.shortcut_picker_entry)},
        };
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        for (int rowStart = 0; rowStart < specials.length; rowStart += 2) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int cell = 0; cell < 2; cell++) {
                final String id;
                final String label;
                if (rowStart + cell < specials.length) {
                    id = specials[rowStart + cell][0];
                    label = specials[rowStart + cell][1];
                } else {
                    id = null;
                    label = "";
                }
                boolean selected = id != null && id.equals(currentId);
                LinearLayout cellView = new LinearLayout(this);
                cellView.setOrientation(LinearLayout.VERTICAL);
                cellView.setGravity(Gravity.CENTER);
                cellView.setClickable(id != null);
                if (id != null) {
                    if (selected) {
                        // Текущее действие выделено контейнерным акцентом.
                        cellView.setBackground(ui.roundedStroke(ui.c(Ui.PRIMARY_CONTAINER), 20,
                                ui.c(Ui.PRIMARY), 1.5f));
                    } else {
                        cellView.setBackground(ui.rippleOnRounded(ui.alpha(Ui.SURFACE_HIGH, 0x88), 20));
                    }
                    cellView.setOnClickListener(v -> {
                        dismissDialog();
                        if (PICKER_SHORTCUT_CELL.equals(id)) {
                            showShortcutAppPicker(callback);
                        } else {
                            callback.onPicked(id);
                        }
                    });
                }
                ImageView iv = new ImageView(this);
                iv.setImageResource(id == null ? R.drawable.ic_action_app : iconFor(id));
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                iv.setColorFilter(selected
                                ? ui.c(Ui.ON_PRIMARY_CONTAINER)
                                : ui.c(Ui.PRIMARY),
                        android.graphics.PorterDuff.Mode.SRC_IN);
                int ivPad = (int) ui.dp(10);
                iv.setPadding(ivPad, ivPad, ivPad, ivPad);
                LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(
                        (int) ui.dp(44), (int) ui.dp(44));
                ivLp.topMargin = (int) ui.dp(10);
                cellView.addView(iv, ivLp);
                TextView tv = new TextView(this);
                tv.setText(label);
                tv.setTextColor(selected ? ui.c(Ui.ON_PRIMARY_CONTAINER) : ui.c(Ui.ON_SURFACE));
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                tv.setGravity(Gravity.CENTER);
                // Максимум две строки: подписи вида «Circle to Search» не ломают
                // сетку (раньше длинные названия растягивали ячейку неровно).
                tv.setMaxLines(2);
                tv.setLines(2);
                tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                tv.setPadding((int) ui.dp(4), (int) ui.dp(4), (int) ui.dp(4), (int) ui.dp(8));
                cellView.addView(tv, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                LinearLayout.LayoutParams cellLp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                cellLp.rightMargin = cell == 0 ? (int) ui.dp(6) : 0;
                cellLp.bottomMargin = (int) ui.dp(4);
                row.addView(cellView, cellLp);
            }
            grid.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        content.addView(grid);

        // Платёжные ярлыки — отдельная секция (Мир Пэй, СБПэй, СберБанк и др.).
        List<String[]> payments = installedPaymentApps();
        if (!payments.isEmpty()) {
            content.addView(dialogSectionHeader(getString(R.string.picker_section_payments)));
            for (String[] pay : payments) {
                content.addView(pickerRowIcon(pay[1], pay[0], appIcon(pay[0]), () -> {
                    dismissDialog();
                    callback.onPicked(pay[0]);
                }));
            }
        }

        // Приложения с поиском.
        content.addView(dialogSectionHeader(getString(R.string.picker_section_apps)));
        EditText search = new EditText(this);
        search.setHint(getString(R.string.picker_search_hint));
        search.setTextColor(ui.c(Ui.ON_SURFACE));
        search.setHintTextColor(ui.c(Ui.OUTLINE));
        search.setSingleLine(true);
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        search.setBackground(ui.roundedStroke(ui.alpha(Ui.SURFACE_HIGH, 0x66), 14,
                ui.c(Ui.OUTLINE), 1));
        int sp = (int) ui.dp(14);
        search.setPadding(sp, (int) ui.dp(12), sp, (int) ui.dp(12));
        content.addView(search, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout appList = new LinearLayout(this);
        appList.setOrientation(LinearLayout.VERTICAL);
        // Список приложений прямо внутри общего прокручиваемого диалога.
        content.addView(appList, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        List<AppEntry> apps = installedApps();
        final List<AppEntry> visible = new ArrayList<>(apps);

        Runnable updateApps = () -> {
            String q = search.getText().toString().trim().toLowerCase(Locale.getDefault());
            appList.removeAllViews();
            int shown = 0;
            for (AppEntry e : visible) {
                boolean match = q.isEmpty()
                        || e.label.toLowerCase(Locale.getDefault()).contains(q)
                        || e.packageName.toLowerCase(Locale.getDefault()).contains(q);
                if (!match || shown >= 20) continue;
                shown++;
                boolean isCurrent = e.packageName.equals(currentId)
                        || (PrefsHelper.APP_PREFIX + e.packageName).equals(currentId);
                appList.addView(makeAppPickRow(e, isCurrent, () -> {
                    dismissDialog();
                    callback.onPicked(e.packageName);
                }));
            }
            if (shown == 0) {
                TextView none = new TextView(MainActivity.this);
                none.setText(getString(R.string.picker_no_apps));
                none.setTextColor(ui.c(Ui.OUTLINE));
                none.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                int np = (int) ui.dp(12);
                none.setPadding(np, np, np, np);
                appList.addView(none);
            }
        };

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {
            }

            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {
            }

            @Override public void afterTextChanged(Editable s) {
                updateApps.run();
            }
        });

        // Весь пикер — один прокручиваемый диалог: раньше спец-сетка, платёжные
        // ярлыки, поиск и список приложений шли сплошным потоком без прокрутки,
        // и на любом телефоне низ диалога (список и кнопка «Закрыть») вылезал
        // за экран. Теперь окно ограничено 86% высоты экрана, а всё содержимое
        // прокручивается внутри него; список приложений — обычный LinearLayout
        // (вложенный ScrollView убран — он и делал прокрутку «кривой»).
        showScrollablePicker(content);
        updateApps.run();
    }

    /**
     * Большой пикер: содержимое обёрнуто в ScrollView, высота окна ограничена
     * 86% экрана (кнопка «Закрыть» всегда видна внизу).
     */
    private void showScrollablePicker(View content) {
        ScrollView outer = new ScrollView(this);
        outer.setVerticalScrollBarEnabled(false);
        outer.addView(content, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        currentDialog = new AlertDialog.Builder(this)
                .setView(outer)
                .setNegativeButton(R.string.btn_close, null)
                .setOnDismissListener(d -> currentDialog = null)
                .create();
        currentDialog.show();
        applyDialogBackground(currentDialog);
        capDialogHeight(outer);
    }

    /**
     * Подгоняет высоту открытого диалога под содержимое: не выше 86% экрана.
     * WRAP_CONTENT без этого ограничения вылезает за экран, когда содержимое
     * больше окна (именно так «не влезал» пикер действия).
     */
    private void capDialogHeight(final ScrollView outer) {
        final View inner = outer.getChildAt(0);
        outer.post(() -> {
            try {
                if (currentDialog == null || currentDialog.getWindow() == null) return;
                int innerH = inner.getHeight();
                if (innerH <= 0) return;
                int maxH = (int) (getResources().getDisplayMetrics().heightPixels * 0.86f);
                // Кнопка «Закрыть» и внутренние отступы окна диалога.
                int chrome = (int) ui.dp(72);
                int want = Math.min(maxH, innerH + chrome);
                android.view.WindowManager.LayoutParams lp =
                        currentDialog.getWindow().getAttributes();
                if (Math.abs(lp.height - want) > (int) ui.dp(2)) {
                    lp.height = want;
                    currentDialog.getWindow().setAttributes(lp);
                }
            } catch (Throwable ignored) {
            }
        });
    }

    /** Строка списка приложений в пикере: крупная (52 dp), иконка 38 dp. */
    private View makeAppPickRow(AppEntry e, boolean isCurrent, Runnable onClick) {
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.HORIZONTAL);
        item.setGravity(Gravity.CENTER_VERTICAL);
        int ip = (int) ui.dp(12);
        item.setPadding(ip, (int) ui.dp(10), ip, (int) ui.dp(10));
        item.setMinimumHeight((int) ui.dp(52));
        if (isCurrent) {
            item.setBackground(ui.roundedStroke(ui.c(Ui.PRIMARY_CONTAINER), 16,
                    ui.c(Ui.PRIMARY), 1.5f));
        } else {
            item.setBackground(ui.rippleOnRounded(ui.alpha(Ui.SURFACE_HIGH, 0x66), 16));
        }

        ImageView appIcon = new ImageView(this);
        appIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        if (e.icon != null) {
            appIcon.setImageDrawable(e.icon);
        } else {
            appIcon.setImageResource(R.drawable.ic_action_app);
            appIcon.setColorFilter(ui.c(Ui.PRIMARY), android.graphics.PorterDuff.Mode.SRC_IN);
        }
        item.addView(appIcon, new LinearLayout.LayoutParams((int) ui.dp(38), (int) ui.dp(38)));

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(this);
        name.setText(isCurrent
                ? getString(R.string.picker_current_mark, e.label) : e.label);
        name.setTextColor(ui.c(Ui.ON_SURFACE));
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        name.setSingleLine(true);
        textCol.addView(name);
        TextView pkg = new TextView(this);
        pkg.setText(e.packageName);
        pkg.setTextColor(ui.c(Ui.ON_SURFACE_VARIANT));
        pkg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        pkg.setSingleLine(true);
        textCol.addView(pkg);
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        colLp.leftMargin = (int) ui.dp(14);
        item.addView(textCol, colLp);

        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ilp.bottomMargin = (int) ui.dp(4);
        item.setLayoutParams(ilp);
        item.setOnClickListener(v -> onClick.run());
        return item;
    }

    /** Округлый фон диалога в цветах Material You — вместо системных «чужих» рамок. */
    private void applyDialogBackground(AlertDialog dialog) {
        try {
            if (dialog.getWindow() != null) {
                dialog.getWindow().setBackgroundDrawable(ui.rounded(ui.c(Ui.CARD), 24));
            }
        } catch (Exception ignored) {
        }
    }

    private static class AppEntry {
        final String label;
        final String packageName;
        final android.graphics.drawable.Drawable icon;

        AppEntry(String label, String packageName, android.graphics.drawable.Drawable icon) {
            this.label = label;
            this.packageName = packageName;
            this.icon = icon;
        }
    }

    private List<AppEntry> installedApps() {
        PackageManager pm = getPackageManager();
        Intent mainIntent = new Intent(Intent.ACTION_MAIN, null);
        mainIntent.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> list = pm.queryIntentActivities(mainIntent, 0);
        List<AppEntry> entries = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (ResolveInfo ri : list) {
            if (ri.activityInfo == null
                    || getPackageName().equals(ri.activityInfo.packageName)) continue;
            // Дедупликация по пакету: у приложения может быть несколько
            // launcher-активностей и activity-alias (тематические иконки).
            if (!seen.add(ri.activityInfo.packageName)) continue;
            android.graphics.drawable.Drawable icon = null;
            try {
                icon = ri.loadIcon(pm);
            } catch (Exception ignored) {
            }
            entries.add(new AppEntry(String.valueOf(ri.loadLabel(pm)),
                    ri.activityInfo.packageName, icon));
        }
        Collections.sort(entries, (a, b) -> a.label.compareToIgnoreCase(b.label));
        return entries;
    }

    /**
     * Установленные платёжные приложения — отдельная секция в выборе действия:
     * Мир Пэй, СБПэй, Банка, СберБанк (СберПэй), Vivo Wallet.
     * Возвращает {packageName, подпись} только для установленных.
     */
    private List<String[]> installedPaymentApps() {
        String[][] presets = {
                {"ru.nspk.mirpay", getString(R.string.pay_preset_mirpay)},
                {"ru.nspk.sbpay", getString(R.string.pay_preset_sbpay)},
                {"ru.sberbankmobile", getString(R.string.pay_preset_sber)},
                {"ru.bankcard.app", getString(R.string.pay_preset_banka)},
                {"com.vivo.wallet", getString(R.string.pay_preset_vivowallet)},
        };
        List<String[]> out = new ArrayList<>();
        for (String[] p : presets) {
            try {
                getPackageManager().getPackageInfo(p[0], 0);
                out.add(p);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /** Строка-пункт списка: иконка (или null) + заголовок + подпись (52 dp). */
    private View pickerRowIcon(String title, String subtitle,
                               android.graphics.drawable.Drawable icon, Runnable onClick) {
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.HORIZONTAL);
        item.setGravity(Gravity.CENTER_VERTICAL);
        int ip = (int) ui.dp(12);
        item.setPadding(ip, (int) ui.dp(11), ip, (int) ui.dp(11));
        item.setMinimumHeight((int) ui.dp(52));
        item.setBackground(ui.rippleOnRounded(ui.alpha(Ui.SURFACE_HIGH, 0x66), 16));

        if (icon != null) {
            ImageView iv = new ImageView(this);
            iv.setImageDrawable(icon);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(
                    (int) ui.dp(34), (int) ui.dp(34));
            ivLp.rightMargin = (int) ui.dp(12);
            item.addView(iv, ivLp);
        }

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(this);
        name.setText(title);
        name.setTextColor(ui.c(Ui.ON_SURFACE));
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        name.setSingleLine(true);
        textCol.addView(name);
        if (subtitle != null) {
            TextView sub = new TextView(this);
            sub.setText(subtitle);
            sub.setTextColor(ui.c(Ui.ON_SURFACE_VARIANT));
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            sub.setSingleLine(true);
            textCol.addView(sub);
        }
        item.addView(textCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = (int) ui.dp(4);
        item.setLayoutParams(lp);
        item.setOnClickListener(v -> onClick.run());
        return item;
    }

    /** Иконка установленного приложения (или null, если не загрузилась). */
    private android.graphics.drawable.Drawable appIcon(String pkg) {
        try {
            return getPackageManager().getApplicationIcon(pkg);
        } catch (Exception e) {
            return null;
        }
    }

    // =========================================================================
    // Диалог выбора ярлыка приложения (через Shizuku)
    // =========================================================================

    /**
     * Шаг 1: выбор приложения. Без Shizuku диалог тоже работает — тогда выбор
     * приложения просто запускает его целиком (fallback-попытка без Shizuku).
     */
    private void showShortcutAppPicker(final OnActionPicked callback) {
        List<AppEntry> apps = installedApps();
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int p = (int) ui.dp(18);
        content.setPadding(p, (int) ui.dp(16), p, (int) ui.dp(8));

        TextView header = new TextView(this);
        header.setText(getString(R.string.shortcut_dialog_title));
        header.setTextColor(ui.c(Ui.ON_SURFACE));
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        header.setTypeface(ui.medium());
        content.addView(header);

        if (!ShizukuHelper.isUsable()) {
            content.addView(hint(getString(R.string.shortcut_list_no_shizuku)), hintLp());
            // Кнопка выдачи доступа прямо в диалоге выбора — так пользователь
            // не ищёт её по вкладкам.
            android.widget.Button grant = buttonPrimary(getString(R.string.btn_grant_shizuku));
            grant.setOnClickListener(v -> ShizukuHelper.requestPermission(MainActivity.this));
            LinearLayout.LayoutParams grantLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            grantLp.topMargin = (int) ui.dp(4);
            content.addView(grant, grantLp);
        }

        // Поиск по приложениям — список большой, без поиска неудобно.
        EditText search = new EditText(this);
        search.setHint(getString(R.string.picker_search_hint));
        search.setTextColor(ui.c(Ui.ON_SURFACE));
        search.setHintTextColor(ui.c(Ui.OUTLINE));
        search.setSingleLine(true);
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        search.setBackground(ui.roundedStroke(ui.alpha(Ui.SURFACE_HIGH, 0x66), 14,
                ui.c(Ui.OUTLINE), 1));
        int sp = (int) ui.dp(14);
        search.setPadding(sp, (int) ui.dp(12), sp, (int) ui.dp(12));
        content.addView(search, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        // Список приложений прямо внутри общего прокручиваемого диалога.
        content.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        Runnable updateList = () -> {
            String q = search.getText().toString().trim().toLowerCase(Locale.getDefault());
            list.removeAllViews();
            for (AppEntry e : apps) {
                boolean match = q.isEmpty()
                        || e.label.toLowerCase(Locale.getDefault()).contains(q)
                        || e.packageName.toLowerCase(Locale.getDefault()).contains(q);
                if (!match) continue;
                list.addView(makeAppPickRow(e, false, () -> {
                    if (!ShizukuHelper.isUsable()) {
                        // Попытка без Shizuku: запускаем приложение целиком.
                        dismissDialog();
                        callback.onPicked(e.packageName);
                        return;
                    }
                    showShortcutPickDialog(e, callback);
                }));
            }
        };
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {
            }

            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {
            }

            @Override public void afterTextChanged(Editable s) {
                updateList.run();
            }
        });

        // Один прокручиваемый диалог без вложенных ScrollView — низ всегда
        // доступен, кнопка «Закрыть» не уезжает за экран.
        showScrollablePicker(content);
        updateList.run();
    }

    /**
     * Шаг 2: ярлыки выбранного приложения. Список берётся от LauncherApps
     * через ShortcutUserService (сырой binder, shell) — честные подписи и
     * иконки; резерв — `cmd shortcut get-shortcuts`. Первым пунктом —
     * «Приложение целиком» на случай, если ярлыки не нужны или их нет.
     */
    private void showShortcutPickDialog(final AppEntry app, final OnActionPicked callback) {
        final AlertDialog wait = new AlertDialog.Builder(this)
                .setTitle(app.label)
                .setMessage(R.string.shortcut_loading)
                .setCancelable(false)
                .create();
        wait.show();
        applyDialogBackground(wait);
        new Thread(() -> {
            final List<ShortcutAction.Entry> shortcuts =
                    ShortcutAction.listShortcuts(this, app.packageName);
            runOnUiThread(() -> {
                try {
                    wait.dismiss();
                } catch (Exception ignored) {
                }
                LinearLayout content = new LinearLayout(this);
                content.setOrientation(LinearLayout.VERTICAL);
                int p = (int) ui.dp(18);
                content.setPadding(p, (int) ui.dp(16), p, (int) ui.dp(8));

                TextView header = new TextView(this);
                header.setText(app.label);
                header.setTextColor(ui.c(Ui.ON_SURFACE));
                header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
                header.setTypeface(ui.medium());
                content.addView(header);

                content.addView(pickerRowIcon(
                        getString(R.string.shortcut_open_app_item), app.packageName,
                        app.icon,
                        () -> {
                            dismissDialog();
                            callback.onPicked(app.packageName);
                        }));

                if (shortcuts.isEmpty()) {
                    content.addView(hint(getString(R.string.shortcut_list_empty)), hintLp());
                } else {
                    for (final ShortcutAction.Entry s : shortcuts) {
                        content.addView(pickerRowIcon(s.label,
                                s.component.isEmpty() ? s.id : s.component,
                                app.icon,
                                () -> {
                                    dismissDialog();
                                    // Формат: pkg>>>id>>>компонент>>>действие
                                    // >>>данные>>>подпись>>>extra — всё для
                                    // запуска и показа без обращения к системе.
                                    callback.onPicked(PrefsHelper.SPECIAL_SHORTCUT_PREFIX
                                            + app.packageName + ">>>" + s.id + ">>>"
                                            + orDash(s.component) + ">>>"
                                            + orDash(s.action) + ">>>"
                                            + orDash(s.data) + ">>>"
                                            + s.label.replace(">>>", " ") + ">>>"
                                            + orDash(s.extras));
                                }));
                    }
                }

                // Один прокручиваемый диалог с ограничением высоты — длинный
                // список ярлыков не вылезает за экран, «Закрыть» всегда видна.
                showScrollablePicker(content);
            });
        }, "shortcut-list").start();
    }

    // =========================================================================
    // Прочее поведение
    // =========================================================================

    private void triggerVivoSwipeIntent() {
        try {
            Intent intent = new Intent(SwipeEntryActivity.ACTION_VIVO_SWIPE);
            intent.addCategory(Intent.CATEGORY_DEFAULT);
            intent.putExtra("lb_from", "2");
            startActivity(intent);
        } catch (Exception ignored) {
        }
    }

    private void openAppDetails(String pkg) {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.fromParts("package", pkg, null));
            startActivity(intent);
        } catch (Exception ignored) {
        }
    }

    private void openDefaultAssistantSettings() {
        String[] actions = {
                "android.settings.VOICE_INPUT_SETTINGS",
                "android.settings.MANAGE_DEFAULT_APPS_SETTINGS",
                "android.settings.MANAGE_ASSISTANT",
        };
        for (String action : actions) {
            try {
                startActivity(new Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return;
            } catch (Exception ignored) {
            }
        }
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.fromParts("package", "com.google.android.googlequicksearchbox", null));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception ignored) {
        }
    }

    private String readDefaultAssistant() {
        try {
            String assistant = Settings.Secure.getString(getContentResolver(), "assistant");
            if (assistant == null || assistant.isEmpty()) {
                return getString(R.string.assistant_none);
            }
            String pkg = assistant.contains("/") ? assistant.split("/", 2)[0] : assistant;
            String label = appLabel(pkg);
            if (label == null || label.equals(pkg)) return assistant;
            return label + " (" + pkg + ")";
        } catch (Exception e) {
            return getString(R.string.assistant_read_error);
        }
    }

    private String appLabel(String pkg) {
        try {
            CharSequence label = getPackageManager()
                    .getApplicationLabel(getPackageManager().getApplicationInfo(pkg, 0));
            if (label != null && label.length() > 0) return label.toString();
        } catch (Exception ignored) {
        }
        return pkg;
    }

    // =========================================================================
    // Отображение действий
    // =========================================================================

    private String displayNameFor(String id) {
        if (id == null || id.trim().isEmpty()) {
            return getString(R.string.action_none_selected);
        }
        switch (id) {
            case PrefsHelper.SPECIAL_TORCH:
                return getString(R.string.name_torch);
            case PrefsHelper.SPECIAL_CAMERA:
                return getString(R.string.name_camera);
            case PrefsHelper.SPECIAL_CIRCLE_TO_SEARCH:
                return getString(R.string.name_cts);
            case PrefsHelper.SPECIAL_GEMINI:
                return getString(R.string.name_gemini);
            case PrefsHelper.SPECIAL_CTS_SHIZUKU:
                // Выполняется старым рабочим способом (VoiceInteractionService),
                // поэтому показываем то же имя, что у обычного Circle to Search.
                return getString(R.string.name_cts);
            case PrefsHelper.SPECIAL_CTS_LENS:
                return getString(R.string.name_cts_lens);
            case PrefsHelper.SPECIAL_VPN:
                String client = VpnController.resolveClientPackage(this, PrefsHelper.getVpnClient(this));
                String clientName = client == null ? getString(R.string.vpn_name_generic)
                        : VpnController.clientLabel(client);
                return getString(R.string.name_vpn_short, clientName);
            case PrefsHelper.SPECIAL_MENU:
                return getString(R.string.name_menu);
            default:
                if (id.startsWith(PrefsHelper.SPECIAL_SHORTCUT_PREFIX)) {
                    String[] parts = PrefsHelper.shortcutPartsOf(id);
                    // Человеческая подпись ярлыка (сохраняется при выборе), а не
                    // сырой идентификатор вида sber_pay_nfc_pay.
                    return getString(R.string.name_shortcut_fmt,
                            parts != null ? shortcutLabelOf(parts) : "?");
                }
                String pkg = PrefsHelper.appPackageOf(id);
                if (pkg != null) {
                    return displayNameFor(pkg);
                }
                return appLabel(id);
        }
    }

    /** Подпись ярлыка из сохранённого значения; при отсутствии — id с пробелами. */
    private String shortcutLabelOf(String[] parts) {
        if (parts.length > 5 && !parts[5].isEmpty() && !"-".equals(parts[5])) {
            return parts[5];
        }
        return parts[1].replace('_', ' ');
    }

    /** Плейсхолдер «-» для отсутствующей части значения ярлыка. */
    private static String orDash(String v) {
        return (v == null || v.isEmpty()) ? "-" : v;
    }

    /** Человекочитаемая подпись под названием действия в hero-карточке. */
    private String subtitleFor(String id) {
        if (id == null || id.trim().isEmpty()) {
            return getString(R.string.subtitle_not_set);
        }
        if (id.startsWith(PrefsHelper.SPECIAL_SHORTCUT_PREFIX)) {
            String[] parts = PrefsHelper.shortcutPartsOf(id);
            // Имя приложения-владельца ярлыка, а не сырой пакет.
            return parts != null ? displayNameFor(parts[0]) : id;
        }
        switch (id) {
            case PrefsHelper.SPECIAL_TORCH:
                return getString(R.string.subtitle_torch);
            case PrefsHelper.SPECIAL_CAMERA:
                return getString(R.string.subtitle_camera);
            case PrefsHelper.SPECIAL_VPN:
                return getString(R.string.subtitle_vpn);
            case PrefsHelper.SPECIAL_MENU:
                return getString(R.string.subtitle_menu);
            case PrefsHelper.SPECIAL_CIRCLE_TO_SEARCH:
            case PrefsHelper.SPECIAL_CTS_SHIZUKU:
                return getString(R.string.subtitle_cts);
            case PrefsHelper.SPECIAL_CTS_LENS:
                return getString(R.string.subtitle_cts_lens);
            case PrefsHelper.SPECIAL_GEMINI:
                return getString(R.string.subtitle_gemini);
            default:
                return appLabel(id);
        }
    }

    private int iconFor(String id) {
        switch (id) {
            case PrefsHelper.SPECIAL_TORCH:
                return R.drawable.ic_action_torch;
            case PrefsHelper.SPECIAL_CAMERA:
                return R.drawable.ic_action_camera;
            case PrefsHelper.SPECIAL_CIRCLE_TO_SEARCH:
                return R.drawable.ic_action_search;
            case PrefsHelper.SPECIAL_GEMINI:
                return R.drawable.ic_action_assistant;
            case PrefsHelper.SPECIAL_CTS_SHIZUKU:
                return R.drawable.ic_action_search;
            case PrefsHelper.SPECIAL_CTS_LENS:
                return R.drawable.ic_action_camera;
            case PrefsHelper.SPECIAL_VPN:
                return R.drawable.ic_action_vpn;
            case PrefsHelper.SPECIAL_MENU:
                return R.drawable.ic_action_menu;
            default:
                return R.drawable.ic_action_app;
        }
    }

    // =========================================================================
    // Фабрики вьюх (Material 3, крупные элементы)
    // =========================================================================

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(ui.rounded(ui.c(Ui.CARD), 24));
        int p = (int) ui.dp(18);
        card.setPadding(p, p, p, p);
        return card;
    }

    private LinearLayout.LayoutParams cardMargin() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = (int) ui.dp(14);
        return lp;
    }

    private View sectionHeader(int iconRes, String title) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, 0, 0, (int) ui.dp(12));

        ImageView badge = new ImageView(this);
        badge.setImageResource(iconRes);
        badge.setColorFilter(ui.c(Ui.ON_PRIMARY_CONTAINER), android.graphics.PorterDuff.Mode.SRC_IN);
        badge.setBackground(ui.rounded(ui.c(Ui.PRIMARY_CONTAINER), 12));
        int bp = (int) ui.dp(6);
        badge.setPadding(bp, bp, bp, bp);
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams((int) ui.dp(36), (int) ui.dp(36));
        badgeLp.rightMargin = (int) ui.dp(12);
        row.addView(badge, badgeLp);

        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextColor(ui.c(Ui.ON_SURFACE));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
        tv.setTypeface(ui.medium());
        row.addView(tv);
        return row;
    }

    private TextView hint(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(ui.c(Ui.ON_SURFACE_VARIANT));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setLineSpacing(0, 1.15f);
        return tv;
    }

    private LinearLayout.LayoutParams hintLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = (int) ui.dp(8);
        lp.bottomMargin = (int) ui.dp(10);
        return lp;
    }

    private LinearLayout.LayoutParams switchLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = (int) ui.dp(2);
        return lp;
    }

    private LinearLayout.LayoutParams rowMargin() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = (int) ui.dp(6);
        return lp;
    }

    private LinearLayout.LayoutParams halfWeight(boolean left) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.rightMargin = left ? (int) ui.dp(8) : 0;
        return lp;
    }

    /** Метка над строкой выбора действия. */
    private TextView targetLabel(String text) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextColor(ui.c(Ui.ON_SURFACE_VARIANT));
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        label.setPadding((int) ui.dp(4), 0, 0, (int) ui.dp(6));
        return label;
    }

    /** Строка «текущее действие» в hero-карточке: плитка-иконка + текст + «Изменить». */
    private LinearLayout targetActionRow() {
        // Поля mainActionIcon/Title/Subtitle присваиваются напрямую при создании
        // видов — обходы дерева по индексам ломались при изменении структуры.
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setClickable(true);
        row.setFocusable(true);
        int rp = (int) ui.dp(4);
        row.setPadding(rp, (int) ui.dp(10), rp, (int) ui.dp(4));

        // Плитка вокруг иконки — полупрозрачный белый поверх акцента.
        LinearLayout tile = new LinearLayout(this);
        tile.setGravity(Gravity.CENTER);
        tile.setBackground(ui.rounded(ui.alpha(Ui.ON_PRIMARY, 0x2E), 20));
        int tp = (int) ui.dp(14);
        tile.setPadding(tp, tp, tp, tp);
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_action_app);
        mainActionIcon = icon;
        tile.addView(icon, new LinearLayout.LayoutParams((int) ui.dp(28), (int) ui.dp(28)));
        row.addView(tile, new LinearLayout.LayoutParams((int) ui.dp(58), (int) ui.dp(58)));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19.5f);
        title.setTypeface(ui.medium());
        title.setTextColor(ui.c(Ui.ON_PRIMARY));
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        mainActionTitle = title;
        col.addView(title);
        TextView subtitle = new TextView(this);
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        subtitle.setTextColor(ui.alpha(Ui.ON_PRIMARY, 0xC7));
        subtitle.setSingleLine(true);
        subtitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        mainActionSubtitle = subtitle;
        col.addView(subtitle);
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        colLp.leftMargin = (int) ui.dp(14);
        colLp.rightMargin = (int) ui.dp(8);
        row.addView(col, colLp);

        TextView change = new TextView(this);
        change.setText(getString(R.string.btn_change).toUpperCase(Locale.getDefault()));
        change.setTextColor(ui.c(Ui.ON_PRIMARY));
        change.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        change.setTypeface(ui.medium());
        change.setBackground(ui.roundedStroke(Color.TRANSPARENT, 99, ui.alpha(Ui.ON_PRIMARY, 0x8C), 1.2f));
        int cp = (int) ui.dp(12);
        change.setPadding(cp, (int) ui.dp(8), cp, (int) ui.dp(8));
        row.addView(change);

        return row;
    }

    /** Кнопка «Запустить сейчас» на акценте hero-карточки. */
    private android.widget.Button buttonHeroAction(String text) {
        android.widget.Button b = new android.widget.Button(this);
        b.setAllCaps(false);
        b.setText(text);
        b.setTextColor(ui.c(Ui.ON_PRIMARY));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        b.setTypeface(ui.medium());
        b.setBackground(ui.rounded(ui.alpha(Ui.ON_PRIMARY, 0x2E), 50));
        styleButton(b);
        return b;
    }

    private Switch makeSwitch(String text, boolean checked) {
        Switch s = new Switch(this);
        s.setText(text);
        s.setTextColor(ui.c(Ui.ON_SURFACE));
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        s.setChecked(checked);
        return s;
    }

    private View chipsRow(String[] titles, String[] ids, int topMarginDp) {
        FlowLayout flow = new FlowLayout(this, 6);
        for (int i = 0; i < titles.length; i++) {
            final String id = ids[i];
            TextView chip = selectableChip(titles[i]);
            presetChipViews.add(chip);
            presetChipIds.add(id);
            chip.setOnClickListener(v -> {
                PrefsHelper.setTargetPackage(MainActivity.this, id);
                refreshAllStates();
            });
            flow.addView(chip, chipLp());
        }
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wlp.topMargin = (int) ui.dp(topMarginDp);
        wrapper.addView(flow);
        wrapper.setLayoutParams(wlp);
        return wrapper;
    }

    /** Подсветка чипов-пресетов по текущему выбору (иначе чип показывает прошлое действие). */
    private void refreshPresetChips() {
        String current = PrefsHelper.getTargetPackage(this);
        for (int i = 0; i < presetChipViews.size() && i < presetChipIds.size(); i++) {
            styleSelectableChip(presetChipViews.get(i), presetChipIds.get(i).equals(current));
        }
    }

    /** Чип без стиля — стиль наводится styleSelectableChip. */
    private TextView selectableChip(String text) {
        TextView chip = new TextView(this);
        chip.setText(text);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        chip.setTypeface(ui.medium());
        chip.setPadding((int) ui.dp(16), (int) ui.dp(9), (int) ui.dp(16), (int) ui.dp(9));
        chip.setClickable(true);
        chip.setFocusable(true);
        chip.setMinimumHeight((int) ui.dp(40));
        return chip;
    }

    /** Стиль чипа: выбран — контейнерный акцент, не выбран — тональная поверхность с рамкой. */
    private void styleSelectableChip(TextView chip, boolean selected) {
        if (selected) {
            chip.setTextColor(ui.c(Ui.ON_PRIMARY_CONTAINER));
            chip.setBackground(ui.roundedStroke(ui.c(Ui.PRIMARY_CONTAINER), 50,
                    ui.c(Ui.PRIMARY), 1.5f));
        } else {
            chip.setTextColor(ui.c(Ui.ON_SURFACE));
            chip.setBackground(ui.roundedStroke(ui.alpha(Ui.SURFACE_HIGH, 0xCC), 50,
                    ui.c(Ui.OUTLINE), 1));
        }
    }

    private LinearLayout.LayoutParams chipLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = (int) ui.dp(6);
        lp.bottomMargin = (int) ui.dp(4);
        return lp;
    }

    /** Паттерны вибрации: три переключаемых чипа. */
    private View patternChips() {
        FlowLayout flow = new FlowLayout(this, 6);
        String[] ids = {"single", "double", "long"};
        String[] titles = {
                getString(R.string.pattern_single),
                getString(R.string.pattern_double),
                getString(R.string.pattern_long)
        };
        patternChipViews = new TextView[ids.length];
        for (int i = 0; i < ids.length; i++) {
            final String id = ids[i];
            TextView chip = selectableChip(titles[i]);
            patternChipViews[i] = chip;
            chip.setOnClickListener(v -> {
                PrefsHelper.setVibratePattern(MainActivity.this, id);
                Vibe.trigger(MainActivity.this);
                refreshPatternChips();
            });
            flow.addView(chip, chipLp());
        }
        refreshPatternChips();
        return flow;
    }

    private void refreshPatternChips() {
        if (patternChipViews == null) return;
        String current = PrefsHelper.getVibratePattern(this);
        String[] ids = {"single", "double", "long"};
        for (int i = 0; i < ids.length; i++) {
            styleSelectedChipFilled(patternChipViews[i], ids[i].equals(current));
        }
    }

    /** Выбор VPN-клиента: три переключаемых чипа. */
    private View vpnClientChips() {
        FlowLayout flow = new FlowLayout(this, 6);
        String[] ids = {"auto", "happ", "incy"};
        String[] titles = {
                getString(R.string.vpn_client_auto),
                "Happ",
                "incy"
        };
        vpnChipViews = new TextView[ids.length];
        for (int i = 0; i < ids.length; i++) {
            final String id = ids[i];
            TextView chip = selectableChip(titles[i]);
            vpnChipViews[i] = chip;
            chip.setOnClickListener(v -> {
                PrefsHelper.setVpnClient(MainActivity.this, id);
                refreshVpnChips();
                refreshVpnCard();
            });
            flow.addView(chip, chipLp());
        }
        refreshVpnChips();
        return flow;
    }

    private void refreshVpnChips() {
        if (vpnChipViews == null) return;
        String current = PrefsHelper.getVpnClient(this);
        String[] ids = {"auto", "happ", "incy"};
        for (int i = 0; i < ids.length; i++) {
            styleSelectedChipFilled(vpnChipViews[i], ids[i].equals(current));
        }
    }

    /** Выбранный чип в «залитом» стиле (для одиночного выбора среди нескольких). */
    private void styleSelectedChipFilled(TextView chip, boolean selected) {
        if (selected) {
            chip.setTextColor(ui.c(Ui.ON_PRIMARY));
            chip.setBackground(ui.rounded(ui.c(Ui.PRIMARY), 50));
        } else {
            chip.setTextColor(ui.c(Ui.ON_SURFACE));
            chip.setBackground(ui.roundedStroke(ui.alpha(Ui.SURFACE_HIGH, 0xCC), 50,
                    ui.c(Ui.OUTLINE), 1));
        }
    }

    private android.widget.Button buttonPrimary(String text) {
        android.widget.Button b = new android.widget.Button(this);
        b.setAllCaps(false);
        b.setText(text);
        b.setTextColor(ui.c(Ui.ON_PRIMARY));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        b.setTypeface(ui.medium());
        b.setBackground(ui.rounded(ui.c(Ui.PRIMARY), 50));
        styleButton(b);
        return b;
    }

    private android.widget.Button buttonTonal(String text) {
        android.widget.Button b = new android.widget.Button(this);
        b.setAllCaps(false);
        b.setText(text);
        b.setTextColor(ui.c(Ui.ON_PRIMARY_CONTAINER));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        b.setTypeface(ui.medium());
        b.setBackground(ui.rounded(ui.c(Ui.PRIMARY_CONTAINER), 50));
        styleButton(b);
        return b;
    }

    private android.widget.Button buttonOutline(String text) {
        android.widget.Button b = new android.widget.Button(this);
        b.setAllCaps(false);
        b.setText(text);
        b.setTextColor(ui.c(Ui.PRIMARY));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTypeface(ui.medium());
        b.setBackground(ui.roundedStroke(Color.TRANSPARENT, 50, ui.c(Ui.OUTLINE), 1));
        styleButton(b);
        return b;
    }

    /** Единая геометрия кнопок: высота от 48 dp, одинаковые отступы у всех стилей. */
    private void styleButton(android.widget.Button b) {
        b.setStateListAnimator(null);
        b.setMinHeight((int) ui.dp(48));
        b.setMinimumHeight((int) ui.dp(48));
        b.setMinimumWidth(0);
        int p = (int) ui.dp(16);
        b.setPadding(p, (int) ui.dp(12), p, (int) ui.dp(12));
    }

    private TextView dialogSectionHeader(String text) {
        TextView tv = new TextView(this);
        tv.setText(text.toUpperCase(Locale.getDefault()));
        tv.setTextColor(ui.c(Ui.PRIMARY));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTypeface(ui.medium());
        int pad = (int) ui.dp(2);
        tv.setPadding(pad, (int) ui.dp(10), pad, (int) ui.dp(8));
        return tv;
    }

    private void stylePill(String text, int bg, int fg) {
        statusPill.setText(text);
        statusPill.setTextColor(fg);
        statusPill.setBackground(ui.rounded(bg, 20));
    }

    private void dismissDialog() {
        if (currentDialog != null && currentDialog.isShowing()) {
            currentDialog.dismiss();
        }
        currentDialog = null;
    }
}
