package com.vivotomirpay.stub;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;

// В Shizuku API 13.1.5 классы живут в пакетах rikka.shizuku и moe.shizuku.server.

import java.io.InputStream;

import moe.shizuku.server.IRemoteProcess;
import moe.shizuku.server.IShizukuService;
import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuBinderWrapper;

/**
 * Обёртка над Shizuku: доступ к binder-серверу Shizuku (shell/ADB-привилегии)
 * без root. Через него приложение:
 *   - запускает ярлыки приложений как shell (ShortcutAction, ILauncherApps);
 *   - выполняет shell-команды (альтернативный путь CTS, фикс ассистента,
 *     скриншот → Lens);
 *   - стартует сам Shizuku, если он установлен, но не запущен.
 *
 * Binder приходит от провайдера rikka.shizuku.ShizukuProvider (см. манифест);
 * активити обязаны зарегистрировать слушатели Shizuku, пока жив процесс.
 */
public final class ShizukuHelper {

    private static final String SELF_PKG = "com.vivotomirpay.stub";

    /** Результат shell-команды: код выхода + stdout + stderr. */
    public static class ShellResult {
        public final int exitCode;
        public final String stdOut;
        public final String stdErr;

        ShellResult(int exitCode, String stdOut, String stdErr) {
            this.exitCode = exitCode;
            this.stdOut = stdOut == null ? "" : stdOut;
            this.stdErr = stdErr == null ? "" : stdErr;
        }

        /** Команда отработала без ошибок (код 0). */
        public boolean ok() {
            return exitCode == 0;
        }

        /** Текст ошибки для журнала (stderr или код выхода). */
        public String errorText() {
            if (!stdErr.isEmpty()) return stdErr;
            if (!stdOut.isEmpty()) return stdOut;
            return "exit=" + exitCode;
        }
    }

    private ShizukuHelper() {
    }

    /** Сервер Shizuku запущен и binder доступен. */
    public static boolean isRunning() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Доступ выдан (пользователь одобрил ADB-разрешение). */
    public static boolean isGranted() {
        try {
            if (!Shizuku.pingBinder()) return false;
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Полная готовность: сервер жив и доступ выдан. */
    public static boolean isUsable() {
        return isRunning() && isGranted();
    }

    /** Запрос разрешения у пользователя (показ системного диалога Shizuku). */
    public static void requestPermission(Activity activity) {
        try {
            Shizuku.requestPermission(2307);
        } catch (Throwable ignored) {
        }
    }

    /** Запуск приложения-сервера Shizuku, если оно установлено. */
    public static boolean launchShizukuApp(Activity activity) {
        try {
            Intent launch = activity.getPackageManager()
                    .getLaunchIntentForPackage("moe.shizuku.privileged.api");
            if (launch == null) return false;
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(launch);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Shell-команда с привилегиями shell через Shizuku. Блокирующая — вызывать
     * из фонового потока. Ошибки не бросает, всегда возвращает ShellResult.
     */
    public static ShellResult runShell(String command) {
        StringBuilder out = new StringBuilder();
        StringBuilder err = new StringBuilder();
        try {
            IShizukuService service = IShizukuService.Stub.asInterface(
                    new ShizukuBinderWrapper(Shizuku.getBinder()));
            String[] cmd = {"/system/bin/sh", "-c", command};
            IRemoteProcess process = service.newProcess(cmd, null, "/");
            // getInputStream() у IRemoteProcess возвращает ParcelFileDescriptor —
            // заворачиваем в AutoCloseInputStream.
            InputStream is = new android.os.ParcelFileDescriptor.AutoCloseInputStream(
                    process.getInputStream());
            InputStream es = new android.os.ParcelFileDescriptor.AutoCloseInputStream(
                    process.getErrorStream());
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) {
                out.append(new String(buf, 0, n, "UTF-8"));
            }
            while ((n = es.read(buf)) > 0) {
                err.append(new String(buf, 0, n, "UTF-8"));
            }
            int exit = process.waitFor();
            try {
                is.close();
                es.close();
            } catch (Throwable ignored) {
            }
            return new ShellResult(exit, out.toString().trim(), err.toString().trim());
        } catch (Throwable t) {
            return new ShellResult(-1, "", t.getMessage() != null
                    ? t.getMessage() : t.getClass().getSimpleName());
        }
    }

    /** Установлено ли приложение Shizuku. */
    public static boolean isShizukuInstalled(android.content.Context context) {
        try {
            context.getPackageManager().getPackageInfo("moe.shizuku.privileged.api", 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * «Починить ассистента»: shell-привилегией прописывает сервис Google как
     * ассистент системы, даже если прошивка не даёт выбрать его в настройках.
     * Резолв компонента VoiceInteractionService делает shell (pm query-services).
     * Возвращает человекочитаемый статус для журнала/карточки.
     */
    public static ShellResult fixAssistant() {
        // 1) резолвим реальный компонент VoiceInteractionService приложения Google;
        ShellResult res = runShell(
                "pm query-services --user 0 -a android.service.voice.VoiceInteractionService "
                        + "com.google.android.googlequicksearchbox 2>/dev/null "
                        + "| head -n 1 | sed 's/ *$//'");
        String component;
        if (res.ok() && res.stdOut.contains("/")) {
            component = res.stdOut.trim();
        } else {
            // 2) запасной компонент, известный для приложения Google (GsaVoiceInteractionService).
            component = "com.google.android.googlequicksearchbox/"
                    + "com.google.android.apps.gsa.staticplugins.opus.GeisDetectorService";
        }
        // 3) пишем secure settings от имени shell.
        return runShell(
                "settings put secure assistant " + component
                        + "; settings put secure voice_interaction_service " + component
                        + "; settings put secure assist_structure_enabled 1");
    }

    /** Имя нашего пакета (для shell-команд с упоминанием приложения). */
    public static String selfPkg() {
        return SELF_PKG;
    }
}
