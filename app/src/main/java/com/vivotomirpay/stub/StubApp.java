package com.vivotomirpay.stub;

import android.app.Application;
import android.content.Context;

/**
 * Точка входа процесса: ставит ловушку падений как можно раньше —
 * до создания активностей и контент-провайдеров, чтобы стек падения
 * сохранялся даже при сбое на самом старте приложения.
 */
public class StubApp extends Application {

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        CrashReporter.install(this);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        // Греем UserService заранее — как в проверенном паттерне DuoPress:
        // привязка занимает время, и к первому двойному нажатию сервис уже
        // должен быть готов, а не спавниться на ходу с 15-секундным таймаутом.
        new Thread(() -> ShortcutServiceClient.bind(this), "shizuku-warmup").start();
    }
}
