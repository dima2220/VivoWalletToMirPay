package com.vivotomirpay.stub;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.os.IBinder;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;

/**
 * Клиент ShortcutUserService: биндит наш код в процессе Shizuku (uid 2000)
 * через официальный Shizuku.bindUserService. Все вызовы блокирующие —
 * только из фонового потока (точка вызова — ShortcutAction).
 *
 * Версия сервиса = versionCode приложения: после обновления APK сервер
 * Shizuku перезагружает класс, а не переиспользует старый.
 */
public final class ShortcutServiceClient {

    private static volatile IShortcutUserService sService;
    private static volatile String sLastBindError = "привязка ещё не выполнялась";
    /** Длительность последней привязки UserService, мс (для отчёта диагностики). */
    private static volatile long sLastBindMs = -1;
    private static final Object LOCK = new Object();

    private ShortcutServiceClient() {
    }

    /** Причина последней неудачи привязки сервиса — для журнала и диагностики. */
    public static String lastBindError() {
        return sLastBindError;
    }

    /** Длительность последней привязки UserService, мс; -1 — привязки не было. */
    public static long lastBindMs() {
        return sLastBindMs;
    }

    /** Биндит сервис в процессе shell (если ещё не привязан). Блокирует до 8 с.
     *
     *  КРИТИЧНО: нельзя вызывать с главного потока. Shizuku доставляет
     *  onServiceConnected в main looper приложения; если главный поток сам
     *  заблокирован в latch.await() — callback не доставляется никогда, bind
     *  гарантированно падает по таймауту через 15 с, а активность ловит ANR.
     *  Такой вызов теперь отклоняется сразу с честной причиной. */
    public static boolean bind(Context context) {
        if (sService != null) return true;
        synchronized (LOCK) {
            if (sService != null) return true;
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                sLastBindError = "вызов с главного потока: bindUserService доставляет "
                        + "callback в main looper — ждите в фоновом потоке";
                return false;
            }
            if (!ShizukuHelper.isUsable()) {
                sLastBindError = "Shizuku недоступен (сервер не запущен или доступ не выдан)";
                return false;
            }
            final long bindStart = android.os.SystemClock.elapsedRealtime();
            final Context app = context.getApplicationContext();
            final CountDownLatch latch = new CountDownLatch(1);
            try {
                long versionCode;
                try {
                    versionCode = app.getPackageManager()
                            .getPackageInfo(app.getPackageName(), 0).versionCode;
                } catch (Exception e) {
                    versionCode = 1;
                }
                Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(
                        new ComponentName(app, ShortcutUserService.class))
                        .tag("shortcuts")
                        // ОБЯЗАТЕЛЬНО для Shizuku 12+/13+: сервер проверяет
                        // Objects.requireNonNull(processNameSuffix) и без него
                        // bindUserService падает с ошибкой «process name suffix
                        // must not be null» — весь UserService-путь запуска
                        // ярлыков оставался мёртвым в 2.5.x.
                        .processNameSuffix("shortcuts")
                        .debuggable(false)
                        .daemon(false)
                        .version((int) versionCode);
                ServiceConnection conn = new ServiceConnection() {
                    @Override
                    public void onServiceConnected(ComponentName name, IBinder binder) {
                        // Сервис работает в чужом процессе — заворачиваем binder
                        // в прокси с parcel-транзакциями.
                        sService = new IShortcutUserService.Proxy(binder);
                        latch.countDown();
                    }

                    @Override
                    public void onServiceDisconnected(ComponentName name) {
                        sService = null;
                    }
                };
                Shizuku.bindUserService(args, conn);
                boolean bound = latch.await(8, TimeUnit.SECONDS) && sService != null;
                sLastBindMs = android.os.SystemClock.elapsedRealtime() - bindStart;
                if (bound) {
                    sLastBindError = null;
                } else {
                    sLastBindError = "сервер Shizuku не вернул сервис за 8 с "
                            + "(UserService требует Shizuku 13.4+/14; проверьте, что сервер "
                            + "запущен через ADB/Wi-Fi и доступ выдан)";
                }
                return bound;
            } catch (Throwable t) {
                sLastBindError = "bindUserService: "
                        + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
                sService = null;
                return false;
            }
        }
    }

    /** Привязанный сервис, null если нет. */
    public static IShortcutUserService service() {
        return sService;
    }

    /** Сброс привязки (после отключения Shizuku). */
    public static void reset() {
        sService = null;
    }
}
