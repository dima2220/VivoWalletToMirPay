package com.vivotomirpay.stub;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Прозрачная Activity-заглушка, перехватывающая системный вызов Vivo при двойном
 * нажатии кнопки питания:
 *   action = "vivo.intent.action.NFC_BUS_SWINGSPLASH"          — FuntouchOS / ранние OriginOS;
 *            "vivo.intent.action.NFC_BASEAPP_SWIPE_ACTIVITY"   — новые OriginOS (iQOO Neo 10 и др.,
 *            обработчик com.vivo.nfcbaseapp/.pay.swipe.activity.NewSwipeActivity).
 *   category = "android.intent.category.DEFAULT"
 *   extra "lb_from" = "2"
 *
 * Вся логика выбора и запуска действия вынесена в ActionRunner:
 *   - обычное действие (настройка «Действие двойного нажатия»);
 *   - при заблокированном экране — отдельное действие из настройки
 *     «Экран блокировки», если оно включено (по умолчанию — фонарик);
 *     если отключено — то же действие, что и на разблокированном экране.
 *
 * Атрибуты setShowWhenLocked / setTurnScreenOn позволяют заглушке корректно
 * работать над клавиатурой-защитой: фонарик переключается, камера открывается
 * поверх экрана блокировки, меню действий показывается сразу.
 *
 * ЗАЧЕМ ЖДАТЬ ЗАВЕРШЕНИЯ ДЕЙСТВИЯ: с Android 10 запуск активностей из фона
 * заблокирован, а OriginOS дополнительно режет старты из «убитых» приложений.
 * Действия вроде «скриншот → Lens» и прямые запуски активностей ярлыков
 * выполняют startActivity ПОСЛЕ тяжелой работы (shell-команды, bind Shizuku),
 * и раньше прозрачная активность закрывалась сразу — приложение оказывалось
 * в фоне, и система молча блокировала запуск. Теперь активность остается
 * «видимой» (прозрачной — она ничего не рисует) до завершения действия,
 * поэтому запуск разрешен. Лимит ожидания 6.5 с: дольше висеть нельзя —
 * процессы Shizuku (bind UserService) могут занять до 15 с, и такие действия
 * продолжаются в фоне (системный PendingIntent ярлыка не зависит от нашей
 * видимости), но долгих простоев без закрытия быть не должно.
 */
public class SwipeEntryActivity extends Activity {

    public static final String ACTION_VIVO_SWIPE = "vivo.intent.action.NFC_BUS_SWINGSPLASH";
    /** Новое имя события на новых OriginOS: обработчик живёт в com.vivo.nfcbaseapp. */
    public static final String ACTION_VIVO_SWIPE_BASEAPP = "vivo.intent.action.NFC_BASEAPP_SWIPE_ACTIVITY";

    /** Максимум, сколько прозрачная активность держится на экране ради действия. */
    private static final long ACTION_WAIT_TIMEOUT_MS = 11000L;
    /** Камере нужен момент, пока showWhenLocked-активность ещё видна над локскрином. */
    private static final long CAMERA_GRACE_MS = 450L;

    private final AtomicBoolean finished = new AtomicBoolean(false);
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashReporter.install(this);
        allowOverKeyguard();
        overridePendingTransition(0, 0);
        handleSwipeIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        overridePendingTransition(0, 0);
        handleSwipeIntent(intent);
    }

    /** Показываем прозрачную Activity (и меню) поверх экрана блокировки. */
    private void allowOverKeyguard() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                            | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
    }

    private void handleSwipeIntent(Intent incomingIntent) {
        boolean locked = isDeviceLocked();
        String actionId;

        if (locked && PrefsHelper.isLockscreenEnabled(this)) {
            // Отдельное действие для заблокированного экрана — только фонарик или камера.
            actionId = PrefsHelper.getLockscreenAction(this);
            if (!PrefsHelper.SPECIAL_TORCH.equals(actionId)
                    && !PrefsHelper.SPECIAL_CAMERA.equals(actionId)) {
                actionId = PrefsHelper.SPECIAL_TORCH;
            }
        } else {
            // Обычное действие — и на разблокированном экране, и на заблокированном,
            // если отдельное действие для локскрина отключено.
            actionId = PrefsHelper.getTargetPackage(this);
        }

        if (PrefsHelper.isVibrateEnabled(this)) {
            Vibe.trigger(this);
        }

        final boolean isCamera = PrefsHelper.SPECIAL_CAMERA.equals(actionId);
        final String chosenAction = actionId;

        // Страховочный finish: если действие зависнет (неработающий Shizuku,
        // огромный список ярлыков) — закрываемся по таймауту.
        mainHandler.postDelayed(this::finishOnce, ACTION_WAIT_TIMEOUT_MS);

        // Действие в фоне: shell-команды и bind UserService не должны блокировать
        // главный поток. Активность остается живой до завершения действия — это
        // держит приложение «видимым» и разрешает startActivity (см. шапку).
        new Thread(() -> {
            String status = "";
            try {
                status = ActionRunner.runAction(this, chosenAction, incomingIntent);
            } catch (Throwable ignored) {
            }
            // БЕЗ всплывающего сообщения: итог запуска ярлыка виден в журнале
            // приложения («Журнал последнего вызова»). Всплывашка при каждом
            // срабатывании двойного нажатия раздражала и мешала работе в
            // запущенном приложении.
            if (isCamera) {
                try {
                    Thread.sleep(CAMERA_GRACE_MS);
                } catch (InterruptedException ignored) {
                }
            }
            // Завершаем строго после выполнения действия.
            mainHandler.post(this::finishOnce);
        }, "dpk-action").start();
    }

    /** Однократный finish (из потока действия или по таймауту). */
    private void finishOnce() {
        if (!finished.compareAndSet(false, true)) return;
        try {
            mainHandler.removeCallbacks(this::finishOnce);
        } catch (Throwable ignored) {
        }
        finish();
        overridePendingTransition(0, 0);
    }

    private boolean isDeviceLocked() {
        try {
            KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Exception e) {
            return false;
        }
    }
}
