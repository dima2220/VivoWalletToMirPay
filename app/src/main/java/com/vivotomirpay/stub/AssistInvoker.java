package com.vivotomirpay.stub;

import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;

import java.lang.reflect.Method;

/**
 * Вызов плавающего оверлея Gemini — та же сессия ассистента, что при удержании
 * кнопки питания, но без самой кнопки. Механика из публичного рецепта для
 * OriginOS (gemini-origin-os): showSessionFromSession с extras
 * invocation_type=6 (POWER_BUTTON_LONG_PRESS) и invocation_phone_state
 * (4 — экран заблокирован, 1 — разблокирован). Код свой, по мотивам той же
 * механики, что и triggerCircleToSearch в ActionRunner.
 *
 * Работает, когда ассистент — приложение Google (Gemini); иначе система
 * вернёт false и нужно назначить ассистента (вкладка «Сервисы»).
 *
 * Возвращает: true/false — ответ системы; null — сервис недоступен.
 */
public final class AssistInvoker {

    private AssistInvoker() {
    }

    public static Boolean geminiOverlay(boolean locked) {
        try {
            try {
                org.lsposed.hiddenapibypass.HiddenApiBypass.setHiddenApiExemptions(
                        "Landroid/os/ServiceManager",
                        "Lcom/android/internal/app/IVoiceInteractionManagerService",
                        "Lcom/android/internal/app/IVoiceInteractionManagerService$Stub"
                );
            } catch (Throwable ignored) {
            }

            Bundle bundle = new Bundle();
            bundle.putLong("invocation_time_ms", SystemClock.elapsedRealtime());
            bundle.putInt("invocation_type", 6); // POWER_BUTTON_LONG_PRESS — оверлей
            bundle.putInt("invocation_phone_state", locked ? 4 : 1);

            Class<?> serviceManagerClass = Class.forName("android.os.ServiceManager");
            Method getService = serviceManagerClass.getMethod("getService", String.class);
            android.os.IBinder visBinder = (android.os.IBinder)
                    getService.invoke(null, "voiceinteraction");
            if (visBinder == null) {
                return null;
            }

            Class<?> iVimsClass = Class.forName(
                    "com.android.internal.app.IVoiceInteractionManagerService");
            Class<?> stubClass = Class.forName(
                    "com.android.internal.app.IVoiceInteractionManagerService$Stub");
            Object vims = stubClass
                    .getMethod("asInterface", android.os.IBinder.class)
                    .invoke(null, visBinder);
            if (vims == null) {
                return null;
            }

            Object result;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                result = org.lsposed.hiddenapibypass.HiddenApiBypass.invoke(
                        iVimsClass, vims, "showSessionFromSession",
                        null, bundle, 7, "hyperOS_home");
            } else {
                result = org.lsposed.hiddenapibypass.HiddenApiBypass.invoke(
                        iVimsClass, vims, "showSessionFromSession",
                        null, bundle, 7);
            }
            return (result instanceof Boolean) && (Boolean) result;
        } catch (Throwable t) {
            return false;
        }
    }
}
