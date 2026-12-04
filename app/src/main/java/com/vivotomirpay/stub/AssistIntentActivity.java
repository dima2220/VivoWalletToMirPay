package com.vivotomirpay.stub;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.os.Bundle;

/**
 * Релей системных интентов ассистента — «новые интенты» как в публичных
 * рецептах для OriginOS: приложение регистрируется обработчиком
 * android.intent.action.ASSIST, VOICE_COMMAND и SEARCH_LONG_PRESS.
 *
 * Любой системный вызов ассистента (жесты, долгое нажатие на иконку поиска,
 * голосовой вызов) приходит сюда и открывает плавающий оверлей Gemini
 * (AssistInvoker.geminiOverlay); на заблокированном экране передаётся
 * invocation_phone_state=4. Собственный UI не показывается.
 *
 * Это позволяет назначить обработчиком ассистента само приложение
 * («Система → Приложения по умолчанию → Ассистент») и получить Gemini-оверлей
 * на жестах ассистента там, где прошивка не даёт назначить Google напрямую.
 */
public class AssistIntentActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashReporter.install(this);
        boolean locked = false;
        try {
            KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            locked = km != null && km.isKeyguardLocked();
        } catch (Throwable ignored) {
        }
        Boolean ok = AssistInvoker.geminiOverlay(locked);
        String status = ok == null
                ? getString(R.string.log_gemini_no_service)
                : (ok ? getString(R.string.log_intent_ok) : getString(R.string.log_gemini_false));
        try {
            PrefsHelper.saveTriggerLog(getApplicationContext(), getIntent(),
                    "intent:assist", status);
        } catch (Throwable ignored) {
        }
        finish();
        overridePendingTransition(0, 0);
    }
}
